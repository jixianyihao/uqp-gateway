"""Static checks of the local Kubernetes manifests and security invariants (All-in-Trino + Lakehouse Workbench)."""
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


def secret_ref(e: dict) -> tuple[str, str]:
    ref = e["valueFrom"]["secretKeyRef"]
    return ref["name"], ref["key"]


def test_no_manifest_uses_the_retired_internal_token():
    for f in [*K8S.glob("apps/*.yaml"), *K8S.glob("infra/*.yaml")]:
        assert "uqp-internal-api-token" not in f.read_text(encoding="utf-8"), f.name


def test_retired_serving_adapter_and_parser_manifests_are_absent():
    apps = {p.name for p in K8S.glob("apps/*.yaml")}
    for retired in ("02-gateway-serving.yaml", "04-db-adapters.yaml", "05-spark-adapter.yaml", "06-sql-parser.yaml"):
        assert retired not in apps


def test_redis_requires_a_password_and_never_evicts():
    c = container(one("infra/02-redis.yaml", "StatefulSet", "uqp-redis"))
    args = " ".join(c["args"])
    assert "--maxmemory-policy noeviction" in args and "--requirepass $(REDIS_PASSWORD)" in args
    assert secret_ref(env(c)["REDIS_PASSWORD"]) == ("uqp-redis-secret", "password")
    assert secret_ref(env(c)["REDISCLI_AUTH"]) == ("uqp-redis-secret", "password")  # probes authenticate


def test_only_analytic_gateway_meter_and_workspace_receive_the_redis_uri():
    db0_consumers = [
        ("01-gateway-analytic", "uqp-gateway"), ("07-usage-meter", "uqp-usage-meter"),
    ]
    for manifest, name in db0_consumers:
        values = env(container(one(f"apps/{manifest}.yaml", "Deployment", name)))
        assert secret_ref(values["UQP_REDIS_PASSWORD"]) == ("uqp-redis-secret", "password")
        assert list(values).index("UQP_REDIS_PASSWORD") < list(values).index("UQP_REDIS_URI")
        assert values["UQP_REDIS_URI"]["value"] == "redis://default:$(UQP_REDIS_PASSWORD)@uqp-redis.uqp.svc.cluster.local:6379/0"
    ws_env = env(container(one("apps/09-workspace.yaml", "Deployment", "uqp-workspace")))
    assert ws_env["UQP_REDIS_URI"]["value"] == "redis://default:$(UQP_REDIS_PASSWORD)@uqp-redis.uqp.svc.cluster.local:6379/1"
    for manifest, name in (("03-console", "uqp-console"), ("08-client", "uqp-client")):
        values = env(container(one(f"apps/{manifest}.yaml", "Deployment", name)))
        assert "UQP_REDIS_PASSWORD" not in values and "UQP_REDIS_URI" not in values
    assert server_config("apps/01-gateway-analytic.yaml", "uqp-gateway-analytic-config")["serverConfig"]["uqp.redis.uri"] == "${ENV:UQP_REDIS_URI}"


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


def test_gateway_proxy_client_limits():
    cfg = server_config("apps/01-gateway-analytic.yaml", "uqp-gateway-analytic-config")
    server = cfg["serverConfig"]
    # Airlift's default of 20 connections per backend would queue pages once 20 queries stream at a time
    assert int(server["proxy.http-client.max-connections-per-server"]) >= 64
    # A page larger than the client's cap but below responseSize would end as a cut-off 200
    assert _bytes(server["proxy.http-client.max-response-content-length"]) == _bytes(cfg["proxyResponseConfiguration"]["responseSize"])


def test_gateway_exposes_jmx_metrics_on_9404():
    d = one("apps/01-gateway-analytic.yaml", "Deployment", "uqp-gateway")
    assert 9404 in [p["containerPort"] for p in container(d)["ports"]]
    assert d["spec"]["template"]["metadata"]["annotations"]["prometheus.io/port"] == "9404"
    assert 9404 in [p["port"] for p in one("apps/01-gateway-analytic.yaml", "Service", "uqp-gateway")["spec"]["ports"]]
    dockerfile = (K8S / "docker" / "Dockerfile.gateway").read_text(encoding="utf-8")
    assert re.search(r"-javaagent:\S+jmx_prometheus_javaagent\.jar=9404:", dockerfile)
    assert re.search(r"ADD --checksum=sha256:[0-9a-f]{64}", dockerfile)


@pytest.mark.parametrize("dockerfile", ["Dockerfile.meter", "Dockerfile.gateway"])
def test_kafka_clients_may_load_native_libraries(dockerfile):
    text = (K8S / "docker" / dockerfile).read_text(encoding="utf-8")
    entrypoint = re.search(r"^ENTRYPOINT (.*?\])\s*$", text.replace("\\\n", " "), re.M | re.S).group(1)
    assert "--enable-native-access=ALL-UNNAMED" in json.loads(entrypoint)


def test_gateway_rolls_without_refusing_connections():
    d = one("apps/01-gateway-analytic.yaml", "Deployment", "uqp-gateway")
    assert d["spec"]["strategy"]["rollingUpdate"]["maxUnavailable"] == 0
    assert container(d)["lifecycle"]["preStop"] == {"sleep": {"seconds": 25}}
    assert d["spec"]["template"]["spec"]["terminationGracePeriodSeconds"] == 45


def test_all_app_deployments_harden_service_account_and_secret_modes():
    deployments = [d for f in sorted(K8S.glob("apps/*.yaml")) for d in load(f"apps/{f.name}") if d["kind"] == "Deployment"]
    assert len(deployments) == 5
    for d in deployments:
        name = d["metadata"]["name"]
        pod = d["spec"]["template"]["spec"]
        assert pod.get("automountServiceAccountToken") is False, name
        secret_vols = [v for v in pod.get("volumes") or [] if "secret" in v]
        if secret_vols:
            assert pod["securityContext"].get("fsGroup") == 10001, name
        for v in secret_vols:
            assert v["secret"].get("defaultMode") == 0o440, (name, v["name"])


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
    for topic in ("uqp-audit-gateway", "uqp-audit-trino"):
        assert topic in script
    size = int(re.search(r"max\.message\.bytes=(\d+)", script).group(1))
    assert size >= 5 * 1024 * 1024


def test_setup_job_can_take_over_a_rotated_root_password():
    job = container(one("infra/08-postgres-setup.yaml", "Job", "uqp-postgres-setup"))
    ref = env(job)["POSTGRES_PREVIOUS_SUPERUSER_PASSWORD"]["valueFrom"]["secretKeyRef"]
    assert ref == {"name": "uqp-postgres-secret", "key": "previous-superuser-password", "optional": True}
    script = one("infra/08-postgres-setup.yaml", "ConfigMap", "uqp-postgres-setup")["data"]["setup.sh"]
    assert "ALTER ROLE postgres WITH PASSWORD '${POSTGRES_SUPERUSER_PASSWORD}';" in script


def test_platform_postgres_setup_leaves_legacy_airflow_database_and_role_untouched():
    path = "infra/08-postgres-setup.yaml"
    # No credentials in the Job, no creation, ownership, grants or cleanup in its SQL.
    assert "airflow" not in json.dumps(load(path)).lower()
    script = one(path, "ConfigMap", "uqp-postgres-setup")["data"]["setup.sh"]
    assert not re.search(r"\bDROP\s+(ROLE|DATABASE)\b", script, re.I)
    for name in ("uqp_gateway", "trino_rg", "uqp_workspace"):
        assert f"REVOKE ALL ON DATABASE {name} FROM PUBLIC;" in script


# name, memory, max queued, max running, policy, weight ('' for the root), environment
SEED_GROUP = re.compile(r"VALUES \('(\w+)', '([^']+)', (\d+), (\d+), '(\w+)'(?:, (\d+), v_global)?, '(\w+)'\)")
# group variable, priority, client tags
SEED_SELECTOR = re.compile(r"\(v_(\w+),\s*(\d+),\s*('[^']*'|NULL)\)")


def test_trino_runs_g1_under_its_cpu_limit():
    jvm = one("infra/04-trino.yaml", "ConfigMap", "uqp-trino-config")["data"]["jvm.config"].split()
    assert "-XX:+UseG1GC" in jvm
    assert "-Xmx1g" in jvm
    assert not any(flag.startswith("-XX:MaxRAMPercentage") for flag in jvm)
    assert "-XX:G1HeapRegionSize=32M" not in jvm
    assert "-XX:+HeapDumpOnOutOfMemoryError" not in jvm


def test_jvm_dockerfiles_allow_java_tool_options_overrides():
    for dockerfile in ("Dockerfile.gateway", "Dockerfile.console", "Dockerfile.workspace", "Dockerfile.meter"):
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
        assert re.fullmatch(r"\d+(MB|GB)", g[1]), g
        assert 0 < int(g[3]) <= int(groups["global"][3])
    selectors = {tags: (grp, int(priority)) for grp, priority, tags in SEED_SELECTOR.findall(sql)}
    assert {tags: grp for tags, (grp, _) in selectors.items()} == {
        "'[\"uqp.wl=ETL\"]'": "analytic", "'[\"uqp.wl=ADHOC\"]'": "analytic", "'[\"uqp.wl=AGENT\"]'": "analytic",
        "'[\"uqp.wl=SERVING\"]'": "serving", "NULL": "other"}
    assert selectors["NULL"][1] < min(p for tags, (_, p) in selectors.items() if tags != "NULL")
    assert "SET LOCAL lock_timeout = '60s';" in sql
    assert "PERFORM pg_advisory_xact_lock(hashtext('uqp-trino-backstop'));" in sql
    assert f"PERFORM 1 FROM resource_groups WHERE environment = '{environment}' FOR UPDATE;" in sql
    assert "WHEN lock_not_available THEN" in sql
    setup = one("infra/08-postgres-setup.yaml", "ConfigMap", "uqp-postgres-setup")["data"]["setup.sh"]
    assert 'result=$(psql_run -d trino_rg < /setup/trino-resource-groups.sql)' in setup


def test_console_has_its_own_account_on_trino_rg():
    rg = secrets_script.CONSOLE_TRINO_RG
    user = rg["user"].decode("ascii")
    assert rg["url"].decode("ascii").startswith("jdbc:postgresql://uqp-postgres.uqp.svc.cluster.local:5432/trino_rg?")
    job = container(one("infra/08-postgres-setup.yaml", "Job", "uqp-postgres-setup"))
    assert secret_ref(env(job)["CONSOLE_RG_PASSWORD"]) == ("uqp-console-trino-rg", "password")
    script = one("infra/08-postgres-setup.yaml", "ConfigMap", "uqp-postgres-setup")["data"]["setup.sh"]
    assert f"ALTER ROLE {user} WITH LOGIN PASSWORD '${{CONSOLE_RG_PASSWORD}}';" in script
    assert f"GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO {user};" in script
    assert f"GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO {user};" in script
    assert "GRANT ALL PRIVILEGES ON DATABASE uqp_gateway TO uqp_admin;" in script
    assert "REVOKE ALL ON DATABASE trino_rg FROM uqp_admin, uqp_workspace_app;" in script


def test_workspace_isolates_db_secrets_and_internal_token_scope():
    ws = one("apps/09-workspace.yaml", "Deployment", "uqp-workspace")
    c = container(ws)
    e = env(c)
    assert e["UQP_WORKSPACE_DB_URL"]["value"].endswith("/uqp_workspace?sslmode=disable")
    assert e["UQP_CONSOLE_PROXY_ENABLED"]["value"] == "false"
    assert secret_ref(e["UQP_WORKSPACE_DB_USER"]) == ("uqp-workspace-db-secret", "user")
    assert secret_ref(e["UQP_WORKSPACE_DB_PASSWORD"]) == ("uqp-workspace-db-secret", "password")
    assert ".uqp.svc.cluster.local" not in e["UQP_OUTBOUND_ALLOWLIST"]["value"].split(",")
    secret_vols = {v["secret"]["secretName"] for v in ws["spec"]["template"]["spec"]["volumes"] if "secret" in v}
    assert "uqp-console-master-key" not in secret_vols
    assert "uqp-console-sign-private" not in secret_vols
    assert "uqp-postgres-secret" not in secret_vols
    assert "uqp-console-trino-rg" not in secret_vols
    token_mount = next(m for m in c["volumeMounts"] if m["name"] == "internal-tokens")
    assert token_mount["subPath"] == "workspace"


def test_airflow3_uses_a_private_metadata_database_and_matches_workspace():
    path = "infra/11-airflow.yaml"
    app = one(path, "Deployment", "uqp-airflow3")
    service = one(path, "Service", "uqp-airflow3")
    pod = app["spec"]["template"]
    assert app["spec"]["strategy"]["type"] == "Recreate"
    assert service["spec"]["selector"] == pod["metadata"]["labels"] == {"app": "uqp-airflow3"}
    assert [p["port"] for p in service["spec"]["ports"]] == [8080]
    containers = {c["name"]: c for c in pod["spec"]["containers"]}
    db, runner = containers["postgres"], containers["airflow"]
    assert "listen_addresses=127.0.0.1" in db["args"]
    assert "@127.0.0.1:5432/airflow" in env(runner)["AIRFLOW__DATABASE__SQL_ALCHEMY_CONN"]["value"]
    assert secret_ref(env(db)["POSTGRES_PASSWORD"]) == secret_ref(env(runner)["AIRFLOW_DB_PASSWORD"])
    assert runner["image"] == "localhost:30500/uqp-airflow:3.4.1"
    assert runner["readinessProbe"]["httpGet"]["path"] == "/api/v2/monitor/health"
    startup = " ".join(runner["args"])
    for component in ("airflow api-server", "airflow scheduler", "airflow dag-processor", "sync_releases.py"):
        assert component in startup
    assert "airflow webserver" not in startup
    workspace = env(container(one("apps/09-workspace.yaml", "Deployment", "uqp-workspace")))
    assert workspace["UQP_AIRFLOW_URL"]["value"] == "http://uqp-airflow3.uqp.svc.cluster.local:8080"
    assert workspace["UQP_AIRFLOW_DEFAULT_DAG_ID"]["value"] == "uqp_workspace_runner"
    assert workspace["UQP_AIRFLOW_HOSTED_DAGS"]["value"] == "true"
    assert workspace["UQP_AIRFLOW_LOCAL_TRINO_ONLY"]["value"] == "true"
    assert workspace["UQP_OIDC_AUTHORIZE_URL"]["value"] == "http://127.0.0.1:28091/oidc/authorize"
    assert workspace["UQP_OIDC_TOKEN_URL"]["value"] == "http://uqp-mock-enterprise.uqp.svc.cluster.local:8091/oidc/token"
    assert secret_ref(workspace["UQP_ETL_RUNNER_CREDENTIALS"]) == ("uqp-airflow3-hosted", "credentials")


def test_airflow3_runner_uses_separate_read_only_bindings_and_verified_tls():
    pod = one("infra/11-airflow.yaml", "Deployment", "uqp-airflow3")["spec"]["template"]["spec"]
    assert pod["automountServiceAccountToken"] is False
    containers = {c["name"]: c for c in pod["containers"]}
    volumes = {v["name"]: v for v in pod["volumes"]}
    assert volumes["code"]["configMap"]["name"] == "uqp-airflow3-code"
    assert volumes["runner"]["secret"]["secretName"] == "uqp-airflow3-local-runner"
    callback = volumes["hosted"]["secret"]
    assert callback["secretName"] == "uqp-airflow3-hosted"
    assert callback["items"] == [{"key": "token", "path": "token"}]
    assert volumes["runtime"]["emptyDir"]["medium"] == "Memory"
    assert volumes["state"]["persistentVolumeClaim"]["claimName"] == "uqp-airflow3-data"
    runner = containers["airflow"]
    mounts = {m["name"]: m for m in runner["volumeMounts"]}
    for name, mount in (("code", "/opt/uqp"), ("ca-bundle", "/etc/uqp/ca"),
                        ("runner", "/etc/uqp/runner"), ("hosted", "/etc/uqp/hosted")):
        assert mounts[name]["mountPath"] == mount and mounts[name]["readOnly"]
    assert not {"runner", "hosted"} & {m["name"] for m in containers["postgres"]["volumeMounts"]}
    assert env(runner)["UQP_CA_CERT_FILE"]["value"] == "/etc/uqp/ca/ca.crt"
    for name in ("execute.py", "sync_releases.py"):
        code = (K8S / "airflow3" / name).read_text(encoding="utf-8")
        assert "_create_unverified_context" not in code
        assert "ssl.create_default_context" in code


def test_jupyter_security_hardening():
    jp = one("infra/12-jupyter.yaml", "Deployment", "uqp-jupyter")
    jc = container(jp)
    assert jc["imagePullPolicy"] == "IfNotPresent"
    assert "disable_check_xsrf" not in " ".join(jc.get("args") or [])
    jp_secrets = {v["secret"]["secretName"] for v in jp["spec"]["template"]["spec"].get("volumes") or [] if "secret" in v}
    assert "uqp-scs-token" not in jp_secrets
