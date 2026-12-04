"""Upgrade a v1 Iceberg ledger in an isolated Kafka/Spark environment and replay both inputs.

Uses the archive image for its Spark/Iceberg/Kafka runtime and mounts the working Python
sources read-only. The default Trino input is a real 484 completed-query fixture; a new raw
Kafka value and its independent HTTP receipt can be supplied with --event and --receipt.
"""
import argparse
from contextlib import ExitStack
from datetime import timezone
import hashlib
import json
from pathlib import Path
import sys
import tempfile
import time
from uuid import uuid4


TABLE = "ice.probe.resources"
SOURCE = "migration-e2e"
TOPIC = "uqp-audit-trino"
ADAPTER_TOPIC = "uqp-audit-adapter"
MARKER = "UQP_RESOURCE_PROOF="
V1_COLUMNS = """source_id STRING NOT NULL, engine STRING NOT NULL, query_id STRING NOT NULL,
tenant STRING, cid STRING, account STRING NOT NULL, resource_group STRING NOT NULL, spark_pool STRING,
state STRING, meter STRING NOT NULL, usage_ms BIGINT NOT NULL, ended_at TIMESTAMP NOT NULL"""


def run_driver():
    from pyspark.sql import SparkSession
    from receipt_app import receipt_line
    from usage_archive import ARCHIVE_VERSION, archive_available, ensure_table, merge_rows, parse_args
    from usage_events import RESOURCE_FIELDS, normalize_event

    spark = SparkSession.builder.getOrCreate()
    spark.sparkContext.setLogLevel("WARN")
    raw = Path("/inputs/trino.json").read_text()
    row = normalize_event(raw)
    assert row["engine"] == "TRINO" and row["meter"] == "cpu"
    # Keep UTC stable across both the Spark driver and the Python workers.
    trino = row["query_id"]
    spark.sql("CREATE NAMESPACE ice.probe")
    spark.sql(f"CREATE TABLE {TABLE} ({V1_COLUMNS}) USING iceberg PARTITIONED BY (days(ended_at)) "
              f"TBLPROPERTIES ('format-version'='2', '{ARCHIVE_VERSION}'='1')")
    old = spark.table(TABLE).schema
    values = {**row, "source_id": SOURCE}
    spark.createDataFrame([tuple(values[col.name] for col in old)], old).writeTo(TABLE).append()
    # An earlier process could have died between ADD COLUMNS, DROP NOT NULL and tagging v2.
    spark.sql(f"ALTER TABLE {TABLE} ADD COLUMNS (physical_input_rows BIGINT)")
    spark.sql(f"ALTER TABLE {TABLE} ALTER COLUMN resource_group DROP NOT NULL")

    def only_trino():
        # foreachBatch commits in its own Spark session; refresh this inspector's cached table.
        spark.catalog.refreshTable(TABLE)
        (one,) = spark.table(TABLE).where("engine = 'TRINO'").collect()
        return one.asDict()

    ensure_table(spark, TABLE)
    ensure_table(spark, TABLE)
    schema = spark.table(TABLE).schema
    for name in (*RESOURCE_FIELDS, "entry", "resource_group", "meter", "usage_ms"):
        assert schema[name].nullable, name
    assert spark.sql(f"SHOW TBLPROPERTIES {TABLE} ('{ARCHIVE_VERSION}')").first().value == "2"
    before = only_trino()
    assert before["usage_ms"] == row["usage_ms"] and before["entry"] is None
    assert all(before[key] is None for key in RESOURCE_FIELDS)

    repair = Path("/tmp/repairs")
    repair.mkdir()
    receipt = Path("/inputs/receipt.json")
    independent = receipt.read_bytes() if receipt.exists() else receipt_line(raw, "trino")
    assert normalize_event(independent)["query_id"] == trino
    db = {"recordType": "COMPLETED", "queryId": "mysql-serving-migration", "engine": "MYSQL",
          "jdbcTraceId": "mysql-serving-migration",
          "usage": "serving", "account": "service", "cid": "40", "state": "FINISHED",
          "endTime": "2026-11-02T00:00:00Z", "elapsedMs": 15, "rows": 3, "bytes": 24}
    records = Path("/inputs/adapter.jsonl").read_bytes().splitlines()
    receipts = [receipt_line(event, "adapter") for event in records]
    (repair / "completions.jsonl").write_bytes(independent.rstrip() + b"\n" + json.dumps(db).encode() + b"\n"
                                               + b"".join(receipts))
    args = parse_args(["kafka", "--source-id", SOURCE, "--table", TABLE, "--checkpoint", "/tmp/checkpoint",
                       "--topics", f"{TOPIC},{ADAPTER_TOPIC}", "--bootstrap-servers", "broker:9092",
                       "--reconcile-dir", str(repair)])
    archive_available(spark, args)
    expected = {key: row[key] for key in RESOURCE_FIELDS}
    assert expected["physical_input_rows"] is not None and expected["output_rows"] is not None
    merged = only_trino()
    differences = {key: (merged[key], value) for key, value in expected.items() if merged[key] != value}
    assert not differences, differences
    assert merged["usage_ms"] == before["usage_ms"]
    (database,) = spark.table(TABLE).where("query_id = 'mysql-serving-migration'").collect()
    assert database.usage_ms is None and database.meter is None and database.resource_group is None
    assert database.jdbc_trace_id == db["jdbcTraceId"]
    assert database.adapter_result_rows == 3 and database.adapter_result_bytes == 24

    # Replay the immutable Kafka and repair copies into the populated ledger.
    args.checkpoint = "/tmp/cold-replay"
    archive_available(spark, args)
    assert only_trino() == merged
    copies = {r.query_id: r.asDict() for r in spark.table(TABLE).collect()}
    assert len(copies) == spark.table(TABLE).count() == 2 + len(records)
    observed = []
    for native in records:
        expected_row = normalize_event(native)
        actual = copies[expected_row["query_id"]]
        names = ("engine", "query_id", "backend_query_id", "jdbc_trace_id", "state", "entry", "meter", "usage_ms", *RESOURCE_FIELDS)
        for key in names:
            assert actual[key] == expected_row[key], (expected_row["query_id"], key, actual[key], expected_row[key])
        observed.append({key: actual[key] for key in names if actual[key] is not None})
    changed = json.loads(raw)
    statistics = changed.get("eventPayload", changed)["statistics"]
    statistics["physicalInputRows"] += 1
    batch = spark.createDataFrame([(json.dumps(changed), None, "verified-repair.jsonl")],
                                  "value STRING, timestamp_ms BIGINT, location STRING")
    try:
        merge_rows(batch, SOURCE, args.table)
    except Exception as exc:
        conflict = f"conflicting completion for {SOURCE} TRINO {trino} physical_input_rows"
        assert conflict in str(exc), str(exc)
    else:
        raise AssertionError("accepted conflicting physical input rows")
    assert only_trino() == merged
    result = {"passed": True, "runtime": spark.version, "query_id": trino, "source_id": SOURCE,
              "version": "2", "partiallyMigratedV1PreexistingRow": True, "before": {
                  "usage_ms": before["usage_ms"], "missingResourceFields": len(RESOURCE_FIELDS)},
              "resources": expected, "after": {"usage_ms": merged["usage_ms"], "entry": merged["entry"],
                  "ended_at": merged["ended_at"].replace(tzinfo=timezone.utc).isoformat()},
              "database": {"engine": database.engine, "entry": database.entry, "meter": database.meter,
                  "jdbc_trace_id": database.jdbc_trace_id,
                  "usage_ms": database.usage_ms, "rows": database.adapter_result_rows,
                  "bytes": database.adapter_result_bytes}, "afterColdReplayCount": len(copies),
              "additionalVerifiedQueries": observed,
              "rejectsContradictoryMeasurement": conflict}
    print(MARKER + json.dumps(result), flush=True)
    spark.stop()


def run_host(args):
    from real_archive_e2e import docker, start_kafka

    archive = Path(__file__).resolve().parents[1]
    name = "uqp-resource-" + uuid4().hex[:12]
    with tempfile.TemporaryDirectory() as inputs, ExitStack() as cleanup:
        work = Path(inputs)
        native = json.loads(args.event.read_bytes())
        (work / "trino.json").write_text(json.dumps(native), encoding="utf-8")
        if args.receipt:
            (work / "receipt.json").write_bytes(args.receipt.read_bytes())
        adapter = [json.loads(line) for file in args.adapter_events
                   for line in file.read_text(encoding="utf-8-sig").splitlines() if line.strip()]
        adapter_jsonl = "".join(json.dumps(event) + "\n" for event in adapter)
        (work / "adapter.jsonl").write_text(adapter_jsonl, encoding="utf-8")
        network = docker("network", "create", "--internal", name).strip()
        cleanup.callback(docker, "network", "rm", network)
        broker = name + "-kafka"
        start_kafka(cleanup, network, broker, "broker", args.kafka_image)
        for attempt in range(35):
            try:
                docker("exec", broker, "/opt/kafka/bin/kafka-topics.sh", "--bootstrap-server", "broker:9092",
                       "--create", "--if-not-exists", "--topic", TOPIC, "--partitions", "1", "--replication-factor", "1",
                       timeout=10)
                break
            except RuntimeError:
                if attempt == 34:
                    raise
                time.sleep(1)
        docker("exec", "-i", broker, "/opt/kafka/bin/kafka-console-producer.sh", "--bootstrap-server", "broker:9092",
               "--topic", TOPIC, "--sync", "--producer-property", "acks=all", stdin=json.dumps(native) + "\n")
        docker("exec", broker, "/opt/kafka/bin/kafka-topics.sh", "--bootstrap-server", "broker:9092",
               "--create", "--topic", ADAPTER_TOPIC, "--partitions", "1", "--replication-factor", "1")
        if adapter:
            docker("exec", "-i", broker, "/opt/kafka/bin/kafka-console-producer.sh", "--bootstrap-server",
                   "broker:9092", "--topic", ADAPTER_TOPIC, "--sync", "--producer-property", "acks=all",
                   stdin=adapter_jsonl)
        cmd = ["--master", "local[2]", "--conf", "spark.ui.enabled=false", "--conf", "spark.sql.shuffle.partitions=2",
               "--conf", "spark.sql.session.timeZone=UTC", "--conf",
               "spark.sql.extensions=org.apache.iceberg.spark.extensions.IcebergSparkSessionExtensions",
               "--conf", "spark.sql.catalog.ice=org.apache.iceberg.spark.SparkCatalog",
               "--conf", "spark.sql.catalog.ice.type=hadoop", "--conf", "spark.sql.catalog.ice.warehouse=file:///tmp/wh",
               "--py-files", "/src/usage_events.py", "/src/tests/real_resource_migration_e2e.py", "--driver"]
        out = docker("run", "--rm", "--pull=never", "--memory=3g", "--network", network, "--workdir", "/tmp",
                     "-e", "TZ=UTC", "-e", "PYTHONPATH=/src:/src/receipts", "-v", f"{archive}:/src:ro",
                     "-v", f"{work}:/inputs:ro", "--entrypoint", "/opt/spark/bin/spark-submit", args.image, *cmd,
                     timeout=420)
    proof, = [json.loads(line[len(MARKER):]) for line in out.splitlines() if line.startswith(MARKER)]
    proof.update({"sparkImage": args.image, "kafkaImage": args.kafka_image,
                  "nativeInputSha256": hashlib.sha256(args.event.read_bytes()).hexdigest(),
                  "independentReceiptSha256": hashlib.sha256(args.receipt.read_bytes()).hexdigest()
                  if args.receipt else None})
    args.evidence.parent.mkdir(parents=True, exist_ok=True)
    args.evidence.write_text(json.dumps(proof, indent=2) + "\n", encoding="utf-8")
    print("PASS", args.evidence)


if __name__ == "__main__":
    if sys.argv[1:] == ["--driver"]:
        run_driver()
    else:
        cli = argparse.ArgumentParser(description=__doc__)
        cli.add_argument("--image", default="uqp-usage-archive:20261203.1")
        cli.add_argument("--kafka-image", default="apache/kafka:3.9.0")
        cli.add_argument("--event", type=Path, default=Path(__file__).resolve().parents[3]
                         / "uqp-usage-meter/src/test/resources/trino-query-completed.json")
        cli.add_argument("--receipt", type=Path)
        cli.add_argument("--adapter-events", type=Path, action="append", default=[],
                         help="raw captured Adapter completions (one JSON object per line; repeatable)")
        cli.add_argument("--evidence", type=Path, required=True)
        run_host(cli.parse_args())
