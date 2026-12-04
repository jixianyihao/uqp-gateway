"""Use spark-submit with a pair of real Adapter and native database profile JSONL files."""

import argparse
import json
from pathlib import Path

from pyspark.sql import SparkSession

from jdbc_profile import PROFILE_FIELDS, enrich_profiles
from usage_archive import ensure_table, jsonl_source, merge_rows, parse_args


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--completion", required=True)
    cli.add_argument("--profile", required=True)
    cli.add_argument("--report", required=True)
    opts = cli.parse_args()
    native = json.loads(next(line for line in Path(opts.profile).read_text(encoding="utf-8").splitlines() if line))
    id_field = "backend_query_id" if "backend_query_id" in native else "query_id"
    events = [json.loads(line) for line in Path(opts.completion).read_text(encoding="utf-8").splitlines() if line]
    event, = [row for row in events if row.get("backendQueryId" if id_field == "backend_query_id" else "jdbcTraceId")
              == native[id_field] and row["cid"] == native["cid"]]
    engine = event["engine"]
    fields = PROFILE_FIELDS[engine]
    assert event["backendQueryId" if engine == "CLICKHOUSE" else "jdbcTraceId"] == native[id_field]
    args = parse_args(["jdbc-profile", "--engine", engine, "--source-id", native["source_id"], "--cid", native["cid"],
                       "--table", "ice.audit.profile_probe", "--input", opts.profile])
    spark = SparkSession.builder.getOrCreate()
    try:
        spark.sql("CREATE NAMESPACE IF NOT EXISTS ice.audit")
        ensure_table(spark, args.table)
        selected = Path("/tmp/selected-jdbc-completion.jsonl")
        selected.write_text(json.dumps(event) + "\n")
        merge_rows(jsonl_source(spark.read, str(selected)), args.source_id, args.table)

        def counters():
            table = spark.table(args.table).select("query_id", "meter", "usage_ms", "adapter_result_rows",
                                                  "adapter_result_bytes", *fields)
            row, = table.collect()
            return row.asDict()

        before = counters()
        assert all(before[k] is None for k in fields)
        enrich_profiles(spark, args)
        first = counters()
        assert first["query_id"] == event["queryId"] and first["usage_ms"] is None and first["meter"] is None
        assert first["adapter_result_rows"] == event["rows"] and first["adapter_result_bytes"] == event["bytes"]
        assert all(first[k] == native.get(k) for k in fields)
        enrich_profiles(spark, args)
        assert counters() == first
        measure = fields[0]
        bad = Path("/tmp/disagreeing-jdbc-profile.jsonl")
        bad.write_text(json.dumps({**native, measure: native[measure] + 1}))
        args.input = str(bad)
        try:
            enrich_profiles(spark, args)
        except Exception as exc:
            if f"conflicting {engine} profile" not in str(exc):
                raise
        else:
            raise AssertionError("conflicting native resource overwrote existing measurement")
        assert counters() == first
        unrelated = Path("/tmp/unmatched-jdbc-profile.jsonl")
        unrelated.write_text(json.dumps({**native, id_field: "unrelated-query"}))
        args.input = str(unrelated)
        enrich_profiles(spark, args)
        assert counters() == first
        report = {"passed": True, "engine": engine, "source_id": args.source_id, "cid": args.cid,
                  "matched_id": native[id_field], "before": before, "after": first,
                  "checks": ["replay", "conflicting input rejected", "unrelated query ignored"]}
        Path(opts.report).write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    finally:
        spark.stop()
