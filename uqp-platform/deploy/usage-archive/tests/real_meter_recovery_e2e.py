"""Replay a recent real_trino_receipt_e2e.py receipt twice into a disposable online Meter.

Requires locally available Kafka, Redis and UQP usage-meter images. The receipt
must still be inside the seven-day quota window. No host ports are published.
"""
import argparse
from contextlib import ExitStack
from datetime import datetime, timedelta, timezone
import hashlib
import json
from pathlib import Path
import re
import subprocess
import time
from uuid import uuid4

from real_archive_e2e import ADAPTER, KAFKA, TRINO, docker


TOPIC = "uqp-usage-recovery"
GROUP = "receipt-recovery-e2e"
DAY_OFFSET = timezone(timedelta(hours=8))


def wait_for(check, description):
    deadline = time.monotonic() + 70
    while time.monotonic() < deadline:
        try:
            result = check()
            if result:
                return result
        except (RuntimeError, subprocess.TimeoutExpired):
            pass
        time.sleep(1)
    raise TimeoutError(description)


def run(args):
    proof = json.loads(args.receipt_report.read_text(encoding="utf-8"))
    line = json.dumps(proof["receipt"], ensure_ascii=False, sort_keys=True, separators=(",", ":")) + "\n"
    assert hashlib.sha256(line.encode()).hexdigest() == proof["s3_sha256"], "S3 receipt checksum mismatch"
    row = proof["normalized"]
    qid = proof["receipt"]["metadata"]["queryId"]
    assert row["query_id"] == qid and row["meter"] == "cpu" and row["usage_ms"] > 0
    end = datetime.fromisoformat(row["ended_at"]).astimezone(DAY_OFFSET).date()
    age = (datetime.now(DAY_OFFSET).date() - end).days
    if not 0 <= age < 7:
        raise ValueError("run the real Trino receipt probe again to obtain a recent S3 completion")
    suffix = f":cpu:{end:%Y%m%d}"
    tag = "{" + row["resource_group"] + "}"
    rg_key = "uqp:usage:rg:" + tag + suffix
    account_key = "uqp:usage:acct:" + tag + suffix
    dedupe_key = "uqp:metered:" + tag + ":" + qid
    name = "uqp-meter-recovery-" + uuid4().hex[:10]
    with ExitStack() as clean:
        net = docker("network", "create", "--internal", name).strip()
        clean.callback(docker, "network", "rm", net)

        def service(alias, image, memory, env):
            variables = [item for k, v in env.items() for item in ("-e", f"{k}={v}")]
            cid = docker("run", "-d", "--pull=never", "--name", name + "-" + alias, "--network", net,
                         "--network-alias", alias, "--memory", memory, *variables, image).strip()
            clean.callback(docker, "rm", "-fv", cid)
            return cid

        kafka = service("broker", args.kafka_image, "1g", {
            "KAFKA_PROCESS_ROLES": "broker,controller", "KAFKA_NODE_ID": "1",
            "KAFKA_CONTROLLER_QUORUM_VOTERS": "1@broker:9093", "KAFKA_CONTROLLER_LISTENER_NAMES": "CONTROLLER",
            "KAFKA_INTER_BROKER_LISTENER_NAME": "PLAINTEXT",
            "KAFKA_LISTENER_SECURITY_PROTOCOL_MAP": "CONTROLLER:PLAINTEXT,PLAINTEXT:PLAINTEXT",
            "KAFKA_LISTENERS": "PLAINTEXT://:9092,CONTROLLER://:9093",
            "KAFKA_ADVERTISED_LISTENERS": "PLAINTEXT://broker:9092",
            "KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR": "1", "KAFKA_HEAP_OPTS": "-Xms256m -Xmx384m",
        })
        redis = service("redis", args.redis_image, "128m", {})

        def broker(command, *params, stdin=None, timeout=30):
            return docker("exec", "-i", kafka, "/opt/kafka/bin/kafka-" + command + ".sh",
                          "--bootstrap-server", "broker:9092", *params, stdin=stdin, timeout=timeout)

        def redis_cli(*params):
            return docker("exec", redis, "redis-cli", "--raw", *params).strip()

        wait_for(lambda: broker("topics", "--list", timeout=8) is not None, "Kafka did not start")
        topics = [TRINO, ADAPTER, TOPIC]
        for topic in topics:
            broker("topics", "--create", "--topic", topic, "--partitions", "1", "--replication-factor", "1")
        meter = service("meter", args.meter_image, "384m", {
            "UQP_KAFKA_BOOTSTRAP_SERVERS": "broker:9092", "UQP_REDIS_URI": "redis://redis:6379/0",
            "UQP_KAFKA_TOPICS": ",".join(topics), "UQP_KAFKA_GROUP_ID": GROUP, "UQP_USAGE_DAY_OFFSET": "+08:00",
        })

        def http(path):
            return docker("exec", redis, "wget", "-qO-", "http://meter:8081/" + path, timeout=10)

        def counters():
            metrics = http("metrics")
            result = {}
            for label in ("ok", "duplicate"):
                match = re.search(r'^uqp_usage_meter_processed_total\{meter="cpu",result="' + label
                                  + r'"\}\s+([0-9.e+]+)', metrics, re.M)
                assert match is not None, f"missing CPU {label} counter"
                result[label] = int(float(match[1]))
            return result

        def buckets():
            return {"group_ms": int(redis_cli("GET", rg_key) or 0),
                    "account_ms": int(redis_cli("HGET", account_key, row["account"]) or 0),
                    "dedupe_marker": int(redis_cli("GET", dedupe_key) or 0)}

        wait_for(lambda: json.loads(http("readyz"))["ready"], "Usage Meter did not become ready")
        before = buckets()
        assert before == {"group_ms": 0, "account_ms": 0, "dedupe_marker": 0}
        stages = []
        for n in (1, 2):
            broker("console-producer", "--topic", TOPIC, "--producer-property", "acks=all", stdin=line)
            expected = {"ok": 1, "duplicate": n - 1}
            wait_for(lambda: counters() == expected, f"Meter did not report {expected}")
            observed = buckets()
            assert observed == {"group_ms": row["usage_ms"], "account_ms": row["usage_ms"], "dedupe_marker": 1}
            stages.append({"published": n, "redis": observed, "meter_counts": counters()})

        def fully_committed():
            result = broker("consumer-groups", "--group", GROUP, "--describe")
            for entry in result.splitlines():
                columns = entry.split()
                if columns[:3] == [GROUP, TOPIC, "0"] and columns[3:6] == ["2", "2", "0"]:
                    return {"partition": 0, "committed": 2, "log_end": 2, "lag": 0}
            return None

        offsets = wait_for(fully_committed, "consumer group did not commit both recovery records")
        version = next(item.removeprefix("redis_version:") for item in redis_cli("INFO", "server").splitlines()
                       if item.startswith("redis_version:"))
        components = {}
        for alias, image, cid in (("kafka", args.kafka_image, kafka), ("redis", args.redis_image, redis),
                                  ("usage_meter", args.meter_image, meter)):
            components[alias] = {"image": image, "image_id": docker("inspect", "-f", "{{.Image}}", cid).strip()}
        components["redis"]["version"] = version
        components["kafka"]["version"] = broker("topics", "--version").strip()
    return {"query_id": qid, "source_receipt_sha256": proof["s3_sha256"], "topic": TOPIC,
            "consumer_topics": topics, "components": components, "ended_at": row["ended_at"],
            "quota_day": end.isoformat(), "day_offset": "+08:00", "before": before,
            "after_each_publish": stages, "consumer_offsets": offsets,
            "checked_utc": datetime.now(timezone.utc).isoformat()}


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--receipt-report", type=Path, required=True)
    cli.add_argument("--report", type=Path, required=True)
    cli.add_argument("--meter-image", required=True)
    cli.add_argument("--redis-image", default="redis:7-alpine")
    cli.add_argument("--kafka-image", default=KAFKA)
    options = cli.parse_args()
    report = run(options)
    options.report.parent.mkdir(parents=True, exist_ok=True)
    options.report.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(report["after_each_publish"]))
