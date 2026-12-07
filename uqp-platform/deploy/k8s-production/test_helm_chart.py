"""Production Helm regressions. Set HELM_BIN or put helm on PATH, then run python -m unittest test_helm_chart."""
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

from render import DB_ANALYTIC, GATEWAY, METER, SERVING, render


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
        # No cluster connection or writable user-wide Helm configuration is needed.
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
                if key in {("Deployment", GATEWAY), ("Deployment", SERVING)}:
                    mode = "analytic" if key[1] == GATEWAY else "serving"
                    config = actual["ConfigMap", "uqp-gateway-" + mode + "-config"]["data"]["config.yaml"]
                    meta = got["spec"]["template"]["metadata"]
                    checksum = meta["annotations"].pop("checksum/uqp-gateway-config")
                    self.assertEqual(checksum, hashlib.sha256(config.encode()).hexdigest())
                    if not meta["annotations"] and "annotations" not in expect["spec"]["template"]["metadata"]:
                        del meta["annotations"]
                if key[0] == "ConfigMap" and "config.yaml" in obj.get("data", {}):
                    # The gateway interpolates env FIRST; quotation must still protect secrets with YAML punctuation.
                    sample = 'synthetic: # [quoted]"'
                    for resource in (got, expect):
                        text = resource["data"]["config.yaml"]
                        expanded = re.sub(r"\$\{ENV:\w+}", lambda _: sample, text)
                        resource["data"]["config.yaml"] = [yaml.safe_load(text), yaml.safe_load(expanded)]
                self.assertEqual(got, expect)

    def test_defaults_and_packaged_chart_match_the_production_renderer(self):
        ns = self.release["namespace"]
        # Give only the required immutable images. Replica defaults and namespace resolution are chart behavior.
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
                if name in (GATEWAY, SERVING):
                    self.assertEqual(pod.get("terminationGracePeriodSeconds"), 45, name)
            elif kind == "NetworkPolicy":
                self.assertEqual(obj["spec"]["policyTypes"], ["Ingress"], name)
                self.assertNotIn("egress", obj["spec"], name)

    def test_namespaces_replicas_proxies_and_per_workload_resources(self):
        ns = "team-warehouse"
        self.release.update(namespace=ns, trustedProxyCidrs={"analytic": ["192.0.2.0/24"], "serving": ["2001:db8::/48"]},
                            redisRequireReplicaAck=True)
        self.release["replicas"].update({GATEWAY: 3, DB_ANALYTIC: 1})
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
        self.assertNotIn(("PodDisruptionBudget", DB_ANALYTIC), actual)
        self.assert_base_equal(actual, expected)

    def test_proxy_and_replica_ack_changes_roll_only_their_consumers(self):
        before = self.template(self.release, self.release["namespace"])
        def checksum(manifest, name):
            return manifest["Deployment", name]["spec"]["template"]["metadata"]["annotations"]["checksum/uqp-gateway-config"]

        for override in ({"trustedProxyCidrs": {"analytic": ["192.0.2.0/24"]}}, {"redisRequireReplicaAck": True}):
            with self.subTest(override=override):
                after = self.template({**self.release, **override}, self.release["namespace"])
                self.assertNotEqual(checksum(before, GATEWAY), checksum(after, GATEWAY))
                self.assertEqual(checksum(before, SERVING), checksum(after, SERVING))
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

    def test_redis_server_sentinel_credentials_and_tls_mounts(self):
        chart = HERE.parent / "examples" / "redis-sentinel"
        production = ("-f", chart / "values-production.yaml")
        tls_override = ("--set", "tls.enabled=true")
        for profile, flags, tls, acl in (
                ("production", production, False, True),
                ("production-tls", production + tls_override, True, True),
                ("base", (), False, False),
                ("base-tls", tls_override, True, True)):
            with self.subTest(profile=profile):
                manifests = self.helm("template", "test-redis", chart, *flags)
                objects = indexed(yaml.safe_load_all(manifests))
                statefulset = objects["StatefulSet", "test-redis"]["spec"]
                self.assertEqual(statefulset["replicas"], 3)
                pod = statefulset["template"]["spec"]
                containers = {c["name"]: c for c in pod["containers"]}
                self.assertEqual(set(containers), {"redis", "sentinel"})
                volumes = {v["name"]: v for v in pod["volumes"]}
                self.assertEqual("redis-tls" in volumes, tls)
                if tls:
                    self.assertEqual(volumes["redis-tls"]["secret"]["secretName"], "redis-sentinel-tls")
                if acl:
                    startup = objects["ConfigMap", "test-redis-startup"]["data"]["start.sh"]
                    self.assertIn('acl_user uqp-quota "$QUOTA_PASSWORD"', startup)
                    self.assertIn('acl_user uqp-discovery "$DISCOVERY_PASSWORD"', startup)
                for name, secret_env, secret_key in (("redis", "QUOTA_PASSWORD", "quota-password"),
                                                      ("sentinel", "DISCOVERY_PASSWORD", "discovery-password")):
                    container = containers[name]
                    env = {e["name"]: e for e in container["env"]}
                    self.assertEqual(env["REDIS_TLS"]["value"], str(tls).lower())
                    self.assertEqual(env["REDIS_APPLICATION_ACL"]["value"], str(acl).lower())
                    expected = {"REDIS_PASSWORD": "redis-password", "SENTINEL_PASSWORD": "sentinel-password"}
                    if acl:
                        expected[secret_env] = secret_key
                    refs = {key: e["valueFrom"]["secretKeyRef"] for key, e in env.items()
                            if "secretKeyRef" in e.get("valueFrom", {})}
                    self.assertEqual(refs, {key: {"name": "redis-sentinel-auth", "key": value}
                                            for key, value in expected.items()})
                    mounts = [m for m in container["volumeMounts"] if m["name"] == "redis-tls"]
                    self.assertEqual(mounts, [{"name": "redis-tls", "mountPath": "/run/redis-tls", "readOnly": True}]
                                     if tls else [])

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
                self.assertEqual(spec["jobTemplate"]["spec"]["activeDeadlineSeconds"], 1800)
                pod = spec["jobTemplate"]["spec"]["template"]["spec"]
                container, = pod["containers"]
                self.assertEqual(container["image"], image)
                self.assertIn("spark.driver.extraJavaOptions=-XX:+UseG1GC -XX:+ExitOnOutOfMemoryError", container["args"])
                self.assertNotIn("--reconcile-dir", container["args"])
                self.assertIn("kafka", container["args"])
                self.assertNotIn("envFrom", container)
                env = {e["name"]: e.get("valueFrom", {}) for e in container["env"]}
                self.assertEqual(env["UQP_ARCHIVE_PROFILE_PLAN"]["configMapKeyRef"],
                                 {"name": settings, "key": "UQP_ARCHIVE_PROFILE_PLAN", "optional": True})
                used = {name for name in env if name.startswith("UQP_STAGE_CPU_")}
                names = {f"UQP_STAGE_CPU_{suffix}" for suffix in ("TABLE", "CHECKPOINT", "TOPIC", "POOL")}
                self.assertEqual(used, names if stage_cpu else set())
                for name in used:
                    ref = env[name]["configMapKeyRef"]
                    self.assertEqual((ref["name"], ref["key"]), (settings, name))
                    self.assertEqual(ref.get("optional", False), name.endswith(("_TOPIC", "_POOL")))
                self.assertEqual({env[k]["secretKeyRef"]["name"] for k in ("AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY")}, {s3})
                config_volume, = [v["name"] for v in pod["volumes"] if v.get("secret", {}).get("secretName") == secret]
                self.assertIn({"name": config_volume, "mountPath": "/etc/uqp/archive", "readOnly": True}, container["volumeMounts"])
                scratch_volume = next(v for v in pod["volumes"] if v["name"] == "scratch")
                self.assertEqual(scratch_volume["emptyDir"], {"sizeLimit": "2Gi"})

        reconcile_opts = {"enabled": True, "image": image, "reconcileDir": "s3a://audit/receipts/prod"}
        reconcile_job = self.template({**self.release, "archive": reconcile_opts}, ns)["CronJob", "uqp-usage-archive"]
        reconcile_args = reconcile_job["spec"]["jobTemplate"]["spec"]["template"]["spec"]["containers"][0]["args"]
        idx = reconcile_args.index("--reconcile-dir")
        self.assertEqual(reconcile_args[idx + 1], "s3a://audit/receipts/prod")

    def test_serving_snapshot_cache_pvc_options(self):
        ns = self.release["namespace"]
        existing = self.template({**self.release, "servingSnapshotCache": {"existingClaim": "precreated-cache"}}, ns)
        self.assertNotIn(("PersistentVolumeClaim", "uqp-gateway-serving-cache"), existing)
        serving_vols = {v["name"]: v for v in existing["Deployment", SERVING]["spec"]["template"]["spec"]["volumes"]}
        self.assertEqual(serving_vols["snapshot-cache"], {"name": "snapshot-cache", "persistentVolumeClaim": {"claimName": "precreated-cache"}})

        managed = self.template({**self.release, "servingSnapshotCache": {
            "enabled": True, "storageClassName": "rwx-fast", "size": "128Mi",
        }}, ns)
        pvc = managed["PersistentVolumeClaim", "uqp-gateway-serving-cache"]
        self.assertEqual(pvc["metadata"]["namespace"], ns)
        self.assertEqual(pvc["spec"]["storageClassName"], "rwx-fast")
        self.assertEqual(pvc["spec"]["accessModes"], ["ReadWriteMany"])
        self.assertEqual(pvc["spec"]["resources"]["requests"]["storage"], "128Mi")
        managed_vols = {v["name"]: v for v in managed["Deployment", SERVING]["spec"]["template"]["spec"]["volumes"]}
        self.assertEqual(managed_vols["snapshot-cache"], {"name": "snapshot-cache", "persistentVolumeClaim": {"claimName": "uqp-gateway-serving-cache"}})

        # Cannot combine existingClaim with managed PVC sizing/storageClass.
        self.helm("template", "test-uqp", CHART, "--namespace", ns,
                  "-f", self.values({**self.release, "servingSnapshotCache": {"existingClaim": "x", "size": "128Mi"}}), ok=False)

    def test_invalid_images_namespace_and_counts_fail_rendering(self):
        ns = self.release["namespace"]
        invalid = [
            {**self.release, "images": {**self.release["images"], GATEWAY: "registry.example.org/uqp/gateway:latest"}},
            {**self.release, "namespace": "different"},
            {**self.release, "replicas": {GATEWAY: 0}},
            {**self.release, "trustedProxyCidrs": {"analytic": ["0.0.0.0/0"]}},
            {**self.release, "trustedProxyCidrs": {"serving": ["2001:db8::1/129"]}},
            {**self.release, "trustedProxyCidrs": {"analytic": ["10.1.2.3/8"]}},
            {**self.release, "archive": {"enabled": True, "image": "registry.example.org/usage:latest"}},
            {**self.release, "archive": {"enabled": False, "stageCPU": {"enabled": True}}},
            {**self.release, "redisSentinel": {"nodes": ["a:26379", "b:26379", "c:26379"]}},
            {**self.release, "redisSentinel": {"masterName": "m", "nodes": ["a:26379", "b:26379", "B.:16379"]}},
            {**self.release, "redisSentinel": {"masterName": "m", "nodes": ["a:26379", "b:26379", "c:65536"]}},
            {**self.release, "redisSentinel": {"masterName": "m", "nodes": ["a:26379", "b:26379", "c:26379"], "caConfigMap": "../ca"}},
            {**self.release, "jvmOptions": {"uqp-sql-parser": "-Xmx512m"}},
            {**self.release, "jvmOptions": {GATEWAY: "   "}},
            {**self.release, "jvmOptions": {GATEWAY: "-Xmx1g\n-Xms1g"}},
            {**self.release, "monitoring": {"interval": "invalid"}},
        ]
        for values in invalid:
            with self.subTest(values=values):
                self.helm("template", "test-uqp", CHART, "--namespace", ns, "-f", self.values(values), ok=False)

    def test_monitoring_renders_pod_monitors_and_prometheus_rule(self):
        ns = self.release["namespace"]
        opts = {
            "podMonitor": {"enabled": True},
            "prometheusRule": {"enabled": True},
            "interval": "15s",
            "labels": {"release": "kube-prometheus"},
        }
        actual = self.template({**self.release, "monitoring": opts}, ns)
        monitors = [actual.pop(("PodMonitor", name)) for name in ("uqp-gateway", "uqp-console", "uqp-adapters", "uqp-usage-meter")]
        alert_rule = actual.pop(("PrometheusRule", "uqp-alerts"))
        self.assert_base_equal(actual, indexed(render(self.release)))
        for mon in monitors:
            self.assertEqual(mon["metadata"]["namespace"], ns)
            self.assertEqual(mon["metadata"]["labels"]["release"], "kube-prometheus")
            self.assertEqual(mon["spec"]["podMetricsEndpoints"][0]["interval"], "15s")
        console_mon = next(m for m in monitors if m["metadata"]["name"] == "uqp-console")
        self.assertEqual(console_mon["spec"]["podMetricsEndpoints"][0]["scheme"], "https")
        self.assertEqual(console_mon["spec"]["podMetricsEndpoints"][0]["path"], "/metrics")
        self.assertEqual(console_mon["spec"]["podMetricsEndpoints"][0]["tlsConfig"], {"insecureSkipVerify": True})
        for verified_tls in (
            {"caConfigMap": "uqp-ca-bundle"},
            {"insecureSkipVerify": False, "caConfigMap": "uqp-ca-bundle"},
        ):
            with self.subTest(consoleTls=verified_tls):
                verified_opts = {**opts, "podMonitor": {"enabled": True, "consoleTls": verified_tls}}
                verified_mon = self.template({**self.release, "monitoring": verified_opts}, ns)["PodMonitor", "uqp-console"]
                self.assertEqual(verified_mon["spec"]["podMetricsEndpoints"][0]["tlsConfig"], {
                    "insecureSkipVerify": False,
                    "serverName": f"uqp-console.{ns}.svc",
                    "ca": {"configMap": {"name": "uqp-ca-bundle", "key": "ca.crt"}},
                })
        self.assertEqual(alert_rule["metadata"]["namespace"], ns)
        self.assertEqual(alert_rule["metadata"]["labels"]["release"], "kube-prometheus")
        rules = {r["alert"]: r["expr"] for r in alert_rule["spec"]["groups"][0]["rules"]}
        self.assertIn("UqpConsoleDatabaseDown", rules)
        self.assertIn("uqp_console_db_ready", rules["UqpConsoleDatabaseDown"])
        self.assertIn("UqpUsageMeterRedisRetries", rules)
        self.assertIn("uqp_usage_meter_redis_retries_total", rules["UqpUsageMeterRedisRetries"])
        self.assertIn("UqpUsageMeterErrors", rules)
        self.assertIn("uqp_usage_meter_processed_total", rules["UqpUsageMeterErrors"])

    def test_dedicated_gateways_render_isolated_workloads_policies_and_monitoring(self):
        ns = self.release["namespace"]
        overlay = yaml.safe_load((HERE / "redis-sentinel.example.yaml").read_text(encoding="utf-8"))
        overlay["redisSentinel"]["caConfigMap"] = "acme-redis-ca"
        analytic_gw = {
            "name": "acme-bi",
            "tenant": "acme",
            "mode": "analytic",
            "replicas": 2,
            "resources": {"requests": {"cpu": "3", "memory": "6Gi"}, "limits": {"memory": "6Gi"}},
            "nodeSelector": {"uqp.io/pool": "acme-dedicated"},
            "tolerations": [{"key": "dedicated", "operator": "Equal", "value": "acme", "effect": "NoSchedule"}],
            "affinity": {"nodeAffinity": {"requiredDuringSchedulingIgnoredDuringExecution": {
                "nodeSelectorTerms": [{"matchExpressions": [{"key": "zone", "operator": "In", "values": ["us-east-1a"]}]}],
            }}},
            "tlsSecret": "acme-gateway-tls",
            "trustedProxyCidrs": ["192.0.2.0/24"],
            "clientNamespaceLabels": {"uqp.io/tenant": "acme", "env": "prod"},
        }
        serving_gw = {
            "name": "beta-api",
            "tenant": "beta_team",
            "mode": "serving",
            "replicas": 1,
            "jvmOptions": "-XX:InitialRAMPercentage=60.0 -XX:MaxRAMPercentage=60.0",
        }
        values = {
            **self.release,
            **copy.deepcopy(overlay),
            "redisRequireReplicaAck": True,
            "imagePullSecrets": ["registry-only"],
            "trustedProxyCidrs": {"analytic": ["198.51.100.0/24"], "serving": ["2001:db8::/48"]},
            "servingSnapshotCache": {"enabled": True},
            "monitoring": {"podMonitor": {"enabled": True}},
            "dedicatedGateways": [analytic_gw, serving_gw],
        }
        self.helm("lint", CHART, "--strict", "--namespace", ns, "-f", self.values(values))
        actual = self.template(values, ns)

        # --- Dedicated analytic gateway (replicas=2) ---
        a_app = "uqp-gateway-acme-bi"
        a_cm_name = f"{a_app}-config"
        a_cm = actual["ConfigMap", a_cm_name]
        self.assertEqual(a_cm["metadata"]["namespace"], ns)
        self.assertEqual(a_cm["metadata"]["labels"], {
            "app": a_app, "uqp.io/gateway-mode": "analytic", "uqp.io/owner-tenant": "acme",
        })
        a_cfg_text = a_cm["data"]["config.yaml"]
        a_cfg = yaml.safe_load(a_cfg_text)
        a_cfg_expanded = yaml.safe_load(re.sub(r"\$\{ENV:\w+}", lambda _: 'synthetic: # [quoted]"', a_cfg_text))
        self.assertEqual(a_cfg["serverConfig"]["uqp.mode"], "analytic")
        self.assertEqual(a_cfg["serverConfig"]["uqp.owner-tenant"], "acme")
        self.assertEqual(a_cfg_expanded["serverConfig"]["uqp.owner-tenant"], "acme")
        self.assertEqual(a_cfg["serverConfig"]["uqp.access.trusted-proxy-cidrs"], "192.0.2.0/24")
        self.assertEqual(a_cfg["serverConfig"]["uqp.redis.require-replica-ack"], "true")

        a_dep = actual["Deployment", a_app]
        self.assertEqual(a_dep["metadata"]["namespace"], ns)
        self.assertEqual(a_dep["metadata"]["labels"], {
            "app": a_app, "uqp.io/gateway-mode": "analytic", "uqp.io/owner-tenant": "acme",
        })
        self.assertEqual(a_dep["spec"]["replicas"], 2)
        self.assertEqual(a_dep["spec"]["selector"]["matchLabels"], {"app": a_app})
        a_pod_meta = a_dep["spec"]["template"]["metadata"]
        self.assertEqual(a_pod_meta["labels"], {
            "app": a_app, "uqp.io/gateway-mode": "analytic", "uqp.io/owner-tenant": "acme",
        })
        self.assertEqual(
            a_pod_meta["annotations"]["checksum/uqp-gateway-config"],
            hashlib.sha256(a_cfg_text.encode()).hexdigest(),
        )
        a_pod = a_dep["spec"]["template"]["spec"]
        self.assertEqual(a_pod["nodeSelector"], analytic_gw["nodeSelector"])
        self.assertEqual(a_pod["tolerations"], analytic_gw["tolerations"])
        self.assertEqual(a_pod["affinity"], analytic_gw["affinity"])
        self.assertEqual(a_pod["imagePullSecrets"], [{"name": "registry-only"}])
        self.assertEqual(a_pod["topologySpreadConstraints"][0]["labelSelector"]["matchLabels"], {"app": a_app})
        a_vols = {v["name"]: v for v in a_pod["volumes"]}
        self.assertEqual(a_vols["config"]["configMap"]["name"], a_cm_name)
        self.assertEqual(a_vols["tls"]["secret"]["secretName"], "acme-gateway-tls")
        self.assertEqual(a_vols["redis-ca"]["configMap"]["name"], overlay["redisSentinel"]["caConfigMap"])
        a_container, = a_pod["containers"]
        self.assertEqual(a_container["image"], self.release["images"][GATEWAY])
        self.assertEqual(a_container["resources"]["requests"], {"cpu": "3", "memory": "6Gi"})
        self.assertEqual(a_container["resources"]["limits"], {"cpu": "4", "memory": "6Gi"})
        a_env = {e["name"]: e for e in a_container["env"]}
        self.assertEqual(a_env["UQP_REDIS_SENTINEL_MASTER"]["value"], overlay["redisSentinel"]["masterName"])
        self.assertEqual(a_env["UQP_REDIS_CA_FILE"]["value"], "/etc/uqp/redis-ca/ca.crt")

        a_svc = actual["Service", a_app]
        self.assertEqual(a_svc["metadata"]["namespace"], ns)
        self.assertEqual(a_svc["metadata"]["labels"]["app"], a_app)
        self.assertEqual(a_svc["spec"]["selector"], {"app": a_app})

        a_pdb = actual["PodDisruptionBudget", a_app]
        self.assertEqual(a_pdb["metadata"]["namespace"], ns)
        self.assertEqual(a_pdb["metadata"]["labels"], {
            "app": a_app, "uqp.io/gateway-mode": "analytic", "uqp.io/owner-tenant": "acme",
        })
        self.assertEqual(a_pdb["spec"]["selector"]["matchLabels"], {"app": a_app})

        a_np = actual["NetworkPolicy", a_app]
        self.assertEqual(a_np["metadata"]["namespace"], ns)
        self.assertEqual(a_np["spec"]["podSelector"]["matchLabels"], {"app": a_app})
        self.assertEqual(a_np["spec"]["policyTypes"], ["Ingress"])
        self.assertNotIn("egress", a_np["spec"])
        a_https_rule = next(r for r in a_np["spec"]["ingress"] if any(p["port"] == 8443 for p in r["ports"]))
        self.assertIn({"namespaceSelector": {"matchLabels": {"uqp.io/tenant": "acme", "env": "prod"}}}, a_https_rule["from"])
        self.assertNotIn({"namespaceSelector": {"matchLabels": {"uqp.io/analytic-client": "true"}}}, a_https_rule["from"])
        a_metrics_rule = next(r for r in a_np["spec"]["ingress"] if any(p["port"] == 9404 for p in r["ports"]))
        self.assertEqual(a_metrics_rule["from"], [{"namespaceSelector": {"matchLabels": {"uqp.io/monitoring-client": "true"}}}])

        # --- Dedicated serving gateway (replicas=1) ---
        s_app = "uqp-gateway-beta-api"
        s_cm_name = f"{s_app}-config"
        s_cm = actual["ConfigMap", s_cm_name]
        self.assertEqual(s_cm["metadata"]["namespace"], ns)
        self.assertEqual(s_cm["metadata"]["labels"], {
            "app": s_app, "uqp.io/gateway-mode": "serving", "uqp.io/owner-tenant": "beta_team",
        })
        s_cfg_text = s_cm["data"]["config.yaml"]
        s_cfg = yaml.safe_load(s_cfg_text)
        self.assertEqual(s_cfg["serverConfig"]["uqp.mode"], "serving")
        self.assertEqual(s_cfg["serverConfig"]["uqp.owner-tenant"], "beta_team")
        # Inherits shared serving trustedProxyCidrs when not overridden per gateway.
        self.assertEqual(s_cfg["serverConfig"]["uqp.access.trusted-proxy-cidrs"], "2001:db8::/48")
        self.assertNotIn("uqp.redis.require-replica-ack", s_cfg["serverConfig"])

        # PDB must NOT be emitted for replicas=1.
        self.assertNotIn(("PodDisruptionBudget", s_app), actual)

        s_dep = actual["Deployment", s_app]
        self.assertEqual(s_dep["spec"]["replicas"], 1)
        self.assertEqual(s_dep["spec"]["selector"]["matchLabels"], {"app": s_app})
        self.assertEqual(s_dep["spec"]["template"]["metadata"]["labels"], {
            "app": s_app, "uqp.io/gateway-mode": "serving", "uqp.io/owner-tenant": "beta_team",
        })
        self.assertEqual(
            s_dep["spec"]["template"]["metadata"]["annotations"]["checksum/uqp-gateway-config"],
            hashlib.sha256(s_cfg_text.encode()).hexdigest(),
        )
        s_pod = s_dep["spec"]["template"]["spec"]
        self.assertNotIn("nodeSelector", s_pod)
        self.assertNotIn("tolerations", s_pod)
        self.assertNotIn("affinity", s_pod)
        self.assertEqual(s_pod["topologySpreadConstraints"][0]["labelSelector"]["matchLabels"], {"app": s_app})
        s_vols = {v["name"]: v for v in s_pod["volumes"]}
        self.assertEqual(s_vols["config"]["configMap"]["name"], s_cm_name)
        self.assertEqual(s_vols["tls"]["secret"]["secretName"], "uqp-gateway-tls")
        # Dedicated serving gateway keeps its own emptyDir snapshot-cache (does not share the shared PVC).
        self.assertIn("emptyDir", s_vols["snapshot-cache"])
        self.assertNotIn("persistentVolumeClaim", s_vols["snapshot-cache"])
        s_container, = s_pod["containers"]
        s_env = {e["name"]: e for e in s_container["env"]}
        self.assertEqual(s_env["JAVA_TOOL_OPTIONS"]["value"], serving_gw["jvmOptions"])

        s_svc = actual["Service", s_app]
        self.assertEqual(s_svc["metadata"]["labels"]["app"], s_app)
        self.assertEqual(s_svc["spec"]["selector"], {"app": s_app})

        s_np = actual["NetworkPolicy", s_app]
        self.assertEqual(s_np["spec"]["podSelector"]["matchLabels"], {"app": s_app})
        s_https_rule = next(r for r in s_np["spec"]["ingress"] if any(p["port"] == 8443 for p in r["ports"]))
        self.assertEqual(s_https_rule["from"], [{"namespaceSelector": {"matchLabels": {"uqp.io/serving-client": "true"}}}])

        # --- Shared NetworkPolicies allow the appropriate dedicated pods ---
        for np_name, port in (("uqp-sql-parser", 8090), ("uqp-db-adapter-analytic", 8080), ("uqp-spark-adapter", 8080)):
            np = actual["NetworkPolicy", np_name]
            rule = next(r for r in np["spec"]["ingress"] if any(p["port"] == port for p in r["ports"]))
            self.assertIn({"podSelector": {"matchLabels": {"app": a_app}}}, rule["from"], np_name)
            self.assertNotIn({"podSelector": {"matchLabels": {"app": s_app}}}, rule["from"], np_name)
            if np_name != "uqp-sql-parser":
                mon_rule = next(r for r in np["spec"]["ingress"] if any(p["port"] == 8090 for p in r["ports"]))
                self.assertEqual(mon_rule["from"], [{"namespaceSelector": {"matchLabels": {"uqp.io/monitoring-client": "true"}}}])

        for np_name, port in (("uqp-console", 8443), ("uqp-db-adapter-serving", 8080)):
            np = actual["NetworkPolicy", np_name]
            rule = next(r for r in np["spec"]["ingress"] if any(p["port"] == port for p in r["ports"]))
            self.assertIn({"podSelector": {"matchLabels": {"app": s_app}}}, rule["from"], np_name)
            self.assertNotIn({"podSelector": {"matchLabels": {"app": a_app}}}, rule["from"], np_name)
            if np_name == "uqp-db-adapter-serving":
                mon_rule = next(r for r in np["spec"]["ingress"] if any(p["port"] == 8090 for p in r["ports"]))
                self.assertEqual(mon_rule["from"], [{"namespaceSelector": {"matchLabels": {"uqp.io/monitoring-client": "true"}}}])

        # --- Shared gateway ConfigMaps do NOT get uqp.owner-tenant ---
        for shared_cm in ("uqp-gateway-analytic-config", "uqp-gateway-serving-config"):
            shared_cfg = yaml.safe_load(actual["ConfigMap", shared_cm]["data"]["config.yaml"])
            self.assertNotIn("uqp.owner-tenant", shared_cfg["serverConfig"])

        # --- PodMonitor uqp-gateway includes both dedicated gateway app names ---
        gw_mon = actual["PodMonitor", "uqp-gateway"]
        expr, = gw_mon["spec"]["selector"]["matchExpressions"]
        self.assertEqual(expr["values"], ["uqp-gateway", "uqp-gateway-serving", a_app, s_app])

        # --- Same tenant across analytic + serving modes succeeds; explicit empty trustedProxyCidrs clears inheritance ---
        same_tenant = self.template({
            **self.release,
            "trustedProxyCidrs": {"analytic": ["198.51.100.0/24"], "serving": ["2001:db8::/48"]},
            "dedicatedGateways": [
                {"name": "acme-a", "tenant": "acme", "mode": "analytic", "trustedProxyCidrs": []},
                {"name": "acme-s", "tenant": "acme", "mode": "serving"},
            ],
        }, ns)
        acme_a_cfg = yaml.safe_load(same_tenant["ConfigMap", "uqp-gateway-acme-a-config"]["data"]["config.yaml"])
        self.assertNotIn("uqp.access.trusted-proxy-cidrs", acme_a_cfg["serverConfig"])
        self.assertEqual(same_tenant["Deployment", "uqp-gateway-acme-a"]["spec"]["replicas"], 2)
        self.assertIn(("PodDisruptionBudget", "uqp-gateway-acme-a"), same_tenant)

    def test_dedicated_gateways_reject_invalid_schema_and_duplicates(self):
        ns = self.release["namespace"]
        invalid_cases = [
            # Reserved / forbidden values
            [{"name": "acme-a", "tenant": "public", "mode": "analytic"}],
            [{"name": "serving", "tenant": "acme", "mode": "serving"}],
            [{"name": "analytic", "tenant": "acme", "mode": "analytic"}],
            # Duplicate name
            [
                {"name": "dup-gw", "tenant": "acme", "mode": "analytic"},
                {"name": "dup-gw", "tenant": "beta", "mode": "serving"},
            ],
            # Duplicate (tenant, mode)
            [
                {"name": "acme-1", "tenant": "acme", "mode": "analytic"},
                {"name": "acme-2", "tenant": "acme", "mode": "analytic"},
            ],
            # Schema validation edge cases
            [{"name": "acme-a", "tenant": "acme", "mode": "invalid"}],
            [{"name": "acme-a", "tenant": "acme", "mode": "analytic", "replicas": 0}],
            [{"name": "acme-a", "tenant": "acme", "mode": "analytic", "clientNamespaceLabels": {}}],
            [{"name": "acme-a", "tenant": "acme", "mode": "analytic", "trustedProxyCidrs": ["0.0.0.0/0"]}],
            [{"name": "acme-a", "tenant": "acme", "mode": "analytic", "trustedProxyCidrs": ["10.1.2.3/8"]}],
            [{"name": "acme-a", "tenant": "acme", "mode": "analytic", "unknownField": True}],
            [{"name": "UpperCase", "tenant": "acme", "mode": "analytic"}],
        ]
        for dedicated in invalid_cases:
            with self.subTest(dedicatedGateways=dedicated):
                self.helm(
                    "template", "test-uqp", CHART, "--namespace", ns,
                    "-f", self.values({**self.release, "dedicatedGateways": dedicated}),
                    ok=False,
                )

        # Runtime template validation also catches reserved names / public tenant when schema validation is skipped.
        for dedicated in (
            [{"name": "serving", "tenant": "acme", "mode": "serving"}],
            [{"name": "analytic", "tenant": "acme", "mode": "analytic"}],
            [{"name": "acme-a", "tenant": "public", "mode": "analytic"}],
        ):
            with self.subTest(skip_schema=dedicated):
                self.helm(
                    "template", "test-uqp", CHART, "--namespace", ns, "--skip-schema-validation",
                    "-f", self.values({**self.release, "dedicatedGateways": dedicated}),
                    ok=False,
                )


if __name__ == "__main__":
    unittest.main()
