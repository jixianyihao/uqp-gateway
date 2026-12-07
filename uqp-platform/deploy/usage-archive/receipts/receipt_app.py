"""Land independent, minimal engine completion receipts in S3."""

import hashlib
import hmac
import json
import logging
import os
import re
from base64 import b64encode
from http import HTTPStatus
from pathlib import Path
from urllib.parse import urlsplit

from usage_events import (ADAPTER_COUNTS, ADAPTER_DURATIONS, TRINO_COUNTS, TRINO_DURATIONS,
                          normalize_parsed_event, parse_event)


LOG = logging.getLogger("uqp.usage_receipts")
ROUTES = {"/v1/receipts/trino": "trino", "/v1/receipts/adapter": "adapter"}


def _require_completion(obj, source):
    if isinstance(obj, (str, bytes, bytearray)):
        obj = parse_event(obj)
    if not isinstance(obj, dict):
        raise ValueError("invalid event")
    event = obj.get("eventPayload", obj)
    if not isinstance(event, dict):
        raise ValueError("invalid event payload")
    if source == "trino":
        if not all(isinstance(event.get(k), dict) for k in ("metadata", "context", "statistics")) or not event.get("endTime"):
            raise ValueError("expected a Trino completion event")
    elif source == "adapter":
        if (event.get("recordType") or event.get("eventType")) != "COMPLETED" or "metadata" in event:
            raise ValueError("expected an Adapter completion event")
    else:
        raise ValueError("unknown source")


def receipt_line(raw, source):
    """Rebuild a native completion from validated dimensions and numeric resource observations."""
    obj = parse_event(raw)
    _require_completion(obj, source)
    row = normalize_parsed_event(obj)
    if row is None:
        return None
    end = row["ended_at"].isoformat()
    if source == "trino":
        tags = [f"uqp.{k}={row[col]}" for k, col in
                (("rg", "resource_group"), ("ds", "cid"), ("pool", "spark_pool"), ("tenant", "tenant")) if row[col] is not None]
        if row["entry"] == "SERVING":
            tags.append("uqp.wl=SERVING")
        stats = {native: row[col] for col, native in TRINO_COUNTS.items() if row[col] is not None}
        stats.update({native: f"{row[col]}ms" for col, native in TRINO_DURATIONS.items() if row[col] is not None})
        minimal = {
            "metadata": {"queryId": row["query_id"], "queryState": row["state"]},
            "context": {"user": row["account"], "clientTags": tags},
            "statistics": stats, "endTime": end,
        }
    else:
        minimal = {
            "recordType": "COMPLETED", "engine": row["engine"],
            "queryId": row["query_id"], "state": row["state"], "endTime": end,
            "account": row["account"], "resourceGroup": row["resource_group"],
            "tenant": row["tenant"], "cid": row["cid"], "sparkPool": row["spark_pool"],
        }
        if row["entry"] is not None:
            minimal["usage"] = row["entry"].lower()
        if row["usage_ms"] is not None:
            minimal["usageMs"] = row["usage_ms"]
        if row["backend_query_id"] is not None:
            minimal["backendQueryId"] = row["backend_query_id"]
        if row["jdbc_trace_id"] is not None:
            minimal["jdbcTraceId"] = row["jdbc_trace_id"]
        for metrics in (ADAPTER_COUNTS, ADAPTER_DURATIONS):
            minimal.update({native: row[col] for col, native in metrics.items() if row[col] is not None})
    return (json.dumps(minimal, ensure_ascii=False, separators=(",", ":"), sort_keys=True) + "\n").encode("utf-8")


class ReceiptConflictError(Exception):
    """The immutable key contains unexpected bytes."""


class S3ReceiptStore:
    def __init__(self, client, bucket, directory):
        self.client = client
        self.bucket = bucket
        self.directory = directory

    def _matches_existing(self, location, line):
        from botocore.exceptions import ClientError
        try:
            body = self.client.get_object(**location)["Body"]
        except ClientError as exc:
            if exc.response["Error"]["Code"] in ("NoSuchKey", "NotFound", "404"):
                return False
            raise
        try:
            if body.read(len(line) + 1) != line:
                raise ReceiptConflictError("existing receipt checksum mismatch")
        finally:
            body.close()
        return True

    def put(self, line):
        from botocore.exceptions import ClientError
        digest = hashlib.sha256(line).hexdigest()
        location = {"Bucket": self.bucket, "Key": f"{self.directory}/{digest}.jsonl"}
        try:
            self.client.put_object(**location, Body=line, IfNoneMatch="*",
                                   ContentMD5=b64encode(hashlib.md5(line, usedforsecurity=False).digest()).decode("ascii"),
                                   ContentType="application/x-ndjson")
        except ClientError as exc:
            status = exc.response.get("ResponseMetadata", {}).get("HTTPStatusCode")
            code = exc.response.get("Error", {}).get("Code")
            if (status != 412 and code != "PreconditionFailed") or not self._matches_existing(location, line):
                raise


class ReceiptApp:
    def __init__(self, store, tokens, max_bytes):
        self.store = store
        self.tokens = tokens
        self.max_bytes = max_bytes

    def __call__(self, env, start_response):
        def reply(status, message=b"", headers=()):
            headers = list(headers)
            if status != HTTPStatus.NO_CONTENT:
                headers.append(("Content-Length", str(len(message))))
            start_response(f"{status.value} {status.phrase}", headers)
            return [message]

        method = env.get("REQUEST_METHOD")
        path = env.get("PATH_INFO")
        if path == "/livez" and method == "GET":
            return reply(HTTPStatus.OK)
        source = ROUTES.get(path)
        if source is None:
            return reply(HTTPStatus.NOT_FOUND)
        if method != "POST":
            return reply(HTTPStatus.METHOD_NOT_ALLOWED, headers=(("Allow", "POST"),))
        header = env.get("HTTP_AUTHORIZATION", "").encode("latin-1")
        if not hmac.compare_digest(header, self.tokens[source]):
            return reply(HTTPStatus.UNAUTHORIZED, headers=(("WWW-Authenticate", "Bearer"),))
        if env.get("CONTENT_TYPE", "").split(";", 1)[0].strip().lower() != "application/json":
            return reply(HTTPStatus.UNSUPPORTED_MEDIA_TYPE)
        try:
            n = env.get("CONTENT_LENGTH")
            if not n and not env.get("wsgi.input_terminated"):
                return reply(HTTPStatus.LENGTH_REQUIRED)
            length = int(n) if n else None
            if length is not None and length < 0:
                return reply(HTTPStatus.BAD_REQUEST)
            if length is not None and length > self.max_bytes:
                return reply(HTTPStatus.REQUEST_ENTITY_TOO_LARGE)
            raw = env["wsgi.input"].read(length if length is not None else self.max_bytes + 1)
            if len(raw) > self.max_bytes:
                return reply(HTTPStatus.REQUEST_ENTITY_TOO_LARGE)
            if length is not None and len(raw) != length:
                return reply(HTTPStatus.BAD_REQUEST)
            line = receipt_line(raw, source)
        except (ValueError, UnicodeError, RecursionError, OverflowError):
            return reply(HTTPStatus.BAD_REQUEST)
        if line is None:
            return reply(HTTPStatus.OK, b"outside metering scope\n")
        try:
            self.store.put(line)
        except Exception as exc:
            LOG.error("receipt persistence failed for %s (%s)", source, type(exc).__name__)
            return reply(HTTPStatus.SERVICE_UNAVAILABLE)
        return reply(HTTPStatus.NO_CONTENT)


def create_app():
    import boto3
    from botocore.config import Config
    tokens = {}
    for source in ROUTES.values():
        token = Path(os.environ[f"UQP_RECEIPT_{source.upper()}_TOKEN_FILE"]).read_bytes().strip()
        if not re.fullmatch(rb"[\x21-\x7e]{32,}", token):
            raise ValueError(f"{source} token must be at least 32 printable ASCII characters")
        tokens[source] = b"Bearer " + token
    if tokens["trino"] == tokens["adapter"]:
        raise ValueError("use separate tokens for each source")
    source_id = os.environ["UQP_RECEIPT_SOURCE_ID"]
    prefix = os.environ["UQP_RECEIPT_PREFIX"].strip("/")
    if not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}", source_id):
        raise ValueError("invalid UQP_RECEIPT_SOURCE_ID")
    if not prefix or any(p in ("", ".", "..") for p in prefix.split("/")):
        raise ValueError("invalid UQP_RECEIPT_PREFIX")
    endpoint = os.getenv("AWS_ENDPOINT_URL_S3") or os.getenv("AWS_ENDPOINT_URL")
    if endpoint:
        url = urlsplit(endpoint)
        schemes = ("https", "http") if os.getenv("UQP_RECEIPT_ALLOW_HTTP_S3") == "1" else ("https",)
        if url.scheme not in schemes or not url.hostname or url.username is not None or url.query or url.fragment:
            raise ValueError("invalid S3 endpoint; configure an HTTPS origin without credentials")
    client = boto3.client("s3", endpoint_url=endpoint, config=Config(
        connect_timeout=2, read_timeout=4, retries={"mode": "standard", "total_max_attempts": 2},
    ))
    max_bytes = int(os.getenv("UQP_RECEIPT_MAX_BYTES", str(8 * 1024 * 1024)))
    if max_bytes < 1:
        raise ValueError("UQP_RECEIPT_MAX_BYTES must be positive")
    return ReceiptApp(S3ReceiptStore(client, os.environ["UQP_RECEIPT_BUCKET"], f"{prefix}/{source_id}"), tokens, max_bytes)
