"""Tests for the Linux shell build and deploy scripts (build.sh, deploy.sh)."""

from __future__ import annotations

import json
import os
import shutil
import stat
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPTS_DIR = Path(__file__).resolve().parent.parent
K8S_LOCAL_DIR = SCRIPTS_DIR.parent
PLATFORM_DIR = K8S_LOCAL_DIR.parent.parent
BUILD_SH = SCRIPTS_DIR / "build.sh"
DEPLOY_SH = SCRIPTS_DIR / "deploy.sh"


MOCK_DOCKER = """#!/usr/bin/env python3
import os
import sys
from pathlib import Path

log_file = Path(os.environ["MOCK_DOCKER_LOG"])
with log_file.open("a", encoding="utf-8") as fh:
    fh.write(json_line := __import__("json").dumps(sys.argv[1:]) + "\\n")

args = sys.argv[1:]
missing = set(filter(None, os.environ.get("MOCK_MISSING_IMAGES", "").split(",")))
if len(args) >= 3 and args[0] == "image" and args[1] == "inspect":
    if args[2] in missing:
        sys.exit(1)
if args[0] == "build" and "Dockerfile.airflow" in args:
    import tarfile
    assert args[-1] == "-" and "-t" not in args
    with tarfile.open(fileobj=sys.stdin.buffer, mode="r|") as context:
        names = [member.name for member in context]
    assert names[:2] == ["Dockerfile.airflow", "airflow-postgres.txt"]
    if "OFFLINE_WHEELS=1" in args:
        assert "--network=none" in args
        assert len(names) == 4 and all(name.endswith(".whl") for name in names[2:])
    else:
        assert len(names) == 2
    print("sha256:" + "a" * 64)
if args[:6] == ["run", "--rm", "--pull=never", "--network=none", "--entrypoint", "python"]:
    if args[6] in missing and args[6].startswith("localhost:"):
        sys.exit(1)
    assert args[7] == "-c"
    compile(args[8], "<version-check>", "exec")
    print(os.environ.get("MOCK_AIRFLOW_VERSIONS", "3.4.1 3.4.1 3.12 0.32.0 2.9.13"))
sys.exit(0)
"""


MOCK_PNPM = """#!/usr/bin/env python3
import json
import os
import sys
from pathlib import Path

with Path(os.environ["MOCK_PNPM_LOG"]).open("a", encoding="utf-8") as fh:
    fh.write(json.dumps([*sys.argv[1:], os.environ.get("VITE_OUT_DIR", "")]) + "\\n")
"""


MOCK_KUBECTL = """#!/usr/bin/env python3
import json
import os
import sys
from pathlib import Path

args = sys.argv[1:]
log_file = Path(os.environ["MOCK_KUBECTL_LOG"])
with log_file.open("a", encoding="utf-8") as fh:
    fh.write(json.dumps(args) + "\\n")

state_file = Path(os.environ["MOCK_KUBECTL_STATE"])
state = json.loads(state_file.read_text(encoding="utf-8")) if state_file.exists() else {}

def save_state():
    state_file.write_text(json.dumps(state), encoding="utf-8")

# Strip leading --context <ctx> [-n <ns>]
rest = list(args)
if len(rest) >= 2 and rest[0] == "--context":
    ctx = rest[1]
    rest = rest[2:]
else:
    ctx = None
if len(rest) >= 2 and rest[0] == "-n":
    rest = rest[2:]

if rest[:2] == ["config", "get-contexts"]:
    target = rest[2] if len(rest) > 2 else ""
    if target in os.environ.get("MOCK_MISSING_CONTEXTS", "").split(","):
        sys.exit(1)
    sys.exit(0)

if rest[:2] == ["create", "--dry-run=client"]:
    assert rest[rest.index("-f") + 1].endswith("11-airflow.yaml")
    assert 'containers[?(@.name=="airflow")].image' in rest[-1]
    print("ConfigMap/uqp-airflow-dags=")
    print("Deployment/uqp-airflow3=" + os.environ.get("MOCK_AIRFLOW_IMAGE", "localhost:30500/uqp-airflow:3.4.1"))
    print("Service/" + os.environ.get("MOCK_AIRFLOW_SERVICE", "uqp-airflow3") + "=")
    sys.exit(0)

if rest[:3] == ["create", "configmap", "uqp-airflow3-code"]:
    assert rest[-3:] == ["--dry-run=client", "-o", "yaml"]
    for arg in rest[3:-3]:
        option, key, source = arg.split("=", 2)
        assert option == "--from-file" and Path(source).name == key and Path(source).is_file()
    print("kind: ConfigMap")
    print("metadata: {name: uqp-airflow3-code}")
    sys.exit(0)

if rest and rest[0] == "get":
    target = rest[1] if len(rest) > 1 else ""
    if target == "deployment/uqp-airflow3":
        assert "jsonpath={.spec.template}" in rest
        if state.get("airflow_applied"):
            print("current")
        else:
            print(os.environ.get("MOCK_OLD_AIRFLOW_TEMPLATE", ""))
        sys.exit(0)
    if target == "configmap/uqp-airflow3-code":
        assert "jsonpath={.data}" in rest
        print("current" if state.get("airflow_code_applied") else os.environ.get("MOCK_OLD_AIRFLOW_CODE", ""))
        sys.exit(0)
    if target == "secret":
        print(json.dumps({"kind": "List", "items": []}))
        sys.exit(0)
    if target.startswith("statefulset/"):
        name = target.split("/", 1)[1]
        replicas = state.get("legacy_replicas", {}).get(name, "")
        if replicas != "":
            print(replicas, end="")
        sys.exit(0)
    if target == "pods":
        if "-l" in rest:
            pods = os.environ.get("MOCK_LEGACY_PODS", "")
            if pods:
                print(pods)
            sys.exit(0)
        mounts = os.environ.get("MOCK_POD_SECRET_MOUNTS", "")
        if mounts:
            print(mounts, end="")
        sys.exit(0)
    if target == "configmap/uqp-trino-config":
        if "jsonpath={.metadata.resourceVersion}" in rest:
            print(state.get("trino_rv", "1"), end="")
        else:
            if state.get("trino_missing_before"):
                sys.exit(1)
        sys.exit(0)
    if target.startswith("job/"):
        job_name = target.split("/", 1)[1]
        poll_counts = state.setdefault("job_polls", {})
        count = poll_counts.get(job_name, 0) + 1
        poll_counts[job_name] = count
        save_state()
        fail_job = os.environ.get("MOCK_FAIL_JOB", "")
        if job_name == fail_job:
            cond = {"type": "Failed", "status": "True"}
        elif job_name == os.environ.get("MOCK_PENDING_ONCE_JOB", "") and count == 1:
            cond = {"type": "Running", "status": "True"}
        else:
            cond = {"type": "Complete", "status": "True"}
        print(json.dumps({"status": {"conditions": [cond]}}))
        sys.exit(0)

if rest and rest[0] == "apply":
    if rest == ["apply", "-f", "-"]:
        assert "uqp-airflow3-code" in sys.stdin.read()
        state["airflow_code_applied"] = True
        save_state()
    if any(path.endswith("11-airflow.yaml") for path in rest):
        assert state.get("airflow_code_applied")
        state["airflow_applied"] = True
        save_state()
    if "-f" in rest:
        idx = rest.index("-f")
        if idx + 1 < len(rest) and rest[idx + 1].endswith("04-trino.yaml"):
            if os.environ.get("MOCK_CHANGE_TRINO_RV") == "1":
                state["trino_rv"] = "2"
                save_state()
    sys.exit(0)

if rest and rest[0] == "logs":
    print("mock job failure log line")
    sys.exit(0)

sys.exit(0)
"""


def write_executable(path: Path, content: str) -> None:
    path.write_text(content, encoding="utf-8", newline="\n")
    path.chmod(path.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)


class ShellScriptsTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)

    def make_workspace(self) -> tuple[Path, Path, dict[str, str]]:
        """Create an isolated minimal repo copy with mocked docker, pnpm and kubectl in PATH."""
        repo = self.root / "repo"
        platform = repo / "uqp-platform"
        k8s = platform / "deploy" / "k8s-local"
        scripts = k8s / "scripts"
        docker_dir = k8s / "docker"
        infra_dir = k8s / "infra"
        apps_dir = k8s / "apps"
        parser_dir = platform / "uqp-sql-parser"

        for d in (scripts, docker_dir, infra_dir, apps_dir, parser_dir):
            d.mkdir(parents=True, exist_ok=True)
        (k8s / "airflow3").mkdir()
        for name in ("execute.py", "hosted.py", "sync_releases.py"):
            (k8s / "airflow3" / name).write_text(f"# {name}\n", encoding="utf-8")

        for module in ("uqp-console", "uqp-workspace"):
            web = platform / module / "web"
            web.mkdir(parents=True)
            (web / "package.json").write_text("{}", encoding="utf-8")

        shutil.copy2(BUILD_SH, scripts / "build.sh")
        shutil.copy2(DEPLOY_SH, scripts / "deploy.sh")
        shutil.copy2(SCRIPTS_DIR / "init-certs-and-secrets.py", scripts / "init-certs-and-secrets.py")
        (docker_dir / "Dockerfile.builder").write_text("FROM scratch\n", encoding="utf-8")
        (docker_dir / "gateway-jmx-exporter.yaml").write_text("rules: []\n", encoding="utf-8")
        for name in ("Dockerfile.airflow", "airflow-postgres.txt"):
            shutil.copy2(K8S_LOCAL_DIR / "docker" / name, docker_dir / name)
        for df in ("Dockerfile.gateway", "Dockerfile.console", "Dockerfile.workspace", "Dockerfile.meter", "Dockerfile.client", "Dockerfile.jupyter"):
            (docker_dir / df).write_text("FROM scratch\n", encoding="utf-8")
        for yaml_name in (
            "00-namespace.yaml", "01-postgres.yaml", "02-redis.yaml", "03-kafka.yaml",
            "04-trino.yaml", "05-mock-enterprise.yaml", "06-biz-mysql.yaml",
            "07-spark-connect.yaml", "08-postgres-setup.yaml", "09-kafka-topics.yaml",
            "10-network-policies.yaml", "11-airflow.yaml", "12-jupyter.yaml",
        ):
            (infra_dir / yaml_name).write_text(f"# {yaml_name}\n", encoding="utf-8")
        (apps_dir / "kustomization.yaml").write_text("resources: []\n", encoding="utf-8")

        bin_dir = self.root / "bin"
        bin_dir.mkdir(exist_ok=True)
        write_executable(bin_dir / "docker", MOCK_DOCKER)
        write_executable(bin_dir / "pnpm", MOCK_PNPM)
        write_executable(bin_dir / "kubectl", MOCK_KUBECTL)

        docker_log = self.root / "docker.log"
        kubectl_log = self.root / "kubectl.log"
        kubectl_state = self.root / "kubectl_state.json"
        env = os.environ.copy()
        env["PATH"] = f"{bin_dir}{os.pathsep}{env.get('PATH', '')}"
        env["PYTHON_BIN"] = sys.executable
        env["MOCK_DOCKER_LOG"] = str(docker_log)
        env["MOCK_PNPM_LOG"] = str(self.root / "pnpm.log")
        env.pop("VITE_OUT_DIR", None)
        env.pop("UQP_AIRFLOW_BASE_IMAGE", None)
        env.pop("UQP_AIRFLOW_WHEEL_DIR", None)
        env["MOCK_KUBECTL_LOG"] = str(kubectl_log)
        env["MOCK_KUBECTL_STATE"] = str(kubectl_state)
        return repo, scripts, env

    def read_log(self, path: Path) -> list[list[str]]:
        if not path.exists():
            return []
        return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]

    def test_scripts_exist_executable_lf_no_bom_and_syntax_valid(self):
        self.assertFalse((SCRIPTS_DIR / "build.ps1").exists())
        self.assertFalse((SCRIPTS_DIR / "deploy.ps1").exists())
        for script in (BUILD_SH, DEPLOY_SH):
            self.assertTrue(script.is_file(), f"Missing {script}")
            self.assertTrue(os.access(script, os.X_OK), f"Not executable: {script}")
            raw = script.read_bytes()
            self.assertFalse(raw.startswith(b"\xef\xbb\xbf"), f"Unexpected UTF-8 BOM in {script}")
            self.assertNotIn(b"\r", raw, f"Unexpected CRLF in {script}")
            self.assertTrue(raw.startswith(b"#!/usr/bin/env bash\n"), f"Missing bash shebang in {script}")
            res = subprocess.run(["bash", "-n", str(script)], capture_output=True, text=True)
            self.assertEqual(res.returncode, 0, res.stderr)

    def test_help_and_argument_validation(self):
        for script in (BUILD_SH, DEPLOY_SH):
            res = subprocess.run([str(script), "--help"], capture_output=True, text=True)
            self.assertEqual(res.returncode, 0, res.stderr)
            self.assertIn("用法:", res.stdout)

        bad_only = subprocess.run([str(BUILD_SH), "--only", "unknown"], capture_output=True, text=True)
        self.assertNotEqual(bad_only.returncode, 0)
        self.assertIn("未知组件", bad_only.stderr)

        bad_build_flag = subprocess.run([str(BUILD_SH), "--bogus"], capture_output=True, text=True)
        self.assertNotEqual(bad_build_flag.returncode, 0)

        bad_deploy_flag = subprocess.run([str(DEPLOY_SH), "--bogus"], capture_output=True, text=True)
        self.assertNotEqual(bad_deploy_flag.returncode, 0)

    def test_build_only_selected_frontends_into_their_own_resources(self):
        repo, scripts, env = self.make_workspace()
        log = Path(env["MOCK_PNPM_LOG"])
        for components in ("workspace", "console", "meter", "console,workspace"):
            with self.subTest(components=components):
                log.unlink(missing_ok=True)
                res = subprocess.run([str(scripts / "build.sh"), "--only", components],
                                     capture_output=True, text=True, env=env)
                self.assertEqual(res.returncode, 0, res.stdout + res.stderr)
                expected = []
                for component in components.split(","):
                    if component == "meter":
                        continue
                    module = repo / "uqp-platform" / f"uqp-{component}"
                    web = str(module / "web")
                    expected.extend([
                        ["--dir", web, "install", "--frozen-lockfile", ""],
                        ["--dir", web, "run", "build", str(module / "src/main/resources/ui")],
                    ])
                self.assertEqual(self.read_log(log), expected)

    def test_build_with_preinstalled_dependencies_and_only_npm(self):
        repo, scripts, env = self.make_workspace()
        tools = Path(env["PATH"].split(os.pathsep)[0])
        (tools / "pnpm").rename(tools / "npm")
        # Do not let a host installation of pnpm satisfy this fallback scenario.
        for command in ("bash", "date", "dirname", "id", "mkdir", "cp", "cat", "python3"):
            (tools / command).symlink_to(shutil.which(command))
        env["PATH"] = str(tools)
        module = repo / "uqp-platform" / "uqp-workspace"
        (module / "web/node_modules").mkdir()
        res = subprocess.run([str(scripts / "build.sh"), "--only", "workspace"],
                             capture_output=True, text=True, env=env)
        self.assertEqual(res.returncode, 0, res.stdout + res.stderr)
        self.assertEqual(self.read_log(Path(env["MOCK_PNPM_LOG"])), [
            ["--prefix", str(module / "web"), "run", "build", str(module / "src/main/resources/ui")],
        ])

    def test_build_selected_components_merges_tags_and_copies_jmx_config(self):
        repo, scripts, env = self.make_workspace()
        docker_log = Path(env["MOCK_DOCKER_LOG"])
        platform = repo / "uqp-platform"
        gateway = platform / "trino-gateway"
        gateway.mkdir()
        (gateway / "pom.xml").write_text("<project/>", encoding="utf-8")

        res = subprocess.run(
            [str(scripts / "build.sh"), "--only", "gateway,workspace", "--skip-tests",
             "--tag", "t1", "--builder", "b:1", "--m2-volume", "m2v"],
            capture_output=True, text=True, env=env,
        )
        self.assertEqual(res.returncode, 0, res.stdout + res.stderr)

        tag_file = repo / "uqp-platform" / "deploy" / "k8s-local" / ".generated" / "image-tags.json"
        self.assertEqual(json.loads(tag_file.read_text(encoding="utf-8")), {
            "uqp-gateway": "t1",
            "uqp-workspace": "t1",
        })
        self.assertTrue((repo / "uqp-platform" / "target" / "image-context" / "gateway-jmx-exporter.yaml").is_file())

        cmds = self.read_log(docker_log)
        self.assertIn("b:1", cmds[0])
        run_cmds = [c for c in cmds if c[0] == "run"]
        self.assertEqual(len(run_cmds), 2)
        self.assertIn(f"{platform}:/src:ro", run_cmds[0])
        self.assertEqual(run_cmds[0][-2:], ["--exclude=./trino-gateway", "."])
        self.assertIn("--exclude=node_modules", " ".join(run_cmds[0]))
        self.assertIn("--exclude=web/dist", " ".join(run_cmds[0]))
        self.assertIn("-pl uqp-workspace -am package", " ".join(run_cmds[0]))
        self.assertIn("-DskipTests", " ".join(run_cmds[0]))
        self.assertIn(f"{platform}:/src:ro", run_cmds[1])
        self.assertEqual(run_cmds[1][-3:], ["pom.xml", "uqp-authorization", "trino-gateway"])
        self.assertIn("cd trino-gateway; mvn", " ".join(run_cmds[1]))
        self.assertIn("-pl uqp-gateway-plugin -am package", " ".join(run_cmds[1]))
        self.assertIn("plugin-libs/uqp-authorization-", " ".join(run_cmds[1]))
        self.assertIn("-DskipTests", " ".join(run_cmds[1]))

        # Subsequent partial build preserves existing tags and updates only console
        res2 = subprocess.run(
            [str(scripts / "build.sh"), "--only", "console", "--tag", "t2"],
            capture_output=True, text=True, env=env,
        )
        self.assertEqual(res2.returncode, 0, res2.stdout + res2.stderr)
        self.assertEqual(json.loads(tag_file.read_text(encoding="utf-8")), {
            "uqp-gateway": "t1",
            "uqp-workspace": "t1",
            "uqp-console": "t2",
        })

    def test_only_gateway_requires_the_gateway_source_tree(self):
        repo, scripts, env = self.make_workspace()
        gateway = repo / "uqp-platform" / "trino-gateway"
        res = subprocess.run([str(scripts / "build.sh"), "--only", "gateway"],
                             capture_output=True, text=True, env=env)
        self.assertNotEqual(res.returncode, 0)
        self.assertIn(str(gateway / "pom.xml"), res.stderr)
        self.assertFalse(Path(env["MOCK_DOCKER_LOG"]).exists())

        res = subprocess.run([str(scripts / "build.sh"), "--only", "workspace"],
                             capture_output=True, text=True, env=env)
        self.assertEqual(res.returncode, 0, res.stdout + res.stderr)
        self.assertFalse(gateway.exists())

    def test_build_client_generates_ca_when_missing_and_passes_ca_property(self):
        repo, scripts, env = self.make_workspace()
        ca_file = repo / "uqp-platform" / "deploy" / "k8s-local" / ".generated" / "ca.crt"
        self.assertFalse(ca_file.exists())

        res = subprocess.run(
            [str(scripts / "build.sh"), "--only", "client", "--tag", "t3"],
            capture_output=True, text=True, env=env,
        )
        self.assertEqual(res.returncode, 0, res.stdout + res.stderr)
        self.assertTrue(ca_file.is_file())

        cmds = self.read_log(Path(env["MOCK_DOCKER_LOG"]))
        run_cmds = [c for c in cmds if c[0] == "run"]
        self.assertEqual(len(run_cmds), 1)
        joined = " ".join(run_cmds[0])
        self.assertIn("-Dbdcli.ca.file=/ca/ca.crt", joined)
        self.assertIn(f"{ca_file}:/ca/ca.crt:ro", joined)

    def test_build_optional_jupyter_and_airflow_without_builder(self):
        repo, scripts, env = self.make_workspace()
        res = subprocess.run(
            [str(scripts / "build.sh"), "--only", "jupyter,airflow", "--tag", "app-tag"],
            capture_output=True, text=True, env=env,
        )
        self.assertEqual(res.returncode, 0, res.stdout + res.stderr)
        cmds = self.read_log(Path(env["MOCK_DOCKER_LOG"]))
        self.assertTrue(any(c[:4] == ["build", "-q", "-t", "localhost:30500/uqp-jupyter:4.0.5"] for c in cmds))
        self.assertIn(["build", "-q", "--platform=linux/amd64", "-f", "Dockerfile.airflow", "-"], cmds)
        image = "sha256:" + "a" * 64
        tag = ["tag", image, "localhost:30500/uqp-airflow:3.4.1"]
        self.assertIn(tag, cmds)
        probe = next(c for c in cmds if c[0] == "run" and image in c)
        self.assertLess(cmds.index(probe), cmds.index(tag))
        self.assertFalse(any(c[0] == "push" for c in cmds))
        self.assertFalse(any("Dockerfile.builder" in c for c in cmds))

    def test_airflow_offline_build_requires_both_wheels_and_excludes_other_files(self):
        _, scripts, env = self.make_workspace()
        wheel_dir = self.root / "local packages"
        wheel_dir.mkdir()
        env["UQP_AIRFLOW_WHEEL_DIR"] = str(wheel_dir)
        (wheel_dir / "unrelated-file").write_text("not included", encoding="utf-8")
        (wheel_dir / "asyncpg-0.32.0-cp312-cp312-manylinux_2_28_x86_64.whl").write_bytes(b"fixture")
        command = [str(scripts / "build.sh"), "--only", "airflow"]
        missing = subprocess.run(command, capture_output=True, text=True, env=env)
        self.assertNotEqual(missing.returncode, 0)
        self.assertIn("psycopg2_binary", missing.stderr)
        self.assertEqual([], self.read_log(Path(env["MOCK_DOCKER_LOG"])))
        (wheel_dir / "psycopg2_binary-2.9.13-cp312-cp312-manylinux2014_x86_64.manylinux_2_17_x86_64.whl").write_bytes(b"fixture")
        res = subprocess.run(command, capture_output=True, text=True, env=env)
        self.assertEqual(res.returncode, 0, res.stdout + res.stderr)
        commands = self.read_log(Path(env["MOCK_DOCKER_LOG"]))
        self.assertIn("OFFLINE_WHEELS=1", commands[0])
        self.assertEqual([c[0] for c in commands], ["build", "run", "tag"])

    def test_build_rejects_airflow_override_and_wrong_installed_versions_before_tagging(self):
        _, scripts, env = self.make_workspace()
        for change in ({"UQP_AIRFLOW_BASE_IMAGE": "apache/airflow:latest"},
                       {"MOCK_AIRFLOW_VERSIONS": "3.4.0 3.4.0 3.12 0.32.0 2.9.13"},
                       {"MOCK_AIRFLOW_VERSIONS": "3.4.1 3.4.0 3.12 0.32.0 2.9.13"},
                       {"MOCK_AIRFLOW_VERSIONS": "3.4.1 3.4.1 3.11 0.32.0 2.9.13"},
                       {"MOCK_AIRFLOW_VERSIONS": "3.4.1 3.4.1 3.12 0.31.0 2.9.13"},
                       {"MOCK_AIRFLOW_VERSIONS": "3.4.1 3.4.1 3.12 0.32.0 2.9.12"}):
            with self.subTest(change=change):
                res = subprocess.run([str(scripts / "build.sh"), "--only", "airflow"],
                                     capture_output=True, text=True, env=dict(env, **change))
                self.assertNotEqual(res.returncode, 0)
                self.assertIn("3.4.1", res.stderr)
        self.assertFalse(any(c[0] in {"tag", "push", "pull"} for c in self.read_log(Path(env["MOCK_DOCKER_LOG"]))))

    def test_airflow_deploy_checks_local_image_and_manifest_before_writes(self):
        _, scripts, env = self.make_workspace()
        for change in ({"MOCK_MISSING_IMAGES": "localhost:30500/uqp-airflow:3.4.1"},
                       {"MOCK_AIRFLOW_VERSIONS": "3.4.0 3.4.0 3.12 0.32.0 2.9.13"},
                       {"MOCK_AIRFLOW_IMAGE": "localhost:30500/uqp-airflow:latest"},
                       {"MOCK_AIRFLOW_SERVICE": "uqp-airflow"}):
            with self.subTest(change=change):
                res = subprocess.run([str(scripts / "deploy.sh"), "--tag", "test"],
                                     capture_output=True, text=True, env=dict(env, **change))
                self.assertNotEqual(res.returncode, 0)
                self.assertIn("airflow", res.stderr)
        (scripts.parent / "airflow3" / "hosted.py").unlink()
        res = subprocess.run([str(scripts / "deploy.sh"), "--tag", "test"],
                             capture_output=True, text=True, env=env)
        self.assertNotEqual(res.returncode, 0)
        self.assertIn("hosted.py", res.stderr)
        for cmd in self.read_log(Path(env["MOCK_KUBECTL_LOG"])):
            self.assertTrue(cmd[:2] == ["config", "get-contexts"] or "--dry-run=client" in cmd, cmd)
        self.assertFalse(any(c[0] in {"pull", "tag", "push"} for c in self.read_log(Path(env["MOCK_DOCKER_LOG"]))))

    def test_deploy_error_guards(self):
        repo, scripts, env = self.make_workspace()
        generated = repo / "uqp-platform" / "deploy" / "k8s-local" / ".generated"

        # 1. Missing context
        bad_ctx_env = dict(env, MOCK_MISSING_CONTEXTS="missing-ctx")
        res = subprocess.run([str(scripts / "deploy.sh"), "--context", "missing-ctx", "--tag", "t1"],
                             capture_output=True, text=True, env=bad_ctx_env)
        self.assertNotEqual(res.returncode, 0)
        self.assertIn("没有上下文", res.stderr)

        # 2. Missing image-tags.json when --tag is omitted
        res = subprocess.run([str(scripts / "deploy.sh")], capture_output=True, text=True, env=env)
        self.assertNotEqual(res.returncode, 0)
        self.assertIn("./build.sh", res.stderr)

        # 3. Missing local docker image
        generated.mkdir(parents=True, exist_ok=True)
        missing_img_env = dict(env, MOCK_MISSING_IMAGES="uqp-console:t1")
        res = subprocess.run([str(scripts / "deploy.sh"), "--tag", "t1"], capture_output=True, text=True, env=missing_img_env)
        self.assertNotEqual(res.returncode, 0)
        self.assertIn("本机没有镜像 uqp-console:t1", res.stderr)

    def test_deploy_happy_path_and_retired_secret_handling(self):
        repo, scripts, env = self.make_workspace()
        env["MOCK_CHANGE_TRINO_RV"] = "1"
        env["MOCK_PENDING_ONCE_JOB"] = "uqp-kafka-topics"
        env["MOCK_POD_SECRET_MOUNTS"] = "uqp-legacy-pod=uqp-mysql-secret;uqp-other-pod=uqp-redis-secret;"

        res = subprocess.run(
            [str(scripts / "deploy.sh"), "--tag", "t1", "--context", "test-ctx"],
            capture_output=True, text=True, env=env,
        )
        self.assertEqual(res.returncode, 0, res.stdout + res.stderr)
        self.assertIn("Secret uqp-mysql-secret 仍被这些 Pod 挂载", res.stderr)

        kustomization = repo / "uqp-platform" / "deploy" / "k8s-local" / ".generated" / "release" / "kustomization.yaml"
        text = kustomization.read_text(encoding="utf-8")
        for img in ("uqp-gateway", "uqp-console", "uqp-workspace", "uqp-usage-meter", "uqp-client"):
            self.assertIn(f"- name: {img}\n    newTag: \"t1\"", text)
        for retired in ("uqp-adapter", "uqp-sql-parser"):
            self.assertNotIn(retired, text)

        k_cmds = [" ".join(c) for c in self.read_log(Path(env["MOCK_KUBECTL_LOG"]))]
        self.assertTrue(any("rollout restart deployment/uqp-trino" in c for c in k_cmds))
        self.assertTrue(any("rollout status deployment/uqp-workspace --timeout=10m" in c for c in k_cmds))
        self.assertTrue(any("rollout status deployment/uqp-airflow3 --timeout=10m" in c for c in k_cmds))
        self.assertFalse(any("rollout restart deployment/uqp-airflow3" in c for c in k_cmds))
        code_cmd = next(c for c in k_cmds if "create configmap uqp-airflow3-code" in c)
        self.assertIn("--context test-ctx -n uqp", code_cmd)
        self.assertEqual(3, code_cmd.count("--from-file="))
        for name in ("execute.py", "hosted.py", "sync_releases.py"):
            self.assertIn(f"--from-file={name}={scripts.parent}/airflow3/{name}", code_cmd)
        self.assertFalse(any("deployment/uqp-airflow " in c or "service/uqp-airflow " in c for c in k_cmds))
        self.assertTrue(any("rollout status deployment/uqp-jupyter --timeout=10m" in c for c in k_cmds))
        self.assertTrue(any("delete secret/uqp-internal-api-token --ignore-not-found" in c for c in k_cmds))
        self.assertFalse(any("delete secret/uqp-mysql-secret" in c for c in k_cmds))

    def test_airflow_restarts_only_when_code_changes_without_a_template_change(self):
        _, scripts, env = self.make_workspace()
        for template, code, restarts in (("current", "current", 0), ("old", "old", 0), ("current", "old", 1)):
            with self.subTest(template=template, code=code):
                Path(env["MOCK_KUBECTL_LOG"]).unlink(missing_ok=True)
                Path(env["MOCK_KUBECTL_STATE"]).unlink(missing_ok=True)
                res = subprocess.run([str(scripts / "deploy.sh"), "--tag", "test"],
                                     capture_output=True, text=True,
                                     env=dict(env, MOCK_OLD_AIRFLOW_TEMPLATE=template, MOCK_OLD_AIRFLOW_CODE=code))
                self.assertEqual(res.returncode, 0, res.stdout + res.stderr)
                cmds = self.read_log(Path(env["MOCK_KUBECTL_LOG"]))
                self.assertEqual(restarts, sum(c[-3:] == ["rollout", "restart", "deployment/uqp-airflow3"] for c in cmds))

    def test_deploy_prints_logs_and_fails_when_setup_job_fails(self):
        _, scripts, env = self.make_workspace()
        env["MOCK_FAIL_JOB"] = "uqp-kafka-topics"

        res = subprocess.run(
            [str(scripts / "deploy.sh"), "--tag", "t1", "--context", "test-ctx"],
            capture_output=True, text=True, env=env,
        )
        self.assertNotEqual(res.returncode, 0)
        self.assertIn("mock job failure log line", res.stdout)
        self.assertIn("任务 uqp-kafka-topics 失败", res.stderr)
        k_cmds = [" ".join(c) for c in self.read_log(Path(env["MOCK_KUBECTL_LOG"]))]
        self.assertTrue(any("logs job/uqp-kafka-topics --tail=40" in c for c in k_cmds))


if __name__ == "__main__":
    unittest.main()
