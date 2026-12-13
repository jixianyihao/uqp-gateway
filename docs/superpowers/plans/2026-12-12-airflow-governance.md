# 企业 Airflow 作业治理 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 先让共享 DAG 的暂停决定得到尊重，再按真实企业作业验证生产接入。

**Architecture:** 沿用同一套企业 Airflow 和原生 K8s Spark。以现有 Workspace 管理单个作业，Console 授权和审批，Airflow 持有调度时钟。架构、字段、状态机、事件与回退规则详见[生产接入设计](../../architecture/airflow-integration.md)。

**Tech Stack:** Java 25、Maven、Javalin、JUnit 5、JDK HttpServer、PostgreSQL、Airflow REST v1（仓库基线）、Kubernetes。

## Global Constraints

- 按 3,000 名注册用户规划，使用实际高峰并发和运行时长测容量。共享实例，按作业授权。新增部门无需部署独立服务。
- 一次交付一个可验证行为。涉及权限、计划所有权或接口变更时在原对话说明，发布前记录测试证据与回退点。不要在已有改动上整体暂存或直接推送。
- 首项只改变 Workspace 对共享 DAG 的管理与提交行为。保留人工暂停决定，保护在途任务，不接触线上 DAG。表权限只在提交前检查，Airflow 受理后不增设按节点或按周期重新授权的步骤。

---

## 施工范围

下列路径以 `uqp-platform/uqp-workspace/` 为根。第一项无需数据库迁移。

| 文件 | 变更职责 |
| --- | --- |
| `src/main/java/io/uqp/workspace/domain/engineering/EngineeringRoutes.java` | 传递真实登录身份，严格解析布尔值，不给空请求默认暂停行为 |
| `src/main/java/io/uqp/workspace/domain/engineering/EngineeringService.java` | 区分平台管理员与租户内角色，限制共享 DAG 管理目标，禁止通过 SYNC_LOCAL 跳过已配置的调度器 |
| `src/main/java/io/uqp/workspace/domain/engineering/AirflowClient.java` | 只查询配置的 DAG，读取状态后再触发，保留显式管理调用 |
| `src/test/java/io/uqp/workspace/AirflowGovernanceTest.java` | 用回环地址的 Console、Airflow 和真实 Workspace HTTP 路由验证拒绝、授权、撤权和上游请求序列 |
| `src/test/java/io/uqp/workspace/ProductionHardeningAndBackendsTest.java` | 为已有 REST 成功路径提供单个 DAG 的详情响应 |

### Task 1　作业运行不能改变共享 DAG 的启停状态

**2026-12-12 验证记录**　已改工作区源码，未提交、未部署。先用原代码运行 4 项治理测试，4 项均失败。修改后，这 4 项和原有 6 项后端测试通过。随后补测上游未确认暂停的情况，再用隔离的 JDK 25、PostgreSQL 15 和 Redis 7 运行 `uqp-workspace -am test`，Workspace 24 项与 Redis 公共组件 5 项全部通过，零跳过。包含 5 项 [Airflow 治理用例](../../../uqp-platform/uqp-workspace/src/test/java/io/uqp/workspace/AirflowGovernanceTest.java)。Airflow 和 Console 使用本机 HTTP 模拟服务。3,000 名用户的样本只测试已保存查询列表，不代表调度吞吐量。

**上线前检查**　Workspace 使用的 Airflow 身份须能读取 `GET /api/v1/dags/{defaultDagId}`，返回匹配的 `dag_id`、布尔值 `is_active` 和 `is_paused`。显式启停时还需上游确认。管理日志记录账号、DAG、期望状态和确认结果。当前预检和提交是两次 HTTP 调用，期间管理员仍可能暂停。生产维护时先冻结新提交，确认在途任务后再停，恢复前核对排队运行。回执不匹配时按原运行 ID 核对调度器，避免重复写入。

**接口约定**　保留 `GET /ws/api/v1/airflow/status` 的健康摘要。管理列表与暂停接口读取 `AuthenticatedUser.identity().platformAdmin()`，拒绝未授权操作。GET 只取已配置的 DAG。POST 暂停必须提供 `{"paused":true}` 或 `{"paused":false}`。请求路径的 ID 必须与配置完全相同。运行入口保持原 EDITOR 检查。客户端触发前读取单个 DAG 的身份及布尔状态，无法确认时停止提交。暂停不取消已经受理的运行。

- [x] **1. 编写红灯用例**。旧版本接受普通成员的列表和控制请求，提交前自动 PATCH。使用本机模拟服务捕获真实 HTTP 请求，按下表验证。记录顺序可区分读取状态、修改状态和新建运行。

| 使用场景 | 预期 | 上游边界 |
| --- | --- | --- |
| 无会话、普通成员、租户管理员，或管理员被撤权后重用 Cookie | 未登录 401，其余 403 | 不调用 DAG 管理接口 |
| 平台管理员指定其他 DAG、缺少 paused、传字符串 | 目标不可管理或参数错误 | 不发 PATCH |
| 平台管理员显式暂停及恢复配置中的 DAG | 响应与期望状态一致 | 每次只发一次 PATCH，正文只含 is_paused |
| 暂停、已停用、详情不完整、ID 不符或上游不可用 | 客户端拒绝提交 | 只有 GET，不发 PATCH 或 POST |
| 上游允许执行 | 正常返回 dagRunId | 先 GET 再 POST 一次，无 PATCH |
| 已配置 Airflow，调用者请求 SYNC_LOCAL | 拒绝用户指定直连通道 | 不进入 Spark Connect 或 Trino 直连分支 |

- [x] **2. 跑专项测试**。在仓库根目录执行，旧代码应因状态码和请求序列不符失败。

```powershell
mvn -o -B -ntp -f uqp-platform/pom.xml -pl uqp-workspace -am "-Dtest=AirflowGovernanceTest" "-Dsurefire.failIfNoSpecifiedTests=false" test
```

- [x] **3. 按管理与触发两个入口实施同一条规则**。先在服务端判别身份，暂停接口只接收严格布尔值，所有管理请求限定配置目标。触发路径做到零次 PATCH，读取失败时不降级。生产实例上游需具备读取配置中单个 DAG 的权限。现有用户作业接口在上游拒绝时保留失败记录，调用方检查运行状态及错误字段。

```text
操作                         允许条件                              唯一写入
显式启停                     平台管理员 + 匹配配置 + 布尔值         PATCH is_paused
提交                         已授权作业 + 活跃且未暂停               POST dagRuns
读取或无法确认               不会改变 Airflow 状态                   无
```

- [x] **4. 运行回归**。预期两个测试类通过，原有任务日志和状态读取保持可用。再运行整个工作台测试集，区分条件跳过与实际通过。

```powershell
mvn -o -B -ntp -f uqp-platform/pom.xml -pl uqp-workspace -am "-Dtest=AirflowGovernanceTest,ProductionHardeningAndBackendsTest" "-Dsurefire.failIfNoSpecifiedTests=false" test
mvn -o -B -ntp -f uqp-platform/pom.xml -pl uqp-workspace -am test
```

- [ ] **5. 独立评审与提交**。核对差异仅包含本项。建议标题为 `fix(workspace): 保护共享 Airflow DAG 的人工暂停状态`。发布时先用只读调用核对目标和返回字段，再灰度一个 Workspace 实例。发生兼容问题时先冻结新提交、保留上游暂停和既有运行，确认旧版本不会自动解暂停后再恢复入口。禁止用恢复普通用户全局控制权的方式回退。

### Task 2　作业、运行记录和日志权限

**2026-12-12 验证记录**　工作区已实现，[操作、升级及回退手册](../../workspace-job-access.md) 说明 V4 迁移的可见范围变化。未提交或部署。审批、委托执行、跨端作业命令与企业 DAG 现场核验按后续条目推进。

- [x] 先复现同租户未授权读取、移除项目成员后仍然可见和先取数量再过滤的问题。旧读取逻辑的三组权限测试均失败。
- [x] 通过 JobAccess 和 EngineeringStore 在数据库分页前过滤作业、运行与计算概览。保留 QUERY 专用授权规则，引用查询被撤权时同时隐藏任务中的 SQL 副本。
- [x] 运行与日志分别授权，缓存和实时日志核对上游绑定并脱敏。支持作业授权、项目成员维护和页面保存冲突检测。
- [x] 使用临时 PostgreSQL 15 和 Redis 7 验证 V3 升级、授权、撤回、权限组合和版本冲突。Workspace 39 项、Redis 5 项通过，未跳过。前端 118 项通过，类型检查和构建通过。以本地模拟接口验证浏览器的查看者、所有者、项目管理员、拒绝日志和允许日志五个场景。
- [ ] 发布前核对旧授权、企业角色与现有作业归属。停止旧副本提供相关接口再执行升级。建议提交标题为 `feat(workspace): 统一作业、运行记录与日志授权`。

## 后续独立交付的验收顺序

以下各项仍属待实施设计。每次只推进一行，保留前一行验证通过的能力。包路径沿用上表。外部平台的适配基于一条真实脱敏运行样本，避免猜测其 Operator、凭据和回调机制。

| 顺序及落点 | 最小可验收结果 | 准入证据和回退 |
| --- | --- | --- |
| 3. 企业 DAG 只读绑定。Console 的 WorkspaceInternalHandler、EngineeringStore、AirflowClient | 绑定现有作业、DAG 及任务清单，核对版本、认证、集群和映射。导入一条既有运行，不触发新任务 | 能从 jobId 追到 dagRunId、taskId、尝试号和 Spark submitId。解除绑定只停观察 |
| 4. 发布版本与执行身份。Console、Workspace 与企业 DAG 发布流程 | 版本提交前完成表授权，固定查询、读写目标和既有执行配置。发布清单只传引用 | 退出登录或撤回个人表权限后，同一版本的定时触发和重试不回查表授权。改表后重新提交必须再次检查。拒绝替换已发布任务内容，确认无个人凭据 |
| 5. 持久化运行与对账。EngineeringService、EngineeringStore、AirflowClient | 先建运行，异步提交与补偿。使用设计中的唯一键、事务和短租约。旧接口保留兼容读取 | 90 秒后仍运行，丢响应、重复事件、两副本争抢和重启不重复提交。异常时只关新提交，保留核对 |
| 6. 原生 Spark 执行、取消与计量。企业 DAG、Console 的 ProtectionHandler、Usage Meter 的 MeterEvent 和 UsageStore | 使用现有弹性提交能力。受控资源规格、占额续租、回收、写入幂等和计量对账 | 同分区重试不重复写，取消后核实 Driver/Executor 释放，真实运行与账单按尝试核对。退回原调度入口，防止双发 |
| 7. 周期计划。企业 DAG 发布流程与 Workspace 调度适配层 | 版本化发布、暂停、恢复、补数。共享模板不直接按单个部门启停 | 覆盖两个调度时刻、一个错过区间、版本切换与恢复旧计划。逐个区间核对唯一有效提交 |
| 8. 用户入口与治理。前端 JobsPage、RunsPage、governance，bd-cli 的 BdWorkspaceClient | 同身份同作业同权限，展示运行中、核对中、取消中和被拒原因。只读智能体保持只读 | 网页及 CLI 分别验证授权、撤权、跨租户、重试同键；停用单个新入口不停止调度 |
