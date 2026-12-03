#!/usr/bin/env python3
"""Idempotently seed realistic enterprise tenants, resource groups, rules, and service accounts via uqp-console REST API."""

import argparse
import http.cookiejar
import json
import ssl
import sys
import urllib.error
import urllib.request

TRINO_GROUP = "adhoc"
SPARK_POOL = "pool-a"

TENANTS = [
    {
        "id": "tablet_pc_test",
        "name": "平板PC测试",
        "trinoQuota": 20,
        "sparkQuota": 8,
        "admins": ["tablet_admin"],
        "deptId": "D_TERM_TABLET_PC",
        "deptPath": ["D0", "D_TERM", "D_TERM_TABLET_PC"],
        "defaultGroup": {
            "name": "rg_tablet_default",
            "maxConcurrency": 12,
            "maxConcurrencyPerAccount": 4,
            "trinoMaxRunTimeSec": 600,
            "sparkMaxRunTimeSec": 3600,
        },
        "extraGroups": [
            {
                "name": "rg_tablet_etl",
                "maxConcurrency": 8,
                "maxConcurrencyPerAccount": 3,
                "trinoMaxRunTimeSec": 1800,
                "sparkMaxRunTimeSec": 7200,
            },
        ],
        "rules": [
            {"priority": 10, "resourceGroup": "rg_tablet_etl", "workloads": ["ETL"]},
        ],
        "serviceAccounts": [
            {"account": "svc_tablet_ci", "workload": "ETL", "ownerId": "tablet-ci-pipeline"},
        ],
    },
    {
        "id": "iot",
        "name": "IOT",
        "trinoQuota": 25,
        "sparkQuota": 10,
        "admins": ["iot_admin"],
        "deptId": "D_TERM_IOT",
        "deptPath": ["D0", "D_TERM", "D_TERM_IOT"],
        "defaultGroup": {
            "name": "rg_iot_default",
            "maxConcurrency": 15,
            "maxConcurrencyPerAccount": 4,
            "trinoMaxRunTimeSec": 600,
            "sparkMaxRunTimeSec": 3600,
        },
        "extraGroups": [
            {
                "name": "rg_iot_etl",
                "maxConcurrency": 10,
                "maxConcurrencyPerAccount": 3,
                "trinoMaxRunTimeSec": 1800,
                "sparkMaxRunTimeSec": 7200,
            },
            {
                "name": "rg_iot_agent",
                "maxConcurrency": 8,
                "maxConcurrencyPerAccount": 2,
                "trinoMaxRunTimeSec": 300,
                "sparkMaxRunTimeSec": 1800,
            },
        ],
        "rules": [
            {"priority": 10, "resourceGroup": "rg_iot_etl", "workloads": ["ETL"]},
            {"priority": 20, "resourceGroup": "rg_iot_agent", "workloads": ["AGENT"]},
        ],
        "serviceAccounts": [
            {"account": "svc_iot_pipeline", "workload": "ETL", "ownerId": "iot-telemetry-etl"},
            {"account": "svc_iot_agent", "workload": "AGENT", "ownerId": "iot-diag-agent"},
        ],
    },
    {
        "id": "nova",
        "name": "Nova",
        "trinoQuota": 30,
        "sparkQuota": 12,
        "admins": ["nova_admin"],
        "deptId": "D_TERM_NOVA",
        "deptPath": ["D0", "D_TERM", "D_TERM_NOVA"],
        "defaultGroup": {
            "name": "rg_nova_default",
            "maxConcurrency": 16,
            "maxConcurrencyPerAccount": 5,
            "trinoMaxRunTimeSec": 600,
            "sparkMaxRunTimeSec": 3600,
        },
        "extraGroups": [
            {
                "name": "rg_nova_etl",
                "maxConcurrency": 12,
                "maxConcurrencyPerAccount": 4,
                "trinoMaxRunTimeSec": 1800,
                "sparkMaxRunTimeSec": 7200,
            },
            {
                "name": "rg_nova_vip",
                "maxConcurrency": 10,
                "maxConcurrencyPerAccount": 5,
                "trinoMaxRunTimeSec": 1200,
                "sparkMaxRunTimeSec": 5400,
            },
        ],
        "rules": [
            {"priority": 10, "resourceGroup": "rg_nova_vip", "accounts": ["nova_admin"]},
            {"priority": 20, "resourceGroup": "rg_nova_etl", "workloads": ["ETL"]},
        ],
        "serviceAccounts": [
            {"account": "svc_nova_release", "workload": "ETL", "ownerId": "nova-release-gate"},
        ],
    },
    {
        "id": "wearable_test",
        "name": "穿戴测试",
        "trinoQuota": 18,
        "sparkQuota": 6,
        "admins": ["wearable_admin"],
        "deptId": "D_TERM_WEARABLE",
        "deptPath": ["D0", "D_TERM", "D_TERM_WEARABLE"],
        "defaultGroup": {
            "name": "rg_wearable_default",
            "maxConcurrency": 10,
            "maxConcurrencyPerAccount": 3,
            "trinoMaxRunTimeSec": 600,
            "sparkMaxRunTimeSec": 3600,
        },
        "extraGroups": [
            {
                "name": "rg_wearable_etl",
                "maxConcurrency": 8,
                "maxConcurrencyPerAccount": 3,
                "trinoMaxRunTimeSec": 1800,
                "sparkMaxRunTimeSec": 7200,
            },
        ],
        "rules": [
            {"priority": 10, "resourceGroup": "rg_wearable_etl", "workloads": ["ETL"]},
        ],
        "serviceAccounts": [
            {"account": "svc_wearable_autotest", "workload": "ETL", "ownerId": "wearable-autotest"},
        ],
    },
    {
        "id": "flagship_test",
        "name": "旗舰测试",
        "trinoQuota": 40,
        "sparkQuota": 16,
        "admins": ["flagship_admin"],
        "deptId": "D_TERM_FLAGSHIP",
        "deptPath": ["D0", "D_TERM", "D_TERM_FLAGSHIP"],
        "defaultGroup": {
            "name": "rg_flagship_default",
            "maxConcurrency": 20,
            "maxConcurrencyPerAccount": 6,
            "trinoMaxRunTimeSec": 900,
            "sparkMaxRunTimeSec": 5400,
        },
        "extraGroups": [
            {
                "name": "rg_flagship_etl",
                "maxConcurrency": 16,
                "maxConcurrencyPerAccount": 4,
                "trinoMaxRunTimeSec": 2400,
                "sparkMaxRunTimeSec": 7200,
            },
            {
                "name": "rg_flagship_release",
                "maxConcurrency": 12,
                "maxConcurrencyPerAccount": 6,
                "trinoMaxRunTimeSec": 1800,
                "sparkMaxRunTimeSec": 7200,
            },
        ],
        "rules": [
            {"priority": 10, "resourceGroup": "rg_flagship_release", "accounts": ["flagship_admin"]},
            {"priority": 20, "resourceGroup": "rg_flagship_etl", "workloads": ["ETL"]},
        ],
        "serviceAccounts": [
            {"account": "svc_flagship_ci", "workload": "ETL", "ownerId": "flagship-ci-runner"},
            {"account": "svc_flagship_agent", "workload": "AGENT", "ownerId": "flagship-triage-agent"},
        ],
    },
    {
        "id": "hisilicon_2012",
        "name": "2012海思",
        "trinoQuota": 50,
        "sparkQuota": 20,
        "admins": ["hisilicon_admin"],
        "deptId": "D_2012_HISILICON",
        "deptPath": ["D0", "D_2012", "D_2012_HISILICON"],
        "defaultGroup": {
            "name": "rg_hisilicon_default",
            "maxConcurrency": 24,
            "maxConcurrencyPerAccount": 6,
            "trinoMaxRunTimeSec": 1200,
            "sparkMaxRunTimeSec": 7200,
        },
        "extraGroups": [
            {
                "name": "rg_hisilicon_spark",
                "maxConcurrency": 16,
                "maxConcurrencyPerAccount": 4,
                "trinoMaxRunTimeSec": 2400,
                "sparkMaxRunTimeSec": 10800,
            },
            {
                "name": "rg_hisilicon_agent",
                "maxConcurrency": 10,
                "maxConcurrencyPerAccount": 3,
                "trinoMaxRunTimeSec": 600,
                "sparkMaxRunTimeSec": 3600,
            },
        ],
        "rules": [
            {"priority": 10, "resourceGroup": "rg_hisilicon_spark", "workloads": ["ETL"]},
            {"priority": 20, "resourceGroup": "rg_hisilicon_agent", "workloads": ["AGENT"]},
        ],
        "serviceAccounts": [
            {"account": "svc_hisilicon_sim", "workload": "ETL", "ownerId": "hisilicon-sim-etl"},
            {"account": "svc_hisilicon_ai", "workload": "AGENT", "ownerId": "hisilicon-ai-agent"},
        ],
    },
    {
        "id": "swe",
        "name": "软工",
        "trinoQuota": 30,
        "sparkQuota": 12,
        "admins": ["swe_admin"],
        "deptId": "D_SWE_ENG",
        "deptPath": ["D0", "D_SWE", "D_SWE_ENG"],
        "defaultGroup": {
            "name": "rg_swe_default",
            "maxConcurrency": 16,
            "maxConcurrencyPerAccount": 5,
            "trinoMaxRunTimeSec": 600,
            "sparkMaxRunTimeSec": 3600,
        },
        "extraGroups": [
            {
                "name": "rg_swe_ci",
                "maxConcurrency": 12,
                "maxConcurrencyPerAccount": 4,
                "trinoMaxRunTimeSec": 1800,
                "sparkMaxRunTimeSec": 7200,
            },
            {
                "name": "rg_swe_agent",
                "maxConcurrency": 10,
                "maxConcurrencyPerAccount": 3,
                "trinoMaxRunTimeSec": 300,
                "sparkMaxRunTimeSec": 1800,
            },
        ],
        "rules": [
            {"priority": 10, "resourceGroup": "rg_swe_ci", "workloads": ["ETL"]},
            {"priority": 20, "resourceGroup": "rg_swe_agent", "workloads": ["AGENT"]},
        ],
        "serviceAccounts": [
            {"account": "svc_swe_metrics", "workload": "ETL", "ownerId": "swe-metrics-etl"},
            {"account": "svc_swe_copilot", "workload": "AGENT", "ownerId": "swe-copilot-agent"},
        ],
    },
]


class ConsoleClient:
    def __init__(self, base_url: str):
        self.base_url = base_url.rstrip("/")
        self.cj = http.cookiejar.CookieJar()
        ctx = ssl._create_unverified_context()
        self.opener = urllib.request.build_opener(
            urllib.request.HTTPCookieProcessor(self.cj),
            urllib.request.HTTPSHandler(context=ctx),
        )

    def request(self, method: str, path: str, body=None):
        data = None
        headers = {"Accept": "application/json"}
        if body is not None:
            data = json.dumps(body, ensure_ascii=False).encode("utf-8")
            headers["Content-Type"] = "application/json; charset=utf-8"
        req = urllib.request.Request(self.base_url + path, data=data, headers=headers, method=method)
        try:
            with self.opener.open(req, timeout=15) as resp:
                raw = resp.read().decode("utf-8")
                return resp.status, json.loads(raw) if raw else {}
        except urllib.error.HTTPError as e:
            raw = e.read().decode("utf-8", errors="replace")
            raise RuntimeError(f"{method} {path} -> HTTP {e.code}: {raw}") from e

    def login(self, token: str):
        status, data = self.request("POST", "/api/v1/session", {"token": token})
        if status != 200:
            raise RuntimeError(f"Login failed: {status} {data}")
        return data


def main():
    parser = argparse.ArgumentParser(description="Seed realistic enterprise tenants into uqp-console")
    parser.add_argument("--base-url", default="https://localhost:8443", help="uqp-console base URL")
    parser.add_argument("--token", default="person-vip", help="platform admin login token")
    args = parser.parse_args()

    client = ConsoleClient(args.base_url)
    session = client.login(args.token)
    print(f"Logged in as {session.get('account')} (platformAdmin={session.get('platformAdmin')})")

    existing_tenants = {t["id"]: t for t in client.request("GET", "/api/v1/tenants")[1].get("tenants", [])}
    existing_groups = {g["name"]: g for g in client.request("GET", "/api/v1/resource-groups")[1].get("resourceGroups", [])}
    existing_rules = {
        (r["tenant"], r["priority"]): r
        for r in client.request("GET", "/api/v1/rules")[1].get("rules", [])
    }
    existing_sas = {sa["account"]: sa for sa in client.request("GET", "/api/v1/service-accounts")[1].get("serviceAccounts", [])}

    counts = {"tenants": 0, "members": 0, "groups": 0, "rules": 0, "serviceAccounts": 0}

    for spec in TENANTS:
        tid = spec["id"]
        if tid not in existing_tenants:
            dg = dict(spec["defaultGroup"])
            dg.update({"isDefault": True, "trinoGroup": TRINO_GROUP, "sparkPool": SPARK_POOL})
            payload = {
                "id": tid,
                "name": spec["name"],
                "trinoQuota": spec["trinoQuota"],
                "sparkQuota": spec["sparkQuota"],
                "trinoGroups": [TRINO_GROUP],
                "sparkPools": [SPARK_POOL],
                "admins": spec["admins"],
                "defaultGroup": dg,
            }
            client.request("POST", "/api/v1/tenants", payload)
            counts["tenants"] += 1
            existing_groups[dg["name"]] = {"name": dg["name"], "tenant": tid}
            existing_tenants[tid] = {"id": tid, "members": []}
            print(f"  [+] tenant {tid} ({spec['name']}) + default group {dg['name']}")
        else:
            print(f"  [=] tenant {tid} ({spec['name']}) already exists")

        members = {(m["kind"], m["value"]) for m in existing_tenants[tid].get("members", [])}
        if ("DEPT", spec["deptId"]) not in members:
            client.request("POST", f"/api/v1/tenants/{tid}/members", {"kind": "DEPT", "value": spec["deptId"]})
            counts["members"] += 1
            print(f"  [+] member {tid} <- DEPT:{spec['deptId']}")

        for g in spec["extraGroups"]:
            if g["name"] not in existing_groups:
                payload = dict(g)
                payload.update({
                    "tenant": tid,
                    "isDefault": False,
                    "trinoGroup": TRINO_GROUP,
                    "sparkPool": SPARK_POOL,
                })
                client.request("POST", "/api/v1/resource-groups", payload)
                counts["groups"] += 1
                existing_groups[g["name"]] = {"name": g["name"], "tenant": tid}
                print(f"  [+] resource group {g['name']} (tenant={tid})")

        for r in spec["rules"]:
            key = (tid, r["priority"])
            if key not in existing_rules:
                payload = {
                    "priority": r["priority"],
                    "resourceGroup": r["resourceGroup"],
                    "accounts": r.get("accounts", []),
                    "dataRoles": r.get("dataRoles", []),
                    "depts": r.get("depts", []),
                    "workloads": r.get("workloads", []),
                    "dataSources": r.get("dataSources", []),
                    "timeWindows": r.get("timeWindows", []),
                }
                client.request("POST", "/api/v1/rules", payload)
                counts["rules"] += 1
                existing_rules[key] = payload
                print(f"  [+] rule {tid} p{r['priority']} -> {r['resourceGroup']}")

        for sa in spec["serviceAccounts"]:
            if sa["account"] not in existing_sas:
                payload = {
                    "account": sa["account"],
                    "tenant": tid,
                    "ownerType": "APP",
                    "ownerId": sa["ownerId"],
                    "deptId": spec["deptId"],
                    "deptPath": spec["deptPath"],
                    "workload": sa["workload"],
                    "status": "ACTIVE",
                }
                client.request("POST", "/api/v1/service-accounts", payload)
                counts["serviceAccounts"] += 1
                existing_sas[sa["account"]] = payload
                print(f"  [+] service account {sa['account']} ({sa['workload']}, tenant={tid})")

    print(
        f"Done. Created: tenants={counts['tenants']}, members={counts['members']}, "
        f"extraGroups={counts['groups']}, rules={counts['rules']}, serviceAccounts={counts['serviceAccounts']}"
    )


if __name__ == "__main__":
    try:
        main()
    except Exception as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        sys.exit(1)
