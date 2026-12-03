# UQP console: API contract and UI plan (shared spec for the backend and frontend builders)

Code root: D:/code/bigdataprj/trino-gateway/uqp-platform/uqp-console (Java 25, JDK com.sun.net.httpserver, Jdbi3, HikariCP, MySQL `uqp_gateway`).
Survey of the current state (read it first): C:/Users/ouyan/AppData/Local/Temp/claude/2c62955d75e6a95b/dda11bfe-74b1-41cd-8c5e-02e99a40b4a9/scratchpad/ui/survey-console.md, survey-gateway.md, survey-ops.md.
Design docs (Chinese): D:/code/bigdataprj/trino-gateway/unified-query-gateway-hld-v2.md (§5 limits, §3 identity) and unified-query-gateway-lld-v2.md (§6 console).

## 0. Ground rules
- Internal enterprise tool; the security goal is a trustworthy identity. No DDoS or forgery hardening beyond that.
- Keep everything the gateway, adapters and serving gateway read working: table names and columns stay; `/internal/v1/**` keeps its shape and auth; `/healthz` stays open.
- The cluster is offline: no CDN, no external fonts, no new runtime services. The UI is static files served by the console itself.
- Plain Chinese in the UI; identifiers (cid, account names) only as secondary text. One name per concept, as in the HLD: 资源组, 分组规则, 账号, 服务账号, 数据源, 护库规则, 入口允许网段, Spark 池, Adapter 组, Trino 转发组, 临时提额, 按人吊销, 用量, 清零, 并发.

## 1. API conventions (all `/api/v1/**`)
- JSON in and out, camelCase everywhere (convert existing snake_case reads; first grep the repo for other consumers of these GETs and keep anything they need).
- JSON-in-text columns are returned as real JSON arrays/objects (`catalogs`, `deptPath`, rule lists).
- Timestamps: ISO-8601 with `Z`. Make the JDBC session UTC (connectionTimeZone=UTC / forceConnectionTimeZoneToSession=true or equivalent) so DATETIME columns mean UTC consistently; check the live data still reads correctly.
- Errors: HTTP status + `{"code": "...", "message": "中文说明"}`. 400 BAD_REQUEST / VALIDATION_FAILED (with `field`), 401 LOGIN_REQUIRED / BAD_TOKEN, 403 NOT_ADMIN / PROTECTED, 404 NOT_FOUND, 409 IN_USE / PRIORITY_TAKEN / ACCOUNT_DISABLED, 502 GATEWAY_ERROR (gateway call failed; include gateway status/body).
- Update semantics: on PUT/POST of an existing object, fields absent from the body keep their current value; fields present (including null) are written. On create, absent fields take the defaults.
- Every write is recorded in a new table `uqp_console_audit` (id BIGINT auto, operator VARCHAR(128), action VARCHAR(64), target_type VARCHAR(64), target_id VARCHAR(255), detail_json TEXT, created_at DATETIME(3)). Never store secrets in it: mask password/secret fields.
- Logging: make SLF4J work (pin slf4j-api to the same 2.x as slf4j-simple) and log every 4xx/5xx with path and code.

## 2. Authentication
- `POST /api/v1/session` body `{token}`: introspect the token at `UQP_SSO_INTROSPECT_URL` (form field `token`, as the mock enterprise service does: `http://uqp-mock-enterprise.uqp.svc.cluster.local:8091/sso/introspect`). Inactive → 401 BAD_TOKEN. Account not in `UQP_CONSOLE_ADMINS` (comma list, default `vip_admin`) → 403 NOT_ADMIN. Success → 200 `{account, expiresAt}` and cookie `uqp_console_session`: HttpOnly, SameSite=Strict, Path=/, Max-Age 8h; value = account + expiry + HMAC-SHA256, key derived from the active master key (HMAC(masterKey, "uqp-console-session")) so several replicas share it.
- `GET /api/v1/session` → 200 `{account, expiresAt}` or 401 LOGIN_REQUIRED. `DELETE /api/v1/session` → 204, clears the cookie.
- Every other `/api/v1/**` needs a valid session cookie OR `Authorization: Bearer <internal API token>` (the same token as `/internal/v1`, for scripts; operator recorded as `internal-token`). Otherwise 401 LOGIN_REQUIRED.
- Update `uqp-platform/deploy/k8s-local/scripts/verify-all-e2e.py` so every console call sends the internal token (the client pod mounts it; see 08-client.yaml), and add the new env vars to `deploy/k8s-local/apps/03-console.yaml` (UQP_SSO_INTROSPECT_URL, UQP_HR_URL=`http://uqp-mock-enterprise.uqp.svc.cluster.local:8091/hr`, UQP_AUTHZ_URL=`.../authz`, UQP_CONSOLE_ADMINS=vip_admin, UQP_USAGE_DAY_OFFSET=+08:00).

## 3. Endpoints
Static UI: `GET /` → 302 `/ui/`; `GET /ui/` and `/ui/**` serve classpath `ui/**` (correct Content-Type, `Cache-Control: no-cache`; reject `..`). No auth for static files. Remove the old server-rendered dashboard.

Overview
- `GET /api/v1/overview` → `{at, reloadSeconds: 10, groups: [ {name, isDefault, limits: L, effectiveLimits: L, activeOverrideIds: [], usage: {concurrency, cpu1dMs, cpu7dMs, spark1dMs, spark7dMs} | null, usageError: string|null} ], sparkPools: [ {name, maxConcurrency, concurrency|null} ], counts: {serviceAccounts, activeTokens, dataSources, activeOverrides} }`.
  `L = {maxConcurrency, maxConcurrencyPerAccount, cpu1dSec, cpu7dSec, accountCpu1dSec, accountCpu7dSec, spark1dSec, spark7dSec, accountSpark1dSec, accountSpark7dSec}`; null = 不限. Usage comes from the gateway `GET /uqp/v1/usage?rg=` (one call per group, run concurrently); `effectiveLimits` applies the group-wide active overrides exactly as the gateway does.

Resource groups (`RG` = L + `name, isDefault, trinoMaxRunTimeSec, trinoMaxCpuTimeSec, trinoMaxScanBytes, trinoMaxMemoryBytes, sparkMaxRunTimeSec, trinoGroup, sparkPool`)
- `GET /api/v1/resource-groups` → `{resourceGroups: [RG]}`.
- `PUT /api/v1/resource-groups` (POST kept as an alias) body RG → `{status:"ok", name}`. Validation: name `^[a-z0-9_]{2,64}$`; numbers ≥ 0; setting `isDefault: true` clears it on every other group in the same transaction; sparkPool, if set, must exist in `uqp_spark_pool`.
- `DELETE /api/v1/resource-groups/{name}` → 409 IN_USE if it is the default group or referenced by a rule or an active override.
- `GET /api/v1/resource-groups/{name}/effective?account=` → `{resourceGroup, account, overridesApplied: [ids], limits: RG}` (overrides applied exactly like the gateway's ResourceGroupMatcher lines 109-142).

Grouping rules (`R = {id, priority, resourceGroup, accounts[], dataRoles[], depts[], workloads[], dataSources[], timeWindows[]}`)
- `GET /api/v1/rules` → `{rules: [R]}` ordered by priority, then id.
- `POST /api/v1/rules` (create) → `{status:"ok", id}`; `PUT /api/v1/rules/{id}`; `DELETE /api/v1/rules/{id}`.
- Validation: resourceGroup exists; priority integer ≥ 0 and unique (409 PRIORITY_TAKEN); workloads ⊆ {ADHOC, ETL, AGENT, SERVING}; timeWindows `^\d{2}:\d{2}-\d{2}:\d{2}$` with valid times; values trimmed, de-duplicated, empty strings dropped.
- `POST /api/v1/rules/preview` body `{account, workload?, dataSource?, at?}` → `{account, accountType: "PERSON"|"SERVICE", workload, dataRoles[], deptPath[], dataSource, at, matchedRule: {id, priority}|null, resourceGroup, reason: "RULE"|"DEFAULT"|"BUILTIN_DEFAULT", overridesApplied: [ids], effective: RG}`. Mirror the gateway's ResourceGroupMatcher exactly (read it: trino-gateway/uqp-gateway-plugin/.../policy/ResourceGroupMatcher.java): priority ascending (ties by id), rules whose group is missing are skipped, fields ANDed, values ORed, empty list matches anything; a person is always ADHOC; a service account's workload is its table workload uppercased (ETL if unregistered) unless `workload` is given; data roles from `UQP_AUTHZ_URL/accounts/{acct}/data-roles`; dept path from `UQP_HR_URL/employees/{acct}` for people or `dept_path` for service accounts; time windows in UQP_USAGE_DAY_OFFSET, inclusive, overnight wrap. Put the matcher in its own class with unit tests that pin the gateway's behaviour.

Temporary raises (`uqp_quota_override`)
- `GET /api/v1/quota-overrides?includeExpired=false` → `{overrides: [{id, resourceGroup, account, maxConcurrency, maxConcurrencyPerAccount, cpu1dSec, cpu7dSec, spark1dSec, spark7dSec, expiresAt, reason, createdAt, active}]}` newest first; with includeExpired=true also the last 7 days of expired ones.
- `POST /api/v1/quota-overrides` (existing body; resourceGroup must exist; ttlSeconds 60..30 days) → `{status:"ok", id}`; `DELETE /api/v1/quota-overrides/{id}` → `{status:"restored", id}`.

Usage
- `GET /api/v1/usage?rg=&account=&sparkPool=` unchanged pass-through (the e2e script depends on it).
- `POST /api/v1/usage/reset` unchanged request; now: operator from the session, `reason` column filled, the gateway result stored (add `result_json TEXT NULL` to `uqp_usage_reset_log` with an information_schema-guarded ALTER), and the log row written after the gateway answers (status recorded either way).
- `GET /api/v1/usage/reset-log?limit=100` → `{entries: [{id, operator, action, target, reason, result, createdAt}]}`.
- `POST /api/v1/slots/release` unchanged.

Protection limits
- Spark pools: `GET /api/v1/spark-pools` → `{sparkPools: [{name, maxConcurrency, adapterGroups: [names]}]}`; `PUT /api/v1/spark-pools` `{name, maxConcurrency}`; `DELETE /api/v1/spark-pools/{name}` → 409 IN_USE if a resource group or adapter group uses it.
- Guard rules: `GET /api/v1/guard-rules` → `{guardRules: [{dataSource, workload, maxRunTimeSec, maxRows, maxBytes, maxConcurrencyPerInstance}]}`; `PUT /api/v1/guard-rules` upsert by (dataSource, workload); dataSource is a cid or `*`, workload ∈ {ADHOC, ETL, AGENT, SERVING, *}; `DELETE /api/v1/guard-rules?dataSource=&workload=`.
- Adapter groups (read-only): `GET /api/v1/adapter-groups` → `{adapterGroups: [{name, groupSlug, kind, entry, sparkPool, statefulSet, headlessService, port, strategy}]}`.

Entry networks
- `GET /api/v1/allowed-networks` → `{allowedNetworks: [{entry, cidr}]}`; `POST` `{entry: "analytic"|"serving", cidr}` (validate IPv4/IPv6 CIDR, normalise); `DELETE ?entry=&cidr=`.

Trino forwarding groups (proxy to the analytic gateway's upstream backend API, signed like the existing usage proxy)
- `GET /api/v1/trino-backends` → `{backends: [{name, proxyTo, externalUrl, routingGroup, active}]}` (upstream `GET /gateway/backend/all`).
- `PUT /api/v1/trino-backends` → add when the name is new, else update (upstream `POST /gateway/backend/modify/add|update`).
- `POST /api/v1/trino-backends/{name}/activate` and `/deactivate`; `DELETE /api/v1/trino-backends/{name}` (upstream `POST /gateway/backend/modify/delete`, name as body).

Service accounts and tokens
- `GET /api/v1/service-accounts` → `{serviceAccounts: [{account, ownerType, ownerId, deptId, deptPath[], workload, status, createdAt, activeTokens}]}`.
- `PUT /api/v1/service-accounts` (POST alias) — all fields updatable (absent = keep). New names must match `^svc_[a-z0-9_]{3,40}$`. workload ∈ {ADHOC, ETL, AGENT, SERVING, CONSOLE}; status ∈ {ACTIVE, DISABLED}. `svc_uqp_console` can never be disabled or have its workload changed (403 PROTECTED).
- `GET /api/v1/service-accounts/{account}/tokens` → `{tokens: [{jti, level, issuedAt, expiresAt, revokedAt, note, state: "ACTIVE"|"EXPIRED"|"REVOKED"}]}`.
- `POST /api/v1/service-accounts/{account}/tokens` (existing response) — validate level ∈ {standard, trusted}; account must be ACTIVE (409 ACCOUNT_DISABLED); ttlSeconds 60..365 days, default 1 year.
- `POST /api/v1/tokens/{jti}/revoke` unchanged.
- Website grants: `GET /api/v1/serving-grants` → `{grants: [{account, cid, createdAt}]}`; `POST` `{account, cid}` (both must exist); `DELETE ?account=&cid=`.

Person revocation
- `GET /api/v1/person-revocations` → `{revocations: [{account, revokedBefore}]}`; `POST` `{account, reason}` sets revoked_before = now → `{status:"ok", account, revokedBefore}`; `DELETE /api/v1/person-revocations/{account}`.

Data sources
- `GET /api/v1/datasources` → `{datasources: [{cid, name, engine, catalogs: [{name, permissionName}], adapterGroupAnalytic, adapterGroupServing, trinoClusterServing, status, updatedAt, secrets: [{usage, secretVersion, keyVersion, updatedAt}]}]}` (secret metadata only, never values).
- `POST|PUT /api/v1/datasources` — existing body; validate engine ∈ {TRINO, SPARK, MYSQL, CLICKHOUSE, DORIS}, status ∈ {ACTIVE, INACTIVE}, adapter groups exist, catalogs are `{name, permissionName}` objects; absent = keep on update.
- `PUT /api/v1/datasources/{cid}/secret` — existing; usage ∈ {analytic, serving}; cid must exist.

Operation log
- `GET /api/v1/audit?limit=200&targetType=` → `{entries: [{id, operator, action, targetType, targetId, detail, createdAt}]}`.

## 4. UI plan (static SPA in `uqp-console/src/main/resources/ui/`)
Subject: the operations console of an internal unified query platform. Audience: platform administrators (Chinese-speaking data-platform engineers). Primary job: see how close each resource group is to its limits and adjust limits, rules, tokens and data sources safely, knowing when a change takes effect.

Design tokens
- Color: paper #F3F6F6 (page), surface #FFFFFF, ink #17262B (text), muted ink #5B6B70, rule #C9D4D6 (lines), water #1F7A8C (normal level and primary actions), amber #D08C1A (≥ 80 % of a limit), brick #B83A2C (at or over a limit, destructive actions). Never colour alone: pair levels with text.
- Type: system Chinese stack `"PingFang SC", "Microsoft YaHei UI", "Microsoft YaHei", "Noto Sans CJK SC", "Source Han Sans SC", system-ui, sans-serif`; numbers `font-variant-numeric: tabular-nums`. Scale 13 / 14 / 16 / 20 / 28 px; body 14 px, line-height 1.6; headings weight 600. No all-caps labels, no monospace for data labels, no "→" on links.
- Layout: left navigation (200 px) grouped by job; content column max 1200 px, left-aligned. Tables and forms, not decorative cards; 1 px rules, 6 px radius on panels and inputs only. Editing opens a right-side panel; destructive actions confirm with the exact consequence. Responsive down to 360 px (navigation collapses to a top menu).
- The one memorable element: the 水位 board on 概览. Each resource group is a row of three horizontal gauges (并发 / 今天用量 / 近 7 天用量; Trino CPU and Spark shown separately when both have limits). A gauge is a rail with a filled level and a vertical limit line labelled with the limit; colour by level; "不限" shows a dashed rail with no line. A raised limit (临时提额) shows the original line faint and the raised one solid, with "临时提额，到 HH:mm". Everything else stays quiet.
- Motion: none except the panel slide and a single fill animation on first load of 概览; respect prefers-reduced-motion. Visible keyboard focus. Toasts in an aria-live region, using the same verb as the button ("保存" → "已保存").
- Copy: plain Chinese, effect first. Each page has a one-line description and says when changes take effect ("保存后约 10 秒在网关生效"). Empty states invite the next action. Errors say what happened and how to fix it, never apologise. Units are human: seconds shown as 时/分/秒 inputs or a duration field, bytes as GiB/MiB; blank means 不限.

Navigation and pages
- 看
  - 概览: the 水位 board (all groups), Spark 池 gauges, counts; per row actions 调上限 (opens the resource-group panel), 清零 (opens the reset dialog), 查账号 (opens 用量 with the group preselected).
  - 用量: pick a resource group and optionally an account → usage vs effective limits (group and account); 清零 form (today / last 7 days, Trino CPU / Spark, whole group / one account, reason required); 清零记录 table; a collapsed 高级 section to release a stuck slot by query id.
- 管限额
  - 资源组: table (name, default badge, concurrency, key usage limits, where it runs); panel sections 并发, 用量上限（全组 / 每个账号）, 单个查询的上限, 去哪跑（Trino 转发组、Spark 池）, 设为默认; delete with the IN_USE explanation.
  - 分组规则: list ordered by priority showing conditions as readable phrases ("账号是 alice 或 bob，且负载类型是人工查询"); create / edit / delete; a 试算 panel (账号、负载类型、数据源、时间) showing the matched rule or default group and the effective limits.
  - 临时提额: active raises with time left; create (group, optional account, new values, duration, reason); 提前恢复; toggle to show recently expired.
  - 保护上限: Spark 池 (total concurrency), 护库规则 (数据源 × 负载类型, `*` explained as 其余), Adapter 组 (read-only facts).
- 管入口
  - 服务账号: list; create / edit; per-account panel with tokens (list with state, 签发新 token shows the token once with copy and a warning, 吊销), and 网站可用的数据源 (website grants).
  - 按人吊销: list; add (account + reason) explaining "吊销这个人此刻之前验证过的 token，之后新换的照常认；要长期挡住请在统一登录停用账号"; remove.
  - 入口允许网段: two lists (分析入口, 网站入口); add / remove CIDR with format help.
- 管后端
  - 数据源: list; panel (cid, 名称, 引擎, catalog 与权限名, 分析/网站用的 Adapter 组, 网站用的 Trino 集群, 状态); 凭据 section shows which usages have credentials with version and time, and a form to set or replace them (values never shown).
  - Trino 转发组: backends grouped by routing group; add / edit; 启用 / 停用 / 删除 with confirmation.
- 记录
  - 操作记录: table filtered by type.
- Login screen: paste an SSO token (local test admin token: person-vip) → 登录; header shows the account and 退出. A 401 anywhere returns to login, a 403 explains the admin list.

Implementation: vanilla ES modules, no build step, no dependencies. Files: index.html, app.css, app.js (router, fetch wrapper, toasts, panel, confirm), one module per page under pages/, shared components (gauge, duration and byte inputs, tag list input). Hash routing (#/overview …). All dynamic text via textContent or safe DOM building — never innerHTML with data.
