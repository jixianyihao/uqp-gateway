"""Verify Trino catalogs through bd-cli, or run a separate read-only Workspace Spark probe."""

import argparse
import http.client
import json
import os
import ssl
import subprocess
import sys
from contextlib import closing
from pathlib import Path
from urllib.parse import urlsplit


def load_probes(path):
    probes = json.loads(path.read_text(encoding="utf-8-sig"))
    if not isinstance(probes, dict) or set(probes) - {"TRINO", "SPARK"}:
        raise ValueError("configure external sources as TRINO catalogs and Spark separately under SPARK")
    if not isinstance(probes.get("TRINO"), list) or not probes["TRINO"]:
        raise ValueError("configure a nonempty TRINO probe list")

    def validate(probe, field):
        if not isinstance(probe, dict) or set(probe) != {field, "sql", "expect"}:
            raise ValueError(f"expected {field}, sql and expect")
        if not all(isinstance(probe[key], str) and probe[key].strip() for key in (field, "sql")):
            raise ValueError(f"{field} and sql must be nonempty strings")
        if not isinstance(probe["expect"], dict) or not probe["expect"]:
            raise ValueError("expect must describe one nonempty JSON row")

    for probe in probes["TRINO"]:
        validate(probe, "catalog")
    if "SPARK" in probes:
        validate(probes["SPARK"], "schema")
    return probes


def query(cli, server, sql, timeout, catalog=None):
    args = [*cli, "--server", server, "--agent", "--client-tags", "aiAgent-engine-smoke"]
    if catalog is None:
        # Discovery must include all registered names, even on gateways with over 200 catalogs.
        args.extend(["--max-rows", "0", "--max-output-bytes", "0", "--max-cell-chars", "0"])
    else:
        args.extend(["--catalog", catalog])
    try:
        env = {k: v for k, v in os.environ.items() if k != "UQP_WORKSPACE_SESSION"}
        proc = subprocess.run([*args, "--execute", sql], capture_output=True, env=env,
                              text=True, encoding="utf-8", timeout=timeout)
    except subprocess.TimeoutExpired as exc:
        raise ValueError(f"bd-cli exceeded {timeout}s") from exc
    output = [json.loads(line) for line in proc.stdout.splitlines() if line.strip()]
    summary = output.pop() if output else {}
    if not isinstance(summary, dict):
        raise ValueError("invalid bd-cli summary")
    if proc.returncode or summary.get("error"):
        detail = summary.get("error") or proc.stderr.strip()[-800:] or "no diagnostic"
        raise ValueError(f"bd-cli exit {proc.returncode}: {detail}")
    if (not isinstance(summary.get("queryId"), str) or not summary["queryId"].strip()
            or summary.get("truncated") is not False or summary.get("rowCount") != len(output)):
        raise ValueError("missing query ID, truncated output or invalid row count")
    if catalog is not None and (summary.get("engine") != "TRINO" or not summary.get("cid")):
        raise ValueError("expected a Trino receipt with a data source ID")
    return output, summary["queryId"]


def run(probes, cli, server, timeout):
    rows, discovery_id = query(cli, server, "SHOW CATALOGS", timeout)
    directory = {}
    for row in rows:
        if not isinstance(row, dict) or not all(isinstance(row.get(k), str) for k in ("Catalog", "Engine")):
            raise ValueError("SHOW CATALOGS must return Catalog and Engine columns")
        name = row["Catalog"].lower()
        if name in directory:
            raise ValueError(f"SHOW CATALOGS returned duplicate catalog {name!r}")
        directory[name] = row["Engine"]

    checks = []
    for probe in probes["TRINO"]:
        catalog = probe["catalog"].lower()
        result = {"engine": "TRINO", "catalog": catalog, "passed": False}
        try:
            if directory.get(catalog) != "TRINO":
                raise ValueError(f"SHOW CATALOGS returned {directory.get(catalog)!r}, expected TRINO")
            data, query_id = query(cli, server, probe["sql"], timeout, catalog)
            result["queryId"] = query_id
            if query_id.startswith("uqp_local_"):
                raise ValueError("probe was answered locally by the gateway")
            if json.dumps(data, sort_keys=True) != json.dumps([probe["expect"]], sort_keys=True):
                raise ValueError(f"expected {[probe['expect']]!r}, received {data[:2]!r} ({len(data)} rows)")
            result["row"] = data[0]
            result["passed"] = True
        except (OSError, ValueError) as exc:
            result["error"] = str(exc)
        checks.append(result)
    return {"passed": all(check["passed"] for check in checks), "catalogQueryId": discovery_id, "checks": checks}


def run_spark(probes, timeout):
    probe = probes.get("SPARK")
    origin = urlsplit(os.getenv("BD_CLI_WORKSPACE_URL", ""))
    session = os.getenv("UQP_WORKSPACE_SESSION", "")
    if not probe or not session or not session.isascii() or not session.isprintable() or ";" in session:
        raise ValueError("--spark requires a SPARK probe and UQP_WORKSPACE_SESSION (session cookie value)")
    if (origin.scheme != "https" or not origin.hostname or origin.username is not None
            or origin.path not in ("", "/") or origin.query or origin.fragment or origin.port == 0):
        raise ValueError("set BD_CLI_WORKSPACE_URL to the Workspace HTTPS origin")
    tls = ssl.create_default_context()
    if os.getenv("BD_CLI_CA_FILE"):
        tls.load_verify_locations(os.environ["BD_CLI_CA_FILE"])
    body = {"sql": probe["sql"], "schema": probe["schema"], "readOnly": True, "limit": 2, "timeoutSec": timeout}
    headers = {"Cookie": "uqp_workspace_session=" + session, "Origin": "https://" + origin.netloc,
               "Content-Type": "application/json"}
    # One same-origin request. Never follow redirects with the Workspace cookie.
    with closing(http.client.HTTPSConnection(origin.hostname, origin.port, timeout=timeout, context=tls)) as conn:
        conn.request("POST", "/ws/api/v1/spark/execute", json.dumps(body), headers)
        response = conn.getresponse()
        if response.status != 200:
            raise ValueError(f"Workspace Spark returned HTTP {response.status}")
        data = json.load(response)
    if (not isinstance(data, dict) or data.get("engine") != "SPARK" or data.get("channel") != "DIRECT_SPARK_CONNECT"
            or data.get("status") != "SUCCEEDED" or not data.get("id")
            or data.get("truncated") is not False or data.get("rowCount") != 1):
        raise ValueError("expected a successful, untruncated Spark Connect receipt with one row")
    columns, rows = data.get("columns"), data.get("rows")
    if not isinstance(columns, list) or not isinstance(rows, list) or len(rows) != 1 or not isinstance(rows[0], list):
        raise ValueError("invalid Spark result")
    names = [c.get("name") for c in columns if isinstance(c, dict)]
    if (len(names) != len(columns) or len(names) != len(rows[0])
            or not all(isinstance(n, str) for n in names) or len(set(names)) != len(names)):
        raise ValueError("invalid Spark columns")
    row = dict(zip(names, rows[0]))
    if json.dumps(row, sort_keys=True) != json.dumps(probe["expect"], sort_keys=True):
        raise ValueError("unexpected Spark result")
    return {"passed": True, "checks": [{"engine": "SPARK", "channel": data["channel"], "queryId": data["id"],
                                        "passed": True, "row": row}]}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("probes", type=Path, help="JSON file with a TRINO probe list and optional SPARK probe")
    parser.add_argument("--spark", action="store_true",
                        help="only probe Workspace Spark using BD_CLI_WORKSPACE_URL and UQP_WORKSPACE_SESSION")
    parser.add_argument("--server", default=os.getenv("BD_CLI_SERVER"), help="analytic gateway (default BD_CLI_SERVER)")
    parser.add_argument("--cli", default="bd-cli", help="bd-cli executable or bd-cli.jar")
    parser.add_argument("--timeout", type=int, default=120, help="timeout in seconds per request (default 120)")
    args = parser.parse_args()
    if args.timeout <= 0 or (not args.spark and not args.server):
        parser.error("supply a positive timeout and, for Trino, BD_CLI_SERVER or --server")
    cli = ["java", "-jar", args.cli] if args.cli.lower().endswith(".jar") else [args.cli]
    try:
        probes = load_probes(args.probes)
        report = run_spark(probes, args.timeout) if args.spark else run(probes, cli, args.server, args.timeout)
    except (OSError, ValueError, http.client.HTTPException) as exc:
        report = {"passed": False, "error": str(exc)}
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0 if report["passed"] else 1


if __name__ == "__main__":
    sys.exit(main())
