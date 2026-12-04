"""Run isolated JDBC -> UQP Adapter -> Spark Connect -> Kafka -> Iceberg CPU checks.

Requires a built listener JAR, a Spark 4.0.5 archive image with the Kafka and Iceberg
dependencies, and an offline Maven repository for building the real Adapter test client.
Uses an internal Docker network and private, temporary container filesystems.
With --redis-image, compare each Redis owner with its live Adapter and verify the
CPU and usage tables' date partitions from Iceberg metadata.
"""
import argparse
from collections import defaultdict
from contextlib import ExitStack
import hashlib
import json
from pathlib import Path
import re
import sys
import time
import uuid

BASE = "ice.proof.usage_history"
CPU = "ice.proof.stage_cpu"
SOURCE = "stage-cpu-e2e"
POOL = "pool-a"
AUDIT_TOPIC = "uqp-audit-adapter"
CPU_TOPIC = "uqp-spark-stage-cpu"


def inspect_warehouse(action):
    from pyspark.sql import SparkSession
    from usage_archive import stage_cpu_history_sql

    spark = SparkSession.builder.getOrCreate()
    try:
        if action == "init":
            spark.sql("CREATE NAMESPACE ice.proof")
            print("STAGE_CPU_ARCHIVE_VERSION=" + spark.version)
            return
        data = spark.sql(stage_cpu_history_sql(BASE, CPU))
        rows = data.select("query_id", "account", "tenant", "cid", "spark_pool", "state", "usage_ms",
                           "spark_executor_cpu_ms").orderBy("query_id").collect()
        print("STAGE_CPU_ROWS=" + json.dumps([r.asDict() for r in rows]))
        if action == "partitions":
            cpu_days = spark.table(CPU).where("account = 'alice'").select("query_id", "query_day").collect()
            base_days = spark.table(BASE).selectExpr("query_id", "date_format(ended_at, 'yyyy-MM-dd') AS day").collect()
            metadata = {}
            for table in (BASE, CPU):
                metadata[table] = [r.partition.asDict() for r in spark.table(table + ".partitions").select("partition").collect()]
            print("STAGE_CPU_PARTITIONS=" + json.dumps({
                "cpu_query_days": dict(cpu_days), "usage_end_days_utc": dict(base_days),
                "physical_partitions": metadata}, default=str))
    finally:
        spark.stop()


def task_reference(log, query_ids):
    tagged_stages = {}
    cpus = defaultdict(dict)
    operations = set()
    totals_at_end = {}
    spark_version = None
    with log.open(encoding="utf-8") as stream:
        for line in stream:
            event = json.loads(line)
            kind = event["Event"]
            if kind == "SparkListenerLogStart":
                assert spark_version is None, "expected a single application event log"
                spark_version = event["Spark Version"]
            elif kind == "SparkListenerStageSubmitted":
                tags = event.get("Properties", {}).get("spark.job.tags", "").split(",")
                claims = [q for q in query_ids if any(t.endswith("_Tag_uqp-" + q) for t in tags)]
                if claims:
                    info = event["Stage Info"]
                    assert len(claims) == 1 and info["Stage Attempt ID"] == 0
                    tagged_stages[info["Stage ID"]] = claims[0]
            elif kind == "SparkListenerTaskEnd" and event["Stage ID"] in tagged_stages:
                q = tagged_stages[event["Stage ID"]]
                task = event["Task Info"]["Task ID"]
                assert event["Task End Reason"]["Reason"] == "Success" and task not in cpus[q]
                cpus[q][task] = event["Task Metrics"]["Executor CPU Time"]
            elif kind.endswith("SparkListenerConnectOperationStarted"):
                for q in query_ids:
                    if "uqp-" + q in event.get("sparkSessionTags", []):
                        operations.add((event["jobTag"], q))
            elif kind.endswith("SparkListenerConnectOperationFinished"):
                for tag, q in operations:
                    if tag == event["jobTag"]:
                        totals_at_end[q] = sum(cpus[q].values())
    result = {}
    for q in query_ids:
        total = sum(cpus[q].values())
        assert total > 0 and totals_at_end[q] == total
        result[q] = {"task_count": len(cpus[q]), "stages": sum(v == q for v in tagged_stages.values()),
                     "cpu_ns": total, "cpu_ms": (total + 500_000) // 1_000_000}
    assert spark_version, "missing Spark version in the Driver event log"
    return spark_version, result


def run(args):
    from real_archive_e2e import docker, start_kafka

    archive = Path(__file__).resolve().parents[1]
    platform = archive.parents[1]
    jar = args.jar.resolve() if args.jar else platform / "uqp-spark-stage-listener/target/uqp-spark-stage-listener.jar"
    if not jar.is_file():
        raise ValueError(f"missing listener JAR: {jar}")
    prefix = "uqp-stage-proof-" + uuid.uuid4().hex[:10]
    network, broker, driver, runner, builder = [prefix + "-" + s for s in ("net", "broker", "driver", "archive", "build")]
    out = args.output.resolve()
    out.mkdir(parents=True, exist_ok=True)
    # A unique run directory makes prior successful evidence survive a failed rerun.
    evidence = out / prefix
    evidence.mkdir()
    queries = {}
    owners = {}

    def exec_in(container, *command, **kwargs):
        return docker("exec", container, *command, **kwargs)

    def wait_for(probe, description, timeout=100):
        until = time.monotonic() + timeout
        while True:
            try:
                return probe()
            except (RuntimeError, AssertionError) as exc:
                if time.monotonic() > until:
                    raise RuntimeError("timed out waiting for " + description) from exc
                time.sleep(1)

    with ExitStack() as clean:
        docker("network", "create", "--internal", network)
        clean.callback(docker, "network", "rm", network)
        start_kafka(clean, network, broker, "broker", args.kafka_image)
        if args.redis_image:
            redis = prefix + "-redis"
            cid = docker("run", "-d", "--pull=never", "--name", redis, "--network", network,
                         "--network-alias", "owner-redis", args.redis_image).strip()
            clean.callback(docker, "rm", "-fv", cid)
            wait_for(lambda: exec_in(redis, "redis-cli", "ping"), "Redis")

        def container(name, image, *options):
            cid = docker("run", "-d", "--pull=never", "--network", network, "--name", name, *options,
                         "--entrypoint", "sleep", image, "infinity").strip()
            clean.callback(docker, "rm", "-fv", cid)

        mount = str(archive) + ":/app:ro"
        container(runner, args.spark_image, "-v", mount, "-e", "PYTHONPATH=/app")
        connect_image = args.connect_image or args.spark_image
        container(driver, connect_image, "--network-alias", "spark", "-v", mount,
                  "-v", str(jar) + ":/opt/proof/listener.jar:ro", "-e", "SPARK_CONNECT_AUTHENTICATE_TOKEN=local-fixture-token")
        docker("volume", "inspect", args.maven_cache)
        container(builder, args.builder_image, "-v", args.maven_cache + ":/root/.m2:ro",
                  "-e", "SPARK_TEST_TOKEN=local-fixture-token",
                  *(["-e", "UQP_REDIS_URI=redis://owner-redis:6379/0"] if args.redis_image else []))
        exec_in(builder, "mkdir", "-p", "/b/uqp-adapter")
        docker("cp", str(platform / "pom.xml"), builder + ":/b/pom.xml")
        for filename in ("pom.xml", "src"):
            docker("cp", str(platform / "uqp-adapter" / filename), builder + ":/b/uqp-adapter/")
        docker("cp", str(archive / "tests/real_stage_cpu_e2e_client.java"),
               builder + ":/b/uqp-adapter/src/test/java/io/uqp/adapter/StageCpuJdbcIT.java")
        broker_args = ["--bootstrap-server", "broker:9092"]
        topic_cmd = "/opt/kafka/bin/kafka-topics.sh"
        wait_for(lambda: exec_in(broker, topic_cmd, *broker_args, "--list", timeout=30), "Kafka")
        for topic in (AUDIT_TOPIC, CPU_TOPIC):
            exec_in(broker, topic_cmd, *broker_args, "--create", "--topic", topic, "--partitions", "1",
                    "--replication-factor", "1")
        submit = ["/opt/spark/bin/spark-submit", "--master", "local[2]", "--driver-memory", "768m",
                  "--conf", "spark.ui.enabled=false", "--conf", "spark.sql.shuffle.partitions=2"]
        log_dir = "/tmp/stage-proof/logs"
        control = "/tmp/stage-proof/control"
        exec_in(driver, "mkdir", "-p", log_dir, control)
        kafka_conf = []
        if args.producer_max_block_ms is not None:
            if args.producer_max_block_ms <= 0:
                raise ValueError("--producer-max-block-ms must be positive")
            properties = "/tmp/stage-proof/stage-producer.properties"
            docker("exec", "-i", driver, "tee", properties, stdin=f"max.block.ms={args.producer_max_block_ms}\n")
            kafka_conf = ["--conf", "spark.uqp.stageCpu.kafkaProperties=" + properties]
        server = [*submit, "--driver-class-path", "/opt/proof/listener.jar",
                  "--conf", "spark.extraListeners=io.uqp.spark.StageCpuListener",
                  "--conf", f"spark.uqp.stageCpu.sourceId={SOURCE}", "--conf", f"spark.uqp.stageCpu.sparkPool={POOL}",
                  "--conf", "spark.uqp.stageCpu.bootstrapServers=broker:9092",
                  "--conf", f"spark.uqp.stageCpu.topic={CPU_TOPIC}", "--conf", "spark.eventLog.enabled=true",
                  "--conf", "spark.eventLog.compress=false", "--conf", "spark.eventLog.rolling.enabled=false",
                  "--conf", "spark.eventLog.dir=file://" + log_dir, "--conf", "spark.sql.warehouse.dir=file:///tmp/fixture-warehouse",
                  *kafka_conf, "/app/tests/serve_spark_task_fixture.py", control]
        docker("exec", "-d", driver, "sh", "-c", 'exec "$@" > /tmp/driver.log 2>&1', "spark", *server)
        try:
            wait_for(lambda: exec_in(driver, "test", "-f", control + "/ready"), "Connect server")
        except RuntimeError:
            print(exec_in(driver, "tail", "-45", "/tmp/driver.log"), file=sys.stderr)
            raise
        archive_submit = [*submit, "--conf", "spark.sql.session.timeZone=UTC",
                          "--conf", "spark.sql.catalog.ice=org.apache.iceberg.spark.SparkCatalog",
                          "--conf", "spark.sql.catalog.ice.type=hadoop",
                          "--conf", "spark.sql.catalog.ice.warehouse=file:///tmp/e2e/warehouse",
                          "--conf", "spark.sql.extensions=org.apache.iceberg.spark.extensions.IcebergSparkSessionExtensions",
                          "--py-files", "/app/usage_events.py,/app/stage_cpu.py"]
        check_script = "/app/tests/real_stage_cpu_e2e.py"
        def archive_job(label, *cmd):
            print(label, flush=True)
            return exec_in(runner, *archive_submit, *cmd, timeout=300)

        def inspect_rows(action):
            log = archive_job("Read enriched Iceberg rows", check_script, "--inspect", action)
            return {s.partition("=")[0]: json.loads(s.partition("=")[2]) for s in log.splitlines()
                    if s.startswith(("STAGE_CPU_ROWS=", "STAGE_CPU_PARTITIONS="))}

        def consume(cpu):
            kind, table = ("spark-stage-cpu", CPU) if cpu else ("kafka", BASE)
            source = ["--topic", CPU_TOPIC, "--spark-pool", POOL] if cpu else ["--topics", AUDIT_TOPIC]
            archive_job("Consume " + kind + " with independent checkpoint", "/app/usage_archive.py", kind,
                        "--table", table, "--source-id", SOURCE, "--bootstrap-servers", "broker:9092",
                        "--checkpoint", "file:///tmp/e2e/checkpoint-" + kind, *source)

        def query(scenario):
            print("Run real TLS/JDBC query via Spark Adapter: " + scenario, flush=True)
            docker("exec", "-e", "STAGE_CASE=" + scenario, builder, "mvn", "-B", "-o", "-q", "-f",
                   "/b/uqp-adapter/pom.xml", "test", "-Dtest=StageCpuJdbcIT", timeout=260)
            query_id = exec_in(builder, "cat", "/tmp/uqp-" + scenario + ".id").strip()
            if args.redis_image:
                live = json.loads(exec_in(builder, "cat", "/tmp/uqp-" + scenario + ".live.json"))
                owner = exec_in(redis, "redis-cli", "--raw", "GET", "uqp:adapter-owner:" + query_id).strip()
                match = re.fullmatch(r"\d{8}_\d{6}_\d{5}_uqpa([0-9a-f]{32})[0-9a-f]{32}z([a-z0-9]{1,32})z", query_id)
                assert match and (owner, live["slug"]) == match.groups()
                assert owner == live["bootId"] and live["kind"] == "SPARK"
                owners[query_id] = {"redis_boot_id": owner, "livez": live}
                (evidence / "owners.json").write_text(json.dumps(owners, indent=2) + "\n", encoding="utf-8")
            return query_id

        def messages(topic, count):
            data = exec_in(broker, "/opt/kafka/bin/kafka-console-consumer.sh", *broker_args, "--topic", topic,
                           "--from-beginning", "--max-messages", str(count), "--timeout-ms", "20000", timeout=30)
            return [json.loads(s) for s in data.splitlines() if s.strip()]

        setup_log = archive_job("Create isolated Iceberg namespace", check_script, "--inspect", "init")
        archive_version = next(s.partition("=")[2] for s in setup_log.splitlines()
                               if s.startswith("STAGE_CPU_ARCHIVE_VERSION="))
        queries["scan"] = first = query("scan")
        first_cpu = messages(CPU_TOPIC, 1)
        if not first_cpu or first_cpu[0].get("queryId") != first:
            names = exec_in(driver, "ls", "-1", log_dir).splitlines()
            for name in names:
                if name.startswith("local-"):
                    docker("cp", driver + ":" + log_dir + "/" + name, str(evidence / "incomplete-spark-events.jsonl"))
            (evidence / "driver.log").write_text(exec_in(driver, "cat", "/tmp/driver.log"), encoding="utf-8")
            raise AssertionError(f"missing Spark CPU event for {first}: {first_cpu}")
        consume(cpu=True)
        consume(cpu=False)
        queries["shuffle"] = second = query("shuffle")
        assert first != second
        consume(cpu=False)
        interim = {r["query_id"]: r for r in inspect_rows("read")["STAGE_CPU_ROWS"]}
        assert interim[first]["spark_executor_cpu_ms"] == first_cpu[0]["sparkExecutorCpuMs"]
        assert interim[second]["spark_executor_cpu_ms"] is None
        sent = messages(CPU_TOPIC, 2)
        by_query = {e["queryId"]: e for e in sent}
        assert set(by_query) == {first, second}
        for msg in sent:
            assert (msg["sourceId"], msg["sparkPool"], msg["account"]) == (SOURCE, POOL, "alice")
        wrong = {**by_query[second], "account": "other-account", "sparkExecutorCpuMs": 987654321}
        docker("exec", "-i", broker, "/opt/kafka/bin/kafka-console-producer.sh", *broker_args, "--topic", CPU_TOPIC,
               "--producer-property", "acks=all", stdin="".join(json.dumps(msg) + "\n" for msg in [*sent, wrong]))
        consume(cpu=True)
        inspected = inspect_rows("partitions" if args.redis_image else "read")
        final = inspected["STAGE_CPU_ROWS"]
        assert len(final) == 2
        for row in final:
            assert (row["account"], row["tenant"], row["cid"], row["state"], row["spark_pool"]) == (
                "alice", "scan-test", "30", "FINISHED", POOL)
            assert row["usage_ms"] > 0
            assert row["spark_executor_cpu_ms"] == by_query[row["query_id"]]["sparkExecutorCpuMs"]
        # Do not request server shutdown until both Kafka and Iceberg have been inspected.
        exec_in(driver, "python3", "-c", "import socket; socket.create_connection(('127.0.0.1', 15002), 3).close()")
        exec_in(driver, "test", "!", "-f", control + "/stop")
        exec_in(driver, "touch", control + "/stop")

        def closed_log():
            names = exec_in(driver, "ls", "-1", log_dir).splitlines()
            files = [name for name in names if name.startswith("local-") and not name.endswith(".inprogress")]
            assert len(files) == 1, names
            return files[0]
        name = wait_for(closed_log, "Spark to finalize the event log")
        raw = evidence / "spark-event-log.jsonl"
        docker("cp", driver + ":" + log_dir + "/" + name, str(raw))
        spark_version, reference = task_reference(raw, [first, second])
        if args.expect_connect_version:
            assert spark_version == args.expect_connect_version, (spark_version, args.expect_connect_version)
        for q in reference:
            assert reference[q]["cpu_ms"] == by_query[q]["sparkExecutorCpuMs"], (q, reference, sent)
        result = {"versions": {"spark": spark_version, "connect_image": connect_image, "broker_image": args.kafka_image,
                               "archive_spark": archive_version, "archive_image": args.spark_image,
                               "listener_sha256": hashlib.sha256(jar.read_bytes()).hexdigest()}, "queries": queries, "kafka": sent,
                  "task_reference": reference, "iceberg_before_second_cpu": list(interim.values()),
                  "enriched_iceberg_before_connect_shutdown": final, "duplicate_and_wrong_account_checked": True}
        if args.producer_max_block_ms is not None:
            result["stage_kafka_max_block_ms"] = args.producer_max_block_ms
        if args.redis_image:
            partitions = inspected["STAGE_CPU_PARTITIONS"]
            assert partitions["cpu_query_days"] == {q: q[:8] for q in queries.values()}
            assert set(partitions["usage_end_days_utc"]) == set(queries.values())
            physical = partitions["physical_partitions"]
            assert {r["query_day"] for r in physical[CPU]} == set(partitions["cpu_query_days"].values())
            assert {r["ended_at_day"] for r in physical[BASE]} == set(partitions["usage_end_days_utc"].values())
            result.update(redis_image=args.redis_image, adapter_owners=owners, iceberg_partition_check=partitions)
        (evidence / "evidence.json").write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
        print("Evidence: " + str(evidence / "evidence.json"), flush=True)


if __name__ == "__main__":
    if sys.argv[1:2] == ["--inspect"]:
        inspect_warehouse(sys.argv[2])
    else:
        parser = argparse.ArgumentParser(description=__doc__)
        parser.add_argument("--spark-image", required=True)
        parser.add_argument("--connect-image", help="Connect Driver image; defaults to the archive dependency image")
        parser.add_argument("--expect-connect-version", help="assert SparkListenerLogStart reports this exact version")
        parser.add_argument("--kafka-image", default="apache/kafka:3.9.0")
        parser.add_argument("--redis-image", help="Start a private Redis and verify registered query IDs, live owners and Iceberg partitions")
        parser.add_argument("--producer-max-block-ms", type=int, help="Override Kafka max.block.ms in the listener's producer properties")
        parser.add_argument("--builder-image", default="uqp-maven-builder:25")
        parser.add_argument("--maven-cache", default="uqp-m2-cache")
        parser.add_argument("--jar", type=Path)
        parser.add_argument("--output", type=Path, required=True)
        run(parser.parse_args())
