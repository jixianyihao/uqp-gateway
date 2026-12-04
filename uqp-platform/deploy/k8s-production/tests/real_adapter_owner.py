"""Exercise owner routing with real serving Gateways, JDBC Adapters, Redis and MySQL.

Pass freshly built Gateway plugin and Adapter JARs (or images containing them). The signed snapshot
and HTTPS connection-descriptor stub replace the Console only. All credentials are ephemeral.
The test creates a private Docker network, publishes no ports, and cleans up its own containers.
Host requirements: Python 3.10+, cryptography, Docker and the images specified on the command line.
"""
import argparse
import base64
from datetime import datetime, timedelta, timezone
import hashlib
import http.server
import json
from pathlib import Path
import re
import secrets
import ssl
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid


QID = re.compile(r"\d{8}_\d{6}_\d{5}_uqpa([0-9a-f]{32})([0-9a-f]{32})z([a-z0-9]+)z")
ACCOUNT = "svc_owner_test"
SERVERS = {"a0": ("pool-a", "ownera", "48"), "a1": ("pool-a", "ownera", "48"),
           "b0": ("pool-b", "ownerb", "49")}
ROWS = 320
PROBE = Path("/fixture")


def console():
    class Handler(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            if self.headers.get("Authorization") != "Bearer " + (PROBE / "internal").read_text():
                self.send_error(403)
                return
            if self.path not in {f"/internal/v1/datasources/{i}/connection?usage=serving" for i in ("48", "49")}:
                self.send_error(404)
                return
            payload = json.dumps({"engine": "MYSQL", "jdbcUrl": "jdbc:mysql://mysql:3306/bench?sslMode=DISABLED"
                                  "&allowPublicKeyRetrieval=true", "username": "reader",
                                  "password": (PROBE / "db-pass").read_text(), "secretVersion": 1}).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

    server = http.server.ThreadingHTTPServer(("0.0.0.0", 8443), Handler)
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.load_cert_chain(PROBE / "server.pem")
    server.socket = ctx.wrap_socket(server.socket, server_side=True)
    server.serve_forever()


def probe():
    r = json.load(sys.stdin)
    headers = {"User-Agent": "owner-acceptance"}
    if r.get("auth"):
        headers.update({"Authorization": "Bearer " + (PROBE / "service.jwt").read_text(),
                        "X-Trino-User": ACCOUNT, "X-Trino-Catalog": "c" + r["cid"]})
    body = r["sql"].encode() if r.get("sql") else None
    req = urllib.request.Request(r["url"], data=body, method=r["method"], headers=headers)
    try:
        response = urllib.request.urlopen(req, context=ssl.create_default_context(cafile=PROBE / "ca.pem"), timeout=12)
    except urllib.error.HTTPError as error:
        response = error
    with response:
        raw = response.read()
        try:
            parsed = json.loads(raw) if raw else {}
        except ValueError:
            parsed = {"message": raw.decode(errors="replace")[:180]}
        if isinstance(parsed, dict) and "data" in parsed:
            data = parsed.pop("data") or []
            parsed["rowIds"] = [row[0] for row in data]
            parsed["dataSha256"] = hashlib.sha256(json.dumps(data, separators=(",", ":")).encode()).hexdigest()
        print(json.dumps({"status": response.status, "body": parsed}))


def signed_config(directory):
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import padding, rsa
    from cryptography.x509.oid import NameOID

    pem = serialization.Encoding.PEM
    now = datetime.now(timezone.utc)
    def key():
        return rsa.generate_private_key(public_exponent=65537, key_size=2048)
    def private(k):
        return k.private_bytes(pem, serialization.PrivateFormat.PKCS8, serialization.NoEncryption())
    for folder in ("service", "sign", "forward-public"):
        (directory / folder).mkdir()
    signer, service, tls = key(), key(), key()
    (directory / "sign/k1.key").write_bytes(private(signer))
    for path, k in (("service/k1.pem", service), ("forward-public/k1.pem", signer)):
        (directory / path).write_bytes(k.public_key().public_bytes(pem, serialization.PublicFormat.SubjectPublicKeyInfo))
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "owner-test")])
    cert = (x509.CertificateBuilder().subject_name(name).issuer_name(name).public_key(tls.public_key())
            .serial_number(x509.random_serial_number()).not_valid_before(now - timedelta(minutes=2))
            .not_valid_after(now + timedelta(hours=4)).add_extension(x509.BasicConstraints(ca=True, path_length=None), True)
            .add_extension(x509.SubjectAlternativeName([x509.DNSName(x) for x in ("fixture", "gwa", "gwb", "gwc")]), False)
            .sign(tls, hashes.SHA256()).public_bytes(pem))
    (directory / "ca.pem").write_bytes(cert)
    (directory / "server.pem").write_bytes(private(tls) + cert)
    def b64(value):
        return base64.urlsafe_b64encode(value).rstrip(b"=")
    header = b64(json.dumps({"alg": "RS256", "kid": "k1"}).encode())
    claims = {"iss": "uqp-console", "aud": "uqp-gateway", "sub": ACCOUNT, "wl": "SERVING",
              "workload": "SERVING", "level": "STANDARD", "iat": int(now.timestamp()),
              "jti": uuid.uuid4().hex, "exp": int((now + timedelta(hours=2)).timestamp())}
    message = header + b"." + b64(json.dumps(claims).encode())
    (directory / "service.jwt").write_bytes(message + b"." + b64(service.sign(message, padding.PKCS1v15(), hashes.SHA256())))
    for name in ("db-pass", "internal", "hmac", "redis-admin", "redis-reader", "redis-writer"):
        (directory / name).write_text(secrets.token_hex(32), encoding="ascii")
    def redis_hash(role):
        return "#" + hashlib.sha256((directory / ("redis-" + role)).read_bytes()).hexdigest()
    rules = ["user default on " + redis_hash("admin") + " ~* +@all",
             "user reader on " + redis_hash("reader") + " ~uqp:adapter-owner:* -@all +get",
             "user writer on " + redis_hash("writer") + " ~uqp:adapter-owner:* -@all +set +get +eval"]
    (directory / "redis.acl").write_text("\n".join(rules) + "\n", encoding="ascii")
    groups = {group: {"name": group, "groupSlug": slug, "kind": "DB", "entry": "serving",
                      "statefulSet": group, "headlessService": group, "port": 8080, "strategy": "ROUND_ROBIN"}
              for group, slug, _ in SERVERS.values()}
    snapshot = {"version": "owner-e2e", "allowedNetworks": ["0.0.0.0/0"], "serviceAccounts":
                {ACCOUNT: {"status": "ACTIVE", "workload": "SERVING"}}, "revokedJtis": [], "adapterGroups": groups,
                "trinoBackends": {}, "datasources": {cid: {"engine": "MYSQL", "adapterGroup": group}
                for group, _, cid in SERVERS.values()}, "servingGrants": {ACCOUNT: ["48", "49"]},
                "guardRules": {cid: {"maxRunTimeSec": 120, "maxRows": 10000, "maxBytes": 16000000,
                                     "maxConcurrencyPerInstance": 12} for cid in ("48", "49")}}
    (directory / "snapshot.json").write_text(json.dumps(snapshot), encoding="utf-8")
    properties = {"http-server.http.enabled": "false", "http-server.https.enabled": "true",
                  "http-server.https.port": "8443", "http-server.https.keystore.path": "/fixture/server.pem",
                  "node.environment": "owner_test", "uqp.mode": "serving",
                  "uqp.auth.service-token.key-dir": "/fixture/service", "uqp.serving.snapshot-source": "file",
                  "uqp.serving.snapshot-fallback-file": "/fixture/snapshot.json",
                  "uqp.serving.query-id-hmac-key-file": "/fixture/hmac", "uqp.forward-sign.key-dir": "/fixture/sign",
                  "uqp.forward-sign.active-kid": "k1",
                  "uqp.redis.uri": "redis://reader:" + (directory / "redis-reader").read_text() + "@redis:6379",
                  "uqp.adapter.dns-reload-interval": "2s", "proxy.http-client.max-response-content-length": "16MB"}
    (directory / "config.yaml").write_text(json.dumps({"serverConfig": properties,
                    "proxyResponseConfiguration": {"responseSize": "16MB"}, "clusterStatsConfiguration": {"monitorType": "NOOP"},
                    "modules": ["io.trino.gateway.uqp.UqpGatewayModule"]}), encoding="utf-8")


def docker(*args, stdin=None, check=True, timeout=150):
    r = subprocess.run(["docker", *map(str, args)], input=stdin, text=True, encoding="utf-8", errors="replace",
                       capture_output=True, timeout=timeout)
    if check and r.returncode:
        raise RuntimeError(f"docker {args[0]} failed: {(r.stdout+r.stderr)[-1000:]}")
    return r.stdout.strip()


def mount(path, at):
    return ["--mount", f"type=bind,source={path},target={at},readonly"]


class Harness:
    def __init__(self, args, tmp):
        self.args, self.tmp = args, tmp
        self.net = "uqp-owner-proof-" + uuid.uuid4().hex[:10]
        self.started = set()
        self.boots = {}

    def name(self, role):
        return self.net + "-" + role

    def start(self, role, image, options=(), command=()):
        docker("run", "-d", "--name", self.name(role), "--network", self.net, "--network-alias", role,
               *options, image, *command)
        self.started.add(role)

    def remove(self, role):
        docker("rm", "-f", "-v", self.name(role))
        self.started.discard(role)

    def call(self, role, path, method="GET", sql=None, cid="48"):
        secure = role.startswith("gw")
        url = ("https://" if secure else "http://") + role + (":8443" if secure else ":8080") + path
        payload = json.dumps({"url": url, "auth": secure, "cid": cid, "sql": sql, "method": method})
        return json.loads(docker("exec", "-i", self.name("fixture"), "python", "/fixture.py", "_probe", stdin=payload))

    def until(self, description, operation, seconds=75):
        end = time.monotonic() + seconds
        while True:
            try:
                return operation()
            except (AssertionError, RuntimeError, ValueError, KeyError) as error:
                if time.monotonic() >= end:
                    raise RuntimeError(f"timeout waiting for {description}: {error}") from error
                time.sleep(.7)

    @staticmethod
    def expect(condition, detail):
        if not condition:
            raise AssertionError(str(detail)[:1000])

    def adapter(self, role):
        group, slug, _ = SERVERS[role]
        options = [*mount(self.tmp, "/fixture"), "--network-alias", group,
                   "--network-alias", f"{group}-{role[-1]}.{group}"]
        env = {"POD_NAME": group + "-" + role[-1], "UQP_ADAPTER_GROUP": group, "UQP_GROUP_SLUG": slug, "UQP_ADAPTER_USAGE": "serving",
               "UQP_ADAPTER_KIND": "DB", "UQP_CONSOLE_URL": "https://fixture:8443",
               "UQP_REDIS_URI": "redis://writer:" + (self.tmp / "redis-writer").read_text() + "@redis:6379",
               "UQP_GATEWAY_KEYS_DIR": "/fixture/forward-public", "UQP_CA_CERT_FILE": "/fixture/ca.pem",
               "UQP_INTERNAL_API_TOKEN_FILE": "/fixture/internal", "UQP_DRAIN_TIMEOUT_SEC": "2"}
        for k, v in env.items():
            options += ["-e", k + "=" + v]
        if self.args.adapter_jar:
            options += mount(self.args.adapter_jar, "/app/uqp-adapter.jar")
        self.start(role, self.args.adapter_image, options)
        def identity():
            result = self.call(role, "/livez")
            self.expect(result["status"] == 200, result)
            boot = result["body"]["bootId"]
            self.expect(re.fullmatch("[0-9a-f]{32}", boot), result)
            return boot
        self.boots[role] = self.until(f"{role} identity", identity)

    def gateway(self, role):
        options = [*mount(self.tmp, "/fixture"), *mount(self.tmp / "config.yaml", "/etc/trino-gateway/config.yaml")]
        if self.args.gateway_jar:
            options += mount(self.args.gateway_jar, "/usr/lib/trino-gateway/plugins/uqp-gateway-plugin-23-SNAPSHOT.jar")
        if self.args.gateway_ha_jar:
            options += mount(self.args.gateway_ha_jar, "/usr/lib/trino-gateway/gateway-ha.jar")
        self.start(role, self.args.gateway_image, options)
        def ready():
            response = self.call(role, "/trino-gateway/livez")
            self.expect(response["status"] == 200, response)
        self.until(role, ready)

    def mysql(self, sql):
        return docker("exec", "-i", self.name("mysql"), "sh", "-c",
                      'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql --protocol=tcp -h127.0.0.1 -uroot -N -B bench', stdin=sql)

    def count_executions(self, marker):
        return int(self.mysql("SELECT COUNT(*) FROM mysql.general_log WHERE user_host LIKE 'reader[%' "
                              f"AND command_type IN ('Query','Execute') AND argument LIKE 'SELECT id,%' "
                              f"AND LOCATE('{marker}',argument)>0"))

    def redis(self, *args):
        return docker("exec", self.name("redis"), "redis-cli", "--raw", *args)

    def sql(self, marker):
        return f"SELECT id, RPAD('{marker}',16384,'x') AS payload FROM owner_rows ORDER BY id"

    def submit(self, cid, marker, wait_admission=False):
        for _ in range(20 if wait_admission else 1):
            response = self.call("gwa", "/v1/statement", "POST", self.sql(marker), cid)
            if (not wait_admission or response["status"] != 503 or
                    response["body"].get("code") not in ("NO_HEALTHY_ADAPTER", "ADAPTER_OWNER_UNAVAILABLE")):
                break
            time.sleep(.5)
        self.expect(response["status"] == 200 and not response["body"].get("error"), response)
        body = response["body"]
        match = QID.fullmatch(body["id"])
        self.expect(match and body.get("nextUri"), body)
        owner = next((role for role, boot in self.boots.items() if boot == match[1]), None)
        self.expect(owner and SERVERS[owner][1:] == (match[3], cid), (match.groups(), self.boots))
        redis_key = "uqp:adapter-owner:" + body["id"]
        value = self.redis("GET", redis_key)
        self.expect(value == match[1], (value, body["id"]))
        self.expect(0 < int(self.redis("TTL", redis_key)) <= 600, redis_key)
        return body, owner

    def page(self, role, uri, method="GET", cid="48"):
        route = urllib.parse.urlsplit(uri)
        self.expect(route.path.startswith("/v1/statement/"), route.path)
        return self.call(role, route.path + ("?" + route.query if route.query else ""), method, cid=cid)

    def verify(self):
        old, owner = self.submit("48", "owner_outage_old", wait_admission=True)
        first_key = "uqp:adapter-owner:" + old["id"]
        self.expect(self.redis("--scan", "--pattern", "uqp:adapter-owner:*").splitlines() == [first_key], first_key)
        key_memory = int(self.redis("MEMORY", "USAGE", first_key))
        key_ttl = int(self.redis("TTL", first_key))
        self.expect(key_memory > 0 and 0 < key_ttl <= 600, (key_memory, key_ttl))
        cancel_query, _ = self.submit("48", "owner_cancel")
        gone, gone_owner = self.submit("48", "owner_replaced")
        other, other_owner = self.submit("49", "owner_other_pool")
        first = self.page("gwb", old["nextUri"])
        self.expect(first["status"] == 200 and first["body"]["id"] == old["id"], first)
        self.expect(first["body"].get("nextUri"), first)
        retry = self.page("gwa", old["nextUri"])
        self.expect(first["body"].get("rowIds") and first["body"]["dataSha256"] == retry["body"].get("dataSha256")
                    and first["body"]["rowIds"] == retry["body"].get("rowIds"), retry)
        reader_gets = [line for line in self.redis("CLIENT", "LIST").splitlines()
                       if "user=reader" in line.split() and "cmd=get" in line.split()]
        self.expect(reader_gets, "Redis did not observe a Gateway GET under the reader ACL")
        docker("stop", "-t", "2", self.name("redis"))
        rejected = self.call("gwa", "/v1/statement", "POST", self.sql("owner_rejected"))
        self.expect(rejected["status"] == 503 and rejected["body"].get("code") == "ADAPTER_OWNER_UNAVAILABLE", rejected)
        self.expect(self.count_executions("owner_rejected") == 0, "Rejected query reached MySQL")
        self.gateway("gwc")  # this process has never read the Redis owner key
        def next_cold():
            result = self.page("gwc", first["body"]["nextUri"])
            self.expect(result["status"] == 200 and result["body"].get("id") == old["id"], result)
            return result["body"]
        last_uri = first["body"]["nextUri"]
        page = self.until("cold Gateway resolves owner while Redis is offline", next_cold)
        ids = list(old.get("rowIds", [])) + first["body"]["rowIds"] + page.get("rowIds", [])
        pages = 3
        while page.get("nextUri") and pages < 30:
            last_uri = page["nextUri"]
            result = self.page("gwb", last_uri)
            self.expect(result["status"] == 200 and result["body"].get("id") == old["id"], result)
            page = result["body"]
            ids.extend(page.get("rowIds", []))
            pages += 1
        self.expect(ids == list(range(ROWS)), (pages, len(ids)))
        final_retry = self.page("gwc", last_uri)
        replay = final_retry["body"]
        self.expect(final_retry["status"] == 200 and replay.get("id") == old["id"] and not replay.get("nextUri")
                    and replay["stats"]["state"] == page["stats"]["state"] == "FINISHED"
                    and replay.get("rowIds", []) == page.get("rowIds", [])
                    and replay.get("dataSha256") == page.get("dataSha256"), final_retry)
        canceled = self.page("gwc", cancel_query["nextUri"], "DELETE")
        self.expect(canceled["status"] in (200, 204), canceled)
        after_cancel = self.page("gwb", cancel_query["nextUri"])
        cancel_error = after_cancel["body"].get("error", {}).get("errorName")
        self.expect(after_cancel["status"] == 200 and not after_cancel["body"].get("nextUri")
                    and cancel_error == "USER_CANCELED", after_cancel)
        before = self.boots[gone_owner]
        self.remove(gone_owner)
        self.adapter(gone_owner)
        self.expect(before != self.boots[gone_owner], self.boots)
        for attempt in range(25):
            stale = self.page("gwc", gone["nextUri"])
            if stale["status"] not in (502, 503):
                break
            time.sleep(.5)
        self.expect(stale["status"] == 410 and stale["body"].get("code") == "ADAPTER_OWNER_GONE", stale)
        other_page = self.page("gwb", other["nextUri"], cid="49")
        self.expect(other_page["status"] == 200 and other_page["body"].get("id") == other["id"], other_page)
        executions = {marker: self.count_executions(marker) for marker in
                      ("owner_outage_old", "owner_cancel", "owner_replaced", "owner_other_pool", "owner_rejected")}
        self.expect(list(executions.values()) == [1, 1, 1, 1, 0], executions)
        docker("start", self.name("redis"))
        recovered, recovered_owner = self.submit("48", "owner_recovered", wait_admission=True)
        self.expect(recovered["id"] != gone["id"], recovered["id"])
        # Simulate a missing owner row after Redis replacement. Only the production Adapter renewer can restore it.
        recovered_key = "uqp:adapter-owner:" + recovered["id"]
        self.expect(self.redis("DEL", recovered_key) == "1", recovered_key)
        print("Fault path passed; waiting for the Adapter's scheduled owner renewal.", flush=True)
        def renewed():
            self.expect(self.redis("GET", recovered_key) == self.boots[recovered_owner], recovered_key)
        self.until("production Adapter owner renewal under writer ACL", renewed, seconds=85)
        renewed_ttl = int(self.redis("TTL", recovered_key))
        self.expect(0 < renewed_ttl <= 600, renewed_ttl)
        return {"protocol": "Trino HTTPS /v1/statement", "pages": pages, "rowCount": len(ids),
                "crossGatewayRetry": True, "terminalPageRetry": True,
                "coldGatewayDuringRedisOutage": True,
                "rejectedHttpStatus": rejected["status"], "rejectedCode": rejected["body"]["code"],
                "canceledHttpStatus": canceled["status"], "cancelTerminalErrorName": cancel_error,
                "replacedOwnerCode": stale["body"]["code"],
                "replacedOwnerHttpStatus": stale["status"], "lostBootId": before, "replacementBootId": self.boots[gone_owner],
                "originalOwner": owner, "otherPoolOwner": other_owner, "recoveredId": recovered["id"],
                "mysqlExecutions": executions, "ownerKeysAfterFirstAdmission": 1,
                "ownerKeyBytes": key_memory, "initialTtlSeconds": key_ttl,
                "renewedTtlSeconds": renewed_ttl, "gatewayConnectionsWithLastCmdGet": len(reader_gets),
                "redisOwnerAcl": {"reader": ["GET"], "writer": ["SET", "GET", "EVAL"]}}

    def run(self):
        docker("network", "create", "--internal", self.net)
        try:
            self.start("fixture", "python:3.12-slim-bookworm",
                       [*mount(self.tmp, "/fixture"), *mount(Path(__file__).resolve(), "/fixture.py")],
                       ["python", "/fixture.py", "_console"])
            self.start("redis", self.args.redis_image, [*mount(self.tmp / "redis.acl", "/owner.acl"),
                       "-e", "REDISCLI_AUTH=" + (self.tmp / "redis-admin").read_text()],
                       ["redis-server", "--aclfile", "/owner.acl"])
            dbpass = (self.tmp / "db-pass").read_text()
            self.start("mysql", self.args.mysql_image,
                       ["-e", "MYSQL_ROOT_PASSWORD=" + secrets.token_hex(28), "-e", "MYSQL_DATABASE=bench",
                        "-e", "MYSQL_USER=reader", "-e", "MYSQL_PASSWORD=" + dbpass],
                       ["--general-log=ON", "--log-output=TABLE"])
            self.until("MySQL tables", lambda: self.mysql("SELECT 1"))
            self.mysql("CREATE TABLE owner_rows (id INT PRIMARY KEY); INSERT INTO owner_rows VALUES " +
                       ",".join(f"({i})" for i in range(ROWS)))
            for role in SERVERS:
                self.adapter(role)
            for role in ("gwa", "gwb"):
                self.gateway(role)
            return self.verify()
        except Exception:
            for role in self.started:
                if role.startswith("gw") or role in SERVERS:
                    log = subprocess.run(["docker","logs","--tail","80",self.name(role)], capture_output=True)
                    (self.args.output / (role + ".log")).write_bytes(log.stdout + log.stderr)
            raise
        finally:
            for role in list(self.started):
                self.remove(role)
            docker("network", "rm", self.net)


if __name__ == "__main__":
    if sys.argv[1:2] == ["_console"]:
        console()
    elif sys.argv[1:2] == ["_probe"]:
        probe()
    else:
        parser = argparse.ArgumentParser(description=__doc__)
        parser.add_argument("--gateway-image", required=True)
        parser.add_argument("--adapter-image", required=True)
        parser.add_argument("--gateway-jar", type=lambda s: Path(s).resolve(strict=True))
        parser.add_argument("--gateway-ha-jar", type=lambda s: Path(s).resolve(strict=True))
        parser.add_argument("--adapter-jar", type=lambda s: Path(s).resolve(strict=True))
        parser.add_argument("--redis-image", default="redis:7-alpine")
        parser.add_argument("--mysql-image", default="mysql:8.4")
        parser.add_argument("--output", type=Path, required=True, help="Fresh diagnostics directory")
        args = parser.parse_args()
        args.output.mkdir(parents=True, exist_ok=False)
        with tempfile.TemporaryDirectory(prefix="uqp-owner-") as directory:
            temp = Path(directory)
            signed_config(temp)
            result = Harness(args, temp).run()
        result["images"] = {"gateway": args.gateway_image, "adapter": args.adapter_image,
                            "mysql": args.mysql_image, "redis": args.redis_image}
        result["artifactSha256"] = {}
        for label, jar in (("adapter", args.adapter_jar), ("gatewayPlugin", args.gateway_jar),
                           ("gatewayHa", args.gateway_ha_jar)):
            if jar:
                digest = hashlib.sha256()
                with jar.open("rb") as stream:
                    for chunk in iter(lambda: stream.read(1024 * 1024), b""):
                        digest.update(chunk)
                result["artifactSha256"][label] = digest.hexdigest()
        (args.output / "result.json").write_text(json.dumps(result, indent=2), encoding="utf-8")
        print(json.dumps(result))
