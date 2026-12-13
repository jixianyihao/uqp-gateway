---
name: uqp-query
description: >-
  Run read-only Trino SQL through the UQP analytics gateway using bd-cli --agent.
  Use for catalog discovery, interactive analysis, saving or reopening Workspace queries,
  reusing local query history or bookmarks, inspecting JSONL result spills, and
  troubleshooting UQP query permissions, syntax errors, quotas or concurrency limits.
---

# UQP 企业级湖仓数据平台 · 智能体问数与查询复用

智能体通过 `bd-cli --agent` 用提问者的身份执行只读分析。SQL 由 UQP 分析网关提交给 Trino。即使数据来自 MySQL 等外部系统，也要使用已登记的 Trino Catalog 和 Trino SQL。不要直连底层数据库或改用其他账号。

要在 Workspace 中继续分析，可将查询定义保存到工作台。获取和保存定义走 Workspace 接口，重新运行仍由网关检查当前用户的表权限。交互式 Spark 开发使用 Workspace 的 Spark Connect 通道，批量 Spark 作业由企业 Airflow 调度到 Kubernetes。

---

## 1. 运行方式与环境约定

由运行环境为当前用户注入 `BD_CLI_TOKEN` 和 `BD_CLI_SERVER`，也可使用个人配置文件 `~/.bd-cli/config`。使用私有 CA 时，通过 `BD_CLI_CA_FILE` 提供现场 PEM 文件。多用户环境按账号隔离凭证和 `BD_CLI_HOME`，避免混用历史、书签与结果文件。不要把令牌写入命令示例、聊天或日志。[连接变量与信任配置](./references/dialects-and-errors.md#2-bd-cli-环境变量与常用选项)

本机 Kubernetes 演示环境在命名空间 `uqp` 的 `deploy/uqp-client` 中预装了 `bd-cli`，并已配置分析网关、工作台地址和 CA。先确认演示会话已获得本人的凭证。子命令的选项放在名称之后，例如 `bd-cli catalogs --output-format JSON`。

---

## 2. 标准 6 步查数工作流

### 第 1 步　确认可用的 Trino 目录
```bash
bd-cli catalogs --output-format JSON
```
从 JSON 数组确认实际的 `cid` 和 `catalog`。当前网关仅返回 `engine=TRINO`、`dialect=trino` 的目录。同一 `cid` 可以包含多个目录，需要精确指定时用 `--catalog`。

### 第 2 步　查找可复用的查询

需要复用已保存的分析时，先在 Workspace 中按 ID 核对查询定义。要找以前执行过的 SQL，可在用户自己的本地历史中检索表名和分区字段。

```bash
bd-cli history top --output-format JSON --limit 10
bd-cli history --search orders --output-format JSON --limit 10
```

用 `bd-cli rerun <历史ID> --dry-run` 检查 SQL 和数据源，确认后用 `bd-cli rerun <历史ID> --agent` 只读重跑。

### 第 3 步　按 Trino 目录探查表结构

假设目录中有 `tpch` 且其下有 `tiny`，可按以下方式确认示例表和字段。现场运行时换成实际可用的名称。

```bash
bd-cli --agent --catalog tpch --execute "SHOW SCHEMAS FROM tpch"
bd-cli --agent --catalog tpch --execute "SHOW TABLES FROM tpch.tiny"
bd-cli --agent --catalog tpch --execute "DESCRIBE tpch.tiny.orders"
```

能看到表名不代表能读表。查询、预览或统计业务数据时，当前账号须具备所有源表的 `READ`。详见[Trino 目录与只读查询](./references/dialects-and-errors.md#1-trino-目录与只读查询)。

### 第 4 步　使用 `--agent` 模式执行查询

```bash
bd-cli --agent --catalog tpch --schema tiny --execute "SELECT orderstatus, count(*) AS orders FROM tpch.tiny.orders GROUP BY orderstatus"
```
`--agent` 使用只读模式，每次 `--execute` 提交一条 SQL。用分区过滤和 `LIMIT` 控制预览范围。命令依次输出 JSONL 数据和末行摘要。[输出选项、默认上限与溢写配置](./references/dialects-and-errors.md#2-bd-cli-环境变量与常用选项)

```json
{"queryId":"...","cid":"10","engine":"TRINO","elapsedMs":120,"rowCount":3,"truncated":false,"outputFile":null,"warning":null}
```

### 第 5 步　核对末行 JSON 摘要

- 若进程退出码非零，检查摘要的 `error.code` 和 `error.message`，按[错误恢复策略](./references/dialects-and-errors.md#3-错误码与恢复策略)处理。
- 若 `truncated: true`，不能用 stdout 的前几行推断全量结果。优先在 SQL 中使用 `COUNT`、`SUM` 或 `GROUP BY` 重新计算。
- 若需要逐行分析，先确认 `rowCount` 已知，且 `warning` 未报告溢写上限或保存失败，再读取 `outputFile`。否则缩小查询范围或改用 SQL 聚合。

### 第 6 步　在 Workspace 交付可复用的分析

用户要求创建分析、保存查询或在工作台查看时，先确认 Workspace 已启用 CLI 查询接口，并已配置 `BD_CLI_WORKSPACE_URL` 和提问者的个人凭证。验证指标口径和结果完整性后，保存最终只读查询、标题和统计口径。日常试探、失败的查询、原始对话和结果文件不自动上传。

```bash
bd-cli save 订单状态分布 --workspace --agent --catalog tpch --schema tiny --sql 'SELECT orderstatus, count(*) AS orders FROM tpch.tiny.orders GROUP BY orderstatus' --desc '按订单状态计数，每行一笔订单'
bd-cli workspace list --agent
```

确认保存成功且 JSON 的 `target` 为 `workspace` 后，把返回的 `url` 和业务结论一起交给用户。复用时将保存结果的 `id` 代入 `bd-cli workspace get <查询ID> --sql --agent` 查看最新定义，再用 `bd-cli run <查询ID> --workspace --agent` 只读重跑。

命令行操作不能代替数据授权。遇到地址缺失、拒绝访问或写入失败时，分别说明查数和保存的结果，不要改用其他账号或悄悄退回本地。重试保持同一组参数和 `--request-id`。用户只要求临时查数时无需创建资产。

### 仅保留本地书签
```bash
# 从历史保存，或直接写参数化 SQL（用单引号包裹，占位符为 ${变量}，避免 shell 展开）
bd-cli save daily_region --local --catalog tpch --schema tiny --sql 'SELECT regionkey, name FROM tpch.tiny.region WHERE regionkey = ${rk}' --desc "按区域查名称"

# 先 dry-run 检查变量替换结果，再执行
bd-cli run daily_region --local --var rk=1 --dry-run
bd-cli run daily_region --local --var rk=1 --agent
```

---

## 3. 详细参考

Trino SQL、常用参数、错误码及处理方法见[命令行参考](./references/dialects-and-errors.md)。
