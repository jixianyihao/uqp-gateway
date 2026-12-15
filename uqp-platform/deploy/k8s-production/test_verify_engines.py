import io
import json
import os
import subprocess
import unittest
from pathlib import Path
from unittest.mock import patch

import verify_engines as verify


class EngineVerificationTest(unittest.TestCase):
    def setUp(self):
        self.probes = {"TRINO": [{"catalog": name, "sql": "read fixture", "expect": {"v": name}}
                                 for name in ("tpch", "legacy", "wrong", "mysql")]}

    def test_example_uses_only_native_catalogs_by_default(self):
        probes = verify.load_probes(Path(__file__).with_name("engine-probes.example.json"))
        rows = [{"Catalog": "tpch", "Engine": "TRINO"}, {"Catalog": "mysql", "Engine": "TRINO"}]
        replies = [(rows, "directory")] + [([p["expect"]], "query-" + p["catalog"]) for p in probes["TRINO"]]
        with patch.object(verify, "query", side_effect=replies) as query:
            report = verify.run(probes, ["bd-cli"], "https://gateway", 1)
        self.assertTrue(report["passed"])
        self.assertEqual([c.args[-1] for c in query.call_args_list[1:]], ["tpch", "mysql"])
        self.assertEqual([r["engine"] for r in report["checks"]], ["TRINO", "TRINO"])

    def test_reject_legacy_gateway_engines_and_empty_catalog_list(self):
        for probes in ({"TRINO": []}, dict(self.probes, MYSQL={}), dict(self.probes, SPARK={"catalog": "c30"})):
            with patch.object(Path, "read_text", return_value=json.dumps(probes)), self.assertRaises(ValueError):
                verify.load_probes(Path("probes.json"))

    def test_misrouted_catalog_and_wrong_payload_do_not_hide_other_results(self):
        def execute(cli, server, sql, timeout, catalog=None):
            if catalog is None:
                rows = [{"Catalog": p["catalog"], "Engine": "TRINO"} for p in self.probes["TRINO"]]
                rows[1]["Engine"] = "MYSQL"
                return rows, "directory"
            self.assertNotEqual(catalog, "legacy")
            value = "unexpected" if catalog == "wrong" else catalog
            return [{"v": value}], "query-" + catalog

        with patch.object(verify, "query", side_effect=execute):
            report = verify.run(self.probes, ["bd-cli"], "https://gateway", 1)
        self.assertFalse(report["passed"])
        self.assertEqual([r["passed"] for r in report["checks"]], [True, False, False, True])
        self.assertEqual(report["checks"][-1]["queryId"], "query-mysql")

    def test_old_gateway_one_column_directory_fails(self):
        with patch.object(verify, "query", return_value=([{"Catalog": "tpch"}], "directory")):
            with self.assertRaisesRegex(ValueError, "Catalog and Engine"):
                verify.run(self.probes, ["bd-cli"], "https://gateway", 1)

    def test_truncated_data_and_failed_exit_are_never_accepted(self):
        for status, truncated, engine in [(0, True, "TRINO"), (1, False, "TRINO"), (0, False, "MYSQL")]:
            with self.subTest(status=status, truncated=truncated, engine=engine):
                output = '{"v":1}\n' + json.dumps({"queryId": "example", "rowCount": 1, "truncated": truncated,
                                                 "engine": engine, "cid": "10"})
                process = subprocess.CompletedProcess([], status, output, "")
                with patch.object(subprocess, "run", return_value=process), self.assertRaises(ValueError):
                    verify.query(["bd-cli"], "https://gateway", "read fixture", 1, "catalog")

    @patch.dict(os.environ, {"BD_CLI_WORKSPACE_URL": "https://workspace", "UQP_WORKSPACE_SESSION": "fixture"}, clear=True)
    @patch("verify_engines.http.client.HTTPSConnection")
    def test_spark_only_uses_workspace_and_verifies_the_direct_channel(self, connection):
        probes = verify.load_probes(Path(__file__).with_name("engine-probes.example.json"))
        reply = {"id": "spark-1", "engine": "SPARK", "channel": "DIRECT_SPARK_CONNECT", "status": "SUCCEEDED",
                 "columns": [{"name": "row_count"}], "rows": [[6]], "rowCount": 1, "truncated": False}
        response = connection.return_value.getresponse.return_value
        response.status = 200
        response.read.return_value = json.dumps(reply)
        with patch.object(verify, "query") as query, patch.object(verify.sys, "stdout", io.StringIO()), \
                patch.object(verify.sys, "argv", ["verify_engines", "example.json", "--spark"]), \
                patch.object(verify, "load_probes", return_value=probes):
            self.assertEqual(verify.main(), 0)
            query.assert_not_called()
        method, path, body, headers = connection.return_value.request.call_args.args
        self.assertEqual((method, path), ("POST", "/ws/api/v1/spark/execute"))
        self.assertIs(json.loads(body)["readOnly"], True)
        self.assertEqual(headers["Origin"], "https://workspace")
        self.assertEqual(headers["Cookie"], "uqp_workspace_session=fixture")
        for change in ({"channel": "TRINO"}, {"truncated": True}, {"rows": [[5]]}, {"status": "FAILED"}):
            response.read.return_value = json.dumps(dict(reply, **change))
            with self.subTest(change=change), self.assertRaises(ValueError):
                verify.run_spark(probes, 5)


if __name__ == "__main__":
    unittest.main()
