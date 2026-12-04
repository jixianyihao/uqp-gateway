"""Verify private and tenant-wide grants against held Spark jobs through the analytic Gateway."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from pathlib import Path
import argparse
import hashlib
import json
import secrets
import subprocess
import sys
import tempfile
import time

CONTROL = "/tmp/uqp-spark-grant"


def serve():
    from pyspark.sql import SparkSession, functions as fn
    spark = SparkSession.builder.getOrCreate()
    Path(CONTROL).mkdir()

    @fn.udf("long")
    def hold(value):
        # The worker signals it is executing, then waits until the test releases this specific query.
        path = Path("/tmp/uqp-spark-grant")
        (path / f"started-{value}").touch()
        until = time.monotonic() + 180
        while not (path / f"release-{value}").exists():
            if time.monotonic() >= until:
                raise TimeoutError("Spark test task was not released")
            time.sleep(.2)
        return value

    for n in range(1, 6):
        spark.range(n, n + 1, numPartitions=1).select(hold("id").alias("value")).createOrReplaceGlobalTempView("grant_hold_" + str(n))
    context = spark.sparkContext
    context._jvm.org.apache.spark.sql.connect.service.SparkConnectService.start(context._jsc.sc())
    (Path(CONTROL) / "ready").write_text(spark.version)
    while True:
        time.sleep(1)


def verify(f):
    from real_tenant_extra import eventually
    a = f.args
    f.launch(with_trino=False)
    f.api("spark-pools", {"name": "pool-a", "maxConcurrency": 2}, method="PUT")
    token = secrets.token_hex(24)
    (f.tmp / "sc-token").write_text(token, encoding="ascii")
    f.start("parser", a.parser_image, ["--network-alias", "uqp-sql-parser.uqp.svc.cluster.local"])
    f.start("spark", a.connect_image, ["--cpus", "2", "--memory", "2g", "-e", "SPARK_CONNECT_AUTHENTICATE_TOKEN=" + token,
            *f.mount(Path(__file__).resolve(), "/tmp/grant.py"), "--entrypoint", "/opt/spark/bin/spark-submit"],
            ["--master", "local[2]", "--driver-memory", "768m", "--conf", "spark.ui.enabled=false",
             "--conf", "spark.sql.shuffle.partitions=2", "/tmp/grant.py", "--serve"])
    env = {"POD_NAME": "uqp-spark-adapter-0", "UQP_ADAPTER_GROUP": "spark-pool-a", "UQP_GROUP_SLUG": "spka",
           "UQP_ADAPTER_KIND": "SPARK", "UQP_ADAPTER_USAGE": "analytic", "UQP_REDIS_URI": "redis://redis:6379",
           "UQP_SPARK_CONNECT_URL": "sc://spark:15002", "UQP_SCS_TOKEN_FILE": "/fixture/sc-token",
           "UQP_GATEWAY_KEYS_DIR": "/fixture/keys-k1", "UQP_DRAIN_TIMEOUT_SEC": "1"}
    f.start("adapter", a.adapter_image, ["--network-alias", "uqp-spark-adapter.uqp.svc.cluster.local",
            *f.mount(f.tmp, "/fixture"), *f.mount(a.adapter_jar, "/app/uqp-adapter.jar"),
            *[arg for k, v in env.items() for arg in ("-e", k + "=" + v)]])

    def spark(*command):
        return f.docker("exec", f.prefix + "-spark", *command)
    version = eventually(lambda: spark("cat", CONTROL + "/ready"), "Spark Connect startup", 90)
    assert version == "4.3.0", version

    def submit(account, sql):
        return f.http("https://gateway:8443", "/v1/statement", "POST", sql,
                      {"Authorization": "Bearer person-" + account, "X-Trino-User": account,
                       "X-Trino-Catalog": "spark_default", "X-Trino-Schema": "default", "X-Uqp-Data-Source": "30",
                       "Content-Type": "text/plain; charset=utf-8"})

    def admission(account, n, transition=False):
        def attempt():
            r = submit(account, f"SELECT value FROM global_temp.grant_hold_{n}")
            # Never resubmit after an HTTP 200. Before the next snapshot, refusal creates no query.
            if r["status"] == 503 and "NO_HEALTHY_ADAPTER" in str(r["body"]):
                return None
            if transition and r["status"] == 429 and "TENANT_QUOTA_FULL" in str(r["body"]):
                return None
            if r["status"] != 200:
                raise ValueError(f"Spark submission refused: {r}")
            return r
        r = eventually(attempt, "Spark admission", 40)
        assert not r["body"].get("error"), r
        return r

    def reject(account, reason="TENANT_QUOTA_FULL", counts=None):
        r = submit(account, "SELECT value FROM global_temp.grant_hold_1")
        assert r["status"] == 429 and r["body"].get("code") == reason, r
        if counts is not None:
            assert (r["body"]["current"], r["body"]["limit"]) == counts, r
        return r["status"]

    def active(n, result):
        def started():
            if result.done():
                raise ValueError(f"Spark query finished before release: {result.result()}")
            return spark("test", "-e", CONTROL + f"/started-{n}") == ""
        eventually(started, f"Spark executor entered query {n}", 75)

    def members(key):
        return f.docker("exec", f.prefix + "-redis", "redis-cli", "--raw", "ZRANGE", "uqp:conc:" + key, "0", "-1").splitlines()

    def tenant_wide(pool):
        # Both accounts must be able to use the second shared slot. The independent Spark pool caps us at two.
        def start(account, n, transition=False):
            response = admission(account, n, transition)
            result = pool.submit(f.finish, account, response)
            active(n, result)
            return response["body"]["id"], result

        def complete(n, result):
            spark("touch", CONTROL + f"/release-{n}")
            rows = result.result(timeout=35)
            assert rows == [[n]], rows
            return rows

        def assert_shared(*ids):
            assert set(members("tenant_z:{quota_e2e}:spark")) == set(ids)
            assert set(members("pool_z:{pool-a}")) == set(ids)
            assert not members("tenant_extra_z:{quota_e2e}:spark")

        base, first = start("bob", 3)
        reject("bob", counts=(1, 1))
        ttl = 75
        grant = f.api("quota-overrides", {"tenant": "quota_e2e", "engine": "spark", "extraConcurrency": 2,
                                         "ttlSeconds": ttl, "reason": "Verify shared Spark executor admission"})
        grant_id = int(grant["id"])
        assert f.sql(f"SELECT account IS NULL FROM uqp_quota_override WHERE id={grant_id}", "uqp_gateway") == "t"
        # Bob never had a private grant, so his second admission proves the shared grant snapshot is active.
        bob, second = start("bob", 4, transition=True)
        assert_shared(base, bob)
        pool_status = reject("alice", reason="POOL_FULL", counts=(2, 2))
        assert_shared(base, bob)
        bob_rows = complete(4, second)
        alice, third = start("alice", 5)
        assert_shared(base, alice)

        eventually(lambda: f.sql(f"SELECT expires_at <= (clock_timestamp() AT TIME ZONE 'UTC') "
                                 f"FROM uqp_quota_override WHERE id={grant_id}", "uqp_gateway") == "t",
                   "natural shared Spark grant expiry", ttl + 10)
        assert not first.done() and not third.done()
        expiry_full = reject("alice", counts=(2, 1))
        assert_shared(base, alice)
        alice_rows = complete(5, third)
        expiry_base = reject("bob", counts=(1, 1))
        base_rows = complete(3, first)
        fresh_rows = f.finish("alice", admission("alice", 4))
        assert fresh_rows == [[4]], fresh_rows
        assert_shared()
        return {"grantId": grant_id, "ttlSeconds": ttl, "baseQuota": 1, "extraConcurrency": 2, "sparkPoolLimit": 2,
                "baseBobQueryId": base, "sharedAliceQueryId": alice, "sharedBobQueryId": bob,
                "poolFullStatus": pool_status, "twoRunningAtExpiryStatus": expiry_full,
                "oneRunningAfterExpiryStatus": expiry_base, "onlySharedMembership": True,
                "rows": {"baseBob": base_rows, "sharedAlice": alice_rows, "sharedBob": bob_rows, "afterExpiry": fresh_rows}}

    with ThreadPoolExecutor(max_workers=2) as pool:
        try:
            shared = admission("bob", 1)
            first = pool.submit(f.finish, "bob", shared)
            active(1, first)
            before = reject("alice")
            grant = f.api("quota-overrides", {"tenant": "quota_e2e", "engine": "spark", "account": "alice", "extraConcurrency": 1,
                                             "ttlSeconds": 120, "reason": "Verify Spark executor admission"})
            personal = admission("alice", 2, transition=True)
            second = pool.submit(f.finish, "alice", personal)
            active(2, second)
            shared_id, extra_id = shared["body"]["id"], personal["body"]["id"]
            assert members("tenant_z:{quota_e2e}:spark") == [shared_id]
            assert members("tenant_extra_acct_z:{quota_e2e}:spark:alice") == [extra_id]
            assert not members("tenant_extra_acct_z:{quota_e2e}:spark:bob")
            assert not members("tenant_extra_z:{quota_e2e}:trino")
            other, exhausted = reject("bob"), reject("alice")
            spark("touch", CONTROL + "/release-1", CONTROL + "/release-2")
            rows = [first.result(timeout=35), second.result(timeout=35)]
            assert rows == [[[1]], [[2]]], rows
            f.api("quota-overrides/" + str(grant["id"]), {}, method="DELETE")
            return {"sparkVersion": version, "sharedBobQueryId": shared_id, "exclusiveAliceQueryId": extra_id,
                    "bothObservedInExecutor": True, "sparkRedisMembershipChecked": True, "trinoExtraIndexEmpty": True,
                    "deniedBeforeGrant": before, "deniedOtherAccount": other, "deniedOverExtra": exhausted, "rows": rows,
                    "tenantWide": tenant_wide(pool)}
        finally:
            spark("touch", *(CONTROL + f"/release-{n}" for n in range(1, 6)))


def main():
    from real_tenant_extra import Fixture
    p = argparse.ArgumentParser(description=__doc__)
    for name in ("console-jar", "gateway-jar", "ha-jar", "adapter-jar"):
        p.add_argument("--" + name, required=True, type=lambda s: Path(s).resolve(strict=True))
    for name in ("gateway", "console", "adapter", "connect", "parser"):
        p.add_argument("--" + name + "-image", required=True)
    p.add_argument("--pg-image", default="postgres:15")
    p.add_argument("--redis-image", default="redis:7-alpine")
    p.add_argument("--python-image", default="python:3.12-slim-bookworm")
    p.add_argument("--output", required=True, type=Path)
    args = p.parse_args()
    args.output.mkdir(exist_ok=False, parents=True)
    with tempfile.TemporaryDirectory() as tmp, ExitStack() as clean:
        f = Fixture(args, Path(tmp), clean)
        try:
            proof = verify(f)
        except Exception:
            for role in ("spark", "adapter", "gateway", "parser"):
                log = subprocess.run(["docker", "logs", "--tail", "50", f.prefix + "-" + role], stdout=subprocess.PIPE,
                                     stderr=subprocess.STDOUT, text=True, encoding="utf-8", errors="replace").stdout
                (args.output / (role + ".log")).write_text(log.replace(f.password, "[redacted]"), encoding="utf-8")
            raise
    proof["jarSha256"] = {}
    for name in ("console_jar", "gateway_jar", "ha_jar", "adapter_jar"):
        with getattr(args, name).open("rb") as jar:
            proof["jarSha256"][name] = hashlib.file_digest(jar, "sha256").hexdigest()
    (args.output / "result.json").write_text(json.dumps(proof, indent=2), encoding="utf-8")
    print(json.dumps(proof))


if __name__ == "__main__":
    serve() if sys.argv[1:] == ["--serve"] else main()
