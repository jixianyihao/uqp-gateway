"""Mirror approved Workspace releases for a single Airflow service principal."""

import hashlib
import http.client
import json
import os
import re
import ssl
import sys
import tempfile
import time
from graphlib import TopologicalSorter
from pathlib import Path
from urllib.parse import urlsplit

WORKSPACE = "https://uqp-workspace.uqp.svc.cluster.local:8443"
ENDPOINT = "/ws/api/v1/internal/etl/hosted/releases"
RUNNER = Path("/etc/uqp/runner")
TOKEN = Path("/etc/uqp/hosted/token")
SNAPSHOT = Path("/opt/airflow/hosted/releases.json")
DAGS = Path("/opt/airflow/dags")
MARKER = b"# airflow DAG\nfrom hosted import scheduled_dag\ndag = scheduled_dag("
DAG_FILE = re.compile(r"uqp_[a-f0-9]{32}\.py")
TASK_KEY = re.compile(r"[a-zA-Z][a-zA-Z0-9_]{0,63}")
META = ("tenant", "jobId", "approvalId", "payloadSha256", "scheduleCron", "timezone", "maxRetries", "timeoutSec")


def _unique_object(pairs):
    obj = dict(pairs)
    if len(obj) != len(pairs):
        raise ValueError("duplicate field")
    return obj


def _fetch(scope):
    url = urlsplit(os.environ.get("UQP_WORKSPACE_URL", WORKSPACE))
    if (url.scheme != "https" or not url.hostname or url.username is not None or url.password is not None
            or url.query or url.fragment):
        raise ValueError("invalid Workspace endpoint")
    token = TOKEN.read_text(encoding="ascii").strip()
    if not re.fullmatch(r"[a-zA-Z0-9_-]{32,256}", token):
        raise ValueError("invalid callback credential")
    # Direct connection with an explicit trust root. No proxy, cookie jar or redirect handling.
    context = ssl.create_default_context(cafile=os.environ["UQP_CA_CERT_FILE"])
    connection = http.client.HTTPSConnection(url.hostname, url.port, timeout=8, context=context)
    try:
        request = {key: scope[key] for key in ("tenant", "servicePrincipalClientId")}
        connection.request("POST", url.path.rstrip("/") + ENDPOINT, body=json.dumps(request).encode(),
                           headers={"Authorization": "Bearer " + token, "Content-Type": "application/json"})
        response = connection.getresponse()
        if response.status != 200:
            raise ValueError("release fetch failed")
        return json.loads(response.read().decode("utf-8"), object_pairs_hook=_unique_object)
    finally:
        connection.close()


def _dependencies(tasks):
    if not isinstance(tasks, list) or not tasks or not all(isinstance(task, dict) for task in tasks):
        raise ValueError("invalid tasks")
    if not any("taskKey" in task or "dependsOn" in task for task in tasks):
        return [{} for _ in tasks]  # Legacy serial tasks carry no fields into the DAG.
    graph = {}
    for task in tasks:
        key, parents = task["taskKey"], task["dependsOn"]
        if (not TASK_KEY.fullmatch(key) or key in graph or not isinstance(parents, list)
                or not all(TASK_KEY.fullmatch(p) for p in parents) or len(set(parents)) != len(parents)):
            raise ValueError("invalid task graph")
        graph[key] = parents
    if any(parent not in graph for parents in graph.values() for parent in parents):
        raise ValueError("unknown dependency")
    TopologicalSorter(graph).prepare()  # Reject cycles without reordering the approved tasks.
    return [{"taskKey": key, "dependsOn": parents} for key, parents in graph.items()]


def _render(snapshot, scope):
    if not isinstance(snapshot, dict) or snapshot.keys() != {"releases"} or not isinstance(snapshot["releases"], list):
        raise ValueError("invalid snapshot")
    files = {}
    seen = set()
    for release in snapshot["releases"]:
        if (not isinstance(release, dict) or release.get("dagId") != "uqp_workspace_runner"
                or any(release.get(key) != value for key, value in scope.items())):
            raise ValueError("release principal mismatch")
        job = release["jobId"]
        if (not re.fullmatch(r"[a-zA-Z0-9_-]{1,40}", job) or job in seen
                or not re.fullmatch(r"[a-zA-Z0-9_-]{1,64}", release["approvalId"])
                or not re.fullmatch(r"[a-f0-9]{64}", release["payloadSha256"])
                or type(release["enabled"]) is not bool or not isinstance(release["scheduleCron"], str)
                or not isinstance(release["timezone"], str) or not release["timezone"].strip()
                or type(release["maxRetries"]) is not int or not 0 <= release["maxRetries"] <= 5
                or type(release["timeoutSec"]) is not int or not 10 <= release["timeoutSec"] <= 3600):
            raise ValueError("invalid release metadata")
        seen.add(job)
        meta = {key: release[key] for key in META}
        meta["tasks"] = _dependencies(release["tasks"])
        # Project only an explicit read-only guarantee. SQL and credentials stay out of the DAG.
        for node, task in zip(meta["tasks"], release["tasks"], strict=True):
            if task.get("readOnly") is True:
                node["readOnly"] = True
        if not release["enabled"] or not release["scheduleCron"].strip():
            continue
        key = "/".join(meta[field] for field in ("tenant", "jobId", "approvalId", "payloadSha256"))
        dag_id = "uqp_" + hashlib.sha256(key.encode()).hexdigest()[:32]
        files[dag_id + ".py"] = MARKER + ascii(meta).encode("ascii") + b")\n"
    return files


def _replace(path, content):
    path.parent.mkdir(parents=True, exist_ok=True)
    output = tempfile.NamedTemporaryFile(dir=path.parent, prefix=".sync-", delete=False)
    temp = Path(output.name)
    try:
        with output:
            output.write(content)
            output.flush()
            os.fsync(output.fileno())
        temp.chmod(0o640)
        os.replace(temp, path)
    finally:
        temp.unlink(missing_ok=True)


def _owned(path):
    if not DAG_FILE.fullmatch(path.name) or path.is_symlink() or not path.is_file():
        return False
    with path.open("rb") as source:
        return source.read(len(MARKER)) == MARKER


def _runner_dir():
    snapshot = RUNNER / "..data"
    return snapshot.resolve(strict=True) if snapshot.exists() else RUNNER


def sync_once():
    runner_dir = _runner_dir()
    scope = {field: (runner_dir / file).read_text(encoding="utf-8").strip() for field, file in (
        ("tenant", "tenant"), ("servicePrincipalClientId", "client-id"), ("servicePrincipalId", "principal-id"))}
    if not all(scope.values()):
        raise ValueError("missing machine identity")
    snapshot = _fetch(scope)
    files = _render(snapshot, scope)
    encoded = json.dumps(snapshot, allow_nan=False, separators=(",", ":")).encode()
    DAGS.mkdir(parents=True, exist_ok=True)
    # Validate the whole response and ownership before publishing or pruning any files.
    for name in files:
        path = DAGS / name
        if path.is_symlink() or (path.exists() and not _owned(path)):
            raise ValueError("unmanaged DAG collision")
    for name, content in files.items():
        path = DAGS / name
        if not path.exists() or path.read_bytes() != content:
            _replace(path, content)
    # Always replace the snapshot. Its mtime is the runner's freshness signal.
    _replace(SNAPSHOT, encoded)
    for path in DAGS.iterdir():
        if path.name not in files and _owned(path):
            path.unlink()


def main():
    while True:
        started = time.monotonic()
        try:
            sync_once()
        except Exception:
            # Exception text may include upstream payloads, SQL, headers or secrets.
            print("Hosted release sync failed; retrying", file=sys.stderr, flush=True)
        time.sleep(max(0, 10 - (time.monotonic() - started)))


if __name__ == "__main__":
    main()
