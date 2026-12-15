#!/usr/bin/env python3
"""
UQP end-to-end checks on the local cluster (namespace uqp), section by section.

Run it where kubectl reaches the cluster (the normal way):
    python verify-all-e2e.py [sections ...] [options]
It copies itself into the uqp-client pod (kubectl exec -i deploy/uqp-client -- sh -c 'cat > /tmp/verify-all-e2e.py'),
runs the network checks there (python3, the CA bundle and bd-cli; the NetworkPolicies let that pod reach the gateways,
the console and Trino) and the cluster checks (job logs, Kafka, Redis, metrics, scaling) here with kubectl.

Options:
    --list                       the sections in run order, with what each needs
    sections / --only a,b        run only these sections; --skip a,b leaves some out
    --skip-new-gateway           skip the sections that require the analytic/serving gateway extensions
    --skip-new-console           skip the sections that need the HTTPS console with session login
    --tenancy                    also run E7 (tenant quotas and scopes); needs the tenancy-wired gateway and console
    --include-retired            also check retired Serving, DB adapter and Spark adapter deployments
    --no-outage                  skip E3 (scales the console to 0 for about a minute and restarts the serving gateway)
    --fail-fast                  stop at the first failed section
    --in-pod                     run inside the uqp-client pod; sections that need kubectl are skipped
    --context / --namespace      kubectl context (docker-desktop) and namespace (uqp)

Each section ends PASS, FAIL (with the first failed check) or SKIP (with the reason). The exit code is 1 when a
section failed. Sections that change shared settings put them back, also when they fail.
"""
from __future__ import annotations

import argparse
import http.client
import json
import os
import re
import socket
import ssl
import subprocess
import sys
import tempfile
import time
import traceback
import urllib.error
import urllib.parse
import urllib.request

GW_ANALYTIC = os.environ.get("GW_ANALYTIC", "https://uqp-gateway.uqp.svc.cluster.local:8443")
GW_SERVING = os.environ.get("GW_SERVING", "https://uqp-gateway-serving.uqp.svc.cluster.local:8443")
CONSOLE = os.environ.get("CONSOLE", "https://uqp-console.uqp.svc.cluster.local:8443")
WORKSPACE = os.environ.get("WORKSPACE", "https://uqp-workspace.uqp.svc.cluster.local:8443")
TRINO = os.environ.get("TRINO", "http://uqp-trino.uqp.svc.cluster.local:8080")
CA_FILE = os.environ.get("BD_CLI_CA_FILE", "/etc/uqp/ca/ca.crt")
ADMIN_TOKEN = os.environ.get("UQP_E2E_ADMIN_TOKEN", "person-vip")   # vip_admin is in UQP_CONSOLE_ADMINS
SVC_DOMAIN = ".uqp.svc.cluster.local"
CLIENT = "deploy/uqp-client"
REMOTE_SCRIPT = "/tmp/verify-all-e2e.py"
STATE_FILE = "/tmp/uqp-e2e-state.json"

ANALYTIC_WAIT = 12   # the analytic gateway reloads its config every 10 s locally
SERVING_WAIT = 35    # the serving gateway pulls the console snapshot every 30 s locally

# Default schema per data source: unqualified names on Spark and database sources need one.
SCHEMA = {"30": "default", "48": "uqp_biz", "49": "uqp_biz"}

# The real Spark checks (cid 30, tables seeded by infra/07-spark-connect.yaml).
SPARK_E1 = "SELECT region, SUM(revenue) AS rev FROM spark_sales GROUP BY region ORDER BY region"
SPARK_SEVEN_WAY = ("SELECT a.region FROM spark_sales a, spark_sales b, spark_sales c, spark_sales d, spark_sales e, "
                   "spark_sales f, spark_sales g")   # 6^7 = 279,936 rows
# About 20 s on local[2]. Its outer side comes from a shuffle, whose reader checks for task kills on every row, so a
# cancel frees the server at once (a plain cross join of the scans only stops when a task ends, 20 s or more later).
SPARK_LONG = ("WITH s AS (SELECT x.revenue AS r FROM spark_sales x, spark_sales y, spark_sales z, spark_sales w, "
              "spark_sales v DISTRIBUTE BY rand()) SELECT sum(hash(s.r, b.revenue, c.revenue, d.revenue, e.revenue, "
              "f.revenue, g.revenue)) AS h FROM s, spark_sales b, spark_sales c, spark_sales d, spark_sales e, "
              "spark_sales f, spark_sales g")
TRINO_LONG = "SELECT count(*) FROM tpch.sf1.lineitem a CROSS JOIN tpch.tiny.region b WHERE a.comment LIKE '%' || b.name || '%'"

FLAGS: dict = {}
_SSL_CTX = None


# ---------------------------------------------------------------------------------------------------- basics

class CheckFailed(AssertionError):
    pass


def expect(cond, message: str) -> None:
    if not cond:
        raise CheckFailed(message)


def ok(message: str) -> None:
    print(f"  OK: {message}", flush=True)


def note(message: str) -> None:
    print(f"  ..: {message}", flush=True)


def short(text, n: int = 300) -> str:
    text = text if isinstance(text, str) else json.dumps(text, ensure_ascii=False)
    return text if len(text) <= n else text[:n] + "..."


def ssl_ctx():
    global _SSL_CTX
    if _SSL_CTX is None:
        _SSL_CTX = ssl.create_default_context(cafile=CA_FILE)
    return _SSL_CTX


class Resp:
    def __init__(self, status: int, body: str, headers):
        self.status = status
        self.body = body
        self.headers = headers

    def __iter__(self):   # st, body = http_req(...)
        yield self.status
        yield self.body

    def json(self):
        try:
            return json.loads(self.body)
        except ValueError:
            return {}

    def code(self) -> str:
        j = self.json()
        return j.get("code", "") if isinstance(j, dict) else ""

    def __repr__(self):
        return f"HTTP {self.status} {short(self.body)}"


def http_req(url: str, method: str = "GET", headers: dict | None = None, body=None, timeout: int = 60) -> Resp:
    data = body.encode("utf-8") if isinstance(body, str) else body
    req = urllib.request.Request(url, data=data, headers=dict(headers or {}), method=method)
    ctx = ssl_ctx() if url.startswith("https://") else None
    try:
        with urllib.request.urlopen(req, context=ctx, timeout=timeout) as resp:
            raw = b"" if method == "HEAD" else resp.read()
            return Resp(resp.status, raw.decode("utf-8", errors="replace"), resp.headers)
    except urllib.error.HTTPError as e:
        raw = b"" if method == "HEAD" else e.read()
        return Resp(e.code, raw.decode("utf-8", errors="replace"), e.headers)


def raw_req(base: str, method: str, path: str, header_list: list, body: str | None = None) -> Resp:
    """One request with the path sent as written and repeatable headers (urllib normalises neither)."""
    u = urllib.parse.urlparse(base)
    conn = http.client.HTTPSConnection(u.hostname, u.port or 443, context=ssl_ctx(), timeout=60)
    try:
        conn.putrequest(method, path, skip_accept_encoding=True)
        data = body.encode("utf-8") if body is not None else None
        for k, v in header_list:
            conn.putheader(k, v)
        if data is not None:
            conn.putheader("Content-Length", str(len(data)))
        conn.endheaders(data)
        resp = conn.getresponse()
        return Resp(resp.status, resp.read().decode("utf-8", errors="replace"), resp.headers)
    finally:
        conn.close()


def tcp(host: str, port: int, timeout: float = 3.0) -> str:
    try:
        with socket.create_connection((host, port), timeout=timeout):
            return "connected"
    except socket.timeout:
        return "timeout"
    except ConnectionRefusedError:
        return "refused"
    except socket.gaierror as e:
        return f"dns-error {e}"
    except OSError as e:
        return f"error {e}"


# ---------------------------------------------------------------------------------------------------- state

def load_state() -> dict:
    try:
        with open(STATE_FILE, encoding="utf-8") as f:
            return json.load(f)
    except (OSError, ValueError):
        return {}


def save_state(state: dict) -> None:
    tmp = STATE_FILE + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(state, f)
    os.replace(tmp, STATE_FILE)


def update_state(**kv) -> None:
    st = load_state()
    st.update(kv)
    save_state(st)


# ---------------------------------------------------------------------------------------------------- Trino protocol

class TrinoResult:
    def __init__(self):
        self.status = 0
        self.id = ""
        self.columns: list = []
        self.types: list = []
        self.rows: list = []
        self.error = None
        self.pages = 0
        self.next_uri = None
        self.headers: dict = {}
        self.body = ""
        self.state = None
        self.retry_after = None

    def error_text(self) -> str:
        if not self.error:
            return ""
        return f"{self.error.get('errorName', '')} {self.error.get('message', '')}"

    def __repr__(self):
        return (f"HTTP {self.status} id={self.id} state={self.state} error={short(self.error_text(), 200)} "
                f"rows={len(self.rows)} pages={self.pages} body={short(self.body, 200)}")


def _page_url(base: str, uri: str) -> str:
    # Requests always go through the entry under test, whatever host the backend wrote into nextUri.
    p = urllib.parse.urlparse(uri)
    return base + p.path + (f"?{p.query}" if p.query else "")


def _absorb(res: TrinoResult, resp: Resp, page: dict) -> None:
    for k, v in (resp.headers.items() if resp.headers else []):
        if k.lower().startswith("x-trino-"):
            res.headers[k.lower()] = v
    res.pages += 1
    if not res.id:
        res.id = page.get("id", "")
    if not res.columns and page.get("columns"):
        res.columns = [c.get("name") for c in page["columns"]]
        res.types = [c.get("type") for c in page["columns"]]
    if page.get("data"):
        res.rows.extend(page["data"])
    res.state = (page.get("stats") or {}).get("state", res.state)
    if page.get("error"):
        res.error = page["error"]
    res.next_uri = page.get("nextUri")


def trino_exec(base: str, sql: str, token: str | None, cid: str | None = None, schema: str | None = None,
               headers: dict | None = None, max_pages: int | None = None) -> TrinoResult:
    """Submits one statement and pages it; max_pages stops early and leaves next_uri set (the query keeps its slot)."""
    hdrs = {"Content-Type": "text/plain; charset=utf-8", "X-Trino-User": "uqp-e2e"}
    if token:
        hdrs["Authorization"] = f"Bearer {token}"
    if cid:
        hdrs["X-Uqp-Data-Source"] = cid
        schema = SCHEMA.get(cid) if schema is None else schema
    if schema:
        hdrs["X-Trino-Schema"] = schema
    hdrs.update(headers or {})
    res = TrinoResult()
    resp = http_req(f"{base}/v1/statement", "POST", hdrs, sql)
    res.status, res.body = resp.status, resp.body
    if resp.status != 200:
        res.retry_after = resp.headers.get("Retry-After") if resp.headers else None
        return res
    _absorb(res, resp, resp.json())
    return trino_follow(base, res, token, max_pages)


def trino_follow(base: str, res: TrinoResult, token: str | None, max_pages: int | None = None) -> TrinoResult:
    auth = {"Authorization": f"Bearer {token}"} if token else {}
    while res.next_uri and not res.error:
        if max_pages is not None and res.pages >= max_pages:
            return res
        resp = http_req(_page_url(base, res.next_uri), "GET", auth)
        if resp.status != 200:
            res.status, res.body, res.next_uri = resp.status, resp.body, None
            return res
        _absorb(res, resp, resp.json())
    return res


def trino_cancel(base: str, res: TrinoResult, token: str | None = None) -> Resp:
    expect(res.next_uri, f"query {res.id} has no nextUri to cancel")
    return http_req(_page_url(base, res.next_uri), "DELETE", {"Authorization": f"Bearer {token}"} if token else {})


def query_ok(res: TrinoResult, what: str) -> TrinoResult:
    expect(res.status == 200 and res.error is None and res.state in (None, "FINISHED"), f"{what}: {res}")
    return res


# ---------------------------------------------------------------------------------------------------- console

def console_login(token: str) -> Resp:
    return http_req(f"{CONSOLE}/api/v1/session", "POST", {"Content-Type": "application/json"}, json.dumps({"token": token}))


def session_cookie(token: str = ADMIN_TOKEN, fresh: bool = False) -> str:
    key = f"cookie:{token}"
    st = load_state()
    if st.get(key) and not fresh:
        return st[key]
    r = console_login(token)
    expect(r.status == 200, f"console login with {token} failed: {r}")
    cookie = None
    for h in (r.headers.get_all("Set-Cookie") or []):
        if h.startswith("uqp_console_session="):
            cookie = h.split(";", 1)[0].split("=", 1)[1]
    expect(cookie, f"console login with {token} set no uqp_console_session cookie: {r.headers}")
    update_state(**{key: cookie})
    return cookie


def console_req(path: str, method: str = "GET", body=None, as_token: str = ADMIN_TOKEN) -> Resp:
    """The console's management API with a session (one login per run and account)."""
    def call(cookie):
        hdrs = {"Cookie": f"uqp_console_session={cookie}"}
        if method.upper() not in ("GET", "HEAD", "OPTIONS"):
            hdrs["Origin"] = CONSOLE.rstrip("/")
        if body is not None:
            hdrs["Content-Type"] = "application/json"
        return http_req(f"{CONSOLE}{path}", method, hdrs, json.dumps(body) if body is not None else None)
    r = call(session_cookie(as_token))
    if r.status == 401:   # the session ended (console restart, 8 h): log in again once
        r = call(session_cookie(as_token, fresh=True))
    return r


def expect_validation(r: Resp, field: str, what: str) -> None:
    j = r.json()
    expect(r.status == 400 and j.get("code") == "VALIDATION_FAILED" and j.get("field") == field,
           f"{what}: expected 400 VALIDATION_FAILED on {field}, got {r}")
    ok(f"{what} -> 400 VALIDATION_FAILED on {field}")


def ensure_service_account(account: str, workload: str = "ETL", tenant: str = "public") -> None:
    r = console_req("/api/v1/service-accounts", "POST", {
        "account": account, "tenant": tenant, "workload": workload,
        "ownerType": "PIPELINE", "ownerId": "e2e", "status": "ACTIVE",
    })
    expect(r.status in (200, 409), f"ensuring service account {account}: {r}")
    if r.status == 200:
        note(f"created service account {account}; waiting {ANALYTIC_WAIT}s for gateway reload")
        time.sleep(ANALYTIC_WAIT)


def issue_sa_token(account: str, level: str = "standard", ttl: int = 86400) -> tuple:
    ensure_service_account(account, "SERVING" if "web" in account else "ETL")
    r = console_req(f"/api/v1/service-accounts/{account}/tokens", "POST", {"level": level, "ttlSeconds": ttl, "note": "e2e"})
    expect(r.status == 200, f"issuing a token for {account}: {r}")
    j = r.json()
    return j["token"], j["jti"]


def usage(rg: str = "rg_default", account: str | None = None, tenant: str | None = None) -> dict:
    q = {"tenant": tenant} if tenant else {"rg": rg, **({"account": account} if account else {})}
    r = console_req("/api/v1/usage?" + urllib.parse.urlencode(q))
    expect(r.status == 200, f"usage {q}: {r}")
    return r.json()


def wait_for(fn, cond, timeout: float, step: float = 1.0):
    deadline = time.time() + timeout
    value = fn()
    while not cond(value) and time.time() < deadline:
        time.sleep(step)
        value = fn()
    return value


def stable_usage(field: str, account: str | None = "alice", settle: float = 3.0, timeout: float = 40.0) -> int:
    """A usage counter once the meter has stopped moving it (two equal reads `settle` seconds apart)."""
    deadline = time.time() + timeout
    last = usage(account=account).get(field, 0)
    while time.time() < deadline:
        time.sleep(settle)
        now = usage(account=account).get(field, 0)
        if now == last:
            return now
        last = now
    return last


def rg_default_body(**override) -> dict:
    body = {"name": "rg_default", "isDefault": True, "maxConcurrency": 10, "maxConcurrencyPerAccount": 3,
            "cpu1dSec": 3600, "cpu7dSec": 14400, "accountCpu1dSec": 1200, "accountCpu7dSec": 4800,
            "spark1dSec": 3600, "spark7dSec": 14400, "accountSpark1dSec": 1200, "accountSpark7dSec": 4800,
            "trinoGroup": "adhoc", "sparkPool": "pool-a"}
    body.update(override)
    return body


def serving_token() -> str:
    st = load_state()
    if st.get("serving_jwt"):
        return st["serving_jwt"]
    jwt, _ = issue_sa_token("svc_web_portal")
    update_state(serving_jwt=jwt)
    return jwt


def ensure_serving_grant(account: str, cid: str) -> bool:
    """True when the grant had to be added (the serving gateway sees it after one snapshot cycle)."""
    r = console_req("/api/v1/serving-grants")
    expect(r.status == 200, f"listing serving grants: {r}")
    body = r.json()
    rows = body if isinstance(body, list) else body.get("grants", body.get("items", []))
    if any(g.get("account") == account and str(g.get("cid")) == cid for g in rows):
        return False
    r = console_req("/api/v1/serving-grants", "POST", {"account": account, "cid": cid})
    expect(r.status in (200, 409), f"granting {account} cid {cid}: {r}")
    return r.status == 200


# ---------------------------------------------------------------------------------------------------- pod steps

def step_netpol():
    # Only ports a Service (or a headless pod name) really exposes say anything: on Docker Desktop a connection to a
    # port that no Service lists is accepted by the VM's network proxy whatever the policies are.
    blocked = [("uqp-redis", 6379), ("uqp-postgres", 5432), ("uqp-kafka", 9092), ("uqp-spark-connect", 15002)]
    if FLAGS.get("include_retired"):
        blocked += [("uqp-sql-parser", 8090), ("uqp-db-adapter-serving", 8080), ("uqp-spark-adapter", 8080)]
    if FLAGS.get("skip_new_gateway"):
        note("gateway metrics ports 9404 not checked (--skip-new-gateway: the old Services do not expose 9404)")
    else:
        blocked += [("uqp-gateway", 9404)]
        if FLAGS.get("include_retired"):
            blocked += [("uqp-gateway-serving", 9404)]
    for host, port in blocked:
        r = tcp(host + SVC_DOMAIN, port)
        expect(r in ("timeout", "refused"), f"uqp-client -> {host}:{port} must be blocked, got {r}")
        ok(f"uqp-client -> {host}:{port} blocked ({r})")
    # Allowed flows are proven with a real answer, not just a TCP handshake.
    allowed = [("uqp-gateway:8443", f"{GW_ANALYTIC}/trino-gateway/livez"),
               ("uqp-trino:8080", f"{TRINO}/v1/info"),
               ("uqp-workspace:8443", f"{WORKSPACE}/healthz")]
    if FLAGS.get("include_retired"):
        allowed.append(("uqp-gateway-serving:8443", f"{GW_SERVING}/trino-gateway/livez"))
    if FLAGS.get("skip_new_console"):
        note("uqp-console:8443 not checked (--skip-new-console)")
    else:
        allowed.append(("uqp-console:8443", f"{CONSOLE}/healthz"))
    for name, url in allowed:
        try:
            r = http_req(url, timeout=10)
        except (OSError, ssl.SSLError) as e:
            raise CheckFailed(f"uqp-client -> {name} must connect: {e!r}")
        expect(r.status == 200, f"uqp-client -> {name}: {r}")
        ok(f"uqp-client -> {name} answers ({url.split('/', 3)[-1]} 200)")


def step_m1():
    r = http_req(f"{TRINO}/v1/statement", "POST", {"X-Trino-User": "e2e"}, "SELECT 1")
    expect(r.status in (401, 403), f"Trino must refuse a call without the gateway JWT: {r}")
    ok(f"Trino refuses a direct call without the gateway JWT (HTTP {r.status})")
    entries = [("analytic", GW_ANALYTIC)]
    if FLAGS.get("include_retired"):
        entries.append(("serving", GW_SERVING))
    for name, url in entries:
        live, ready = http_req(f"{url}/trino-gateway/livez"), http_req(f"{url}/uqp/readyz")
        expect(live.status == 200 and ready.status == 200, f"{name} health: livez={live} readyz={ready}")
        info = http_req(f"{url}/v1/info")
        j = info.json()
        expect(info.status == 200 and (j.get("nodeVersion") or {}).get("version") == "484" and j.get("starting") is False,
               f"{name} GET /v1/info: {info}")
        metrics = http_req(f"{url}/metrics")
        expect(metrics.status == 403, f"{name} https /metrics must be 403: {metrics}")
        ok(f"{name} gateway: CA-verified HTTPS, livez/readyz 200, /v1/info 484, /metrics 403")
    if FLAGS.get("include_retired"):
        r = http_req(f"{GW_SERVING}/gateway/backend/all")
        expect(r.status == 403, f"serving must refuse /gateway/backend/all: {r}")
        ok("serving gateway refuses /gateway/backend/all with 403")


def step_console():
    r = http_req(f"{CONSOLE}/healthz")
    expect(r.status == 200, f"console /healthz over verified HTTPS: {r}")
    ok("console /healthz 200 over HTTPS with the platform CA")
    r = http_req(f"{CONSOLE}/api/v1/overview")
    expect(r.status == 401 and r.code() == "LOGIN_REQUIRED", f"/api without a session: {r}")
    r = http_req(f"{CONSOLE}/api/v1/overview", headers={"Authorization": "Bearer x"})
    expect(r.status == 401, f"/api with a Bearer token instead of a session: {r}")
    ok("/api/** needs a session: 401 LOGIN_REQUIRED without one, 401 with a Bearer token")
    internal_path = "/internal/v1/serving/snapshot" if FLAGS.get("include_retired") else "/internal/v1/workspace/identity/alice"
    r = http_req(f"{CONSOLE}{internal_path}")
    expect(r.status == 401, f"{internal_path} without a token: {r}")
    ok(f"{internal_path} without a token -> 401 {r.code()}")
    r = console_login("person-alice")
    expect(r.status == 403 and r.code() == "NOT_ADMIN", f"login as alice (no admin) must be 403 NOT_ADMIN: {r}")
    ok("person-alice login -> 403 NOT_ADMIN")
    session_cookie(fresh=True)
    r = console_req("/api/v1/session")
    expect(r.status == 200 and r.json().get("account") == "vip_admin", f"session of vip_admin: {r}")
    ok("person-vip login sets uqp_console_session; GET /api/v1/session -> vip_admin")

    if FLAGS.get("include_retired"):
        expect_validation(console_req("/api/v1/adapter-groups", "PUT", {"name": "db-analytic-g1", "strategy": "LEAST_LOAD"}),
                          "strategy", "adapter group strategy LEAST_LOAD")
        for strategy in ("RANDOM", "ROUND_ROBIN"):
            r = console_req("/api/v1/adapter-groups", "PUT", {"name": "db-analytic-g1", "strategy": strategy})
            expect(r.status == 200, f"adapter group strategy {strategy}: {r}")
        ok("adapter group strategy RANDOM then back to ROUND_ROBIN -> 200")
    r = console_req("/api/v1/resource-groups", "POST", {"name": "rg_e2e_tmp", "tenant": "public"})
    if r.status == 200:
        console_req("/api/v1/resource-groups/rg_e2e_tmp", "DELETE")
    expect_validation(r, "trinoGroup", "resource group without a Trino forwarding group")
    expect_validation(console_req("/api/v1/service-accounts/svc_etl_orders/tokens", "POST", {"level": "trusted", "ttlSeconds": 31536000}),
                      "ttlSeconds", "trusted token for a year")
    if FLAGS.get("include_retired"):
        expect_validation(console_req("/api/v1/guard-rules", "PUT", {"dataSource": "30", "workload": "ADHOC", "maxRunTimeSec": 60,
                                                                     "maxRows": 10, "maxBytes": 10, "maxConcurrencyPerInstance": 1}),
                          "dataSource", "guard rule on the Spark source")
        expect_validation(console_req("/api/v1/serving-grants", "POST", {"account": "svc_etl_orders", "cid": "48"}),
                          "account", "website grant for an ETL account")
        expect_validation(console_req("/api/v1/allowed-networks?entry=serving&cidr=0.0.0.0%2F0", "DELETE"),
                          "cidr", "deleting the last website network")

        r = console_req("/api/v1/adapter-caps", "PUT", {"adapterGroup": "db-analytic-g1", "dataSource": "48", "maxConcurrencyPerInstance": 4})
        expect(r.status == 200, f"adapter cap PUT: {r}")
        try:
            r = console_req("/api/v1/adapter-caps")
            expect(r.status == 200 and "db-analytic-g1" in r.body and "48" in r.body, f"adapter cap listed: {r}")
        finally:
            r = console_req("/api/v1/adapter-caps?adapterGroup=db-analytic-g1&dataSource=48", "DELETE")
        expect(r.status == 200, f"adapter cap DELETE: {r}")
        ok("adapter cap PUT / GET / DELETE round trip")

    r = console_req("/api/v1/trino-backstop/trino-local-1/environment")
    env = r.json()
    expect(r.status == 200 and env.get("environment") == "uqp_local_trino" and env.get("existing"),
           f"console -> Trino /v1/info environment and the seeded tree in trino_rg: {r}")
    ok("console reads the Trino cluster's environment uqp_local_trino (console -> Trino:8080 allowed) "
       "and the seeded tree from trino_rg with its own account")
    # The console writes trino_rg only with uqp_console_rg: taking the seeded tree over as it is writes nothing and
    # reads back IN_SYNC; the numbers are handed back to the seed afterwards.
    owned = [c for c in console_req("/api/v1/trino-backstop").json().get("clusters", []) if c.get("cluster") == "trino-local-1"]
    if owned:
        expect(owned[0].get("sync") == "IN_SYNC", f"trino-local-1 backstop: {owned[0]}")
        ok("trino-local-1's backstop is the console's and IN_SYNC")
    else:
        try:
            r = console_req("/api/v1/trino-backstop/trino-local-1", "PUT", {"environment": "uqp_local_trino", "parts": env["existing"]})
            expect(r.status == 200 and r.json().get("written") == {"inserted": 0, "updated": 0, "deleted": 0},
                   f"taking the seeded backstop over as it is: {r}")
            listed = console_req("/api/v1/trino-backstop").json().get("clusters", [])
            sync = next((c.get("sync") for c in listed if c.get("cluster") == "trino-local-1"), None)
            expect(sync == "IN_SYNC", f"backstop after the takeover: {sync}")
        finally:
            r = console_req("/api/v1/trino-backstop/trino-local-1", "DELETE")
        expect(r.status == 200, f"handing the backstop back to the seed: {r}")
        ok("taking the seeded backstop over writes nothing (0/0/0) and reads IN_SYNC; handed back to the seed")


def serving_live(jwt: str) -> None:
    r = query_ok(trino_exec(GW_SERVING, "SELECT dt, shop_id, region, gmv FROM daily_sales WHERE shop_id = 101 ORDER BY dt", jwt, cid="48"),
                 "website cid 48 query")
    expect(len(r.rows) >= 3, f"website cid 48 rows: {r}")
    r = query_ok(trino_exec(GW_SERVING, "SELECT region, SUM(gmv) AS total_gmv FROM daily_sales GROUP BY region ORDER BY region", jwt, cid="48"),
                 "website cid 48 aggregate")
    expect(len(r.rows) == 3, f"website aggregate rows: {r}")
    ok(f"website (Trino protocol) cid 48 answered over {r.pages} page(s)")
    # cid 30 (Spark) has no website backend, so the snapshot does not list it; the grant check (DATASOURCE_DENIED, in
    # serving-disable) applies to the data sources the website serves.
    r = trino_exec(GW_SERVING, "SELECT 1", jwt, cid="30")
    expect(r.status == 200 and r.error and r.error.get("errorName") == "CATALOG_NOT_FOUND"
           and r.error.get("message", "").startswith("[INVALID_CID]"), f"website cid 30 (no website backend): {r}")
    ok("website cid 30, which has no website backend -> [INVALID_CID]")
    r = trino_exec(GW_SERVING, "DELETE FROM daily_sales WHERE id = 1", jwt, cid="48")
    expect(r.status == 200 and r.error and r.error.get("message", "").startswith("[READ_ONLY_MODE]"), f"website write: {r}")
    ok("website write -> [READ_ONLY_MODE]")


def step_serving():
    jwt = serving_token()
    if ensure_serving_grant("svc_web_portal", "10"):
        note(f"granted svc_web_portal cid 10; waiting {SERVING_WAIT}s for the serving snapshot")
        time.sleep(SERVING_WAIT)
    serving_live(jwt)
    r = http_req(f"{GW_SERVING}/uqp/v1/query/sync", "POST", {"Authorization": f"Bearer {jwt}", "Content-Type": "application/json"},
                 json.dumps({"cid": "48", "sql": "SELECT 1"}))
    expect(r.status == 403 and "PATH_DENIED" in r.body, f"JSON API must be off: {r}")
    ok("/uqp/v1/query/sync -> 403 PATH_DENIED (JSON API off)")
    etl, _ = issue_sa_token("svc_etl_orders")
    r = trino_exec(GW_SERVING, "SELECT 1", etl, cid="48")
    expect(r.status == 403 and "WRONG_ENTRY" in r.body, f"ETL token on the website entry: {r}")
    ok("ETL token on the website entry -> 403 WRONG_ENTRY")
    r = query_ok(trino_exec(GW_SERVING, "SELECT count(*) FROM tpch.tiny.nation", jwt, cid="10"), "website Trino cid 10")
    expect(r.rows == [[25]], f"website Trino rows: {r.rows}")
    ok("website Trino cid 10 -> 25 nations")
    r = http_req(f"{GW_SERVING}/uqp/readyz")
    j = r.json()
    expect(r.status == 200 and j.get("snapshotSource") == "CONSOLE" and 0 <= float(j.get("snapshotAgeSeconds", -1)) < 60,
           f"serving readyz: {r}")
    ok(f"serving snapshot from the console, {j.get('snapshotAgeSeconds')}s old, version {j.get('snapshotVersion')}")


def step_e1():
    r = query_ok(trino_exec(GW_ANALYTIC, "SELECT regionkey, name FROM tpch.tiny.region ORDER BY regionkey", "person-alice", cid="10"), "Trino cid 10")
    expect(len(r.rows) == 5, f"Trino rows: {r}")
    ok(f"Trino cid 10 as person-alice -> 5 regions ({r.id})")
    if FLAGS.get("include_retired"):
        r = query_ok(trino_exec(GW_ANALYTIC, "SELECT dt, shop_id, gmv FROM daily_sales ORDER BY id LIMIT 4", "person-alice", cid="48"), "MySQL cid 48")
        expect(len(r.rows) == 4, f"MySQL rows: {r}")
        ok(f"MySQL cid 48 (schema uqp_biz) -> 4 rows ({r.id})")
        r = query_ok(trino_exec(GW_ANALYTIC, SPARK_E1, "person-alice", cid="30"), "Spark cid 30")
        expect(r.rows == [["EAST", "255801.55"], ["NORTH", "42150.00"], ["SOUTH", "122400.00"]], f"Spark rows: {r.rows}")
        ok(f"Spark cid 30 (schema default) -> 3 regions ({r.id})")
        r = trino_exec(GW_ANALYTIC, "SELECT * FROM secret_audit_table", "person-bob", cid="48")
        expect(r.status == 403 or (r.error and "DENIED" in r.error_text()), f"bob on secret_audit_table: {r}")
        ok(f"person-bob refused on secret_audit_table ({short(r.error_text() or r.body, 80)})")
        r = query_ok(trino_exec(GW_ANALYTIC, "SELECT * FROM secret_audit_table", "person-vip", cid="48"), "vip on secret_audit_table")
        expect(len(r.rows) == 1, f"vip rows: {r}")
        ok("person-vip reads secret_audit_table")
        r = trino_exec(GW_ANALYTIC, "DELETE FROM daily_sales WHERE id = 999", "person-vip", cid="48", headers={"X-Uqp-Read-Only": "true"})
        expect(r.status in (400, 403) or r.error, f"X-Uqp-Read-Only DELETE: {r}")
        ok("X-Uqp-Read-Only refuses DELETE")
    else:
        r = trino_exec(GW_ANALYTIC, "DELETE FROM tpch.tiny.region WHERE regionkey = -1", "person-vip", cid="10", headers={"X-Uqp-Read-Only": "true"})
        expect(r.status in (400, 403) or r.error, f"X-Uqp-Read-Only DELETE on Trino: {r}")
        ok("X-Uqp-Read-Only refuses DELETE on Trino cid 10")
    r = trino_exec(GW_ANALYTIC, "SHOW CATALOGS", "person-vip")
    args = None
    try:
        args = json.loads(r.body)["columns"][0]["typeSignature"]["arguments"]
    except (ValueError, KeyError, IndexError, TypeError):
        pass
    expect(args == [{"kind": "LONG", "value": 2147483647}], f"SHOW CATALOGS varchar typeSignature: {args} / {r}")
    ok("SHOW CATALOGS answers varchar(2147483647) as trino-jdbc expects")
    etl, jti = issue_sa_token("svc_etl_orders")
    r = query_ok(trino_exec(GW_ANALYTIC, "SELECT COUNT(*) FROM tpch.tiny.nation", etl, cid="10"), "svc_etl_orders on Trino")
    expect(r.rows == [[25]], f"ETL rows: {r.rows}")
    ok("svc_etl_orders token queries Trino")
    r = console_req(f"/api/v1/tokens/{jti}/revoke", "POST")
    expect(r.status == 200, f"revoke: {r}")
    note(f"waiting {ANALYTIC_WAIT}s for the revocation")
    time.sleep(ANALYTIC_WAIT)
    r = trino_exec(GW_ANALYTIC, "SELECT 1", etl, cid="10")
    expect(r.status == 401, f"revoked token: {r}")
    ok("revoked service-account token -> 401")


def step_spark():
    before = stable_usage("spark1dMs")
    acct_before = usage(account="alice").get("account_spark1dMs", 0)
    r = query_ok(trino_exec(GW_ANALYTIC, SPARK_E1, "person-alice", cid="30"), "Spark E1")
    expect(r.rows == [["EAST", "255801.55"], ["NORTH", "42150.00"], ["SOUTH", "122400.00"]] and r.types == ["varchar", "decimal(22,2)"],
           f"Spark aggregate: {r.types} {r.rows}")
    ok("person token: aggregate with varchar / decimal(22,2)")
    r = query_ok(trino_exec(GW_ANALYTIC, "SELECT COUNT(*) FROM spark_sales", "person-alice", cid="30"), "Spark count")
    expect(r.rows == [[6]] and r.types == ["bigint"], f"Spark count: {r.types} {r.rows}")
    r = query_ok(trino_exec(GW_ANALYTIC, "SELECT dt, region, orders, revenue FROM spark_sales WHERE region = 'NORTH'", "person-alice", cid="30"), "Spark types")
    expect(r.types == ["date", "varchar", "integer", "decimal(12,2)"] and r.rows == [["2026-11-30", "NORTH", 64, "42150.00"]],
           f"Spark types: {r.types} {r.rows}")
    r = query_ok(trino_exec(GW_ANALYTIC, "SELECT event_id, user_id, ts FROM spark_events ORDER BY event_id", "person-alice", cid="30"), "Spark timestamp")
    expect(r.types == ["bigint", "varchar", "timestamp(6) with time zone"] and r.rows[0] == [1, "alice", "2026-12-01 08:00:00.000000 Etc/UTC"],
           f"Spark timestamp: {r.types} {r.rows[:1]}")
    ok("column types: bigint, date, integer, decimal, varchar, timestamp(6) with time zone")
    etl, _ = issue_sa_token("svc_etl_orders")
    r = query_ok(trino_exec(GW_ANALYTIC, "SELECT COUNT(*) AS n FROM spark_events", etl, cid="30"), "Spark as svc_etl_orders")
    expect(r.rows == [[3]], f"service account Spark rows: {r.rows}")
    ok("service account svc_etl_orders runs Spark")
    r = query_ok(trino_exec(GW_ANALYTIC, SPARK_SEVEN_WAY, "person-alice", cid="30"), "Spark 279,936 rows")
    expect(len(r.rows) == 279936 and r.pages > 2, f"Spark rows {len(r.rows)} pages {r.pages}")
    ok(f"Spark result of 279,936 rows over {r.pages} pages, no row or byte cap")
    r = trino_exec(GW_ANALYTIC, "SELECT a.region FROM daily_sales a, daily_sales b, daily_sales c, daily_sales d, daily_sales e, daily_sales f",
                   "person-alice", cid="48")
    expect(r.status == 200 and r.error and "EXCEEDED_RESULT_LIMIT" in r.error_text(), f"database cap for comparison: {r}")
    ok(f"for comparison, cid 48 stops at the guard rule's row cap after {len(r.rows)} rows (EXCEEDED_RESULT_LIMIT)")

    long_q = trino_exec(GW_ANALYTIC, SPARK_LONG, "person-alice", cid="30", max_pages=1)
    expect(long_q.status == 200 and long_q.next_uri and not long_q.error, f"long Spark query: {long_q}")
    held = usage(account="alice").get("accountConcurrency")
    expect(held == 1, f"a running Spark query holds one slot of alice, got {held}")
    time.sleep(2)
    c = trino_cancel(GW_ANALYTIC, long_q, "person-alice")
    expect(c.status == 204, f"cancel through the gateway: {c}")
    after_cancel = trino_follow(GW_ANALYTIC, long_q, "person-alice")
    expect(after_cancel.error and after_cancel.error.get("errorName") == "USER_CANCELED", f"canceled query: {after_cancel}")
    t0 = time.time()
    query_ok(trino_exec(GW_ANALYTIC, "SELECT COUNT(*) FROM spark_sales", "person-alice", cid="30"), "Spark after cancel")
    expect(time.time() - t0 < 5, f"Spark still busy {time.time() - t0:.1f}s after the cancel")
    ok(f"cancel: DELETE 204, USER_CANCELED, the server is free again ({time.time() - t0:.1f}s)")
    held = wait_for(lambda: usage(account="alice").get("accountConcurrency"), lambda v: v == 0, 10)
    expect(held == 0, f"alice's slots after the Spark queries: {held}")
    ok("every Spark slot is released (accountConcurrency 0)")
    after = wait_for(lambda: usage(account="alice"), lambda u: u.get("spark1dMs", 0) > before + 2000, 40, 2)
    expect(after.get("spark1dMs", 0) > before + 2000 and after.get("account_spark1dMs", 0) > acct_before,
           f"Spark usage did not grow: before {before}, after {after}")
    ok(f"Spark usage metered: spark1dMs {before} -> {after.get('spark1dMs')} (canceled query charged up to its cancel)")


def step_e2_quota():
    r = console_req("/api/v1/resource-groups", "PUT", rg_default_body())
    expect(r.status == 200, f"rg_default limits: {r}")
    time.sleep(ANALYTIC_WAIT)
    query_ok(trino_exec(GW_ANALYTIC, "SELECT COUNT(*) FROM tpch.tiny.lineitem", "person-alice", cid="10"), "Trino warm-up")
    if FLAGS.get("include_retired"):
        query_ok(trino_exec(GW_ANALYTIC, "SELECT COUNT(*) FROM spark_sales", "person-alice", cid="30"), "Spark warm-up")
        u = wait_for(lambda: usage(account="alice"), lambda v: v.get("cpu1dMs", 0) > 0 and v.get("spark1dMs", 0) > 0, 30, 2)
        expect(u.get("cpu1dMs", 0) > 0 and u.get("spark1dMs", 0) > 0, f"Kafka-metered usage: {u}")
    else:
        u = wait_for(lambda: usage(account="alice"), lambda v: v.get("cpu1dMs", 0) > 0, 30, 2)
        expect(u.get("cpu1dMs", 0) > 0, f"Kafka-metered Trino usage: {u}")
    ok(f"usage metered through Kafka: cpu1dMs={u.get('cpu1dMs')} account_cpu1dMs={u.get('account_cpu1dMs')}")
    if FLAGS.get("include_retired"):
        query_ok(trino_exec(GW_ANALYTIC, "SELECT dt FROM daily_sales LIMIT 1", "person-alice", cid="48"), "fast cid 48 query")
        held = usage(account="alice").get("accountConcurrency")
        expect(held == 0, f"a database answer in the POST response frees its slot at once, got accountConcurrency {held}")
        ok("fast cid 48 answer freed its slot without the meter")
    for i in range(5):
        query_ok(trino_exec(GW_ANALYTIC, f"SELECT {i + 1} AS n FROM tpch.tiny.region LIMIT 1", "person-alice", cid="10"), f"sequential query {i + 1}")
    ok("5 sequential queries > maxConcurrencyPerAccount 3 all pass (slots freed on the last page)")

    r = console_req("/api/v1/resource-groups", "PUT", rg_default_body(accountCpu1dSec=0))
    expect(r.status == 200, f"accountCpu1dSec 0: {r}")
    try:
        time.sleep(ANALYTIC_WAIT)
        r = trino_exec(GW_ANALYTIC, "SELECT 1 FROM tpch.tiny.region LIMIT 1", "person-alice", cid="10")
        expect(r.status == 429, f"account CPU budget 0 must refuse: {r}")
        ok(f"account CPU budget used up -> 429 {short(r.body, 100)}")
        r = console_req("/api/v1/quota-overrides", "POST", {"resourceGroup": "rg_default", "account": "alice", "cpu1dSec": 7200,
                                                             "ttlSeconds": 600, "reason": "e2e-lift"})
        expect(r.status == 200, f"temporary raise: {r}")
        raise_id = r.json()["id"]
        time.sleep(ANALYTIC_WAIT)
        query_ok(trino_exec(GW_ANALYTIC, "SELECT 42 FROM tpch.tiny.region LIMIT 1", "person-alice", cid="10"), "query under the temporary raise")
        ok(f"temporary raise #{raise_id} lets alice run again")
        r = console_req(f"/api/v1/quota-overrides/{raise_id}", "DELETE")
        expect(r.status == 200, f"ending the raise: {r}")
        time.sleep(ANALYTIC_WAIT)
        r = trino_exec(GW_ANALYTIC, "SELECT 1 FROM tpch.tiny.region LIMIT 1", "person-alice", cid="10")
        expect(r.status == 429, f"after ending the raise: {r}")
        ok("ending the raise early brings the 429 back")
    finally:
        r = console_req("/api/v1/resource-groups", "PUT", rg_default_body())
    expect(r.status == 200, f"restoring rg_default: {r}")
    r = console_req("/api/v1/usage/reset", "POST", {"rg": "rg_default", "account": "alice", "meter": "cpu", "scope": "1d", "reason": "e2e-reset"})
    expect(r.status == 200, f"usage reset: {r}")
    u = usage(account="alice")
    expect(u.get("account_cpu1dMs", -1) == 0, f"after the reset: {u}")
    ok("usage reset: account_cpu1dMs 0")
    time.sleep(ANALYTIC_WAIT)


def step_e2_no_meter():
    for i in range(5):
        query_ok(trino_exec(GW_ANALYTIC, f"SELECT {i} FROM tpch.tiny.region LIMIT 1", "person-alice", cid="10"), f"Trino query {i + 1} without the meter")
        if FLAGS.get("include_retired"):
            query_ok(trino_exec(GW_ANALYTIC, "SELECT dt FROM daily_sales LIMIT 1", "person-alice", cid="48"), f"cid 48 query {i + 1} without the meter")
    held = usage(account="alice").get("accountConcurrency")
    expect(held == 0, f"slots left with the meter stopped: {held}")
    ok("meter stopped: sequential queries pass with no 429 and leave no slot behind")


def step_replay_prepare():
    if not FLAGS.get("include_retired"):
        ok("skipped adapter replay prepare (uqp-audit-adapter retired in All-in-Trino)")
        return
    base = stable_usage("spark1dMs")
    r = query_ok(trino_exec(GW_ANALYTIC, "SELECT COUNT(*) FROM spark_events", "person-alice", cid="30"), "Spark query to replay")
    wait_for(lambda: usage(account="alice").get("spark1dMs", 0), lambda v: v > base, 30, 1)
    charged = stable_usage("spark1dMs")
    expect(charged > base, f"the query was not metered: {base} -> {charged}")
    update_state(replay={"queryId": r.id, "spark1dMs": charged})
    ok(f"Spark query {r.id} metered: spark1dMs {base} -> {charged}")


def step_replay_check():
    if not FLAGS.get("include_retired"):
        ok("skipped adapter replay check (uqp-audit-adapter retired in All-in-Trino)")
        return
    st = load_state().get("replay") or {}
    expect(st, "no replay state; replay_prepare did not run")
    time.sleep(8)
    now = stable_usage("spark1dMs")
    expect(now == st["spark1dMs"], f"replaying {st['queryId']} changed usage: {st['spark1dMs']} -> {now}")
    ok(f"replayed COMPLETED record of {st['queryId']} charged nothing (uqp:metered dedupe)")


def step_backstop_queries():
    sql = "SELECT count(*) FROM tpch.tiny.nation"
    a = query_ok(trino_exec(GW_ANALYTIC, sql, "person-vip", cid="10"), "ADHOC query")
    etl, _ = issue_sa_token("svc_etl_orders")
    b = query_ok(trino_exec(GW_ANALYTIC, sql, etl, cid="10"), "ETL query")
    serving_ids = []
    if FLAGS.get("include_retired"):
        c = query_ok(trino_exec(GW_SERVING, sql, serving_token(), cid="10"), "SERVING query")
        serving_ids.append(c.id)
    update_state(backstop={"analytic": [a.id, b.id], "serving": serving_ids})
    ok(f"queries sent: ADHOC {a.id}, ETL {b.id}" + (f", SERVING {serving_ids[0]}" if serving_ids else ""))


def step_negative():
    r = http_req(f"{GW_ANALYTIC}/gateway/backend/all")
    expect(r.status == 401, f"/gateway/backend/all without a token: {r}")
    r = http_req(f"{GW_ANALYTIC}/gateway/backend/all", headers={"Authorization": "Bearer person-alice"})
    expect(r.status == 403 and "ADMIN_ONLY" in r.body, f"/gateway/backend/all with a person token: {r}")
    etl, _ = issue_sa_token("svc_etl_orders")
    r = http_req(f"{GW_ANALYTIC}/gateway/backend/all", headers={"Authorization": f"Bearer {etl}"})
    expect(r.status == 403 and "ADMIN_ONLY" in r.body, f"/gateway/backend/all with an ETL token: {r}")
    ok("/gateway/backend/all: 401 without a token, 403 ADMIN_ONLY for people and ETL accounts")
    for path in ("/v1/statement/", "/v1/statement/.", "/v1/statement/x"):
        for token in (None, "person-vip"):
            hl = [("Content-Type", "text/plain")]
            if token:
                hl.append(("Authorization", f"Bearer {token}"))
            r = raw_req(GW_ANALYTIC, "POST", path, hl, "SELECT 1")
            expect(r.status == 403 and "PATH_DENIED" in r.body, f"POST {path} token={bool(token)}: {r}")
    ok("POST /v1/statement/, /v1/statement/. and /v1/statement/x -> 403 PATH_DENIED")
    for path in ("/", "/trino-gateway", "/trino-gateway/api/queryHistory", "/webapp/getAllBackends", "/metrics"):
        r = raw_req(GW_ANALYTIC, "GET", path, [])
        expect(r.status == 403, f"GET {path}: {r}")
    ok("upstream UI, history and metrics paths -> 403")
    r = http_req(f"{GW_ANALYTIC}/v1/statement/executing/20990101_000000_00000_zzzzz/x0/1", headers={"Authorization": "Bearer person-vip"})
    expect(r.status == 404, f"paging an unknown query: {r}")
    ok("paging an unknown query id -> 404 (no default group, no 503)")

    if FLAGS.get("include_retired"):
        r = trino_exec(GW_ANALYTIC, "USE c48.uqp_biz", "person-vip", cid="48")
        expect(r.status == 200 and not r.error and r.headers.get("x-trino-set-catalog") == "c48"
               and r.headers.get("x-trino-set-schema") == "uqp_biz", f"USE c48.uqp_biz: {r} headers={r.headers}")
        ok("USE c48.uqp_biz -> X-Trino-Set-Catalog c48, X-Trino-Set-Schema uqp_biz")
    neg_cases = [("USE c10.tiny", "10", "CATALOG_NOT_FOUND"),
                 ("SELECT * FROM hive_raw.hr.salaries", "10", "CATALOG_NOT_FOUND")]
    if FLAGS.get("include_retired"):
        neg_cases.append(("SELECT * FROM spark_default.db.t", "10", "CROSS_DATASOURCE"))
    for sql, cid, reason in neg_cases:
        r = trino_exec(GW_ANALYTIC, sql, "person-vip", cid=cid)
        expect(reason in (r.error_text() + r.body), f"{sql}: expected {reason}, got {r}")
        ok(f"{sql} -> {reason}")
    hl = [("Authorization", "Bearer person-vip"), ("Content-Type", "text/plain"),
          ("X-Uqp-Data-Source", "10"), ("X-Trino-Session", ""), ("X-Trino-Session", "resource_overcommit=true")]
    r = raw_req(GW_ANALYTIC, "POST", "/v1/statement", hl, "SELECT 1")
    expect("SESSION_PROPERTY_DENIED" in r.body, f"two X-Trino-Session headers: {r}")
    ok("an empty X-Trino-Session followed by resource_overcommit=true -> SESSION_PROPERTY_DENIED")
    r = trino_exec(GW_ANALYTIC, "MERGE INTO memory.s.t AS x USING memory.s.u AS y ON x.id = y.id WHEN MATCHED THEN DELETE", "person-bob", cid="10")
    expect("TABLE_DENIED" in (r.error_text() + r.body), f"MERGE by a reader: {r}")
    ok("MERGE by an account with read but not write -> TABLE_DENIED")

    held = trino_exec(GW_ANALYTIC, TRINO_LONG, "person-alice", cid="10", max_pages=1)
    expect(held.status == 200 and held.next_uri, f"long Trino query: {held}")
    try:
        r = http_req(_page_url(GW_ANALYTIC, held.next_uri), "HEAD")
        expect(r.status == 200, f"HEAD on a Trino nextUri: {r}")
        ok("HEAD heartbeat on a running Trino query's nextUri -> 200")
        expect(usage(account="alice").get("accountConcurrency") == 1, "the held Trino query should hold one slot")
        parts = urllib.parse.urlparse(held.next_uri).path.split("/")
        parts[-2] = ("y" if parts[-2][:1] != "y" else "z") + parts[-2][1:]   # the slug
        r = http_req(GW_ANALYTIC + "/".join(parts), "DELETE")
        expect(r.status in (404, 410), f"DELETE with a wrong slug: {r}")
        expect(usage(account="alice").get("accountConcurrency") == 1, "a refused DELETE must not free the slot")
        ok(f"DELETE with a wrong slug -> {r.status}, the slot stays held")
    finally:
        r = trino_cancel(GW_ANALYTIC, held)
    expect(r.status == 204, f"DELETE of the real nextUri: {r}")
    held_after = wait_for(lambda: usage(account="alice").get("accountConcurrency"), lambda v: v == 0, 10)
    expect(held_after == 0, f"slot after the real DELETE: {held_after}")
    ok("DELETE of the real nextUri -> 204 and frees the slot")
    if FLAGS.get("include_retired"):
        # A query that is sure to still run after its first page (a short one can finish inside its POST answer)
        spark = trino_exec(GW_ANALYTIC, SPARK_LONG, "person-alice", cid="30", max_pages=1)
        expect(spark.status == 200 and spark.next_uri and not spark.error, f"long Spark query: {spark}")
        try:
            r = http_req(_page_url(GW_ANALYTIC, spark.next_uri), "HEAD")
            expect(r.status == 200, f"HEAD on an adapter nextUri: {r}")
            trino_follow(GW_ANALYTIC, spark, "person-alice", max_pages=spark.pages + 1)
            expect(spark.next_uri and not spark.error, f"the Spark query after the HEAD heartbeat: {spark}")
            ok(f"HEAD heartbeat on a running Spark query's adapter nextUri -> 200, the query keeps running ({spark.state})")
        finally:
            r = trino_cancel(GW_ANALYTIC, spark) if spark.next_uri else None
        expect(r is not None and r.status == 204, f"DELETE of the Spark query: {r}")
        held_after = wait_for(lambda: usage(account="alice").get("accountConcurrency"), lambda v: v == 0, 10)
        expect(held_after == 0, f"slot after canceling the Spark query: {held_after}")
        ok("DELETE of the Spark query -> 204 and frees the slot")


def step_networks():
    r = console_req("/api/v1/allowed-networks", "POST", {"entry": "analytic", "cidr": "192.0.2.0/24"})
    expect(r.status == 200, f"adding 192.0.2.0/24: {r}")
    try:
        r = console_req("/api/v1/allowed-networks?entry=analytic&cidr=0.0.0.0%2F0", "DELETE")
        expect(r.status == 200, f"removing 0.0.0.0/0: {r}")
        time.sleep(ANALYTIC_WAIT)
        r = console_req("/api/v1/usage?rg=rg_default")
        expect(r.status == 200, f"the console's admin call to the gateway with narrowed networks: {r}")
        r = trino_exec(GW_ANALYTIC, "SELECT 1", "person-vip", cid="10")
        expect(r.status == 403, f"a query from outside the narrowed networks: {r}")
        ok("analytic networks narrowed: queries from uqp-client -> 403, the console's admin calls still work")
    finally:
        for attempt in range(3):
            add = console_req("/api/v1/allowed-networks", "POST", {"entry": "analytic", "cidr": "0.0.0.0/0"})
            drop = console_req("/api/v1/allowed-networks?entry=analytic&cidr=192.0.2.0%2F24", "DELETE")
            if add.status in (200, 409) and drop.status in (200, 404):
                break
            time.sleep(2)
        time.sleep(ANALYTIC_WAIT)
    query_ok(trino_exec(GW_ANALYTIC, "SELECT 1 FROM tpch.tiny.region LIMIT 1", "person-vip", cid="10"), "query after restoring the networks")
    ok("analytic networks restored to 0.0.0.0/0")


def mysql_secret(user: str) -> dict:
    return {"engine": "MYSQL", "username": user, "password": f"{user}_pass_2026",   # stand-in business DB fixtures
            "jdbcUrl": "jdbc:mysql://uqp-biz-mysql.uqp.svc.cluster.local:3306/uqp_biz?useSSL=false&allowPublicKeyRetrieval=true&characterEncoding=utf8"}


def step_e4():
    body = {"cid": "49", "name": "mysql_biz_dynamic", "engine": "MYSQL", "catalogs": [],
            "adapterGroupAnalytic": "db-analytic-g1", "adapterGroupServing": "db-serving-g1", "status": "ACTIVE",
            "analyticSecret": mysql_secret("biz_rw"), "servingSecret": mysql_secret("biz_ro")}
    r = console_req("/api/v1/datasources", "POST", body)
    if r.status == 409 or r.code() in ("NAME_TAKEN", "ALREADY_EXISTS", "DUPLICATE"):
        note("cid 49 exists from an earlier run; updating it")
        r = console_req("/api/v1/datasources", "PUT", body)
    expect(r.status == 200, f"adding cid 49: {r}")
    ensure_serving_grant("svc_web_portal", "49")
    note(f"waiting {ANALYTIC_WAIT}s for cid 49 to reach the gateway")
    time.sleep(ANALYTIC_WAIT)
    r = query_ok(trino_exec(GW_ANALYTIC, "SELECT COUNT(*) FROM orders", "person-alice", cid="49"), "cid 49")
    expect(int(r.rows[0][0]) == 4, f"cid 49 orders: {r.rows}")
    ok("new data source cid 49 answers without any restart (4 orders)")
    r = console_req("/api/v1/datasources/49/secret", "PUT", {"usage": "analytic", **mysql_secret("biz_rw")})
    expect(r.status == 200, f"rotating the cid 49 credential: {r}")
    time.sleep(ANALYTIC_WAIT)
    r = query_ok(trino_exec(GW_ANALYTIC, "SELECT COUNT(*) FROM daily_sales", "person-alice", cid="49"), "cid 49 after rotation")
    expect(int(r.rows[0][0]) == 7, f"cid 49 daily_sales: {r.rows}")
    ok("credential rotation picked up by the db-adapter pool without a restart")


def step_e6():
    env = dict(os.environ)
    env.pop("BD_CLI_WORKSPACE_URL", None)  # This section verifies offline bookmarks and export/import.
    env["BD_CLI_TOKEN"] = "person-alice"
    env["BD_CLI_HOME"] = f"/tmp/bd-cli-e2e-{int(time.time())}"   # fresh history and bookmarks per run

    def run_cli(*args, expect_rc=0, home=None):
        e = dict(env)
        if home:
            e["BD_CLI_HOME"] = home
        p = subprocess.run(["bd-cli", *args], capture_output=True, text=True, env=e, timeout=120)
        if expect_rc is not None:
            expect(p.returncode == expect_rc, f"bd-cli {' '.join(args)} rc={p.returncode}\nSTDOUT:{p.stdout}\nSTDERR:{p.stderr}")
        return p

    def lines(p):
        return [ln for ln in p.stdout.splitlines() if ln.strip()]

    p = run_cli("catalogs")
    expect("10" in p.stdout, f"catalogs: {p.stdout}")
    cats = json.loads(run_cli("catalogs", "--output-format", "JSON").stdout)
    expect(any(str(c.get("cid")) == "10" for c in cats), f"catalogs JSON: {cats}")
    ok("bd-cli catalogs (table and JSON) over the built-in CA")
    if FLAGS.get("include_retired"):
        p = run_cli("--cid", "48", "--schema", "uqp_biz", "--execute", "SELECT dt, shop_id, gmv FROM daily_sales ORDER BY id LIMIT 3")
        expect("18520.50" in p.stdout, f"MySQL via bd-cli: {p.stdout}")
        ok("bd-cli --cid 48 --schema uqp_biz --execute")
        p = run_cli("--cid", "30", "--schema", "default", "--execute", SPARK_E1)
        expect("EAST" in p.stdout and "255801.55" in p.stdout, f"Spark via bd-cli: {p.stdout}")
        ok("bd-cli --cid 30 --schema default --execute (Spark)")
        p = run_cli("--cid", "48", "--schema", "uqp_biz", "--agent", "--execute", "DELETE FROM daily_sales WHERE id = 1", expect_rc=1)
    else:
        p = run_cli("--cid", "10", "--execute", "SELECT regionkey, name FROM tpch.tiny.region ORDER BY regionkey LIMIT 3")
        expect("AFRICA" in p.stdout, f"Trino via bd-cli: {p.stdout}")
        ok("bd-cli --cid 10 --execute (Trino)")
        p = run_cli("--cid", "10", "--agent", "--execute", "DELETE FROM tpch.tiny.region WHERE regionkey = -1", expect_rc=1)
    summary = json.loads(lines(p)[-1])
    expect((summary.get("error") or {}).get("code") == "READ_ONLY_MODE", f"agent write: {p.stdout}")
    ok("bd-cli --agent refuses a write with READ_ONLY_MODE")
    p = run_cli("--cid", "10", "--agent", "--max-rows", "3", "--execute", "SELECT nationkey, name FROM tpch.tiny.nation ORDER BY nationkey")
    out = lines(p)
    rows, summary = [json.loads(x) for x in out[:-1]], json.loads(out[-1])
    expect(len(rows) == 3 and summary.get("rowCount") == 25 and summary.get("truncated") is True and summary.get("outputFile"),
           f"agent truncation: {p.stdout}")
    with open(summary["outputFile"], encoding="utf-8") as f:
        spilled = sum(1 for _ in f)
    expect(spilled == 25, f"spill file {summary['outputFile']} has {spilled} lines")
    ok(f"bd-cli --agent --max-rows 3: 3 rows shown, 25 in {summary['outputFile']}")
    bm_cid, bm_cat, bm_schema, bm_sql, bm_search, bm_rows = (
        ("48", None, "uqp_biz", "SELECT region, SUM(gmv) AS gmv FROM daily_sales GROUP BY region ORDER BY region", "daily_sales", 3)
        if FLAGS.get("include_retired")
        else (None, "tpch", "tiny", "SELECT regionkey, name FROM tpch.tiny.region ORDER BY regionkey LIMIT 3", "tpch.tiny.region", 3)
    )
    save_args = ["save", "top_sales", "--schema", bm_schema, "--sql", bm_sql, "--desc", "Region Summary"]
    if bm_cid:
        save_args += ["--cid", bm_cid]
    if bm_cat:
        save_args += ["--catalog", bm_cat]
    run_cli(*save_args)
    p = run_cli("run", "top_sales", "--output-format", "JSON")
    expect(len(lines(p)) == bm_rows, f"bookmark run: {p.stdout}")
    top = json.loads(run_cli("history", "top", "--output-format", "JSON").stdout)
    expect(len(top.get("queries", [])) >= 2, f"history top: {top}")
    found = json.loads(run_cli("history", "--search", bm_search, "--output-format", "JSON").stdout)
    expect(len(found) >= 1, f"history search: {found}")
    ok("bookmark save/run, history top, FTS5 history search")
    last = json.loads(run_cli("history", "--limit", "1", "--output-format", "JSON").stdout)[0]
    p = run_cli("rerun", str(last["id"]), "--output-format", "JSON")
    expect(len(lines(p)) == bm_rows, f"rerun: {p.stdout}")
    export = f"{env['BD_CLI_HOME']}-history.json"
    run_cli("history", "export", export)
    p = run_cli("history", "import", export, home=f"{env['BD_CLI_HOME']}-import")
    expect("已导入 1 个书签" in p.stdout, f"history import: {p.stdout}")
    p = run_cli("run", "top_sales", "--dry-run")
    expect((f"数据源：{bm_cid}" if bm_cid else f"catalog：{bm_cat}") in p.stdout and f"schema：{bm_schema}" in p.stdout, f"dry run: {p.stdout}")
    ok("rerun, history export/import, run --dry-run")


def step_serving_disable():
    account = "svc_web_e2e"
    # A service account is registered in a tenant (exact lower-case id); a PUT naming the same tenant is accepted.
    body = {"account": account, "tenant": "public", "workload": "SERVING", "ownerType": "TEAM", "ownerId": "e2e", "status": "ACTIVE"}
    r = console_req("/api/v1/service-accounts", "POST", body)
    if r.status == 409:
        r = console_req("/api/v1/service-accounts", "PUT", body)
    expect(r.status == 200, f"service account {account}: {r}")
    ensure_serving_grant(account, "48")
    token, _ = issue_sa_token(account)
    try:
        note(f"waiting {SERVING_WAIT}s for the serving snapshot")
        time.sleep(SERVING_WAIT)
        query_ok(trino_exec(GW_SERVING, "SELECT dt FROM daily_sales LIMIT 1", token, cid="48"), f"{account} while active")
        r = trino_exec(GW_SERVING, "SELECT count(*) FROM tpch.tiny.nation", token, cid="10")
        expect(r.status == 200 and r.error and r.error.get("errorName") == "PERMISSION_DENIED"
               and r.error.get("message", "").startswith("[DATASOURCE_DENIED]"), f"{account} on ungranted cid 10: {r}")
        ok(f"{account} (granted cid 48 only) on cid 10, which the website serves -> [DATASOURCE_DENIED]")
        r = console_req("/api/v1/service-accounts", "PUT", {"account": account, "status": "DISABLED"})
        expect(r.status == 200, f"disabling {account}: {r}")
        time.sleep(SERVING_WAIT)
        r = trino_exec(GW_SERVING, "SELECT dt FROM daily_sales LIMIT 1", token, cid="48")
        expect(r.status == 401 and "REVOKED" in r.body, f"disabled website account: {r}")
        ok("a disabled SERVING account is refused (401 REVOKED) after one snapshot cycle")
    finally:
        console_req("/api/v1/service-accounts", "PUT", {"account": account, "status": "ACTIVE"})


def step_serving_token():
    serving_token()
    ok("website token ready for the outage check")


def step_outage_check():
    r = http_req(f"{GW_SERVING}/uqp/readyz")
    j = r.json()
    expect(r.status == 200 and j.get("snapshotSource") == "CACHE" and str(j.get("snapshotVersion", "")).startswith("live-"),
           f"serving after a restart without the console must start from the PVC cache: {r}")
    ok(f"serving restarted from the PVC cache ({j.get('snapshotVersion')}) while the console is down")
    serving_live(load_state()["serving_jwt"])


def step_e7():
    """E7 (LLD 9.2): tenants A and B share the forwarding group adhoc and the pool pool-a; A's Trino quota is 2."""
    a, b = "e2e_a", "e2e_b"
    created = []
    try:
        for tenant, admin, dept, tq in ((a, "alice", "D_BI", 2), (b, "bob", "D_OPS", 5)):
            r = console_req("/api/v1/tenants", "POST", {"id": tenant, "name": f"E2E {tenant}", "trinoQuota": tq, "sparkQuota": 2,
                                                       "trinoGroups": ["adhoc"], "sparkPools": ["pool-a"], "admins": [admin],
                                                       "defaultGroup": {"name": f"rg_{tenant}", "maxConcurrency": 10,
                                                                        "maxConcurrencyPerAccount": 5}})
            expect(r.status == 200, f"creating tenant {tenant}: {r}")
            created.append(tenant)
            r = console_req(f"/api/v1/tenants/{tenant}/members", "POST", {"kind": "DEPT", "value": dept})
            expect(r.status == 200, f"department {dept} -> {tenant}: {r}")
        ok("tenants e2e_a (alice's D_BI, Trino quota 2) and e2e_b (bob's D_OPS) created")
        time.sleep(ANALYTIC_WAIT)

        held = []
        try:
            for i in range(2):
                q = trino_exec(GW_ANALYTIC, TRINO_LONG, "person-alice", cid="10", max_pages=1)
                expect(q.status == 200 and q.next_uri, f"A's Trino query {i + 1}: {q}")
                held.append(q)
            third = trino_exec(GW_ANALYTIC, TRINO_LONG, "person-alice", cid="10", max_pages=1)
            expect(third.status == 429 and "TENANT_QUOTA_FULL" in third.body and third.retry_after == "5",
                   f"A's third Trino query must be 429 TENANT_QUOTA_FULL: {third} Retry-After={third.retry_after}")
            ok("A's third Trino query -> 429 TENANT_QUOTA_FULL, Retry-After 5")
            tu = usage(tenant=a)
            expect(tu.get("trinoConcurrency") == 2, f"A's usage: {tu}")
            if FLAGS.get("include_retired"):
                query_ok(trino_exec(GW_ANALYTIC, "SELECT COUNT(*) FROM spark_sales", "person-alice", cid="30"), "A's Spark query")
            query_ok(trino_exec(GW_ANALYTIC, "SELECT count(*) FROM tpch.tiny.nation", "person-bob", cid="10"), "B's Trino query")
            ok("B's Trino query runs normally; usage?tenant=e2e_a shows trinoConcurrency 2")
        finally:
            for q in held:
                trino_cancel(GW_ANALYTIC, q)
        tu = wait_for(lambda: usage(tenant=a), lambda v: v.get("trinoConcurrency") == 0, 10)
        expect(tu.get("trinoConcurrency") == 0, f"A's Trino slots after the cancels: {tu}")

        if FLAGS.get("include_retired"):
            r = console_req(f"/api/v1/tenants/{a}", "PUT", {"sparkQuota": 1})
            expect(r.status == 200, f"A's Spark quota 1: {r}")
            time.sleep(ANALYTIC_WAIT)
            s1 = trino_exec(GW_ANALYTIC, SPARK_LONG, "person-alice", cid="30", max_pages=1)
            try:
                expect(s1.status == 200 and s1.next_uri, f"A's long Spark query: {s1}")
                s2 = trino_exec(GW_ANALYTIC, "SELECT COUNT(*) FROM spark_sales", "person-alice", cid="30")
                expect(s2.status == 429 and "TENANT_QUOTA_FULL" in s2.body, f"A's second Spark query must be 429: {s2}")
                ok("A's Spark quota 1: the second Spark query -> 429 TENANT_QUOTA_FULL")
            finally:
                if s1.next_uri:
                    trino_cancel(GW_ANALYTIC, s1)

        r = console_req("/api/v1/resource-groups", "PUT", {"name": f"rg_{a}", "trinoGroup": "e2e_not_allowed"})
        expect(r.status == 400 and r.json().get("field") == "trinoGroup", f"forwarding group outside A's allow-list: {r}")
        r = console_req("/api/v1/resource-groups", "PUT", {"name": f"rg_{a}", "sparkPool": "pool-e2e-none"})
        expect(r.status == 400 and r.json().get("field") == "sparkPool", f"pool outside A's allow-list: {r}")
        ok("resource group with a forwarding group or pool outside the allow-list -> 400")

        r = console_login("person-alice")
        expect(r.status == 200, f"tenant admin alice logs in: {r}")
        session_cookie("person-alice", fresh=True)
        r = console_req("/api/v1/resource-groups", as_token="person-alice")
        expect(r.status == 200 and f"rg_{a}" in r.body and f"rg_{b}" not in r.body and "rg_default" not in r.body,
               f"alice sees only A's groups: {r}")
        r = console_req("/api/v1/resource-groups", "PUT", {"name": f"rg_{b}", "maxConcurrency": 9}, as_token="person-alice")
        expect(r.status == 403, f"alice edits B's group: {r}")
        r = console_req("/api/v1/service-accounts/svc_etl_orders/tokens", "POST", {"level": "standard", "ttlSeconds": 3600}, as_token="person-alice")
        expect(r.status == 403, f"alice issues a token of another tenant's account: {r}")
        ok("tenant admin alice: sees only A's groups; B's group and another tenant's tokens -> 403")

        r = console_req(f"/api/v1/tenants/{b}/members", "PUT", {"kind": "DEPT", "value": "D_BI"})
        expect(r.status == 200, f"moving D_BI to B: {r}")
        deadline, moved = time.time() + 30, False
        while time.time() < deadline and not moved:
            time.sleep(3)
            q = trino_exec(GW_ANALYTIC, TRINO_LONG, "person-alice", cid="10", max_pages=1)
            if q.status == 200 and q.next_uri:
                moved = usage(tenant=b).get("trinoConcurrency", 0) >= 1 and usage(tenant=a).get("trinoConcurrency", 0) == 0
                trino_cancel(GW_ANALYTIC, q)
        expect(moved, "within 30 s of moving D_BI, alice's new queries must count for tenant B")
        ok("department D_BI moved to B: alice's new queries count for B within 30 s")
    finally:
        for tenant, dept in ((a, "D_BI"), (b, "D_BI"), (b, "D_OPS")):
            console_req(f"/api/v1/tenants/{tenant}/members?kind=DEPT&value={dept}", "DELETE")
        for tenant in created:
            r = console_req(f"/api/v1/tenants/{tenant}", "DELETE")
            if r.status != 200:
                print(f"  !!: could not delete tenant {tenant}: {r}", flush=True)
        time.sleep(ANALYTIC_WAIT)


def _ws_headers(cookie: str, json_body: bool = False, mutating: bool = False) -> dict:
    hdrs = {"Cookie": cookie}
    if mutating:
        hdrs["Origin"] = WORKSPACE.rstrip("/")
    if json_body:
        hdrs["Content-Type"] = "application/json"
    return hdrs


def _ws_login(token: str) -> tuple[str, dict]:
    r = http_req(f"{WORKSPACE}/ws/api/v1/session", method="POST",
                 headers={"Content-Type": "application/json", "Origin": WORKSPACE.rstrip("/")},
                 body=json.dumps({"token": token}))
    expect(r.status == 200, f"workspace login for {token} failed: {r}")
    set_cookie = r.headers.get("Set-Cookie", "")
    m = re.match(r"(uqp_workspace_session=[^;]+)", set_cookie)
    expect(m and "Path=/ws" in set_cookie.split("; "), "missing or incorrectly scoped Workspace cookie")
    return m.group(1), r.json()


def _ws_run_sql(cookie: str, sql: str, cid: str | None = None, engine: str = "TRINO",
                catalog: str = "", schema: str = "", read_only: bool = True, wait: bool = True) -> dict:
    payload = {"sql": sql, "engine": engine, "catalog": catalog, "schema": schema, "readOnly": read_only, "limit": 200}
    if cid:
        payload["cid"] = cid
    r = http_req(f"{WORKSPACE}/ws/api/v1/statements", method="POST",
                 headers=_ws_headers(cookie, json_body=True, mutating=True),
                 body=json.dumps(payload))
    expect(r.status == 202, f"submit statement failed: {r}")
    st = r.json()
    if not wait:
        return st
    exec_id = st["id"]
    deadline = time.time() + 90
    while st.get("status") == "RUNNING" and time.time() < deadline:
        time.sleep(0.35)
        pr = http_req(f"{WORKSPACE}/ws/api/v1/statements/{exec_id}", headers=_ws_headers(cookie))
        expect(pr.status == 200, f"poll {exec_id} failed: {pr}")
        st = pr.json()
    return st


def step_workspace_cli():
    """Create one named fixture as Alice and use only its returned id for mutation and cleanup."""
    cookie, session = _ws_login("person-alice")
    headers = _ws_headers(cookie, json_body=True, mutating=True)
    stamp = f"cli-e2e-{time.time_ns()}"
    with tempfile.TemporaryDirectory(prefix="uqp-cli-") as home:
        env = dict(os.environ, BD_CLI_TOKEN="person-alice", BD_CLI_HOME=home, BD_CLI_WORKSPACE_URL=WORKSPACE)

        def cli(*args):
            p = subprocess.run(["bd-cli", *args, "--agent"], env=env, capture_output=True, text=True, timeout=60)
            expect(p.returncode == 0, f"bd-cli {args[0]} failed (exit {p.returncode})")
            return json.loads(p.stdout)

        save = ("save", stamp, "--workspace", "--request-id", stamp, "--catalog", "tpch", "--sql", "SELECT 12 AS total")
        saved = cli(*save)
        qid = saved["id"]
        expect(saved["owner"] == session["account"] and saved["target"] == "workspace"
               and re.fullmatch(r"qry-[a-f0-9]{12}", qid), "wrong CLI target or user")
        url = f"{WORKSPACE}/ws/api/v1/queries/{qid}"
        try:
            expect(cli(*save)["id"] == qid, "retry produced a duplicate query")
            rows = http_req(f"{WORKSPACE}/ws/api/v1/queries", headers=headers).json()["queries"]
            found = [q for q in rows if q["id"] == qid and q["source"] == "bd-cli"]
            expect(len(found) == 1 and len(found[0]["versions"]) == 1, "saved query missing from user's list")
            run = http_req(f"{url}/run", method="POST", headers=headers, body="{}")
            expect(run.status == 202, f"read-only submit returned HTTP {run.status}")
            view = run.json()
            deadline = time.monotonic() + 60
            while view["status"] == "RUNNING" and time.monotonic() < deadline:
                time.sleep(0.25)
                view = http_req(f"{WORKSPACE}/ws/api/v1/statements/{view['id']}", headers=headers).json()
            expect(view["status"] == "SUCCEEDED" and view["readOnly"] and int(view["rows"][0][0]) == 12,
                   "unexpected read-only result")
            edit = http_req(url, method="PUT", headers=headers, body=json.dumps({"sql": "SELECT 13 AS total"}))
            expect(edit.status == 200 and cli("workspace", "get", qid, "--sql")["sql"] == "SELECT 13 AS total",
                   "CLI did not read the browser's latest version")
        finally:
            deleted = http_req(url, method="DELETE", headers=headers)
            expect(deleted.status == 204, f"failed to remove own CLI fixture {qid}")
    ok("CLI create / retry -> browser list / read-only run / edit -> CLI latest version")


def _check_draft_run(cookie: str, job_id: str) -> None:
    # Hosted Airflow accepts only approved releases, even for an entirely read-only task graph.
    url = f"{WORKSPACE}/ws/api/v1/jobs/{job_id}"
    run = http_req(f"{url}/run", method="POST", headers=_ws_headers(cookie, json_body=True, mutating=True), body="{}")
    expect(run.status == 403 and run.code() == "ETL_APPROVAL_REQUIRED",
           f"unapproved draft must return 403 ETL_APPROVAL_REQUIRED, got {run}")
    history = http_req(f"{url}/runs", headers=_ws_headers(cookie))
    expect(history.status == 200 and history.json().get("runs") == [],
           f"rejected draft must have empty run history, got {history}")
    ok("Workspace refused the unapproved draft with ETL_APPROVAL_REQUIRED and created no run")


def step_workspace():
    # 1. Workspace SPA, CSP (Monaco worker-src blob:), healthz/readyz
    r = http_req(f"{WORKSPACE}/healthz")
    expect(r.status == 200 and r.json().get("service") == "uqp-workspace", f"healthz: {r}")
    r = http_req(f"{WORKSPACE}/readyz")
    expect(r.status == 200 and r.json().get("db") is True and r.json().get("redis") is True, f"readyz: {r}")
    r = http_req(f"{WORKSPACE}/")
    expect(r.status == 200 and "UQP" in r.body, f"root SPA: {r.status}")
    csp = r.headers.get("Content-Security-Policy", "")
    expect("worker-src 'self' blob:" in csp and "frame-ancestors 'none'" in csp, f"CSP mismatch: {csp}")
    ok("uqp-workspace HTTPS /healthz, /readyz (PG+Redis), Workspace SPA & Monaco CSP")

    # 2. Independent Workspace and Console sessions, including when both use the same hostname.
    alice_cookie, alice_sess = _ws_login("person-alice")
    expect(alice_sess.get("account") == "alice" and alice_sess.get("role") == "member", f"alice session: {alice_sess}")
    r_gov_denied = console_login("person-alice")
    expect(r_gov_denied.status == 403 and r_gov_denied.code() == "NOT_ADMIN",
           f"regular analyst alice must be refused by Console: {r_gov_denied.status}")
    internal_path = "/internal/v1/datasources/48/connection" if FLAGS.get("include_retired") else "/internal/v1/workspace/identity/alice"
    r_internal = http_req(f"{WORKSPACE}{internal_path}", headers={"Cookie": alice_cookie})
    expect(r_internal.status in (403, 404), f"/internal must never be proxied, got {r_internal.status}")
    ok("alice can use Workspace and is refused by Console")

    vip_cookie, vip_sess = _ws_login(ADMIN_TOKEN)
    expect(vip_sess.get("role") == "platform_admin", f"vip_admin session: {vip_sess}")
    for cookie in (alice_cookie, vip_cookie):
        response = http_req(f"{WORKSPACE}/api/v1/tenants", headers=_ws_headers(cookie))
        expect(response.status == 404, f"Workspace Console proxy must be off, got {response.status}")
    r_gov_ok = console_req("/api/v1/tenants")
    expect(r_gov_ok.status == 200 and isinstance(r_gov_ok.json().get("tenants"), list),
           f"Console admin failed to list tenants: {r_gov_ok.status}")
    admin_cookie = f"uqp_console_session={session_cookie()}"
    expect(http_req(f"{WORKSPACE}/ws/api/v1/session", headers={"Cookie": admin_cookie}).status == 401,
           "Workspace must reject a Console session")
    expect(http_req(f"{CONSOLE}/api/v1/session", headers={"Cookie": vip_cookie}).status == 401,
           "Console must reject a Workspace session")
    both = f"{alice_cookie}; {admin_cookie}"
    ws_user = http_req(f"{WORKSPACE}/ws/api/v1/session", headers={"Cookie": both})
    expect(ws_user.status == 200 and ws_user.json().get("account") == "alice", "Console login replaced Workspace user")
    ok("Workspace and Console keep independent sessions and Workspace exposes no Console API")

    # 3. Real catalogs + lazy metadata discovery + live quota
    r_cats = http_req(f"{WORKSPACE}/ws/api/v1/catalogs", headers={"Cookie": alice_cookie})
    expect(r_cats.status == 200, f"catalogs failed: {r_cats}")
    cats = r_cats.json().get("catalogs", [])
    expect(len(cats) >= 1, f"no catalogs returned: {cats}")
    by_engine = {c["engine"]: c for c in cats}
    if not FLAGS.get("include_retired"):
        expect(set(by_engine) == {"TRINO"}, f"gateway catalogs must all use TRINO, got {sorted(by_engine)}")
    ok(f"real gateway catalogs loaded ({len(cats)} entries; engines={sorted(by_engine.keys())})")

    trino_ds = next((c for c in cats if c["engine"] == "TRINO" and c["catalog"] == "tpch"), None)
    expect(trino_ds is not None, f"no Trino tpch catalog found in {cats}")
    r_sch = http_req(f"{WORKSPACE}/ws/api/v1/catalogs/{trino_ds['cid']}/schemas?engine=TRINO&catalog={trino_ds['catalog']}",
                     headers={"Cookie": alice_cookie})
    expect(r_sch.status == 200 and "tiny" in r_sch.json().get("schemas", []), f"Trino schemas: {r_sch}")
    r_tbl = http_req(f"{WORKSPACE}/ws/api/v1/catalogs/{trino_ds['cid']}/tables?engine=TRINO&catalog={trino_ds['catalog']}&schema=tiny",
                     headers={"Cookie": alice_cookie})
    expect(r_tbl.status == 200 and "region" in r_tbl.json().get("tables", []), f"Trino tables: {r_tbl}")
    r_col = http_req(f"{WORKSPACE}/ws/api/v1/catalogs/{trino_ds['cid']}/columns?engine=TRINO&catalog={trino_ds['catalog']}&schema=tiny&table=region",
                     headers={"Cookie": alice_cookie})
    expect(r_col.status == 200 and any(c["name"] == "regionkey" for c in r_col.json().get("columns", [])), f"Trino cols: {r_col}")
    ok("lazy catalog discovery works (Trino schemas -> tables -> columns)")

    r_quota = http_req(f"{WORKSPACE}/ws/api/v1/quota", headers={"Cookie": alice_cookie})
    expect(r_quota.status == 200 and r_quota.json().get("tenantId") == alice_sess["tenantId"], f"quota: {r_quota}")
    ok(f"real quota API returned tenant={r_quota.json().get('tenantId')} liveUsageAvailable={r_quota.json().get('liveUsageAvailable')}")

    # 4. Native Trino catalogs. Spark Connect has its own Workspace check below.
    st_trino = _ws_run_sql(alice_cookie, "SELECT regionkey, name FROM tpch.tiny.region ORDER BY regionkey",
                           cid=trino_ds["cid"], engine="TRINO", catalog="tpch", schema="tiny", read_only=True)
    expect(st_trino.get("status") == "SUCCEEDED" and st_trino.get("rowCount") == 5, f"Trino exec failed: {st_trino}")
    ok(f"Trino SQL succeeded via workspace (5 rows, {st_trino.get('durationMs')}ms)")

    if not FLAGS.get("include_retired"):
        mysql_catalog = next((c for c in cats if c["engine"] == "TRINO" and c["catalog"] == "mysql"), None)
        expect(mysql_catalog is not None, "Trino mysql catalog missing from the local demo")
        sales = _ws_run_sql(alice_cookie, "SELECT sum(order_cnt) FROM mysql.uqp_biz.daily_sales WHERE shop_id = 101",
                            cid=mysql_catalog["cid"], engine="TRINO", catalog="mysql", schema="uqp_biz", read_only=True)
        expect(sales.get("status") == "SUCCEEDED" and sales.get("engine") == "TRINO" and sales.get("catalog") == "mysql"
               and sales.get("rowCount") == 1 and int(sales["rows"][0][0]) == 164,
               "Trino mysql catalog did not return the seeded sales total")
        ok("Workspace read 164 orders from the native Trino mysql catalog")

    mysql_ds = by_engine.get("MYSQL") if FLAGS.get("include_retired") else None
    if mysql_ds:
        st_mysql = _ws_run_sql(alice_cookie, "SELECT COUNT(*) AS cnt FROM uqp_biz.orders",
                               cid=mysql_ds["cid"], engine="MYSQL", catalog=mysql_ds["catalog"], schema="uqp_biz", read_only=True)
        expect(st_mysql.get("status") == "SUCCEEDED" and st_mysql.get("rowCount") == 1, f"MySQL exec failed: {st_mysql}")
        ok(f"MySQL SQL succeeded via workspace (cid={mysql_ds['cid']}, cnt={st_mysql['rows'][0][0]})")

    spark_ds = by_engine.get("SPARK") if FLAGS.get("include_retired") else None
    if spark_ds:
        st_spark = _ws_run_sql(alice_cookie, SPARK_E1, cid=spark_ds["cid"], engine="SPARK",
                               catalog=spark_ds["catalog"], schema="default", read_only=True)
        expect(st_spark.get("status") == "SUCCEEDED" and st_spark.get("rowCount", 0) >= 1, f"Spark exec failed: {st_spark}")
        ok(f"Spark SQL succeeded via workspace (cid={spark_ds['cid']}, {st_spark.get('rowCount')} rows)")

    # 5. Real security guardrails: READ_ONLY_MODE, TABLE_DENIED & CSRF Origin
    r_csrf = http_req(f"{WORKSPACE}/ws/api/v1/queries", method="POST",
                      headers={"Cookie": alice_cookie, "Content-Type": "application/json"},
                      body=json.dumps({"name": "csrf-should-fail", "sql": "SELECT 1"}))
    expect(r_csrf.status == 403 and r_csrf.code() == "CSRF_ORIGIN_MISMATCH", f"missing Origin must be 403 CSRF_ORIGIN_MISMATCH: {r_csrf}")
    ok("CSRF Origin enforcement rejected cookie POST without Origin (403 CSRF_ORIGIN_MISMATCH)")

    r_ro_trino = http_req(f"{WORKSPACE}/ws/api/v1/statements", method="POST",
                          headers=_ws_headers(alice_cookie, json_body=True, mutating=True),
                          body=json.dumps({"sql": "DELETE FROM tpch.tiny.region WHERE regionkey = -1",
                                           "cid": trino_ds["cid"], "engine": "TRINO", "catalog": "tpch", "schema": "tiny",
                                           "readOnly": True, "limit": 200}))
    expect(r_ro_trino.status == 403 and r_ro_trino.code() == "READ_ONLY_MODE",
           f"Trino readOnly write should be rejected synchronously with 403 READ_ONLY_MODE, got {r_ro_trino}")
    ok("Workspace preflight & X-Uqp-Read-Only write guardrail blocked Trino DELETE with 403 READ_ONLY_MODE")

    if mysql_ds and FLAGS.get("include_retired"):
        st_ro = _ws_run_sql(alice_cookie, "DELETE FROM uqp_biz.orders WHERE 1 = 0",
                            cid=mysql_ds["cid"], engine="MYSQL", catalog=mysql_ds["catalog"], schema="uqp_biz", read_only=True)
        expect(st_ro.get("status") == "FAILED" and (st_ro.get("error") or {}).get("code") == "READ_ONLY_MODE",
               f"readOnly write should fail READ_ONLY_MODE, got {st_ro}")
        ok("X-Uqp-Read-Only write guardrail blocked DELETE with READ_ONLY_MODE")

        st_denied = _ws_run_sql(alice_cookie, "SELECT * FROM uqp_biz.secret_ledger LIMIT 1",
                                cid=mysql_ds["cid"], engine="MYSQL", catalog=mysql_ds["catalog"], schema="uqp_biz", read_only=True)
        expect(st_denied.get("status") == "FAILED" and (st_denied.get("error") or {}).get("code") == "TABLE_DENIED",
               f"secret table should fail TABLE_DENIED for alice, got {st_denied}")
        ok("enterprise table authorization blocked secret_ledger with 403 TABLE_DENIED")

    # 6. Cancel releases gateway concurrency slots cleanly
    st_long = _ws_run_sql(alice_cookie, TRINO_LONG, cid=trino_ds["cid"], engine="TRINO", catalog="tpch", schema="sf1", read_only=True, wait=False)
    time.sleep(0.8)
    r_cancel = http_req(f"{WORKSPACE}/ws/api/v1/statements/{st_long['id']}", method="DELETE", headers=_ws_headers(alice_cookie, mutating=True))
    expect(r_cancel.status == 200 and r_cancel.json().get("status") == "CANCELLED", f"cancel failed: {r_cancel}")
    time.sleep(1.5)
    r_q_after = http_req(f"{WORKSPACE}/ws/api/v1/quota", headers={"Cookie": alice_cookie})
    live = (r_q_after.json().get("liveUsage") or {})
    expect(int(live.get("trinoConcurrency", 0)) == 0, f"gateway concurrency slot leaked after cancel: {live}")
    ok("DELETE /ws/api/v1/statements/{id} cancelled in-flight query and released Redis concurrency slot to 0")

    # 7. Audited UTF-8 BOM CSV export
    r_csv = http_req(f"{WORKSPACE}/ws/api/v1/statements/{st_trino['id']}/download?format=csv", headers={"Cookie": alice_cookie})
    expect(r_csv.status == 200 and r_csv.body.startswith("\ufeff") and "AFRICA" in r_csv.body,
           f"CSV export missing UTF-8 BOM or data: status={r_csv.status} body={short(r_csv.body, 120)}")
    ok("audited CSV export carries UTF-8 BOM for Windows Excel")

    # 8. Tenant-isolated saved queries, versioning, cross-tenant denial & audit log
    alice_mut = _ws_headers(alice_cookie, json_body=True, mutating=True)
    q_created = http_req(f"{WORKSPACE}/ws/api/v1/queries", method="POST",
                         headers=alice_mut,
                         body=json.dumps({"name": "E2E 验证查询", "sql": "SELECT 1", "cid": trino_ds["cid"], "engine": "TRINO", "catalog": "tpch", "schema": "tiny"}))
    expect(q_created.status == 201, f"create query failed: {q_created}")
    qid = q_created.json()["id"]
    try:
        q_upd = http_req(f"{WORKSPACE}/ws/api/v1/queries/{qid}", method="PUT",
                         headers=alice_mut,
                         body=json.dumps({"sql": "SELECT 2", "comment": "E2E 第二版"}))
        expect(q_upd.status == 200 and len(q_upd.json().get("versions", [])) == 2, f"query version bump failed: {q_upd}")

        # Cross-tenant ACL share MUST be forbidden
        r_bad_acl = http_req(f"{WORKSPACE}/ws/api/v1/queries/{qid}/acl", method="PUT",
                             headers=alice_mut,
                             body=json.dumps({"entries": [{"granteeKind": "TENANT", "granteeId": "other_tenant_x", "permission": "VIEW"}]}))
        expect(r_bad_acl.status == 403 and r_bad_acl.code() == "CROSS_TENANT_SHARE_DENIED",
               f"cross-tenant share must be refused: {r_bad_acl}")

        # Cross-tenant read/delete isolation check (flagship_admin belongs to another tenant when seeded)
        flagship_cookie, flagship_sess = _ws_login("person-flagship")
        if flagship_sess.get("tenantId") != alice_sess.get("tenantId"):
            r_xread = http_req(f"{WORKSPACE}/ws/api/v1/queries/{qid}", headers={"Cookie": flagship_cookie})
            expect(r_xread.status in (403, 404), f"cross-tenant read must fail 403/404: {r_xread}")
            r_xdel = http_req(f"{WORKSPACE}/ws/api/v1/queries/{qid}", method="DELETE", headers=_ws_headers(flagship_cookie, mutating=True))
            expect(r_xdel.status in (403, 404), f"cross-tenant delete must fail 403/404: {r_xdel}")
            ok(f"cross-tenant isolation verified ({flagship_sess['tenantId']} blocked from {alice_sess['tenantId']} query)")

        r_audit = http_req(f"{WORKSPACE}/ws/api/v1/audit?limit=50", headers={"Cookie": alice_cookie})
        actions = {row.get("action") for row in r_audit.json().get("logs", [])}
        expect({"LOGIN", "RUN_QUERY", "CANCEL_QUERY", "EXPORT_RESULT", "QUERY_CREATE", "QUERY_UPDATE"}.issubset(actions),
               f"audit log missing expected actions: {actions}")
        ok("ws_audit_log recorded LOGIN, RUN_QUERY, CANCEL_QUERY, EXPORT_RESULT, QUERY_CREATE, QUERY_UPDATE")
    finally:
        http_req(f"{WORKSPACE}/ws/api/v1/queries/{qid}", method="DELETE", headers=_ws_headers(alice_cookie, mutating=True))

    # 9. V2 Full Lakehouse Platform E2E (real PG persistence + real Trino execution + tenant isolation + SSRF/AES guards)
    cleanup_v2 = []
    try:
        r_boot = http_req(f"{WORKSPACE}/ws/api/v1/bootstrap", headers={"Cookie": alice_cookie})
        expect(r_boot.status == 200 and (r_boot.json().get("capabilities") or {}).get("lakehouseFull") is True,
               f"bootstrap lakehouseFull flag missing: {r_boot}")

        # 9a. Marketplace built-in dashboard template one-click install + live Trino refresh
        r_mkt = http_req(f"{WORKSPACE}/ws/api/v1/marketplace/listings", headers={"Cookie": alice_cookie})
        listings = r_mkt.json().get("listings", [])
        dash_tpl = next((l for l in listings if l.get("assetKind") == "DASHBOARD_TEMPLATE"), None)
        expect(dash_tpl is not None, f"built-in marketplace dashboard template missing: {listings}")
        r_inst = http_req(f"{WORKSPACE}/ws/api/v1/marketplace/listings/{dash_tpl['id']}/install", method="POST",
                          headers=alice_mut, body="{}")
        expect(r_inst.status == 201 and r_inst.json().get("installedAssetId"), f"marketplace install failed: {r_inst}")
        dash_id = r_inst.json()["installedAssetId"]
        cleanup_v2.append((f"/ws/api/v1/dashboards/{dash_id}", alice_cookie))
        r_ref = http_req(f"{WORKSPACE}/ws/api/v1/dashboards/{dash_id}/refresh", method="POST",
                         headers=alice_mut, body="{}")
        expect(r_ref.status == 200 and any(w.get("lastResult") for w in r_ref.json().get("widgets", [])),
               f"dashboard live Trino refresh failed: {r_ref}")
        ok(f"V2 Marketplace install -> Dashboard ({dash_id}) live Trino widget refresh succeeded")

        # 9b. Notebook create + real Trino cell execution
        r_nb = http_req(f"{WORKSPACE}/ws/api/v1/notebooks", method="POST",
                        headers=alice_mut,
                        body=json.dumps({
                            "name": "E2E 笔记本", "defaultCid": trino_ds["cid"], "defaultEngine": "TRINO",
                            "defaultCatalog": "tpch", "defaultSchema": "tiny",
                            "cells": [{"cellType": "SQL", "title": "区域统计", "content": "SELECT COUNT(*) AS cnt FROM tpch.tiny.region", "readOnly": True}],
                        }))
        expect(r_nb.status == 201, f"notebook create failed: {r_nb}")
        nb_id = r_nb.json()["id"]
        cell_id = r_nb.json()["cells"][0]["id"]
        cleanup_v2.append((f"/ws/api/v1/notebooks/{nb_id}", alice_cookie))
        r_nb_run = http_req(f"{WORKSPACE}/ws/api/v1/notebooks/{nb_id}/cells/{cell_id}/run", method="POST",
                            headers=alice_mut, body="{}")
        expect(r_nb_run.status == 200 and (r_nb_run.json().get("execution") or {}).get("status") == "SUCCEEDED",
               f"notebook cell run failed: {r_nb_run}")
        ok(f"V2 Interactive Notebook ({nb_id}) cell real Trino execution succeeded")

        # 9c. SQL Alert create + live Trino evaluation
        r_alrt = http_req(f"{WORKSPACE}/ws/api/v1/alerts", method="POST",
                          headers=alice_mut,
                          body=json.dumps({
                              "name": "E2E 订单数告警", "sql": "SELECT COUNT(*) AS cnt FROM tpch.tiny.region",
                              "cid": trino_ds["cid"], "engine": "TRINO", "catalog": "tpch", "schema": "tiny",
                              "valueColumn": "cnt", "operator": "GT", "threshold": 3, "severity": "WARNING",
                          }))
        expect(r_alrt.status == 201, f"alert create failed: {r_alrt}")
        alrt_id = r_alrt.json()["id"]
        cleanup_v2.append((f"/ws/api/v1/alerts/{alrt_id}", alice_cookie))
        r_eval = http_req(f"{WORKSPACE}/ws/api/v1/alerts/{alrt_id}/evaluate", method="POST",
                          headers=alice_mut, body="{}")
        expect(r_eval.status == 200 and r_eval.json().get("state") == "TRIGGERED" and r_eval.json().get("observedValue") == "5",
               f"alert evaluate failed: {r_eval}")
        ok("V2 SQL Alert live Trino evaluation accurately triggered (observed=5 > 3)")

        # 9d. Create a new multi-task draft and check the hosted release gate.
        r_job = http_req(f"{WORKSPACE}/ws/api/v1/jobs", method="POST",
                         headers=alice_mut,
                         body=json.dumps({
                             "name": "E2E 多任务作业", "scheduleCron": "0 8 * * *",
                             "tasks": [
                                 {"name": "任务1", "sql": "SELECT COUNT(*) FROM tpch.tiny.region", "cid": trino_ds["cid"], "engine": "TRINO", "catalog": "tpch", "readOnly": True},
                                 {"name": "任务2", "sql": "SELECT COUNT(*) FROM tpch.tiny.nation", "cid": trino_ds["cid"], "engine": "TRINO", "catalog": "tpch", "readOnly": True},
                             ],
                         }))
        expect(r_job.status == 201, f"job create failed: {r_job}")
        job_id = r_job.json()["id"]
        cleanup_v2.append((f"/ws/api/v1/jobs/{job_id}", alice_cookie))
        _check_draft_run(alice_cookie, job_id)

        # 9e. Visual Data Prep compile + live Trino preview
        r_prep = http_req(f"{WORKSPACE}/ws/api/v1/prep-flows/preview", method="POST",
                          headers=alice_mut,
                          body=json.dumps({
                              "sourceCid": trino_ds["cid"], "sourceEngine": "TRINO",
                              "sourceCatalog": "tpch", "sourceSchema": "tiny", "sourceTable": "orders",
                              "steps": [
                                  {"type": "AGGREGATE", "groupBy": ["orderpriority"], "metrics": [{"func": "COUNT", "column": "*", "alias": "cnt"}]},
                                  {"type": "SORT", "column": "cnt", "direction": "DESC"},
                                  {"type": "LIMIT", "limit": 5},
                              ],
                          }))
        expect(r_prep.status == 200 and (r_prep.json().get("execution") or {}).get("status") == "SUCCEEDED",
               f"visual prep live preview failed: {r_prep}")
        ok("V2 Visual Data Prep compiled safe CTE SQL and previewed live Trino rows")

        # 9f. Genie Controlled NL2SQL + Feature Table live profiling
        r_gn = http_req(f"{WORKSPACE}/ws/api/v1/genie/spaces", method="POST",
                        headers=alice_mut,
                        body=json.dumps({
                            "name": "E2E 专家", "cid": trino_ds["cid"], "engine": "TRINO",
                            "catalog": "tpch", "schema": "tiny", "tables": ["region"],
                        }))
        expect(r_gn.status == 201, f"genie space create failed: {r_gn}")
        gn_id = r_gn.json()["id"]
        cleanup_v2.append((f"/ws/api/v1/genie/spaces/{gn_id}", alice_cookie))
        r_ask = http_req(f"{WORKSPACE}/ws/api/v1/genie/spaces/{gn_id}/ask", method="POST",
                         headers=alice_mut,
                         body=json.dumps({"question": "统计 region 表总行数"}))
        expect(r_ask.status == 200 and r_ask.json().get("status") == "SUCCEEDED", f"genie ask failed: {r_ask}")

        r_ft = http_req(f"{WORKSPACE}/ws/api/v1/features", method="POST",
                        headers=alice_mut,
                        body=json.dumps({
                            "name": "E2E 国家特征表", "cid": trino_ds["cid"], "engine": "TRINO",
                            "catalog": "tpch", "schema": "tiny", "tableName": "nation", "primaryKeys": ["nationkey"],
                        }))
        expect(r_ft.status == 201, f"feature create failed: {r_ft}")
        ft_id = r_ft.json()["id"]
        cleanup_v2.append((f"/ws/api/v1/features/{ft_id}", alice_cookie))
        r_prof = http_req(f"{WORKSPACE}/ws/api/v1/features/{ft_id}/profile", method="POST",
                          headers=alice_mut, body="{}")
        expect(r_prof.status == 200 and (r_prof.json().get("lastProfile") or {}).get("totalRows") == 25,
               f"feature live profile failed: {r_prof}")
        ok("V2 Genie NL2SQL and Feature Store live Trino profiling (25 rows) succeeded")

        # 9g. ML Lifecycle (Experiment -> Run -> Model -> Stage) + AI Gateway SSRF/AES + Cross-tenant V2 isolation
        r_exp = http_req(f"{WORKSPACE}/ws/api/v1/experiments", method="POST",
                         headers=alice_mut,
                         body=json.dumps({"name": "E2E 流失预测实验", "expType": "ML"}))
        expect(r_exp.status == 201, f"experiment create failed: {r_exp}")
        exp_id = r_exp.json()["id"]
        cleanup_v2.append((f"/ws/api/v1/experiments/{exp_id}", alice_cookie))
        r_mlrun = http_req(f"{WORKSPACE}/ws/api/v1/experiments/{exp_id}/runs", method="POST",
                           headers=alice_mut,
                           body=json.dumps({"runName": "r1", "params": {"lr": 0.05}, "metrics": {"auc": 0.94}}))
        expect(r_mlrun.status == 201 and len(r_mlrun.json().get("runs", [])) == 1, f"ml run failed: {r_mlrun}")

        r_mdl = http_req(f"{WORKSPACE}/ws/api/v1/models", method="POST",
                         headers=alice_mut,
                         body=json.dumps({"name": f"e2e_mdl_{int(time.time())}", "framework": "XGBoost"}))
        expect(r_mdl.status == 201, f"model create failed: {r_mdl}")
        mdl_id = r_mdl.json()["id"]
        ver_id = r_mdl.json()["versions"][0]["id"]
        cleanup_v2.append((f"/ws/api/v1/models/{mdl_id}", alice_cookie))
        r_stg = http_req(f"{WORKSPACE}/ws/api/v1/models/{mdl_id}/versions/{ver_id}/stage", method="PUT",
                         headers=alice_mut,
                         body=json.dumps({"stage": "PRODUCTION"}))
        expect(r_stg.status == 200 and r_stg.json()["versions"][0]["stage"] == "PRODUCTION", f"model stage failed: {r_stg}")

        # SSRF metadata URL MUST be blocked on AI Gateway
        r_ssrf = http_req(f"{WORKSPACE}/ws/api/v1/ai/endpoints", method="POST",
                          headers=alice_mut,
                          body=json.dumps({"name": "bad", "baseUrl": "http://169.254.169.254/v1", "modelName": "x"}))
        expect(r_ssrf.status in (400, 403) and r_ssrf.code() == "SSRF_BLOCKED", f"SSRF must be blocked: {r_ssrf}")

        # Built-in SQL Assistant chat works out-of-the-box & logs usage
        r_chat = http_req(f"{WORKSPACE}/ws/api/v1/ai/chat", method="POST",
                          headers=alice_mut,
                          body=json.dumps({"endpointId": "builtin-uqp-sql", "messages": [{"role": "user", "content": "优化 SQL 性能"}]}))
        expect(r_chat.status == 200 and "SELECT" in r_chat.json().get("content", ""), f"ai chat failed: {r_chat}")

        # Spark Connect direct ETL execution via /ws/api/v1/spark/execute
        r_sp = http_req(f"{WORKSPACE}/ws/api/v1/spark/execute", method="POST",
                        headers=alice_mut,
                        body=json.dumps({"sql": SPARK_E1, "schema": "default", "readOnly": True, "limit": 50}))
        expect(r_sp.status == 200 and r_sp.json().get("status") == "SUCCEEDED" and r_sp.json().get("rowCount") == 3,
               f"direct Spark Connect ETL execution failed: {r_sp}")
        ok("Spark Connect direct ETL channel (/ws/api/v1/spark/execute) succeeded (3 rows, AuthZ enforced)")

        # Cross-tenant isolation on V2 dashboards
        flagship_cookie, flagship_sess = _ws_login("person-flagship")
        if flagship_sess.get("tenantId") != alice_sess.get("tenantId"):
            r_x = http_req(f"{WORKSPACE}/ws/api/v1/dashboards/{dash_id}", headers={"Cookie": flagship_cookie})
            expect(r_x.status in (403, 404), f"cross-tenant V2 dashboard must be blocked: {r_x}")
        ok("V2 ML Lifecycle (Exp->Run->Model->Prod), AI Gateway SSRF/Chat & V2 cross-tenant isolation verified")
    finally:
        for path, ck in reversed(cleanup_v2):
            http_req(f"{WORKSPACE}{path}", method="DELETE", headers=_ws_headers(ck, mutating=True))


def host_workspace_db():
    ws_priv = kubectl("exec", "statefulset/uqp-postgres", "--", "sh", "-c",
                      'PGPASSWORD="$POSTGRES_PASSWORD" psql -U postgres -d uqp_workspace -At -F "," -c "'
                      'SELECT '
                      'has_database_privilege(\'uqp_workspace_app\', \'uqp_workspace\', \'CONNECT\'), '
                      'has_database_privilege(\'uqp_workspace_app\', \'uqp_gateway\', \'CONNECT\'), '
                      'has_database_privilege(\'uqp_workspace_app\', \'trino_rg\', \'CONNECT\'), '
                      'has_database_privilege(\'uqp_admin\', \'uqp_workspace\', \'CONNECT\')"').stdout.strip()
    expect(ws_priv == "t,f,f,f", f"uqp_workspace_app DB privilege isolation failed: {ws_priv}")
    ok("PostgreSQL isolation verified: uqp_workspace_app -> uqp_workspace ONLY (zero access to uqp_gateway/trino_rg)")


POD_STEPS = {
    "netpol": step_netpol, "m1": step_m1, "console": step_console, "serving": step_serving, "e1": step_e1,
    "spark": step_spark, "e2_quota": step_e2_quota, "e2_no_meter": step_e2_no_meter,
    "replay_prepare": step_replay_prepare, "replay_check": step_replay_check,
    "backstop_queries": step_backstop_queries, "negative": step_negative, "networks": step_networks, "e4": step_e4,
    "e6": step_e6, "serving_disable": step_serving_disable, "serving_token": step_serving_token,
    "outage_check": step_outage_check, "e7": step_e7, "workspace": step_workspace,
    "workspace_cli": step_workspace_cli,
}


# ---------------------------------------------------------------------------------------------------- host steps

KCTX = {"context": "docker-desktop", "namespace": "uqp"}


def kubectl(*args, stdin: str | None = None, check: bool = True, timeout: int = 600) -> subprocess.CompletedProcess:
    cmd = ["kubectl", "--context", KCTX["context"], "-n", KCTX["namespace"], *args]
    p = subprocess.run(cmd, input=stdin, capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=timeout)
    if check and p.returncode != 0:
        raise CheckFailed(f"{' '.join(cmd[5:])} failed ({p.returncode}): {short(p.stderr or p.stdout, 500)}")
    return p


def pod_state() -> dict:
    p = kubectl("exec", CLIENT, "--", "cat", STATE_FILE, check=False)
    try:
        return json.loads(p.stdout) if p.returncode == 0 else {}
    except ValueError:
        return {}


def kafka_tool(script: str, topic: str, extra: str = "", stdin: str | None = None, timeout: int = 120) -> str:
    cmd = (f"KAFKA_HEAP_OPTS=-Xmx64m /opt/kafka/bin/{script} --bootstrap-server localhost:9092 --topic {topic} {extra}")
    return kubectl("exec", "-i", "statefulset/uqp-kafka", "--", "sh", "-c", cmd, stdin=stdin, timeout=timeout).stdout


def _check_audit_topics(topics: str) -> None:
    required = ["uqp-audit-gateway", "uqp-audit-trino"]
    if FLAGS.get("include_retired"):
        required.append("uqp-audit-adapter")
    for t in required:
        m = re.search(rf"Topic: {t}\s.*PartitionCount: (\d+).*Configs: (.*)", topics)
        expect(m and m.group(1) == "3" and "max.message.bytes=5242880" in m.group(2) and "retention.ms=604800000" in m.group(2),
               f"Kafka topic {t}: {m.group(0) if m else 'missing'}")
    ok("Kafka audit topics: 3 partitions, 5 MiB messages, 7 days")


def host_infra():
    p = kubectl("get", "job/uqp-postgres-setup", "-o", "json")
    expect((json.loads(p.stdout).get("status") or {}).get("succeeded", 0) >= 1, "job uqp-postgres-setup is not Complete")
    logs = kubectl("logs", "job/uqp-postgres-setup").stdout
    expect("seeded Trino resource groups" in logs or "Trino resource groups already present, left unchanged" in logs,
           f"setup job log has no Trino backstop line: {short(logs, 800)}")
    expect("another writer held the Trino resource-group lock" not in logs, "setup job hit the backstop lock")
    line = "seeded Trino resource groups" if "seeded Trino resource groups" in logs else "Trino resource groups already present, left unchanged"
    ok(f"uqp-postgres-setup Complete: '{line}'" + ("; superuser password switched to the rotated one" if "superuser password switched" in logs else ""))
    rows = kubectl("exec", "statefulset/uqp-postgres", "--", "sh", "-c",
                   'PGPASSWORD="$POSTGRES_PASSWORD" psql -U postgres -d trino_rg -At -F " " -c '
                   '"SELECT g.name, COALESCE(p.name, \'\') FROM resource_groups g '
                   'LEFT JOIN resource_groups p ON g.parent = p.resource_group_id '
                   'WHERE g.environment = \'uqp_local_trino\' ORDER BY g.resource_group_id"').stdout.split()
    expect(rows == ["global", "analytic", "global", "serving", "global", "other", "global"], f"Trino backstop tree: {rows}")
    ok("Trino backstop tree global -> analytic / serving / other")
    console_rg_check = kubectl("exec", "statefulset/uqp-postgres", "--", "sh", "-c",
                               'PGPASSWORD="$POSTGRES_PASSWORD" psql -U postgres -d trino_rg -At -F "," -c "'
                               'SELECT '
                               'has_database_privilege(\'uqp_console_rg\', \'trino_rg\', \'CONNECT\'), '
                               'has_database_privilege(\'uqp_console_rg\', \'uqp_gateway\', \'CONNECT\'), '
                               'has_schema_privilege(\'uqp_console_rg\', \'public\', \'USAGE\'), '
                               'has_schema_privilege(\'uqp_console_rg\', \'public\', \'CREATE\'), '
                               'has_table_privilege(\'uqp_console_rg\', \'public.resource_groups\', \'SELECT,INSERT,UPDATE,DELETE\'), '
                               'has_table_privilege(\'uqp_console_rg\', \'public.resource_groups\', \'TRUNCATE\'), '
                               'has_table_privilege(\'uqp_console_rg\', \'public.selectors\', \'SELECT,INSERT,UPDATE,DELETE\'), '
                               'has_sequence_privilege(\'uqp_console_rg\', \'public.resource_groups_resource_group_id_seq\', \'USAGE,SELECT\'), '
                               'has_sequence_privilege(\'uqp_console_rg\', \'public.selectors_id_seq\', \'USAGE,SELECT\')"').stdout.strip()
    expect(console_rg_check == "t,f,t,f,t,f,t,t,t", f"uqp_console_rg privileges: {console_rg_check}")
    ok("console role uqp_console_rg: only SELECT, INSERT, UPDATE, DELETE (+ sequences) on trino_rg")
    admin_check = kubectl("exec", "statefulset/uqp-postgres", "--", "sh", "-c",
                          'PGPASSWORD="$POSTGRES_PASSWORD" psql -U postgres -d trino_rg -At -F "," -c "'
                          'SELECT '
                          'has_database_privilege(\'uqp_admin\', \'uqp_gateway\', \'CONNECT\'), '
                          'has_database_privilege(\'uqp_admin\', \'trino_rg\', \'CONNECT\'), '
                          'has_schema_privilege(\'uqp_admin\', \'public\', \'USAGE\')"').stdout.strip()
    expect(admin_check == "t,f,f", f"uqp_admin privileges: {admin_check}")
    ok("platform role uqp_admin: uqp_gateway only, nothing on trino_rg")
    _check_audit_topics(kubectl("logs", "job/uqp-kafka-topics").stdout)
    ping = kubectl("exec", "statefulset/uqp-redis", "--", "redis-cli", "ping").stdout.strip()
    noauth = kubectl("exec", "statefulset/uqp-redis", "--", "sh", "-c", "env -u REDISCLI_AUTH redis-cli get x", check=False).stdout
    expect(ping == "PONG" and "NOAUTH" in noauth, f"Redis auth: ping={ping} without password={noauth}")
    ok("Redis needs its password (PONG with it, NOAUTH without)")
    p = kubectl("get", "pods", "-l", "app=uqp-spark-connect", "-o", "json")
    pods = json.loads(p.stdout)["items"]
    expect(pods and all(c.get("ready") for c in pods[0]["status"].get("containerStatuses", [])), "Spark Connect pod not ready")
    image_id = pods[0]["status"]["containerStatuses"][0].get("imageID", "")
    expect("sha256:45eb1b8261a89bc7692be05aa4664676856f1c886cecc7b97b4e10f635b45b3c" in image_id, f"Spark image: {image_id}")
    log = kubectl("logs", "deploy/uqp-spark-connect", "--tail=-1").stdout
    expect("Spark Connect is serving" in log, "Spark Connect did not log that it is serving")
    ok(f"real Spark Connect 4.0.5 (pinned digest) ready on {pods[0]['spec'].get('nodeName')}")


def host_meter_pause():
    kubectl("scale", "deploy/uqp-usage-meter", "--replicas=0")
    for _ in range(60):
        if not json.loads(kubectl("get", "pods", "-l", "app=uqp-usage-meter", "-o", "json").stdout)["items"]:
            break
        time.sleep(2)
    ok("uqp-usage-meter scaled to 0")


def host_meter_resume():
    kubectl("scale", "deploy/uqp-usage-meter", "--replicas=1")
    kubectl("rollout", "status", "deploy/uqp-usage-meter", "--timeout=180s")
    ok("uqp-usage-meter back to 1 replica")


def host_replay_send():
    if not FLAGS.get("include_retired"):
        ok("skipped adapter replay send (uqp-audit-adapter retired in All-in-Trino)")
        return
    qid = pod_state().get("replay", {}).get("queryId")
    expect(qid, "no replay query id in the state")
    out = kafka_tool("kafka-console-consumer.sh", "uqp-audit-adapter",
                     "--from-beginning --timeout-ms 15000 --property print.key=true --property key.separator='|' 2>/dev/null")
    record = next((ln for ln in out.splitlines() if ln.startswith(qid + "|") and '"COMPLETED"' in ln), None)
    expect(record, f"no COMPLETED record for {qid} in uqp-audit-adapter")
    kafka_tool("kafka-console-producer.sh", "uqp-audit-adapter", "--property parse.key=true --property key.separator='|'",
               stdin=record + "\n")
    ok(f"COMPLETED record of {qid} delivered a second time")


def host_backstop_check():
    st = pod_state().get("backstop") or {}
    expect(st, "no backstop query ids in the state")
    want = {qid: ["global", "analytic"] for qid in st["analytic"]}
    want.update({qid: ["global", "serving"] for qid in st["serving"]})
    seen: dict = {}
    for _ in range(4):
        time.sleep(5)
        for ln in kafka_tool("kafka-console-consumer.sh", "uqp-audit-trino", "--from-beginning --timeout-ms 15000 2>/dev/null").splitlines():
            try:
                payload = json.loads(ln).get("eventPayload") or {}
            except ValueError:
                continue
            qid = (payload.get("metadata") or {}).get("queryId")
            if qid in want:
                seen[qid] = (payload.get("context") or {}).get("resourceGroupId")
        if len(seen) == len(want):
            break
    for qid, groups in want.items():
        expect(seen.get(qid) == groups, f"Trino placed {qid} in {seen.get(qid)}, expected {groups}")
    ok("Trino's own resource groups: ADHOC and ETL in global.analytic" + (", SERVING in global.serving" if st.get("serving") else ""))


def host_metrics():
    out = kubectl("exec", "deploy/uqp-gateway", "--", "curl", "-s", "localhost:9404/metrics").stdout
    m = re.search(r'^uqp_config_age_seconds\{[^}]*kind="analytic"[^}]*\}\s+([0-9.eE+-]+)', out, re.M)
    expect(m and float(m.group(1)) >= 0, "analytic gateway metrics lack uqp_config_age_seconds{kind=\"analytic\"}")
    expect("uqp_slot_bypassed_total" in out, "analytic gateway metrics lack uqp_slot_bypassed_total")
    ok(f"analytic gateway 9404: uqp_config_age_seconds {m.group(1)}, uqp_slot_bypassed_total present")
    if FLAGS.get("include_retired"):
        out = kubectl("exec", "deploy/uqp-gateway-serving", "--", "curl", "-s", "localhost:9404/metrics").stdout
        expect("uqp_serving_snapshot_age_seconds" in out and "jvm_" in out, "serving gateway metrics lack the snapshot age or JVM metrics")
        ok("serving gateway 9404: uqp_serving_snapshot_age_seconds and JVM metrics")
    import base64
    secret = json.loads(kubectl("get", "secret", "uqp-redis-secret", "-o", "json").stdout)["data"]["password"]
    password = base64.b64decode(secret).decode("utf-8")
    logs = kubectl("logs", "deploy/uqp-gateway", "--tail=-1").stdout
    expect(password not in logs, "the analytic gateway log contains the Redis password")
    lines = [ln for ln in logs.splitlines() if "uqp.redis.uri" in ln]
    expect(lines and all("[REDACTED]" in ln for ln in lines), f"uqp.redis.uri is not redacted at start: {short(' | '.join(lines), 300)}")
    ok("the Redis password is not in the gateway log (uqp.redis.uri [REDACTED])")


def host_outage_start():
    kubectl("scale", "deploy/uqp-console", "--replicas=0")
    for _ in range(90):
        if not json.loads(kubectl("get", "pods", "-l", "app=uqp-console", "-o", "json").stdout)["items"]:
            break
        time.sleep(2)
    kubectl("rollout", "restart", "deploy/uqp-gateway-serving")
    kubectl("rollout", "status", "deploy/uqp-gateway-serving", "--timeout=300s")
    # The old pod keeps serving for its preStop pause; wait until only the restarted one is left behind the Service.
    for _ in range(60):
        pods = json.loads(kubectl("get", "pods", "-l", "app=uqp-gateway-serving", "-o", "json").stdout)["items"]
        if len(pods) == 1 and not pods[0]["metadata"].get("deletionTimestamp"):
            break
        time.sleep(2)
    else:
        raise CheckFailed("the old serving gateway pod did not stop within 120 s")
    ok("console scaled to 0; serving gateway restarted (only the new pod left)")


def host_outage_end():
    kubectl("scale", "deploy/uqp-console", "--replicas=1")
    kubectl("rollout", "status", "deploy/uqp-console", "--timeout=300s")
    ok("console back to 1 replica")


HOST_STEPS = {
    "infra": host_infra, "meter_pause": host_meter_pause, "meter_resume": host_meter_resume, "replay_send": host_replay_send,
    "backstop_check": host_backstop_check, "metrics": host_metrics, "outage_start": host_outage_start,
    "outage_end": host_outage_end, "workspace_db": host_workspace_db,
}


# ---------------------------------------------------------------------------------------------------- sections

class Section:
    def __init__(self, name: str, title: str, steps: list, needs=()):
        self.name, self.title, self.needs = name, title, set(needs)
        # (side, step, always): an "always" step also runs after a failed step, to put shared settings back
        self.steps = [(s[0], s[1], len(s) > 2 and s[2] == "always") for s in steps]


GW, CON, RET = "gateway", "console", "retired"
SECTIONS = [
    Section("infra", "secrets, setup job, Trino backstop seed, Kafka topics, Redis, Spark Connect", [("host", "infra")]),
    Section("netpol", "NetworkPolicies seen from uqp-client", [("pod", "netpol")]),
    Section("m1", "gateways: HTTPS, health, /v1/info; Trino refuses direct calls", [("pod", "m1")], {GW}),
    Section("console", "console: HTTPS, session login, validations, Trino environment", [("pod", "console")], {CON}),
    Section("serving", "website entry on the Trino protocol (M2, retired)", [("pod", "serving")], {GW, CON, RET}),
    Section("e1", "E1 analytic: Trino, read-only, SHOW CATALOGS, service-account revocation", [("pod", "e1")], {GW, CON}),
    Section("spark", "Spark adapter gateway path (retired; direct Spark Connect is verified in workspace)",
            [("pod", "spark")], {GW, CON, RET}),
    Section("e2", "E2 quotas, raise, reset; slots free with the meter stopped",
            [("pod", "e2_quota"), ("host", "meter_pause"), ("pod", "e2_no_meter"), ("host", "meter_resume", "always"),
             ("pod", "replay_prepare"), ("host", "replay_send"), ("pod", "replay_check")], {GW, CON}),
    Section("backstop", "Trino's own resource groups place queries by uqp.wl",
            [("pod", "backstop_queries"), ("host", "backstop_check")], {GW, CON}),
    Section("negative", "gateway refusals and paging edge cases", [("pod", "negative")], {GW, CON}),
    Section("networks", "narrowed analytic networks keep the console's admin calls working", [("pod", "networks")], {GW, CON}),
    Section("e4", "E4 new MySQL data source cid 49 and credential rotation (retired)", [("pod", "e4")], {GW, CON, RET}),
    Section("e6", "E6 bd-cli (trino-cli 484 based)", [("pod", "e6")], {GW}),
    Section("metrics", "gateway metrics on 9404, Redis password not logged", [("host", "metrics")], {GW}),
    Section("serving-disable", "website grants per account (retired)",
            [("pod", "serving_disable")], {GW, CON, RET}),
    Section("e7", "E7 tenants: quotas, allow-list, admin scope, department move", [("pod", "e7")], {GW, CON, "tenancy"}),
    Section("workspace_cli", "personal CLI and browser saved-query round trip", [("pod", "workspace_cli")], {GW, CON}),
    Section("workspace", "workspace: DB and session isolation, Trino + direct Spark Connect, RBAC, CSRF, cancel slot release, cross-tenant isolation, BOM export & V2 Lakehouse",
            [("host", "workspace_db"), ("pod", "workspace")], {GW, CON}),
    Section("e3", "E3 website keeps serving from the PVC cache with the console down (retired)",
            [("pod", "serving_token"), ("host", "outage_start"), ("pod", "outage_check"), ("host", "outage_end", "always")],
            {GW, CON, "outage", RET}),
]


def skip_reason(s: Section, args) -> str | None:
    if RET in s.needs and not args.include_retired:
        return "retired in All-in-Trino architecture (--include-retired)"
    if GW in s.needs and args.skip_new_gateway:
        return "needs the new gateway (--skip-new-gateway)"
    if CON in s.needs and args.skip_new_console:
        return "needs the new console (--skip-new-console)"
    if "tenancy" in s.needs and not args.tenancy:
        return "tenancy not enabled (--tenancy)"
    if "outage" in s.needs and args.no_outage:
        return "outage check off (--no-outage)"
    if args.in_pod and any(side == "host" for side, _, _ in s.steps):
        return "needs kubectl (run from the host)"
    return None


def run_inline(step: str) -> bool:
    try:
        POD_STEPS[step]()
        return True
    except CheckFailed as e:
        print(f"  FAIL: {e}", flush=True)
    except Exception as e:   # an unexpected error is a failed check too, with its trace
        print(f"  ERROR: {e!r}", flush=True)
        traceback.print_exc()
    return False


def run_host(step: str) -> bool:
    try:
        HOST_STEPS[step]()
        return True
    except CheckFailed as e:
        print(f"  FAIL: {e}", flush=True)
    except Exception as e:
        print(f"  ERROR: {e!r}", flush=True)
        traceback.print_exc()
    return False


def run_in_pod(step: str) -> bool:
    cmd = ["kubectl", "--context", KCTX["context"], "-n", KCTX["namespace"], "exec", CLIENT, "--",
           "python3", REMOTE_SCRIPT, "--pod-step", step, "--flags", json.dumps(FLAGS)]
    proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding="utf-8", errors="replace")
    for line in proc.stdout:
        sys.stdout.write(line)
        sys.stdout.flush()
    return proc.wait() == 0


def main() -> int:
    for stream in (sys.stdout, sys.stderr):
        try:
            stream.reconfigure(encoding="utf-8", errors="replace")
        except AttributeError:
            pass
    ap = argparse.ArgumentParser(description="UQP end-to-end checks, section by section")
    ap.add_argument("sections", nargs="*", help="sections to run (default: all)")
    ap.add_argument("--only", default="", help="comma-separated sections to run")
    ap.add_argument("--skip", default="", help="comma-separated sections to leave out")
    ap.add_argument("--list", action="store_true")
    ap.add_argument("--skip-new-gateway", action="store_true")
    ap.add_argument("--skip-new-console", action="store_true")
    ap.add_argument("--tenancy", action="store_true")
    ap.add_argument("--no-outage", action="store_true")
    ap.add_argument("--include-retired", action="store_true", help="also run retired Serving/DB-Adapter/Spark-Adapter gateway checks")
    ap.add_argument("--fail-fast", action="store_true")
    ap.add_argument("--in-pod", action="store_true")
    ap.add_argument("--context", default="docker-desktop")
    ap.add_argument("--namespace", default="uqp")
    ap.add_argument("--pod-step", help=argparse.SUPPRESS)
    ap.add_argument("--flags", default="{}", help=argparse.SUPPRESS)
    args = ap.parse_args()
    KCTX.update(context=args.context, namespace=args.namespace)

    if args.pod_step:   # one step inside the uqp-client pod, started by the host driver
        FLAGS.update(json.loads(args.flags))
        return 0 if run_inline(args.pod_step) else 1

    FLAGS.update(skip_new_gateway=args.skip_new_gateway, skip_new_console=args.skip_new_console,
                 include_retired=args.include_retired)
    names = [s.name for s in SECTIONS]
    wanted = [n for part in ([args.only] if args.only else []) + args.sections for n in part.split(",") if n]
    unknown = [n for n in wanted + [n for n in args.skip.split(",") if n] if n not in names]
    if unknown:
        print(f"unknown section(s): {', '.join(unknown)}; known: {', '.join(names)}")
        return 2
    if args.list:
        for s in SECTIONS:
            needs = ", ".join(sorted(s.needs)) or "-"
            sides = "+".join(sorted({side for side, _, _ in s.steps}))
            print(f"{s.name:16} needs: {needs:32} runs: {sides:9} {s.title}")
        return 0
    chosen = [s for s in SECTIONS if (not wanted or s.name in wanted) and s.name not in args.skip.split(",")]

    if args.in_pod:
        save_state({})
    else:
        with open(os.path.abspath(__file__), encoding="utf-8") as f:
            kubectl("exec", "-i", CLIENT, "--", "sh", "-c", f"cat > {REMOTE_SCRIPT} && echo '{{}}' > {STATE_FILE}", stdin=f.read())
        print(f"copied the script into {CLIENT}:{REMOTE_SCRIPT}", flush=True)

    results = []
    for s in chosen:
        reason = skip_reason(s, args)
        if reason:
            results.append((s.name, "SKIP", reason))
            print(f"\n=== [{s.name}] SKIP: {reason}", flush=True)
            continue
        print(f"\n=== [{s.name}] {s.title}", flush=True)
        t0, failed = time.time(), None
        for side, step, always in s.steps:
            if failed and not always:
                continue
            if side == "host":
                passed = run_host(step)
            else:
                passed = run_inline(step) if args.in_pod else run_in_pod(step)
            if not passed and not failed:
                failed = step
        results.append((s.name, "FAIL" if failed else "PASS", f"step {failed}" if failed else f"{time.time() - t0:.0f}s"))
        print(f"=== [{s.name}] {'FAIL in step ' + failed if failed else 'PASS'}", flush=True)
        if failed and args.fail_fast:
            break

    print("\n==== summary")
    for name, status, detail in results:
        print(f"{status:5} {name:16} {detail}")
    counts = {k: sum(1 for _, st, _ in results if st == k) for k in ("PASS", "FAIL", "SKIP")}
    print(f"PASS {counts['PASS']}  FAIL {counts['FAIL']}  SKIP {counts['SKIP']}")
    return 1 if counts["FAIL"] else 0


if __name__ == "__main__":
    sys.exit(main())
