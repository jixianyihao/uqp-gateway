# Workspace 接入企业 Airflow 与原生 Kubernetes Spark

**决策稿 · 2026-12-12**　面向数据平台、调度运维和业务研发。生产现状以企业的 DAG 及运行记录为准。本文的新增接口、表和调度规则是目标设计，交付状态见[实施与验收表](../superpowers/plans/2026-12-12-airflow-governance.md)。

**ETL 权限决定**　Workspace 在交给调度器之前检查所有节点的表读写权限。Airflow 受理之后，排队、定时触发、执行和自动重试都不回查企业表权限。变更任务内容时重新提交，紧急停跑通过调度平台处理。详见[表权限手册](../table-authorization.md)。

## 1　边界与现状

全公司共用已有 Airflow，按作业及项目授权，按工作负载分配资源。继续使用现有 Gateway、Console、Usage Meter 和独立 Workspace 两套发布包。租户或部门增加时只调整成员、授权、配额和绑定。初期按约 3,000 个注册用户规划，容量使用实际到达率、活跃作业、排队和运行时长评估。

```text
Console ──租户、角色、ETL 账号、可用资源与审批──→ Workspace 作业 API
                                               ↑
                               Workspace 网页、bd-cli、智能体代本人
                                               │
  交互式 SQL ─→ Trino Gateway ─→ Trino 多集群    │
  交互开发   ─→ Jupyter / Spark Connect          │
                                               ↓
                     作业版本、授权和运行台账 ←→ 共享企业 Airflow
                                                  ├─ SQL → 原 Gateway
                                                  └─ 批处理 → 已有原生 K8s Spark
                     用量查询 ← Meter / 归档 ← 可信完成事件和运行关联
```

| 仓库中能确认的基础 | 尚需实现或现场验收 |
| --- | --- |
| [AirflowClient](../../uqp-platform/uqp-workspace/src/main/java/io/uqp/workspace/domain/engineering/AirflowClient.java) 调用 REST v1，能触发、查状态、读 Task 日志。[生产 Chart](../../uqp-platform/deploy/k8s-workspace-production/chart/values.yaml) 接受外部 URL、Secret、默认 DAG 和公开地址 | 生产 Airflow 的版本、认证、可调用 DAG、角色和任务 ID 需对照现有实例。生产不安装本地 runner |
| [EngineeringStore](../../uqp-platform/uqp-workspace/src/main/java/io/uqp/workspace/domain/engineering/EngineeringStore.java) 保存 Cron、时区、任务和运行记录。[本地 DAG](../../uqp-platform/deploy/k8s-local/infra/11-airflow.yaml) 的 schedule 为空 | 保存计划不代表已发布。要核实下两个真实调度时刻和运行区间 |
| [EngineeringService](../../uqp-platform/uqp-workspace/src/main/java/io/uqp/workspace/domain/engineering/EngineeringService.java) 在手动提交前检查全部 SQL，向 Airflow 交付解析后的任务快照及运行信息，最多等待约 90 秒。默认不传用户凭据或回调地址 | 只有 [k8s-local 演示](../workspace-e2e-tracker.md) 显式启用个人会话回调。生产沿用企业原生 K8s Spark，需核实既有 DAG 可独立执行，验证执行身份、运行关联、取消和计量 |
| [Console](../../uqp-platform/uqp-console/src/main/java/io/uqp/console/api) 已有租户、服务账号、资源组、Spark 池和审批。[工作台资产](../workspace-cli.md) 已支持 CLI 与网页共享已保存查询 | 项目授权、调度发布和原生 Spark 资源映射是新增工作。bd-cli 当前没有作业命令。数据库分库不能证明共享 DAG 已按项目隔离 |

### 一次具体的运行

华东项目每天北京时间 08:00 加工前一日订单。分析师保存查询，工程师引用查询版本 7 并定义两个节点：Spark 写入分区，Trino 只读校验。负责人审核版本 12、执行账号、来源与目标表、资源规格和时区。Airflow 确认计划后才启用。以 2026-12-13 08:00 的计划为例，触发时刻为 `2026-12-13T00:00:00Z`，数据分区为当地日期 `2026-12-12`。两者分别记录。

Spark 运行 30 分钟时页面持续显示运行中。若校验失败，只重试校验。上游写入的提交凭据保留，禁止再次写同一分区。新的查询版本进入草稿，已发布版本 12 继续引用版本 7，直到下次审批。只读成员可运行本人获准的只读分析，无法借该作业的 ETL 身份写数据。

## 2　谁决定什么

### 2.1　授权边界

**2026-12-12 落地范围**　Workspace 已实施项目成员、作业授权、手动运行和日志访问。新作业默认私有。LOG 单独授予，手动 RUN 要求具备编辑资格。受管版本发布、取消、补数和企业执行配置绑定仍属于后续设计。现行规则和迁移见[作业权限手册](../workspace-job-access.md)。

以下为调度职责映射。角色上限、管理范围、作业授权和表读写如何组合，以[租户角色与数据权限规格](workspace-permissions.md)为准。租户管理员不能跨租户操作。项目是租户内协作范围，部门只用于同步成员和归集成本。没有项目的旧作业保留原租户与所有者，迁移须显式绑定。

| 身份或能力 | 允许范围 | 限制 |
| --- | --- | --- |
| 只读成员 / 分析师 | 本人有权的查询及图表，按作业 VIEWER 查看摘要 | 查看权不附带运行写任务、原始日志或 Airflow 运维权 |
| 作业 EDITOR | 数据工程师可修改草稿、验证参数，具备 RUN 后可申请发布 | 不能通过改 SQL、目标表、资源规格或 runAs 改写已批准版本 |
| 作业 OWNER / 被授权的项目负责人 | 授权协作、暂停本作业计划、申请转移或下线 | 共享 DAG 的全局开关与作业开关分离 |
| 显式 RUN、CANCEL、LOG、BACKFILL 权限 | 在成员范围内对已批准版本执行对应操作。默认只允许取消本人发起的运行，项目运维可管理授权范围内全部运行 | 每项单独判定，补数限定区间、预览影响分区并确认。涉及写入或扩权时执行独立审批 |
| 租户管理员 | 本租户项目、人员、资源限额、委托审批与转交 | 无全局 Airflow 运维权，不能给自己审批新的高权限委托 |
| 平台管理员 | Console 管理策略、绑定和审计，兼容入口仅允许显式操作配置中的共享 DAG | 跨项目读取数据、日志仍需业务授权。全局暂停需展示受影响作业并留痕 |

每次用户请求先从可信身份解析账号和租户，再按 `tenant → project → job → version → run → task` 校验归属及动作。列表在数据库分页前过滤，记录详情和缓存日志执行相同检查。跨租户或不可见资源返回 404，可见但无操作权返回 403。日志只代理绑定的任务与尝试次数，按权限脱敏。普通用户通过作业 ID 操作，不传 DAG ID 或任意日志 URL。企业 Airflow UI 的访问权由企业另行授予，不能依赖隐藏按钮。

网页和 bd-cli 使用同一业务处理逻辑。网页保留会话保护，CLI 沿用个人凭据校验。智能体的默认只读模式不能发布、触发写入、补数或改变计划。审计记录入口、实际操作者、批准者和执行账号。离职时撤销个人访问、转交作业管理权。需要停跑的作业显式暂停，已受理的运行单独取消。

### 2.2　提交前校验与调度防护

| 阶段 | 责任和边界 |
| --- | --- |
| 开发试跑或手动提交草稿 | Workspace 按实际操作者检查作业 RUN、引用查询和每个节点的源表 READ、目标表 WRITE。任一节点拒绝或无法判断，整份任务不提交 |
| 提交生产版本 | 沿用 Console 配置的租户、项目、DAG、执行身份和资源上限。提交前确认发布操作及表读写权限，固定 SQL、数据源、目标和参数范围。Workspace 使用已有调度服务身份调用 Airflow |
| Airflow 已受理 | 使用既有企业执行环境，避免依赖个人会话。只执行已提交的内容，核对作业和运行归属，限制资源、超时和重试，防止重复写入，记录审计。无需向 Workspace 领取权限或逐节点重新审批 |
| 修改、补跑与停跑 | 修改 SQL、读写目标、身份或扩大参数范围须提交新版本。人在原范围内触发已发布版本只检查操作资格和参数。个人撤权不终止在途任务或下个周期，需显式暂停计划、取消在途任务 |

普通用户不能从触发请求覆盖 SQL、运行身份、镜像、命名空间或回调地址。生产 DAG 不接收个人 Cookie、Bearer 或长期密钥。运行环境自身的身份认证、存储访问控制和资源限制继续生效。原有交互查询、结果和日志接口仍按访问者独立授权。

共享 Airflow 的 Python DAG 由可信平台团队发布，业务用户只提交受限任务参数。Airflow 的 [DAG 作者信任边界](https://airflow.apache.org/docs/apache-airflow/2.10.5/security/security_model.html) 与 [Pool 的并发作用](https://airflow.apache.org/docs/apache-airflow/2.10.5/administration-and-deployment/pools.html) 分别处理。分配多个 Pool 无法单独解决权限问题。

## 3　计划怎么进入 Airflow

每个作业只允许一个调度所有者。按下列顺序启用，首批先绑定一个现有的、可安全试跑的作业。

| 模式 | 调度事实来源 | 暂停与变更 |
| --- | --- | --- |
| `EXTERNAL` 现有企业 DAG | 读取已有计划及运行。只导入经批准的 DAG 和任务范围。未确认运行关联和取消能力时只读观察 | 在原系统变更，Workspace 标明外部管理。不能从 Workspace 新造第二份计划或承诺已暂停 |
| `MANUAL` 按需运行 | 受控共享模板，无定时计划。Workspace 持久化运行后触发 | 暂停业务作业只关其新运行入口。禁止自动恢复上游 DAG |
| `MANAGED` 新建周期任务 | 将批准的作业版本、Cron、IANA 时区、激活时刻和计划版本交给现有 DAG 发布流程。由可信模板生成稳定逻辑 DAG 标识，Airflow 负责计时。同一实例和工作进程可承载多个计划 | 只变更该作业对应的独立计划定义。计划管理接口拒绝把共享模板或外部 DAG 当作独占目标。无可用发布流程时保持待发布 |

计划状态为 `DRAFT → PENDING_APPROVAL → PUBLISHING → ACTIVE → PAUSING → PAUSED → RETIRED`。发布失败记录原因并保留上一个有效版本。用 `desiredRevision` 和 `observedRevision` 区分期望和实际；确认时核对 DAG、时区、下一次计划时刻和任务图。请求暂停时先冻结该计划的新触发，待上游确认才显示已暂停。恢复指定下一个 UTC 生效点，默认不补历史。停用和取消在途运行是两个操作。

**发布接口提案**　Workspace 生成版本化清单，通过企业现有发布渠道交给调度团队。清单不含 Python、凭证和原始 SQL。以下是格式样例，标识仅用于联调。

```json
{
  "contract": "uqp.schedule.v1",
  "bindingId": "b17",
  "jobId": "j42",
  "version": 12,
  "revision": 3,
  "desired": "ACTIVE",
  "cron": "0 8 * * *",
  "timezone": "Asia/Shanghai",
  "effectiveFrom": "2026-12-13T00:00:00Z",
  "catchup": false,
  "tasks": [
    {"id": "load", "type": "SPARK_BATCH", "dependsOn": [], "profile": "standard"},
    {"id": "check", "type": "TRINO_SQL", "dependsOn": ["load"], "profile": "standard"}
  ]
}
```

发布前拒绝环、缺失节点、无权限引用、未知规格、非法 Cron 和时区。运行区间取调度器提供的区间，明确记录其起止时间。涉及夏令时的计划必须在预览中展示实际 UTC 时刻，重复与缺失的本地时刻由企业调度策略决定。补数先列出缺失区间和已提交分区，经批准后复用相同业务写入键。重算已提交区间要求单独的覆盖审批和新修订。

## 4　调用契约与异常处理

### 4.1　用户侧

复用 `/ws/api/v1`。下表是目标协议，只有现有查询命令和部分 HTTP 路由已经可用。保留旧运行接口的响应结构，新增异步接口支持客户端逐步迁移。CLI 的个人认证只开放给明确登记的业务操作。

| 操作 | HTTP 接口与输入 | CLI 目标命令及结果 |
| --- | --- | --- |
| 编辑与发布 | `PUT /jobs/{id}` 保存草稿；`POST /jobs/{id}/releases` 提交 version、bindingId、revision 和审批引用 | 网页先行，返回发布状态及差异。编辑时校验预期版本，过期返回 409 |
| 查看作业 | `GET /jobs/{id}`、`GET /jobs/{id}/runs` 按授权分页 | `bd-cli job get j42`，只展示可见版本及动作 |
| 触发已发布版本 | `POST /jobs/{id}/runs` 使用 Idempotency-Key 和批准的 version、参数。禁止由用户选择调度通道 | `bd-cli job run j42 --version 12`，受授权的人工调用返回 202、runId 和状态链接 |
| 获取进度及日志 | `GET /runs/{id}`、`GET /runs/{id}/airflow-logs`，日志指定 taskId、attempt 和分页游标 | `bd-cli job status r91`、`bd-cli job logs r91`，保留现有 `bd-cli run` 执行查询 |
| 停止与恢复 | `POST /runs/{id}/cancel` 提交原因，`PUT /jobs/{id}/schedule` 提交 revision、desired | `bd-cli job cancel r91` 返回取消请求状态，作业启停由有权限的人显式操作 |
| 重试、补数 | `POST /runs/{id}/retries` 限失败节点及依赖；`POST /jobs/{id}/backfills` 提交区间、审批、预览摘要 | 返回批次和运行链接。操作均记录发起者及原因 |

同键同内容返回原结果，同键不同内容返回 409。资源占满时按策略排队并设等待上限，超出受理容量返回 429 和重试提示。身份、策略、调度或计算绑定缺失返回明确错误，禁止切换到直连执行。旧 UI 和 API 的兼容期内，受管作业必须统一调用同一个调度入口。

### 4.2　Workspace 与 Airflow

使用现有 Workspace 进程中的调度适配层，按 [Airflow REST 参考](https://airflow.apache.org/docs/apache-airflow/2.10.5/stable-rest-api-ref.html) 对照仓库基线 v1。企业实例实际版本、认证、返回字段和可用操作先做只读验证。对外封装发布、触发、查询、日志和取消能力清单，不支持的控制操作应明确禁用。

**当前手动作业**　Workspace 只发送服务端解析并预检过的任务和元数据。`account` 表示发起人，仅用于审计。`dag_run_id` 取 `uqp_` 加 Workspace 运行 ID，提交回执和状态查询必须返回同一个运行 ID，若返回 `dag_id` 也必须匹配。回执异常时记录失败，不自动重发，先按原 ID 核实上游是否已接受。当前 `conf.tasks` 包含 SQL，需限制 Airflow 元数据与原生 UI 访问。

**已发布版本手动发起的目标协议**　操作授权通过后在同一数据库事务保存运行和待提交记录，生成稳定的 `dagRunId`。提交器读取允许的目标状态，确认未暂停、仍有效后再发起一次 `POST /api/v1/dags/{dagId}/dagRuns`。请求只含引用。

```json
{
  "dag_run_id": "uqp_r91",
  "conf": {
    "contract": "uqp.run.v1",
    "bindingId": "b17",
    "jobId": "j42",
    "version": 12,
    "runId": "r91",
    "traceId": "trace91"
  }
}
```

**定时发起**　Airflow 按已发布版本及生效区间产生运行。Workspace 根据已有的调度状态、DAG、运行 ID、任务和尝试次数同步台账。相同运行只登记一次，不再向 Airflow 重复提交。调度器不可用时保留待核对状态，Workspace 不自行计时补发。

**运行状态同步**　优先复用现有状态接口。已有事件渠道时，验证来源和运行归属，按事件 ID 去重，旧尝试的迟到事件不能覆盖新状态。运行不依赖 Workspace 在线返回权限或派发执行凭据。缺少可核实的关联时，只提供已核实的观察能力。

### 4.3　计算与计量

- **Trino SQL** 通过现有 Gateway 走服务身份、真实数据源标识、catalog 和 schema。表读写预检在提交调度器前完成。保留网关原有控制，检查第一页及所有后续结果中的错误。记录 queryId，超时后用原 ID 查状态或取消。
- **原生 Spark** 复用企业 DAG 已有的提交和回收机制。上游接受已提交的任务引用、执行规格、业务写入键和追踪 ID，返回可稳定查询与取消的 submitId，启动后补充 applicationId、Driver 标识和最终资源释放证据。不假定使用某个 Operator。长任务由调度侧持续观察，不向 Workspace 回调 Spark Connect 代执行。
- **资源映射** Console 的租户和池白名单控制可选规格。受控绑定把规格映射到企业已有计算域、[Kubernetes 运行身份](https://spark.apache.org/docs/latest/running-on-kubernetes.html)、镜像、Driver 和 Executor 请求量、伸缩上限及存储权限。按普通、关键、补数等工作负载分配共享 Pool。租户在执行前按批准的并发、资源和时长上限原子占额，关键作业保留可用容量。未映射、超限或额度服务不可用时禁止启动写任务。
- **防止重复计费** 每次真实尝试生成稳定计量 ID，原事件重发沿用该 ID。记录 tenant、project、jobId、version、runId、taskId、attempt、triggeredBy、runAs、pool、submitId、applicationId/queryId。Trino 沿用原完成事件。Spark 占用毫秒、CPU 时间、内存时间和排队时间分列。对齐 [MeterEvent](../../uqp-platform/uqp-usage-meter/src/main/java/io/uqp/meter/MeterEvent.java) 后由一种可信来源进入在线计量，其余只做对账。Spark Connect 的 Stage Listener 不代表原生批处理全量覆盖。

## 5　如何保证可恢复

### 运行台账的最小增量

复用已有 PostgreSQL，所有变更通过新增 Flyway 脚本交付，保留旧查询及历史数据。下列结构均为提案。新旧版本共存时保留原 `ws_job_run` 结果展示，新增字段初期允许为空。

| 数据对象 | 关键列与约束 |
| --- | --- |
| `ws_job_release` | tenant、project_id、job_id、version 组成不可变版本键。保存任务与参数摘要、查询版本、执行账号、审批记录、资源规格及写入目标 |
| `ws_schedule_binding` | binding_id、tenant、job_id、mode、dag_id、desired_revision、observed_revision、effective_from、enabled、schedule_owner。每个作业最多一个生效的调度所有者，MANAGED 的独占 DAG 不可跨作业复用 |
| 扩展 `ws_job_run` | 增加 version、binding_id、scheduler_id、dag_id、dag_run_id、scheduled_at_utc、request_key、request_hash、next_check_at、租约版本。外部运行键为 scheduler_id + dag_id + dag_run_id，按非空列建唯一索引 |
| `ws_task_attempt` | run_id、task_id、attempt 唯一。存 submit_id、application_id、query_id、lease_id、write_key、last_sequence、提交结果与释放时间 |
| `ws_scheduler_event` | source、event_id 唯一。持久化待发命令和已收回执的方向、摘要、重试时刻、消费状态。禁止落入令牌和裸日志 |

周期运行按 `(tenant, job_id, scheduled_at_utc)` 去重，手工运行按 `(tenant, job_id, actor, request_key)` 去重。业务写入键由租户、目标、分区或数据区间、业务节点和批准的重算修订构成，跨技术重试保持不变。输出端使用事务、原子替换或幂等提交记录。无法确认提交状态的写操作只允许人工核对。现有作业与运行表有级联删除关系，接入前对已发布作业改用归档，保留运行证据和审批链。

### 状态机与故障处理

```text
PENDING → SUBMITTING → QUEUED → RUNNING → SUCCEEDED / FAILED
                └─结果不明─→ RECONCILING ─核实后恢复实际状态
QUEUED / RUNNING → CANCEL_REQUESTED → CANCELLED 或实际终态
```

Workspace 多副本按 `next_check_at` 分批领取短租约，事务内锁定同一记录，外部 HTTP 请求在事务外执行。完成时按版本条件更新。使用退避与随机抖动，回调优先，轮询补偿，避免每个浏览器都轮询 Airflow。实例重启后继续处理过期租约。区分以下情况。

| 情况 | 处理 |
| --- | --- |
| 预检时 DAG 已暂停、已失效或状态未知 | 拒绝新触发，保持上游原状态。检查与 POST 间若发生暂停，核实已受理的运行，维护窗口可提前冻结新提交 |
| POST 超时或返回冲突 | 按原 dagRunId 查询并核对绑定。同一请求复用已有运行，内容冲突告警。只有能证明未接受时才允许按原键重试 |
| 等待超过 90 秒、网络中断、回调丢失 | 保留非终态，显示最后同步时间。业务超时独立计时，到期发起取消，不把 HTTP 等待超时当作任务失败 |
| 节点失败 | 每个业务节点对应独立任务及尝试。由 Airflow 负责节点重试，Workspace 负责核对。只重试明确可重试且幂等的节点，禁止整组重复写入 |
| 显式取消或业务超时 | 先阻止下一节点和后续重试，调用现有计算平台的取消能力，确认实际 query/driver 终止、写入状态和资源释放。仅修改 DAG Run 状态不足以证明停止 |
| 取消与成功先后到达 | 已提交的成功保留真实结果，记录取消未赶上。无法确定提交结果时进入核对，禁止直接补跑。费用结清以真实释放记录为准 |

## 6　上线、观测与回退

**现场首项核验**　请调度团队用一条脱敏的生产历史运行填写下列证据。仅需 ID、状态和时间，不收密钥、Cookie 或业务 SQL。先用只读数据对齐，后续试跑只在获准的验证环境进行。

| 对接方 | 核验内容 | 不具备时的行为 |
| --- | --- | --- |
| 调度平台 | API 版本及认证、DAG 归属、运行 ID、任务、尝试次数、计划区间、发布确认和日志权限 | 仅展示已确认的只读信息，不创建或覆盖生产 DAG |
| 算力平台 | submitId 到 Spark applicationId 的对应关系、实际账号、规格、停止方法、资源释放回执 | 禁用提交或取消等未核实的操作，保留原生产入口 |
| 数据平台 | Console 配额、提交前的表授权、现有执行环境和存储限制、写入幂等键、完成事件及计量口径 | 不开放未核实的写入或自动重试，不计入正式成本报表 |

**灰度**　先观测既有运行，再验证单个按需作业，再切一个周期计划。原计划最后有效时刻为 T，旧调度只覆盖到 T，新计划从其后第一个时刻开始。转交前核实旧计划已停，新版本已发布并确认下一时刻。原 DAG Run 继续按原绑定追踪，不能随新配置改写。至少等两个实际调度时刻，核对运行、写入和费用。验证同一版本的定时运行和技术重试无需个人登录或企业表授权回调，修改目标表后须重新预检。

**监控**　按工作负载观察触发延迟、排队时长、最老未核实运行、计划版本差异、重复写入、取消未释放和计量差异。任务 ID 用于追踪与审计，避免成为高基数指标标签。按当前 Gateway 与 Airflow 的实际高峰回放，记录并发任务、单次 API 时延与可用配额，再定速率和租约参数。出现跨项目可见、重复提交、重复写入或旧新计划重叠，立即冻结该绑定的新任务。

**回退**　暂停目标绑定，导出已受理区间及在途运行，按最近确认的提交区间恢复旧计划。保留运行台账、审批和授权收紧。不能确认的区间先对账，再按审批单独补数。一次只回退受影响的作业，不用全局暂停共享 DAG 代替业务回退。
