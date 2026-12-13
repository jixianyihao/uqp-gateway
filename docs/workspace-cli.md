# 智能体创建分析，在 Workspace 继续使用

**升级提示**　新版 Workspace 须在全部共享及专用 Gateway 支持 `POST /uqp/v1/authorize` 后上线。权限来源、结果复核、有效期及回退顺序见[表级读写权限手册](table-authorization.md)。

员工在智能体里说「按订单状态统计订单量，保存到我的工作台」。智能体用本人身份查数、确认口径、保存最终查询，把结果和链接交给员工。打开链接后选 **只读运行**，可切换表格和图表。参数化查询先填写参数。点击查询名进入 SQL 编辑器，拥有编辑权限的人可以保存新版本。

找不到链接时，登录同一账号和租户，在 **已保存查询 → 我创建的** 查找。**来自 bd-cli** 还包括他人授权给你的命令行查询。进入页面、窗口重新获得焦点或手动刷新时会更新列表，未保存的编辑器草稿保留。链接本身不会运行 SQL，也不授予访问权。

## 1　使用范围

| 操作 | 结果 |
| --- | --- |
| 智能体使用个人凭证保存查询 | Workspace 保存查询定义、来源、所有者、版本、数据源、说明和标签。个人或团队查看范围沿用现有 ACL |
| 只读查看者运行已授权查询 | 以查看者当下的身份和数据权限重新计算，可查看表格或图表。无编辑权限时不能覆盖他人定义 |
| 所有者或获准编辑者在网页修改 SQL | 生成同一查询的新版本。下次按 ID 读取或运行使用最新定义 |
| 临时问数、试探目录、查询历史、旧本地书签 | 不自动发布。要保留一条历史，用 `save --from` 明确选择 |
| 仅有共享服务账号的无人值守任务 | CLI 个人资产接口拒绝服务账号。请使用个人授权的智能体会话 |

本次交付的跨端资产是 **已保存查询**。不把整段对话、结果明细、图表样式、仪表板、Notebook 或 Airflow 作业作为查询上传。运行结果和日志仍受现有查询执行、审计和留存策略管理。只读运行、修改查询定义和写入源表分别受控。这里的分析师和只读查看者描述使用场景，现有账号角色和资源 ACL 继续生效。

## 2　配置与快速验证

客户端和服务端需要一起升级。平台管理员按第 5 节开启接口。智能体运行环境预置以下配置，使用者无需手输 Token。多个员工共用智能体服务时，按已认证用户区分凭证、进程环境及 `BD_CLI_HOME`，避免混用历史、凭证或临时文件。

| 配置 | 用途 |
| --- | --- |
| `BD_CLI_SERVER` | 分析网关的 HTTPS 地址。查数和 CLI 运行都走此处 |
| `BD_CLI_WORKSPACE_URL` | 可信工作台的 HTTPS 根地址，例如 `https://workspace.example.com`。可带端口，不带用户信息、路径、参数或片段。返回的链接使用同一地址 |
| `BD_CLI_TOKEN` | 由企业登录流程注入的个人凭证。过期时重新获取。CLI 不读取浏览器 Cookie，也没有新增自动续期服务 |
| `BD_CLI_CA_FILE` | 私有 CA 的 PEM 文件，须能验证网关和工作台证书。工作台连接禁用重定向，不支持跳过 TLS 验证 |

以下 PowerShell 示例使用测试环境的 `tpch` 目录。先核对目录是否存在，其他环境替换为本人已获授权的目录和表。单引号可保留模板变量。

```powershell
bd-cli catalogs --output-format JSON
$sql = 'SELECT orderstatus, count(*) AS orders FROM tpch.tiny.orders GROUP BY orderstatus ORDER BY orderstatus'
bd-cli --catalog tpch --agent --execute $sql
$saved = bd-cli save 订单状态分布 --workspace --agent --catalog tpch --schema tiny --sql $sql --desc '每行一笔订单，按订单状态计数' --tags '订单,日常分析' | ConvertFrom-Json
if ($LASTEXITCODE -ne 0 -or $saved.target -ne 'workspace') { throw '尚未保存到 Workspace' }
$saved.url
bd-cli workspace list --agent
bd-cli workspace get $saved.id --agent --sql
bd-cli run $saved.id --workspace --agent
```

**交给智能体的返回规则。** 查询使用 JSONL，读完最后一行再判断是否成功。若 `truncated=true`，先下推聚合重查，避免用预览数据代表全量。保存、列表和详情使用单个 JSON 对象。保存成功须确认 `target=workspace`、`id` 和 `url`。若查数成功但保存失败，分别反馈两步结果，并保留重试所需的请求编号。详见 [Agent 指南](../.agents/skills/uqp-query/SKILL.md)。

### 保存位置、命名和重试

| 命令或条件 | 行为 |
| --- | --- |
| 已设置工作台地址 | `save` 与 `run` 默认使用 Workspace。访问失败会返回非零退出码，不改存或运行本地同名书签 |
| 未设置工作台地址 | 沿用本地书签。智能体需要交付工作台链接时显式传 `--workspace`，缺配置会报错 |
| `--local` | 只用本机书签，不能与 `--workspace` 同用。历史导入导出仍只覆盖本地数据 |
| `bd-cli save 月度销售 --workspace --from 42 --agent` | 以本地历史编号 42 的 SQL 和目标创建资产。截断过的历史 SQL 不可保存 |
| `bd-cli run <查询ID> --workspace --dry-run` | 预览最新 SQL 与执行目标。名称重复时按 ID 运行。远端运行禁止覆盖已保存的 CID、目录和 schema |
| `bd-cli workspace get <查询ID> --agent` | 默认返回元数据和链接。显式添加 `--sql` 才向终端打印最新 SQL |

同一租户、同一账号、同一请求编号只创建一次。重试保留相同的 `--request-id` 和内容。编号可用 1 到 128 个英文字母、数字及 `._:-`。省略编号时按规范化的查询定义计算指纹。首次创建返回 201，重放返回 200 和当前版本，原有网页编辑不会被重放覆盖。同一编号对应不同内容返回 409。更改内容后再次执行 `save` 可能创建同名新查询，更新已有查询应在网页打开原 ID 保存。删除查询后原记录的去重键随之释放。

### 参数化查询

```powershell
$sql = 'SELECT name FROM tpch.tiny.region WHERE regionkey = ${rk}'
$q = bd-cli save 按编号找地区 --workspace --catalog tpch --sql $sql --agent | ConvertFrom-Json
bd-cli run $q.id --workspace --var rk=1 --agent
```

变量名以英文字母或下划线开头，后续可含数字，区分大小写。裸占位符 `${rk}` 接受带可选正负号的整数或小数。完整单引号内的占位符 `'${region}'` 接受文本，传入原值即可，程序会处理单引号。参数不能替代 SQL 结构。两端拒绝缺失或多余的变量、控制字符、分号、注释标记和超过 1,024 字符的值。

## 3　服务端接口和授权

```mermaid
flowchart LR
    User[员工] --> Agent[智能体] --> CLI[bd-cli]
    User --> Web[Workspace 网页]
    CLI -->|个人 Bearer| Assets[Workspace 查询服务]
    Web -->|登录会话| Assets
    Assets -->|同一 ID 和版本| PG[(Workspace PostgreSQL)]
    Assets -->|核验个人凭证| GW[分析网关]
    Assets -->|核对账号和租户| Console[UQP Console]
    CLI -->|只读运行| GW
    Assets -->|网页只读运行| GW
    GW -->|权限、配额与路由| Trino[Trino]
```

| HTTP 接口 | 认证与语义 |
| --- | --- |
| `POST /ws/api/v1/cli/queries` | 个人 Bearer。可选 `Idempotency-Key`。接受 `name, sql, description, cid, catalog, schema, tags`。要求只读模板，CID 或目录至少提供一项，必须能唯一定位 Trino 目录。服务端确定账号和租户 |
| `GET /ws/api/v1/cli/queries` | 个人 Bearer。返回 `queries` 元数据，不包含 SQL 和历史版本 |
| `GET /ws/api/v1/cli/queries/{id}` | 个人 Bearer。与网页共用权限检查，读取当前定义及版本 |
| `GET /ws/api/v1/queries`、`GET /ws/api/v1/queries/{id}` | 浏览器登录会话。沿用本人、显式用户或租户授权、当前租户管理员及平台管理员可见范围 |
| `POST /ws/api/v1/queries/{id}/run` | 浏览器会话。仅收 `parameters` 与 `limit`。服务端重查 ACL 和目标，以查看者的 SSO 凭证强制只读执行，跳过结果缓存读写。返回 202，继续用原 statements 接口轮询或取消 |
| `PUT /ws/api/v1/queries/{id}` | 浏览器会话。按编辑权限更新，SQL 变化时生成新版本 |

网关的 `POST /uqp/v1/token` 仅接受个人凭证。Workspace 再从 Console 获取当前租户。CLI 接口不签发网页会话。来源 `bd-cli` 用于展示和审计，不能作为权限依据。资产 ID 跨版本稳定，单次执行的编号另行记录。平台管理员和租户管理员的可见范围遵循原有服务端规则。

## 4　常见问题

| 现象 | 处理 |
| --- | --- |
| 返回 `target=local` | 检查工作台地址和 `--local`。本地书签不会自动上传 |
| HTTP 400 | 检查 SQL 是否为单条只读查询。一个 CID 对应多个目录时用 `--catalog` 明确目标。名称最多 200 字符，SQL 最多 65,536 字符 |
| HTTP 401 或 403 | 确认个人凭证是否过期或被撤销。区分查询资产权限与底层表权限。不能借用查询所有者的账号 |
| HTTP 404 | 检查地址、服务版本、开关、当前租户和查询 ID。不要向其他账号披露资产是否存在 |
| HTTP 409 | 请求编号已绑定另一份内容。先检查原查询，确认需要新建后再用新编号 |
| HTTP 502 或超时 | 检查分析网关个人凭证校验、Console 身份接口与 CA。结果未知时使用原请求编号重试 |
| 工作台链接无法在桌面打开 | 确认智能体和浏览器都能解析该地址。本机 Kubernetes 示例的服务名仅集群内可达，可在端口转发后的工作台打开同一 `#/queries?id=...` |

## 5　部署、验收和回退

1. 构建工作台网页和服务端，同时构建新版 CLI。参考 [本机开发与运行](../uqp-platform/deploy/k8s-local/README.md)。网页产物由构建流程生成。启动时 Flyway V3 为 `ws_query` 添加两个可空列、唯一索引和 ACL 检索索引。旧数据继续显示为工作台来源。生产迁移前核对备份、索引构建窗口和 DDL 权限。
2. 生产 [Workspace Chart](../uqp-platform/deploy/k8s-workspace-production/README.md) 设置 `security.cliQueriesEnabled: true`，对应 `UQP_WORKSPACE_CLI_QUERIES_ENABLED=true`。默认关闭，独立于浏览器手工 Token 登录。保留已有 NetworkPolicy，通过获准入口访问。本地示例开启，`uqp-client` 已配置内部工作台地址。
3. 发布支持新接口的服务端和网页后，再给客户端分发工作台地址。先用普通员工验证。下列集群验收仅适用于已部署新版的本地测试环境，使用模拟用户和 `tpch`，创建并清理自己的测试查询。

```powershell
python uqp-platform/deploy/k8s-local/scripts/verify-all-e2e.py --only workspace_cli
```

4. 检查同一 ID 的创建重试、本人列表、只读运行、网页编辑、CLI 读取。再用未共享的同租户成员和另一租户检查拒绝访问。检查带查询链接的登录、窗口刷新与未保存草稿。
5. 回退时先撤下客户端的工作台默认配置并告知使用者，保留需明确用 `--workspace` 的自动化以便失败可见。关闭 CLI 接口开关，已创建的查询仍能在网页查看。需要回退应用版本时按同一批次回退网页和服务端。保留 V3 数据，旧应用启动前核对 Flyway 对更高版本迁移的兼容性。

## 6　按原 Gateway 基线规划 3,000 名用户

按 **3,000 个注册账号** 准备成员和查询资产。运行容量沿用原 Gateway 的办法，按高峰期实际提交、结果翻页和占用中的查询评估。打开工作台、查看列表和保存定义均不提交分析 SQL。网页运行和智能体运行使用同一套网关准入，不给每个账号、入口或部门预留一份算力。

### 原 Gateway 的流量参考

历史设计来自 Git 提交 `41dc0a4` 的 `docs/unified-query-gateway-hld-v2.md` 第 9 节。文档已在后续版本合并，使用下列命令可核查原文。

```powershell
git show 41dc0a4:docs/unified-query-gateway-hld-v2.md | Select-Object -Skip 390 -First 7
```

| 原设计统计项 | 历史估算 | 本期使用方法 |
| --- | ---: | --- |
| 全平台分析查询 | 约 400 万次/日，平均 46 次提交/秒 | 合并统计交互查询和调度流量。一次分析可能产生多条 SQL，逐条计数 |
| 高峰和整点 | 高峰 460 次提交/秒，整点突发 2,000 次提交/秒 | 作为共享网关的分阶段回放参考。分别观察平时、整点调度叠加和单副本降级，按实测降低或提高回放值 |
| 结果翻页 | 4,000 至 12,000 次请求/秒 | 用接近现场的行宽和拉取节奏核对网关吞吐与内存。网页轮询工作台状态单独统计 |
| 旧版 Redis 配额路径 | 高峰约 3,000 至 4,000 次操作/秒 | 核对当前配额占位、续期、释放和计量带来的实际操作量。工作台会话、缓存和结果存储单独估算 |

以上为原系统全平台的**设计估算**，尚未对当前系统按这些速率做压测。每秒提交数衡量请求到达速度，同时运行数取决于查询耗时、队列和配额。使用 Gateway 审计中按时间对齐的提交、完成记录与实时占位数核对并发。工作台没有承担 CLI 的全部 SQL 提交与翻页流量，因此不将整个平台的 QPS 直接折算成工作台副本数。

### 以现有配置起步

| 对象 | 首期沿用的配置 | 判断是否需要调整 |
| --- | --- | --- |
| 共享分析 Gateway | [生产 Chart](../uqp-platform/deploy/k8s-production/chart/values.yaml) 默认 2 副本，[每副本](../uqp-platform/deploy/k8s-production/chart/files/core.yaml) 请求 2 核、上限 4 核、内存 4 GiB | 沿用[原网关容量基线](../uqp-platform/deploy/k8s-production/README.md#71-默认生产容器规格与-jvm-基线guaranteed-内存)，对照峰值 SQL 提交速率、翻页吞吐、延迟和 CPU。部署覆盖值以现场实际配置为准 |
| SQL 并发及用量 | 复用 Console 配置的租户配额、资源组和单账号上限，两个入口走[网关准入](../uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/api/UqpProxyInterceptor.java)和[共享占位](../uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/quota/RedisQuotaManager.java) | 429 先分清租户、组、单账号并发及累计用量。若 Trino 已排队，先检查后端及 SQL 负载。增加网关副本不会增加查询名额 |
| Workspace | [生产 Chart](../uqp-platform/deploy/k8s-workspace-production/chart/values.yaml) 默认 2 副本，每副本请求 0.5 核、上限 2 核、内存 1 GiB。[每副本连接池](../uqp-platform/uqp-workspace/src/main/java/io/uqp/workspace/WorkspaceApp.java) 上限 12 | 观察 `uqp_workspace_http_duration_seconds`、`uqp_workspace_active_sessions` 和 `uqp_workspace_db_pool_connections{state="awaiting"}`。两份连接池合计上限 24，另留迁移、滚动更新和运维连接 |
| 调度和计算 | 保留企业共享 Airflow、已有原生 Kubernetes 弹性 Spark 和 Trino 路由组 | 按现有任务排队、查询执行、取消、用量与资源回收记录评估。批量 ETL 与交互分析分别验收 |

首期上线对比同一业务高峰时段的网关提交量、分页量、已占名额和拒绝原因。已通过 CLI 发起的 SQL 保存到工作台后不会再次执行，用户重新运行才产生新请求。生产并发沿用现场已有配额，仓库没有提供现场峰值监控数据。以下两档线程数仅为列表测试输入。

### 列表读取基准

2026-12-12 本机离线验证使用 JDK 25、PostgreSQL 17 和单个 12 连接池。单租户 3,000 个模拟账号，每人 10 份短 SQL、每份 3 个版本，共 30,000 份查询、90,000 条版本，另有 30 条用户授权。每档预热 300 次，再覆盖全部账号各一次。CLI 摘要列表与网页完整列表各占一半，校验个人和共享范围、版本及顺序。

| 并发线程 | 实测样本 | P50 | P95 | P99 |
| ---: | ---: | ---: | ---: | ---: |
| 30 | 3,000 | 3.30 ms | 14.41 ms | 24.64 ms |
| 100 | 3,000 | 2.23 ms | 42.26 ms | 66.29 ms |

这是一次预热后的短时存储层测试，延迟包括等待连接。普通成员列表按本人和 ACL 索引定位，版本按最多 500 份查询分批读取。以上数据不包含网络、SSO、浏览器、管理员全租户列表或 Trino 执行。生产放量前应用有代表性的 SQL 长度、共享比例和活跃率复测，记录登录和列表 P95、数据库等待、网关排队、限流和实际 SQL 耗时。

在独立测试库复现时，使用环境变量 `UQP_WORKSPACE_TEST_PG_URL` 指定含数据库名的 JDBC 地址，通过 `UQP_TEST_PG_USER`、`UQP_TEST_PG_PASSWORD` 提供建临时 schema 的凭证，`UQP_WORKSPACE_TEST_REDIS_URI` 指向测试 Redis。普通 CI 跑跨端功能用例，容量基准按需单独启用。测试结束清理本次创建的随机 schema。

```powershell
$env:UQP_WORKSPACE_SCALE_TEST = '1'
mvn -f uqp-platform/pom.xml -B -ntp -pl uqp-workspace,bd-cli -am test
```

在日志中查找 `UQP_SCALE`，确认 [容量测试](../uqp-platform/uqp-workspace/src/test/java/io/uqp/workspace/SavedQueryScaleTest.java) 和 [跨端测试](../uqp-platform/uqp-workspace/src/test/java/io/uqp/workspace/CliSavedQueriesTest.java) 均实际执行。缺少指定环境变量时，相关外部依赖用例会被跳过。
