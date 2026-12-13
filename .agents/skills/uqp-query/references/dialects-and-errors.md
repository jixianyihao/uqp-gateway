# UQP `bd-cli` 方言规则、选项与错误恢复参考

---

## 1. 各引擎方言与安全限制矩阵

依据 `TrinoSqlAnalyzer`（Trino）与 `uqp-sql-parser`（Spark / MySQL / Doris / ClickHouse）：

| 引擎（`dialect`） | 元数据探索（不占并发槽） | 业务查询表名要求 | 明确拒绝的写法 / 限制 |
| --- | --- | --- | --- |
| **Trino**（`trino`） | `SHOW CATALOGS`、`SHOW SCHEMAS FROM <cat>`、`SHOW TABLES FROM <cat>.<sch>`、`DESCRIBE <cat>.<sch>.<tbl>`、`system.jdbc` / `system.metadata` | `catalog.schema.table` 或配合 `--cid`/`--schema` | `--agent`/`--read-only` 拒一切写语句；不支持跨数据源（不同 `cid`）联查（`CROSS_DATASOURCE`）；客户端不可调高网关下发的 `X-Trino-Session` 上限 |
| **MySQL / Doris**（`mysql` / `doris`） | `SHOW DATABASES`、`SHOW SCHEMAS`、`SHOW TABLES FROM <db>`、`SHOW COLUMNS FROM <db>.<tbl>`、`SHOW CREATE TABLE <db>.<tbl>`、`DESCRIBE <db>.<tbl>`、`SELECT ... FROM information_schema.tables/columns` | **必须**写 `<db>.<table>` 或传 `--schema <db>` | 拒绝 `SHOW TABLES IN <db>`（改用 `FROM`）；拒绝 `USE`、`SET`、`TABLE t`；拒绝访问系统库 `mysql`/`performance_schema`/`sys`/`__internal_schema`；拒绝查 `information_schema.processlist`、`user_privileges` 等敏感视图 |
| **Spark**（`spark`） | `SHOW DATABASES`、`SHOW TABLES`、`DESCRIBE <db>.<table>` | **必须**写 `<db>.<table>` 或传 `--schema <db>` | 拒绝 `EXPLAIN SELECT ...`（`UNSUPPORTED_STATEMENT`）、`USE`、`SET`、`TABLE t`、会话级临时表/临时视图 |
| **ClickHouse**（`clickhouse`） | `DESCRIBE <db>.<table>`、`SELECT ... FROM information_schema.tables` | **必须**写 `<db>.<table>` 或传 `--schema <db>` | 拒绝访问 `system` 库；拒绝 `x IN t` / `x IN f(...)`（需改写为 `x IN (SELECT ... FROM db.t)`）；拒绝 `USE`、`SET` |

**所有非 Trino 引擎通用限制**：
- 单次仅允许 1 条 SQL（`MULTI_STATEMENT`）；
- SQL 长度上限 `512KB`，AST 节点上限 `10,000`；
- 禁止方言歧义注释：`/*! ... */`、嵌套注释、不带空格的 `--`、反斜杠结尾的 `--`、`//`；
- 禁止 `SELECT ... INTO`、嵌套 DDL/DML。

---

## 2. `bd-cli` 环境变量与常用选项

### 环境变量（优先级：命令行 > 配置文件 > 环境变量）
| 变量 | 说明 |
| --- | --- |
| `BD_CLI_HOME` | 本地状态目录（默认 `~/.bd-cli`），存放 `config`、`history.db`、`catalogs-<网关来源的 SHA-256>.json`、`tmp/*.jsonl` |
| `BD_CLI_CONFIG` | 指定配置文件路径（优先于 `$BD_CLI_HOME/config` 与 `~/.trino_config`） |
| `BD_CLI_SERVER` | UQP 分析网关 HTTPS 地址 |
| `BD_CLI_WORKSPACE_URL` | 工作台 HTTPS 根地址。配置后 `save` 和 `run` 默认使用工作台，显式 `--local` 选择本地书签。工作台要求个人 SSO Token |
| `BD_CLI_TOKEN` | 访问 Token（个人 SSO Token 或服务账号 Token） |
| `BD_CLI_CA_FILE` | 指向现场 PEM CA 文件，与 JVM 默认信任库合用。省略时会读取已存在的 `/etc/uqp/ca/ca.crt`。生产发布的 JAR 不内置平台 CA，本地构建可以嵌入开发 CA。显式传入 `--truststore-path` 或 `--use-system-truststore` 时使用所选信任库。 |
| `BD_CLI_MAX_SPILL_BYTES` | `--agent` 结果溢写文件上限（默认 `16 MiB`，超限时自动取消查询并置 `rowCount: null`） |

### 常用查询选项
| 选项 | 说明 |
| --- | --- |
| `--agent` | 发送只读请求头，source 为 `bd-cli-agent`，以 JSONL 输出并在末行附上摘要。默认最多展示 200 行、单文本单元格 500 字符、标准输出 65,536 字节。超过展示上限时将结果溢写至 `$BD_CLI_HOME/tmp/<queryId>.jsonl`（权限 `0600`，保留 24 小时），并受 `BD_CLI_MAX_SPILL_BYTES` 约束。 |
| `--cid <cid>` | 按数据源编号选 catalog（不可与 `--catalog` 同时用） |
| `--schema <db>` | 指定默认库/schema |
| `--read-only` | 强制只读（`--agent` 已自动开启） |
| `--max-rows <n>` | 覆盖最大输出行数（`0` 不限，`--agent` 默认 `200`） |
| `--max-cell-chars <n>` | 覆盖单格字符数上限（`0` 不限，`--agent` 默认 `500`） |
| `--max-output-bytes <n>` | 覆盖 stdout 字节上限（`0` 不限，`--agent` 默认 `65536`） |
| `--output-file <path>` | 将完整结果另存到指定文件（触达 stdout 上限时不取消查询） |
| `--session-id <id>` | 作为 `X-Trino-Client-Info` 发送并记入本地历史 |

### JSON 结果中的列名和类型

每条结果行写成一个 JSON 对象。遇到重复列名时保留第一次出现的名称，后续列从 `_2` 起选择尚未被原查询占用的后缀。例如 `id, id, id_2` 输出为 `id, id_3, id_2`。

Trino `ARRAY` 和 `ROW` 按位置写成 JSON 数组。`MAP` 的键全是标量时写成 JSON 对象。任一键是数组、行或映射时，整个 `MAP` 写成 `[[键, 值], ...]`。这套规则同样适用于 `outputFile` 指向的完整结果文件。

### 子命令速查（选项一律写在子命令后）
- `bd-cli catalogs --output-format JSON`
- `bd-cli history --output-format JSON [--cid <cid>] [--status ok|fail] [--search <words>] [--limit 20]`
- `bd-cli history top --output-format JSON [--cid <cid>] [--table <table>] [--days 30] [--limit 10]`
- `bd-cli history export <file>` / `bd-cli history import <file>`
- `bd-cli save <name> --from <id>` 或 `bd-cli save <name> --sql '<SQL>' [--cid <cid> | --catalog <cat>] [--schema <db>] [--desc "..."] [--tags "..."]`
- `bd-cli save <name> --workspace --from <历史ID> [--request-id <key>] --agent`
- `bd-cli workspace list --agent` 和 `bd-cli workspace get <查询ID> [--sql] --agent`
- `bd-cli run <查询ID或唯一名称> --workspace [--var k=v ...] [--dry-run] --agent` 固定使用已保存的数据源和目录
- `bd-cli run <name> --local [--cid <cid> | --catalog <cat>] [--var k=v ...] [--dry-run] --agent`
- `bd-cli rerun <id> [--cid <cid> | --catalog <cat>] [--dry-run] --agent`

---

## 3. 错误码与恢复策略

| 错误码 / HTTP 状态 | 含义 | Agent 正确处理方式 |
| --- | --- | --- |
| `TABLE_DENIED`（403） | 账号缺少目标表的读/写数据角色权限 | **不要重试**；向用户明确列出被拒表名，提示到权限中心申请对应数据角色 |
| `READ_ONLY_MODE`（400） | `--agent` / `--read-only` 下提交了写语句 | 改写为只读 `SELECT` / `DESCRIBE`；若用户明确要写数，先向用户确认权限与风险 |
| `PARSE_INCOMPLETE`（400） | 表未写库名且无 `--schema`，或语句无法完整解析 | 补全 `<db>.<table>` 或加 `--schema <db>` 后重试 |
| `PARSE_ERROR`（400） | SQL 语法不符合目标引擎方言 | 对照 `bd-cli catalogs` 里的 `dialect` 修正语法（如 MySQL 用 `SHOW TABLES FROM <db>`） |
| `MULTI_STATEMENT`（400） | 一次提交了多条 SQL | 拆分成多次单独 `--execute` 调用 |
| `UNSUPPORTED_STATEMENT`（400） | 语句类型被网关安全策略拒绝（如 Spark `EXPLAIN SELECT`、非 Trino `USE`/`SET`） | 改用允许的只读/元数据查询或 `--cid`/`--schema` 参数 |
| `SYSTEM_TABLE_DENIED`（400） | 访问了被禁系统库或敏感 `information_schema` 视图 | 改查业务表或允许的 `information_schema.tables` / `columns` |
| `CROSS_DATASOURCE`（400） | 一条 SQL 跨了不同 `cid` 的 catalog | 拆分到各自 `cid` 分别查询，在本地/应用层关联 |
| `CATALOG_NOT_FOUND`（400） | `cid` 或 catalog 未登记/已停用 | 重跑 `bd-cli catalogs --output-format JSON` 核对有效 `cid` |
| `SESSION_PROPERTY_DENIED`（400） | 客户端试图调高网关限制的会话属性 | 移除非法 `--session` 参数 |
| `CONCURRENCY_GROUP` / `CONCURRENCY_ACCOUNT` / `TENANT_QUOTA_FULL` / `POOL_FULL`（429） | 并发占位满（可重试，响应带 `Retry-After: 5`） | 退避等待 5–10 秒后重试（最多 2–3 次），不要并发轰炸 |
| `CPU_1D` / `CPU_7D` / `SPARK_1D` / `SPARK_7D` / `ACCOUNT_*`（429） | 1 天或 7 天累计用量用尽（响应含 `resetAt`） | **不要重试**；直接把当前用量、上限与 `resetAt` 报告给用户（如需继续，由管理员在控制台做临时提额或清零） |
| `TOKEN_INVALID` / `TOKEN_REVOKED`（401） | Token 无效、过期或已吊销 | 停止重试，提示用户刷新 `BD_CLI_TOKEN` |
| `TLS_ERROR` / `CONNECT_ERROR` | CA 不受信任或网关不可达 | 检查 `BD_CLI_SERVER` 与 `BD_CLI_CA_FILE`，必要时上报环境故障 |
