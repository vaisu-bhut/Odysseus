"""A small in-memory stand-in for the S3 calls blobs.S3Blobs makes, so it runs without AWS.

An upload through a link is checked the way S3 checks a presigned PUT: the headers the link was
signed with (Content-Type, and Content-Length when it was given) must match, or the answer is 403.
"""

from __future__ import annotations

from urllib.parse import quote

import fake_dynamo  # noqa: F401  (installs the botocore stand-in when botocore is not installed)
from botocore.exceptions import ClientError


class FakeS3:
    def __init__(self):
        self.objects: dict[str, bytes] = {}
        self.signed: dict[str, dict] = {}  # link -> the call and parameters it was signed for

    def generate_presigned_url(self, ClientMethod, Params=None, ExpiresIn=3600):
        url = f"https://{Params['Bucket']}.s3.amazonaws.com/{quote(Params['Key'])}?X-Amz-Signature=link{len(self.signed)}"
        self.signed[url] = {"method": ClientMethod, "expiresIn": ExpiresIn, **Params}
        return url

    def upload(self, url: str, data: bytes, content_type: str) -> int:
        """What the phone does with an upload link. Returns the status S3 would answer."""
        link = self.signed.get(url)
        if not link or link["method"] != "put_object" or link.get("ContentType") != content_type:
            return 403
        if "ContentLength" in link and link["ContentLength"] != len(data):
            return 403  # SignatureDoesNotMatch: the length is one of the signed headers
        self.objects[link["Key"]] = data
        return 200

    def head_object(self, Bucket, Key):  # noqa: ARG002
        if Key not in self.objects:
            raise ClientError({"Error": {"Code": "404"}}, "HeadObject")
        return {"ContentLength": len(self.objects[Key])}

    def delete_object(self, Bucket, Key):  # noqa: ARG002
        self.objects.pop(Key, None)  # like S3: deleting a key that is not there succeeds
        return {}
