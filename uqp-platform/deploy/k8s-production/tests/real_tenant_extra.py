"""Verify an expiring personal concurrency grant through Console, Gateway and Trino.

Runs local Docker images on a private network. Real Trino reads lock-controlled PG
views so each admitted query can be observed in database execution across expiry.
"""
import argparse
import base64
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from datetime import datetime, timedelta, timezone
import hashlib
import json
from pathlib import Path
import secrets
import shutil
import ssl
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid


def probe():
    req = json.load(sys.stdin)
    data = req["body"].encode() if req.get("body") is not None else None
    request = urllib.request.Request(req["url"], data, req.get("headers", {}), method=req["method"])
    try:
        response = urllib.request.urlopen(request, context=ssl.create_default_context(cafile="/fixture/ca.pem"), timeout=15)
    except urllib.error.HTTPError as error:
        response = error
    with response:
        raw = response.read()
        print(json.dumps({"status": response.status, "body": json.loads(raw) if raw else None,
                          "cookie": (response.headers.get("Set-Cookie") or "").split(";")[0]}))


def prepare(tmp, pg_password):
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import rsa
    from cryptography.x509.oid import NameOID
    import yaml

    local = Path(__file__).resolve().parents[2] / "k8s-local"
    def config(path):
        return next(yaml.safe_load_all((local / path).read_text(encoding="utf-8")))["data"]
    def write(name, value):
        (tmp / name).parent.mkdir(parents=True, exist_ok=True)
        (tmp / name).write_bytes(value if isinstance(value, bytes) else value.encode())
    pem = serialization.Encoding.PEM
    def pair():
        key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
        return (key, key.private_bytes(pem, serialization.PrivateFormat.PKCS8, serialization.NoEncryption()),
                key.public_key().public_bytes(pem, serialization.PublicFormat.SubjectPublicKeyInfo))
    tls, private, _ = pair()
    now = datetime.now(timezone.utc)
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "quota-test")])
    cert = (x509.CertificateBuilder().subject_name(name).issuer_name(name).public_key(tls.public_key())
            .serial_number(x509.random_serial_number()).not_valid_before(now - timedelta(minutes=2))
            .not_valid_after(now + timedelta(hours=4)).add_extension(x509.BasicConstraints(ca=True, path_length=None), True)
            .add_extension(x509.SubjectAlternativeName([x509.DNSName("gateway"), x509.DNSName("console")]), False)
            .sign(tls, hashes.SHA256()).public_bytes(pem))
    write("ca.pem", cert)
    write("tls.key", private)
    write("server.pem", private + cert)
    for kid in ("k1", "c1"):
        _, private, public = pair()
        write(f"sign-{kid}/{kid}.key", private)
        write(f"keys-{kid}/{kid}.pem", public)
    write("master/v1.key", base64.b64encode(secrets.token_bytes(32)))
    write("master/active-version", "1")
    for caller in ("serving", "adapter"):
        write("tokens/" + caller, secrets.token_hex(32))
    write("enterprise.py", config("infra/05-mock-enterprise.yaml")["server.py"])
    trino = config("infra/04-trino.yaml")
    write("trino.properties", trino["config.properties"].replace("/etc/trino/gateway-keys/", "/fixture/keys-k1/"))
    write("jvm.config", "-server\n-Xms256m\n-Xmx1g\n-XX:ActiveProcessorCount=2\n-Djdk.attach.allowAttachSelf=true\n")
    write("memory.properties", "connector.name=postgresql\nconnection-url=jdbc:postgresql://pg:5432/postgres\n"
          + "connection-user=postgres\nconnection-password=" + pg_password + "\n")
    gateway = yaml.safe_load(config("apps/01-gateway-analytic.yaml")["config.yaml"]
                             .replace("uqp-mock-enterprise.uqp.svc.cluster.local", "enterprise"))
    gateway["serverConfig"].update({"http-server.https.keystore.path": "/fixture/server.pem",
                                    "uqp.auth.service-token.key-dir": "/fixture/keys-c1",
                                    "uqp.forward-sign.key-dir": "/fixture/sign-k1",
                                    "uqp.config.reload-interval": "5s", "uqp.redis.uri": "redis://redis:6379"})
    gateway["serverConfig"].pop("uqp.kafka.bootstrap-servers", None)
    gateway["dataStore"].update(jdbcUrl="jdbc:postgresql://pg:5432/uqp_gateway", user="postgres")
    gateway["monitor"]["taskDelay"] = "2s"
    write("gateway.yaml", json.dumps(gateway))


def eventually(fn, label, timeout=90):
    end = time.monotonic() + timeout
    while True:
        try:
            result = fn()
            if result:
                return result
            reason = "not ready"
        except (AssertionError, RuntimeError) as exc:
            reason = str(exc)
        if time.monotonic() >= end:
            raise TimeoutError(f"{label}: {reason}")
        time.sleep(0.5)


class Fixture:
    def __init__(self, args, tmp, cleanup):
        from real_adapter_owner import docker, mount
        self.docker, self.mount = docker, mount
        self.args, self.tmp, self.cleanup = args, tmp, cleanup
        self.prefix = "uqp-grant-" + uuid.uuid4().hex[:9]
        self.password = secrets.token_hex(20)
        self.services = []
        self.cookie = ""

    def start(self, role, image, opts=(), cmd=()):
        name = self.prefix + "-" + role
        self.docker("run", "-d", "--pull=never", "--network", self.prefix, "--network-alias", role,
                    "--name", name, *opts, image, *cmd)
        self.services.append(name)
        self.cleanup.callback(self.docker, "rm", "-fv", name)

    def sql(self, query, database="postgres"):
        return self.docker("exec", self.prefix + "-pg", "psql", "-v", "ON_ERROR_STOP=1", "-U", "postgres",
                           "-d", database, "-Atqc", query)

    def http(self, base, path, method="GET", body=None, headers=None):
        return json.loads(self.docker("exec", "-i", self.prefix + "-client", "python", "/entry.py", "_probe",
                                      stdin=json.dumps(dict(url=base + path, method=method, body=body, headers=headers or {}))))

    def api(self, path, body, method="POST"):
        res = self.http("https://console:8443", "/api/v1/" + path, method, json.dumps(body),
                        {"Cookie": self.cookie, "Content-Type": "application/json"})
        assert res["status"] == 200, (path, res)
        return res["body"]

    def launch(self, with_trino=True):
        a, m = self.args, self.mount
        prepare(self.tmp, self.password)
        self.docker("network", "create", "--internal", self.prefix)
        self.cleanup.callback(self.docker, "network", "rm", self.prefix)
        shared = m(self.tmp, "/fixture")
        self.start("pg", a.pg_image, ["-e", "POSTGRES_PASSWORD=" + self.password])
        self.start("redis", a.redis_image)
        self.start("client", a.python_image, [*shared, *m(Path(__file__).resolve(), "/entry.py")], ["sleep", "infinity"])
        self.start("enterprise", a.python_image, shared, ["python", "/fixture/enterprise.py"])
        eventually(lambda: self.sql("SELECT 1") == "1", "PostgreSQL ready")
        for db in ("uqp_gateway", "trino_rg"):
            self.sql("CREATE DATABASE " + db)
        for i in range(1, 6):
            self.sql(f"CREATE VIEW grant_hold_{i} AS SELECT {i}::bigint AS value "
                     f"FROM (SELECT pg_advisory_xact_lock_shared({i})) hold")
        trino_opts = [*shared, "--network-alias", "uqp-trino.uqp.svc.cluster.local",
                      "-e", "TRINO_INTERNAL_SHARED_SECRET=" + secrets.token_hex(32)]
        for src, dest in (("trino.properties", "config.properties"), ("jvm.config", "jvm.config"),
                          ("memory.properties", "catalog/memory.properties")):
            trino_opts += m(self.tmp / src, "/etc/trino/" + dest)
        if with_trino:
            self.start("trino", a.trino_image, trino_opts)
        self.start("gateway", a.gateway_image, [*shared, *m(self.tmp / "gateway.yaml", "/etc/trino-gateway/config.yaml"),
                   *m(a.gateway_jar, "/usr/lib/trino-gateway/plugins/uqp-gateway-plugin-23-SNAPSHOT.jar"),
                   *m(a.ha_jar, "/usr/lib/trino-gateway/gateway-ha.jar"), "-e", "UQP_DB_PASSWORD=" + self.password])
        eventually(lambda: self.sql("SELECT to_regclass('gateway_backend')", "uqp_gateway") == "gateway_backend",
                   "Gateway migrations")
        env = {"UQP_CONSOLE_PORT": "8443", "UQP_DB_URL": "jdbc:postgresql://pg:5432/uqp_gateway", "UQP_DB_USER": "postgres",
               "UQP_DB_PASSWORD": self.password, "UQP_TRINO_RG_DB_URL": "jdbc:postgresql://pg:5432/trino_rg",
               "UQP_TRINO_RG_DB_USER": "postgres", "UQP_TRINO_RG_DB_PASSWORD": self.password,
               "UQP_GATEWAY_ANALYTIC_URL": "https://gateway:8443", "UQP_SSO_INTROSPECT_URL": "http://enterprise:8091/sso/introspect",
               "UQP_HR_URL": "http://enterprise:8091/hr", "UQP_AUTHZ_URL": "http://enterprise:8091/authz",
               "UQP_CONSOLE_ADMINS": "vip_admin", "UQP_MASTER_KEY_DIR": "/fixture/master", "UQP_CONSOLE_SIGN_DIR": "/fixture/sign-c1",
               "UQP_TLS_CERT_FILE": "/fixture/ca.pem", "UQP_TLS_KEY_FILE": "/fixture/tls.key",
               "UQP_INTERNAL_TOKENS_DIR": "/fixture/tokens", "UQP_CA_CERT_FILE": "/fixture/ca.pem",
               "UQP_CONFIG_RELOAD_SECONDS": "5", "UQP_SEED_DEMO": "true"}
        self.start("console", a.console_image, [*shared, *m(a.console_jar, "/app/uqp-console.jar"),
                    *[arg for k, v in env.items() for arg in ("-e", k + "=" + v)]])
        def login():
            result = self.http("https://console:8443", "/api/v1/session", "POST", '{"token":"person-vip"}',
                               {"Content-Type": "application/json"})
            assert result["status"] == 200, result
            return result["cookie"]
        self.cookie = eventually(login, "Console login")
        self.api("tenants", dict(id="quota_e2e", name="Quota acceptance", trinoQuota=1, sparkQuota=1,
                                trinoGroups=["adhoc"], sparkPools=["pool-a"], admins=["alice"], defaultGroup=dict(
                                    name="rg_quota_e2e", maxConcurrency=12, maxConcurrencyPerAccount=10)))
        for account in ("alice", "bob"):
            self.api("tenants/quota_e2e/members", dict(kind="PERSON", value=account))
        eventually(lambda: self.http("https://gateway:8443", "/uqp/readyz")["status"] == 200, "Gateway ready")

    def hold(self, n):
        self.docker("exec", "-d", "-e", f"PGAPPNAME=fixture_hold_{n}", self.prefix + "-pg", "psql", "-U", "postgres",
                    "-Atqc", f"SELECT pg_advisory_lock({n}); SELECT pg_sleep(300)")
        eventually(lambda: self.sql(f"SELECT count(*) FROM pg_locks WHERE locktype='advisory' AND objid={n} AND granted") == "1",
                   f"test holder {n}")

    def release(self, n):
        assert self.sql(f"SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE application_name='fixture_hold_{n}'") == "t"

    def submit(self, account, sql):
        headers = {"Content-Type": "text/plain; charset=utf-8", "Authorization": "Bearer person-" + account,
                   "X-Trino-User": account, "X-Trino-Catalog": "memory",
                   "X-Trino-Schema": "public", "X-Uqp-Data-Source": "10"}
        return self.http("https://gateway:8443", "/v1/statement", "POST", sql, headers)

    def finish(self, account, submitted):
        assert submitted["status"] == 200, submitted
        body = submitted["body"]
        rows = []
        while True:
            assert not body.get("error"), body.get("error")
            rows.extend(body.get("data") or [])
            if not body.get("nextUri"):
                return rows
            parts = urllib.parse.urlsplit(body["nextUri"])
            r = self.http("https://gateway:8443", parts.path + ("?" + parts.query if parts.query else ""),
                          headers={"Authorization": "Bearer person-" + account})
            assert r["status"] == 200, r
            body = r["body"]

    def exercise(self):
        def smoke():
            return self.finish("bob", self.submit("bob", "SELECT count(*) FROM tpch.tiny.nation")) == [[25]]
        eventually(smoke, "Trino TPCH via analytic admission", 120)
        for n in range(1, 5):
            self.hold(n)
        results = {"queries": {}, "denials": {}, "engine": "Trino", "shared_quota": 1,
                   "extra_concurrency": 2, "ttl_seconds": self.args.ttl}
        def start(pool, n, account, await_grant=False):
            response = self.submit(account, f"SELECT value FROM memory.public.grant_hold_{n}")
            deadline = time.monotonic() + 20
            while (await_grant and time.monotonic() < deadline and response["status"] == 429
                   and "TENANT_QUOTA_FULL" in json.dumps(response["body"])):
                time.sleep(0.5)
                response = self.submit(account, f"SELECT value FROM memory.public.grant_hold_{n}")
            assert response["status"] == 200, response
            result = pool.submit(self.finish, account, response)
            def running():
                if result.done():
                    raise RuntimeError(f"query completed before lock released: {result.result()}")
                return self.sql(f"SELECT count(*) FROM pg_locks WHERE locktype='advisory' AND objid={n} AND NOT granted") == "1"
            eventually(running, f"Trino query {n} executing", 45)
            results["queries"][str(n)] = {"account": account, "queryId": response["body"]["id"], "pg_observed_wait": True}
            return result
        def reject(label, account):
            r = self.submit(account, "SELECT count(*) FROM tpch.tiny.nation")
            body = r["body"]
            assert r["status"] == 429 and body.get("code") == "TENANT_QUOTA_FULL", (label, r)
            expected = 3 if label == "overflow_person_full" else 1
            assert (body["current"], body["limit"]) == (expected, expected), (label, r)
            if label != "before_grant":
                wording = "共享名额和你的临时名额已用满" if expected == 3 else "共享名额已用满"
                assert wording in body["message"], (label, r)
            results["denials"][label] = {"account": account, "status": r["status"], **body}
        def complete(n, future):
            self.release(n)
            rows = future.result(timeout=45)
            assert rows == [[n]], (n, rows)
            results["queries"][str(n)]["rows"] = rows
        with ThreadPoolExecutor(max_workers=4) as pool:
            try:
                shared = start(pool, 1, "bob")
                reject("before_grant", "alice")
                grant = self.api("quota-overrides", dict(tenant="quota_e2e", engine="trino", account="alice",
                    extraConcurrency=2, ttlSeconds=self.args.ttl, reason="private E2E two temporary slots"))
                results["grant"] = grant
                first = start(pool, 2, "alice", await_grant=True)
                reject("other_account_with_spare_extra", "bob")
                second = start(pool, 3, "alice")
                reject("overflow_person_full", "alice")
                reject("other_account", "bob")
                complete(1, shared)
                replacement = start(pool, 4, "bob")
                results["both_extra_running_when_shared_reused"] = self.sql(
                    "SELECT count(*) FROM pg_locks WHERE locktype='advisory' AND objid IN (2,3) AND NOT granted") == "2"
                assert results["both_extra_running_when_shared_reused"]
                def expired():
                    return self.sql("SELECT count(*) FROM uqp_quota_override WHERE grant_tenant='quota_e2e' "
                                    "AND account='alice' AND expires_at <= now()", "uqp_gateway") == "1"
                eventually(expired, "natural PostgreSQL grant expiry", self.args.ttl + 10)
                results["expired_observed_at_database_utc"] = self.sql("SELECT clock_timestamp() AT TIME ZONE 'UTC'")
                results["extra_queries_in_engine_at_expiry"] = int(self.sql(
                    "SELECT count(*) FROM pg_locks WHERE locktype='advisory' AND objid IN (2,3) AND NOT granted"))
                assert results["extra_queries_in_engine_at_expiry"] == 2
                complete(2, first)
                reject("after_expiry_with_spare_extra", "alice")
                complete(3, second)
                complete(4, replacement)
                assert smoke()
                self.hold(5)
                old = start(pool, 5, "bob")
                self.docker("stop", "-t", "1", self.prefix + "-redis")
                for account in ("alice", "bob"):
                    response = self.submit(account, "SELECT count(*) FROM tpch.tiny.nation")
                    assert response["status"] == 503 and "TENANT_QUOTA_UNAVAILABLE" in json.dumps(response["body"]), response
                    results["denials"]["redis_offline_" + account] = {
                        "account": account, "status": response["status"], "code": response["body"]["code"]}
                complete(5, old)
                return results
            finally:
                self.sql("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE application_name LIKE 'fixture_hold_%'")


def main():
    p = argparse.ArgumentParser(description=__doc__)
    for name in ("console-jar", "gateway-jar", "ha-jar"):
        p.add_argument("--" + name, required=True, type=lambda path: Path(path).resolve(strict=True))
    p.add_argument("--gateway-image", required=True)
    p.add_argument("--console-image", required=True)
    p.add_argument("--pg-image", default="postgres:15")
    p.add_argument("--redis-image", default="redis:7-alpine")
    p.add_argument("--trino-image", default="trinodb/trino:484")
    p.add_argument("--python-image", default="python:3.12-slim-bookworm")
    p.add_argument("--ttl", type=int, default=90)
    p.add_argument("--output", type=Path, required=True)
    args = p.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory() as folder, ExitStack() as clean:
        f = Fixture(args, Path(folder), clean)
        try:
            artifacts = f.tmp / "release"
            artifacts.mkdir()
            for attr in ("console_jar", "gateway_jar", "ha_jar"):
                pinned = artifacts / (attr + ".jar")
                shutil.copyfile(getattr(args, attr), pinned)
                setattr(args, attr, pinned)
            print("Start private PostgreSQL, Redis, Trino, Gateway and Console", flush=True)
            f.launch()
            print("Run shared and personal concurrency queries through Gateway", flush=True)
            proof = f.exercise()
            proof["product_sha256"] = {}
            for name, path in (("console", args.console_jar), ("plugin", args.gateway_jar), ("kernel", args.ha_jar)):
                with path.open("rb") as stream:
                    proof["product_sha256"][name] = hashlib.file_digest(stream, "sha256").hexdigest()
            dest = args.output / (f.prefix + ".json")
            dest.write_text(json.dumps(proof, indent=2) + "\n", encoding="utf-8")
            print("Verified " + str(dest), flush=True)
        except Exception:
            for service in f.services:
                log = subprocess.run(["docker", "logs", "--tail", "70", service], stdout=subprocess.PIPE,
                                     stderr=subprocess.STDOUT, text=True, encoding="utf-8", errors="replace").stdout
                (args.output / (service + ".log")).write_text(log.replace(f.password, "[redacted]"), encoding="utf-8")
            raise


if __name__ == "__main__":
    if sys.argv[1:] == ["_probe"]:
        probe()
    else:
        main()
