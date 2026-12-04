"""Run under spark-submit with an isolated Iceberg namespace and one trusted Spark Connect app log."""

import argparse
import json
from pathlib import Path

from pyspark.sql import SparkSession

from spark_task_profile import FIELDS, enrich_profiles
from usage_archive import ensure_table, jsonl_source, merge_rows, table_name


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--table", required=True, type=table_name)
    cli.add_argument("--source-id", required=True)
    cli.add_argument("--cid", required=True)
    cli.add_argument("--event-log", required=True)
    cli.add_argument("--completion", required=True)
    cli.add_argument("--query-id", required=True)
    cli.add_argument("--expected", required=True, nargs=3, type=int, metavar=("CPU_MS", "INPUT_ROWS", "INPUT_BYTES"))
    cli.add_argument("--evidence", required=True, type=Path)
    args = cli.parse_args()
    spark = SparkSession.builder.appName("spark-task-acceptance").getOrCreate()
    try:
        spark.sql("SET spark.sql.session.timeZone=UTC")
        from pyspark.sql import functions as F
        spark.sql("CREATE NAMESPACE IF NOT EXISTS " + args.table.rsplit(".", 1)[0])
        if spark.catalog.tableExists(args.table):
            raise ValueError("test requires a fresh, isolated target table")
        ensure_table(spark, args.table)
        merge_rows(jsonl_source(spark.read, args.completion), args.source_id, args.table)

        def read():
            rows = (spark.table(args.table).filter(F.col("query_id") == args.query_id)
                    .select("engine", "cid", "account", "tenant", "usage_ms", "adapter_result_rows",
                            "adapter_result_bytes", "spark_scan_file_bytes", *FIELDS).collect())
            assert len(rows) == 1
            return rows[0].asDict()

        before = read()
        assert [before[n] for n in FIELDS] == [None, None, None]
        cid = args.cid
        args.cid = "another-cid"
        enrich_profiles(spark, args)
        assert before == read()
        args.cid = cid
        enrich_profiles(spark, args)
        after = read()
        assert [after[n] for n in FIELDS] == args.expected
        assert {**before, **dict(zip(FIELDS, args.expected))} == after
        enrich_profiles(spark, args)
        assert after == read()
        args.evidence.write_text(json.dumps({
            "query_id": args.query_id, "source_id": args.source_id,
            "before": before, "after_replay": after, "wrong_cid_did_not_match": True,
            "spark_version": spark.version, "iceberg_replay_idempotent": True,
        }, indent=2) + "\n", encoding="utf-8")
    finally:
        spark.stop()


if __name__ == "__main__":
    main()
