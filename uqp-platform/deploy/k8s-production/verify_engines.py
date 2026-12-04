"""Verify five engine routes with read-only bd-cli queries against one analytic gateway."""

import argparse
import json
import os
import subprocess
import sys
from pathlib import Path


ENGINES = ("TRINO", "SPARK", "MYSQL", "DORIS", "CLICKHOUSE")


def load_probes(path):
    probes = json.loads(path.read_text(encoding="utf-8-sig"))
    if not isinstance(probes, dict) or set(probes) != set(ENGINES):
        raise ValueError("configure one probe for each of " + ", ".join(ENGINES))
    for engine, probe in probes.items():
        if not isinstance(probe, dict) or set(probe) != {"catalog", "sql", "expect"}:
            raise ValueError(f"{engine}: expected catalog, sql and expect")
        if not all(isinstance(probe[key], str) and probe[key].strip() for key in ("catalog", "sql")):
            raise ValueError(f"{engine}: catalog and sql must be nonempty strings")
        if not isinstance(probe["expect"], dict) or not probe["expect"]:
            raise ValueError(f"{engine}: expect must describe one nonempty JSON row")
    return probes


def query(cli, server, sql, timeout, catalog=None):
    args = [*cli, "--server", server, "--agent", "--client-tags", "aiAgent-engine-smoke"]
    if catalog is None:
        # Discovery must include all registered names, even on gateways with over 200 catalogs.
        args.extend(["--max-rows", "0", "--max-output-bytes", "0", "--max-cell-chars", "0"])
    else:
        args.extend(["--catalog", catalog])
    try:
        proc = subprocess.run([*args, "--execute", sql], capture_output=True,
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
    if not summary.get("queryId") or summary.get("truncated") is not False or summary.get("rowCount") != len(output):
        raise ValueError("missing query ID, truncated output or invalid row count")
    return output, summary["queryId"]


def run(probes, cli, server, timeout):
    rows, discovery_id = query(cli, server, "SHOW CATALOGS", timeout)
    directory = {}
    for row in rows:
        if not isinstance(row, dict) or not all(isinstance(row.get(k), str) for k in ("Catalog", "Engine")):
            raise ValueError("SHOW CATALOGS must return Catalog and Engine columns")
        name = row["Catalog"]
        if name in directory:
            raise ValueError(f"SHOW CATALOGS returned duplicate catalog {name!r}")
        directory[name] = row["Engine"]

    checks = []
    for engine in ENGINES:
        probe = probes[engine]
        catalog = probe["catalog"]
        result = {"engine": engine, "catalog": catalog, "passed": False}
        try:
            if directory.get(catalog) != engine:
                raise ValueError(f"SHOW CATALOGS returned {directory.get(catalog)!r}, expected {engine}")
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


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("probes", type=Path, help="JSON file with one catalog, SQL and expected row per engine")
    parser.add_argument("--server", default=os.getenv("BD_CLI_SERVER"), help="analytic gateway (default BD_CLI_SERVER)")
    parser.add_argument("--cli", default="bd-cli", help="bd-cli executable or bd-cli.jar")
    parser.add_argument("--timeout", type=int, default=120, help="maximum seconds per CLI invocation (default 120)")
    args = parser.parse_args()
    if not args.server or args.timeout <= 0:
        parser.error("supply BD_CLI_SERVER or --server, and a positive timeout")
    cli = ["java", "-jar", args.cli] if args.cli.lower().endswith(".jar") else [args.cli]
    try:
        report = run(load_probes(args.probes), cli, args.server, args.timeout)
    except (OSError, ValueError) as exc:
        report = {"passed": False, "error": str(exc)}
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0 if report["passed"] else 1


if __name__ == "__main__":
    sys.exit(main())
