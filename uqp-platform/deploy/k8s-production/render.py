"""Render the UQP application workloads locally. Requires Python 3.10+ and PyYAML 6."""

import argparse
from copy import deepcopy
import ipaddress
import json
from pathlib import Path
import re
import sys

import yaml


HERE = Path(__file__).resolve().parent
BASE = HERE.parent / "k8s-local" / "apps"
APPLICATIONS = (
    "01-gateway-analytic", "02-gateway-serving", "03-console",
    "04-db-adapters", "05-spark-adapter", "06-sql-parser", "07-usage-meter",
)
IMAGES = {"uqp-gateway", "uqp-console", "uqp-adapter", "uqp-sql-parser", "uqp-usage-meter"}
GATEWAY = "uqp-gateway"
SERVING = "uqp-gateway-serving"
CONSOLE = "uqp-console"
PARSER = "uqp-sql-parser"
SPARK = "uqp-spark-adapter"
DB_ANALYTIC = "uqp-db-adapter-analytic"
DB_SERVING = "uqp-db-adapter-serving"
METER = "uqp-usage-meter"
ADAPTER_METRICS_PORT = 8090
WORKLOADS = {GATEWAY, SERVING, CONSOLE, PARSER, SPARK, DB_ANALYTIC, DB_SERVING, METER}
KAFKA_FILE = "/etc/uqp/kafka/client.properties"
SETTINGS = "uqp-production-settings"
SKIP = {("ConfigMap", "uqp-gateway-serving-seed"), ("PersistentVolumeClaim", "uqp-gateway-serving-cache")}


class GatewayDumper(yaml.SafeDumper):
    """Airlift substitutes environment variables before YAML parsing."""


def gateway_string(dumper, value):
    # A block scalar preserves single-line passwords, URLs and names containing YAML punctuation.
    style = "|" if value.startswith("${ENV:") else None
    return dumper.represent_scalar("tag:yaml.org,2002:str", value, style=style)


GatewayDumper.add_representer(str, gateway_string)


def release_inputs(release):
    namespace = release["namespace"]
    if not isinstance(namespace, str) or len(namespace) > 63 or not re.fullmatch("[a-z0-9](?:[-a-z0-9]*[a-z0-9])?", namespace):
        raise ValueError("namespace must be a Kubernetes DNS label")
    images = release["images"]
    if not isinstance(images, dict) or set(images) != IMAGES:
        raise ValueError(f"images must contain exactly {', '.join(sorted(IMAGES))}")
    # Require an explicit registry and immutable release digest. Reject tags and schemes.
    registry = r"(?:[a-z0-9-]+(?:\.[a-z0-9-]+)+(?::[0-9]+)?|[a-z0-9-]+:[0-9]+)"
    image_ref = registry + r"/[a-z0-9]+(?:[._/-][a-z0-9]+)*@sha256:[0-9a-f]{64}"
    for name, ref in images.items():
        if not isinstance(ref, str) or not re.fullmatch(image_ref, ref):
            raise ValueError(f"{name} requires a registry/repository@sha256 digest")
    proxies = release.get("trustedProxyCidrs", {})
    if not isinstance(proxies, dict) or set(proxies) - {"analytic", "serving"}:
        raise ValueError("trustedProxyCidrs accepts analytic and serving")
    if set(release) - {"namespace", "images", "trustedProxyCidrs", "replicas", "redisRequireReplicaAck", "redisSentinel"}:
        raise ValueError("unknown release configuration key")
    require_ack = release.get("redisRequireReplicaAck", False)
    if not isinstance(require_ack, bool):
        raise ValueError("redisRequireReplicaAck must be a boolean")
    for entry, networks in proxies.items():
        if not isinstance(networks, list):
            raise ValueError(f"{entry} proxy CIDRs must be a list")
        for cidr in networks:
            if not isinstance(cidr, str) or ipaddress.ip_network(cidr).prefixlen == 0:
                raise ValueError(f"{entry} requires a specific proxy network")
    replicas = release.get("replicas", {})
    if not isinstance(replicas, dict) or set(replicas) - WORKLOADS:
        raise ValueError(f"replicas accepts workload names: {', '.join(sorted(WORKLOADS))}")
    for name, count in replicas.items():
        if type(count) is not int or not 1 <= count <= 2_147_483_647:
            raise ValueError(f"replicas.{name} must be a positive Kubernetes int32")
    return namespace, images, proxies, replicas, require_ack, sentinel_settings(release.get("redisSentinel", {}))


def sentinel_settings(settings):
    if settings == {}:
        return {}
    if (not isinstance(settings, dict) or not {"masterName", "nodes"} <= settings.keys()
            or settings.keys() - {"masterName", "nodes", "caConfigMap"}):
        raise ValueError("redisSentinel requires masterName and nodes, and accepts caConfigMap")
    if not isinstance(settings["masterName"], str) or not re.fullmatch(r"[a-zA-Z0-9_.-]+", settings["masterName"]):
        raise ValueError("redisSentinel.masterName must name one monitored Redis master")
    nodes = settings["nodes"]
    if not isinstance(nodes, list) or len(nodes) != 3:
        raise ValueError("redisSentinel.nodes requires the addresses of three Sentinels")
    hosts = set()
    for node in nodes:
        address = re.fullmatch(r"([a-zA-Z0-9.-]+|\[[a-fA-F0-9:.]+\]):([1-9][0-9]{0,4})", node) if isinstance(node, str) else None
        if not address or int(address[2]) > 65535:
            raise ValueError("redisSentinel.nodes entries must be host:port addresses")
        hosts.add(address[1].lower().rstrip("."))
    if len(hosts) != 3:
        raise ValueError("redisSentinel.nodes must use three different hosts")
    if "caConfigMap" in settings:
        name = settings["caConfigMap"]
        if not isinstance(name, str) or len(name) > 253 or not re.fullmatch(r"[a-z0-9]([-a-z0-9]*[a-z0-9])?(\.[a-z0-9]([-a-z0-9]*[a-z0-9])?)*", name):
            raise ValueError("redisSentinel.caConfigMap must be a Kubernetes ConfigMap name")
    return settings


def env(name):
    return "${ENV:" + name + "}"


def gateway_config(resource, proxies, namespace, require_ack):
    config = yaml.safe_load(resource["data"]["config.yaml"])
    server = config["serverConfig"]
    mode = server["uqp.mode"]
    server["uqp.kafka.bootstrap-servers"] = env("UQP_KAFKA_BOOTSTRAP_SERVERS")
    server["uqp.kafka.client-config-file"] = KAFKA_FILE
    server["uqp.forward-sign.active-kid"] = env("UQP_FORWARD_SIGN_KID")
    if proxies.get(mode):
        server["uqp.access.trusted-proxy-cidrs"] = ",".join(proxies[mode])
    if mode == "analytic":
        if require_ack:
            server["uqp.redis.require-replica-ack"] = "true"
        server.update({
            "proxy.http-client.max-connections-per-server": "512",
            "uqp.auth.sso.introspection-url": env("UQP_SSO_INTROSPECT_URL"),
            "uqp.auth.sso.audience": env("UQP_SSO_AUDIENCE"),
            "uqp.identity.hr.url": env("UQP_HR_URL"),
            "uqp.authz.url": env("UQP_AUTHZ_URL"),
            "uqp.usage.day-offset": env("UQP_USAGE_DAY_OFFSET"),
            "uqp.default-trino-datasource": env("UQP_DEFAULT_TRINO_DATASOURCE"),
            "uqp.parser.url": f"http://{PARSER}.{namespace}.svc:8090",
        })
        config["dataStore"].update(jdbcUrl=env("UQP_DB_URL"), user=env("UQP_DB_USER"))
    else:
        server["proxy.http-client.max-connections-per-server"] = "256"
        server["uqp.serving.snapshot-url"] = f"https://{CONSOLE}.{namespace}.svc:8443/internal/v1/serving/snapshot"
        server["uqp.serving.trino-protocol.require-single-coordinator"] = "true"
        del server["uqp.serving.snapshot-fallback-file"]
    resource["data"]["config.yaml"] = yaml.dump(config, Dumper=GatewayDumper, sort_keys=False)


def configure_workload(resource, images, namespace, replicas, sentinel, require_ack):
    name = resource["metadata"]["name"]
    spec = resource["spec"]
    spec["replicas"] = replicas.get(name, 2)
    pod = spec["template"]["spec"]
    pod.setdefault("topologySpreadConstraints", []).append({
        "maxSkew": 1, "topologyKey": "kubernetes.io/hostname", "whenUnsatisfiable": "ScheduleAnyway",
        "labelSelector": deepcopy(spec["selector"]),
    })
    container, = pod["containers"]
    image = container["image"].split(":")[0]
    container["image"] = images[image]
    entries = {item["name"]: item for item in container.get("env", [])}

    def setting(var, key=None):
        entries[var] = {"name": var, "valueFrom": {"configMapKeyRef": {"name": SETTINGS, "key": key or var}}}

    def value(var, literal):
        entries[var] = {"name": var, "value": literal}

    if name in {GATEWAY, SERVING, DB_ANALYTIC, DB_SERVING, SPARK, METER}:
        setting("UQP_KAFKA_BOOTSTRAP_SERVERS")
        credential = "meter" if name == METER else "adapter" if image == "uqp-adapter" else "gateway"
        volume = {"name": "kafka-client", "secret": {"secretName": f"uqp-kafka-{credential}"}}
        pod["volumes"].append(volume)
        container["volumeMounts"].append({"name": "kafka-client", "mountPath": "/etc/uqp/kafka", "readOnly": True})
        if image != GATEWAY:
            value("UQP_KAFKA_CLIENT_CONFIG_FILE", KAFKA_FILE)
    if name in {GATEWAY, SERVING}:
        setting("UQP_FORWARD_SIGN_KID")
    if name in {GATEWAY, CONSOLE}:
        for var in ("UQP_DB_URL", "UQP_DB_USER", "UQP_SSO_INTROSPECT_URL", "UQP_SSO_AUDIENCE", "UQP_HR_URL", "UQP_AUTHZ_URL"):
            setting(var)
    if name in {GATEWAY, METER, CONSOLE}:
        setting("UQP_USAGE_DAY_OFFSET")
    if name in {GATEWAY, METER}:
        entries.pop("UQP_REDIS_PASSWORD", None)
        entries["UQP_REDIS_URI"] = {
            "name": "UQP_REDIS_URI", "valueFrom": {"secretKeyRef": {"name": "uqp-redis-secret", "key": "uri"}}}
        if sentinel:
            value("UQP_REDIS_SENTINEL_NODES", ",".join(sentinel["nodes"]))
            value("UQP_REDIS_SENTINEL_MASTER", sentinel["masterName"])
            for var, key in (("UQP_REDIS_SENTINEL_USER", "sentinel-user"),
                             ("UQP_REDIS_SENTINEL_PASSWORD", "sentinel-password")):
                entries[var] = {"name": var, "valueFrom": {"secretKeyRef": {"name": "uqp-redis-secret", "key": key}}}
    if name == GATEWAY:
        setting("UQP_DEFAULT_TRINO_DATASOURCE")
    if name == SERVING:
        pod["volumes"] = [v for v in pod["volumes"] if v["name"] != "seed"]
        container["volumeMounts"] = [v for v in container["volumeMounts"] if v["name"] != "seed"]
        cache = next(v for v in pod["volumes"] if v["name"] == "snapshot-cache")
        del cache["persistentVolumeClaim"]
        cache["emptyDir"] = {"sizeLimit": "64Mi"}
    if name == CONSOLE:
        setting("UQP_CONSOLE_ADMINS")
        setting("UQP_CONSOLE_SIGN_KID")
        value("UQP_GATEWAY_ANALYTIC_URL", f"https://{GATEWAY}.{namespace}.svc:8443")
        value("UQP_SEED_DEMO", "false")
    if image == "uqp-adapter":
        value("UQP_METRICS_PORT", str(ADAPTER_METRICS_PORT))
        container["ports"].append({"name": "metrics", "containerPort": ADAPTER_METRICS_PORT})
        spec["template"]["metadata"].setdefault("annotations", {}).update({
            "prometheus.io/scrape": "true",
            "prometheus.io/path": "/metrics",
            "prometheus.io/port": str(ADAPTER_METRICS_PORT),
        })
        group = {DB_ANALYTIC: "DB_ANALYTIC", DB_SERVING: "DB_SERVING", SPARK: "SPARK"}[name]
        setting("UQP_GROUP_SLUG", group + "_GROUP_SLUG")
        setting("UQP_ADAPTER_GROUP", group + "_GROUP_NAME")
        for var in ("UQP_USAGE_RECEIPT_URL", "UQP_USAGE_RECEIPT_CA_FILE"):
            setting(var)
            entries[var]["valueFrom"]["configMapKeyRef"]["optional"] = True
        value("UQP_USAGE_RECEIPT_TOKEN_FILE", "/etc/uqp/usage-receipt/token")
        pod["volumes"].append({"name": "usage-receipt-token", "secret": {
            "secretName": "uqp-usage-receipt-adapter", "optional": True}})
        container["volumeMounts"].append({"name": "usage-receipt-token", "mountPath": "/etc/uqp/usage-receipt", "readOnly": True})
        if name == SPARK:
            setting("UQP_SPARK_CONNECT_URL")
            setting("UQP_SPARK_CA_FILE")
            entries["UQP_SPARK_CA_FILE"]["valueFrom"]["configMapKeyRef"]["optional"] = True
            pod["volumes"].append({"name": "spark-ca", "configMap": {"name": "uqp-ca-bundle", "optional": True}})
            container["volumeMounts"].append({"name": "spark-ca", "mountPath": "/etc/uqp/ca", "readOnly": True})
        else:
            value("UQP_CONSOLE_URL", f"https://{CONSOLE}.{namespace}.svc:8443")
            setting("UQP_JDBC_RESOURCE_TRACE_ENABLED")
            entries["UQP_JDBC_RESOURCE_TRACE_ENABLED"]["valueFrom"]["configMapKeyRef"]["optional"] = True
    if name == METER:
        if require_ack:
            value("UQP_REDIS_REQUIRE_REPLICA_ACK", "true")
        setting("UQP_KAFKA_GROUP_ID")
        setting("UQP_KAFKA_TOPICS")
        entries["UQP_KAFKA_TOPICS"]["valueFrom"]["configMapKeyRef"]["optional"] = True
    if entries:
        container["env"] = list(entries.values())
    if "UQP_REDIS_URI" in entries and sentinel.get("caConfigMap"):
        ca = redis_ca_mount(sentinel["caConfigMap"])
        container["env"].append(ca["env"])
        container["volumeMounts"].append(ca["mount"])
        pod["volumes"].append(ca["volume"])


def redis_ca_mount(config_map):
    path = "/etc/uqp/redis-ca"
    return {
        "env": {"name": "UQP_REDIS_CA_FILE", "value": path + "/ca.crt"},
        "mount": {"name": "redis-ca", "mountPath": path, "readOnly": True},
        "volume": {"name": "redis-ca", "configMap": {"name": config_map, "items": [{"key": "ca.crt", "path": "ca.crt"}]}},
    }


def policies(namespace):
    # Pod selectors without a namespace selector are scoped to this application namespace.
    def peer(app):
        return {"podSelector": {"matchLabels": {"app": app}}}

    def clients(entry):
        return {"namespaceSelector": {"matchLabels": {f"uqp.io/{entry}-client": "true"}}}

    def rule(port, *sources):
        return {"ports": [{"port": port, "protocol": "TCP"}], "from": list(sources)}

    monitoring = clients("monitoring")
    ingress = {
        GATEWAY: [rule(8443, peer(CONSOLE), clients("analytic")), rule(9404, monitoring)],
        SERVING: [rule(8443, clients("serving")), rule(9404, monitoring)],
        CONSOLE: [rule(8443, peer(SERVING), peer(DB_ANALYTIC), peer(DB_SERVING), clients("console"))],
        PARSER: [rule(8090, peer(GATEWAY))],
        DB_ANALYTIC: [rule(8080, peer(GATEWAY)), rule(ADAPTER_METRICS_PORT, monitoring)],
        DB_SERVING: [rule(8080, peer(SERVING)), rule(ADAPTER_METRICS_PORT, monitoring)],
        SPARK: [rule(8080, peer(GATEWAY)), rule(ADAPTER_METRICS_PORT, monitoring)],
        METER: [rule(8081, monitoring)],
    }
    for app, rules in ingress.items():
        yield {"apiVersion": "networking.k8s.io/v1", "kind": "NetworkPolicy",
               "metadata": {"namespace": namespace, "name": app},
               "spec": {"podSelector": {"matchLabels": {"app": app}}, "policyTypes": ["Ingress"], "ingress": rules}}


def render(release):
    namespace, images, proxies, replicas, require_ack, sentinel = release_inputs(release)
    resources = []
    for filename in APPLICATIONS:
        with (BASE / (filename + ".yaml")).open(encoding="utf-8") as stream:
            for resource in yaml.safe_load_all(stream):
                kind = resource["kind"]
                name = resource["metadata"]["name"]
                if (kind, name) in SKIP:
                    continue
                resource["metadata"]["namespace"] = namespace
                if kind == "ConfigMap":
                    gateway_config(resource, proxies, namespace, require_ack)
                elif kind == "Deployment":
                    configure_workload(resource, images, namespace, replicas, sentinel, require_ack)
                    if resource["spec"]["replicas"] >= 2:
                        resources.append({
                            "apiVersion": "policy/v1", "kind": "PodDisruptionBudget",
                            "metadata": {"name": name, "namespace": namespace},
                            "spec": {"maxUnavailable": 1, "selector": resource["spec"]["selector"]},
                        })
                elif kind != "Service":
                    raise ValueError(f"unexpected base object {kind}/{name}")
                resources.append(resource)
    resources.extend(policies(namespace))
    return resources


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("release", type=Path, help="JSON with namespace, image digests and optional deployment settings")
    parser.add_argument("--output", type=Path, help="write UTF-8 YAML to this path (default: stdout)")
    args = parser.parse_args()
    try:
        release = json.loads(args.release.read_text(encoding="utf-8"))
        resources = render(release)
        manifest = yaml.safe_dump_all(resources, sort_keys=False, allow_unicode=True)
        if args.output:
            args.output.write_text(manifest, encoding="utf-8")
        else:
            sys.stdout.write(manifest)
    except (KeyError, ValueError, TypeError, OSError, yaml.YAMLError) as exc:
        parser.exit(2, f"render failed: {exc}\n")


if __name__ == "__main__":
    main()
