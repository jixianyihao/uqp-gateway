import io
import json
import sys
import unittest
from pathlib import Path
from unittest.mock import Mock

HERE = Path(__file__).resolve().parent
sys.path[:0] = [str(HERE), str(HERE.parent)]
from receipt_app import ReceiptApp, receipt_line
from usage_events import normalize_event


class ReceiptTest(unittest.TestCase):
    def setUp(self):
        self.store = Mock()
        self.tokens = {"trino": b"Bearer trino-key", "adapter": b"Bearer adapter-key"}
        self.app = ReceiptApp(self.store, self.tokens, 100_000)
        self.sample = {
            "recordType": "COMPLETED", "engine": "SPARK", "usage": "analytic",
            "queryId": "q", "resourceGroup": "rg", "tenant": "alice-lab", "cid": "30", "account": "alice",
            "usageMs": 12, "endTime": "2026-11-01T11:12:13.399001Z", "state": "FAILED",
            "sql": "private sql", "errorMessage": "sensitive diagnostic", "secret": "must never be stored",
        }

    def call(self, source="adapter", event=None, **headers):
        raw = json.dumps(self.sample if event is None else event).encode("utf-8")
        env = {
            "REQUEST_METHOD": "POST", "PATH_INFO": "/v1/receipts/" + source, "CONTENT_TYPE": "application/json",
            "CONTENT_LENGTH": str(len(raw)), "HTTP_AUTHORIZATION": self.tokens[source].decode(),
            "wsgi.input": io.BytesIO(raw),
        }
        env.update(headers)
        response = []
        body = b"".join(self.app(env, lambda status, _headers: response.append(status)))
        return int(response[0][:3]), body

    def test_projection_matches_ledger_and_redacts_query(self):
        self.assertEqual(self.call()[0], 204)
        first, = self.store.put.call_args.args
        self.assertEqual(normalize_event(first), normalize_event(json.dumps(self.sample)))
        self.assertNotIn(b"private", first)
        self.assertNotIn(b"diagnostic", first)
        self.assertNotIn(b"secret", first)
        self.sample["sql"] = "other text"
        self.assertEqual(self.call()[0], 204)
        self.assertEqual(self.store.put.call_args.args, (first,))

    def test_genuine_trino_event_retains_resources_and_discards_sensitive_fields(self):
        fixture = HERE.parents[2] / "uqp-usage-meter/src/test/resources/trino-query-completed.json"
        event = json.loads(fixture.read_bytes())["eventPayload"]
        raw = json.dumps(event).encode()
        self.assertEqual(self.call("trino", event)[0], 204)
        line, = self.store.put.call_args.args
        self.assertEqual(normalize_event(line), normalize_event(raw))
        fields = json.loads(line)["statistics"]
        self.assertEqual(fields["physicalInputRows"], 5)
        self.assertEqual(fields["physicalInputBytes"], 0)
        self.assertEqual(fields["outputRows"], 1)
        self.assertEqual(fields["outputBytes"], 9)
        self.assertEqual(fields["cpuTime"], "1732ms")
        self.assertNotIn("operatorSummaries", fields)
        self.assertNotIn(b'"query":', line)
        self.assertNotIn(b'"sessionProperties"', line)

        event["context"]["clientTags"] = ["uqp.wl=SERVING", "uqp.ds=13"]
        self.assertEqual(self.call("trino", event)[0], 204)
        line, = self.store.put.call_args.args
        archived = normalize_event(line)
        self.assertEqual(archived, normalize_event(json.dumps(event)))
        self.assertEqual(archived["entry"], "SERVING")
        self.assertEqual(archived["cpu_ms"], 1732)
        self.assertIsNone(archived["usage_ms"])

    def test_adapter_resource_zero_unknown_and_entry_survive_redacted_replay(self):
        for engine in ("MYSQL", "CLICKHOUSE", "DORIS", "SPARK"):
            with self.subTest(engine=engine):
                event = {**self.sample, "usage": "serving", "engine": engine, "rows": 5,
                         "bytes": 24, "queuedMs": 0, "elapsedMs": 22, "resourceGroup": None,
                         "usageMs": None}
                if engine == "CLICKHOUSE":
                    event["backendQueryId"] = "native-id"
                if engine in ("MYSQL", "DORIS"):
                    event["jdbcTraceId"] = "audit-correlation"
                if engine == "SPARK":
                    event.update({"sparkScanOutputRows": 5, "sparkScanFileBytes": 250, "sparkObservedStageInputBytes": 120})
                self.assertEqual(self.call(event=event)[0], 204)
                line, = self.store.put.call_args.args
                archived = normalize_event(line)
                self.assertEqual(archived, normalize_event(json.dumps(event)))
                self.assertEqual(archived["engine"], engine)
                self.assertIsNone(archived["usage_ms"])
                self.assertEqual(archived["adapter_result_rows"], 5)
                self.assertEqual(archived["queued_ms"], 0)
                self.assertEqual(archived["jdbc_trace_id"], event.get("jdbcTraceId"))
                self.assertEqual(archived["backend_query_id"], event.get("backendQueryId"))
                self.assertNotIn(b"private", line)
                self.assertNotIn(b"diagnostic", line)

    def test_invalid_credentials_body_and_origin(self):
        for hdr in ("", "Bearer wrong", "Bearer trino-key"):
            self.assertEqual(self.call(HTTP_AUTHORIZATION=hdr)[0], 401)
        self.assertEqual(self.call("trino")[0], 400)
        self.assertEqual(self.call(event={"recordType": "SUBMITTED"})[0], 400)
        self.assertEqual(self.call(CONTENT_TYPE="text/plain")[0], 415)
        self.assertEqual(self.call(CONTENT_LENGTH="9999999")[0], 413)
        self.assertEqual(self.call(CONTENT_LENGTH=None)[0], 411)
        self.store.put.assert_not_called()

    def test_ignored_completion_and_store_failure_are_distinct(self):
        untagged = {"metadata": {"queryId": "external", "queryState": "FINISHED"},
                    "context": {"user": "u", "clientTags": []}, "statistics": {"cpuTime": "1ms"},
                    "endTime": self.sample["endTime"]}
        self.assertEqual(self.call("trino", untagged)[0], 200)
        self.store.put.assert_not_called()
        self.store.put.side_effect = OSError("test")
        with self.assertLogs("uqp.usage_receipts", "ERROR"):
            self.assertEqual(self.call()[0], 503)

    def test_spark_receipt_requires_measured_duration_including_zero(self):
        event = self.sample.copy()
        del event["usageMs"]
        for changes in [{}, {"elapsedMs": -1, "wallTimeMs": "unknown"}]:
            with self.subTest(changes=changes):
                self.assertEqual(self.call(event={**event, **changes})[0], 400)
        self.store.put.assert_not_called()
        self.assertEqual(self.call(event={**event, "wallTimeMs": 0})[0], 204)
        line, = self.store.put.call_args.args
        self.assertEqual(normalize_event(line)["usage_ms"], 0)

    def test_chunked_body_and_limit(self):
        self.assertEqual(self.call(**{"CONTENT_LENGTH": None, "wsgi.input_terminated": True})[0], 204)
        self.app.max_bytes = 16
        self.assertEqual(self.call(**{"CONTENT_LENGTH": None, "wsgi.input_terminated": True})[0], 413)


if __name__ == "__main__":
    unittest.main()
