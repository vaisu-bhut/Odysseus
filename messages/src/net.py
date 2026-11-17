"""Tiny JSON-over-HTTPS helper on the standard library (the Lambda bundle has no extra packages)."""

from __future__ import annotations

import json
import urllib.error
import urllib.parse
import urllib.request


class HttpError(Exception):
    """A reply with an error status, or no reply at all (status 0)."""

    def __init__(self, status: int, body, message: str = ""):
        super().__init__(message or f"HTTP {status}")
        self.status = status
        self.body = body

    @property
    def temporary(self) -> bool:
        return self.status == 0 or self.status == 429 or self.status >= 500


def request(method: str, url: str, *, headers: dict | None = None, json_body=None, form: dict | None = None,
            timeout: float = 10.0):
    """Returns the parsed JSON reply (or text). Raises HttpError for error statuses and network failures."""
    data = None
    headers = dict(headers or {})
    if json_body is not None:
        # Plain UTF-8, not \u escapes: escaping makes non-English text and emoji up to 6 times
        # bigger, enough to push a long message past the inbox's size limit.
        data = json.dumps(json_body, ensure_ascii=False).encode("utf-8")
        headers.setdefault("Content-Type", "application/json; charset=utf-8")
    elif form is not None:
        data = urllib.parse.urlencode(form).encode("utf-8")
        headers.setdefault("Content-Type", "application/x-www-form-urlencoded")
    req = urllib.request.Request(url, data=data, method=method, headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return _parse(resp.read())
    except urllib.error.HTTPError as exc:
        raise HttpError(exc.code, _parse(exc.read() or b""), f"HTTP {exc.code} from {urllib.parse.urlsplit(url).netloc}") from None
    except (urllib.error.URLError, TimeoutError, OSError) as exc:
        raise HttpError(0, None, f"No answer from {urllib.parse.urlsplit(url).netloc}: {exc}") from None


def _parse(raw: bytes):
    text = raw.decode("utf-8", "replace")
    try:
        return json.loads(text) if text else None
    except json.JSONDecodeError:
        return text
