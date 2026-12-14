"""Production Helm regressions for the 3-service pure-Trino UQP Core chart."""
import copy
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest

import yaml

from render import CONSOLE, GATEWAY, METER, render


HERE = Path(__file__).resolve().parent
CHART = HERE / "chart"
HELM = os.environ.get("HELM_BIN") or shutil.which("helm")


def indexed(objects):
    result = {}
    for obj in objects:
        if obj is None:
            continue
        key = obj["kind"], obj["metadata"]["name"]
        if key in result:
            raise AssertionError(f"duplicate Kubernetes resource {key}")
        result[key] = obj
    return result


@unittest.skipUnless(HELM, "Install Helm or set HELM_BIN to run real chart tests")
class ProductionHelm(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.tmp = Path(temp.name)
        self.release = json.loads((HERE / "release.example.json").read_text(encoding="utf-8"))
        for name, image in self.release["images"].items():
            self.release["images"][name] = image.replace("<digest>", hashlib.sha256(name.encode()).hexdigest())

    def helm(self, *args, ok=True):
        env = {**os.environ, "HELM_CONFIG_HOME": str(self.tmp / "config"),
               "HELM_CACHE_HOME": str(self.tmp / "cache"), "HELM_DATA_HOME": str(self.tmp / "data")}
        run = subprocess.run([HELM, *map(str, args)], capture_output=True, text=True,
                             encoding="utf-8", errors="replace", env=env, timeout=60)
        if ok:
            self.assertEqual(run.returncode, 0, run.stderr + run.stdout)
        else:
            self.assertNotEqual(run.returncode, 0, "Helm unexpectedly accepted invalid values")
        return run.stdout

    def values(self, overrides):
        path = self.tmp / "values.json"
        path.write_text(json.dumps(overrides), encoding="utf-8")
        return path

    def template(self, overrides, ns, chart=CHART):
        manifest = self.helm("template", "test-uqp", chart, "--namespace", ns, "-f", self.values(overrides))
        return indexed(yaml.safe_load_all(manifest))

    def assert_base_equal(self, actual, expected):
        self.assertEqual(set(actual), set(expected))
        for key, obj in expected.items():
            with self.subTest(resource=key):
                got = copy.deepcopy(actual[key])
                expect = copy.deepcopy(obj)
                if key == ("Deployment", GATEWAY):
                    config = actual["ConfigMap", "uqp-gateway-analytic-config"]["data"]["config.yaml"]
                    meta = got["spec"]["template"]["metadata"]
                    checksum = meta["annotations"].pop("checksum/uqp-gateway-config")
                    self.assertEqual(checksum, hashlib.sha256(config.encode()).hexdigest())
                    if not meta["annotations"] and "annotations" not in expect["spec"]["template"]["metadata"]:
                        del meta["annotations"]
                if key[0] == "ConfigMap" and "config.yaml" in obj.get("data", {}):
                    sample = 'synthetic: # [quoted]"'
                    for resource in (got, expect):
                        text = resource["data"]["config.yaml"]
                        expanded = re.sub(r"\$\{ENV:\w+}", lambda _: sample, text)
                        resource["data"]["config.yaml"] = [yaml.safe_load(text), yaml.safe_load(expanded)]
                self.assertEqual(got, expect)

    def test_defaults_and_packaged_chart_match_the_production_renderer(self):
        ns = self.release["namespace"]
        config = {"images": self.release["images"]}
        self.helm("lint", CHART, "--strict", "--namespace", ns, "-f", self.values(config))
        self.helm("package", CHART, "--destination", self.tmp)
        package, = self.tmp.glob("*.tgz")
        meta = yaml.safe_load(self.helm("show", "chart", package))
        self.assertEqual(meta["version"], "0.3.0")
        self.assertFalse(meta.get("dependencies"))
        expected = indexed(render(self.release))
        rendered = self.template(config, ns)
        self.assert_base_equal(rendered, expected)
        self.assert_base_equal(self.template(config, ns, package), expected)
        for (kind, name), obj in rendered.items():
            if kind == "Deployment":
                pod = obj["spec"]["template"]["spec"]
                self.assertIs(pod.get("automountServiceAccountToken"), False, name)
                if name == GATEWAY:
                    self.assertEqual(pod.get("terminationGracePeriodSeconds"), 45, name)
            elif kind == "NetworkPolicy":
                self.assertEqual(obj["spec"]["policyTypes"], ["Ingress"], name)
                self.assertNotIn("egress", obj["spec"], name)

    def test_namespaces_replicas_proxies_and_per_workload_resources(self):
        ns = "team-warehouse"
        self.release.update(namespace=ns, trustedProxyCidrs={"analytic": ["192.0.2.0/24"]},
                            redisRequireReplicaAck=True)
        self.release["replicas"].update({GATEWAY: 3, CONSOLE: 1})
        resource_limits = {"requests": {"cpu": "375m"}, "limits": {"memory": "2Gi"}}
        custom_jvm = "-XX:InitialRAMPercentage=50.0 -XX:MaxRAMPercentage=70.0"
        expected = indexed(render({**self.release, "jvmOptions": {GATEWAY: custom_jvm}}))
        config = {**self.release, "resources": {GATEWAY: resource_limits},
                  "jvmOptions": {GATEWAY: custom_jvm}, "imagePullSecrets": ["registry-only"]}
        actual = self.template(config, ns)
        for (kind, name), obj in expected.items():
            if kind == "Deployment":
                spec = obj["spec"]["template"]["spec"]
                spec["imagePullSecrets"] = [{"name": "registry-only"}]
                if name == GATEWAY:
                    for group, values in resource_limits.items():
                        spec["containers"][0]["resources"][group].update(values)
        self.assertNotIn(("PodDisruptionBudget", CONSOLE), actual)
        self.assert_base_equal(actual, expected)

    def test_proxy_and_replica_ack_changes_roll_only_their_consumers(self):
        before = self.template(self.release, self.release["namespace"])

        def checksum(manifest, name):
            return manifest["Deployment", name]["spec"]["template"]["metadata"]["annotations"]["checksum/uqp-gateway-config"]

        for override in ({"trustedProxyCidrs": {"analytic": ["192.0.2.0/24"]}}, {"redisRequireReplicaAck": True}):
            with self.subTest(override=override):
                after = self.template({**self.release, **override}, self.release["namespace"])
                self.assertNotEqual(checksum(before, GATEWAY), checksum(after, GATEWAY))
                changed = {name for kind, name in before if kind == "Deployment" and
                           before[kind, name]["spec"]["template"] != after[kind, name]["spec"]["template"]}
                self.assertEqual(changed, {GATEWAY, METER} if "redisRequireReplicaAck" in override else {GATEWAY})

    def test_sentinel_example_and_private_ca_override_match_the_standalone_renderer(self):
        overlay = yaml.safe_load((HERE / "redis-sentinel.example.yaml").read_text(encoding="utf-8"))
        self.assertNotIn("caConfigMap", overlay["redisSentinel"])
        self.assertIs(overlay["redisRequireReplicaAck"], True)
        for with_ca in (False, True):
            with self.subTest(with_ca=with_ca):
                release = {**self.release, **copy.deepcopy(overlay)}
                if with_ca:
                    release["redisSentinel"]["caConfigMap"] = "uqp-redis-ca"
                self.assert_base_equal(self.template(release, self.release["namespace"]), indexed(render(release)))

    def test_archive_reuses_external_components_and_stage_cpu_is_opt_in(self):
        ns = self.release["namespace"]
        image = self.release["images"][GATEWAY].replace("gateway@", "usage-archive@")
        settings, secret, s3 = "site-archive-settings", "site-archive-runtime", "site-warehouse-keys"
        for stage_cpu in (False, True):
            with self.subTest(stage_cpu=stage_cpu):
                opts = {"enabled": True, "image": image, "schedule": "7 * * * *", "settingsConfigMap": settings,
                        "configSecret": secret, "s3Secret": s3, "stageCPU": {"enabled": stage_cpu}}
                actual = self.template({**self.release, "archive": opts}, ns)
                job = actual.pop(("CronJob", "uqp-usage-archive"))
                self.assert_base_equal(actual, indexed(render(self.release)))
                spec = job["spec"]
                self.assertEqual((job["metadata"]["namespace"], spec["concurrencyPolicy"], spec["schedule"]),
                                 (ns, "Forbid", "7 * * * *"))
                pod = spec["jobTemplate"]["spec"]["template"]["spec"]
                container, = pod["containers"]
                self.assertEqual(container["image"], image)

    def test_invalid_images_namespace_and_counts_fail_rendering(self):
        ns = self.release["namespace"]
        invalid = [
            {**self.release, "images": {**self.release["images"], GATEWAY: "registry.example.org/uqp/gateway:latest"}},
            {**self.release, "namespace": "different"},
            {**self.release, "replicas": {GATEWAY: 0}},
            {**self.release, "replicas": {"uqp-gateway-serving": 2}},
            {**self.release, "trustedProxyCidrs": {"analytic": ["0.0.0.0/0"]}},
            {**self.release, "trustedProxyCidrs": {"serving": ["2001:db8::/48"]}},
            {**self.release, "trustedProxyCidrs": {"analytic": ["10.1.2.3/8"]}},
            {**self.release, "archive": {"enabled": True, "image": "registry.example.org/usage:latest"}},
            {**self.release, "archive": {"enabled": False, "stageCPU": {"enabled": True}}},
            {**self.release, "redisSentinel": {"nodes": ["a:26379", "b:26379", "c:26379"]}},
            {**self.release, "redisSentinel": {"masterName": "m", "nodes": ["a:26379", "b:26379", "c:65536"]}},
            {**self.release, "jvmOptions": {"uqp-sql-parser": "-Xmx512m"}},
            {**self.release, "jvmOptions": {GATEWAY: "   "}},
            {**self.release, "jvmOptions": {GATEWAY: "-Xmx1g\n-Xms1g"}},
            {**self.release, "monitoring": {"interval": "invalid"}},
        ]
        for values in invalid:
            with self.subTest(values=values):
                self.helm("template", "test-uqp", CHART, "--namespace", ns, "-f", self.values(values), ok=False)

    def test_monitoring_renders_three_core_pod_monitors_and_prometheus_rule(self):
        ns = self.release["namespace"]
        opts = {
            "podMonitor": {"enabled": True},
            "prometheusRule": {"enabled": True},
            "interval": "15s",
            "labels": {"release": "kube-prometheus"},
        }
        actual = self.template({**self.release, "monitoring": opts}, ns)
        monitors = [actual.pop(("PodMonitor", name)) for name in ("uqp-gateway", "uqp-console", "uqp-usage-meter")]
        alert_rule = actual.pop(("PrometheusRule", "uqp-alerts"))
        self.assert_base_equal(actual, indexed(render(self.release)))
        for mon in monitors:
            self.assertEqual(mon["metadata"]["namespace"], ns)
            self.assertEqual(mon["metadata"]["labels"]["release"], "kube-prometheus")
            self.assertEqual(mon["spec"]["podMetricsEndpoints"][0]["interval"], "15s")
        rules = {r["alert"]: r["expr"] for r in alert_rule["spec"]["groups"][0]["rules"]}
        self.assertIn("UqpConsoleDatabaseDown", rules)
        self.assertIn("UqpUsageMeterRedisRetries", rules)

    def test_dedicated_analytic_gateways_render_isolated_workloads_and_policies(self):
        ns = self.release["namespace"]
        overlay = yaml.safe_load((HERE / "redis-sentinel.example.yaml").read_text(encoding="utf-8"))
        overlay["redisSentinel"]["caConfigMap"] = "acme-redis-ca"
        analytic_gw = {
            "name": "acme-bi",
            "tenant": "acme",
            "mode": "analytic",
            "replicas": 2,
            "resources": {"requests": {"cpu": "3", "memory": "6Gi"}, "limits": {"memory": "6Gi"}},
            "tlsSecret": "acme-gateway-tls",
            "trustedProxyCidrs": ["192.0.2.0/24"],
            "clientNamespaceLabels": {"uqp.io/tenant": "acme", "env": "prod"},
        }
        values = {
            **self.release,
            **copy.deepcopy(overlay),
            "redisRequireReplicaAck": True,
            "imagePullSecrets": ["registry-only"],
            "trustedProxyCidrs": {"analytic": ["198.51.100.0/24"]},
            "monitoring": {"podMonitor": {"enabled": True}},
            "dedicatedGateways": [analytic_gw],
        }
        self.helm("lint", CHART, "--strict", "--namespace", ns, "-f", self.values(values))
        actual = self.template(values, ns)
        a_app = "uqp-gateway-acme-bi"
        a_cm = actual["ConfigMap", f"{a_app}-config"]
        a_cfg = yaml.safe_load(a_cm["data"]["config.yaml"])
        self.assertEqual(a_cfg["serverConfig"]["uqp.mode"], "analytic")
        self.assertEqual(a_cfg["serverConfig"]["uqp.owner-tenant"], "acme")
        self.assertEqual(a_cfg["serverConfig"]["uqp.access.trusted-proxy-cidrs"], "192.0.2.0/24")
        self.assertEqual(a_cfg["serverConfig"]["uqp.redis.require-replica-ack"], "true")
        self.assertEqual(actual["Deployment", a_app]["spec"]["replicas"], 2)
        self.assertIn(("PodDisruptionBudget", a_app), actual)
        gw_mon = actual["PodMonitor", "uqp-gateway"]
        expr, = gw_mon["spec"]["selector"]["matchExpressions"]
        self.assertEqual(expr["values"], ["uqp-gateway", a_app])

    def test_dedicated_gateways_reject_serving_mode_and_duplicates(self):
        ns = self.release["namespace"]
        invalid_cases = [
            [{"name": "acme-a", "tenant": "public", "mode": "analytic"}],
            [{"name": "beta-api", "tenant": "beta", "mode": "serving"}],
            [{"name": "analytic", "tenant": "acme", "mode": "analytic"}],
            [
                {"name": "acme-1", "tenant": "acme", "mode": "analytic"},
                {"name": "acme-2", "tenant": "acme", "mode": "analytic"},
            ],
            [{"name": "acme-a", "tenant": "acme", "mode": "analytic", "replicas": 0}],
            [{"name": "acme-a", "tenant": "acme", "mode": "analytic", "trustedProxyCidrs": ["0.0.0.0/0"]}],
        ]
        for dedicated in invalid_cases:
            with self.subTest(dedicatedGateways=dedicated):
                self.helm(
                    "template", "test-uqp", CHART, "--namespace", ns,
                    "-f", self.values({**self.release, "dedicatedGateways": dedicated}),
                    ok=False,
                )

    def test_core_chart_stays_decoupled_from_workspace_and_allows_cross_namespace_access(self):
        ns = self.release["namespace"]
        values = {
            **self.release,
            "monitoring": {"podMonitor": {"enabled": True}, "prometheusRule": {"enabled": True}},
        }
        self.helm("lint", CHART, "--strict", "--namespace", ns, "-f", self.values(values))
        actual = self.template(values, ns)
        for retired in ("uqp-workspace", "uqp-gateway-serving", "uqp-db-adapter-analytic",
                        "uqp-db-adapter-serving", "uqp-spark-adapter", "uqp-sql-parser"):
            self.assertNotIn(("Deployment", retired), actual)
            self.assertNotIn(("Service", retired), actual)
        console_rule = next(
            r for r in actual["NetworkPolicy", "uqp-console"]["spec"]["ingress"]
            if any(p["port"] == 8443 for p in r["ports"])
        )
        self.assertIn({"namespaceSelector": {"matchLabels": {"uqp.io/console-client": "true"}}}, console_rule["from"])
        gw_rule = next(
            r for r in actual["NetworkPolicy", "uqp-gateway"]["spec"]["ingress"]
            if any(p["port"] == 8443 for p in r["ports"])
        )
        self.assertIn({"namespaceSelector": {"matchLabels": {"uqp.io/analytic-client": "true"}}}, gw_rule["from"])
        console_mon = actual["PodMonitor", "uqp-console"]
        self.assertIs(console_mon["spec"]["podMetricsEndpoints"][0]["tlsConfig"]["insecureSkipVerify"], False)

    def test_console_oidc_and_optional_egress_network_policies(self):
        ns = self.release["namespace"]
        values = {
            **self.release,
            "consoleOidc": {
                "enabled": True,
                "issuerUrl": "https://idp.corp.local",
                "authorizeUrl": "https://idp.corp.local/oauth2/authorize",
                "tokenUrl": "https://idp.corp.local/oauth2/token",
                "userinfoUrl": "https://idp.corp.local/oauth2/userinfo",
                "scopes": "openid profile",
                "clientId": "uqp-console",
                "clientSecretName": "uqp-console-oidc-secret",
                "redirectUri": "https://console.corp.local/api/v1/auth/oidc/callback",
                "allowTokenLogin": False,
            },
            "networkPolicyEgress": {"enabled": True},
        }
        self.helm("lint", CHART, "--strict", "--namespace", ns, "-f", self.values(values))
        actual = self.template(values, ns)
        console_c, = actual["Deployment", CONSOLE]["spec"]["template"]["spec"]["containers"]
        env = {e["name"]: e for e in console_c["env"]}
        self.assertEqual(env["UQP_OIDC_CLIENT_ID"]["value"], "uqp-console")
        self.assertEqual(env["UQP_OIDC_AUTHORIZE_URL"]["value"], "https://idp.corp.local/oauth2/authorize")
        self.assertEqual(env["UQP_ALLOW_TOKEN_LOGIN"]["value"], "false")
        self.assertEqual(env["UQP_OIDC_CLIENT_SECRET"]["valueFrom"]["secretKeyRef"]["name"], "uqp-console-oidc-secret")
        for app in (GATEWAY, CONSOLE, METER):
            np = actual["NetworkPolicy", app]
            self.assertEqual(np["spec"]["policyTypes"], ["Ingress", "Egress"])
            self.assertTrue(any(p["port"] == 53 for r in np["spec"]["egress"] for p in r["ports"]))


if __name__ == "__main__":
    unittest.main()
