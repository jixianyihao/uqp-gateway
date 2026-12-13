---
name: uqp-query
description: >-
  Query Trino, Spark, MySQL, Doris, and ClickHouse data sources through the Unified Query Platform (UQP)
  gateway using bd-cli in --agent mode. Use when exploring catalogs/schemas/tables, running read-only
  analytical SQL across engines, creating or opening shared Workspace saved queries, reusing local query history or parameterized bookmarks, reading spilled
  JSONL result files, or troubleshooting UQP gateway errors (429 quota/concurrency, 403 table permission,
  SQL dialect/parser rejections).
---

# UQP 数据面查询指南（`bd-cli` + `--agent`）

所有数据查询统一经由 `bd-cli` 连到 UQP 分析网关（`uqp-gateway`），不要直连底层 Trino / Spark / MySQL / Doris / ClickHouse。

---

## 1. 运行方式与环境约定

运行 `bd-cli` 前设置 `BD_CLI_SERVER` 和 `BD_CLI_TOKEN`，也可以使用 `~/.bd-cli/config` 指定连接选项。生产网关使用私有 CA 时，可通过 `BD_CLI_CA_FILE` 提供现场 PEM 文件。[连接变量与信任配置](./references/dialects-and-errors.md#2-bd-cli-环境变量与常用选项)

- **本机 K8s 测试集群（`docker-desktop` 命名空间 `uqp`）**：
  - `deploy/uqp-client` 容器内已预装 `/usr/local/bin/bd-cli`（含 AppCDS 加速）、`BD_CLI_SERVER` 与 `BD_CLI_CA_FILE`，直接传入 `BD_CLI_TOKEN` 即可：
    ```bash
    kubectl --context docker-desktop -n uqp exec deploy/uqp-client -- \
      env BD_CLI_TOKEN=<token> bd-cli <子命令或查询选项>
    ```
子命令的选项放在名称之后，如 `bd-cli catalogs --output-format JSON`。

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
先确认上一步取得的 `cid` 和方言。以下示例列出 Trino catalog 中的表并读取列定义。

```bash
bd-cli --agent --cid 10 --execute "SHOW TABLES FROM tpch.tiny"
bd-cli --agent --cid 10 --execute "DESCRIBE tpch.tiny.region"
```

MySQL、Doris、Spark 和 ClickHouse 各自支持的探测语句、库名写法和允许查询的系统表见[方言矩阵](./references/dialects-and-errors.md#1-各引擎方言与安全限制矩阵)。

### 第 4 步：始终用 `--agent` 模式执行查询
```bash
bd-cli --agent --cid <cid> [--schema <db>] [--session-id <id>] --execute "<SQL>"
```
`--agent` 使用只读模式，每次 `--execute` 提交一条 SQL。用分区过滤和 `LIMIT` 控制预览范围。命令依次输出 JSONL 数据和末行摘要。[输出选项、默认上限与溢写配置](./references/dialects-and-errors.md#2-bd-cli-环境变量与常用选项)

```json
{"queryId":"...","cid":"10","engine":"TRINO","elapsedMs":120,"rowCount":3,"truncated":false,"outputFile":null,"warning":null}
```

### 第 5 步：必读最后一行 JSON 摘要，严禁凭截断结果下结论
- 若摘要含 `error` 字段（同时进程退出码非 0）：读取 `error.code` 与 `error.message`，按 [references/dialects-and-errors.md](./references/dialects-and-errors.md) 的恢复策略处理，不要盲目死循环重试。
- 若 `truncated: true`：
  - **绝对不要仅凭 stdout 的前 N 行做聚合结论或断言全量数据**；
  - 优先把聚合（`COUNT` / `SUM` / `GROUP BY` / `TOP N`）下推到 SQL 重查；
  - 若确实需要逐行分析，先确认摘要的 `rowCount` 已知，`warning` 也未报告溢写上限或保存失败，再读取 `outputFile`。否则缩小查询范围或将聚合下推到 SQL。

### 第 6 步　在 Workspace 交付可复用的分析

用户要求创建分析、保存查询或在工作台查看时，使用当前用户的个人凭证和已配置的 `BD_CLI_WORKSPACE_URL`。先验证指标口径和结果完整性。把最终的只读查询、标题和统计口径存入工作台。日常试探、失败的查询、原始对话和结果文件不自动上传。

```bash
bd-cli save 订单状态分布 --workspace --agent --catalog tpch --schema tiny --sql 'SELECT orderstatus, count(*) AS orders FROM tpch.tiny.orders GROUP BY orderstatus' --desc '按订单状态计数，每行一笔订单'
bd-cli workspace list --agent
bd-cli workspace get <查询ID> --sql --agent
bd-cli run <查询ID> --workspace --agent
```

确认保存命令成功并且 JSON 的 `target` 为 `workspace` 后，把返回的 `url` 和业务结论一起交给用户。优先按 ID 追问和复用，运行前按需获取最新定义。命令行操作不代替数据授权。遇到地址缺失、拒绝访问或写入失败时，说明查数和保存各自的结果，不要改用其他账号或悄悄退回本地。重试保持同一组参数和 `--request-id`。用户只要求临时查数时无需创建资产。

### 仅保留本地书签
```bash
# 从历史保存，或直接写参数化 SQL（用单引号包裹，占位符为 ${变量}，避免 shell 展开）
bd-cli save daily_region --local --cid 10 --sql 'SELECT regionkey, name FROM tpch.tiny.region WHERE regionkey = ${rk}' --desc "按区域查名称"

# 先 dry-run 检查变量替换结果，再执行
bd-cli run daily_region --local --var rk=1 --dry-run
bd-cli run daily_region --local --var rk=1 --agent
```

---

## 3. 详细参考

方言、常用参数、错误码及对应处理方法见[命令行参考](./references/dialects-and-errors.md)。
