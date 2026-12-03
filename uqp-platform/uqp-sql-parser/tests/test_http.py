"""WSGI contract: status codes the gateway relies on (only HTTP 200 verdicts may be cached)."""
import io
import json

import pytest

import app


class Unreadable(io.RawIOBase):
    def read(self, size=-1):
        raise AssertionError("body must not be read")


def call(method="POST", path="/v1/analyze", body=None, content_length=None, stream=None):
    raw = b"" if body is None else (body if isinstance(body, bytes) else json.dumps(body).encode("utf-8"))
    environ = {
        "REQUEST_METHOD": method,
        "PATH_INFO": path,
        "wsgi.input": stream if stream is not None else io.BytesIO(raw),
        "CONTENT_LENGTH": str(len(raw)) if content_length is None else content_length,
    }
    captured = {}

    def start_response(status, headers):
        captured["status"] = status
        captured["headers"] = dict(headers)

    payload = b"".join(app.application(environ, start_response))
    assert int(captured["headers"]["Content-Length"]) == len(payload)
    return captured["status"], json.loads(payload)


@pytest.mark.parametrize("path", ["/livez", "/readyz", "/healthz"])
def test_health(path):
    status, payload = call("GET", path)
    assert status == "200 OK" and payload["status"] == "ok"


def test_analyze_ok():
    status, payload = call(body={"dialect": "mysql", "sql": "SELECT * FROM t", "defaultSchema": "sales"})
    assert status == "200 OK"
    assert payload == {"ok": True, "statementType": "SELECT", "readOnly": True,
                       "tables": [{"schema": "sales", "table": "t", "access": "READ"}]}


def test_definitive_rejection_is_200():
    status, payload = call(body={"dialect": "mysql", "sql": "TRUNCATE TABLE t; SELECT 1"})
    assert status == "200 OK" and payload["errorCode"] == "MULTI_STATEMENT"


def test_timeout_is_503_and_retryable(monkeypatch):
    monkeypatch.setattr(app, "CPU_BUDGET_BASE_SECONDS", 0.001)
    monkeypatch.setattr(app, "CPU_BUDGET_SECONDS_PER_KB", 0.0)
    sql = "SELECT * FROM t WHERE id IN (" + ",".join(str(i) for i in range(5000)) + ")"
    status, payload = call(body={"dialect": "mysql", "sql": sql})
    assert status == "503 Service Unavailable"
    assert payload["errorCode"] == "PARSE_TIMEOUT" and payload["retryable"] is True


@pytest.mark.parametrize("dialect", ["postgres", "trino", ""])
def test_unknown_dialect_is_400(dialect):
    status, payload = call(body={"dialect": dialect, "sql": "SELECT 1"})
    assert status == "400 Bad Request" and payload["errorCode"] == "UNSUPPORTED_DIALECT"


@pytest.mark.parametrize("body", [b"{not json", b"\xff\xfe", b"[1, 2]", json.dumps({"dialect": "mysql", "sql": 5}).encode()])
def test_bad_request(body):
    status, payload = call(body=body)
    assert status == "400 Bad Request" and payload["errorCode"] == "BAD_REQUEST"


def test_oversized_content_length_is_refused_before_reading():
    status, payload = call(content_length=str(app.MAX_BODY_BYTES + 1), stream=Unreadable())
    assert status == "413 Payload Too Large" and payload["errorCode"] == "REQUEST_TOO_LARGE"


def test_oversized_body_without_content_length():
    raw = json.dumps({"dialect": "mysql", "sql": "SELECT '" + "x" * app.MAX_BODY_BYTES + "'"}).encode()
    status, payload = call(body=raw, content_length="")
    assert status == "413 Payload Too Large"


def test_negative_content_length():
    status, payload = call(content_length="-1", stream=Unreadable())
    assert status == "400 Bad Request"


def test_unknown_route():
    assert call("GET", "/v1/analyze")[0] == "404 Not Found"
    assert call("POST", "/v1/other", body={})[0] == "404 Not Found"
