"""Read-only check of full redundancy for the UQP production Redis Sentinel chart."""

import argparse
import json
import subprocess
import sys
from concurrent.futures import ThreadPoolExecutor


def config_fields(reply):
    if isinstance(reply, dict):
        return reply
    return dict(zip(reply[::2], reply[1::2], strict=True))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--context", required=True)
    parser.add_argument("--kubeconfig")
    parser.add_argument("--namespace", required=True)
    parser.add_argument("--release", required=True)
    parser.add_argument("--cluster-domain", default="cluster.local")
    args = parser.parse_args()
    base = ["kubectl", "--context", args.context, "--namespace", args.namespace, "--request-timeout=10s"]
    if args.kubeconfig:
        base.extend(["--kubeconfig", args.kubeconfig])

    def kubectl(*command, data=None):
        process = subprocess.run(base + list(command), input=data, text=True, capture_output=True, timeout=15)
        if process.returncode:
            raise RuntimeError(process.stderr.strip() or "kubectl request failed")
        return process.stdout

    def cli(pod, container, command, raw=False):
        # Passwords stay in the target container. Only these preselected operational fields are read.
        auth, port = ("REDIS_PASSWORD", 6379) if container == "redis" else ("SENTINEL_PASSWORD", 26379)
        remote = 'export REDISCLI_AUTH="$' + auth + '"; exec redis-cli -e --json --tls --cacert /run/redis-tls/ca.crt -p ' + str(port)
        output = kubectl("exec", "-i", pod, "-c", container, "--", "sh", "-c", remote, data=command + "\n")
        return output if raw else json.loads(output)

    def check_pod(pod):
        name = pod["metadata"]["name"]
        info = cli(name, "redis", "INFO replication", raw=True)
        raw_config = cli(name, "redis", "CONFIG GET port tls-port maxmemory maxmemory-policy save appendonly min-replicas-to-write min-replicas-max-lag")
        replication = dict(line.split(":", 1) for line in info.splitlines() if ":" in line)
        config = config_fields(raw_config)
        quorum = cli(name, "sentinel", "SENTINEL CKQUORUM mymaster")
        primary = cli(name, "sentinel", "SENTINEL GET-MASTER-ADDR-BY-NAME mymaster")
        return {
            "pod": name, "node": pod["spec"].get("nodeName"), "role": replication["role"],
            "healthy_replicas": int(replication.get("min_slaves_good_slaves", 0)),
            "upstream": replication.get("master_host"), "link": replication.get("master_link_status"),
            "sync_in_progress": replication.get("master_sync_in_progress"),
            "priority": replication.get("slave_priority"), "config": config,
            "quorum": quorum, "sentinel_primary": primary,
            "memory_volumes": sorted(v["name"] for v in pod["spec"]["volumes"] if v.get("emptyDir", {}).get("medium") == "Memory"),
            "has_pvc": any("persistentVolumeClaim" in v for v in pod["spec"]["volumes"]),
        }

    pods = json.loads(kubectl("get", "pods", "-l", "app.kubernetes.io/name=redis-sentinel-cache,app.kubernetes.io/instance=" + args.release,
                              "-o", "json"))["items"]
    active = [p for p in pods if not p["metadata"].get("deletionTimestamp")]
    with ThreadPoolExecutor(max_workers=3) as threads:
        rows = sorted(threads.map(check_pod, active), key=lambda row: row["pod"])
    problems = []
    masters = [row for row in rows if row["role"] == "master"]
    if len(rows) != 3 or len({row["node"] for row in rows}) != 3:
        problems.append("Expected three Redis pods on three distinct nodes")
    if len(masters) != 1:
        problems.append("Expected exactly one primary")
    else:
        master = masters[0]
        fqdn = f'{master["pod"]}.{args.release}-headless.{args.namespace}.svc.{args.cluster_domain}'
        if master["healthy_replicas"] != 2:
            problems.append("Primary does not have two healthy replicas")
        for row in rows:
            if row["sentinel_primary"] != [fqdn, "6379"] and row["sentinel_primary"] != [fqdn, 6379]:
                problems.append(row["pod"] + ": Sentinel primary differs from Redis role")
            if row is not master and (row["role"], row["upstream"], row["link"], row["sync_in_progress"], row["priority"]) != ("slave", fqdn, "up", "0", "100"):
                problems.append(row["pod"] + ": replica has not rejoined the primary")
    expected = {"port": "0", "tls-port": "6379", "save": "", "appendonly": "no", "maxmemory-policy": "noeviction",
                "min-replicas-to-write": "1", "min-replicas-max-lag": "5"}
    for row in rows:
        if not row["quorum"].startswith("OK 3 usable Sentinels"):
            problems.append(row["pod"] + ": missing Sentinel peer")
        if any(row["config"].get(k) != v for k, v in expected.items()) or int(row["config"]["maxmemory"]) <= 0:
            problems.append(row["pod"] + ": unexpected production Redis configuration")
        if row["has_pvc"] or row["memory_volumes"] != ["redis-runtime", "sentinel-runtime"]:
            problems.append(row["pod"] + ": unexpected storage")
    print(json.dumps({"full_redundancy": not problems, "pods": rows, "problems": problems}, indent=2))
    return 1 if problems else 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (KeyError, ValueError, RuntimeError, subprocess.TimeoutExpired) as exc:
        print(f"Redis health check failed: {exc}", file=sys.stderr)
        sys.exit(1)
