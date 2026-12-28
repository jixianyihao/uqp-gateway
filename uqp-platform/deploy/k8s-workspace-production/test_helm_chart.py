"""Real Helm lint/template tests for the standalone uqp-workspace production chart."""

from __future__ import annotations

import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
import yaml

HERE = Path(__file__).resolve().parent
CHART = HERE / "chart"
HELM = os.environ.get("HELM_BIN") or shutil.which("helm")

SAMPLE_IMAGE = (
    "registry.example.org/uqp/uqp-workspace"
    "@sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
)


def base_values() -> dict:
    return {
        "namespace": "uqp-workspace",
        "image": SAMPLE_IMAGE,
        "replicas": 2,
        "database": {"secretName": "ws-pg-secret"},
        "redis": {"secretName": "ws-redis-secret"},
        "session": {"secretName": "ws-session-secret"},
        "console": {
            "url": "http://uqp-console.uqp-core.svc.cluster.local:8080",
            "tokenSecretName": "ws-console-token",
            "publicUrl": "https://console.corp.local",
            "proxyEnabled": False,
        },
        "gateway": {
            "url": "https://uqp-gateway.uqp-core.svc.cluster.local:8443",
            "publicUrl": "https://gateway.corp.local",
            "dedicatedAllowedHosts": ".uqp-core.svc.cluster.local,uqp-gateway",
        },
        "sso": {
            "introspectUrl": "http://sso.corp.local/introspect",
            "audience": "uqp-gateway",
        },
    }


@unittest.skipUnless(HELM, "Install Helm or set HELM_BIN to run real chart tests")
class WorkspaceProductionHelmTest(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp(prefix="uqp-workspace-helm-"))
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)

    def write_values(self, data: dict) -> Path:
        p = self.tmp / "values.yaml"
        p.write_text(yaml.safe_dump(data, sort_keys=False), encoding="utf-8")
        return p

    def helm(self, *args: str | Path, ok: bool = True) -> str:
        proc = subprocess.run([HELM, *map(str, args)], capture_output=True, text=True)
        if ok and proc.returncode != 0:
            self.fail(f"helm failed ({proc.returncode}):\nSTDOUT:\n{proc.stdout}\nSTDERR:\n{proc.stderr}")
        if not ok and proc.returncode == 0:
            self.fail(f"expected helm failure, but succeeded:\n{proc.stdout}")
        return proc.stdout

    def render(self, values: dict, ns: str = "uqp-workspace") -> dict[tuple[str, str], dict]:
        rendered = self.helm("template", "uqp-workspace", CHART, "--namespace", ns, "-f", self.write_values(values))
        docs = [d for d in yaml.safe_load_all(rendered) if d]
        return {(d["kind"], d["metadata"]["name"]): d for d in docs}

    def test_standalone_chart_renders_isolated_db_redis_ingress_and_monitoring(self):
        vals = base_values()
        vals["imagePullSecrets"] = ["ws-registry-pull"]
        vals["tokenCrypto"] = {"secretName": "ws-token-crypto-secret"}
        vals["redis"]["sentinel"] = {
            "masterName": "ws-mymaster",
            "nodes": ["redis-s0.ws.local:26379", "redis-s1.ws.local:26379", "redis-s2.ws.local:26379"],
        }
        vals["ingress"] = {
            "enabled": True,
            "className": "nginx",
            "hosts": [{"host": "workspace.corp.local", "paths": [{"path": "/", "pathType": "Prefix"}]}],
            "tls": [{"secretName": "ws-ingress-tls", "hosts": ["workspace.corp.local"]}],
        }
        vals["monitoring"] = {
            "podMonitor": {"enabled": True},
            "prometheusRule": {"enabled": True},
        }

        self.helm("lint", CHART, "--strict", "--namespace", "uqp-workspace", "-f", self.write_values(vals))
        objs = self.render(vals)

        self.assertIn(("PodDisruptionBudget", "uqp-workspace"), objs)
        self.assertIn(("Deployment", "uqp-workspace"), objs)
        self.assertIn(("Service", "uqp-workspace"), objs)
        self.assertIn(("Ingress", "uqp-workspace"), objs)
        self.assertIn(("NetworkPolicy", "uqp-workspace"), objs)
        self.assertIn(("PodMonitor", "uqp-workspace"), objs)
        self.assertIn(("PrometheusRule", "uqp-workspace-alerts"), objs)
        # Never renders any core uqp-console or uqp-gateway workloads.
        self.assertNotIn(("Deployment", "uqp-console"), objs)
        self.assertNotIn(("Deployment", "uqp-gateway"), objs)

        dep = objs[("Deployment", "uqp-workspace")]
        pod = dep["spec"]["template"]["spec"]
        self.assertIs(pod["automountServiceAccountToken"], False)
        self.assertEqual(pod["imagePullSecrets"], [{"name": "ws-registry-pull"}])
        container, = pod["containers"]
        self.assertEqual(container["image"], SAMPLE_IMAGE)
        self.assertIs(container["securityContext"]["readOnlyRootFilesystem"], True)
        # Ingress-offloaded default: plain HTTP on 8080 inside cluster, zero internal Pod TLS or Redis CA secrets.
        self.assertEqual(container["ports"], [{"containerPort": 8080, "name": "http"}])
        self.assertEqual(container["readinessProbe"]["httpGet"]["scheme"], "HTTP")

        env = {e["name"]: e for e in container["env"]}
        self.assertEqual(env["UQP_WORKSPACE_PORT"]["value"], "8080")
        self.assertEqual(env["UQP_TLS_ENABLED"]["value"], "false")
        self.assertEqual(env["UQP_WORKSPACE_DB_URL"]["valueFrom"]["secretKeyRef"]["name"], "ws-pg-secret")
        self.assertEqual(env["UQP_WORKSPACE_DB_USER"]["valueFrom"]["secretKeyRef"]["name"], "ws-pg-secret")
        self.assertEqual(env["UQP_WORKSPACE_DB_PASSWORD"]["valueFrom"]["secretKeyRef"]["name"], "ws-pg-secret")
        self.assertEqual(env["UQP_REDIS_URI"]["valueFrom"]["secretKeyRef"]["name"], "ws-redis-secret")
        self.assertEqual(env["UQP_REDIS_SENTINEL_MASTER"]["value"], "ws-mymaster")
        self.assertNotIn("UQP_REDIS_SENTINEL_USER", env)
        self.assertNotIn("UQP_REDIS_SENTINEL_PASSWORD", env)
        self.assertNotIn("UQP_REDIS_CA_FILE", env)
        self.assertEqual(env["UQP_TOKEN_CRYPTO_KEY_FILE"]["value"], "/etc/uqp/token-crypto/token-crypto-key")
        self.assertEqual(env["UQP_CONSOLE_URL"]["value"], "http://uqp-console.uqp-core.svc.cluster.local:8080")
        self.assertEqual(env["UQP_CONSOLE_PUBLIC_URL"]["value"], "https://console.corp.local")
        self.assertEqual(env["UQP_CONSOLE_PROXY_ENABLED"]["value"], "false")
        self.assertEqual(env["UQP_GATEWAY_ANALYTIC_URL"]["value"], "https://uqp-gateway.uqp-core.svc.cluster.local:8443")
        self.assertEqual(env["UQP_GATEWAY_PUBLIC_URL"]["value"], "https://gateway.corp.local")

        mounted_secrets = {v["secret"]["secretName"] for v in pod["volumes"] if "secret" in v}
        self.assertEqual(
            mounted_secrets,
            {"ws-session-secret", "ws-token-crypto-secret", "ws-console-token"},
        )
        token_mount = next(m for m in container["volumeMounts"] if m["name"] == "console-token")
        self.assertEqual(token_mount["mountPath"], "/etc/uqp/console-token")
        self.assertNotIn("subPath", token_mount)
        token_vol = next(v for v in pod["volumes"] if v["name"] == "console-token")
        self.assertEqual(token_vol["secret"]["items"], [{"key": "workspace", "path": "workspace"}])
        np = objs[("NetworkPolicy", "uqp-workspace")]
        self.assertEqual(np["spec"]["policyTypes"], ["Ingress", "Egress"])
        self.assertEqual(np["spec"]["ingress"][0]["ports"], [{"port": 8080, "protocol": "TCP"}])
        egress_ports = {p["port"] for r in np["spec"]["egress"] for p in r.get("ports", [])}
        self.assertTrue({53, 443, 5432, 6379, 8000, 8080, 8888, 15002}.issubset(egress_ports))
        pm = objs[("PodMonitor", "uqp-workspace")]
        self.assertEqual(pm["spec"]["podMetricsEndpoints"][0]["scheme"], "http")
        self.assertNotIn("tlsConfig", pm["spec"]["podMetricsEndpoints"][0])

    def test_pod_tls_enabled_automatically_switches_service_and_ingress_ports_to_8443(self):
        vals = base_values()
        vals["tls"] = {"enabled": True, "secretName": "ws-pod-tls", "caConfigMap": "ws-ca-bundle"}
        vals["ingress"] = {
            "enabled": True,
            "hosts": [{"host": "workspace.corp.local", "paths": [{"path": "/", "pathType": "Prefix"}]}],
            "tls": [{"secretName": "ws-ingress-tls", "hosts": ["workspace.corp.local"]}],
        }
        objs = self.render(vals)
        svc = objs[("Service", "uqp-workspace")]
        self.assertEqual(svc["spec"]["ports"][0]["port"], 8443)
        self.assertEqual(svc["spec"]["ports"][0]["targetPort"], 8443)
        self.assertEqual(svc["spec"]["ports"][0]["name"], "https")
        ing = objs[("Ingress", "uqp-workspace")]
        self.assertEqual(ing["spec"]["rules"][0]["http"]["paths"][0]["backend"]["service"]["port"]["number"], 8443)

        bad_ing = base_values()
        bad_ing["ingress"] = {
            "enabled": True,
            "hosts": [{"host": "workspace.corp.local", "paths": [{"path": "/", "pathType": "Prefix"}]}],
            "tls": [{"secretName": "uqp-gateway-tls", "hosts": ["workspace.corp.local"]}],
        }
        self.helm("template", "uqp-workspace", CHART, "--namespace", "uqp-workspace", "-f", self.write_values(bad_ing), ok=False)

    def test_cli_queries_are_opt_in_and_independent_of_token_login(self):
        for cli_enabled in (None, False, True):
            for token_login in (False, True):
                with self.subTest(cli_enabled=cli_enabled, token_login=token_login):
                    vals = base_values()
                    vals["sso"]["allowTokenLogin"] = token_login
                    if cli_enabled is not None:
                        vals["security"] = {"cliQueriesEnabled": cli_enabled}
                    dep = self.render(vals)[("Deployment", "uqp-workspace")]
                    container, = dep["spec"]["template"]["spec"]["containers"]
                    env = container["env"]
                    self.assertEqual(
                        [e["value"] for e in env if e["name"] == "UQP_WORKSPACE_CLI_QUERIES_ENABLED"],
                        ["true" if cli_enabled else "false"],
                    )
                    self.assertEqual(
                        [e["value"] for e in env if e["name"] == "UQP_ALLOW_TOKEN_LOGIN"],
                        ["true" if token_login else "false"],
                    )

    def test_cli_queries_rejects_string_instead_of_boolean(self):
        vals = base_values()
        vals["security"] = {"cliQueriesEnabled": "true"}
        self.helm("template", "uqp-workspace", CHART, "--namespace", "uqp-workspace", "-f", self.write_values(vals), ok=False)

    def test_rejects_core_database_and_console_secrets_for_strict_isolation(self):
        forbidden_cases = [
            ("database", "secretName", "uqp-postgres-secret"),
            ("tokenCrypto", "secretName", "uqp-console-master-key"),
            ("session", "secretName", "uqp-console-sign-private"),
            ("database", "secretName", "uqp-console-trino-rg"),
            ("console", "tokenSecretName", "uqp-internal-tokens"),
            ("session", "secretName", "uqp-forward-sign-private"),
            ("redis", "secretName", "uqp-redis-secret"),
            ("tls", "secretName", "uqp-gateway-tls"),
            ("tls", "secretName", "uqp-console-tls"),
            ("tokenCrypto", "secretName", "uqp-kafka-gateway"),
            ("tokenCrypto", "secretName", "uqp-kafka-meter"),
            ("session", "secretName", "uqp-session-secret"),
            ("redis", "secretName", "redis-sentinel-auth"),
            ("tokenCrypto", "secretName", "uqp-console-sign-public"),
            ("tokenCrypto", "secretName", "uqp-usage-archive-config"),
            ("tokenCrypto", "secretName", "uqp-usage-archive-s3"),
            ("tokenCrypto", "secretName", "uqp-trino-secret"),
        ]
        for section, key, secret_name in forbidden_cases:
            vals = base_values()
            if section == "tls":
                vals["tls"] = {"enabled": True, "secretName": secret_name}
            else:
                vals.setdefault(section, {})[key] = secret_name
            self.helm("template", "uqp-workspace", CHART, "--namespace", "uqp-workspace", "-f", self.write_values(vals), ok=False)

    def test_rejects_non_digest_image_and_namespace_mismatch(self):
        bad_img = base_values()
        bad_img["image"] = "registry.example.org/uqp/uqp-workspace:latest"
        self.helm("template", "uqp-workspace", CHART, "--namespace", "uqp-workspace", "-f", self.write_values(bad_img), ok=False)

        vals = base_values()
        self.helm("template", "uqp-workspace", CHART, "--namespace", "other-ns", "-f", self.write_values(vals), ok=False)

    def test_table_authorization_catalog_mapping_and_cache_off(self):
        vals = base_values()
        vals["authz"] = {"url": "https://authz.corp.local"}
        vals["sparkConnect"] = {"url": "sc://spark-connect.uqp-etl.svc:15002",
                                "catalogPermissions": "spark_catalog=lake,sales=orders"}
        vals["query"] = {"resultCacheTtlSec": 0}
        container, = self.render(vals)[("Deployment", "uqp-workspace")]["spec"]["template"]["spec"]["containers"]
        env = {e["name"]: e for e in container["env"]}
        self.assertEqual(env["UQP_AUTHZ_URL"]["value"], vals["authz"]["url"])
        self.assertEqual(env["UQP_SPARK_CATALOG_PERMISSIONS"]["value"], vals["sparkConnect"]["catalogPermissions"])
        self.assertEqual(env["UQP_RESULT_CACHE_TTL_SEC"]["value"], "0")
        # Omitted query.resultCacheTtlSec must default to "60" and never render "<nil>".
        vals_default = base_values()
        vals_default["query"] = {"previewMaxRows": 1000}
        c_def, = self.render(vals_default)[("Deployment", "uqp-workspace")]["spec"]["template"]["spec"]["containers"]
        env_def = {e["name"]: e for e in c_def["env"]}
        self.assertEqual(env_def["UQP_RESULT_CACHE_TTL_SEC"]["value"], "60")
        # Spark Connect without authz.url must be rejected.
        bad_spark = base_values()
        bad_spark["sparkConnect"] = {"url": "sc://spark-connect.uqp-etl.svc:15002"}
        self.helm("template", "uqp-workspace", CHART, "--namespace", "uqp-workspace", "-f", self.write_values(bad_spark), ok=False)

    def test_wires_airflow_jupyter_spark_oidc_s3_spill_and_security_controls(self):
        vals = base_values()
        vals["authz"] = {"url": "https://authz.corp.local"}
        vals["sparkConnect"] = {
            "url": "sc://spark-connect.uqp-etl.svc:15002",
            "tokenSecretName": "ws-spark-token",
            "maxConcurrency": 8,
            "arrowMemoryMb": 256,
        }
        vals["airflow"] = {"url": "https://airflow.uqp-etl.svc:8080", "authSecretName": "ws-airflow-auth", "defaultDagId": "uqp_workspace_runner", "publicUrl": "https://airflow.corp.local"}
        vals["jupyter"] = {"mode": "hub", "url": "https://jupyterhub.uqp-ws.svc:8888", "tokenSecretName": "ws-jupyter-token", "publicUrl": "https://jupyter.corp.local"}
        vals["spill"] = {
            "mode": "s3",
            "s3Endpoint": "https://s3.corp.local",
            "s3Bucket": "uqp-ws-spills",
            "s3Region": "ap-east-1",
            "s3Prefix": "prod-spills/",
            "s3SecretName": "ws-s3-creds",
        }
        vals["sso"]["oidc"] = {
            "enabled": True,
            "issuerUrl": "https://idp.corp.local",
            "authorizeUrl": "https://idp.corp.local/oauth2/authorize",
            "tokenUrl": "https://idp.corp.local/oauth2/token",
            "userinfoUrl": "https://idp.corp.local/oauth2/userinfo",
            "scopes": "openid profile email groups",
            "clientId": "uqp-ws",
            "clientSecretName": "ws-oidc-secret",
            "redirectUri": "https://workspace.corp.local/ws/api/v1/auth/oidc/callback",
        }
        vals["security"] = {"csrfEnforceOrigin": True, "trustProxyHeaders": True, "loginRateLimitPerMin": 20, "outboundAllowlist": ".corp.local"}
        vals["tls"] = {"enabled": True, "secretName": "ws-tls-secret", "caConfigMap": "ws-ca-bundle"}
        vals["monitoring"] = {"podMonitor": {"enabled": True}, "prometheusRule": {"enabled": False}}

        self.helm("lint", CHART, "--strict", "--namespace", "uqp-workspace", "-f", self.write_values(vals))
        objs = self.render(vals)
        container, = objs[("Deployment", "uqp-workspace")]["spec"]["template"]["spec"]["containers"]
        env = {e["name"]: e for e in container["env"]}
        self.assertEqual(env["UQP_TLS_ENABLED"]["value"], "true")
        self.assertEqual(env["UQP_WORKSPACE_PORT"]["value"], "8443")
        self.assertEqual(env["UQP_AIRFLOW_URL"]["value"], "https://airflow.uqp-etl.svc:8080")
        self.assertEqual(env["UQP_AIRFLOW_ALLOW_EXTERNAL_DAG_BINDING"]["value"], "true")
        for variable, key in (("UQP_AIRFLOW_USER", "api-user"), ("UQP_AIRFLOW_PASSWORD", "api-password")):
            self.assertEqual(env[variable]["valueFrom"]["secretKeyRef"], {"name": "ws-airflow-auth", "key": key})
        self.assertNotIn("UQP_AIRFLOW_HOSTED_DAGS", env)
        self.assertNotIn("UQP_ETL_RUNNER_CREDENTIALS", env)
        self.assertNotIn("UQP_AIRFLOW_DEMO_CALLBACK_URL", env)
        self.assertEqual(env["UQP_JUPYTER_MODE"]["value"], "hub")
        self.assertEqual(env["UQP_JUPYTER_URL"]["value"], "https://jupyterhub.uqp-ws.svc:8888")
        self.assertEqual(env["UQP_SPARK_CONNECT_URL"]["value"], "sc://spark-connect.uqp-etl.svc:15002")
        self.assertEqual(env["UQP_SPARK_CONNECT_MAX_CONCURRENCY"]["value"], "8")
        self.assertEqual(env["UQP_ARROW_MEMORY_MB"]["value"], "256")
        self.assertNotIn("UQP_SPARK_MAX_CONCURRENCY", env)
        self.assertNotIn("UQP_SPARK_ARROW_MEMORY_MB", env)
        self.assertEqual(env["UQP_SPILL_MODE"]["value"], "s3")
        self.assertEqual(env["UQP_SPILL_S3_REGION"]["value"], "ap-east-1")
        self.assertEqual(env["UQP_SPILL_S3_PREFIX"]["value"], "prod-spills/")
        self.assertNotIn("UQP_OIDC_ENABLED", env)
        self.assertEqual(env["UQP_OIDC_AUTHORIZE_URL"]["value"], "https://idp.corp.local/oauth2/authorize")
        self.assertEqual(env["UQP_OIDC_TOKEN_URL"]["value"], "https://idp.corp.local/oauth2/token")
        self.assertEqual(env["UQP_OIDC_USERINFO_URL"]["value"], "https://idp.corp.local/oauth2/userinfo")
        self.assertEqual(env["UQP_OIDC_SCOPES"]["value"], "openid profile email groups")
        self.assertEqual(env["UQP_CSRF_ENFORCE_ORIGIN"]["value"], "true")
        self.assertEqual(env["UQP_TRUST_PROXY_HEADERS"]["value"], "true")
        self.assertEqual(env["UQP_OUTBOUND_ALLOWLIST"]["value"], ".corp.local")
        pm = objs[("PodMonitor", "uqp-workspace")]
        self.assertIs(pm["spec"]["podMetricsEndpoints"][0]["tlsConfig"]["insecureSkipVerify"], False)
        # OIDC enabled without clientId must be rejected.
        bad_oidc = base_values()
        bad_oidc["sso"]["oidc"] = {"enabled": True, "issuerUrl": "https://idp.corp.local"}
        self.helm("template", "uqp-workspace", CHART, "--namespace", "uqp-workspace", "-f", self.write_values(bad_oidc), ok=False)

    def test_hosted_airflow_only_adds_opt_in_and_a_scoped_digest_ref(self):
        vals = base_values()
        airflow = vals["airflow"] = {
            "url": "https://airflow.corp.local:8080/platform",
            "authSecretName": "ws-airflow-auth",
            "runnerSecretName": "ws-hosted-runner",
        }
        baseline = self.render(vals)
        airflow["hostedDags"] = True
        self.helm("lint", CHART, "--strict", "--namespace", "uqp-workspace", "-f", self.write_values(vals))
        enabled = self.render(vals)
        container, = enabled[("Deployment", "uqp-workspace")]["spec"]["template"]["spec"]["containers"]
        added = {"UQP_AIRFLOW_HOSTED_DAGS", "UQP_ETL_RUNNER_CREDENTIALS"}
        self.assertCountEqual([e for e in container["env"] if e["name"] in added], [
            {"name": "UQP_AIRFLOW_HOSTED_DAGS", "value": "true"},
            {"name": "UQP_ETL_RUNNER_CREDENTIALS", "valueFrom": {"secretKeyRef": {
                "name": "ws-hosted-runner", "key": "runner-credentials"}}},
        ])
        names = {e["name"] for e in container["env"]}
        self.assertTrue(names.isdisjoint({"UQP_GIT_RELEASE_CONFIG", "UQP_AIRFLOW3_TOKEN", "UQP_AIRFLOW_DEMO_CALLBACK_URL"}))
        container["env"] = [item for item in container["env"] if item["name"] not in added]
        self.assertEqual(enabled, baseline)

    def test_airflow_rejects_unusable_or_ambiguous_configuration_even_without_schema(self):
        vals = base_values()
        vals["imagePullSecrets"] = ["ws-registry-pull"]
        vals["ingress"] = {"tls": [{"secretName": "ws-ingress-tls"}]}
        api = {"url": "https://airflow.corp.local", "authSecretName": "ws-airflow-auth"}
        hosted = {**api, "hostedDags": True, "runnerSecretName": "ws-hosted-runner"}
        invalid = [
            {"airflow": {"url": api["url"]}},
            {"airflow": {**api, "authSecretName": " "}},
            {"airflow": {**api, "authSecretName": "uqp-internal-tokens"}},
            {"airflow": {**api, "url": "https://u:p@airflow.corp.local"}},
            {"airflow": {**api, "url": "https://airflow.corp.local/api/v1/"}},
            {"airflow": {**api, "url": "https://airflow.corp.local/platform/api/v2"}},
            {"airflow": {**api, "url": "https://airflow.corp.local/auth/token"}},
            {"airflow": {**api, "publicUrl": "https://airflow.corp.local?token=x"}},
            {"airflow": {**api, "defaultDagId": "../other"}},
            {"airflow": {**api, "demoCallbackUrl": "https://workspace.corp.local"}},
            {"airflow": {**api, "hostedDags": True}},
            {"airflow": {**hosted, "url": ""}},
            {"airflow": {**hosted, "hostedDags": "true"}},
            {"airflow": {**api, "allowExternalDagBinding": "true"}},
            {"airflow": {**hosted, "runnerCredentials": []}},
            {"airflow": hosted, "gitRelease": {"enabled": True, "secretName": "ws-git-release"}},
        ]
        invalid.extend({"airflow": {**hosted, "runnerSecretName": name}} for name in (
            " ", "uqp-internal-tokens", "ws-airflow-auth", "ws-pg-secret", "ws-registry-pull", "ws-ingress-tls",
        ))
        no_schema = shutil.copytree(CHART, self.tmp / "chart", ignore=shutil.ignore_patterns("values.schema.json"))
        for chart in (CHART, no_schema):
            args = ("template", "uqp-workspace", chart, "--namespace", "uqp-workspace", "-f")
            self.helm(*args, self.write_values({**vals, "airflow": hosted}))
            for case in invalid:
                with self.subTest(config=case, chart=chart):
                    self.helm(*args, self.write_values({**vals, **case}), ok=False)

    def test_git_release_only_adds_config_and_airflow_token_refs_when_enabled(self):
        refs = {
            "UQP_GIT_RELEASE_CONFIG": "config-json",
            "UQP_AIRFLOW3_TOKEN": "airflow-token",
        }
        for shared_api in (False, True):
            with self.subTest(shared_api=shared_api):
                vals = base_values()
                if shared_api:
                    vals["airflow"] = {"url": "https://airflow.corp.local", "authSecretName": "ws-airflow-auth"}
                baseline = self.render(vals)
                dep = baseline[("Deployment", "uqp-workspace")]
                container, = dep["spec"]["template"]["spec"]["containers"]
                self.assertTrue(refs.keys().isdisjoint(e["name"] for e in container["env"]))
                vals["gitRelease"] = {"enabled": False, "secretName": "ws-git-release"}
                self.assertEqual(self.render(vals), baseline)

                vals["gitRelease"]["enabled"] = True
                self.helm("lint", CHART, "--strict", "--namespace", "uqp-workspace", "-f", self.write_values(vals))
                enabled = self.render(vals)
                dep = enabled[("Deployment", "uqp-workspace")]
                container, = dep["spec"]["template"]["spec"]["containers"]
                self.assertCountEqual(
                    [e for e in container["env"] if e["name"] in refs],
                    [{"name": name, "valueFrom": {"secretKeyRef": {"name": "ws-git-release", "key": key}}}
                     for name, key in refs.items()],
                )
                # No other changes to the Airflow API, Console, volumes or network policies.
                container["env"] = [e for e in container["env"] if e["name"] not in refs]
                self.assertEqual(enabled, baseline)

    def test_runner_callbacks_require_explicit_opt_in_and_only_reference_digests(self):
        vals = base_values()
        settings = {"enabled": True, "secretName": "ws-git-release"}
        vals["gitRelease"] = settings
        baseline = self.render(vals)
        settings["runnerCallbacks"] = True
        enabled = self.render(vals)
        container, = enabled[("Deployment", "uqp-workspace")]["spec"]["template"]["spec"]["containers"]
        key = "UQP_ETL_RUNNER_CREDENTIALS"
        self.assertEqual([item for item in container["env"] if item["name"] == key],
                         [{"name": key, "valueFrom": {"secretKeyRef": {
                             "name": "ws-git-release", "key": "runner-credentials"}}}])
        container["env"] = [item for item in container["env"] if item["name"] != key]
        self.assertEqual(enabled, baseline)
        self.assert_git_release_rejected(vals, [
            {**settings, "enabled": False}, {**settings, "runnerCallbacks": "true"},
            {**settings, "runnerCredentials": []},
        ])

    def assert_git_release_rejected(self, vals, cases):
        chart_without_schema = shutil.copytree(
            CHART, self.tmp / "chart", ignore=shutil.ignore_patterns("values.schema.json")
        )
        for chart in (CHART, chart_without_schema):
            args = ("template", "uqp-workspace", chart, "--namespace", "uqp-workspace", "-f")
            vals["gitRelease"] = {"enabled": True, "secretName": "ws-git-release"}
            self.helm(*args, self.write_values(vals))
            for case in cases:
                with self.subTest(git_release=case, chart=chart):
                    vals["gitRelease"] = case
                    self.helm(*args, self.write_values(vals), ok=False)

    def test_git_release_requires_a_dedicated_secret_even_without_schema_validation(self):
        vals = base_values()
        vals["airflow"] = {"url": "https://airflow.corp.local", "authSecretName": "ws-airflow-auth"}
        vals["imagePullSecrets"] = ["ws-registry-pull"]
        vals["ingress"] = {"tls": [{"secretName": "ws-ingress-tls"}]}
        bad_names = ("", " ", "uqp-internal-tokens", "ws-console-token", "ws-pg-secret",
                     "ws-airflow-auth", "ws-registry-pull", "ws-ingress-tls")
        cases = [{"enabled": True}] + [{"enabled": True, "secretName": name} for name in bad_names]
        self.assert_git_release_rejected(vals, cases)

    def test_git_release_rejects_inline_config_airflow_token_and_non_boolean_enablement(self):
        enabled = {"enabled": True, "secretName": "ws-git-release"}
        cases = [{**enabled, field: "true"} for field in ("config", "airflowToken", "enabled")]
        self.assert_git_release_rejected(base_values(), cases)

    def test_governance_defaults_and_oa_webhook_secret_isolation(self):
        # Defaults must be strict fail-safe even when governance block is omitted.
        vals = base_values()
        c_def, = self.render(vals)[("Deployment", "uqp-workspace")]["spec"]["template"]["spec"]["containers"]
        env_def = {e["name"]: e for e in c_def["env"]}
        self.assertEqual(env_def["UQP_GOVERNANCE_REQUIRE_DDL_APPROVAL"]["value"], "true")
        self.assertEqual(env_def["UQP_GOVERNANCE_REQUIRE_ETL_APPROVAL"]["value"], "true")
        self.assertEqual(env_def["UQP_GOVERNANCE_EXPORT_FREE_ROWS"]["value"], "1000")
        self.assertEqual(env_def["UQP_GOVERNANCE_ENFORCE_SOD"]["value"], "true")
        self.assertEqual(env_def["UQP_GOVERNANCE_APPROVAL_TTL_HOURS"]["value"], "24")
        self.assertEqual(env_def["UQP_GOVERNANCE_SANDBOX_SCHEMAS"]["value"], "sandbox,tmp,temp,dev")

        # Custom overrides including exportFreeRowLimit=0 and isolated OA webhook secret.
        vals["governance"] = {
            "requireDdlApproval": True,
            "requireEtlApproval": True,
            "exportFreeRowLimit": 0,
            "enforceSoD": True,
            "approvalTtlHours": 12,
            "sandboxSchemas": "sandbox,dev",
            "oaWebhookUrl": "https://oa.corp.local/hooks/uqp",
            "oaWebhookSecretName": "ws-oa-webhook-secret",
        }
        self.helm("lint", CHART, "--strict", "--namespace", "uqp-workspace", "-f", self.write_values(vals))
        c_custom, = self.render(vals)[("Deployment", "uqp-workspace")]["spec"]["template"]["spec"]["containers"]
        env_custom = {e["name"]: e for e in c_custom["env"]}
        self.assertEqual(env_custom["UQP_GOVERNANCE_EXPORT_FREE_ROWS"]["value"], "0")
        self.assertEqual(env_custom["UQP_GOVERNANCE_APPROVAL_TTL_HOURS"]["value"], "12")
        self.assertEqual(env_custom["UQP_GOVERNANCE_OA_WEBHOOK_URL"]["value"], "https://oa.corp.local/hooks/uqp")
        self.assertEqual(
            env_custom["UQP_GOVERNANCE_OA_WEBHOOK_SECRET"]["valueFrom"]["secretKeyRef"],
            {"name": "ws-oa-webhook-secret", "key": "webhook-secret"},
        )

        # Core secret reuse for OA webhook must be rejected.
        bad_oa = base_values()
        bad_oa["governance"] = {"oaWebhookSecretName": "uqp-internal-tokens"}
        self.helm("template", "uqp-workspace", CHART, "--namespace", "uqp-workspace", "-f", self.write_values(bad_oa), ok=False)


if __name__ == "__main__":
    unittest.main()
