"""Static checks of infra/10-network-policies.yaml against the flows the platform needs (no cluster involved)."""
import re
from pathlib import Path

import pytest
import yaml

K8S = Path(__file__).resolve().parents[2]
POLICIES = K8S / "infra" / "10-network-policies.yaml"
# Service URLs configured in application manifests must be allowed by the target workload's NetworkPolicy.
OWNED = ["apps/01-gateway-analytic.yaml", "apps/02-gateway-serving.yaml", "apps/04-db-adapters.yaml",
         "apps/05-spark-adapter.yaml", "apps/06-sql-parser.yaml", "apps/07-usage-meter.yaml", "apps/08-client.yaml",
         "apps/09-workspace.yaml",
         "infra/04-trino.yaml", "infra/08-postgres-setup.yaml", "infra/09-kafka-topics.yaml"]
SERVICE_URL = re.compile(r"(uqp-[a-z0-9-]+)\.uqp\.svc\.cluster\.local:(\d+)")

# (source app, target app, port) the platform needs; some come from the console's tables, not from manifests.
REQUIRED = [
    ("uqp-client", "uqp-gateway", 8443), ("uqp-client", "uqp-gateway-serving", 8443),
    ("uqp-client", "uqp-console", 8443), ("uqp-client", "uqp-workspace", 8443), ("uqp-client", "uqp-trino", 8080),
    ("uqp-workspace", "uqp-console", 8443), ("uqp-workspace", "uqp-gateway", 8443),
    ("uqp-workspace", "uqp-postgres", 5432), ("uqp-workspace", "uqp-redis", 6379),
    ("uqp-console", "uqp-gateway", 8443), ("uqp-console", "uqp-postgres", 5432),
    ("uqp-console", "uqp-trino", 8080),  # GET /v1/info when a Trino cluster is registered
    ("uqp-gateway-serving", "uqp-console", 8443),
    ("uqp-db-adapter-analytic", "uqp-console", 8443), ("uqp-db-adapter-serving", "uqp-console", 8443),
    ("uqp-gateway", "uqp-db-adapter-analytic", 8080), ("uqp-gateway", "uqp-spark-adapter", 8080),
    ("uqp-gateway-serving", "uqp-db-adapter-serving", 8080),
    ("uqp-gateway", "uqp-trino", 8080), ("uqp-gateway-serving", "uqp-trino", 8080),
    ("uqp-spark-adapter", "uqp-spark-connect", 15002),
    ("uqp-gateway", "uqp-redis", 6379), ("uqp-usage-meter", "uqp-redis", 6379),
    ("uqp-gateway", "uqp-sql-parser", 8090), ("uqp-gateway", "uqp-postgres", 5432),
    ("uqp-trino", "uqp-postgres", 5432), ("uqp-postgres-setup", "uqp-postgres", 5432),
    *[(src, "uqp-kafka", 9092) for src in ("uqp-gateway", "uqp-gateway-serving", "uqp-db-adapter-analytic",
                                            "uqp-db-adapter-serving", "uqp-spark-adapter", "uqp-trino",
                                            "uqp-usage-meter", "uqp-kafka-topics", "uqp-kafka")],
]
# Flows that must stay closed: end-user pods reaching platform internals, and callers outside their scope.
FORBIDDEN = [
    ("uqp-client", "uqp-redis", 6379), ("uqp-client", "uqp-postgres", 5432), ("uqp-client", "uqp-kafka", 9092),
    ("uqp-client", "uqp-sql-parser", 8090), ("uqp-client", "uqp-db-adapter-serving", 8080),
    ("uqp-client", "uqp-spark-adapter", 8080), ("uqp-client", "uqp-spark-connect", 15002),
    ("uqp-client", "uqp-gateway", 9404), ("uqp-client", "uqp-gateway-serving", 9404),
    ("uqp-spark-adapter", "uqp-console", 8443), ("uqp-usage-meter", "uqp-console", 8443),
    ("uqp-gateway-serving", "uqp-postgres", 5432),
    ("uqp-gateway-serving", "uqp-redis", 6379),
    ("uqp-gateway-serving", "uqp-sql-parser", 8090),
    ("uqp-db-adapter-analytic", "uqp-redis", 6379),
    ("uqp-db-adapter-serving", "uqp-redis", 6379),
    ("uqp-spark-adapter", "uqp-redis", 6379),
    ("uqp-trino", "uqp-console", 8443),
    ("uqp-gateway-serving", "uqp-db-adapter-analytic", 8080),
    ("uqp-gateway-serving", "uqp-spark-adapter", 8080),
    ("uqp-gateway", "uqp-db-adapter-serving", 8080),
    ("uqp-client", "uqp-usage-meter", 8081),
    ("uqp-gateway", "uqp-usage-meter", 8081),
    ("uqp-workspace", "uqp-kafka", 9092),
    ("uqp-workspace", "uqp-sql-parser", 8090),
    ("uqp-workspace", "uqp-trino", 8080),
    ("uqp-workspace", "uqp-spark-connect", 15002),
    ("uqp-workspace", "uqp-db-adapter-analytic", 8080),
    ("uqp-workspace", "uqp-db-adapter-serving", 8080),
]


def docs(path: Path) -> list[dict]:
    return [d for d in yaml.safe_load_all(path.read_text(encoding="utf-8")) if d]


def selects(selector: dict, labels: dict) -> bool:
    for k, v in (selector.get("matchLabels") or {}).items():
        if labels.get(k) != v:
            return False
    for e in selector.get("matchExpressions") or []:
        assert e["operator"] == "In", e
        if labels.get(e["key"]) not in e["values"]:
            return False
    return True


def allowed(policies: list[dict], src: str, dst: str, port: int) -> bool:
    """Same-namespace pod src -> pod dst:port, by the NetworkPolicy rules (OR across policies and peers)."""
    applying = [p for p in policies if selects(p["spec"]["podSelector"], {"app": dst})]
    if not applying:
        return True  # not isolated
    for p in applying:
        for rule in p["spec"].get("ingress") or []:
            if rule.get("ports") and port not in [x["port"] for x in rule["ports"]]:
                continue
            for peer in rule.get("from") or []:
                if "podSelector" in peer and "namespaceSelector" not in peer and selects(peer["podSelector"], {"app": src}):
                    return True
    return False


@pytest.fixture(scope="module")
def policies():
    found = docs(POLICIES)
    assert found and all(d["kind"] == "NetworkPolicy" and d["spec"]["policyTypes"] == ["Ingress"] for d in found)
    return found


def services() -> dict[str, str]:
    """Service name -> the app label its selector picks, from every manifest."""
    out = {}
    for f in [*K8S.glob("apps/*.yaml"), *K8S.glob("infra/*.yaml")]:
        for d in docs(f):
            if d.get("kind") == "Service":
                out[d["metadata"]["name"]] = d["spec"]["selector"]["app"]
    return out


@pytest.mark.parametrize("src,dst,port", REQUIRED)
def test_required_flow_is_allowed(policies, src, dst, port):
    assert allowed(policies, src, dst, port)


@pytest.mark.parametrize("src,dst,port", FORBIDDEN)
def test_forbidden_flow_is_blocked(policies, src, dst, port):
    assert not allowed(policies, src, dst, port)


def test_every_service_url_in_our_manifests_is_allowed(policies):
    svc = services()
    checked = 0
    for name in OWNED:
        for d in docs(K8S / name):
            if d.get("kind") not in ("Deployment", "StatefulSet", "Job"):
                continue
            src = d["spec"]["template"]["metadata"]["labels"]["app"]
            text = yaml.safe_dump(d, width=1_000_000)
            # ConfigMaps the workload mounts (gateway config.yaml, Trino catalogs, job scripts)
            mounted = {v["configMap"]["name"] for v in d["spec"]["template"]["spec"].get("volumes") or [] if "configMap" in v}
            for f in [*K8S.glob("apps/*.yaml"), *K8S.glob("infra/*.yaml")]:
                text += "".join(yaml.safe_dump(c, width=1_000_000) for c in docs(f)
                                if c.get("kind") == "ConfigMap" and c["metadata"]["name"] in mounted)
            for host, port in SERVICE_URL.findall(text):
                assert host in svc, f"{name}: unknown service {host}"
                assert allowed(policies, src, svc[host], int(port)), f"{src} -> {host}:{port} is blocked"
                checked += 1
    assert checked >= 15  # the scan found the URLs at all
