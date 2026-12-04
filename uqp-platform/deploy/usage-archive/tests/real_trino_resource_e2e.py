"""Check real Trino Kafka statistics against a signed S3 receipt for a Parquet scan.

Use a receiver image built from this checkout and a locally verified Linux amd64
MinIO server binary. Requires the local Trino 484 and Kafka 3.9.0 images; no
host ports, preexisting buckets or production credentials are used.
"""
import argparse
from contextlib import ExitStack
from pathlib import Path
import secrets
import subprocess
import sys
from tempfile import TemporaryDirectory
import time
from uuid import uuid4

from real_archive_e2e import KAFKA, docker, start_kafka


def run(args):
    args.output.mkdir(parents=True, exist_ok=True)
    out = args.output.resolve()
    uid = uuid4().hex[:12]
    network = "uqp-resource-" + uid
    broker = "uqp-resource-kafka-" + uid
    with ExitStack() as clean:
        folder = Path(clean.enter_context(TemporaryDirectory(prefix="uqp-resource-")))
        token = folder / "trino"
        token.write_text(secrets.token_hex(32), encoding="ascii")
        (folder / "adapter").write_text(secrets.token_hex(32), encoding="ascii")
        access, secret = "probe" + uid, secrets.token_hex(24)
        auth = folder / "minio.env"
        auth.write_text(f"MINIO_ROOT_USER={access}\nMINIO_ROOT_PASSWORD={secret}\n", encoding="ascii")
        env = folder / "s3.env"
        env.write_text(f"AWS_ACCESS_KEY_ID={access}\nAWS_SECRET_ACCESS_KEY={secret}\n"
                       "AWS_DEFAULT_REGION=us-east-1\nAWS_ENDPOINT_URL_S3=http://s3:9000\n", encoding="ascii")
        docker("network", "create", "--internal", network)
        clean.callback(docker, "network", "rm", network)
        start_kafka(clean, network, broker, "broker", args.kafka_image)
        def service(*command):
            ident = docker("run", "-d", "--pull=never", "--network", network, *command).strip()
            clean.callback(docker, "rm", "-fv", ident)
            return ident

        service("--network-alias", "s3", "--memory", "512m", "--cpus", "2", "--env-file", str(auth),
                "--tmpfs", "/data:rw,mode=1777", "-e", "MINIO_BROWSER=off",
                "-v", str(args.minio_binary.resolve()) + ":/fixture/minio:ro", "--entrypoint", "/fixture/minio",
                args.receiver_image, "server", "/data")
        check_bucket = (
            "import boto3,time\nc=boto3.client('s3');\nfor attempt in range(20):\n"
            " try: c.create_bucket(Bucket='usage-probe'); break\n"
            " except Exception:\n  if attempt==19: raise\n  time.sleep(1)"
        )
        docker("run", "--rm", "--pull=never", "--network", network, "--env-file", str(env),
               "--entrypoint", "python", args.receiver_image, "-c", check_bucket)
        service("--network-alias", "receiver", "--env-file", str(env),
                "-v", f"{token}:/tokens/trino:ro", "-v", f"{folder/'adapter'}:/tokens/adapter:ro",
                "-e", "UQP_RECEIPT_TRINO_TOKEN_FILE=/tokens/trino", "-e", "UQP_RECEIPT_ADAPTER_TOKEN_FILE=/tokens/adapter",
                "-e", "UQP_RECEIPT_SOURCE_ID=resource-probe", "-e", "UQP_RECEIPT_PREFIX=receipts",
                "-e", "UQP_RECEIPT_BUCKET=usage-probe", "-e", "UQP_RECEIPT_ALLOW_HTTP_S3=1", args.receiver_image)
        for attempt in range(20):
            try:
                docker("exec", broker, "/opt/kafka/bin/kafka-topics.sh", "--bootstrap-server", "broker:9092",
                       "--create", "--if-not-exists", "--topic", "uqp-audit-trino", "--partitions", "1",
                       "--replication-factor", "1", timeout=12)
                break
            except (RuntimeError, subprocess.TimeoutExpired):
                if attempt == 19:
                    raise
                time.sleep(1)
        subprocess.run([sys.executable, "-B", str(Path(__file__).with_name("real_trino_receipt_e2e.py")),
                        "run", "--network", network, "--receiver-url", "http://receiver:8080/v1/receipts/trino",
                        "--token-file", str(token), "--s3-env-file", str(env), "--reader-image", args.receiver_image,
                        "--trino-image", args.trino_image, "--bucket", "usage-probe", "--prefix", "receipts/resource-probe",
                        "--file-scan", "--kafka-container", broker, "--kafka-bootstrap", "broker:9092",
                        "--raw-event", str(out/"trino-resource-raw.jsonl"),
                        "--receipt-file", str(out/"trino-resource-receipt.jsonl"), "--report",
                        str(out/"trino-resource.json")], check=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--receiver-image", required=True)
    parser.add_argument("--minio-binary", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--kafka-image", default=KAFKA)
    parser.add_argument("--trino-image", default="trinodb/trino:484")
    run(parser.parse_args())
