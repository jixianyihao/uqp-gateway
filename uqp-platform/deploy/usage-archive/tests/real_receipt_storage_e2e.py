"""Verify native receipts against a real S3 -> Spark -> HiveCatalog / Iceberg pipeline.

Supply an isolated internal Docker network, two writable scratch S3 prefixes (warehouse
and checkpoint), an existing read-only receipt prefix, and test-only AWS env credentials.
The checkpoint bucket may use a second S3 endpoint with the same credentials.
For HMS supply the archive's pinned S3/SDK JARs plus BoneCP 0.8.0.RELEASE and
Disruptor 3.4.4. The Spark runner uses the packaged archive image without extra JARs.
Expected JSON is either a list of normalized rows or a native E2E proof with "normalized".
The scratch stores should be disposable. Evidence records the generated paths for cleanup.
"""
import argparse
from contextlib import ExitStack
from datetime import datetime, timezone
import json
from pathlib import Path
import re
import sys
import time
from urllib.parse import urlsplit
import uuid


TABLE = "ice.receipt.usage_ledger"
APP = "/opt/uqp/usage-archive"
PROBE = "/fixture/real_receipt_storage_e2e.py"
ABORTABLE = "org.apache.spark.internal.io.cloud.AbortableStreamBasedCheckpointFileManager"


def spark_probe(mode, paths):
    from pyspark.sql import SparkSession, functions as F

    spark = SparkSession.builder.getOrCreate()
    if mode == "init":
        spark.sql("CREATE NAMESPACE ice.receipt LOCATION '" + paths[0].replace("'", "''") + "'")
    else:
        frame = spark.table(TABLE)
        records = frame.withColumn("ended_at", F.date_format("ended_at", "yyyy-MM-dd'T'HH:mm:ss.SSSSSSXXX"))
        files = spark.sql(f"SELECT file_path, file_size_in_bytes, record_count FROM {TABLE}.files")
        snapshots = spark.sql(f"SELECT snapshot_id, operation, manifest_list FROM {TABLE}.snapshots")
        checked = []
        for prefix in paths:
            for filename in ["_uqp_archive_identity.json", "offsets/0", "commits/0"]:
                path = spark._jvm.org.apache.hadoop.fs.Path(prefix + "/" + filename)
                fs = path.getFileSystem(spark.sparkContext._jsc.hadoopConfiguration())
                assert fs.getFileStatus(path).getLen() > 0, path
                checked.append(path.toString())
        proof = {"rows": [r.asDict() for r in records.collect()], "files": [r.asDict() for r in files.collect()],
                 "snapshots": [r.asDict() for r in snapshots.collect()], "checkpointObjectsVerified": checked}
        print("RECEIPT_PROOF=" + json.dumps(proof))
    spark.stop()


def verify(data, expected_files, source_id, warehouse):
    rows = {(r["source_id"], r["engine"], r["query_id"]): r for r in data["rows"]}
    assert len(rows) == len(data["rows"]), "duplicate query identities"
    assert data["files"] and all(f["file_path"].startswith(warehouse + "/") for f in data["files"])
    verified = []
    for path in expected_files:
        document = json.loads(path.read_text(encoding="utf-8"))
        expected = document if isinstance(document, list) else [document["normalized"]]
        for row in expected:
            actual = rows[source_id, row["engine"], row["query_id"]]
            for field, value in row.items():
                if field == "ended_at":
                    assert datetime.fromisoformat(actual[field].replace("Z", "+00:00")) == datetime.fromisoformat(value.replace("Z", "+00:00"))
                else:
                    assert actual[field] == value, (row["query_id"], field, actual[field], value)
            verified.append(row["query_id"])
    assert verified, "no expected completions supplied"
    return verified


def run(args):
    from real_archive_e2e import ADAPTER, TRINO, DockerFailure, docker, start_kafka

    if docker("network", "inspect", "-f", "{{.Internal}}", args.network).strip() != "true":
        raise ValueError("the test requires an isolated internal Docker network")
    if not all(re.fullmatch(r"s3a://[A-Za-z0-9.-]+/[A-Za-z0-9/_.=-]+", p)
               for p in [args.receipt_dir, args.warehouse_prefix, args.checkpoint_prefix]):
        raise ValueError("the receipt, warehouse and checkpoint paths must be separate S3A test prefixes")
    for writable in (args.warehouse_prefix, args.checkpoint_prefix):
        if (writable.rstrip("/") + "/").startswith(args.receipt_dir.rstrip("/") + "/"):
            raise ValueError("use a scratch prefix outside the receipt input")
    if (args.checkpoint_endpoint and args.checkpoint_endpoint != args.s3_endpoint
            and urlsplit(args.checkpoint_prefix).netloc in {urlsplit(args.warehouse_prefix).netloc,
                                                           urlsplit(args.receipt_dir).netloc}):
        raise ValueError("a different S3A endpoint needs its own bucket name")
    ident = uuid.uuid4().hex[:12]
    warehouse = args.warehouse_prefix.rstrip("/") + "/uqp-archive-e2e-" + ident
    checkpoint = args.checkpoint_prefix.rstrip("/") + "/uqp-archive-e2e-" + ident
    prefixes = [checkpoint + "/primary", checkpoint + "/replay"]
    hms, broker, runner = ["archive-" + role + "-" + ident for role in ("hms", "kafka", "spark")]
    test_mount = str(Path(__file__).resolve().parent) + ":/fixture:ro"
    stages = []
    with ExitStack() as clean:
        def start(name, *options):
            container = docker("run", "-d", "--pull=never", "--name", name, "--network", args.network,
                               "--env-file", str(args.env_file.resolve()), *options).strip()
            clean.callback(docker, "rm", "-fv", container)

        start(hms, "--memory=1150m", "-v", test_mount, "-v", str(args.hms_jars.resolve()) + ":/extra:ro",
              "--workdir", "/tmp", "--entrypoint", "java", args.hms_image,
              "--add-opens=java.base/java.net=ALL-UNNAMED", "--add-opens=java.base/java.lang=ALL-UNNAMED",
              "--add-opens=java.base/java.nio=ALL-UNNAMED", "-Xmx700m", "-cp", "/opt/spark/jars/*:/extra/*",
              "/fixture/StartMetaStore.java", args.s3_endpoint, args.region)
        start_kafka(clean, args.network, broker, broker, args.kafka_image)
        start(runner, "--memory=3g", "-v", test_mount, "--entrypoint", "sleep", args.archive_image, "infinity")
        for attempt in range(50):
            try:
                docker("exec", runner, "python3", "-c", "import socket,sys; socket.create_connection((sys.argv[1],9083),1)", hms)
                break
            except DockerFailure:
                if attempt == 49 or docker("inspect", "-f", "{{.State.Running}}", hms).strip() != "true":
                    raise
                time.sleep(2)
        for topic in [TRINO, ADAPTER]:
            docker("exec", broker, "/opt/kafka/bin/kafka-topics.sh", "--bootstrap-server", broker + ":9092",
                   "--create", "--topic", topic, "--partitions", "1", "--replication-factor", "1", timeout=60)
        offsets = docker("exec", broker, "/opt/kafka/bin/kafka-get-offsets.sh", "--bootstrap-server", broker + ":9092").splitlines()
        assert set(offsets) == {TRINO + ":0:0", ADAPTER + ":0:0"}, offsets

        cfg = {"spark.ui.enabled": "false", "spark.sql.shuffle.partitions": "2", "spark.sql.session.timeZone": "UTC",
               "spark.sql.extensions": "org.apache.iceberg.spark.extensions.IcebergSparkSessionExtensions",
               "spark.sql.catalog.ice": "org.apache.iceberg.spark.SparkCatalog", "spark.sql.catalog.ice.type": "hive",
               "spark.sql.catalog.ice.uri": f"thrift://{hms}:9083", "spark.sql.catalog.ice.warehouse": warehouse,
               "spark.sql.catalog.ice.io-impl": "org.apache.iceberg.aws.s3.S3FileIO",
               "spark.sql.catalog.ice.s3.endpoint": args.s3_endpoint, "spark.sql.catalog.ice.s3.path-style-access": "true",
               "spark.sql.catalog.ice.client.region": args.region, "spark.hadoop.fs.s3a.endpoint": args.s3_endpoint,
               "spark.hadoop.fs.s3a.endpoint.region": args.region, "spark.hadoop.fs.s3a.path.style.access": "true",
               "spark.hadoop.fs.s3a.connection.ssl.enabled": str(args.s3_endpoint.startswith("https://")).lower(),
               "spark.hadoop.fs.s3a.aws.credentials.provider": "software.amazon.awssdk.auth.credentials.EnvironmentVariableCredentialsProvider",
               "spark.sql.streaming.checkpointFileManagerClass": ABORTABLE}
        if args.checkpoint_endpoint:
            key = "spark.hadoop.fs.s3a.bucket." + urlsplit(args.checkpoint_prefix).netloc
            cfg[key + ".endpoint"] = args.checkpoint_endpoint
            cfg[key + ".connection.ssl.enabled"] = str(args.checkpoint_endpoint.startswith("https://")).lower()
        conf = [item for k,v in cfg.items() for item in ("--conf", k + "=" + v)]
        command = ["exec", runner, "/opt/spark/bin/spark-submit", "--master", "local[2]", "--driver-memory", "1g",
                   *conf, "--py-files", APP + "/usage_events.py"]

        def submit(label, *options):
            print(label, flush=True)
            start_time = time.monotonic()
            output = docker(*command, *options, timeout=450)
            stages.append({"stage": label, "seconds": round(time.monotonic() - start_time, 2)})
            return output

        submit("create Hive namespace with S3 storage", PROBE, "init", warehouse + "/receipt")
        job = [APP + "/usage_archive.py", "kafka", "--table", TABLE, "--source-id", args.source_id,
               "--bootstrap-servers", broker + ":9092", "--reconcile-dir", args.receipt_dir, "--checkpoint"]
        submit("read native receipts from S3 with both Kafka topics empty", *job, prefixes[0])
        submit("restart with the same persistent checkpoint", *job, prefixes[0])
        submit("replay receipts from a fresh persistent checkpoint", *job, prefixes[1])
        result = submit("inspect durable table and both committed checkpoints", PROBE, "verify", *prefixes)
        data = json.loads(next(line for line in result.splitlines() if line.startswith("RECEIPT_PROOF=")).partition("=")[2])
        verified = verify(data, args.expected, args.source_id, warehouse)
        image_id = docker("inspect", "-f", "{{.Image}}", runner).strip()
    return {"passed": True, "completedUtc": datetime.now(timezone.utc).isoformat(), "archiveImage": args.archive_image,
            "imageId": image_id, "input": args.receipt_dir, "warehouse": warehouse, "checkpoints": prefixes,
            "checkpointEndpoint": args.checkpoint_endpoint or args.s3_endpoint, "warehouseEndpoint": args.s3_endpoint,
            "checkpointManager": ABORTABLE, "verifiedQueryIds": verified, "emptyKafkaEndOffsets": offsets,
            "stages": stages, "physicalTable": data, "isolatedSparkHmsKafkaRemoved": True}


if __name__ == "__main__":
    if len(sys.argv) > 1 and sys.argv[1] in {"init", "verify"}:
        spark_probe(sys.argv[1], sys.argv[2:])
    else:
        from real_archive_e2e import KAFKA, SPARK

        parser = argparse.ArgumentParser(description=__doc__)
        for option in ["network", "archive-image", "source-id", "s3-endpoint", "receipt-dir", "warehouse-prefix", "checkpoint-prefix"]:
            parser.add_argument("--" + option, required=True)
        for option in ["env-file", "hms-jars", "evidence"]:
            parser.add_argument("--" + option, required=True, type=Path)
        parser.add_argument("--expected", action="append", required=True, type=Path)
        parser.add_argument("--checkpoint-endpoint")
        parser.add_argument("--region", default="us-east-1")
        parser.add_argument("--hms-image", default=SPARK)
        parser.add_argument("--kafka-image", default=KAFKA)
        args = parser.parse_args()
        evidence = run(args)
        args.evidence.parent.mkdir(parents=True, exist_ok=True)
        args.evidence.write_text(json.dumps(evidence, indent=2) + "\n", encoding="utf-8")
        print("PASS", args.evidence)
