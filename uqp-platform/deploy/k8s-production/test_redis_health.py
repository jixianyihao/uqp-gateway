import io
import json
import runpy
import subprocess
import sys
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from unittest.mock import patch


CHECK = Path(__file__).resolve().parents[1] / "examples" / "redis-sentinel" / "check.py"
PRIMARY = "cache-0.cache-headless.example.svc.cluster.local"


class RedisHealthTest(unittest.TestCase):
    def test_each_sentinel_must_report_zero_tilt(self):
        def pod(index):
            return {
                "metadata": {"name": f"cache-{index}"},
                "spec": {
                    "nodeName": f"node-{index}",
                    "containers": [
                        {"name": name, "env": [{"name": "REDIS_TLS", "value": "false"}, {"name": password}]}
                        for name, password in [("redis", "QUOTA_PASSWORD"), ("sentinel", "DISCOVERY_PASSWORD")]
                    ],
                    "volumes": [{"name": name, "emptyDir": {"medium": "Memory"}}
                                for name in ("redis-runtime", "sentinel-runtime")],
                },
            }

        def kubectl(args, *, input, **kwargs):
            status = 0
            if input is None:
                output = json.dumps({"items": [pod(i) for i in range(3)]})
            elif input.startswith("INFO replication"):
                if "cache-0" in args:
                    output = "role:master\nmin_slaves_good_slaves:2"
                else:
                    output = (f"role:slave\nmaster_host:{PRIMARY}\nmaster_link_status:up\n"
                              "master_sync_in_progress:0\nslave_priority:100")
            elif input.startswith("CONFIG GET"):
                output = json.dumps({"save": "", "appendonly": "no", "maxmemory-policy": "noeviction",
                                     "min-replicas-to-write": "1", "min-replicas-max-lag": "5",
                                     "port": "6379", "tls-port": "0", "maxmemory": "1024"})
            elif input.startswith("SENTINEL CKQUORUM"):
                output = json.dumps("OK 3 usable Sentinels")
            elif input.startswith("SENTINEL GET-MASTER-ADDR-BY-NAME"):
                output = json.dumps([PRIMARY, "6379"])
            elif input.startswith("EXISTS"):
                output = "0"
            elif input == "INFO sentinel\n":
                self.assertIn("sentinel", args)
                self.assertIn("--user default", args[-1])
                self.assertIn("$SENTINEL_PASSWORD", args[-1])
                output = "sentinel_tilt:0" if "cache-1" not in args else sentinel_reply
                if output is None:
                    status = 1
            else:
                self.fail(f"Unexpected Redis command {input!r}")
            return subprocess.CompletedProcess(args, status, output, "")

        main = runpy.run_path(str(CHECK))["main"]
        argv = [str(CHECK), "--context", "test", "--namespace", "example", "--release", "cache"]
        cases = [("sentinel_tilt:0", 0), ("sentinel_tilt:1", 1), ("# Sentinel", None),
                 ("sentinel_tilt:invalid", None), (None, None)]
        for sentinel_reply, expected in cases:
            with self.subTest(reply=sentinel_reply), patch.object(subprocess, "run", side_effect=kubectl), \
                    patch.object(sys, "argv", argv), redirect_stdout(io.StringIO()) as out:
                returncode = main()
                report = json.loads(out.getvalue())
                self.assertEqual([p["sentinel_tilt"] for p in report["pods"]], [0, expected, 0])
                self.assertEqual(returncode, 0 if expected == 0 else 1)
                self.assertEqual(report["full_redundancy"], expected == 0)
                if expected == 0:
                    self.assertEqual(report["problems"], [])
                else:
                    self.assertEqual(len(report["problems"]), 1)
                    self.assertRegex(report["problems"][0], r"cache-1: Sentinel .*TILT")


if __name__ == "__main__":
    unittest.main()
