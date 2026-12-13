# UQP `bd-cli` 查询、选项与错误恢复参考

## 1. Trino 目录与只读查询

`bd-cli catalogs --output-format JSON` 列出分析网关登记的活跃 Trino 目录。每行包含数据源编号 `cid`、目录名 `catalog`、引擎 `TRINO` 和方言 `trino`。外部数据库通过 Trino Catalog 接入时，仍需使用 Trino SQL。

| 操作 | 具体规则 |
| --- | --- |
| 确认目标 | 一条查询只能使用同一 `cid` 下的目录。一个 `cid` 对应多个目录时，用 `--catalog` 指定具体目录。 |
| 探查结构 | 使用 `SHOW SCHEMAS FROM tpch`、`SHOW TABLES FROM tpch.tiny` 或 `DESCRIBE tpch.tiny.region`。将示例名替换为实际目录、schema 和表名。 |
| 读取数据 | 建议使用 `catalog.schema.table` 全名。使用短表名时明确指定 `--catalog` 和 `--schema`。每张源表都需要当前用户的 `READ` 权限。 |
| 只读执行 | `--agent` 强制只读。每次提交一条 SQL。即使账号持有 `WRITE`，智能体也不能在此入口写表。 |
| 工作台复用 | 通过 Workspace 保存或获取查询定义，按调用者身份在分析网关只读运行。不能覆盖已保存查询的 `cid`、`catalog` 和 `schema`。共享定义不会共享结果或授予表权限。 |

Spark Connect 是 Workspace 的交互式开发通道。企业 Airflow 在 Kubernetes 上调度 Spark 批处理。两者都不能通过切换 `bd-cli` 方言来调用。

---

## 2. `bd-cli` 环境变量与常用选项

### 环境变量（优先级：命令行 > 配置文件 > 环境变量）
| 变量 | 说明 |
| --- | --- |
| `BD_CLI_HOME` | 本地状态目录（默认 `~/.bd-cli`），存放 `config`、`history.db`、`catalogs-<网关来源的 SHA-256>.json`、`tmp/*.jsonl` |
| `BD_CLI_CONFIG` | 指定配置文件路径（优先于 `$BD_CLI_HOME/config` 与 `~/.trino_config`） |
| `BD_CLI_SERVER` | UQP 分析网关 HTTPS 地址 |
| `BD_CLI_WORKSPACE_URL` | 工作台 HTTPS 根地址。配置后 `save` 和 `run` 默认使用工作台，显式 `--local` 选择本地书签。工作台要求个人 SSO Token |
| `BD_CLI_TOKEN` | 智能体使用当前用户的个人凭证。网关支持的服务账号不能用于个人工作台查询接口。 |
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

执行 SQL 时以进程退出状态、末行摘要中的 `error.code` 和 `error.message` 为准。Trino 协议可以在 HTTP 200 的响应体里返回失败状态。下表的查询错误码与 HTTP 状态并非一一对应。工作台保存、列举和读取查询是单独的请求，成功时 `--agent` 输出单个 JSON 对象。

| 错误码或状态 | 含义 | 智能体处理方式 |
| --- | --- | --- |
| `TABLE_DENIED` / `PERMISSION_DENIED` | 当前身份无权访问所需的表 | 停止重试，按返回信息说明缺少的权限。需要时向企业权限中心申请对应表的读权限。 |
| `AUTHZ_UNAVAILABLE` | 无法确认表授权 | 暂停查询并报告服务异常，不能当成用户缺权或尝试其他入口。 |
| `READ_ONLY_MODE` | 只读入口收到写语句 | 保持只读。若目标是分析，改用只读查询。如果需要写表，说明应通过有权限的数据开发流程处理。 |
| `TRINO_ONLY` | 选中了非 Trino 数据源 | 重新获取网关目录。外部数据使用已登记的 Trino Catalog，Spark 任务使用工作台对应入口。 |
| `SYNTAX_ERROR` / `PARSE_INCOMPLETE` | Trino SQL 语法有误或网关无法完整解析 | 检查完整表名、默认目录与 schema，必要时简化 SQL。 |
| `UNSUPPORTED_STATEMENT` / `SQL_TOO_LONG` | 语句类型不受支持或请求超长 | 使用支持的只读语句并简化查询，每次提交一条。 |
| `CROSS_DATASOURCE` | 语句涉及不同 `cid` 的目录 | 核实各表的归属和授权，按数据源分别查询。 |
| `CATALOG_NOT_FOUND` / `CATALOG_MISSING` | 目录不存在、未指定或已停用 | 用 `bd-cli catalogs --output-format JSON` 核对可用目录。 |
| `SESSION_PROPERTY_DENIED` | 试图覆盖受管的会话属性 | 移除受限的 `--session` 参数或 SQL 中的设置。 |
| `CONCURRENCY_GROUP` / `CONCURRENCY_ACCOUNT` / `TENANT_QUOTA_FULL`（429） | 并发占位已满 | 根据 `Retry-After` 等待后有限重试，避免并发重提。 |
| 累计用量超限（429） | 账号或资源组的用量达到上限 | 停止重试，根据响应告知当前用量、上限和可用的 `resetAt`。 |
| 身份验证失败（401） | 凭证失效或身份不可确认 | 停止重试，通过原登录流程更新本人凭证。 |
| `TLS_ERROR` / `CONNECT_ERROR` | 证书不受信任或服务不可达 | 按失败操作核对 `BD_CLI_SERVER` 或 `BD_CLI_WORKSPACE_URL` 及 `BD_CLI_CA_FILE`。 |
