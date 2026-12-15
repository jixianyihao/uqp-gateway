"""Offline contract tests for the local Airflow 3 Trino runner."""
import base64
import importlib.util
import io
import json
import os
import ssl
import tempfile
import traceback
import unittest
from pathlib import Path
from unittest.mock import patch


FILE = Path(__file__).resolve().parents[2] / "airflow3" / "execute.py"
SPEC = importlib.util.spec_from_file_location("airflow3_execute", FILE)
runner = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(runner)
GATEWAY = "https://gateway.local:8443"
NEXT = GATEWAY + "/v1/statement/queued/query_1/slug/1?attempt=1"
SQL = "SELECT '只读验证' FROM warehouse.ops.daily"
TASK = dict(name="日报", engine="TRINO", cid="10", schema="ops", catalog="warehouse", sql=SQL, readOnly=True)


def release(task, **changes):
    data = dict(tenant="ops", servicePrincipalId="sp-01", servicePrincipalClientId="etl.daily",
                tasks=[dict(task)], approvalId="apr-01", payloadSha256="ab" * 32)
    return dict(data, **changes)


def fake_token(**changes):
    claims = dict(iss="uqp-console", aud=["uqp-gateway"], sub="etl.daily", workload="ETL", wl="ETL")
    payload = base64.urlsafe_b64encode(json.dumps(dict(claims, **changes)).encode()).decode().rstrip("=")
    return "header." + payload + ".synthetic"


def page(status=200, **values):
    response = io.BytesIO(json.dumps({"id": "query_1", **values}).encode())
    response.status = status
    return response


class RunnerTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)
        for filename, value in (("tenant", "ops"), ("principal-id", "sp-01"),
                                ("client-id", "etl.daily"), ("token", fake_token())):
            (self.root / filename).write_text(value + "\n", encoding="ascii")
        self.enterContext(patch.object(runner, "_RUNNER", self.root))
        self.enterContext(patch.dict(os.environ, {"UQP_GATEWAY_ANALYTIC_URL": GATEWAY,
                                                 "UQP_CA_CERT_FILE": "/ca/trust.crt",
                                                 "UQP_TOKEN": "ignored-personal-token"}))
        self.tls = self.enterContext(patch.object(ssl, "create_default_context"))
        self.connection = self.enterContext(patch.object(runner.http.client, "HTTPSConnection"))
        self.client = self.connection.return_value

    def test_submit_and_read_all_pages(self):
        self.client.getresponse.side_effect = [
            page(nextUri=NEXT), page(data=[[1], [2]], nextUri=NEXT.replace("/1?", "/2?")), page(data=[[3]])]
        result = runner.execute(dict(TASK), release(TASK))
        self.assertEqual(result, dict(task="日报", engine="TRINO", rows=3, queryId="query_1", status="SUCCEEDED"))
        self.tls.assert_called_once_with(cafile="/ca/trust.crt")
        self.assertEqual(self.client.close.call_count, 3)
        for opened in self.connection.call_args_list:
            self.assertEqual(opened.args, ("gateway.local", 8443))
            self.assertIs(opened.kwargs["context"], self.tls.return_value)
        submit, first, second = self.client.request.call_args_list
        self.assertEqual(submit.args, ("POST", "/v1/statement"))
        self.assertEqual(submit.kwargs["body"], SQL.encode())
        self.assertEqual(submit.kwargs["headers"], {
            "Authorization": "Bearer " + fake_token(), "X-Uqp-Data-Source": "10",
            "X-Trino-Catalog": "warehouse", "X-Trino-Schema": "ops", "X-Trino-Client-Tags": "uqp.wl=ETL",
            "X-Uqp-Read-Only": "true", "Content-Type": "text/plain; charset=utf-8"})
        for step, call in enumerate((first, second), start=1):
            self.assertEqual(call.args, ("GET", f"/v1/statement/queued/query_1/slug/{step}?attempt=1"))
            self.assertEqual(call.kwargs["headers"], {"Authorization": "Bearer " + fake_token()})
            self.assertIsNone(call.kwargs["body"])

    def test_manual_budget_caps_socket_timeouts_and_stops_pagination(self):
        self.client.getresponse.side_effect = [page(nextUri=NEXT), page(nextUri=NEXT.replace("/1?", "/2?"))]
        with patch.object(runner, "time") as clock:
            clock.monotonic.side_effect = [10, 43, 45]
            with self.assertRaisesRegex(RuntimeError, "timeout exceeded"):
                runner.execute(TASK, release(TASK), deadline=45)
        self.assertEqual([c.kwargs["timeout"] for c in self.connection.call_args_list], [30, 2])
        self.assertEqual(self.client.request.call_count, 2)

    def test_approved_write_with_empty_optional_target_headers(self):
        write = dict(TASK, readOnly=False, catalog="", schema="", sql="INSERT INTO warehouse.ops.daily VALUES (1)")
        self.client.getresponse.return_value = page()
        result = runner.execute(write, release(write, tasks=[TASK, dict(write)]))
        self.assertEqual(result["rows"], 0)
        headers = self.client.request.call_args.kwargs["headers"]
        self.assertEqual(headers["X-Uqp-Read-Only"], "false")
        self.assertNotIn("X-Trino-Catalog", headers)
        self.assertNotIn("X-Trino-Schema", headers)

    def test_refuses_unapproved_modified_or_invalid_tasks_before_transport(self):
        for changed in (dict(TASK, readOnly=False), dict(TASK, cid="11"), dict(TASK, sql="SELECT 2")):
            with self.assertRaises(RuntimeError):
                runner.execute(changed, release(TASK))
        for changes in (dict(approvalId=""), dict(payloadSha256="bad"), dict(tasks=[]),
                        dict(bearerToken="personal"), dict(sessionCookie="personal")):
            with self.assertRaises(RuntimeError):
                runner.execute(TASK, release(TASK, **changes))
        for changes in (dict(engine="SPARK"), dict(sql="  "), dict(readOnly="false"), dict(readOnly=0),
                        dict(name=""), dict(schema="ops\r\nX-Fake: value"), dict(token="personal")):
            task = dict(TASK, **changes)
            with self.assertRaises(RuntimeError):
                runner.execute(task, release(task))
        self.connection.assert_not_called()

    def test_requires_all_three_identity_bindings_and_all_files(self):
        for key in ("tenant", "servicePrincipalId", "servicePrincipalClientId"):
            with self.subTest(key=key), self.assertRaises(RuntimeError):
                runner.execute(TASK, release(TASK, **{key: "different"}))
        for name in ("token", "tenant", "principal-id", "client-id"):
            path = self.root / name
            original = path.read_bytes()
            path.unlink()
            with self.subTest(missing=name), self.assertRaises(RuntimeError):
                runner.execute(TASK, release(TASK))
            path.write_bytes(original)
        self.connection.assert_not_called()

    def test_rejects_personal_or_misbound_tokens_even_when_mounted(self):
        for token in ("personal", " ", fake_token(iss="sso"), fake_token(workload="AGENT"),
                      fake_token(aud="another"), fake_token(sub="other"), fake_token() + "\r\nInjected"):
            (self.root / "token").write_text(token, encoding="ascii")
            with self.assertRaises(RuntimeError):
                runner.execute(TASK, release(TASK))
        self.connection.assert_not_called()

    def test_non_https_and_untrusted_config_fail_closed(self):
        for invalid in ("http://gateway.local", "https://a@gateway.local", GATEWAY + "/prefix", GATEWAY + "?a=b"):
            with patch.dict(os.environ, UQP_GATEWAY_ANALYTIC_URL=invalid), self.assertRaises(RuntimeError):
                runner.execute(TASK, release(TASK))
        self.tls.side_effect = FileNotFoundError()
        with self.assertRaises(RuntimeError):
            runner.execute(TASK, release(TASK))
        self.connection.assert_not_called()

    def test_pagination_never_sends_credentials_to_a_different_origin_or_resource(self):
        for url in (NEXT.replace("https:", "http:"), NEXT.replace("gateway.local", "other.local"),
                    NEXT.replace(":8443", ":9443"), NEXT.replace("gateway.local", "user@gateway.local"),
                    NEXT.replace("/v1/statement/", "/other/"), NEXT + "#part", NEXT + "\n", "//gateway.local/page"):
            self.client.reset_mock()
            self.client.getresponse.return_value = page(nextUri=url)
            with self.subTest(url=url), self.assertRaises(RuntimeError):
                runner.execute(TASK, release(TASK))
            self.client.request.assert_called_once()

    def test_redirect_error_page_query_switch_and_repeated_page_fail_without_leaks(self):
        sensitive = {"message": SQL + fake_token()}
        for responses in ([page(status=307)], [page(nextUri=NEXT), page(status=302)],
                          [page(error=sensitive)], [page(nextUri=NEXT), page(error=sensitive)],
                          [page(nextUri=NEXT), page(id="query_2")], [page(nextUri=NEXT), page(nextUri=NEXT)],
                          [page(data={})], [page(id="")], [ssl.SSLError(str(sensitive))]):
            self.client.reset_mock()
            self.client.getresponse.side_effect = responses
            try:
                runner.execute(TASK, release(TASK))
                self.fail("expected failure")
            except RuntimeError as error:
                self.assertIsNone(error.__context__)
                self.assertNotIn(SQL, traceback.format_exc())
                self.assertNotIn(fake_token(), traceback.format_exc())
            self.assertEqual(self.client.request.call_count, len(responses))
            self.assertEqual(self.client.close.call_count, len(responses))


if __name__ == "__main__":
    unittest.main()
