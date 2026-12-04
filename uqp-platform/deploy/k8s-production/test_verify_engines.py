import subprocess
import unittest
from unittest.mock import patch

import verify_engines as verify


class EngineVerificationTest(unittest.TestCase):
    def setUp(self):
        self.probes = {engine: {"catalog": engine.lower(), "sql": "read fixture", "expect": {"v": engine}}
                       for engine in verify.ENGINES}

    def test_misrouted_catalog_and_wrong_payload_do_not_hide_other_results(self):
        def execute(cli, server, sql, timeout, catalog=None):
            if catalog is None:
                rows = [{"Catalog": name.lower(), "Engine": name} for name in verify.ENGINES]
                rows[1]["Engine"] = "MYSQL"
                return rows, "directory"
            self.assertNotEqual(catalog, "spark")
            value = "unexpected" if catalog == "mysql" else catalog.upper()
            return [{"v": value}], "query-" + catalog

        with patch.object(verify, "query", side_effect=execute):
            report = verify.run(self.probes, ["bd-cli"], "https://gateway", 1)
        self.assertFalse(report["passed"])
        self.assertEqual([r["passed"] for r in report["checks"]], [True, False, False, True, True])
        self.assertEqual(report["checks"][-1]["queryId"], "query-clickhouse")

    def test_old_gateway_one_column_directory_fails(self):
        with patch.object(verify, "query", return_value=([{"Catalog": "tpch"}], "directory")):
            with self.assertRaisesRegex(ValueError, "Catalog and Engine"):
                verify.run(self.probes, ["bd-cli"], "https://gateway", 1)

    def test_truncated_data_and_failed_exit_are_never_accepted(self):
        for status, truncated in [(0, "true"), (1, "false")]:
            with self.subTest(status=status, truncated=truncated):
                output = '{"v":1}\n{"queryId":"example","rowCount":1,"truncated":' + truncated + '}'
                process = subprocess.CompletedProcess([], status, output, "")
                with patch.object(subprocess, "run", return_value=process), self.assertRaises(ValueError):
                    verify.query(["bd-cli"], "https://gateway", "read fixture", 1, "catalog")


if __name__ == "__main__":
    unittest.main()
