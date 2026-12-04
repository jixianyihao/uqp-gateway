"""Run against a dedicated, disposable receipt service and bucket (no Kafka)."""
import hashlib
import json
import os
import unittest
from contextlib import closing
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import Request, urlopen
from uuid import uuid4


@unittest.skipUnless(os.environ.get("UQP_RECEIPT_E2E_URL"), "requires a dedicated integration endpoint and S3 credentials")
class RealStorageTest(unittest.TestCase):
    @unittest.skipUnless(os.environ.get("UQP_RECEIPT_E2E_SCRATCH_PREFIX"), "requires a disposable prefix outside reconciliation")
    def test_storage_operations_and_conflicts(self):
        import boto3
        from botocore.exceptions import ClientError
        from receipt_app import ReceiptConflictError, S3ReceiptStore
        bucket = os.environ["UQP_RECEIPT_BUCKET"]
        scratch = os.environ["UQP_RECEIPT_E2E_SCRATCH_PREFIX"].strip("/")
        landing = os.environ["UQP_RECEIPT_PREFIX"].strip("/") + "/" + os.environ["UQP_RECEIPT_SOURCE_ID"]
        self.assertTrue(scratch and not (scratch + "/").startswith(landing + "/"),
                        "keep invalid fixture objects outside the archive input")
        directory = f"{scratch}/{uuid4().hex}"
        client = boto3.client("s3")
        operations = []
        client.meta.events.register("before-call.s3", lambda model, **kwargs: operations.append(model.name))
        store = S3ReceiptStore(client, bucket, directory)
        line = b'{"fixture":true}\n'
        key = directory + "/" + hashlib.sha256(line).hexdigest() + ".jsonl"
        store.put(line)
        self.assertEqual(operations, ["GetObject", "PutObject"])
        operations.clear()
        store.put(line)
        self.assertEqual(operations, ["GetObject"])

        # Simulate a privileged external writer corrupting one isolated fixture key.
        client.put_object(Bucket=bucket, Key=key, Body=b"conflicting bytes")
        operations.clear()
        with self.assertRaises(ReceiptConflictError):
            store.put(line)
        self.assertEqual(operations, ["GetObject"])
        with client.get_object(Bucket=bucket, Key=key)["Body"] as body:
            self.assertEqual(body.read(), b"conflicting bytes")

        # The preflight GET is correctly signed. Only the subsequent PUT is denied.
        def invalidate_signature(request, **kwargs):
            header = request.headers["Authorization"]
            request.headers["Authorization"] = header[:-64] + b"0" * 64
        client.meta.events.register("before-send.s3.PutObject", invalidate_signature)
        other = b'{"fixture":"denied write"}\n'
        operations.clear()
        with self.assertRaises(ClientError) as denied:
            store.put(other)
        self.assertEqual(denied.exception.response["ResponseMetadata"]["HTTPStatusCode"], 403)
        self.assertEqual(operations, ["GetObject", "PutObject"])
        other_key = directory + "/" + hashlib.sha256(other).hexdigest() + ".jsonl"
        with self.assertRaises(ClientError) as missing:
            client.head_object(Bucket=bucket, Key=other_key)
        self.assertEqual(missing.exception.response["ResponseMetadata"]["HTTPStatusCode"], 404)

    def roundtrip(self, event):
        import boto3
        from receipt_app import receipt_line
        from usage_events import normalize_event
        raw = json.dumps(event).encode("utf-8")
        token = Path(os.environ["UQP_RECEIPT_ADAPTER_TOKEN_FILE"]).read_text().strip()
        endpoint = os.environ["UQP_RECEIPT_E2E_URL"].rstrip("/") + "/v1/receipts/adapter"
        def post(bearer):
            req = Request(endpoint, data=raw, headers={"Authorization": "Bearer " + bearer, "Content-Type": "application/json"})
            try:
                with urlopen(req, timeout=15) as resp:
                    return resp.status
            except HTTPError as exc:
                status = exc.code
                exc.close()
                return status
        self.assertEqual(post("wrong"), 401)
        self.assertEqual(post(token), 204)
        self.assertEqual(post(token), 204)
        expected = receipt_line(raw, "adapter")
        prefix = os.environ["UQP_RECEIPT_PREFIX"].strip("/") + "/" + os.environ["UQP_RECEIPT_SOURCE_ID"]
        key = f"{prefix}/{hashlib.sha256(expected).hexdigest()}.jsonl"
        with closing(boto3.client("s3").get_object(Bucket=os.environ["UQP_RECEIPT_BUCKET"], Key=key)["Body"]) as body:
            line = body.read()
        self.assertEqual(line, expected)
        row = normalize_event(line)
        self.assertEqual(row, normalize_event(raw))
        return key, line, row

    def test_independent_completion_durable_and_idempotent(self):
        qid = "receipt-e2e-" + uuid4().hex
        event = {
            "recordType": "COMPLETED", "queryId": qid, "engine": "SPARK", "state": "FAILED",
            "account": "fixture", "tenant": "fixture-tenant", "cid": "302", "resourceGroup": "receipt-rg",
            "sparkPool": "receipt-pool", "usageMs": 779, "endTime": "2026-11-01T00:12:34.123Z",
            "sql": "sensitive fixture", "errorMessage": "sensitive failure",
        }
        key, line, _ = self.roundtrip(event)
        self.assertNotIn(b"sensitive", line)
        print(json.dumps({"queryId": qid, "receiptKey": key, "bytes": len(line), "usageMs": 779,
                          "wrongAuth": 401, "initialWrite": 204, "duplicateWrite": 204, "independentS3Get": True}))

    @unittest.skipUnless(os.environ.get("UQP_RECEIPT_E2E_COMPLETIONS"), "requires native JDBC completion JSONL")
    def test_jdbc_resource_completions(self):
        records = []
        with Path(os.environ["UQP_RECEIPT_E2E_COMPLETIONS"]).open(encoding="utf-8-sig") as stream:
            for native in stream:
                event = json.loads(native)
                key, line, row = self.roundtrip(event)
                projected = json.loads(line)
                self.assertNotIn("sql", projected)
                self.assertNotIn("errorMessage", projected)
                self.assertIsNone(row["usage_ms"])
                self.assertEqual(row["adapter_result_rows"], event["rows"])
                self.assertEqual(row["adapter_result_bytes"], event["bytes"])
                records.append({"key": key, **{k: row[k] for k in
                                ("engine", "entry", "query_id", "backend_query_id", "jdbc_trace_id", "state", "adapter_result_rows",
                                 "adapter_result_bytes", "wall_ms", "queued_ms", "usage_ms")}})
        self.assertTrue(records)
        self.assertLessEqual({r["engine"] for r in records}, {"MYSQL", "DORIS", "CLICKHOUSE"})
        print(json.dumps({"jdbcResourceReceipts": records, "wrongAuth": 401, "initialWrite": 204,
                          "duplicateWrite": 204, "independentS3Get": True}))

    @unittest.skipUnless(os.environ.get("UQP_RECEIPT_E2E_SPARK_COMPLETION"), "requires native Spark scan completion")
    def test_spark_resource_completion(self):
        path = Path(os.environ["UQP_RECEIPT_E2E_SPARK_COMPLETION"])
        event = json.loads(path.read_text(encoding="utf-8-sig"))
        key, _, row = self.roundtrip(event)
        self.assertEqual(row["engine"], "SPARK")
        pairs = {"spark_scan_output_rows": "sparkScanOutputRows", "spark_scan_file_bytes": "sparkScanFileBytes",
                 "spark_observed_stage_input_bytes": "sparkObservedStageInputBytes",
                 "adapter_result_rows": "rows", "adapter_result_bytes": "bytes", "usage_ms": "usageMs"}
        for metric, field in pairs.items():
            self.assertEqual(row[metric], event[field])
        print(json.dumps({"sparkResourceReceipt": {"key": key, "query_id": row["query_id"],
                                                   **{metric: row[metric] for metric in pairs}},
                          "duplicateWrite": 204, "independentS3Get": True}))


if __name__ == "__main__":
    unittest.main()
