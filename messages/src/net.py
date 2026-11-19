"""Tiny JSON-over-HTTPS helper on the standard library (the Lambda bundle has no extra packages)."""

from __future__ import annotations

import json
import urllib.error
import urllib.parse
import urllib.request

# Google APIs answer some rate limits with 403 rather than 429; the reason in the body tells them apart.
RATE_LIMIT_REASONS = {"rateLimitExceeded", "userRateLimitExceeded"}


class HttpError(Exception):
    """A reply with an error status, or no reply at all (status 0)."""

    def __init__(self, status: int, body, message: str = ""):
        super().__init__(message or describe(status, body))
        self.status = status
        self.body = body

    @property
    def temporary(self) -> bool:
        if self.status == 0 or self.status == 429 or self.status >= 500:
            return True
        return self.status == 403 and bool(_reasons(self.body) & RATE_LIMIT_REASONS)


def clean(text: str) -> str:
    """Text that can always be sent as UTF-8: half an emoji (a preview cut in the middle of one)
    becomes U+FFFD instead of failing every request that carries it, on every tick."""
    return text.encode("utf-16", "surrogatepass").decode("utf-16", "replace")


def error_text(body) -> str:
    """The error in a reply body: Google APIs {"error": {"message"}}, Google sign-in {"error",
    "error_description"}, the inbox {"error"}. Only these fields, so nothing else from a reply
    (never a token) ends up in a log or on the phone."""
    if not isinstance(body, dict):
        return ""
    error = body.get("error")
    if isinstance(error, dict):
        return str(error.get("message") or error.get("status") or "")[:300]
    if isinstance(error, str):
        description = body.get("error_description")
        return (f"{error}: {description}" if isinstance(description, str) and description else error)[:300]
    return ""


def describe(status: int, body, where: str = "") -> str:
    detail = error_text(body)
    return f"HTTP {status}" + (f" from {where}" if where else "") + (f": {detail}" if detail else "")


def request(method: str, url: str, *, headers: dict | None = None, json_body=None, form: dict | None = None,
            timeout: float = 10.0):
    """Returns the parsed JSON reply (or text). Raises HttpError for error statuses and network failures."""
    data = None
    headers = dict(headers or {})
    if json_body is not None:
        # Plain UTF-8, not \u escapes: escaping makes non-English text and emoji up to 6 times
        # bigger, enough to push a long message past the inbox's size limit.
        data = clean(json.dumps(json_body, ensure_ascii=False)).encode("utf-8")
        headers.setdefault("Content-Type", "application/json; charset=utf-8")
    elif form is not None:
        data = urllib.parse.urlencode(form).encode("utf-8")
        headers.setdefault("Content-Type", "application/x-www-form-urlencoded")
    req = urllib.request.Request(url, data=data, method=method, headers=headers)
    where = urllib.parse.urlsplit(url).netloc
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return _parse(resp.read())
    except urllib.error.HTTPError as exc:
        body = _parse(exc.read() or b"")
        raise HttpError(exc.code, body, describe(exc.code, body, where)) from None
    except (urllib.error.URLError, TimeoutError, OSError) as exc:
        raise HttpError(0, None, f"No answer from {where}: {exc}") from None


def _reasons(body) -> set[str]:
    error = body.get("error") if isinstance(body, dict) else None
    errors = error.get("errors") if isinstance(error, dict) else None
    return {e.get("reason") for e in errors if isinstance(e, dict)} if isinstance(errors, list) else set()


def _parse(raw: bytes):
    text = raw.decode("utf-8", "replace")
    try:
        return json.loads(text) if text else None
    except json.JSONDecodeError:
        return text
