"""Run a disposable Trino 484 query and verify its native HTTP receipt in S3.

Run against a disposable Docker network with a ready receiver and S3 bucket. Pass
the test-only receiver token file and S3 reader env file. No host ports are used.
Optionally add a Kafka listener to compare both routes and --file-scan to measure
a real Parquet read. --kafka-container must name a disposable broker container
with the Kafka CLI and the topic uqp-audit-trino already created.
"""
import argparse
from decimal import Decimal, ROUND_HALF_UP
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
from tempfile import TemporaryDirectory
import time
from urllib.error import URLError
from urllib.request import Request, urlopen
from uuid import uuid4


ACCOUNT = "receipt-e2e"
TENANT = "receipt-tenant"
GROUP = "receipt-rg"
CID = "10"
TAGS = f"uqp.rg={GROUP},uqp.wl=AGENT,uqp.tenant={TENANT},uqp.ds={CID}"


def query_json(request):
    with urlopen(request, timeout=15) as response:
        return json.load(response)


def wait_ready(origin):
    deadline = time.monotonic() + 150
    while time.monotonic() < deadline:
        try:
            info = query_json(origin + "/v1/info")
            if not info["starting"]:
                break
        except (URLError, ConnectionError, TimeoutError):
            pass
        time.sleep(1)
    else:
        raise TimeoutError("Trino did not become ready")
    if info["nodeVersion"]["version"] != "484":
        raise AssertionError("this test requires Trino 484")


def execute(origin, sql):
    request = Request(origin + "/v1/statement", data=sql.encode(), headers={
        "X-Trino-User": ACCOUNT, "X-Trino-Client-Tags": TAGS,
    })
    page = query_json(request)
    qid = page["id"]
    rows = []
    deadline = time.monotonic() + 60
    while True:
        if "error" in page:
            raise RuntimeError(f"Trino fixture SQL failed: {page['error']['errorName']}: {page['error']['message']}")
        assert page["id"] == qid
        rows.extend(page.get("data", []))
        if not page.get("nextUri"):
            break
        if time.monotonic() >= deadline:
            raise TimeoutError(f"query {qid} did not finish")
        page = query_json(page["nextUri"])
    assert page["stats"]["state"] == "FINISHED"
    return qid, rows


def query_trino(host, file_scan):
    origin = f"http://{host}:8080"
    wait_ready(origin)
    marker = "private_receipt_query_" + uuid4().hex
    table = "tpch.tiny.orders"
    if file_scan:
        execute(origin, "CREATE SCHEMA scan.fixture WITH (location='local:///metastore/fixture')")
        execute(origin, "CREATE TABLE scan.fixture.orders WITH (format='PARQUET') "
                        "AS SELECT orderkey FROM tpch.tiny.orders")
        table = "scan.fixture.orders"
    qid, rows = execute(origin, f"SELECT sum(orderkey % 11), count(*) FROM {table} /* {marker} */")
    assert len(rows) == 1 and int(rows[0][0]) > 0 and int(rows[0][1]) == 15000, rows
    return qid, marker


def read_receipt(args):
    import boto3
    from usage_events import normalize_event

    qid, marker = query_trino(args.host, args.file_scan)
    s3 = boto3.client("s3", endpoint_url=os.environ["AWS_ENDPOINT_URL_S3"])
    prefix = args.prefix.strip("/") + "/"
    deadline = time.monotonic() + 65
    seen = set()
    while time.monotonic() < deadline:
        listing = s3.get_paginator("list_objects_v2").paginate(Bucket=args.bucket, Prefix=prefix)
        for page in listing:
            for item in page.get("Contents", []):
                key = item["Key"]
                if key in seen or not key.endswith(".jsonl"):
                    continue
                seen.add(key)
                stream = s3.get_object(Bucket=args.bucket, Key=key)["Body"]
                try:
                    raw = stream.read()
                finally:
                    stream.close()
                receipt = json.loads(raw)
                if receipt.get("metadata", {}).get("queryId") != qid:
                    continue
                digest = hashlib.sha256(raw).hexdigest()
                assert key == f"{prefix}{digest}.jsonl"
                assert set(receipt) == {"metadata", "context", "statistics", "endTime"}
                assert set(receipt["metadata"]) == {"queryId", "queryState"}
                assert set(receipt["context"]) == {"user", "clientTags"}
                allowed = {"cpuTime", "wallTime", "queuedTime", "executionTime",
                           "physicalInputBytes", "physicalInputRows", "processedInputBytes", "processedInputRows",
                           "outputBytes", "outputRows", "writtenBytes", "writtenRows",
                           "peakUserMemoryBytes", "spilledBytes"}
                assert set(receipt["statistics"]) == allowed, sorted(receipt["statistics"])
                assert marker.encode() not in raw and b"select " not in raw.lower()
                row = normalize_event(raw)
                expected = {"query_id": qid, "engine": "TRINO", "state": "FINISHED",
                            "tenant": TENANT, "cid": CID, "account": ACCOUNT,
                            "meter": "cpu", "resource_group": GROUP}
                assert {field: row[field] for field in expected} == expected, row
                assert row["cpu_ms"] == row["usage_ms"] and row["cpu_ms"] > 0, row
                assert row["physical_input_rows"] == 15000 and row["output_rows"] == 1, row
                assert row["processed_input_rows"] == 15000 and row["output_bytes"] > 0, row
                assert row["written_bytes"] == row["written_rows"] == 0, row
                if args.file_scan:
                    assert row["physical_input_bytes"] > 0 and row["processed_input_bytes"] > 0, row
                row["ended_at"] = row["ended_at"].isoformat()
                return {"trino_version": "484", "file_scan": args.file_scan, "query_id": qid,
                        "s3_key": key, "s3_bucket": args.bucket, "s3_sha256": digest,
                        "receipt": receipt, "normalized": row}
        time.sleep(1)
    raise TimeoutError(f"no independent S3 completion for {qid}")


def run(args):
    def docker(*command, **kwargs):
        return subprocess.run(["docker", *command], check=True, capture_output=True, **kwargs)

    token = args.token_file.read_text(encoding="ascii").strip()
    if not re.fullmatch(r"[A-Za-z0-9._~-]{32,}", token):
        raise ValueError("use a URL-safe test token of at least 32 characters")
    with TemporaryDirectory(prefix="uqp-trino-receipt-") as temp:
        work = Path(temp)
        files = {
            "config.properties": "coordinator=true\nnode-scheduler.include-coordinator=true\n"
                "discovery.uri=http://localhost:8080\n"
                "event-listener.config-files=/etc/trino/http-receipt.properties\n",
            "http-receipt.properties": "event-listener.name=http\n"
                "http-event-listener.log-completed=true\n"
                f"http-event-listener.connect-ingest-uri={args.receiver_url}\n"
                "http-event-listener.connect-http-headers=Authorization:Bearer ${ENV:RECEIPT_TEST_TOKEN}\n"
                "http-event-listener.connect-retry-count=3\n",
            "jvm.config": "-server\n-Xms256m\n-Xmx1g\n-XX:ActiveProcessorCount=2\n"
                "-Djdk.attach.allowAttachSelf=true\n",
        }
        if args.kafka_container:
            if not args.kafka_bootstrap:
                raise ValueError("--kafka-container requires --kafka-bootstrap")
            files["config.properties"] = files["config.properties"].rstrip() + ",/etc/trino/kafka.properties\n"
            files["kafka.properties"] = (
                "event-listener.name=kafka\nkafka-event-listener.publish-created-event=false\n"
                "kafka-event-listener.publish-completed-event=true\n"
                f"kafka-event-listener.broker-endpoints={args.kafka_bootstrap}\n"
                "kafka-event-listener.completed-event.topic=uqp-audit-trino\n"
                "kafka-event-listener.excluded-fields=plan,ioMetadata\n"
            )
        if args.file_scan:
            files["catalog/scan.properties"] = (
                "connector.name=hive\nhive.metastore=file\nhive.metastore.catalog.dir=local:///metastore\n"
                "fs.local.enabled=true\nlocal.location=/tmp\n"
            )
        mounts = []
        for name, contents in files.items():
            path = work / name
            path.parent.mkdir(exist_ok=True)
            path.write_text(contents, encoding="ascii", newline="\n")
            mounts.extend(("-v", f"{path}:/etc/trino/{name}:ro"))
        name = "uqp-trino-receipt-" + uuid4().hex[:12]
        container = docker("run", "-d", "--pull=never", "--name", name, "--network", args.network,
                           "--memory", "1800m", "-e", "RECEIPT_TEST_TOKEN", *mounts, args.trino_image,
                           env={**os.environ, "RECEIPT_TEST_TOKEN": token}).stdout.decode().strip()
        try:
            if args.file_scan:
                docker("exec", container, "mkdir", "-p", "/tmp/metastore/fixture")
            try:
                probe = docker("run", "--rm", "-i", "--pull=never", "--network", args.network,
                               "--env-file", str(args.s3_env_file), "--entrypoint", "python",
                               args.reader_image, "-", "probe", "--host", name, "--bucket", args.bucket,
                               "--prefix", args.prefix, *(["--file-scan"] if args.file_scan else []),
                               input=Path(__file__).read_bytes(), timeout=305)
            except subprocess.CalledProcessError as exc:
                # Only expose the probe traceback. Trino startup logs may contain configured headers.
                raise RuntimeError(exc.stderr.decode(errors="replace")[-3000:]) from None
            evidence = json.loads(probe.stdout)
            evidence["kafka_configured"] = bool(args.kafka_container)
            if args.kafka_container:
                messages = docker("exec", args.kafka_container, "/opt/kafka/bin/kafka-console-consumer.sh",
                                  "--bootstrap-server", args.kafka_bootstrap, "--topic", "uqp-audit-trino",
                                  "--from-beginning", "--timeout-ms", "8000", timeout=35).stdout.splitlines()
                kafka = next(msg for msg in messages
                             if json.loads(msg)["eventPayload"]["metadata"]["queryId"] == evidence["query_id"])
                sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
                from usage_events import normalize_event
                row = normalize_event(kafka)
                assert row == normalize_event(json.dumps(evidence["receipt"])), "Kafka and HTTP receipt metrics differ"
                row["ended_at"] = row["ended_at"].isoformat()
                evidence["normalized"] = row
                # Independent coverage against the engine payload, including s -> ms conversion.
                stats = json.loads(kafka, parse_float=Decimal)["eventPayload"]["statistics"]
                for src, dest in {
                    "physicalInputBytes": "physical_input_bytes", "physicalInputRows": "physical_input_rows",
                    "processedInputBytes": "processed_input_bytes", "processedInputRows": "processed_input_rows",
                    "outputRows": "output_rows", "outputBytes": "output_bytes",
                    "writtenRows": "written_rows", "writtenBytes": "written_bytes",
                    "peakUserMemoryBytes": "peak_user_memory_bytes", "spilledBytes": "spilled_bytes",
                }.items():
                    assert stats[src] == row[dest], (src, stats[src], row[dest])
                for src, dest in (("cpuTime", "cpu_ms"), ("wallTime", "wall_ms"),
                                  ("queuedTime", "queued_ms"), ("executionTime", "execution_ms")):
                    assert (stats[src] * 1000).to_integral_value(rounding=ROUND_HALF_UP) == row[dest], src
                if args.raw_event:
                    args.raw_event.write_bytes(kafka + b"\n")
                if args.receipt_file:
                    receipt = json.dumps(evidence["receipt"], sort_keys=True, separators=(",", ":"), ensure_ascii=False)
                    data = (receipt + "\n").encode()
                    assert hashlib.sha256(data).hexdigest() == evidence["s3_sha256"]
                    args.receipt_file.write_bytes(data)
                evidence["matched_kafka_resource_metrics"] = True
        finally:
            docker("rm", "-fv", container)
    args.report.parent.mkdir(parents=True, exist_ok=True)
    args.report.write_text(json.dumps(evidence, indent=2) + "\n", encoding="utf-8")
    print(f"{evidence['query_id']} -> {evidence['s3_key']} ({evidence['normalized']['usage_ms']} ms CPU)")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_subparsers(dest="mode", required=True)
    local = modes.add_parser("run")
    local.add_argument("--network", required=True)
    local.add_argument("--receiver-url", required=True)
    local.add_argument("--token-file", type=Path, required=True)
    local.add_argument("--s3-env-file", type=Path, required=True)
    local.add_argument("--report", type=Path, required=True)
    local.add_argument("--trino-image", default="trinodb/trino:484")
    local.add_argument("--reader-image", required=True, help="receipt image with boto3 and usage_events")
    local.add_argument("--kafka-container")
    local.add_argument("--kafka-bootstrap", help="disposable broker address on the test network")
    local.add_argument("--raw-event", type=Path, help="optional export of the synthetic query's raw Kafka JSONL")
    local.add_argument("--receipt-file", type=Path, help="optional export of the exact S3 JSONL")
    probe = modes.add_parser("probe")
    probe.add_argument("--host", required=True)
    for sub in (local, probe):
        sub.add_argument("--bucket", required=True)
        sub.add_argument("--prefix", required=True)
        sub.add_argument("--file-scan", action="store_true", help="scan a real disposable Parquet table")
    options = parser.parse_args()
    if options.mode == "probe":
        print(json.dumps(read_receipt(options)))
    else:
        run(options)
