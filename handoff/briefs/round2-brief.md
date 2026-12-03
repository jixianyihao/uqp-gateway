# UQP round 2: carry out the owner's decisions and close the round-1 leftovers

## Baseline and scope
- Design baseline: the on-disk docs, which the owner confirmed (「按最新的来进行实现」):
  - HLD: D:/code/bigdataprj/trino-gateway/unified-query-gateway-hld-v2.md
  - LLD: D:/code/bigdataprj/trino-gateway/unified-query-gateway-lld-v2.md
  Implement what they describe.
- Two exceptions:
  - HLD §5.5 and LLD §11 (tenancy) are still under review. Do NOT implement tenancy this round.
  - Do NOT edit the HLD or LLD at all. A later step updates the docs; list any doc corrections you find under `open`.
- Internal enterprise tool. Security means trustworthy identity, not resistance to deliberate attacks. Keep changes small and correct.

## Owner decisions (binding)
1. Upstream trino-gateway core changes are allowed. Keep the extension points in LLD §1.1 and fix their bugs.
2. Metering stays on Kafka in uqp-usage-meter, which is already fixed. The gateway's Redis key names already match the meter's; do not rename keys.
3. Website entry: the standard Trino protocol comes first, on the serving gateway group. It runs the same code with the serving config:
   - no Redis, no config DB, no SQL parser;
   - SERVING service accounts only;
   - cid whitelist, lexical read-only check, read-only DB account;
   - snapshot-based, so it keeps working while console, MySQL and Redis are down.
   The custom HTTP API (/uqp/v1/query/sync|async) goes behind a flag that defaults to off and will be redone later. Keep it compiling; don't polish it.
4. Real Spark Connect driver now, tested against a real local Spark Connect server. 1–2 GB of extra memory is accepted; keep everything else lean.
5. Deliver a mature project:
   - core code reviewed;
   - the console UI controls every limit;
   - build and deploy scripts;
   - tests;
   - no secrets in the repo.
6. Keep the local cluster lean:
   - 1 replica each for the gateways and the serving db-adapter;
   - Trino heap 1g;
   - small requests and limits.

## Inputs to read (details live there, not here)
- Round-1 results: C:/Users/ouyan/AppData/Local/Temp/claude/2c62955d75e6a95b/dda11bfe-74b1-41cd-8c5e-02e99a40b4a9/tasks/w14r5cza6.output
  - JSON: result[] per track.
  - Each `check` has the checker's final results, e2e_changes and open items; also see `auth`, `route` and `fix`.
- Meter fix results: .../tasks/w6udmq0fu.output
  - result.fix.other_changes_needed, result.fix.open, result.check.
- Original confirmed findings with verdicts: .../scratchpad/ui/review-confirmed.json
  - IDs repeat across areas, so always use area + id.
- Round-2 notes: .../scratchpad/ui/round2-notes.md
- Console API and UI contract: .../scratchpad/ui/console-spec.md
(... = C:/Users/ouyan/AppData/Local/Temp/claude/2c62955d75e6a95b/dda11bfe-74b1-41cd-8c5e-02e99a40b4a9)

## Cross-track contracts (every track follows these exactly)

**C1 Console over HTTPS on 8443 (LLD §8.2)**
- Certificate: Secret `uqp-console-tls` (tls.crt, tls.key), signed by the platform internal CA that init-certs-and-secrets.py already creates.
- SANs:
  - uqp-console
  - uqp-console.uqp
  - uqp-console.uqp.svc
  - uqp-console.uqp.svc.cluster.local
  - localhost
  - 127.0.0.1
- Service `uqp-console` exposes 8443, with no plain-HTTP port.
- Callers trust ConfigMap `uqp-ca-bundle` (key ca.crt). Fixed URLs:
  - Serving snapshot: https://uqp-console.uqp.svc.cluster.local:8443/internal/v1/serving/snapshot
  - Adapter credentials: https://uqp-console.uqp.svc.cluster.local:8443/internal/v1/datasources/{cid}/connection?usage=analytic|serving
- The console's own calls to the gateways are unchanged.

**C2 One internal token per caller (round-1 F18 remainder)**
- Secret `uqp-internal-tokens` has two keys:
  - `serving`: mounted only by the serving gateway;
  - `adapter`: mounted only by the db-adapters.
- The console mounts both. It accepts `serving` only on /internal/v1/serving/** and `adapter` only on /internal/v1/datasources/**.
- Neither token opens /api/**. /api/** needs a console session: POST /api/v1/session {"token": "<SSO token>"} sets cookie uqp_console_session.
- The spark-adapter needs no internal token.
- Secret `uqp-internal-api-token` is removed everywhere.

**C3 Website entry on the Trino protocol**
- The serving gateway serves:
  - POST /v1/statement;
  - paging GET/HEAD/DELETE;
  - GET /v1/info;
  - probes.
- `uqp.serving.http-api.enabled` (default false) gates /uqp/v1/query/**. When it is off, those paths get 403 PATH_DENIED.
- The serving snapshot contains:
  - ACTIVE service accounts only, with their status;
  - servingGrants;
  - revoked jtis;
  - guard rules;
  - the datasource and adapter-group maps.
- The serving snapshot cache sits on a PVC `uqp-gateway-serving-cache`, mounted at /var/cache/uqp.
- On serving: http-server.process-forwarded=false and empty trusted-proxy CIDRs locally.

**C4 Local Spark**
- A real Spark Connect server replaces the bridge mock: Deployment and Service `uqp-spark-connect`, gRPC on 15002, in infra/07-spark-connect.yaml.
- Datasource cid 30 (catalog c30) keeps using its Spark pool (check the current pool name). That pool's spark-adapter connects to sc://uqp-spark-connect.uqp.svc.cluster.local:15002.
- Token auth: use the shared token (Secret uqp-scs-token) if the Spark version supports it. Check the Spark docs, e.g. Spark 4.x Connect authentication. Otherwise run without auth locally, keep the token mount for the contract, and say so.

**C5 Result-size caps**
- Per the HLD, Spark has no row or byte caps, only the 3 h run-time limit.
- The gateway sends the db guard caps (uqp_max_result_rows/bytes) only for db-adapter data sources.
- The adapter applies row and byte caps only when the request carries them, or for db engines as a safety default. It never applies them to SPARK when they are absent.

**C6 Integration phase only**
- Only the integration phase touches the cluster (build, deploy, e2e) and edits deploy/k8s-local/scripts/verify-all-e2e.py.
- Tracks may use read-only kubectl.

## Ownership (edit only files you own)
- **GATEWAY** owns trino-gateway/gateway-ha/** and trino-gateway/uqp-gateway-plugin/**, including its pom. It runs two passes in sequence.
- **ADAPTER** owns:
  - uqp-platform/uqp-adapter/**
  - deploy/k8s-local/infra/07-spark-connect.yaml
  - deploy/k8s-local/apps/05-spark-adapter.yaml
  - deploy/k8s-local/docker/Dockerfile.adapter
- **CONSOLE** owns:
  - uqp-platform/uqp-console/** (code, UI, tests)
  - deploy/k8s-local/apps/03-console.yaml
  - deploy/k8s-local/docker/Dockerfile.console
- **DEPLOY** owns:
  - everything else under uqp-platform/deploy/**, except the files above, Dockerfile.client and scripts/verify-all-e2e.py;
  - uqp-platform/pom.xml (parent only);
  - .gitignore and .dockerignore;
  - Dockerfile.gateway, Dockerfile.meter and Dockerfile.builder;
  - scripts/build.ps1, deploy.ps1, init-certs-and-secrets.py and its tests;
  - the deploy README.
- **CLI** owns uqp-platform/bd-cli/** and deploy/k8s-local/docker/Dockerfile.client.
- **INTEGRATION** comes after every checker. It owns verify-all-e2e.py and the cluster. It may edit any file to fix an integration failure, one change at a time, re-running that module's unit tests.
- Nobody edits uqp-platform/uqp-usage-meter or uqp-platform/uqp-sql-parser. If one of them needs a change, list it under `open`.

## Work lists

### GATEWAY pass 1: core and analytic
- (a) gateway-ha extension points:
  - core-adapter R12: slot callbacks on non-200 responses and partial cancel.
  - R13:
    - on DELETE, release the slot only once the backend confirms;
    - a 404/410 on a paging request whose slug does not match must not free a running query's slot (adapter-track open o1).
  - R14: streaming threads.
  - R15: 404 only for "not found", 503 QUERY_LOOKUP_FAILED for lookup errors.
  - R26: contract tests F1–F4 from LLD §9.2.
  - UQP-GW-10 remainder: onQuerySubmitted says whether the POST response is final, and a final response releases instead of binding.
  - UQP-GW-11 remainder: a hook for submissions that fail after beforeRoute. It releases the pending slot and records REJECTED with stage FORWARD.
  - R19 remainder: a HEAD heartbeat renews the slot.
- (b) GET /v1/info on both entries answers per LLD §2.1, statically or by forwarding to a healthy Trino of the default Trino data source, so JDBC getDatabaseProductVersion works with defaultRoutingGroup _none and fallbacks off.
- (c) Analytic guard-rule selection is deterministic: exact (cid, workload) > (cid, *) > (*, workload) > (*, *).
- (d) The console's admin calls (usage, reset, release, backends) skip the analytic allowed-networks check when the caller is authenticated as svc_uqp_console. Narrowing the networks must not lock the console out.
- (e) An empty trino_group no longer silently defaults to 'adhoc'. Reject it at config load with a clear log line, or resolve it explicitly from the default Trino data source.
- (f) The SHOW CATALOGS reply carries a varchar typeSignature with proper arguments, so trino-jdbc parses it.
- (g) C5: send guard caps only for db data sources.
- (h) Add the jedis-mock test dependency (or equivalent) so the Lua script tests run in every build without UQP_TEST_REDIS.
- (i) Local-only defaults (DB password, built-in tokens, mock URLs) apply only in an explicit local profile. Non-local profiles must get them from secrets.
- (j) F04 remainder: a missing uqp_service_account, uqp_sa_token or uqp_person_revocation table counts as a failed reload, so the last good snapshot stays.

### GATEWAY pass 2: website entry (C3)
- Trino protocol on serving, with the HTTP API flag off.
- Serving findings:
  - gw-auth-serving F05: validate the snapshot before swapping it in;
  - F07: SERVING accounts only, and disabled accounts rejected through the account status in the snapshot;
  - F08 + meter-parser-cli-deploy F17: snapshot cache on the PVC path, plus tests for serving and the snapshot store;
  - F13 (serving part);
  - F15 (serving REJECTED records);
  - F16: Trino-protocol submissions on the website entry, with cid whitelist, lexical read-only check and guard rules;
  - whatever of F09, F18, F22 and F23 still applies to the kept code.
- Snapshot fetched over HTTPS with the CA bundle (C1) and the `serving` token (C2).
- A 30 s snapshot cycle stays.

### ADAPTER
- (a) core-adapter R11: a real SparkConnectDriver.
  - Use the Spark Connect JVM client or gRPC with the Spark Connect protos. Choose what runs on the adapter image's JDK, and document the JVM flags it needs.
  - Map Spark types to Trino types correctly, not everything as varchar.
  - Take the default schema from X-Trino-Schema.
  - Cancellation works.
  - usageMs follows the meter contract.
  - Test it against a throwaway local Spark Connect container in Docker.
- (b) C4: lean local Spark Connect server.
  - local[2], driver memory about 1–1.5 GiB.
  - Image pinned by digest.
  - Readiness probe; non-root if the image allows.
  - Update 05-spark-adapter.yaml.
- (c) Official ClickHouse JDBC driver, and Doris through the MySQL driver, each with unit tests. There is no live ClickHouse locally.
- (d) Parser-cli open o5: after any non-SELECT statement, roll back and reset or evict the pooled JDBC connection.
- (e) The COMPLETED record follows the meter's other_changes_needed exactly:
  - recordType;
  - account;
  - resourceGroup taken only from uqp.rg;
  - sparkPool taken from uqp.pool;
  - usageMs;
  - endTime;
  - exactly one record per query, including cancel, idle reaper and drain.
- (f) C5 caps.
- (g) Dockerfile.adapter: add -XX:+ExitOnOutOfMemoryError and the JVM flags the Spark client needs.
- (h) Credentials fetch over HTTPS (C1) with the `adapter` token file (C2). Honour the console's version/ETag, which the CONSOLE track adds.

### CONSOLE
- (a) An independent review of the console code, then fixes:
  - backend security and correctness;
  - UI against the API;
  - every page works against the final API.
- (b) Round-1 items aimed at the console (read the gateway, adapter and deploy checkers' open lists):
  - fix the NetworkHandler message: an empty list now admits nobody;
  - restrict backend names to [A-Za-z0-9_-];
  - scheduling strategies offered per group type, as the gateway checker's o7 says (read the full text);
  - version and ETag on the connection endpoint;
  - the serving snapshot per C3;
  - per-caller tokens with path scopes (C2);
  - Dockerfile and manifest run as non-root with a read-only root fs and a writable tmp.
- (c) HTTPS on 8443 (C1). Remove the Bearer internal token on /api/**.
- (d) Every limit in HLD §5.2 must be editable in the UI:
  - resource-group limits, including per-query limits;
  - temporary raises;
  - guard rules;
  - networks;
  - Spark pool totals;
  - adapter caps.
  Trino's own resource-group writing waits for tenancy (LLD §11.4), so don't build it now.
- (e) Keep the existing design tokens and page set. Add tests for every fix.

### DEPLOY
- (a) Serving config per C3, including the PVC and https snapshot URL with the CA mount.
- (b) Analytic dataStore jdbcUrl gets connectTimeout=1000&socketTimeout=3000. Run the JMX Prometheus agent on 9404 for both gateways and expose the port. Document the alerts; there is no Prometheus locally.
- (c) hive.non-managed-table-creates-enabled=false on any Hive catalog. Leave the Trino resource-group seed as it is (tenancy will change it).
- (d) 06-sql-parser.yaml: requests equal to limits, and WEB_CONCURRENCY equal to the CPU limit.
- (e) 07-usage-meter.yaml: livenessProbe /livez on 8081 with timeoutSeconds 3 and failureThreshold 3.
- (f) Redis:
  - maxmemory-policy noeviction;
  - requirepass from a generated secret;
  - make sure the gateway and the meter pass it through uqp.redis.uri / their env without logging it. If code changes are needed, list them under `open` for the owning track.
- (g) Kafka: create the audit topics explicitly (uqp-audit-gateway, uqp-audit-adapter, uqp-audit-trino) with max.message.bytes ≥ 5 MB.
- (h) NetworkPolicies per LLD §8.1, only where they don't break local flows. Check whether the local CNI enforces them and say so.
- (i) init-certs-and-secrets.py:
  - adds the console TLS certificate (C1), `uqp-internal-tokens` (C2) and the Redis password;
  - removes uqp-internal-api-token;
  - keeps rotation re-runnable;
  - documents the rotation procedure that the integration phase will run (round-1 deploy open o3).
- (j) 04-db-adapters.yaml:
  - serving pod memory: limit 768Mi, or UQP_MAX_CONCURRENCY 12;
  - mount the `adapter` token key only;
  - mount the CA bundle for HTTPS credentials.
- (k) build.ps1 and deploy.ps1 cover every image and manifest change, with immutable tags.

### CLI
- (a) Rebase bd-cli on the official trino-cli 484 sources, as LLD §10 describes:
  - the 5 upstream files with minimal instrumentation, plus the io.trino.cli.bd.* package;
  - config lookup order;
  - --cid;
  - built-in CA;
  - agent guard with its three truncations and the spill file;
  - SQLite history with the LLD schema, including FTS5;
  - subcommands catalogs, history, history top, rerun, save, run, export, import.
  Target bytecode Java 11 per the LLD, unless impossible; report it either way.
- (b) Keep the E6 flows working, or list exactly what the e2e must change.
- (c) Dockerfile.client builds the new bd-cli. The client image keeps its read-only root fs.

### INTEGRATION (after all checkers)
- (a) verify-all-e2e.py:
  - console session login (round-1 deploy e1);
  - X-Trino-Schema / --schema additions (gateway e1/e2);
  - serving via the Trino protocol;
  - console over HTTPS with the CA;
  - real Spark checks: types, cancel, usage;
  - the suggested negative checks (gateway e4–e10);
  - the meter replay check (LLD E2);
  - the new bd-cli flows;
  - copy the script with `kubectl exec -i ... sh -c 'cat > /tmp/verify-all-e2e.py'` (deploy e2).
- (b) Rotate the secrets that still equal old literals, using the deploy track's documented procedure.
- (c) Loop until green, then report exact pass/fail counts and the image tag:
  - build.ps1 (unique tag);
  - deploy.ps1;
  - wait for the rollout;
  - run the e2e;
  - fix whatever failed.
- (d) Stay inside the lean memory budget.

## Rules for every agent
- Fix each item properly, with the smallest correct change. If an item turns out wrong or already done, say so with evidence instead of changing code.
- Add unit tests that would have caught each bug.
- Build and test only your module, in the Docker builder:
  - image uqp-maven-builder:25;
  - Maven cache volume uqp-m2-cache;
  - copy sources onto the container's own filesystem with tar, excluding target/ and .generated;
  - -T 1, one build at a time within your track.
  - Gateway: build from D:/code/bigdataprj/trino-gateway/trino-gateway with -pl gateway-ha,uqp-gateway-plugin, and run the plugin tests plus the gateway-ha tests you touch.
  - Python: run in a throwaway python:3.12 container.
- Do not change the cluster (no kubectl apply/delete/scale/set image/rollout). Read-only kubectl is fine. Only INTEGRATION deploys.
- Do not commit to git. Do not edit the HLD/LLD.
- User-facing messages in plain Chinese; code comments in English, short.
- Return per item: fixed / partly / not-a-bug / skipped, with the files changed and the test that covers it. Also return:
  - the build and test result;
  - exact e2e changes needed;
  - open items, including doc corrections.
