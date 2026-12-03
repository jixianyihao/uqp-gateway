# Tenancy groundwork (runs while UQP round 2 is still editing the code)

The owner asked to go faster and to build in parallel (「快速点吧，其他的地方同步实现么」).

## Design
The design is fixed in the docs:
- HLD §5.5: D:/code/bigdataprj/trino-gateway/unified-query-gateway-hld-v2.md
- LLD chapter 11, plus §3.2–3.3 (Redis keys and scripts) and §8.3 (Trino backstop resource groups): D:/code/bigdataprj/trino-gateway/unified-query-gateway-lld-v2.md

Read them first. Key points:
- Tenant = business line. Tenants exist only in the gateway and the console; Trino and Spark know nothing about tenants.
- A share is the most queries a tenant may run at once on a Trino forwarding group or a Spark pool. Only the gateway enforces it:
  - Redis ZSETs `uqp:conc:grp_t_z:{grp}:<tenant>` and `uqp:conc:pool_t_z:{pool}:<tenant>`;
  - a full share returns `TENANT_SHARE_FULL`, which the gateway turns into 429 + Retry-After 5.
- Tenant resolution:
  - a service account uses its own `tenant`;
  - a person uses the PERSON mapping first, then the deepest department on deptPath that has a DEPT mapping;
  - otherwise `public`.
- Rules are matched only within the tenant, and each tenant has its own default resource group.
- Trino's own resource groups are only a per-cluster backstop by workload type:
  - fixed tree `global` → etl/adhoc/agent/serving/other, with selectors on `uqp.wl`;
  - the console writes it from `uqp_trino_backstop`;
  - memory is written as absolute sizes;
  - rows are updated in place under GET_LOCK;
  - every row is validated against Trino's rules before it is written.

## Why this is groundwork only
Round 2 is editing, right now, the files tenancy must change in the end:
- gateway: UqpProxyInterceptor, RedisQuotaManager, UqpAnalyticConfigStore, UqpModels, the plugin pom;
- console: SchemaInitializer, Router, SessionService/AccessGuard, every handler, app.js, 03-console.yaml;
- deploy files.

So in this step:
- **Create only new files** in the gateway plugin and the console. Do NOT edit any existing file there.
- **The usage meter is the exception.** Round 2 does not touch it, so the meter agent may edit it freely.
- End with an exact **wiring list**: every change to existing files that the wiring step after round 2 must make, file by file, with the method and the reason.

## Rules
- Build and test in the Docker builder:
  - image uqp-maven-builder:25;
  - Maven cache volume uqp-m2-cache;
  - copy the sources onto the container's own filesystem with tar, excluding target/ and .generated;
  - use -T 1.
- The gateway and console modules may not compile at the moment, because round 2 is half-way through its edits.
  - If the module build fails in files you do not own, compile and test only your new classes. For example, use javac with the module's dependency classpath from `mvn dependency:build-classpath`, run JUnit through the console launcher, or put your tests in a scratch copy.
  - Report exactly what ran.
- For Redis tests, use jedis-mock if it is on the classpath; otherwise use a throwaway redis:7-alpine container.
- Do not touch the cluster. Do not commit. Do not edit the HLD or LLD.
- User-facing messages are in plain Chinese. Code comments are in English and short.
- Return:
  - the new files and what each does;
  - the tests and their results;
  - the wiring list;
  - open questions.

## Work
- **METER** (uqp-platform/uqp-usage-meter/**, owned fully):
  - The slot record (`uqp:slot:q:{qid}`) carries `tenant`, plus `grp` for Trino or `pool` for Spark.
  - When the meter releases a query from its slot record, it must also remove the member from the tenant share set, in that set's own Cluster slot:
    - `{pool}` step: `uqp:conc:pool_t_z:{pool}:<tenant>` next to `uqp:conc:pool_z:{pool}`;
    - new `{grp}` step: `uqp:conc:grp_t_z:{grp}:<tenant>`.
  - Records without these fields keep working.
  - Update the layout test and add tests.
- **GATEWAY-NEW** (new files only, under trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/tenant/** and matching test dirs):
  - `TenantResolver`: membership snapshot → tenant id, per the rules above.
  - Tenant-share Redis support for the `{grp}` and `{pool}` share steps of LLD §3.3: acquire (check the count against the share; a missing share counts as 0), the bind swap, renew, release. Write it as Lua sources plus a small Java API that RedisQuotaManager can call once wired. It must be Redis Cluster safe: one slot per script.
  - The small immutable models these need.
  - Unit tests.
- **CONSOLE-NEW** (new files only, under uqp-platform/uqp-console/src/main/java/io/uqp/console/** in new classes, src/main/resources/ui/pages/ new files, and tests):
  - `TenantSchema`: DDL for uqp_tenant, uqp_tenant_admin, uqp_tenant_member, uqp_tenant_share, uqp_query_ceiling and uqp_trino_backstop, plus the tenant columns on uqp_resource_group and uqp_service_account (add-if-missing). It also bootstraps the public tenant and its missing shares at start (LLD §11.1).
  - Tenant API handler: CRUD for tenants, admins, members and shares, with every save check in LLD §11.1, and query-ceiling get/put. Follow the existing handler style: camelCase JSON, audit on every write, Chinese error messages.
  - `TenantScope`: which tenants an account administers, plus the write checks of LLD §11.4 (load the stored row, the tenant comes from the session, create is separate from update).
  - `TrinoBackstopWriter`: builds the desired fixed tree per cluster `environment` from uqp_trino_backstop, validates it against Trino's rules, and reconciles it in place in one transaction under GET_LOCK. Plus an API handler for the backstop numbers.
  - UI pages: tenants (list and edit: basic info, admins, members, shares, with sum vs total and an oversubscription mark) and the Trino backstop editor. Match the existing page style (see existing pages and lib/), but do not register them in app.js yet; put that on the wiring list.
  - Unit tests.
