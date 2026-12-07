import copy
import hashlib
import re
import unittest

import yaml

from render import (
    CONSOLE, DB_ANALYTIC, DB_SERVING, GATEWAY, IMAGES, JVM_WORKLOADS, METER, PARSER,
    PRODUCTION_ENV, PRODUCTION_RESOURCES, SERVING, SPARK, render,
)


class ProductionRendering(unittest.TestCase):
    def setUp(self):
        self.release = {"namespace": "warehouse", "images": {
            name: "registry.example.org/team/" + name + "@sha256:" + hashlib.sha256(name.encode()).hexdigest()
            for name in IMAGES
        }}
        self.objects = {(obj["kind"], obj["metadata"]["name"]): obj for obj in render(self.release)}

    def test_only_application_workloads_are_included(self):
        self.assertEqual({kind for kind, _ in self.objects},
                         {"Deployment", "Service", "NetworkPolicy", "ConfigMap", "PodDisruptionBudget"})
        workloads = {name: obj for (kind, name), obj in self.objects.items() if kind == "Deployment"}
        self.assertEqual(set(workloads), {GATEWAY, SERVING, SPARK, DB_ANALYTIC, DB_SERVING, "uqp-console", METER, PARSER})
        self.assertEqual(set(workloads), {name for kind, name in self.objects if kind == "NetworkPolicy"})
        self.assertEqual({obj["metadata"]["namespace"] for obj in self.objects.values()}, {"warehouse"})
        for obj in workloads.values():
            pod = obj["spec"]["template"]["spec"]
            self.assertIn(pod["containers"][0]["image"], self.release["images"].values())
            self.assertFalse(any("persistentVolumeClaim" in volume for volume in pod.get("volumes", [])))
        manifest = yaml.safe_dump(list(self.objects.values()))
        for literal in (":local", "mock-enterprise", "vip_admin", "uqp-client", "trino-local", ".uqp.svc.cluster.local",
                        "uqp-gateway-serving-seed", "sslmode=disable", "redis://default:"):
            self.assertNotIn(literal, manifest)
        console = workloads["uqp-console"]["spec"]["template"]["spec"]["containers"][0]
        self.assertIn({"name": "UQP_SEED_DEMO", "value": "false"}, console["env"])
        self.assertEqual(console["readinessProbe"]["httpGet"], {"scheme": "HTTPS", "port": 8443, "path": "/readyz"})
        self.assertGreater(console["readinessProbe"]["timeoutSeconds"], 11)
        self.assertEqual(console["livenessProbe"]["httpGet"], {"scheme": "HTTPS", "port": 8443, "path": "/healthz"})
        meter = workloads["uqp-usage-meter"]["spec"]["template"]["spec"]["containers"][0]
        self.assertEqual(meter["readinessProbe"]["httpGet"], {"port": 8081, "path": "/readyz"})

    def test_adapter_deployments_and_redis_consumers(self):
        consumers = {GATEWAY: "uri", METER: "uri"}
        for (kind, name), workload in self.objects.items():
            if kind != "Deployment":
                continue
            env = {v["name"]: v for v in workload["spec"]["template"]["spec"]["containers"][0]["env"]}
            self.assertEqual("UQP_REDIS_URI" in env, name in consumers, name)
            self.assertFalse(any(k.startswith("UQP_REDIS_SENTINEL_") or k == "UQP_REDIS_CA_FILE" for k in env))
            self.assertNotIn("UQP_REDIS_PASSWORD", env)
            if name in consumers:
                self.assertEqual(env["UQP_REDIS_URI"]["valueFrom"],
                                 {"secretKeyRef": {"name": "uqp-redis-secret", "key": consumers[name]}})
        for group in (DB_ANALYTIC, DB_SERVING, SPARK):
            spec = self.objects["Deployment", group]["spec"]
            service = self.objects["Service", group]["spec"]
            env = {v["name"]: v for v in spec["template"]["spec"]["containers"][0]["env"]}
            self.assertEqual(spec["strategy"]["rollingUpdate"], {"maxUnavailable": 0, "maxSurge": 1})
            self.assertEqual(env["UQP_PRE_DRAIN_GRACE_SEC"]["value"], "10")
            self.assertEqual(spec["selector"]["matchLabels"], service["selector"])
            self.assertEqual(service["selector"], {"app": group, "uqp.io/adapter-controller": "deployment"})
            self.assertTrue(service["publishNotReadyAddresses"])
            self.assertEqual(service["clusterIP"], "None")
            self.assertEqual(service["selector"], spec["template"]["metadata"]["labels"])
            self.assertNotIn("podManagementPolicy", spec)
            self.assertNotIn("serviceName", spec)

    def test_sentinel_credentials_and_ca_are_scoped_to_analytic_gateway_and_meter(self):
        nodes = [f"redis-{i}.internal:26379" for i in range(3)]
        consumers = {GATEWAY, METER}
        for ca in ({}, {"caConfigMap": "team-redis-ca"}):
            sentinel = {"masterName": "team-master", "nodes": nodes, **ca}
            objects = render({**self.release, "redisSentinel": sentinel})
            for obj in (o for o in objects if o["kind"] == "Deployment"):
                pod = obj["spec"]["template"]["spec"]
                container, = pod["containers"]
                env = {e["name"]: e for e in container["env"]}
                name = obj["metadata"]["name"]
                if name in consumers:
                    self.assertEqual(env["UQP_REDIS_SENTINEL_NODES"]["value"], ",".join(nodes))
                    self.assertEqual(env["UQP_REDIS_SENTINEL_MASTER"]["value"], "team-master")
                    for suffix in ("USER", "PASSWORD"):
                        self.assertEqual(env["UQP_REDIS_SENTINEL_" + suffix]["valueFrom"],
                                         {"secretKeyRef": {"name": "uqp-redis-secret", "key": "sentinel-" + suffix.lower()}})
                    base = self.objects["Deployment", name]["spec"]["template"]["spec"]["containers"][0]["env"]
                    self.assertEqual(env["UQP_REDIS_URI"], next(e for e in base if e["name"] == "UQP_REDIS_URI"))
                else:
                    self.assertFalse(any(k.startswith("UQP_REDIS_SENTINEL_") for k in env))
                ca_volumes = [v for v in pod["volumes"] if v["name"] == "redis-ca"]
                ca_mounts = [m for m in container.get("volumeMounts", []) if m["name"] == "redis-ca"]
                if ca and name in consumers:
                    self.assertEqual(env["UQP_REDIS_CA_FILE"]["value"], "/etc/uqp/redis-ca/ca.crt")
                    self.assertEqual(ca_volumes, [{"name": "redis-ca", "configMap": {
                        "name": "team-redis-ca", "items": [{"key": "ca.crt", "path": "ca.crt"}]}}])
                    self.assertEqual(ca_mounts, [{"name": "redis-ca", "mountPath": "/etc/uqp/redis-ca", "readOnly": True}])
                else:
                    self.assertNotIn("UQP_REDIS_CA_FILE", env)
                    self.assertEqual((ca_volumes, ca_mounts), ([], []))

    def test_sentinel_settings_reject_incomplete_or_ambiguous_deployments(self):
        nodes = ["redis-0:26379", "redis-1:26379", "redis-2:26379"]
        for cfg in (None, {"nodes": nodes}, {"masterName": "m"}, {"masterName": "m", "nodes": nodes[:2]},
                    {"masterName": "", "nodes": nodes}, {"masterName": "m", "nodes": [*nodes[:2], "REDIS-1.:26400"]},
                    {"masterName": "m", "nodes": [*nodes[:2], "redis-2:99999"]},
                    {"masterName": "m", "nodes": nodes, "caConfigMap": "../ca"}):
            with self.subTest(config=cfg), self.assertRaises(ValueError):
                render({**self.release, "redisSentinel": cfg})

    def test_meter_can_subscribe_to_recovery_and_audit_topics(self):
        for (kind, name), workload in self.objects.items():
            if kind != "Deployment":
                continue
            container, = workload["spec"]["template"]["spec"]["containers"]
            topics = [entry for entry in container["env"] if entry["name"] == "UQP_KAFKA_TOPICS"]
            expected = [{"name": "UQP_KAFKA_TOPICS", "valueFrom": {"configMapKeyRef": {
                "name": "uqp-production-settings", "key": "UQP_KAFKA_TOPICS", "optional": True}}}]
            self.assertEqual(topics, expected if name == METER else [])

    def test_replica_defaults_overrides_and_disruption_budgets(self):
        overrides = {GATEWAY: 3, DB_ANALYTIC: 1}
        for counts in ({}, overrides):
            with self.subTest(counts=counts):
                objects = render({**self.release, "replicas": counts}) if counts else list(self.objects.values())
                workloads = [obj for obj in objects if obj["kind"] == "Deployment"]
                budgets = {obj["metadata"]["name"]: obj for obj in objects if obj["kind"] == "PodDisruptionBudget"}
                for workload in workloads:
                    name = workload["metadata"]["name"]
                    spec = workload["spec"]
                    self.assertEqual(spec["replicas"], counts.get(name, 2))
                    self.assertEqual(spec["template"]["spec"]["topologySpreadConstraints"], [{
                        "maxSkew": 1, "topologyKey": "kubernetes.io/hostname", "whenUnsatisfiable": "ScheduleAnyway",
                        "labelSelector": spec["selector"],
                    }])
                    if spec["replicas"] == 1:
                        self.assertNotIn(name, budgets)
                    else:
                        budget = budgets.pop(name)
                        self.assertEqual(budget["apiVersion"], "policy/v1")
                        self.assertEqual(budget["metadata"]["namespace"], "warehouse")
                        self.assertEqual(budget["spec"], {"selector": spec["selector"], "maxUnavailable": 1})
                self.assertFalse(budgets)

    def test_replica_input_requires_known_names_and_positive_integer_counts(self):
        for counts in ([], None, {"typo": 2}, *({SERVING: n} for n in (0, -1, True, "2", 1.5, 2**31))):
            with self.subTest(counts=counts), self.assertRaises(ValueError):
                render({**self.release, "replicas": counts})

    def test_replica_ack_is_optional_and_applies_to_analytic_gateway_and_meter(self):
        key = "uqp.redis.require-replica-ack"
        for enabled in (True, False):
            objects = render({**self.release, "redisRequireReplicaAck": enabled})
            for obj in objects:
                if obj["kind"] == "ConfigMap":
                    server = yaml.safe_load(obj["data"]["config.yaml"])["serverConfig"]
                    expected = "true" if enabled and server["uqp.mode"] == "analytic" else None
                    self.assertEqual(server.get(key), expected)
                if obj["kind"] == "Deployment":
                    container, = obj["spec"]["template"]["spec"]["containers"]
                    entries = [e for e in container["env"] if e["name"] == "UQP_REDIS_REQUIRE_REPLICA_ACK"]
                    expected = [{"name": "UQP_REDIS_REQUIRE_REPLICA_ACK", "value": "true"}]
                    self.assertEqual(entries, expected if enabled and obj["metadata"]["name"] == METER else [])
        for invalid in ("true", 1, None):
            with self.subTest(invalid=invalid), self.assertRaisesRegex(ValueError, "must be a boolean"):
                render({**self.release, "redisRequireReplicaAck": invalid})

    def test_gateway_configuration_and_mounted_properties(self):
        for name, mode in ((GATEWAY, "analytic"), (SERVING, "serving")):
            content = self.objects["ConfigMap", "uqp-gateway-" + mode + "-config"]["data"]["config.yaml"]
            pod = self.objects["Deployment", name]["spec"]["template"]["spec"]
            names = {v["name"] for v in pod["containers"][0]["env"]}
            placeholders = set(re.findall(r"\$\{ENV:(\w+)}", content))
            self.assertLessEqual(placeholders, names)
            # Match the launcher's substitution order, including otherwise significant YAML punctuation.
            punctuation = 'P@ss: # [a]"\\'
            config = yaml.safe_load(re.sub(r"\$\{ENV:\w+}", lambda _: punctuation, content))
            server = config["serverConfig"]
            self.assertNotIn("uqp.redis.require-replica-ack", server)
            self.assertEqual(server["uqp.kafka.client-config-file"], "/etc/uqp/kafka/client.properties")
            if mode == "analytic":
                self.assertEqual(server["uqp.redis.uri"], punctuation)
                self.assertEqual(config["dataStore"]["password"], punctuation)
                self.assertNotIn("uqp.serving.trino-protocol.require-single-coordinator", server)
            else:
                self.assertNotIn("uqp.redis.uri", server)
                self.assertEqual(server["uqp.serving.trino-protocol.require-single-coordinator"], "true")
                self.assertNotIn("uqp.serving.snapshot-fallback-file", server)
                self.assertNotIn("dataStore", config)
                cache = next(v for v in pod["volumes"] if v["name"] == "snapshot-cache")
                self.assertIn("emptyDir", cache)
        for name in (GATEWAY, SERVING, DB_ANALYTIC, DB_SERVING, SPARK, METER):
            container = self.objects["Deployment", name]["spec"]["template"]["spec"]["containers"][0]
            self.assertTrue(any(m["mountPath"] == "/etc/uqp/kafka" and m["readOnly"] for m in container["volumeMounts"]))

    def test_spark_tls_can_use_the_existing_ca_bundle(self):
        pod = self.objects["Deployment", SPARK]["spec"]["template"]["spec"]
        container, = pod["containers"]
        self.assertIn({"name": "UQP_SPARK_CA_FILE", "valueFrom": {"configMapKeyRef": {
            "name": "uqp-production-settings", "key": "UQP_SPARK_CA_FILE", "optional": True}}}, container["env"])
        self.assertIn({"name": "spark-ca", "mountPath": "/etc/uqp/ca", "readOnly": True}, container["volumeMounts"])
        self.assertIn({"name": "spark-ca", "configMap": {"name": "uqp-ca-bundle", "optional": True}}, pod["volumes"])

    def test_only_engine_adapters_can_use_the_independent_receipt_token(self):
        for (kind, name), obj in self.objects.items():
            if kind != "Deployment":
                continue
            pod = obj["spec"]["template"]["spec"]
            volumes = {v["name"]: v for v in pod.get("volumes", [])}
            adapter = name in {SPARK, DB_ANALYTIC, DB_SERVING}
            self.assertEqual("usage-receipt-token" in volumes, adapter)
            if adapter:
                self.assertTrue(volumes["usage-receipt-token"]["secret"]["optional"])
                container, = pod["containers"]
                env = {v["name"]: v for v in container["env"]}
                self.assertTrue(env["UQP_USAGE_RECEIPT_URL"]["valueFrom"]["configMapKeyRef"]["optional"])
                self.assertEqual(env["UQP_USAGE_RECEIPT_TOKEN_FILE"]["value"], "/etc/uqp/usage-receipt/token")
                if name in {DB_ANALYTIC, DB_SERVING}:
                    self.assertTrue(env["UQP_JDBC_RESOURCE_TRACE_ENABLED"]["valueFrom"]["configMapKeyRef"]["optional"])
                else:
                    self.assertNotIn("UQP_JDBC_RESOURCE_TRACE_ENABLED", env)

    def test_query_paths_are_separate(self):
        def peers(app, port):
            rules = self.objects["NetworkPolicy", app]["spec"]["ingress"]
            return [p for rule in rules if rule["ports"][0]["port"] == port for p in rule["from"]]

        for app, port, gateway in ((PARSER, 8090, GATEWAY), (DB_ANALYTIC, 8080, GATEWAY),
                                    (SPARK, 8080, GATEWAY), (DB_SERVING, 8080, SERVING)):
            self.assertEqual(peers(app, port), [{"podSelector": {"matchLabels": {"app": gateway}}}])
        for app, peer_name in ((GATEWAY, "analytic"), (SERVING, "serving")):
            self.assertEqual([p["namespaceSelector"] for p in peers(app, 8443) if "namespaceSelector" in p],
                             [{"matchLabels": {f"uqp.io/{peer_name}-client": "true"}}])

    def test_adapter_metrics_are_scraped_on_a_monitoring_only_pod_port(self):
        monitoring = {"namespaceSelector": {"matchLabels": {"uqp.io/monitoring-client": "true"}}}
        for app, gateway in ((DB_ANALYTIC, GATEWAY), (DB_SERVING, SERVING), (SPARK, GATEWAY)):
            with self.subTest(app=app):
                pod = self.objects["Deployment", app]["spec"]["template"]
                annotations = pod["metadata"]["annotations"]
                self.assertEqual(annotations["prometheus.io/scrape"], "true")
                self.assertEqual(annotations["prometheus.io/path"], "/metrics")
                self.assertEqual(annotations["prometheus.io/port"], "8090")
                container, = pod["spec"]["containers"]
                self.assertEqual({p["name"]: p["containerPort"] for p in container["ports"]},
                                 {"http": 8080, "metrics": 8090})
                self.assertIn({"name": "UQP_METRICS_PORT", "value": "8090"}, container["env"])
                self.assertEqual(container["readinessProbe"]["httpGet"]["port"], 8080)
                self.assertEqual(self.objects["Service", app]["spec"]["ports"],
                                 [{"port": 8080, "targetPort": 8080, "name": "http"}])
                policy = self.objects["NetworkPolicy", app]["spec"]
                self.assertEqual(policy["podSelector"], {"matchLabels": {"app": app}})
                self.assertCountEqual(policy["ingress"], [
                    {"from": [{"podSelector": {"matchLabels": {"app": gateway}}}],
                     "ports": [{"port": 8080, "protocol": "TCP"}]},
                    {"from": [monitoring], "ports": [{"port": 8090, "protocol": "TCP"}]},
                ])

    def test_rejects_unsafe_or_incomplete_inputs(self):
        for image in ("uqp-gateway:latest", "registry.example.org/gateway@sha256:1234"):
            bad = copy.deepcopy(self.release)
            bad["images"][GATEWAY] = image
            with self.subTest(image=image), self.assertRaises(ValueError):
                render(bad)
        bad = copy.deepcopy(self.release)
        del bad["images"][PARSER]
        with self.assertRaises(ValueError):
            render(bad)
        with self.assertRaises(ValueError):
            render({**self.release, "trustedProxyCidrs": {"serving": ["0.0.0.0/0"]}})
        for bad_jvm in ({PARSER: "-Xmx512m"}, {"unknown-app": "-Xmx512m"},
                        {GATEWAY: ""}, {GATEWAY: "   "}, {GATEWAY: "-Xms1g\n-Xmx1g"}):
            with self.subTest(bad_jvm=bad_jvm), self.assertRaises(ValueError):
                render({**self.release, "jvmOptions": bad_jvm})

    def test_production_resources_and_jvm_options(self):
        workloads = {name: obj for (kind, name), obj in self.objects.items() if kind == "Deployment"}
        for name, workload in workloads.items():
            container, = workload["spec"]["template"]["spec"]["containers"]
            self.assertEqual(container["resources"], PRODUCTION_RESOURCES[name], name)
            self.assertEqual(container["resources"]["requests"]["memory"], container["resources"]["limits"]["memory"], name)
            env = {entry["name"]: entry["value"] for entry in container["env"] if "value" in entry}
            for key, val in PRODUCTION_ENV[name].items():
                self.assertEqual(env.get(key), val, (name, key))
            if name in JVM_WORKLOADS:
                opts = env["JAVA_TOOL_OPTIONS"]
                init_pct = re.search(r"-XX:InitialRAMPercentage=([0-9.]+)", opts)
                max_pct = re.search(r"-XX:MaxRAMPercentage=([0-9.]+)", opts)
                self.assertIsNotNone(init_pct, name)
                self.assertIsNotNone(max_pct, name)
                self.assertEqual(init_pct.group(1), max_pct.group(1), name)
                self.assertLessEqual(float(max_pct.group(1)), 65.0, name)
            else:
                self.assertNotIn("JAVA_TOOL_OPTIONS", env)
                self.assertEqual(env["WEB_CONCURRENCY"], "2")

    def test_jvm_options_override_replaces_workload_java_tool_options(self):
        custom = "-XX:InitialRAMPercentage=50.0 -XX:MaxRAMPercentage=70.0 -XX:MaxGCPauseMillis=80"
        rendered = {(o["kind"], o["metadata"]["name"]): o
                    for o in render({**self.release, "jvmOptions": {GATEWAY: custom}})}
        gw_env = {e["name"]: e["value"] for e in rendered["Deployment", GATEWAY]["spec"]["template"]["spec"]["containers"][0]["env"] if "value" in e}
        srv_env = {e["name"]: e["value"] for e in rendered["Deployment", SERVING]["spec"]["template"]["spec"]["containers"][0]["env"] if "value" in e}
        self.assertEqual(gw_env["JAVA_TOOL_OPTIONS"], custom)
        self.assertEqual(srv_env["JAVA_TOOL_OPTIONS"], PRODUCTION_ENV[SERVING]["JAVA_TOOL_OPTIONS"])

    def test_startup_probes_and_console_monitoring(self):
        for name in JVM_WORKLOADS:
            container, = self.objects["Deployment", name]["spec"]["template"]["spec"]["containers"]
            self.assertEqual(container["startupProbe"], {
                "httpGet": container["livenessProbe"]["httpGet"],
                "periodSeconds": 5,
                "timeoutSeconds": 3,
                "failureThreshold": 30,
            }, name)
        parser_container, = self.objects["Deployment", PARSER]["spec"]["template"]["spec"]["containers"]
        self.assertNotIn("startupProbe", parser_container)

        console_annotations = self.objects["Deployment", CONSOLE]["spec"]["template"]["metadata"]["annotations"]
        self.assertEqual(console_annotations["prometheus.io/scrape"], "true")
        self.assertEqual(console_annotations["prometheus.io/path"], "/metrics")
        self.assertEqual(console_annotations["prometheus.io/port"], "8443")
        self.assertEqual(console_annotations["prometheus.io/scheme"], "https")

        console_ingress = self.objects["NetworkPolicy", CONSOLE]["spec"]["ingress"]
        self.assertIn({"namespaceSelector": {"matchLabels": {"uqp.io/monitoring-client": "true"}}},
                      console_ingress[0]["from"])

    def test_pod_hardening_grace_period_and_secret_modes(self):
        for (kind, name), obj in self.objects.items():
            if kind != "Deployment":
                continue
            pod = obj["spec"]["template"]["spec"]
            self.assertIs(pod.get("automountServiceAccountToken"), False, name)
            self.assertEqual(pod["securityContext"].get("fsGroup"), 10001, name)
            for volume in pod.get("volumes", []):
                if "secret" in volume:
                    self.assertEqual(volume["secret"].get("defaultMode"), 0o440, (name, volume["name"]))
        for gateway in (GATEWAY, SERVING):
            pod = self.objects["Deployment", gateway]["spec"]["template"]["spec"]
            self.assertEqual(pod["terminationGracePeriodSeconds"], 45, gateway)

    def test_network_policies_keep_ingress_only_for_enterprise_egress_flexibility(self):
        for app in (GATEWAY, SERVING, CONSOLE, PARSER, DB_ANALYTIC, DB_SERVING, SPARK, METER):
            with self.subTest(app=app):
                spec = self.objects["NetworkPolicy", app]["spec"]
                self.assertEqual(spec["policyTypes"], ["Ingress"])
                self.assertNotIn("egress", spec)

    def test_jvm_memory_headroom_stays_safely_below_limits(self):
        def mib(text):
            if text.endswith("Gi"):
                return int(text[:-2]) * 1024
            if text.endswith("Mi"):
                return int(text[:-2])
            if text.endswith("m"):
                return int(text[:-1])
            raise AssertionError(text)

        for name in JVM_WORKLOADS:
            with self.subTest(workload=name):
                container, = self.objects["Deployment", name]["spec"]["template"]["spec"]["containers"]
                limit_mb = mib(container["resources"]["limits"]["memory"])
                env = {e["name"]: e["value"] for e in container["env"] if "value" in e}
                opts = env["JAVA_TOOL_OPTIONS"]
                max_pct = float(re.search(r"-XX:MaxRAMPercentage=([0-9.]+)", opts).group(1))
                direct_match = re.search(r"-XX:MaxDirectMemorySize=(\d+m)", opts)
                direct_mb = mib(direct_match.group(1)) if direct_match else 0
                arrow_mb = int(env.get("UQP_ARROW_MEMORY_MB", "0"))
                committed_mb = (limit_mb * max_pct / 100.0) + direct_mb + arrow_mb
                self.assertLessEqual(committed_mb, limit_mb - 256, f"{name}: {committed_mb} MiB vs {limit_mb} MiB")


if __name__ == "__main__":
    unittest.main()
