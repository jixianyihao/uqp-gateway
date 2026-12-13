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
        "tls": {"secretName": "ws-tls-secret", "caConfigMap": "ws-ca-bundle"},
        "session": {"secretName": "ws-session-secret"},
        "console": {
            "url": "https://uqp-console.uqp-core.svc.cluster.local:8443",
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
            "introspectUrl": "https://sso.corp.local/introspect",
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
            "caConfigMap": "ws-redis-ca",
        }
        vals["ingress"] = {
            "enabled": True,
            "className": "nginx",
            "annotations": {"nginx.ingress.kubernetes.io/backend-protocol": "HTTPS"},
            "hosts": [{"host": "workspace.corp.local", "paths": [{"path": "/", "pathType": "Prefix"}]}],
            "tls": [{"secretName": "ws-ingress-tls", "hosts": ["workspace.corp.local"]}],
        }
        vals["monitoring"] = {
            "podMonitor": {"enabled": True, "tls": {"caConfigMap": "ws-ca-bundle"}},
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

        env = {e["name"]: e for e in container["env"]}
        self.assertEqual(env["UQP_WORKSPACE_DB_URL"]["valueFrom"]["secretKeyRef"]["name"], "ws-pg-secret")
        self.assertEqual(env["UQP_WORKSPACE_DB_USER"]["valueFrom"]["secretKeyRef"]["name"], "ws-pg-secret")
        self.assertEqual(env["UQP_WORKSPACE_DB_PASSWORD"]["valueFrom"]["secretKeyRef"]["name"], "ws-pg-secret")
        self.assertEqual(env["UQP_REDIS_URI"]["valueFrom"]["secretKeyRef"]["name"], "ws-redis-secret")
        self.assertEqual(env["UQP_REDIS_SENTINEL_MASTER"]["value"], "ws-mymaster")
        self.assertEqual(env["UQP_REDIS_CA_FILE"]["value"], "/etc/uqp/redis-ca/ca.crt")
        self.assertEqual(env["UQP_TOKEN_CRYPTO_KEY_FILE"]["value"], "/etc/uqp/token-crypto/token-crypto-key")
        self.assertEqual(env["UQP_CONSOLE_URL"]["value"], "https://uqp-console.uqp-core.svc.cluster.local:8443")
        self.assertEqual(env["UQP_CONSOLE_PUBLIC_URL"]["value"], "https://console.corp.local")
        self.assertEqual(env["UQP_CONSOLE_PROXY_ENABLED"]["value"], "false")
        self.assertEqual(env["UQP_GATEWAY_ANALYTIC_URL"]["value"], "https://uqp-gateway.uqp-core.svc.cluster.local:8443")
        self.assertEqual(env["UQP_GATEWAY_PUBLIC_URL"]["value"], "https://gateway.corp.local")

        mounted_secrets = {v["secret"]["secretName"] for v in pod["volumes"] if "secret" in v}
        self.assertEqual(
            mounted_secrets,
            {"ws-tls-secret", "ws-session-secret", "ws-token-crypto-secret", "ws-console-token"},
        )
        token_mount = next(m for m in container["volumeMounts"] if m["name"] == "console-token")
        self.assertEqual(token_mount["subPath"], "workspace")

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
        ]
        for section, key, secret_name in forbidden_cases:
            vals = base_values()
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

    def test_wires_airflow_jupyter_spark_oidc_s3_spill_and_security_controls(self):
        vals = base_values()
        vals["sparkConnect"] = {"url": "sc://spark-connect.uqp-etl.svc:15002", "tokenSecretName": "ws-spark-token", "maxConcurrency": 8}
        vals["airflow"] = {"url": "https://airflow.uqp-etl.svc:8080", "authSecretName": "ws-airflow-auth", "defaultDagId": "uqp_workspace_runner", "publicUrl": "https://airflow.corp.local"}
        vals["jupyter"] = {"url": "https://jupyterhub.uqp-ws.svc:8888", "tokenSecretName": "ws-jupyter-token", "publicUrl": "https://jupyter.corp.local"}
        vals["spill"] = {"mode": "s3", "s3Endpoint": "https://s3.corp.local", "s3Bucket": "uqp-ws-spills", "s3SecretName": "ws-s3-creds"}
        vals["sso"]["oidc"] = {"enabled": True, "issuerUrl": "https://idp.corp.local", "clientId": "uqp-ws", "clientSecretName": "ws-oidc-secret", "redirectUri": "https://workspace.corp.local/auth/oidc/callback"}
        vals["security"] = {"csrfEnforceOrigin": True, "loginRateLimitPerMin": 20, "outboundAllowlist": ".corp.local"}

        self.helm("lint", CHART, "--strict", "--namespace", "uqp-workspace", "-f", self.write_values(vals))
        objs = self.render(vals)
        container, = objs[("Deployment", "uqp-workspace")]["spec"]["template"]["spec"]["containers"]
        env = {e["name"]: e for e in container["env"]}
        self.assertEqual(env["UQP_AIRFLOW_URL"]["value"], "https://airflow.uqp-etl.svc:8080")
        self.assertNotIn("UQP_AIRFLOW_DEMO_CALLBACK_URL", env)
        self.assertEqual(env["UQP_JUPYTER_URL"]["value"], "https://jupyterhub.uqp-ws.svc:8888")
        self.assertEqual(env["UQP_SPARK_CONNECT_URL"]["value"], "sc://spark-connect.uqp-etl.svc:15002")
        self.assertEqual(env["UQP_SPILL_MODE"]["value"], "s3")
        self.assertEqual(env["UQP_OIDC_ENABLED"]["value"], "true")
        self.assertEqual(env["UQP_CSRF_ENFORCE_ORIGIN"]["value"], "true")
        self.assertEqual(env["UQP_OUTBOUND_ALLOWLIST"]["value"], ".corp.local")


if __name__ == "__main__":
    unittest.main()
