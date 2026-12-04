import json
import unittest
from datetime import datetime, timezone
from pathlib import Path

from usage_events import RESOURCE_FIELDS, normalize_event


PLATFORM = Path(__file__).resolve().parents[2]
FIXTURE = PLATFORM / "uqp-usage-meter/src/test/resources/trino-query-completed.json"
STAMP = "2026-12-01T23:48:38.721Z"
END = datetime.fromisoformat(STAMP.replace("Z", "+00:00"))


def spark_event(**changes):
    event = {
        "recordType": "COMPLETED", "queryId": "spark-012", "engine": "SPARK",
        "account": "alice", "resourceGroup": "analytics", "tenant": "north",
        "sparkPool": "pool-a", "cid": "30", "usage": "analytic", "state": "FAILED",
        "usageMs": 3125, "elapsedMs": 9000, "endTime": STAMP, "sql": "private SQL",
    }
    event.update(changes)
    return event


class UsageEventTest(unittest.TestCase):
    def test_real_trino_listener_fixture_preserves_historical_values(self):
        row = normalize_event(FIXTURE.read_bytes())
        self.assertEqual(row, {
            **dict.fromkeys(RESOURCE_FIELDS),
            "query_id": "20261201_234833_00000_c2mui", "backend_query_id": None, "jdbc_trace_id": None, "engine": "TRINO",
            "tenant": None, "cid": "10", "account": "alice", "resource_group": "rg_default",
            "spark_pool": None, "state": "FINISHED", "meter": "cpu", "usage_ms": 1732,
            "entry": "ANALYTIC", "ended_at": END.replace(microsecond=721905),
            "physical_input_rows": 5, "physical_input_bytes": 0,
            "processed_input_rows": 5, "processed_input_bytes": 0,
            "output_rows": 1, "output_bytes": 9, "written_rows": 0, "written_bytes": 0,
            "cpu_ms": 1732, "wall_ms": 4696, "queued_ms": 10, "execution_ms": 4488,
            "peak_user_memory_bytes": 1048848, "spilled_bytes": 0,
        })

    def test_trino_failure_is_charged_using_last_governed_tags(self):
        p = json.loads(FIXTURE.read_bytes())["eventPayload"]
        p["metadata"]["queryState"] = "FAILED"
        p["context"]["clientTags"].extend(["uqp.tenant=finance", "uqp.rg=trusted"])
        for cpu, expected in [("24000.000000000", 24000000), ("0.000500000", 1),
                              ("2.50s", 2500), ("0.8ms", 1), ("1d", 86400000),
                              ("pt1.5s", 1500), ("PT2H", 7200000), ("0", 0)]:
            with self.subTest(cpu=cpu):
                p["statistics"]["cpuTime"] = cpu
                row = normalize_event(json.dumps(p))
                self.assertEqual((row["usage_ms"], row["tenant"], row["resource_group"],
                                  row["state"]), (expected, "finance", "trusted", "FAILED"))

    def test_adapter_counts_failed_queries_and_projects_no_sensitive_fields(self):
        row = normalize_event(json.dumps(spark_event()))
        self.assertEqual(row, {
            **dict.fromkeys(RESOURCE_FIELDS),
            "query_id": "spark-012", "backend_query_id": None, "jdbc_trace_id": None, "engine": "SPARK", "account": "alice",
            "resource_group": "analytics", "spark_pool": "pool-a", "tenant": "north",
            "cid": "30", "state": "FAILED", "meter": "spark", "usage_ms": 3125,
            "ended_at": END, "entry": "ANALYTIC", "wall_ms": 9000,
        })

    def test_legacy_adapter_aliases_and_order_of_fallbacks(self):
        p = {"eventType": "COMPLETED", "queryId": "old", "user": "owner",
             "resourceGroup": "rg", "engine": "spark", "dataSource": 52,
             "timestamp": 1796168918721, "usageMs": 0, "sparkExecTimeMs": "1.5",
             "elapsedMs": "8", "wallTimeMs": 15}
        row = normalize_event(json.dumps(p))
        self.assertEqual((row["tenant"], row["state"], row["cid"], row["account"],
                          row["usage_ms"], row["ended_at"]), (None, None, "52", "owner", 2, END))

    def test_resource_observations_on_unmetered_engines_and_serving_entries(self):
        for engine in ("MYSQL", "DORIS", "CLICKHOUSE"):
            for entry in ("analytic", "serving"):
                with self.subTest(engine=engine, entry=entry):
                    e = spark_event(engine=engine, usage=entry, resourceGroup=None, backendQueryId="backend-123",
                                    rows=7, bytes=48, queuedMs=3, usageMs=None)
                    if engine in ("MYSQL", "DORIS"):
                        e["jdbcTraceId"] = "trace-123"
                    row = normalize_event(json.dumps(e))
                    self.assertEqual((row["engine"], row["entry"], row["resource_group"], row["meter"],
                                      row["usage_ms"]), (engine, entry.upper(), None, None, None))
                    self.assertEqual(row["backend_query_id"], "backend-123")
                    self.assertEqual(row["jdbc_trace_id"], "trace-123" if engine in ("MYSQL", "DORIS") else None)
                    self.assertEqual((row["adapter_result_rows"], row["adapter_result_bytes"],
                                      row["wall_ms"], row["queued_ms"]), (7, 48, 9000, 3))
                    for unknown in ("physical_input_rows", "output_bytes", "cpu_ms", "execution_ms"):
                        self.assertIsNone(row[unknown])
        for e in (spark_event(usage="serving"), spark_event(workload="SERVING"), spark_event(resourceGroup="")):
            row = normalize_event(json.dumps(e))
            self.assertIsNone(row["meter"])
            self.assertIsNone(row["usage_ms"])
        p = json.loads(FIXTURE.read_bytes())["eventPayload"]
        p["context"]["clientTags"] = ["uqp.wl=SERVING", "uqp.ds=11"]
        row = normalize_event(json.dumps(p))
        self.assertEqual((row["entry"], row["cid"], row["resource_group"], row["meter"], row["usage_ms"],
                          row["cpu_ms"], row["output_rows"]), ("SERVING", "11", None, None, None, 1732, 1))

    def test_unrelated_trino_and_noncompletion_events_are_excluded(self):
        for event in [{"recordType": "SUBMITTED", "queryId": "q", "engine": "SPARK"},
                      {"recordType": "REJECTED", "engine": "SPARK"}]:
            with self.subTest(event=event):
                self.assertIsNone(normalize_event(json.dumps(event)))
        p = json.loads(FIXTURE.read_bytes())["eventPayload"]
        for tags in ([], ["client=abc"], ["uqp.wl=SERVING"], ["uqp.ds=10"]):
            p["context"]["clientTags"] = tags
            self.assertIsNone(normalize_event(json.dumps(p)))

    def test_spark_scan_and_adapter_result_measurements_remain_distinct(self):
        row = normalize_event(json.dumps(spark_event(rows=1, bytes=6, sparkScanOutputRows=40,
                                                    sparkScanFileBytes=812, sparkObservedStageInputBytes=910,
                                                    sparkExecutorCpuMs=99, sparkTaskInputBytes=111,
                                                    sparkTaskInputRows=5,
                                                    queuedMs=0)))
        self.assertEqual((row["adapter_result_rows"], row["adapter_result_bytes"],
                          row["spark_scan_output_rows"], row["spark_scan_file_bytes"], row["queued_ms"]),
                         (1, 6, 40, 812, 0))
        self.assertEqual(row["spark_observed_stage_input_bytes"], 910)
        for absent in ("physical_input_rows", "physical_input_bytes", "output_rows", "cpu_ms",
                       "spark_executor_cpu_ms", "spark_task_input_bytes", "spark_task_input_rows"):
            self.assertIsNone(row[absent])
        with self.assertRaisesRegex(ValueError, "non-Spark"):
            normalize_event(json.dumps(spark_event(engine="DORIS", sparkObservedStageInputBytes=4)))

    def test_native_counters_are_nonnegative_exact_and_fit_iceberg_bigint(self):
        for value in ((1 << 63) - 1, str((1 << 63) - 1), 0, "0", 7.0):
            self.assertEqual(normalize_event(json.dumps(spark_event(rows=value)))["adapter_result_rows"], int(value))
        for value in (1 << 63, -1, True, 0.1, "no measurement", [], {}, "1.5"):
            with self.subTest(value=value), self.assertRaisesRegex(ValueError, "BIGINT rows"):
                normalize_event(json.dumps(spark_event(rows=value)))
        with self.assertRaisesRegex(ValueError, "queuedMs"):
            normalize_event(json.dumps(spark_event(queuedMs=-1)))
        p = json.loads(FIXTURE.read_bytes())["eventPayload"]
        p["statistics"]["wallTime"] = "abc"
        with self.assertRaisesRegex(ValueError, "wallTime"):
            normalize_event(json.dumps(p))

    def test_fallback_time_is_deterministic_and_utc(self):
        event = spark_event(endTime="bad", recordTime="2026-12-02T07:48:38.721+08:00")
        self.assertEqual(normalize_event(json.dumps(event))["ended_at"], END)
        event.pop("recordTime")
        self.assertEqual(normalize_event(json.dumps(event), fallback_timestamp=END)["ended_at"], END)
        self.assertEqual(normalize_event(json.dumps(event), 1796168918721)["ended_at"], END)
        self.assertEqual(normalize_event(json.dumps(event), 1000)["ended_at"],
                         datetime(1970, 1, 1, 0, 0, 1, tzinfo=timezone.utc))
        with self.assertRaises(ValueError):
            normalize_event(json.dumps(event))

    def test_bad_charge_is_not_mislabeled_as_zero_or_nonbillable(self):
        for value in [None, True, "350MS", "-1", "1e999999999"]:
            p = json.loads(FIXTURE.read_bytes())["eventPayload"]
            p["statistics"]["cpuTime"] = value
            with self.subTest(value=value), self.assertRaises(ValueError):
                normalize_event(json.dumps(p))
        for event in [spark_event(account=""), spark_event(queryId=""), {},
                      {"eventPayload": []}, spark_event(engine="SPRAK"),
                      spark_event(recordType="COMPLETD")]:
            with self.subTest(event=event), self.assertRaises(ValueError):
                normalize_event(json.dumps(event))

    def test_zeros_and_old_dates_survive_archival(self):
        event = spark_event(usageMs=0, elapsedMs=0, endTime="2000-01-01T00:00:00Z")
        row = normalize_event(json.dumps(event))
        self.assertEqual(row["usage_ms"], 0)
        self.assertEqual(row["ended_at"], datetime(2000, 1, 1, tzinfo=timezone.utc))

    def test_spark_duration_requires_at_least_one_valid_measurement(self):
        event = spark_event()
        del event["usageMs"], event["elapsedMs"]
        for values in [{}, {"usageMs": None, "sparkExecTimeMs": True},
                       {"usageMs": -1, "sparkExecTimeMs": "-0.2", "elapsedMs": "NaN",
                        "wallTimeMs": "1e99999"}]:
            with self.subTest(values=values), self.assertRaisesRegex(ValueError, "valid Spark duration"):
                normalize_event(json.dumps({**event, **values}))

    def test_spark_duration_preserves_zero_and_prefers_first_positive(self):
        event = spark_event()
        del event["usageMs"], event["elapsedMs"]
        for values, expected in [
            ({"usageMs": -1, "sparkExecTimeMs": "0"}, 0),
            ({"wallTimeMs": "0.2"}, 0),
            ({"usageMs": "bad", "sparkExecTimeMs": 0, "elapsedMs": "2.5", "wallTimeMs": 12}, 3),
            ({"usageMs": 1, "sparkExecTimeMs": 2, "elapsedMs": 3, "wallTimeMs": 4}, 1),
        ]:
            with self.subTest(values=values):
                self.assertEqual(normalize_event(json.dumps({**event, **values}))["usage_ms"], expected)


if __name__ == "__main__":
    unittest.main()
