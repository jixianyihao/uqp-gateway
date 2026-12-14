---
name: uqp-query
description: >-
  Run read-only Trino SQL through the UQP analytics gateway using bd-cli --agent.
  Use for catalog discovery, interactive analysis, saving or reopening Workspace queries,
  reusing local query history or bookmarks, inspecting JSONL result spills, and
  troubleshooting UQP query permissions, syntax errors, quotas or concurrency limits.
---

# UQP 企业级湖仓数据平台 · 智能体问数与查询复用

智能体通过 `bd-cli --agent` 以**提问者本人身份**经分析网关执行只读 Trino SQL。外部数据库须使用已登记的 Trino Catalog 与 Trino SQL，不得直连底层库或切换其他账号。交互式 Spark 开发走 Workspace Spark Connect，批处理走企业 Airflow，均不通过切换 `bd-cli` 方言调用。

---

## 1. 标准 6 步查数工作流

1. **确认可用 Trino 目录**（选项一律放在子命令后；当前网关仅返回 `engine=TRINO`）：
   ```bash
   bd-cli catalogs --output-format JSON
   ```
   一条查询仅能使用同一 `cid` 下的目录；多目录 `cid` 显式传 `--catalog`。

2. **检索历史或 Workspace 已有查询**：
   ```bash
   bd-cli history top --output-format JSON --limit 10
   bd-cli history --search orders --output-format JSON --limit 10
   bd-cli rerun <历史ID> --dry-run && bd-cli rerun <历史ID> --agent
   ```

3. **探查表结构**（能见表名不代表有读权，查数据需源表 `READ`）：
   ```bash
   bd-cli --agent --catalog tpch --execute "SHOW SCHEMAS FROM tpch"
   bd-cli --agent --catalog tpch --execute "SHOW TABLES FROM tpch.tiny"
   bd-cli --agent --catalog tpch --execute "DESCRIBE tpch.tiny.orders"
   ```

4. **执行只读 SQL**（每次 `--execute` 一条 SQL，善用分区过滤与 `LIMIT`）：
   ```bash
   bd-cli --agent --catalog tpch --schema tiny --execute "SELECT orderstatus, count(*) AS orders FROM tpch.tiny.orders GROUP BY orderstatus"
   ```
   依次输出 JSONL 行数据与末行摘要：
   ```json
   {"queryId":"...","cid":"10","engine":"TRINO","elapsedMs":120,"rowCount":3,"truncated":false,"outputFile":null,"warning":null}
   ```

5. **核对末行 JSON 摘要**：
   - 退出码非零时，依据摘要 `error.code` 与 `error.message` 按 §3 恢复策略处理。
   - `truncated: true` 时禁止用前几行推断全量结果，优先下推 `COUNT`/`SUM`/`GROUP BY` 重算；确需逐行分析须先确认 `rowCount` 已知且无溢写告警再读 `outputFile`。

6. **按需保存至 Workspace 或本地书签**：
   - 仅当用户明确要求创建分析或保存到工作台时上传最终已验证的只读 SQL（日常试探、失败语句、原对话与结果文件不自动上传）：
     ```bash
     bd-cli save 订单状态分布 --workspace --agent --catalog tpch --schema tiny --sql 'SELECT orderstatus, count(*) AS orders FROM tpch.tiny.orders GROUP BY orderstatus' --desc '按订单状态计数'
     bd-cli workspace list --agent
     bd-cli workspace get <查询ID> --sql --agent
     bd-cli run <查询ID> --workspace --agent
     ```
   - 确认返回 `target: "workspace"` 后把 `url` 与结论一并交付；保存失败时分别说明查数与保存结果，勿悄悄退回本地或换账号，重试保持同参数与 `--request-id`。
   - 仅建本地参数化书签（用单引号防 shell 展开）：
     ```bash
     bd-cli save daily_region --local --catalog tpch --schema tiny --sql 'SELECT regionkey, name FROM tpch.tiny.region WHERE regionkey = ${rk}' --desc "按区域查名称"
     bd-cli run daily_region --local --var rk=1 --dry-run && bd-cli run daily_region --local --var rk=1 --agent
     ```

---

## 2. 环境变量、常用选项与子命令速查

**环境变量**（优先级：命令行 > 配置文件 > 环境变量；严禁把令牌写入示例或日志，多用户隔离凭证与 `BD_CLI_HOME`）：

| 变量 | 说明 |
| --- | --- |
| `BD_CLI_SERVER` / `BD_CLI_TOKEN` | 分析网关 HTTPS 地址与个人凭据（Workspace CLI 接口拒绝服务账号） |
| `BD_CLI_WORKSPACE_URL` | Workspace HTTPS 根地址（配置后 `save`/`run` 默认走工作台，`--local` 走本地） |
| `BD_CLI_CA_FILE` | 私有 CA PEM 路径（与 JVM 默认信任库合用；省略时自动读 `/etc/uqp/ca/ca.crt`） |
| `BD_CLI_HOME` / `BD_CLI_CONFIG` | 本地状态目录（默认 `~/.bd-cli`，含 `history.db` 与 `tmp/*.jsonl`）/ 配置文件路径 |
| `BD_CLI_MAX_SPILL_BYTES` | `--agent` 溢写文件上限（默认 `16 MiB`，超限自动取消查询并置 `rowCount: null`） |

**常用选项与输出规则**：
- `--agent`：强制只读（`source=bd-cli-agent`），JSONL + 末行摘要；默认上限 `200` 行 / 单格 `500` 字符 / stdout `65536` 字节（可用 `--max-rows`、`--max-cell-chars`、`--max-output-bytes` 覆盖，`0` 不限），超限溢写 `$BD_CLI_HOME/tmp/<queryId>.jsonl`（权限 `0600`，留 24h）或用 `--output-file <path>` 另存。
- `--cid <cid>`（不可与 `--catalog` 同用）、`--schema <db>`、`--read-only`、`--session-id <id>`。
- **JSON 列名与复杂类型**：重复列名自 `_2` 起避让冲突（如 `id, id, id_2` → `id, id_3, id_2`）；`ARRAY`/`ROW` 输出为 JSON 数组；纯标量键 `MAP` 为 JSON 对象，复合键 `MAP` 为 `[[k, v], ...]`。
- **子命令**：`catalogs`、`history [--cid] [--status ok|fail] [--search] [--limit]`、`history top [--table] [--days]`、`history export|import <file>`、`save <name> [--from <id> | --sql '...'] [--workspace|--local] [--request-id]`、`workspace list`、`workspace get <id> [--sql]`、`run <id|name> [--workspace|--local] [--var k=v] [--dry-run]`、`rerun <id> [--dry-run]`。

---

## 3. 错误码与恢复策略

以退出码及末行摘要 `error.code` / `error.message` 为准（Trino 协议可能在 HTTP 200 响应体内返回失败）：

| 错误码 / 状态 | 含义 | 智能体处理方式 |
| --- | --- | --- |
| `TABLE_DENIED` / `PERMISSION_DENIED` | 当前账号缺表权限 | 停止重试，按返回说明缺失的表 `READ` 权限并引导去权限中心申请 |
| `AUTHZ_UNAVAILABLE` | 权限中心不可用 | 暂停并报告服务异常，切勿判为用户缺权或绕道 |
| `READ_ONLY_MODE` | 只读入口收到写语句 | 保持只读；分析改写为查询，写表说明应走有权限的数据开发流程 |
| `TRINO_ONLY` / `CATALOG_NOT_FOUND` / `CATALOG_MISSING` | 非 Trino 或目录缺失/停用 | 重跑 `bd-cli catalogs --output-format JSON` 核对可用 Trino 目录 |
| `SYNTAX_ERROR` / `PARSE_INCOMPLETE` / `UNSUPPORTED_STATEMENT` / `SQL_TOO_LONG` | 语法错、解析不完整或语句不支持/超长 | 补齐 `catalog.schema.table` 或简化为单条受支持的 Trino 只读 SQL |
| `CROSS_DATASOURCE` / `SESSION_PROPERTY_DENIED` | 跨 `cid` 或覆盖受管会话属性 | 按数据源分拆查询，或移除受限 `--session` 参数 |
| `CONCURRENCY_GROUP` / `CONCURRENCY_ACCOUNT` / `TENANT_QUOTA_FULL`（429） | 并发占位已满 | 按 `Retry-After` 等待后有限重试，避免并发重提 |
| 累计用量超限（429） | 账号或资源组用量到顶 | 停止重试，向用户汇报当前用量、上限与 `resetAt` |
| `401` / `TLS_ERROR` / `CONNECT_ERROR` | 凭据失效、CA 不受信任或服务不可达 | 停止重试，核对本人凭证、`BD_CLI_SERVER`/`BD_CLI_WORKSPACE_URL` 与 `BD_CLI_CA_FILE` |
