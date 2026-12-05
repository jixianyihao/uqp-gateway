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
        self.assert_base_equal(self.template(config, ns), expected)
        self.assert_base_equal(self.template(config, ns, package), expected)

    def test_namespaces_replicas_proxies_and_per_workload_resources(self):
        ns = "team-warehouse"
        self.release.update(namespace=ns, trustedProxyCidrs={"analytic": ["192.0.2.0/24"], "serving": ["2001:db8::/48"]},
                            redisRequireReplicaAck=True)
        self.release["replicas"].update({GATEWAY: 3, DB_ANALYTIC: 1})
        expected = indexed(render(self.release))
        resource_limits = {"requests": {"cpu": "375m"}, "limits": {"memory": "2Gi"}}
        config = {**self.release, "resources": {GATEWAY: resource_limits}, "imagePullSecrets": ["registry-only"]}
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

    def test_sentinel_example_and_system_trust_match_the_standalone_renderer(self):
        overlay = yaml.safe_load((HERE / "redis-sentinel.example.yaml").read_text(encoding="utf-8"))
        for with_ca in (True, False):
            with self.subTest(with_ca=with_ca):
                release = {**self.release, **copy.deepcopy(overlay)}
                if not with_ca:
                    del release["redisSentinel"]["caConfigMap"]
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
        ]
        for values in invalid:
            with self.subTest(values=values):
                self.helm("template", "test-uqp", CHART, "--namespace", ns, "-f", self.values(values), ok=False)


if __name__ == "__main__":
    unittest.main()
