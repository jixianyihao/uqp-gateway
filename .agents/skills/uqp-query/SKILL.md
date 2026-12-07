---
name: uqp-query
description: >-
  Query Trino, Spark, MySQL, Doris, and ClickHouse data sources through the Unified Query Platform (UQP)
  gateway using bd-cli in --agent mode. Use when exploring catalogs/schemas/tables, running read-only
  analytical SQL across engines, reusing local query history or parameterized bookmarks, reading spilled
  JSONL result files, or troubleshooting UQP gateway errors (429 quota/concurrency, 403 table permission,
  SQL dialect/parser rejections).
---

# UQP 数据面查询指南（`bd-cli` + `--agent`）

所有数据查询统一经由 `bd-cli` 连到 UQP 分析网关（`uqp-gateway`），不要直连底层 Trino / Spark / MySQL / Doris / ClickHouse。

---

## 1. 运行方式与环境约定

- **直接运行（推荐，生产/容器/工作站已安装 `bd-cli`）**：
  - 通过环境变量或 `~/.bd-cli/config` 提供连接信息：
    - `BD_CLI_SERVER`：网关地址（如 `https://uqp-gateway.uqp.svc.cluster.local:8443`）
    - `BD_CLI_TOKEN`：访问令牌（个人 SSO Token 或 `AGENT` 服务账号 Token）
    - `BD_CLI_CA_FILE`：可选额外 CA 证书路径（默认自动信任内置 CA 及 `/etc/uqp/ca/ca.crt`）
    - `BD_CLI_HOME`：本地历史、书签与溢写目录（默认 `~/.bd-cli`）
- **本机 K8s 测试集群（`docker-desktop` 命名空间 `uqp`）**：
  - `deploy/uqp-client` 容器内已预装 `/usr/local/bin/bd-cli`（含 AppCDS 加速）、`BD_CLI_SERVER` 与 `BD_CLI_CA_FILE`，直接传入 `BD_CLI_TOKEN` 即可：
    ```bash
    kubectl --context docker-desktop -n uqp exec deploy/uqp-client -- \
      env BD_CLI_TOKEN=<token> bd-cli <子命令或查询选项>
    ```
- **关键语法规则（容易踩坑）**：
  - 子命令选项**必须写在子命令名称后面**：
    - 正确：`bd-cli catalogs --output-format JSON`、`bd-cli history top --output-format JSON`、`bd-cli run daily --var dt=2026-12-02 --agent`
    - 错误：`bd-cli --agent run daily`、`bd-cli history --cid 10 top`
  - `--cid` 与 `--catalog` **不可同时使用**。

---

## 2. 标准 6 步查数工作流

### 第 1 步：先查数据源目录（拿准确 `cid` 与引擎方言）
```bash
bd-cli catalogs --output-format JSON
```
从返回的 JSON 数组确认目标 `cid`、`catalog`、`engine`（`TRINO` / `SPARK` / `MYSQL` / `DORIS` / `CLICKHOUSE`）和 `dialect`。

### 第 2 步：优先复用已验证过的历史与书签
在自己猜表名、分区字段之前，先查本机高频成功 SQL 与常用表：
```bash
bd-cli history top --output-format JSON --limit 10
bd-cli history --search <关键词> --output-format JSON --limit 10
```
命中现成历史可直接预览或重跑：`bd-cli rerun <id> --dry-run` → `bd-cli rerun <id> --agent`。

### 第 3 步：按引擎安全探测元数据（不占并发占位、不扣用量）
- **Trino（`engine=TRINO`）**：
  ```bash
  bd-cli --agent --cid 10 --execute "SHOW SCHEMAS FROM tpch"
  bd-cli --agent --cid 10 --execute "SHOW TABLES FROM tpch.tiny"
  bd-cli --agent --cid 10 --execute "DESCRIBE tpch.tiny.region"
  ```
- **MySQL / Doris（`engine=MYSQL` / `DORIS`）**：
  ```bash
  bd-cli --agent --cid 48 --execute "SHOW DATABASES"
  bd-cli --agent --cid 48 --execute "SHOW TABLES FROM <db>"
  bd-cli --agent --cid 48 --execute "DESCRIBE <db>.<table>"
  # 或查询 information_schema（不占占位、无需业务表权限）：
  bd-cli --agent --cid 48 --execute "SELECT table_schema, table_name FROM information_schema.tables WHERE table_schema = '<db>'"
  ```
  > 注意：MySQL/Doris 写 `SHOW TABLES FROM <db>`，**不要写 `SHOW TABLES IN <db>`**（会报 `PARSE_ERROR`）。
- **Spark（`engine=SPARK`）**：
  - `uqp-sql-parser` 在 Spark 方言下允许 `SHOW DATABASES`、`SHOW TABLES`、`DESCRIBE <db>.<table>` 探测库表结构（不占并发占位）。
  - 注意：`EXPLAIN SELECT ...` 在 `uqp-sql-parser` 中不被支持（会返回 `UNSUPPORTED_STATEMENT`）。

### 第 4 步：始终用 `--agent` 模式执行查询
```bash
bd-cli --agent --cid <cid> [--schema <db>] [--session-id <id>] --execute "<SQL>"
```
`--agent` 会自动强制以下护栏，**Agent 调用时禁止去掉 `--agent`**：
- 自动附加 `X-Uqp-Read-Only: true`（网关拒绝一切写语句）；
- JSONL 输出、关闭进度条/颜色/分页器、`--source=bd-cli-agent`；
- 默认上限：**200 行**、**单格 500 字符**、**stdout 64KB**；
- 触发截断时自动把完整结果流式溢写到 `$BD_CLI_HOME/tmp/<queryId>.jsonl`（权限 `0600`，保留 24 小时；单次溢写上限由 `BD_CLI_MAX_SPILL_BYTES` 控制，默认 `16 MiB`，超限时自动取消查询且摘要 `rowCount` 为 `null`）；
- 每条查询最后一行固定输出 JSON 摘要：
  ```json
  {"queryId":"...","cid":"10","engine":"TRINO","elapsedMs":120,"rowCount":3,"truncated":false,"outputFile":null,"warning":null}
  ```

**SQL 卫生规范**：
- 每次 `--execute` 只写 **1 条** SQL（多语句 `;` 拼接会被拒 `MULTI_STATEMENT`）；
- 非 Trino 引擎的表名必须写成 **`<db>.<table>`**（或显式传 `--schema <db>`），不能写裸表名；
- 禁止在非 Trino 引擎发 `USE` / `SET` 语句；
- 探索数据务必加分区过滤和 `LIMIT`，避免全表扫描；
- 不要使用 `/*! */`、`//` 或不带空格的 `--` 注释。

### 第 5 步：必读最后一行 JSON 摘要，严禁凭截断结果下结论
- 若摘要含 `error` 字段（同时进程退出码非 0）：读取 `error.code` 与 `error.message`，按 [references/dialects-and-errors.md](./references/dialects-and-errors.md) 的恢复策略处理，不要盲目死循环重试。
- 若 `truncated: true`：
  - **绝对不要仅凭 stdout 的前 N 行做聚合结论或断言全量数据**；
  - 优先把聚合（`COUNT` / `SUM` / `GROUP BY` / `TOP N`）下推到 SQL 重查；
  - 若确实需要逐行分析完整结果，直接读取摘要中 `outputFile` 指向的 JSONL 文件（或用 `--output-file <path>` 另存指定路径），再用 `jq` / Python 处理。

### 第 6 步：将高频参数化查询存成书签复用
```bash
# 从历史保存，或直接写参数化 SQL（用单引号包裹，占位符为 ${变量}，避免 shell 展开）
bd-cli save daily_region --cid 10 --sql 'SELECT regionkey, name FROM tpch.tiny.region WHERE regionkey = ${rk}' --desc "按区域查名称"

# 先 dry-run 检查变量替换结果，再执行
bd-cli run daily_region --var rk=1 --dry-run
bd-cli run daily_region --var rk=1 --agent
```

---

## 3. 详细参考

各引擎方言限制、全部环境变量/参数清单以及网关/CLI 错误码排障手册，见 [references/dialects-and-errors.md](./references/dialects-and-errors.md)。
