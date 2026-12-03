# Tenancy wiring + combined integration (after round 2's module checkers finish)

Read first: D:/code/bigdataprj/trino-gateway/handoff/HANDOFF.md. Sections 2 and 4 are binding.
Owner rules: D:/code/bigdataprj/trino-gateway/handoff/owner-decisions/. In particular, prefer mature Java components and do not hand-roll infrastructure. Say which library you used for each piece.

## Inputs
- **Design**:
  - HLD §5.5 and LLD chapter 11 (plus LLD §3.2–3.3 and §8.3).
  - HANDOFF §4 overrides the docs wherever they differ. The docs are being updated to match it in parallel.
- **Tenancy groundwork**:
  - new classes, tests and the wiring list per part;
  - results at C:/Users/ouyan/AppData/Local/Temp/claude/2c62955d75e6a95b/dda11bfe-74b1-41cd-8c5e-02e99a40b4a9/tasks/wi0wzvgrn.output, or the per-agent results in the journal at C:/Users/ouyan/.claude/projects/D--code-bigdataprj-trino-gateway/dda11bfe-74b1-41cd-8c5e-02e99a40b4a9/subagents/workflows/wf_c69d0c45-1dd/journal.jsonl.
- **Round-2 results**:
  - one JSON result line per finished agent, in C:/Users/ouyan/.claude/projects/D--code-bigdataprj-trino-gateway/dda11bfe-74b1-41cd-8c5e-02e99a40b4a9/subagents/workflows/wf_1286bf17-5a9/journal.jsonl;
  - the checker's result is the final word for its track: e2e_changes and open;
  - the round-2 brief is handoff/briefs/round2-brief.md.

## Ownership during wiring (edit only your files)
- **GATEWAY**: trino-gateway/gateway-ha/**, trino-gateway/uqp-gateway-plugin/**.
- **CONSOLE**: uqp-platform/uqp-console/**, deploy/k8s-local/apps/03-console.yaml, docker/Dockerfile.console.
- **DEPLOY**: the rest of uqp-platform/deploy/** except scripts/verify-all-e2e.py. This includes:
  - the Trino backstop seed in infra/08-mysql-setup.yaml, which becomes global → analytic/serving/other;
  - the console's Trino resource-group DB credentials (UQP_TRINO_RG_DB_*), via init-certs-and-secrets.py and grants.
- **DOCS**: the HLD and LLD only.
- **METER** (uqp-platform/uqp-usage-meter/**): adapt the groundwork change to the final model. The slot record carries `tenant` and `engine`. On release, remove the member from `uqp:conc:tenant_z:{tenant}:<engine>` in its own `{tenant}` slot. Records without these fields keep working. Tests.
- **INTEGRATION** comes after every checker. It owns verify-all-e2e.py and the cluster, and may fix any file, one change at a time, re-running that module's tests.

## Work
- **GATEWAY**:
  - Wire the tenant classes:
    - load uqp_tenant (trino_quota, spark_quota), uqp_tenant_member, the tenant columns and uqp_query_ceiling into the config snapshot, all in one read-only transaction; the allow-list uqp_tenant_allow is enforced by the console when saving, not by the gateway;
    - resolve the tenant, then match only that tenant's rules and default group;
    - take a tenant quota slot per engine in a `{tenant}` step (`uqp:conc:tenant_z:{tenant}:<trino|spark>`), alongside the existing {rg}/{pool} steps (HANDOFF §4.3 — quotas are logical, not per cluster or pool; the groundwork's per-target share sets must be adapted);
    - write `tenant` and `engine` into the slot record;
    - replace X-Trino-Client-Tags in one line with uqp.rg/wl/ds(/pool) — NO tenant tag (owner rule: tags carry only resource group, workload type and data source);
    - add tenant to the audit record;
    - send the per-query run time as min(group value, ceiling), using the ceiling when the group value is empty;
    - usage API accepts `tenant`;
    - slot release stays console-only;
    - remove uqp.default-trino-group: every group names a Trino forwarding group.
  - TENANT_QUOTA_FULL → 429 + Retry-After 5 with a Chinese reason.
  - A resource group may only point at backends on its tenant's allow-list (console enforces it; the gateway trusts the snapshot).
  - Keep all round-1/round-2 behaviour.
  - Unit tests.
- **CONSOLE**:
  - Wire TenantSchema, TenantHandler, TenantScope, TrinoBackstopWriter and the new pages.
  - Roles:
    - platform admins from UQP_CONSOLE_ADMINS; tenant admins from uqp_tenant_admin, checked on every request;
    - the internal tokens never act as admin.
  - Tenant in requests: lists and creates name the tenant in the path or a parameter; updates and deletes use the stored row's tenant; the server checks the caller administers it, and also the new tenant on a move.
  - Scope every existing handler: resource groups, rules, temporary raises, rule preview, usage, service accounts and tokens (tenant admins issue `standard` only). Data sources, website whitelist, networks, guard rules, Trino clusters and backstop, person revocation, slot release and audit stay platform-only.
  - Tenant life cycle per HANDOFF §4.2:
    - create in one save;
    - members and service accounts only point to a tenant that has a default group;
    - move a service account or resource group (with its rules) to another tenant;
    - delete per §4.2.
  - Rollback per object, through the change log: anyone who may edit the object can restore an earlier value, and the normal save checks run.
  - Run-time ceilings: edited on the protection page and included in the gateway snapshot.
  - Trino backstop:
    - the writer reconciles at start and after edits;
    - the uqp_trino_backstop table has `environment`, which is unique;
    - registering a cluster reads its /v1/info `environment`.
  - Tenant quotas: one number per engine per tenant (Trino, Spark), plus an allow-list of Trino forwarding groups and Spark pools with no numbers. There is no sum-versus-total comparison and no guarantees (HANDOFF §4.3).
  - Public tenant bootstrap: it exists, its quotas default to generous values, and its allow-list covers the backends its groups use.
  - Overview shows each tenant's current usage and shares.
  - Unit tests, and the UI working against the API.
- **DEPLOY**:
  - Backstop seed: global → analytic/serving/other, selectors on uqp.wl.
  - The console gets the Trino resource-group DB connection (secret, grants on the trino_rg schema).
  - Allow console → Trino /v1/info if a NetworkPolicy blocks it.
- **DOCS**:
  - Apply HANDOFF §4 to the HLD and LLD: tenancy text, backstop tree, ceilings, rollback, terms, glossary rows for Spark 池 and 份额, and the doc structure item 10.
  - Apply the doc-level Fable findings in handoff/results/tenancy-review-2-fable-summary.txt that §4 does not contradict.
  - Keep the docs lean, in plain Chinese, with no process information.

## Rules
- Build and test in the Docker builder: image uqp-maven-builder:25, cache volume uqp-m2-cache, tar copy, -T 1, one build at a time per track.
- No cluster changes before INTEGRATION.
- No git commits.
- User-facing text in plain Chinese.
- Return per item: done / partly / skipped, with the files, tests and build result, the e2e changes needed, open items, and the libraries chosen.

## Owner priority for INTEGRATION (2026-12-01 22:45)
The owner said 「保证spark的数据面运行」: the Spark data plane must work end to end on the local cluster with the real Spark Connect server, and this outranks polish. Cover all of the following:
- submit through the analytic gateway with a person token and with a service account;
- correct column types;
- results that span several pages;
- cancel;
- the concurrency slot is released, the usage is metered, and the tenant's Spark quota returns 429 when full.
Fix the Spark path first if anything there fails. The owner will look at the console pages afterwards and adjust the logic, so pages must load and work, but they need no polish.

## Table and API contract (agreed with the console wiring, 2026-12-01 22:55)
These names and columns are binding for all code and docs. They replace uqp_tenant_share and the earlier per-target shares.
- uqp_tenant(id, name, trino_quota INT NOT NULL DEFAULT 0, spark_quota INT NOT NULL DEFAULT 0, updated_by, updated_at). One quota per engine per tenant; 0 means no business-table queries on that engine.
- uqp_tenant_allow(tenant, kind 'TRINO'|'SPARK', target), PK(tenant,kind,target): the allow-list of Trino forwarding groups and Spark pools, with no numbers.
- uqp_tenant_member(kind 'DEPT'|'PERSON', value, tenant), PK(kind,value); uqp_tenant_admin(tenant, account).
- uqp_resource_group.tenant and uqp_service_account.tenant: VARCHAR(32) NOT NULL DEFAULT 'public'.
- uqp_query_ceiling(id=1, trino_max_run_time_sec, spark_max_run_time_sec). The gateway sends min(group value, ceiling), or the ceiling when the group value is NULL.
- uqp_trino_backstop(cluster, part 'global'|'analytic'|'serving'|'other', environment, max_concurrency, max_queued, memory_mb, weight, updated_by, updated_at), PK(cluster,part), UNIQUE(environment,part).
- Redis key uqp:conc:tenant_z:{<tenant>}:trino|spark. The slot record carries `tenant` and `engine`. When the quota is full, return code TENANT_QUOTA_FULL → 429 + Retry-After 5.
- The gateway's GET /uqp/v1/usage?tenant=<id> returns {"tenant":"<id>","trinoConcurrency":N,"sparkConcurrency":M}, counted from those sets.
- The console mounts the Trino resource-group DB settings from Secret uqp-console-trino-rg (keys url/user/password) as UQP_TRINO_RG_DB_URL/USER/PASSWORD, unless the deploy wiring named another; INTEGRATION reconciles.

## Final gateway details (from the updated LLD, 2026-12-01 23:05)
- Slot steps run in this order: {rg} → {tenant} (Trino and Spark) → {pool} (Spark). If a later step fails, undo the earlier ones.
- The slot record has fields rg and acct. Trino and Spark queries add `tenant` and `engine`, where engine is lowercase `trino` or `spark` and exactly the key suffix. Spark queries add `pool`.
- Read slot records with one HGET per field, giving '' when a field is missing. This works around the jedis-mock HMGET-in-Lua bug and handles old records.
- The tenant set key must be byte-identical to io.uqp.meter.UsageStore.tenantSetKey: "uqp:conc:tenant_z:{" + tenant + "}:" + engine. Tests assert the literals uqp:conc:tenant_z:{bi}:trino and uqp:conc:tenant_z:{bi}:spark.
- A quota of 0 refuses every business-table query; it never means unlimited. Statements that read no table take no slot.
- Slot release is by queryId only and is platform-admin only.
- Read the final LLD §2.5, §2.8 and §3.1–3.3 and §11 before coding; they are the source of truth.
- The config snapshot is loaded in one read-only transaction per reload. The gateway does not read uqp_tenant_allow.
- Console scope overrides from the final LLD §11.3:
  - tenant admins get a read-only data-source list (cid, name, engine);
  - tenant admins see and restore their own tenant's change records;
  - a tenant's default group cannot be deleted or moved while the tenant exists.
