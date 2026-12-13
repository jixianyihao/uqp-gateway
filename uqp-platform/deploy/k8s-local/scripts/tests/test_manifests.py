"""Static checks of the local Kubernetes manifests and security invariants."""
import importlib.util
import json
import re
from pathlib import Path

import pytest
import yaml

K8S = Path(__file__).resolve().parents[2]
_spec = importlib.util.spec_from_file_location("init_certs_and_secrets", K8S / "scripts" / "init-certs-and-secrets.py")
secrets_script = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(secrets_script)


def load(name: str) -> list[dict]:
    return [d for d in yaml.safe_load_all((K8S / name).read_text(encoding="utf-8")) if d]


def one(name: str, kind: str, metadata_name: str) -> dict:
    found = [d for d in load(name) if d["kind"] == kind and d["metadata"]["name"] == metadata_name]
    assert len(found) == 1, (name, kind, metadata_name)
    return found[0]


def container(workload: dict) -> dict:
    return workload["spec"]["template"]["spec"]["containers"][0]


def env(c: dict) -> dict:
    return {e["name"]: e for e in c.get("env") or []}


def server_config(name: str, configmap: str) -> dict:
    return yaml.safe_load(one(name, "ConfigMap", configmap)["data"]["config.yaml"])


def volume_by_mount(workload: dict, path: str) -> dict:
    c = container(workload)
    mount = next(m for m in c["volumeMounts"] if m["mountPath"] == path)
    return next(v for v in workload["spec"]["template"]["spec"]["volumes"] if v["name"] == mount["name"])


def secret_ref(e: dict) -> tuple[str, str]:
    ref = e["valueFrom"]["secretKeyRef"]
    return ref["name"], ref["key"]


def test_no_manifest_uses_the_retired_internal_token():
    for f in [*K8S.glob("apps/*.yaml"), *K8S.glob("infra/*.yaml")]:
        assert "uqp-internal-api-token" not in f.read_text(encoding="utf-8"), f.name


def test_serving_gateway_uses_stateless_snapshot():
    cfg = server_config("apps/02-gateway-serving.yaml", "uqp-gateway-serving-config")["serverConfig"]
    assert cfg["http-server.process-forwarded"] == "false"
    assert "uqp.access.trusted-proxy-cidrs" not in cfg
    assert cfg["uqp.serving.snapshot-url"] == "https://uqp-console.uqp.svc.cluster.local:8443/internal/v1/serving/snapshot"
    assert cfg["uqp.serving.snapshot-cache-file"].startswith("/var/cache/uqp/")
    assert cfg["uqp.config.reload-interval"] == "30s"
    assert not any(k.startswith("uqp.parser") for k in cfg)
    assert "uqp.redis.uri" not in cfg
    assert "dataStore" not in server_config("apps/02-gateway-serving.yaml", "uqp-gateway-serving-config")
    gw = one("apps/02-gateway-serving.yaml", "Deployment", "uqp-gateway-serving")
    assert "UQP_REDIS_URI" not in env(container(gw)) and "UQP_REDIS_PASSWORD" not in env(container(gw))
    assert volume_by_mount(gw, "/var/cache/uqp")["persistentVolumeClaim"]["claimName"] == "uqp-gateway-serving-cache"
    one("apps/02-gateway-serving.yaml", "PersistentVolumeClaim", "uqp-gateway-serving-cache")
    token = volume_by_mount(gw, "/etc/uqp/internal-api")["secret"]
    assert token["secretName"] == "uqp-internal-tokens" and token["items"] == [{"key": "serving", "path": "token"}]
    assert cfg["uqp.serving.internal-token-file"] == "/etc/uqp/internal-api/token"
    assert volume_by_mount(gw, "/etc/uqp/ca")["configMap"]["name"] == "uqp-ca-bundle"


def test_serving_seed_has_the_snapshot_shape():
    seed = json.loads(one("apps/02-gateway-serving.yaml", "ConfigMap", "uqp-gateway-serving-seed")["data"]["serving-snapshot.json"])
    assert set(seed) >= {"version", "allowedNetworks", "serviceAccounts", "revokedJtis", "adapterGroups",
                         "trinoBackends", "datasources", "servingGrants", "guardRules"}
    assert all(a == {"status": "ACTIVE", "workload": "SERVING"} for a in seed["serviceAccounts"].values())
    assert set(seed["servingGrants"]) <= set(seed["serviceAccounts"])
    for cids in seed["servingGrants"].values():
        assert set(cids) <= set(seed["datasources"])
    for d in seed["datasources"].values():
        assert d["adapterGroup"] in seed["adapterGroups"] or d["trinoCluster"] in seed["trinoBackends"]


def test_db_adapters_fetch_credentials_over_https_with_the_adapter_token_only():
    for name in ("uqp-db-adapter-serving", "uqp-db-adapter-analytic"):
        a = one("apps/04-db-adapters.yaml", "Deployment", name)
        e = env(container(a))
        assert e["UQP_CONSOLE_URL"]["value"] == "https://uqp-console.uqp.svc.cluster.local:8443"
        token = volume_by_mount(a, "/etc/uqp/internal-api")["secret"]
        assert token["secretName"] == "uqp-internal-tokens" and token["items"] == [{"key": "adapter", "path": "token"}]
        assert volume_by_mount(a, "/etc/uqp/ca")["configMap"]["name"] == "uqp-ca-bundle"
    serving = container(one("apps/04-db-adapters.yaml", "Deployment", "uqp-db-adapter-serving"))
    limit = serving["resources"]["limits"]["memory"]
    assert env(serving)["UQP_MAX_CONCURRENCY"]["value"] == "12" or limit in ("768Mi", "1Gi")


def test_redis_requires_a_password_and_never_evicts():
    c = container(one("infra/02-redis.yaml", "StatefulSet", "uqp-redis"))
    args = " ".join(c["args"])
    assert "--maxmemory-policy noeviction" in args and "--requirepass $(REDIS_PASSWORD)" in args
    assert secret_ref(env(c)["REDIS_PASSWORD"]) == ("uqp-redis-secret", "password")
    assert secret_ref(env(c)["REDISCLI_AUTH"]) == ("uqp-redis-secret", "password")  # probes authenticate


def test_only_analytic_gateway_and_meter_receive_the_redis_uri():
    consumers = [
        ("01-gateway-analytic", "uqp-gateway"), ("07-usage-meter", "uqp-usage-meter"),
    ]
    non_consumers = [
        ("02-gateway-serving", "uqp-gateway-serving"),
        ("04-db-adapters", "uqp-db-adapter-serving"), ("04-db-adapters", "uqp-db-adapter-analytic"),
        ("05-spark-adapter", "uqp-spark-adapter"),
    ]
    for manifest, name in consumers:
        values = env(container(one(f"apps/{manifest}.yaml", "Deployment", name)))
        assert secret_ref(values["UQP_REDIS_PASSWORD"]) == ("uqp-redis-secret", "password")
        assert list(values).index("UQP_REDIS_PASSWORD") < list(values).index("UQP_REDIS_URI")
        assert values["UQP_REDIS_URI"]["value"] == "redis://default:$(UQP_REDIS_PASSWORD)@uqp-redis.uqp.svc.cluster.local:6379/0"
    for manifest, name in non_consumers:
        values = env(container(one(f"apps/{manifest}.yaml", "Deployment", name)))
        assert "UQP_REDIS_PASSWORD" not in values and "UQP_REDIS_URI" not in values
    assert server_config("apps/01-gateway-analytic.yaml", "uqp-gateway-analytic-config")["serverConfig"]["uqp.redis.uri"] == "${ENV:UQP_REDIS_URI}"
    assert "uqp.redis.uri" not in server_config("apps/02-gateway-serving.yaml", "uqp-gateway-serving-config")["serverConfig"]


def test_adapters_roll_with_surge_and_pre_drain_grace():
    for manifest, name in (
        ("04-db-adapters", "uqp-db-adapter-serving"),
        ("04-db-adapters", "uqp-db-adapter-analytic"),
        ("05-spark-adapter", "uqp-spark-adapter"),
    ):
        d = one(f"apps/{manifest}.yaml", "Deployment", name)
        assert d["spec"]["strategy"]["rollingUpdate"] == {"maxSurge": 1, "maxUnavailable": 0}
        values = env(container(d))
        grace = int(values["UQP_PRE_DRAIN_GRACE_SEC"]["value"])
        drain = int(values["UQP_DRAIN_TIMEOUT_SEC"]["value"])
        assert grace == 10
        assert d["spec"]["template"]["spec"]["terminationGracePeriodSeconds"] > grace + drain


def test_analytic_config_db_timeouts():
    ds = server_config("apps/01-gateway-analytic.yaml", "uqp-gateway-analytic-config")["dataStore"]
    assert ds["driver"] == "org.postgresql.Driver"
    url = ds["jdbcUrl"]
    assert url.startswith("jdbc:postgresql://uqp-postgres.uqp.svc.cluster.local:5432/uqp_gateway?")
    assert "connectTimeout=1" in url and "socketTimeout=3" in url


def test_analytic_query_history_keeps_8_hours():
    # HLD 4.4; upstream's default 4 h would delete rows before the console's 7 h 50 min cleanup sees them
    assert server_config("apps/01-gateway-analytic.yaml", "uqp-gateway-analytic-config")["dataStore"]["queryHistoryHoursRetention"] == 8


def _bytes(size: str) -> int:
    m = re.fullmatch(r"(\d+)(B|kB|MB|GB)", size)
    assert m, size
    return int(m.group(1)) * {"B": 1, "kB": 1 << 10, "MB": 1 << 20, "GB": 1 << 30}[m.group(2)]


@pytest.mark.parametrize("name,configmap", [
    ("apps/01-gateway-analytic.yaml", "uqp-gateway-analytic-config"),
    ("apps/02-gateway-serving.yaml", "uqp-gateway-serving-config"),
])
def test_gateway_proxy_client_limits(name, configmap):
    cfg = server_config(name, configmap)
    server = cfg["serverConfig"]
    # Airlift's default of 20 connections per backend would queue pages once 20 queries stream at a time
    assert int(server["proxy.http-client.max-connections-per-server"]) >= 64
    # A page larger than the client's cap but below responseSize would end as a cut-off 200
    assert _bytes(server["proxy.http-client.max-response-content-length"]) == _bytes(cfg["proxyResponseConfiguration"]["responseSize"])


@pytest.mark.parametrize("name,deployment,service", [
    ("apps/01-gateway-analytic.yaml", "uqp-gateway", "uqp-gateway"),
    ("apps/02-gateway-serving.yaml", "uqp-gateway-serving", "uqp-gateway-serving"),
])
def test_gateways_expose_jmx_metrics_on_9404(name, deployment, service):
    d = one(name, "Deployment", deployment)
    assert 9404 in [p["containerPort"] for p in container(d)["ports"]]
    assert d["spec"]["template"]["metadata"]["annotations"]["prometheus.io/port"] == "9404"
    assert 9404 in [p["port"] for p in one(name, "Service", service)["spec"]["ports"]]
    dockerfile = (K8S / "docker" / "Dockerfile.gateway").read_text(encoding="utf-8")
    assert re.search(r"-javaagent:\S+jmx_prometheus_javaagent\.jar=9404:", dockerfile)
    assert re.search(r"ADD --checksum=sha256:[0-9a-f]{64}", dockerfile)


@pytest.mark.parametrize("dockerfile", ["Dockerfile.meter", "Dockerfile.adapter", "Dockerfile.gateway"])
def test_kafka_clients_may_load_native_libraries(dockerfile):
    # zstd-jni (Kafka compression) and brotli4j (the gateway's HTTP compression) call System.load: JDK 25 only warns,
    # later JDKs refuse without the flag
    text = (K8S / "docker" / dockerfile).read_text(encoding="utf-8")
    entrypoint = re.search(r"^ENTRYPOINT (.*?\])\s*$", text.replace("\\\n", " "), re.M | re.S).group(1)
    assert "--enable-native-access=ALL-UNNAMED" in json.loads(entrypoint)


@pytest.mark.parametrize("name,deployment", [
    ("apps/01-gateway-analytic.yaml", "uqp-gateway"),
    ("apps/02-gateway-serving.yaml", "uqp-gateway-serving"),
])
def test_gateways_roll_without_refusing_connections(name, deployment):
    # LLD 8.1: the new pod is ready before an old one stops, and a stopping pod keeps serving while the Service stops
    # routing to it (the gateway refuses connections as soon as it is told to stop)
    d = one(name, "Deployment", deployment)
    assert d["spec"]["strategy"]["rollingUpdate"]["maxUnavailable"] == 0
    assert container(d)["lifecycle"]["preStop"] == {"sleep": {"seconds": 25}}
    assert d["spec"]["template"]["spec"]["terminationGracePeriodSeconds"] == 45


def test_all_app_deployments_harden_service_account_and_secret_modes():
    deployments = [d for f in sorted(K8S.glob("apps/*.yaml")) for d in load(f"apps/{f.name}") if d["kind"] == "Deployment"]
    assert len(deployments) == 10
    for d in deployments:
        name = d["metadata"]["name"]
        pod = d["spec"]["template"]["spec"]
        assert pod.get("automountServiceAccountToken") is False, name
        secret_vols = [v for v in pod.get("volumes") or [] if "secret" in v]
        if secret_vols:
            assert pod["securityContext"].get("fsGroup") == 10001, name
        for v in secret_vols:
            assert v["secret"].get("defaultMode") == 0o440, (name, v["name"])


def test_parser_requests_equal_limits_and_one_worker_per_cpu():
    c = container(one("apps/06-sql-parser.yaml", "Deployment", "uqp-sql-parser"))
    assert c["resources"]["requests"] == c["resources"]["limits"]
    cpu = c["resources"]["limits"]["cpu"]
    assert str(cpu).isdigit() and env(c)["WEB_CONCURRENCY"]["value"] == str(cpu)


def test_meter_health_probes():
    meter = container(one("apps/07-usage-meter.yaml", "Deployment", "uqp-usage-meter"))
    probe = meter["livenessProbe"]
    assert probe["httpGet"] == {"path": "/livez", "port": 8081}
    assert probe["timeoutSeconds"] == 3 and probe["failureThreshold"] == 3
    assert meter["readinessProbe"]["httpGet"] == {"path": "/readyz", "port": 8081}


def test_kafka_audit_topics_are_explicit():
    kafka = env(container(one("infra/03-kafka.yaml", "StatefulSet", "uqp-kafka")))
    assert kafka["KAFKA_AUTO_CREATE_TOPICS_ENABLE"]["value"] == "false"
    script = one("infra/09-kafka-topics.yaml", "ConfigMap", "uqp-kafka-topics")["data"]["topics.sh"]
    for topic in ("uqp-audit-gateway", "uqp-audit-adapter", "uqp-audit-trino"):
        assert topic in script
    size = int(re.search(r"max\.message\.bytes=(\d+)", script).group(1))
    assert size >= 5 * 1024 * 1024


def test_setup_job_can_take_over_a_rotated_root_password():
    job = container(one("infra/08-postgres-setup.yaml", "Job", "uqp-postgres-setup"))
    ref = env(job)["POSTGRES_PREVIOUS_SUPERUSER_PASSWORD"]["valueFrom"]["secretKeyRef"]
    assert ref == {"name": "uqp-postgres-secret", "key": "previous-superuser-password", "optional": True}
    script = one("infra/08-postgres-setup.yaml", "ConfigMap", "uqp-postgres-setup")["data"]["setup.sh"]
    assert "ALTER ROLE postgres WITH PASSWORD '${POSTGRES_SUPERUSER_PASSWORD}';" in script


# name, memory, max queued, max running, policy, weight ('' for the root), environment
SEED_GROUP = re.compile(r"VALUES \('(\w+)', '([^']+)', (\d+), (\d+), '(\w+)'(?:, (\d+), v_global)?, '(\w+)'\)")
# group variable, priority, client tags
SEED_SELECTOR = re.compile(r"\(v_(\w+),\s*(\d+),\s*('[^']*'|NULL)\)")


def test_trino_runs_g1_under_its_cpu_limit():
    # With a 1-CPU limit the JVM would pick the serial collector; Trino warns and recommends G1
    jvm = one("infra/04-trino.yaml", "ConfigMap", "uqp-trino-config")["data"]["jvm.config"].split()
    assert "-XX:+UseG1GC" in jvm
    assert "-Xmx1g" in jvm
    # -Xmx and MaxRAMPercentage conflict; HeapDumpOnOutOfMemoryError fails on readOnlyRootFilesystem
    assert not any(flag.startswith("-XX:MaxRAMPercentage") for flag in jvm)
    assert "-XX:G1HeapRegionSize=32M" not in jvm
    assert "-XX:+HeapDumpOnOutOfMemoryError" not in jvm


def test_jvm_dockerfiles_allow_java_tool_options_overrides():
    for dockerfile in ("Dockerfile.gateway", "Dockerfile.adapter", "Dockerfile.console", "Dockerfile.workspace", "Dockerfile.meter"):
        text = (K8S / "docker" / dockerfile).read_text(encoding="utf-8")
        entrypoint = re.search(r"^ENTRYPOINT (.*?\])\s*$", text.replace("\\\n", " "), re.M | re.S).group(1)
        args = json.loads(entrypoint)
        assert not any(arg.startswith("-XX:MaxRAMPercentage") for arg in args), dockerfile
        assert "-XX:+UseG1GC" in args, dockerfile
        assert "-XX:+ExplicitGCInvokesConcurrent" in args, dockerfile
        assert "-XX:+ExitOnOutOfMemoryError" in args, dockerfile
        assert re.search(r'^ENV JAVA_TOOL_OPTIONS=".*-XX:MaxRAMPercentage=', text, re.M), dockerfile


def test_trino_backstop_seed_is_global_analytic_serving_other():
    sql = one("infra/08-postgres-setup.yaml", "ConfigMap", "uqp-postgres-setup")["data"]["trino-resource-groups.sql"]
    node = one("infra/04-trino.yaml", "ConfigMap", "uqp-trino-config")["data"]["node.properties"]
    environment = re.search(r"^node\.environment=(\S+)$", node, re.M).group(1)
    groups = {g[0]: g for g in SEED_GROUP.findall(sql)}
    assert list(groups) == ["global", "analytic", "serving", "other"]
    assert {g[6] for g in groups.values()} == {environment}
    assert groups["global"][4:6] == ("weighted", "")
    for name in ("analytic", "serving", "other"):
        assert groups[name][4] == "fair" and int(groups[name][5]) > 0
    for g in groups.values():
        assert re.fullmatch(r"\d+(MB|GB)", g[1]), g  # absolute: Trino does not apply a changed percentage
        assert 0 < int(g[3]) <= int(groups["global"][3])
    selectors = {tags: (grp, int(priority)) for grp, priority, tags in SEED_SELECTOR.findall(sql)}
    assert {tags: grp for tags, (grp, _) in selectors.items()} == {
        "'[\"uqp.wl=ETL\"]'": "analytic", "'[\"uqp.wl=ADHOC\"]'": "analytic", "'[\"uqp.wl=AGENT\"]'": "analytic",
        "'[\"uqp.wl=SERVING\"]'": "serving", "NULL": "other"}
    assert selectors["NULL"][1] < min(p for tags, (_, p) in selectors.items() if tags != "NULL")
    # Only into a cluster without groups, written the way the console's writer writes: PostgreSQL advisory lock,
    # bounded 60s lock_timeout, and a FOR UPDATE read inside the DO transaction block.
    assert "SET LOCAL lock_timeout = '60s';" in sql
    assert "PERFORM pg_advisory_xact_lock(hashtext('uqp-trino-backstop'));" in sql
    assert f"PERFORM 1 FROM resource_groups WHERE environment = '{environment}' FOR UPDATE;" in sql
    assert "WHEN lock_not_available THEN" in sql
    setup = one("infra/08-postgres-setup.yaml", "ConfigMap", "uqp-postgres-setup")["data"]["setup.sh"]
    assert 'result=$(psql_run -d trino_rg < /setup/trino-resource-groups.sql)' in setup  # a SQL error fails the job


def test_console_has_its_own_account_on_trino_rg():
    rg = secrets_script.CONSOLE_TRINO_RG
    user = rg["user"].decode("ascii")
    assert rg["url"].decode("ascii").startswith("jdbc:postgresql://uqp-postgres.uqp.svc.cluster.local:5432/trino_rg?")
    job = container(one("infra/08-postgres-setup.yaml", "Job", "uqp-postgres-setup"))
    assert secret_ref(env(job)["CONSOLE_RG_PASSWORD"]) == ("uqp-console-trino-rg", "password")
    script = one("infra/08-postgres-setup.yaml", "ConfigMap", "uqp-postgres-setup")["data"]["setup.sh"]
    assert f"ALTER ROLE {user} WITH LOGIN PASSWORD '${{CONSOLE_RG_PASSWORD}}';" in script
    # Rows + sequences only, in Trino's resource-group database only: Trino creates and migrates the tables.
    assert f"GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO {user};" in script
    assert f"GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO {user};" in script
    # The platform role (gateway and console config database) gets nothing on trino_rg.
    assert "GRANT ALL PRIVILEGES ON DATABASE uqp_gateway TO uqp_admin;" in script
    assert "REVOKE ALL ON DATABASE trino_rg FROM uqp_admin;" in script


def test_workspace_isolates_db_secrets_and_internal_token_scope():
    ws = one("apps/09-workspace.yaml", "Deployment", "uqp-workspace")
    c = container(ws)
    e = env(c)
    assert e["UQP_WORKSPACE_DB_URL"]["value"].endswith("/uqp_workspace?sslmode=disable")
    assert secret_ref(e["UQP_WORKSPACE_DB_USER"]) == ("uqp-workspace-db-secret", "user")
    assert secret_ref(e["UQP_WORKSPACE_DB_PASSWORD"]) == ("uqp-workspace-db-secret", "password")
    secret_vols = {v["secret"]["secretName"] for v in ws["spec"]["template"]["spec"]["volumes"] if "secret" in v}
    assert "uqp-console-master-key" not in secret_vols
    assert "uqp-console-sign-private" not in secret_vols
    assert "uqp-postgres-secret" not in secret_vols
    assert "uqp-console-trino-rg" not in secret_vols
    token_mount = next(m for m in c["volumeMounts"] if m["name"] == "internal-tokens")
    assert token_mount["subPath"] == "workspace"
