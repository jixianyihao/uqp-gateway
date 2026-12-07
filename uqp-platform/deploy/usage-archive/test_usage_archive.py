import argparse
import contextlib
import io
import json
import os
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, patch

import yaml

from usage_archive import (bind_checkpoint, checkpoint_identity, ensure_table, kafka_security, load_profile_plan,
                           normalize_records, parse_args, run_available, stage_cpu_history_sql)
from usage_events import JDBC_PROFILE_FIELDS, normalize_event


class ArchiveArgumentsTest(unittest.TestCase):
    def test_companion_has_separate_source_checkpoint_and_table(self):
        common = ["--table", "ice.audit.usage", "--source-id", "prod", "--bootstrap-servers", "broker",
                  "--checkpoint", "s3a://state/history"]
        target = ["--stage-cpu-table", "ice.audit.cpu", "--stage-cpu-checkpoint", "s3a://state/cpu"]
        baseline = parse_args(["kafka", *common])
        active = parse_args(["kafka", *common, *target])
        self.assertEqual(checkpoint_identity(baseline), checkpoint_identity(active))
        for extra in (["--stage-cpu-table", "ice.audit.cpu"], [*target, "--stage-cpu-table", "ice.audit.usage"],
                      [*target, "--stage-cpu-checkpoint", "s3a://state/history/cpu"],
                      [*target, "--stage-cpu-checkpoint", "s3a://state/other/../history"],
                      [*target, "--stage-cpu-topic", "uqp-audit-adapter"]):
            with self.subTest(extra=extra), contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
                parse_args(["kafka", *common, *extra])
        standalone = parse_args(["spark-stage-cpu", *common, "--spark-pool", "pool-a"])
        self.assertEqual(standalone.topics, "uqp-spark-stage-cpu")
        self.assertEqual(checkpoint_identity(standalone)["spark_pool"], "pool-a")
        with contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
            parse_args(["spark-stage-cpu", *common, "--topic", "uqp-cpu,uqp-audit-adapter"])

    def test_stage_cpu_companion_can_run_after_committed_completions(self):
        args = parse_args(["kafka", "--table", "ice.audit.h", "--source-id", "prod", "--bootstrap-servers", "broker",
                           "--checkpoint", "/history", "--stage-cpu-table", "ice.audit.cpu",
                           "--stage-cpu-checkpoint", "/cpu", "--stage-cpu-pool", "pool-a"])
        with patch("usage_archive.bind_checkpoint"), patch("usage_archive.ensure_table"), \
                patch("usage_archive.archive_available"), patch("usage_archive.run_stage_cpu") as consume:
            run_available(Mock(), args)
        cpu = consume.call_args.args[1]
        self.assertEqual((cpu.table, cpu.topics, cpu.checkpoint, cpu.spark_pool),
                         ("`ice`.`audit`.`cpu`", "uqp-spark-stage-cpu", "/cpu", "pool-a"))
        self.assertEqual((args.mode, args.checkpoint), ("kafka", "/history"))

    def test_cpu_report_identifiers_are_validated(self):
        query = stage_cpu_history_sql("ice.audit.h", "`ice`.`audit`.`cpu`")
        self.assertIn("FROM `ice`.`audit`.`h` h", query)
        self.assertIn("JOIN `ice`.`audit`.`cpu` p", query)
        with self.assertRaisesRegex(argparse.ArgumentTypeError, "catalog"):
            stage_cpu_history_sql("ice.audit.h", "ice.audit.cpu; DROP TABLE h")

    def test_repair_and_live_writer_use_same_table_identity(self):
        common = ["--table", "lake.audit.usage", "--source-id", "prod-a"]
        kafka = parse_args(["kafka", *common, "--bootstrap-servers", "broker:9092",
                            "--checkpoint", "s3a://audit/state", "--reconcile-dir", "s3a://audit/repairs"])
        repair = parse_args(["reconcile", *common, "--input", "/data/events.jsonl"])
        self.assertEqual((kafka.table, kafka.source_id), (repair.table, repair.source_id))
        self.assertEqual(kafka.table, "`lake`.`audit`.`usage`")
        self.assertEqual(kafka.topics, "uqp-audit-trino,uqp-audit-adapter")
        self.assertEqual(kafka.max_files, 1000)

    def test_reject_sql_fragments_and_missing_or_negative_batch_limits(self):
        valid = ["kafka", "--bootstrap-servers", "broker:9092", "--source-id", "prod"]
        for extra in [
            ["--table", "lake.ledger.usage;SELECT", "--checkpoint", "/a"],
            ["--table", "lake.ledger.usage"],
            ["--table", "lake.ledger.usage", "--checkpoint", "/a", "--max-offsets", "-1"],
            ["--table", "lake.ledger.usage", "--checkpoint", "/a", "--max-files", "0"],
            ["--table", "lake.ledger.usage", "--checkpoint", "/a", "--max-files", "-1"],
        ]:
            with self.subTest(extra=extra), contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
                parse_args(valid + extra)

    def test_security_file_cannot_reuse_online_meter_group_or_override_input(self):
        for key in ("kafka.group.id", "kafka.bootstrap.servers", "subscribe", "startingOffsets"):
            with self.subTest(key=key), patch.object(Path, "read_text", return_value=json.dumps({key: "bad"})):
                with self.assertRaisesRegex(ValueError, "Kafka options"):
                    kafka_security(Path("mounted-secret"))
        options = {"kafka.security.protocol": "SASL_SSL", "kafka.ssl.truststore.location": "/etc/ca"}
        with patch.object(Path, "read_text", return_value=json.dumps(options)):
            self.assertEqual(kafka_security(Path("mounted-secret")), options)

    def test_jdbc_profile_requires_the_engine_and_cid(self):
        command = ["jdbc-profile", "--source-id", "prod", "--table", "lake.audit.usage",
                   "--input", "s3a://ops/engine-log"]
        for missing_or_invalid in (["--engine", "DORIS"], ["--cid", "47"], ["--cid", "47", "--engine", "SPARK"]):
            with self.subTest(extra=missing_or_invalid), contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
                parse_args(command + missing_or_invalid)
        for engine in ("MYSQL", "DORIS", "CLICKHOUSE"):
            profile = parse_args(command + ["--cid", "47", "--engine", engine])
            self.assertEqual((profile.engine, profile.cid, profile.source_id), (engine, "47", "prod"))

    def test_adapter_events_cannot_supply_native_jdbc_scan_metrics(self):
        for engine in ("MYSQL", "DORIS", "CLICKHOUSE"):
            raw = {"recordType": "COMPLETED", "queryId": "q", "engine": engine, "account": "a",
                   "endTime": "2026-12-04T00:00:00Z", "rows": 2, **dict.fromkeys(JDBC_PROFILE_FIELDS, 999)}
            row = normalize_event(json.dumps(raw))
            self.assertEqual(row["adapter_result_rows"], 2)
            for field in JDBC_PROFILE_FIELDS:
                self.assertIsNone(row[field])

    def test_only_mysql_and_doris_can_report_a_jdbc_trace(self):
        raw = {"recordType": "COMPLETED", "queryId": "q", "account": "a", "endTime": "2026-12-04T00:00:00Z"}
        for engine in ("SPARK", "CLICKHOUSE"):
            with self.assertRaisesRegex(ValueError, "jdbcTraceId"):
                normalize_event(json.dumps({**raw, "engine": engine, "jdbcTraceId": "ref"}))
        with self.assertRaisesRegex(ValueError, "jdbcTraceId"):
            normalize_event(json.dumps({"metadata": {}, "context": {}, "jdbcTraceId": "ref"}))
        with self.assertRaisesRegex(ValueError, "jdbcTraceId"):
            normalize_event(json.dumps({**raw, "engine": "MYSQL", "jdbcTraceId": 123}))

    def test_spark_profile_accepts_a_completed_application_event_log(self):
        command = ["spark-task-profile", "--source-id", "prod", "--table", "lake.audit.usage", "--cid", "30"]
        with contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
            parse_args(command)
        args = parse_args(command + ["--event-log", "s3a://ops/logs/app-001"])
        self.assertEqual((args.mode, args.cid, args.event_log), ("spark-task-profile", "30", "s3a://ops/logs/app-001"))

    def test_unrecognized_target_is_never_migrated(self):
        for marker in (None, {"value": "3"}, {"value": "no such property"}):
            with self.subTest(marker=marker):
                spark = Mock()
                spark.sql.return_value.first.return_value = marker
                with self.assertRaisesRegex(ValueError, "supported UQP"):
                    ensure_table(spark, "`ice`.`audit`.`usage`")
                statements = [call.args[0] for call in spark.sql.call_args_list]
                self.assertFalse(any(sql.startswith("ALTER") for sql in statements))

    def test_checkpoint_binds_stream_sources_and_target_without_recording_endpoints(self):
        common = ["kafka", "--source-id", "prod", "--table", "lake.audit.usage",
                  "--bootstrap-servers", "broker:9092,other:9092", "--checkpoint", "/state",
                  "--topics", "trino,spark", "--reconcile-dir", "s3a://private-receipts/platform"]
        baseline = checkpoint_identity(parse_args(common))
        self.assertNotIn("private-receipts", json.dumps(baseline))
        self.assertNotIn("broker:9092", json.dumps(baseline))
        for change in (["--source-id", "new"], ["--table", "lake.audit.other"],
                       ["--topics", "test,spark"], ["--reconcile-dir", "/elsewhere"],
                       ["--bootstrap-servers", "new:9092"]):
            with self.subTest(change=change):
                self.assertNotEqual(checkpoint_identity(parse_args(common + change)), baseline)
        reordered = common + ["--topics", "spark,trino", "--bootstrap-servers", "other:9092,broker:9092"]
        self.assertEqual(checkpoint_identity(parse_args(reordered)), baseline)
        reduced = parse_args(common + ["--max-files", "8"])
        self.assertEqual(reduced.max_files, 8)
        self.assertEqual(checkpoint_identity(reduced), baseline)
        quarantined = parse_args(common + ["--quarantine-malformed"])
        self.assertTrue(quarantined.quarantine_malformed)
        self.assertEqual(checkpoint_identity(quarantined), baseline)
        repair = parse_args(["reconcile", "--source-id", "prod", "--table", "lake.audit.usage",
                             "--input", "/data", "--quarantine-malformed"])
        self.assertTrue(repair.quarantine_malformed)

    def test_normalize_records_strict_by_default_and_quarantines_when_enabled(self):
        good = json.dumps({
            "recordType": "COMPLETED", "queryId": "q-ok", "engine": "SPARK", "usage": "analytic",
            "account": "alice", "resourceGroup": "rg", "usageMs": 500, "endTime": "2026-12-04T00:00:00Z",
        })
        poison = '{"recordType":"COMPLETED","queryId":"q-bad","sql":"SELECT secret_col FROM private"}'
        records = [
            SimpleNamespace(value=poison, timestamp_ms=None, location="uqp-audit-adapter/0/10"),
            SimpleNamespace(value=good, timestamp_ms=None, location="uqp-audit-adapter/0/11"),
        ]
        with self.assertRaisesRegex(ValueError, "uqp-audit-adapter/0/10"):
            list(normalize_records(records, "prod"))

        class Counter:
            def __init__(self):
                self.value = 0

            def add(self, n):
                self.value += n

        counter = Counter()
        with self.assertLogs("uqp.usage_archive", "WARNING") as logs:
            rows = list(normalize_records(records, "prod", quarantine_malformed=True, malformed_counter=counter))
        self.assertEqual(len(rows), 1)
        self.assertEqual(rows[0][2], "q-ok")
        self.assertEqual(counter.value, 1)
        self.assertIn("uqp-audit-adapter/0/10", logs.output[0])
        self.assertNotIn("secret_col", logs.output[0])

    def test_bind_checkpoint_uses_atomic_temp_rename_and_cleans_up_partial_writes(self):
        files = {}

        class FakePath:
            def __init__(self, base, child=None):
                self.value = f"{base.value.rstrip('/')}/{child}" if child is not None else str(base)

            def getFileSystem(self, _conf):
                return fs

            def __str__(self):
                return self.value

        class FakeFS:
            def __init__(self):
                self.fail_write = False
                self.fail_rename = False
                self.created = []

            def exists(self, p):
                s = str(p)
                return s in files or any(k.startswith(s.rstrip("/") + "/") for k in files)

            def listStatus(self, p):
                prefix = str(p).rstrip("/") + "/"
                return [k for k in files if k.startswith(prefix)]

            def mkdirs(self, _p):
                return True

            def create(self, p, _overwrite):
                key = str(p)
                self.created.append(key)
                files[key] = bytearray()

                class Stream:
                    def write(_, data):
                        if self.fail_write:
                            raise OSError("disk full")
                        files[key].extend(data)

                    def close(_):
                        pass

                return Stream()

            def rename(self, src, dst):
                if self.fail_rename:
                    return False
                files[str(dst)] = files.pop(str(src))
                return True

            def delete(self, p, _recursive):
                return files.pop(str(p), None) is not None

            def open(self, p):
                data = bytes(files[str(p)])

                class Reader:
                    def close(_):
                        pass

                r = Reader()
                r.data = data
                return r

        fs = FakeFS()
        spark = Mock()
        spark._jvm.org.apache.hadoop.fs.Path = FakePath
        spark._jvm.org.apache.commons.io.IOUtils.toString.side_effect = lambda stream, _cs: stream.data.decode("utf-8")
        args = parse_args(["kafka", "--source-id", "prod", "--table", "lake.audit.usage",
                           "--bootstrap-servers", "broker:9092", "--checkpoint", "/state"])

        # Partial write failure leaves neither a 0-byte marker nor a temp file behind.
        fs.fail_write = True
        with self.assertRaisesRegex(OSError, "disk full"):
            bind_checkpoint(spark, args)
        self.assertEqual(files, {})

        # Failed rename cleans up the temp file and raises OSError.
        fs.fail_write = False
        fs.fail_rename = True
        with self.assertRaisesRegex(OSError, "commit archive identity"):
            bind_checkpoint(spark, args)
        self.assertEqual(files, {})

        # Normal run writes via temp file, renames to marker, and subsequent runs validate it.
        fs.fail_rename = False
        bind_checkpoint(spark, args)
        self.assertEqual(list(files.keys()), ["/state/_uqp_archive_identity.json"])
        self.assertTrue(any("._uqp_archive_identity." in name and name.endswith(".tmp") for name in fs.created))
        bind_checkpoint(spark, args)

    def test_cronjob_manifest_hardening(self):
        cronjob = yaml.safe_load((Path(__file__).resolve().with_name("cronjob.yaml")).read_text(encoding="utf-8"))
        job_spec = cronjob["spec"]["jobTemplate"]["spec"]
        self.assertEqual(job_spec["activeDeadlineSeconds"], 1800)
        pod_spec = job_spec["template"]["spec"]
        self.assertEqual(pod_spec["securityContext"]["fsGroup"], 185)
        volumes = {v["name"]: v for v in pod_spec["volumes"]}
        self.assertEqual(volumes["settings"]["secret"]["defaultMode"], 0o440)
        self.assertEqual(volumes["scratch"]["emptyDir"]["sizeLimit"], "2Gi")


class ProfilePlanTest(unittest.TestCase):
    command = ["kafka", "--source-id", "west", "--table", "ice.audit.usage", "--bootstrap-servers",
               "broker:9092", "--checkpoint", "/state"]

    def test_optional_file_and_cli_override_preserve_checkpoint_identity(self):
        with patch.dict(os.environ, {"UQP_ARCHIVE_PROFILE_PLAN": ""}):
            old = parse_args(self.command)
        self.assertEqual(load_profile_plan(old), [])
        with patch.dict(os.environ, {"UQP_ARCHIVE_PROFILE_PLAN": "/config/default.json"}):
            self.assertEqual(parse_args(self.command).profile_plan, Path("/config/default.json"))
            override = parse_args(self.command + ["--profile-plan", "/config/site.json"])
        self.assertEqual(override.profile_plan, Path("/config/site.json"))
        self.assertEqual(checkpoint_identity(override), checkpoint_identity(old))

    def test_reject_invalid_plan_before_touching_kafka_or_iceberg(self):
        args = parse_args(self.command + ["--profile-plan", "bad.json"])
        entry = {"engine": "MYSQL", "cid": "5", "input": "/window"}
        bad = ["[", "{}", json.dumps([entry, {**entry, "table": "other"}]), json.dumps([{**entry, "source_id": "other"}]),
               json.dumps([{**entry, "cid": 5}]), json.dumps([{**entry, "input": " "}]), json.dumps([{**entry, "engine": "TRINO"}])]
        for content in bad:
            with self.subTest(content=content), patch.object(Path, "read_text", return_value=content), \
                    patch("usage_archive.bind_checkpoint") as bind, self.assertRaisesRegex(ValueError, "profile plan"):
                run_available(Mock(), args)
            bind.assert_not_called()

    def test_profile_failure_and_retry_keep_archive_and_profiles_in_order(self):
        args = parse_args(self.command + ["--profile-plan", "site.json"])
        entries = [{"engine": "DORIS", "cid": "5", "input": "/window"},
                   {"engine": "SPARK", "cid": "6", "input": "s3a://audit/closed-app"}]
        spark = Mock()
        stages = []

        def profile(session, job):
            self.assertIs(session, spark)
            self.assertEqual((job.source_id, job.table), (args.source_id, args.table))
            if job.engine == "DORIS":
                self.assertEqual((job.mode, job.cid, job.input), ("jdbc-profile", "5", "/window"))
            else:
                self.assertEqual((job.mode, job.cid, job.event_log), ("spark-task-profile", "6", "s3a://audit/closed-app"))
            stages.append(job.engine)
            if job.engine == "SPARK" and stages.count("SPARK") == 1:
                raise ValueError("source temporarily unavailable")

        with patch.object(Path, "read_text", return_value=json.dumps(entries)), \
                patch("usage_archive.bind_checkpoint") as bind, patch("usage_archive.ensure_table"), \
                patch("usage_archive.archive_available", side_effect=lambda *_: stages.append("consumed")), \
                patch("usage_archive.run_profile", side_effect=profile):
            with self.assertRaisesRegex(RuntimeError, "entry 2 .*SPARK, CID 6") as retry:
                run_available(spark, args)
            self.assertIsInstance(retry.exception.__cause__, ValueError)
            run_available(spark, args)
        self.assertEqual(stages, ["consumed", "DORIS", "SPARK"] * 2)
        self.assertEqual([call.args[1].checkpoint for call in bind.call_args_list], ["/state", "/state"])
        self.assertEqual(spark.catalog.refreshTable.call_count, 4)


if __name__ == "__main__":
    unittest.main()
