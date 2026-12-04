"""Run an isolated Kafka -> Spark -> Iceberg acceptance test with locally available images.

Supply a directory containing the Iceberg runtime and Spark Kafka connector JARs (including
their runtime dependencies). No host ports or business-cluster credentials are used.
"""
import argparse
from contextlib import ExitStack
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time
import uuid


SPARK = "apache/spark@sha256:45eb1b8261a89bc7692be05aa4664676856f1c886cecc7b97b4e10f635b45b3c"
KAFKA = "apache/kafka:3.9.0"
TABLE = "ice.acceptance.usage_history"
SOURCE_ID = "local-archive-proof"
TRINO = "uqp-audit-trino"
ADAPTER = "uqp-audit-adapter"
TRINO_ID = "20261201_234833_00000_c2mui"
KAFKA_ID = "20200111_130000_00010_sparkz0"
OFFLINE_ID = "20200112_130000_00011_sparkz0"
JARS = (
    "iceberg-spark-runtime-4.0_2.13-1.10.2.jar", "spark-sql-kafka-0-10_2.13-4.0.5.jar",
    "spark-token-provider-kafka-0-10_2.13-4.0.5.jar", "kafka-clients-3.9.1.jar",
    "commons-pool2-2.12.0.jar",
)


class DockerFailure(RuntimeError):
    def __init__(self, operation, result):
        self.output = result.stdout + result.stderr
        super().__init__(f"docker {operation} exited {result.returncode}\n" + self.output[-9000:])


def docker(*args, stdin=None, timeout=240):
    result = subprocess.run(["docker", *args], input=stdin, capture_output=True,
                            encoding="utf-8", errors="replace", timeout=timeout)
    if result.returncode:
        raise DockerFailure(args[0], result)
    return result.stdout


def start_kafka(clean, network, name, alias, image):
    config = {"PROCESS_ROLES": "broker,controller", "NODE_ID": "1",
              "CONTROLLER_QUORUM_VOTERS": f"1@{alias}:9093",
              "CONTROLLER_LISTENER_NAMES": "CONTROLLER", "INTER_BROKER_LISTENER_NAME": "PLAINTEXT",
              "LISTENER_SECURITY_PROTOCOL_MAP": "CONTROLLER:PLAINTEXT,PLAINTEXT:PLAINTEXT",
              "LISTENERS": "PLAINTEXT://:9092,CONTROLLER://:9093",
              "ADVERTISED_LISTENERS": f"PLAINTEXT://{alias}:9092", "OFFSETS_TOPIC_REPLICATION_FACTOR": "1"}
    env = [arg for key, value in config.items() for arg in ("-e", f"KAFKA_{key}={value}")]
    broker_id = docker("run", "-d", "--pull=never", "--memory=1g", "--name", name,
                       "--network", network, "--network-alias", alias, *env, image).strip()
    clean.callback(docker, "rm", "-fv", broker_id)


def adapter(qid, usage, end):
    return {"recordType": "COMPLETED", "queryId": qid, "state": "FAILED", "engine": "SPARK",
            "usage": "analytic", "usageMs": usage, "endTime": end, "account": "archive-e2e",
            "tenant": "warehouse", "resourceGroup": "rg_spark", "sparkPool": "ice",
            "workload": "AGENT", "cid": "30"}


def sink_check(mode):
    from pyspark.sql import SparkSession

    spark = SparkSession.builder.getOrCreate()
    if mode == "init":
        spark.sql("CREATE NAMESPACE IF NOT EXISTS ice.acceptance")
    else:
        from collections import Counter
        columns = ["query_id", "state", "meter", "usage_ms", "tenant", "cid", "source_id",
                   "entry", "physical_input_rows", "physical_input_bytes", "output_rows", "output_bytes",
                   "cpu_ms", "execution_ms", "adapter_result_rows", "adapter_result_bytes",
                   "spark_scan_file_bytes", "spark_observed_stage_input_bytes",
                   "date_format(ended_at, 'yyyy-MM-dd HH:mm:ss.SSSSSS') AS ended_utc"]
        records = [r.asDict() for r in spark.table(TABLE).selectExpr(*columns).collect()]
        expected = {TRINO_ID: ("FINISHED", "cpu", 1732), KAFKA_ID: ("FAILED", "spark", 111)}
        if mode == "verify-all":
            expected[OFFLINE_ID] = ("FAILED", "spark", 444)
        assert Counter(r["query_id"] for r in records) == Counter(expected.keys()), records
        for record in records:
            qid = record["query_id"]
            assert (record["state"], record["meter"], record["usage_ms"]) == expected[qid], record
            assert record["source_id"] == SOURCE_ID, record
            assert record["cid"] == ("10" if qid == TRINO_ID else "30"), record
            initial_legacy = qid == KAFKA_ID and mode == "verify-kafka"
            assert record["tenant"] == (None if qid == TRINO_ID or initial_legacy else "warehouse"), record
            assert record["entry"] == "ANALYTIC", record
            if qid == TRINO_ID:
                native = ("physical_input_rows", "physical_input_bytes", "output_rows", "output_bytes", "cpu_ms", "execution_ms")
                assert tuple(record[c] for c in native) == (5, 0, 1, 9, 1732, 4488), record
                assert record["adapter_result_bytes"] is None, record
            else:
                adapter_fields = ("adapter_result_rows", "adapter_result_bytes", "spark_scan_file_bytes",
                                  "spark_observed_stage_input_bytes")
                evidence = (None,) * 4 if initial_legacy or qid == OFFLINE_ID else (2, 14, 1000, 900)
                assert tuple(record[c] for c in adapter_fields) == evidence, record
                assert all(record[c] is None for c in ("physical_input_bytes", "output_bytes", "cpu_ms")), record
            ended = {TRINO_ID: "2026-12-01 23:48:38.721905", KAFKA_ID: "2020-01-11 13:00:00.000000",
                     OFFLINE_ID: "2020-01-12 13:00:00.000000"}
            assert record["ended_utc"] == ended[qid], record
        print("ARCHIVE_E2E_ROWS=" + json.dumps(sorted(records, key=lambda row: row["query_id"])))
    spark.stop()


def run(args):
    archive = Path(__file__).resolve().parents[1]
    trino_fixture = archive.parents[1] / "uqp-usage-meter/src/test/resources/trino-query-completed.json"
    jars = args.jars_dir.resolve()
    jar_hashes = {n: hashlib.sha256((jars / n).read_bytes()).hexdigest() for n in JARS}
    job = ["/app/usage_archive.py"]
    common = ["--table", TABLE, "--source-id", SOURCE_ID]
    kafka = ["kafka", *common, "--bootstrap-servers", "broker:9092", "--topics", f"{TRINO},{ADAPTER}",
             "--checkpoint", "file:///tmp/e2e/checkpoint", "--reconcile-dir", "file:///tmp/e2e/repair"]
    uid = uuid.uuid4().hex[:12]
    network = "uqp-archive-net-" + uid
    broker = "uqp-archive-kafka-" + uid
    runner = "uqp-archive-spark-" + uid
    scenes = []
    with ExitStack() as clean:
        # Each stage starts a new JVM; every stage of this test must see the same code.
        source = Path(clean.enter_context(tempfile.TemporaryDirectory(prefix="uqp-archive-test-")))
        for script in archive.glob("*.py"):
            shutil.copyfile(script, source / script.name)
        (source / "tests").mkdir()
        shutil.copyfile(__file__, source / "tests" / Path(__file__).name)
        docker("network", "create", "--internal", network)
        clean.callback(docker, "network", "rm", network)
        start_kafka(clean, network, broker, "broker", args.kafka_image)
        runner_id = docker("run", "-d", "--pull=never", "--memory=3g", "--name", runner, "--network",
                           network, "-v", str(source) + ":/app:ro", "-v", str(jars) + ":/e2e-jars:ro",
                           "--entrypoint", "sleep", args.spark_image, "infinity").strip()
        clean.callback(docker, "rm", "-fv", runner_id)
        docker("exec", runner, "mkdir", "-p", "/tmp/e2e/repair")
        submit = ["/opt/spark/bin/spark-submit", "--master", "local[2]", "--jars",
                  ",".join("/e2e-jars/" + n for n in JARS), "--conf", "spark.ui.enabled=false",
                  "--conf", "spark.sql.shuffle.partitions=2", "--conf", "spark.sql.session.timeZone=UTC",
                  "--conf", "spark.sql.catalog.ice=org.apache.iceberg.spark.SparkCatalog",
                  "--conf", "spark.sql.catalog.ice.type=hadoop",
                  "--conf", "spark.sql.catalog.ice.warehouse=file:///tmp/e2e/warehouse",
                  "--conf", "spark.sql.extensions=org.apache.iceberg.spark.extensions.IcebergSparkSessionExtensions",
                  "--py-files", "/app/usage_events.py"]
        for attempt in range(30):
            try:
                docker("exec", broker, "/opt/kafka/bin/kafka-topics.sh", "--bootstrap-server",
                       "broker:9092", "--list", timeout=12)
                break
            except (RuntimeError, subprocess.TimeoutExpired):
                if attempt == 29:
                    raise
                time.sleep(1)
        for topic in [TRINO, ADAPTER]:
            docker("exec", broker, "/opt/kafka/bin/kafka-topics.sh", "--bootstrap-server", "broker:9092",
                   "--create", "--topic", topic, "--partitions", "1", "--replication-factor", "1")

        def publish(topic, events):
            docker("exec", "-i", broker, "/opt/kafka/bin/kafka-console-producer.sh", "--bootstrap-server",
                   "broker:9092", "--producer-property", "acks=all", "--topic", topic,
                   stdin="".join(json.dumps(e) + "\n" for e in events))

        def execute(label, *params):
            print("Running " + label, flush=True)
            started = time.monotonic()
            content = docker("exec", runner, *submit, *params, timeout=420)
            scene = {"stage": label, "seconds": round(time.monotonic() - started, 2)}
            for line in content.splitlines():
                if line.startswith("ARCHIVE_E2E_ROWS="):
                    scene["rows"] = json.loads(line.partition("=")[2])
            scenes.append(scene)
            return scene

        inspector = "/app/tests/real_archive_e2e.py"
        execute("prepare fresh namespace", inspector, "init")
        stored_trino = json.loads(trino_fixture.read_text(encoding="utf-8"))
        spark_event = adapter(KAFKA_ID, 111, "2020-01-11T13:00:00Z")
        lost_event = adapter(OFFLINE_ID, 444, "2020-01-12T13:00:00Z")
        publish(TRINO, [stored_trino, stored_trino])
        # Supply measurements and tenant for one earlier completion only on replay.
        initial_spark = {k: v for k, v in spark_event.items() if k != "tenant"}
        spark_event.update(rows=2, bytes=14, sparkScanFileBytes=1000, sparkObservedStageInputBytes=900)
        publish(ADAPTER, [initial_spark])
        execute("initial Kafka ingestion including duplicate and old event", *job, *kafka)
        execute("verify Kafka-only results", inspector, "verify-kafka")
        publish(ADAPTER, [spark_event])
        repair = "\n".join(json.dumps(event) for event in [spark_event, lost_event, lost_event]) + "\n"
        # Write outside the observed directory and atomically publish the finished file.
        docker("exec", "-i", runner, "sh", "-c", "cat >/tmp/e2e/journal.jsonl && "
               "mv /tmp/e2e/journal.jsonl /tmp/e2e/repair/engine-completed.jsonl", stdin=repair)
        execute("restart with original checkpoint and engine-side repair input", *job, *kafka)
        fresh = kafka.copy()
        fresh[fresh.index("--checkpoint") + 1] = "file:///tmp/e2e/checkpoint-replay"
        execute("cold replay both Kafka and repair from fresh checkpoint", *job, *fresh)
        execute("manual reconciliation of the same engine completion file", *job, "reconcile", *common,
                "--input", "file:///tmp/e2e/repair")
        conflict = dict(spark_event, usageMs=9999)
        docker("exec", "-i", runner, "sh", "-c", "cat >/tmp/e2e/conflict.jsonl",
               stdin=json.dumps(conflict) + "\n")
        started = time.monotonic()
        print("Running conflicting completion rejection", flush=True)
        try:
            docker("exec", runner, *submit, *job, "reconcile", *common, "--input",
                   "file:///tmp/e2e/conflict.jsonl", timeout=420)
        except DockerFailure as err:
            # Keep just the domain error. A generic process or infrastructure failure is not a pass.
            message = f"conflicting completion for {SOURCE_ID} SPARK {KAFKA_ID}"
            if message not in err.output:
                raise
            scenes.append({"stage": "conflicting usage rejected", "queryId": KAFKA_ID, "error": message,
                           "attemptedUsageMs": 9999, "seconds": round(time.monotonic() - started, 2)})
        else:
            raise AssertionError("contradictory usage record was accepted")
        final = execute("read durable Iceberg table in a new Spark driver", inspector, "verify-all")
        assert len(final["rows"]) == 3
    return {"passed": True, "sparkImage": args.spark_image, "kafkaImage": args.kafka_image,
            "catalog": "Iceberg HadoopCatalog using local file storage inside isolated Spark container",
            "input": "one archived real Trino 484 listener fixture and synthetic Spark Adapter completions",
            "repairOnlyQueryId": OFFLINE_ID, "jarsSha256": jar_hashes, "stages": scenes,
            "completedUtc": datetime.now(timezone.utc).isoformat(), "isolatedContainersAndNetworkRemoved": True}


if __name__ == "__main__":
    if len(sys.argv) == 2 and sys.argv[1] in {"init", "verify-all", "verify-kafka"}:
        sink_check(sys.argv[1])
    else:
        parser = argparse.ArgumentParser(description=__doc__)
        parser.add_argument("--jars-dir", type=Path, required=True)
        parser.add_argument("--spark-image", default=SPARK)
        parser.add_argument("--kafka-image", default=KAFKA)
        parser.add_argument("--evidence", type=Path, required=True)
        args = parser.parse_args()
        proof = run(args)
        args.evidence.parent.mkdir(parents=True, exist_ok=True)
        args.evidence.write_text(json.dumps(proof, indent=2) + "\n", encoding="utf-8")
        print("PASS", args.evidence)
