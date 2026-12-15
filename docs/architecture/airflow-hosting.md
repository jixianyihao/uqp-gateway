# Airflow 3.4.1 作业托管与验收

UQP 使用共享的 [Apache Airflow 3.4.1](https://airflow.apache.org/docs/apache-airflow/3.4.1/release_notes.html)。同一租户可有多个执行主体，部门之间通过租户、服务主体、作业授权和计算配额划分范围。无需为每个部门启动一套 Airflow。

| 环节 | 责任方 | 约束 |
| --- | --- | --- |
| 编辑、试跑、提审 | Workspace、bd-cli 或智能体经同一 Workspace 接口 | 提交时按个人身份校验所有来源表 READ 和目标表 WRITE，冻结任务、时区、Cron、超时、重试和服务主体。审批摘要和 SQL 正文各自受权限控制 |
| 发布 | Workspace 受控快照，或企业 Git 受保护分支 | 每套 Workspace 选择一条路径。草稿、自审和未核实的版本不能直接上线 |
| 托管、排队和执行 | Airflow | 负责 DAG 解析、触发时刻、依赖、重试与超时。已发布任务属于租户，使用服务身份执行。调度、重试和手动运行无需发布人的登录态或个人表授权 |
| 人工操作与追溯 | Workspace | 手动触发需要作业 RUN。查看运行须有作业可见性，查看托管日志还需要 LOG。读取日志前后复查权限，回到原始审批核对 DAG 和运行标识 |
| 计算与数据防护 | Trino 网关或企业 Kubernetes 原生 Spark | 执行主体、租户、有效凭据和计算资源边界仍生效。身份失效时拒绝执行。无行级授权 |

## 发布路径

**企业 Git** 按[仓库、目录、审核人与 DAG Bundle 配置](../deploy.md#git-airflow3)生成 Python 文件。合并后由 Airflow 加载。手动运行绑定已核实的 bundle 版本。企业负责 Git 审核接口、受保护分支、执行 DAG 和原生 Spark。周期事件、质量观察和局部重跑见[现场适配接口](../../integrations/airflow/README.md)。

**共享托管** 由 [Airflow 侧同步器](../../uqp-platform/deploy/k8s-local/airflow3/sync_releases.py)每 10 秒经 HTTPS 请求 `POST /ws/api/v1/internal/etl/hosted/releases`。机器令牌仅允许读取对应租户和执行主体。Workspace 核对已执行的审批、内容摘要、作业定义和当前有效的服务主体。同步器把核准任务写入内存卷，按版本生成 Python DAG，文件只包含调度参数、依赖和绑定标识。一个版本一个 DAG，版本变化不会把旧运行记成新版本。

- 有效排期要求 `enabled=true` 且 Cron 非空。定时 DAG 由 Airflow 的 timetable 驱动，按时区和区间结束时间计算业务日。默认关闭历史追赶，同一版本最多同时运行一轮。
- 手动运行使用共享 DAG `uqp_workspace_runner`，只传标识和可选业务日期。任务内容从受控快照读取。修改调用参数无法替换 SQL。刚发布时需等待同步器载入。
- 成功同步后删除已失效的自有 DAG 文件。运行前重新核实快照，超过 90 秒没有成功同步时拒绝执行。停用或撤销有同步延迟。紧急止损还应在 Airflow 暂停相应 DAG 并撤销执行令牌。
- 本地定时节点只有明确只读时才按审批次数重试。写入或属性不明的节点、手动执行节点禁止自动重试。结果不明时先按原运行和查询 ID 核对，另建运行仍可能重复写入。
- Workspace 约每 20 秒只读同步状态，只接收来源为 timetable 且参数为空的定时运行。每个有效版本每次检查最近最多 200 条记录。已发现的运行单独跟踪到终态。长时间断联或下线前尚未发现的记录需在 Airflow 核对。多个副本按租户、作业、DAG、运行 ID 去重。对账过程不能发起 DAG。
- 复用 `ws_approval` 和 `ws_job_run`，本次没有新增 UQP 表或迁移。Airflow 元数据库由 Airflow 自行维护。

## 本机 Docker Desktop

本机用一个受控的 Trino 执行器验证完整链路。执行器只支持核准的 Trino SQL，支持有向无环图和业务日期。Spark、质量回调、采集执行需接企业通道。对外配置见[生产 Helm 说明](../../uqp-platform/deploy/k8s-workspace-production/chart/README.md)。

1. 在 Console 创建具有目标表权限的 ETL 服务账号，在 Workspace 绑定同租户的服务主体。核对租户、服务主体的内部 ID 和 OAuth 客户端 ID。平台登录 Cookie 或个人令牌不能用作执行凭据。
2. 在已有 `docker-desktop/uqp` 环境准备两个不同的 Secret。首次部署可先完成[本机环境初始化](../development.md#31-构建部署与访问入口)再补凭据并滚动更新。镜像为 Linux x86_64、Python 3.12。构建依赖由摘要锁定，离线构建可设置 `UQP_AIRFLOW_WHEEL_DIR` 指向包含两份锁定 wheel 的目录。

   | Secret | 内容与用途 |
   | --- | --- |
   | `uqp-airflow3-hosted` | 在 `uqp-platform/deploy/k8s-local/scripts` 执行 `python3 init-hosted-airflow.py --tenant "$TENANT" --client-id "$CLIENT_ID"`。仅首次创建。同步器读取原始 `token`，Workspace 读取 `credentials` 中的摘要和范围 |
   | `uqp-airflow3-local-runner` | 由本地凭据管理员或密钥管理系统注入四个键 `tenant`、`principal-id`、`client-id`、`token`。最后一项是 Console 为该服务账号签发的 ETL 令牌。必须在到期前替换，执行器每次查询重新读取挂载。禁止将原文写入 Git、命令行参数或日志 |

3. 按[构建部署步骤](../development.md#31-构建部署与访问入口)执行。补装或轮换摘要后滚动重启 Workspace。执行器令牌更新依赖 Kubernetes Secret 卷传播。仅服务就绪不能证明已绑定执行器。缺少绑定时仍可使用问数功能。
4. 在本机转发 Airflow 服务查看实际 DAG 与运行历史。

```bash
kubectl --context docker-desktop -n uqp port-forward svc/uqp-airflow3 28082:8080
```

本机的 `uqp-airflow3` 用单副本 LocalExecutor 和独立 PostgreSQL，元数据与日志位于 `uqp-airflow3-data`。旧环境的元数据库保留，客户端没有旧 API 回退。升级前先核对原有排期并停用重复来源。生产需独立设计可用性、凭据轮换和执行器资源配额。

## 验收与定位

1. 查看 `/api/v2/monitor/health` 的 metadatabase、scheduler、dag_processor、triggerer，确认四项为 healthy、导入错误为 0。再查 Workspace 的 `/ws/api/v1/airflow/status`，核对 API 登录和共享 DAG 可读。
2. 用合成租户提交一条两节点只读作业。设置五段 Cron、时区、业务日期和执行主体。检查自审拒绝，再由独立审批人审核。等待 Airflow 自动创建 `scheduled__` 运行，验证 `run_type=scheduled`、`triggered_by=timetable`、空参数、依赖次序与两条真实查询编号。验收后暂停测试 DAG。
3. 从 Workspace 发起一次手动运行，核对 Airflow 记录只有运行和审批标识、租户、服务主体及可选日期。检查运行回流一次、日志与原始查询一致、无 LOG 成员无法读取。两种入口都不能恢复已暂停的定时 DAG。
4. Airflow 本身健康但 Workspace 认证失败时，检查 API 日志中的 `Unsupported upgrade request` 和 `/auth/token` 400。明文 HTTP 下 JDK 可能发起 h2c 升级，Uvicorn 在认证前拒绝该请求。两个 Airflow 客户端显式使用 HTTP/1.1。认证成功返回 200 或 201。拒绝重复提交结果不明的运行。
5. 若调度器正常但查不到某个排期，按租户服务身份、审批摘要、执行器绑定、快照时效、DAG 导入和暂停状态顺序检查。API 与事件格式参见 [Airflow 3.4.1 REST API](https://airflow.apache.org/docs/apache-airflow/3.4.1/stable-rest-api-ref.html)。
