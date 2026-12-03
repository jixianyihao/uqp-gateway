# Round 2 work list (after round 1 and the meter fix land)

Owner decisions (2026-12-01):
- Upstream trino-gateway core changes are allowed: keep the extension points, fix their bugs.
- Keep Kafka-based metering (uqp-usage-meter).
- Website entry: standard Trino protocol first (same gateway code as analytic, serving configuration, no Redis quotas, SERVING service accounts only, website grants and guard rules, snapshot-based so it keeps working when console/MySQL/Redis are down). The custom sync/async HTTP API is switched off by default now and redone properly later.
- Real Spark Connect driver now, tested against a real local Spark Connect server (accept 1-2 GB more memory; keep everything else lean).

Gateway / core items:
1. core-adapter R12, R13, R14, R15, R26 (upstream gateway-ha extension points: slot callbacks on non-200/partial cancel, streaming threads, 404 vs lookup errors, contract tests).
2. Serving findings that still apply after the switch: gw-auth-serving F05 (validate the snapshot before swapping), F07 serving part (SERVING workload only, disabled accounts rejected: put account status into the snapshot), F08 + meter-parser-cli-deploy F17 (snapshot cache on a persistent volume), F13 serving part, F16 (Trino-protocol submissions on the website entry), and whatever of F09/F18/F22/F23 survives in the kept code behind the disabled flag.
3. From the console aligner:
   a. Analytic guard-rule selection must be deterministic: exact (cid, workload) > (cid, *) > (*, workload) > (*, *); today it takes the first unordered row, so a `*` row overrides specific rules.
   b. The console's own admin calls (usage, reset, release, Trino backends) are subject to the analytic allowed-networks check because the gateway reads the token level from uqp_sa_token; treat the console's signed admin JWT as trusted for admin endpoints (or register it), so narrowing the analytic networks cannot lock the console out.
   c. Remaining hard-coded local defaults (DB password, built-in internal token, mock URLs) must come from secrets only in non-local profiles.
4. core-adapter R11: real Spark Connect driver; local Spark Connect server manifest (lean sizing), datasource 30 pointing at it, e2e Spark checks against it.
5. E2E: the client pod should not need the internal token (meter-parser-cli-deploy F18). Change verify-all-e2e.py console calls to log in with the mock admin SSO token via /api/v1/session and use the session cookie.
6. Console: independent review of the new console code (backend security/correctness, UI vs API), then fixes.
7. Docs at the end: HLD/LLD updates for the owner's decisions (upstream changes allowed with the list of core extension points; Kafka metering; website Trino protocol with sync/async later; real Spark driver; console UI), README for uqp-platform (architecture, build, deploy, test, operate).

## From the meter fix (wf_39fe2f4f-5f4, done: 92 tests pass, verified by a checker)
Full details: tasks/w6udmq0fu.output -> result.fix.other_changes_needed / open. Must ship in the same deploy as the gateway:
- GATEWAY quota/RedisQuotaManager: use the meter's Cluster-tagged keys exactly. Slot record uqp:slot:q:{qid} (fields rg, acct, pool); tombstone uqp:done:{qid}; sets uqp:conc:rg_z:{rg}, uqp:conc:acct_z:{rg}:<acct>, uqp:conc:pool_z:{pool}; usage uqp:usage:rg:{rg}:<cpu|spark>:<day>, uqp:usage:acct:{rg}:<meter>:<day> (hash). Check whether GW-ROUTE (round 1, UQP-GW-21) matched these; if not, align one side (meter: 8 key builders in UsageStore.java + layout test).
- GATEWAY bind per Cluster slot: check the tombstone and write the slot record in one {qid} script; add to ZSETs before it and remove them on ALREADY_DONE.
- GATEWAY UQP-GW-10: release the pending slot in onQuerySubmitted when the POST already returns the final result (no nextUri).
- GATEWAY UQP-GW-26: strip client uqp.* tags; append the gateway's tags last (the meter takes the last occurrence).
- ADAPTER publishAuditOnce: recordType=COMPLETED, account=JWT sub, resourceGroup only from uqp.rg (never rg_default), sparkPool from uqp.pool, Spark usageMs = submit->terminal for every outcome, endTime at terminal, exactly one COMPLETED per query (cancel, idle reaper, drain included).
- DEPLOY 07-usage-meter.yaml: livenessProbe /livez on 8081 with timeoutSeconds 3, failureThreshold 3; Redis maxmemory-policy noeviction.
- LLD text to update: dedupe key uqp:metered:{rg}:<qid> kept until the event day + 9; record_usage split per Cluster slot; stale records skipped; new metrics (stale, redis_error, redis_retries_total), /livez rule, health port 8081.

## Tenancy (design written into HLD 5.5 and LLD 11; under review, then owner approval; build only after round 1 lands)
- Slot records also carry tenant; the meter's release must also clear uqp:conc:pool_t_z:{pool}:<tenant>.
