"""Exercise the archive CLI's optional profile plan with real Kafka, Spark and Iceberg.

Supply one captured ClickHouse Adapter completion and its query_log profile. Runs in
an isolated Docker network and persists the test warehouse and checkpoint only for the test.
"""
import argparse
from contextlib import ExitStack
import hashlib
import json
from pathlib import Path
import sys
import tempfile
import time
from uuid import uuid4


TABLE = "ice.probe.history"
TOPIC = "uqp-audit-adapter"
OUTPUT = "PROFILE_PLAN_PROOF="


def inspect(stage):
    from pyspark.sql import SparkSession

    spark = SparkSession.builder.getOrCreate()
    if stage == "init":
        spark.sql("CREATE NAMESPACE ice.probe")
        spark.stop()
        return
    profile = json.loads(Path("/inputs/native.jsonl").read_text())
    fields = [key for key in profile if key not in {"source_id", "cid", "backend_query_id"}]
    columns = ["source_id", "cid", "backend_query_id", "query_id", "meter", "usage_ms",
               "adapter_result_rows", *fields]
    (row,) = spark.table(TABLE).select(*columns).collect()
    row = row.asDict()
    assert row["meter"] is None and row["usage_ms"] is None
    assert all(row[key] == profile[key] for key in ("source_id", "cid", "backend_query_id"))
    if stage == "after-failure":
        assert all(row[key] is None for key in fields), row
    else:
        assert all(row[key] == profile[key] for key in fields), row

    checkpoint = Path("/tmp/offset-check")
    commits = sorted(int(p.name) for p in (checkpoint / "commits").iterdir() if p.name.isdigit())
    assert commits, "Kafka checkpoint was not committed"
    offset = (checkpoint / "offsets" / str(commits[-1])).read_text().splitlines()[-1]
    assert json.loads(offset) == {TOPIC: {"0": 1}}, offset
    proof = {"oneLedgerRow": row, "committedBatches": commits, "kafkaPosition": json.loads(offset),
             "firstCommitSha256": hashlib.sha256((checkpoint / "commits/0").read_bytes()).hexdigest()}
    print(OUTPUT + json.dumps(proof), flush=True)
    spark.stop()


def run(args):
    from real_archive_e2e import DockerFailure, docker, start_kafka

    archive = Path(__file__).resolve().parents[1]
    event = json.loads(args.completion.read_bytes())
    native = json.loads(args.profile.read_bytes())
    assert event["engine"] == "CLICKHOUSE" and event["backendQueryId"] == native["backend_query_id"]
    assert native["processed_input_rows"] == 1_000_000 and str(event["cid"]) == native["cid"]
    name = "uqp-plan-" + uuid4().hex[:12]
    plan = {"engine": "CLICKHOUSE", "cid": native["cid"], "input": "/inputs/native.jsonl"}
    with tempfile.TemporaryDirectory() as temporary, ExitStack() as clean:
        files = Path(temporary)
        (files / "native.jsonl").write_bytes(args.profile.read_bytes())
        (files / "wrong-scope.jsonl").write_text(json.dumps({**native, "cid": "wrong"}), encoding="utf-8")
        config = files / "plan.json"
        config.write_text(json.dumps([{**plan, "input": "/inputs/wrong-scope.jsonl"}]), encoding="utf-8")
        net = docker("network", "create", "--internal", name).strip()
        clean.callback(docker, "network", "rm", net)
        broker = name + "-kafka"
        start_kafka(clean, net, broker, "broker", args.kafka_image)
        for attempt in range(35):
            try:
                docker("exec", broker, "/opt/kafka/bin/kafka-topics.sh", "--bootstrap-server", "broker:9092",
                       "--create", "--if-not-exists", "--topic", TOPIC, "--partitions", "1",
                       "--replication-factor", "1", timeout=12)
                break
            except RuntimeError:
                if attempt == 34:
                    raise
                time.sleep(1)
        docker("exec", "-i", broker, "/opt/kafka/bin/kafka-console-producer.sh", "--bootstrap-server",
               "broker:9092", "--topic", TOPIC, "--sync", "--producer-property", "acks=all", stdin=json.dumps(event) + "\n")
        source = "/opt/uqp/usage-archive"
        mounts = ["-v", f"{archive / 'tests'}:/probes:ro"]
        if args.worktree:
            source = "/src"
            mounts.extend(["-v", f"{archive}:/src:ro", "-e", "PYTHONPATH=/src"])
        runner = docker("run", "--pull=never", "-d", "--network", net, "--memory=3g", "--workdir", "/tmp",
                        *mounts, "-v", f"{files}:/inputs:ro",
                        "--entrypoint", "sleep", args.image, "infinity").strip()
        clean.callback(docker, "rm", "-fv", runner)
        submit = ["exec", runner, "/opt/spark/bin/spark-submit", "--master", "local[2]", "--conf", "spark.ui.enabled=false",
                  "--conf", "spark.sql.shuffle.partitions=2", "--conf", "spark.sql.catalog.ice=org.apache.iceberg.spark.SparkCatalog",
                  "--conf", "spark.sql.catalog.ice.type=hadoop", "--conf", "spark.sql.catalog.ice.warehouse=file:///tmp/ledger",
                  "--conf", "spark.sql.extensions=org.apache.iceberg.spark.extensions.IcebergSparkSessionExtensions",
                  "--py-files", source + "/usage_events.py"]
        probe = "/probes/real_profile_plan_e2e.py"
        command = [source + "/usage_archive.py", "kafka", "--source-id", native["source_id"], "--table", TABLE,
                   "--bootstrap-servers", "broker:9092", "--topics", TOPIC, "--checkpoint", "/tmp/offset-check",
                   "--profile-plan", "/inputs/plan.json"]
        docker(*submit, probe, "init", timeout=180)
        try:
            docker(*submit, *command, timeout=360)
        except DockerFailure as exc:
            error = f"profile plan entry 1 (CLICKHOUSE, CID {native['cid']}) failed after archive consumption completed"
            assert error in exc.output and "invalid counter or source/CID/query ID" in exc.output, exc.output[-4000:]
        else:
            raise AssertionError("a profile export from the wrong CID was accepted")

        def read_table(stage):
            output = docker(*submit, probe, stage, timeout=180)
            (proof,) = [json.loads(line[len(OUTPUT):]) for line in output.splitlines() if line.startswith(OUTPUT)]
            return proof

        before = read_table("after-failure")
        # The intentionally overlapping entries exercise native profile replay within the single writer.
        config.write_text(json.dumps([plan, plan]), encoding="utf-8")
        docker(*submit, *command, timeout=360)
        after = read_table("after-retry")
        assert before["firstCommitSha256"] == after["firstCommitSha256"]
        assert before["oneLedgerRow"]["query_id"] == after["oneLedgerRow"]["query_id"] == event["queryId"]
    return {"passed": True, "sparkImage": args.image, "usingPackagedCode": not args.worktree,
            "kafkaImage": args.kafka_image, "subcommand": "kafka --profile-plan",
            "sourceId": native["source_id"], "wrongCidError": error, "beforeRetry": before, "afterRetry": after}


if __name__ == "__main__":
    if len(sys.argv) == 2 and sys.argv[1] in {"init", "after-failure", "after-retry"}:
        inspect(sys.argv[1])
    else:
        parser = argparse.ArgumentParser(description=__doc__)
        parser.add_argument("--completion", required=True, type=Path)
        parser.add_argument("--profile", required=True, type=Path)
        parser.add_argument("--evidence", required=True, type=Path)
        parser.add_argument("--image", required=True, help="locally available archive image")
        parser.add_argument("--worktree", action="store_true", help="test checkout sources with the specified runtime image")
        parser.add_argument("--kafka-image", default="apache/kafka:3.9.0")
        options = parser.parse_args()
        result = run(options)
        options.evidence.parent.mkdir(parents=True, exist_ok=True)
        options.evidence.write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
        print("PASS", options.evidence)
