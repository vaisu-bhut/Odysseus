"""Where voice recordings are kept: a private S3 bucket in AWS, a folder when testing on a PC.

Recordings never pass through the function. The phone gets a link that lets it upload one file,
of exactly the size it asked for, for 15 minutes; the PC gets a link that lets it play one file
for 10 minutes. Nothing else can read or write the bucket: it is private, encrypted, and blocks
public access.
"""

from __future__ import annotations

import hashlib
import hmac
import os
import re
import time
from urllib.parse import quote

KEY_RE = re.compile(r"^audio/[A-Za-z0-9-]{8,64}\.m4a$")


class S3Blobs:
    UPLOAD_SECONDS = 900
    DOWNLOAD_SECONDS = 600

    def __init__(self, bucket: str):
        import boto3
        from botocore.config import Config

        self.bucket = bucket
        # Regional, signature v4 links work in every region.
        self.s3 = boto3.client("s3", config=Config(signature_version="s3v4", s3={"addressing_style": "virtual"}))

    def upload_url(self, key: str, content_type: str, size: int, base: str = "") -> str:  # noqa: ARG002
        # Content-Length is one of the signed headers, so S3 refuses an upload of any other size.
        return self.s3.generate_presigned_url(
            "put_object", Params={"Bucket": self.bucket, "Key": key, "ContentType": content_type,
                                  "ContentLength": size},
            ExpiresIn=self.UPLOAD_SECONDS)

    def download_url(self, key: str, base: str = "") -> str:  # noqa: ARG002
        return self.s3.generate_presigned_url(
            "get_object", Params={"Bucket": self.bucket, "Key": key}, ExpiresIn=self.DOWNLOAD_SECONDS)

    def size(self, key: str) -> int | None:
        from botocore.exceptions import ClientError

        try:
            return int(self.s3.head_object(Bucket=self.bucket, Key=key)["ContentLength"])
        except ClientError as exc:
            if exc.response.get("Error", {}).get("Code") in ("404", "NoSuchKey", "NotFound"):
                return None
            raise

    def delete(self, key: str) -> None:
        self.s3.delete_object(Bucket=self.bucket, Key=key)


class LocalBlobs:
    """Files in a folder, with signed links served by local_server.py at /blob/<key>."""

    UPLOAD_SECONDS = 900
    DOWNLOAD_SECONDS = 600

    def __init__(self, folder: str | None, secret: str, clock=time.time):
        self.folder = folder
        self.secret = secret.encode()
        self.clock = clock
        self.memory: dict[str, bytes] = {}  # when no folder is given (tests)

    # links

    def _sign(self, method: str, key: str, expires: int, size: int | None = None) -> str:
        message = f"{method} {key} {expires}" if size is None else f"{method} {key} {expires} {size}"
        return hmac.new(self.secret, message.encode(), hashlib.sha256).hexdigest()

    def _link(self, method: str, key: str, base: str, seconds: int, size: int | None = None) -> str:
        expires = int(self.clock()) + seconds
        return f"{base}/blob/{quote(key)}?expires={expires}&sig={self._sign(method, key, expires, size)}"

    def upload_url(self, key: str, content_type: str, size: int, base: str = "") -> str:  # noqa: ARG002
        # Like the S3 link: signed for exactly this many bytes.
        return self._link("PUT", key, base, self.UPLOAD_SECONDS, size)

    def download_url(self, key: str, base: str = "") -> str:
        return self._link("GET", key, base, self.DOWNLOAD_SECONDS)

    def allows(self, method: str, key: str, expires: str, sig: str, size: int | None = None) -> bool:
        """For local_server.py: is this a valid, unexpired link for this file and method? For an
        upload, size is the request's Content-Length: like S3, any other length than the one the
        link was signed for is refused."""
        if not KEY_RE.match(key) or not expires.isdigit() or int(expires) < self.clock():
            return False
        return hmac.compare_digest(self._sign(method, key, int(expires), size), sig)

    # files

    def _path(self, key: str) -> str:
        if not KEY_RE.match(key):
            raise ValueError("bad key")
        return os.path.join(self.folder, *key.split("/"))

    def write(self, key: str, data: bytes) -> None:
        if self.folder is None:
            self.memory[key] = data
            return
        path = self._path(key)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path + ".part", "wb") as f:
            f.write(data)
        os.replace(path + ".part", path)

    def read(self, key: str) -> bytes | None:
        if self.folder is None:
            return self.memory.get(key)
        try:
            with open(self._path(key), "rb") as f:
                return f.read()
        except FileNotFoundError:
            return None

    def size(self, key: str) -> int | None:
        if self.folder is None:
            return len(self.memory[key]) if key in self.memory else None
        try:
            return os.path.getsize(self._path(key))
        except FileNotFoundError:
            return None

    def delete(self, key: str) -> None:
        if self.folder is None:
            self.memory.pop(key, None)
            return
        try:
            os.remove(self._path(key))
        except FileNotFoundError:
            pass
