# 数据分析表级读写权限

适用于 Workspace、bd-cli、智能体、Trino 分析网关和 Workspace 直连 Spark Connect。企业权限中心维护账号角色与表授权，Console 管理租户、资源和 Trino 目录映射。本期只校验表的 READ、WRITE，不增加行级、列级授权或动态脱敏。

本文说明现行表授权和部署行为。业务角色、管理职责、作业授权如何组合，以及尚未实施的限制，见[租户角色与数据权限规格](architecture/workspace-permissions.md)。

## 分析师和只读成员如何使用

小王把“每日订单”保存到 Workspace，授权小李查看。小李可以在网页点 **只读运行**，也能让智能体用自己的 bd-cli 凭据运行。两处都检查小李对订单表的读权限。小李无权时，应向现有企业权限中心申请该表的 READ。给小李增加项目成员、编辑者、作业 RUN 或管理员资格都不能代替表授权。

| 操作 | 需要检查的表权限 |
| --- | --- |
| 查询订单表，预览数据，查看表统计值 | 对订单表有 READ |
| 订单表关联门店表 | 两张表都有 READ |
| 把订单表汇总写入日报表 | 订单表 READ 和日报表 WRITE。只读执行直接拒绝写语句 |
| 同一张表既作为数据源又作为写入目标 | 分别核对 READ 和 WRITE |
| 查看查询结果、下载 CSV、TSV、JSON | 当前账号是原执行者，当前授权仍有效，目录映射仍一致 |
| 管理员取消别人的查询 | 保留运维能力，响应只含执行状态，不返回数据 |

共享仪表板、笔记本和问数空间时，仅共享获准查看的定义。打开时不会加载其他人的结果。请用 **刷新**、**运行** 或重新提问获取本人获准的数据。刷新一个组件或单元只返回该次结果。关联的已保存查询还会独立检查查看权。告警历史保留检查记录，Webhook 不发送观测值。特征画像与接入探测的数值仅在本次请求返回。旧快照仍在存储中，不通过这些接口回放。

资产权限和数据权限分别判断。既有通用分析资产在没有显式授权名单时沿用租户内可查看定义的规则，清空名单会恢复这一默认行为。服务端从资产表读取实际所有者。已保存查询和作业继续使用各自的授权规则，详见[跨端分析](workspace-cli.md)及[作业手册](workspace-job-access.md)。

## ETL 的表权限检查止于提交调度器

| 场景 | Workspace 检查什么 |
| --- | --- |
| 开发试跑、从工作台手动提交或重跑未发布作业 | 按当前用户检查作业 RUN、引用查询、所有节点的源表 READ 和目标表 WRITE。保存草稿不访问数据 |
| 首次发布周期任务，或更换 SQL、来源、目标、执行身份、能改变读写范围的参数 | 提交新版本前再检查，固定已核准的内容和运行配置 |
| Airflow 受理后排队、定时触发、节点执行、技术重试 | 同一版本不再回查个人或执行账号的企业表权限，不依赖个人登录状态。仅允许使用已提交的内容和约定的日期、分区参数 |
| 人工触发或补跑已发布版本 | 入口检查操作者的作业动作权限和参数范围。更换任务内容要走新版本提交 |
| 查看运行记录、日志或交互查询结果 | 继续按当前访问人的权限判断。能提交作业不代表能查看日志或读取产出表 |

**当前实现**　手动提交前，Workspace 逐节点预检，不创建计算会话。授权被拒或无法确认时，记录 `JOB_AUTHZ_DENIED`，不新建运行、不调用 Airflow。通过后，默认只交付服务端已解析的任务及作业、运行和审计信息，不携带个人 Cookie、Bearer 或回调地址。Airflow 回执和状态须对应本次运行，异常时先核实，禁止盲目重提。周期版本发布及补跑是[生产接入设计](architecture/airflow-integration.md)中的目标能力。

**撤权和停跑**　个人撤权影响下一次新提交及本人访问，已受理的版本不会因此自动停跑。需要紧急停跑时，暂停对应计划并单独取消在途运行，核对写入结果。计算平台自身的身份认证、存储限制和资源保护继续生效。

**本地演示**　仅 `k8s-local` 的 `uqp_workspace_runner` 显式配置 `UQP_AIRFLOW_DEMO_CALLBACK_URL`，使用个人凭据回调交互接口，仍执行该接口的权限检查。生产环境不配置此变量。未启用调度器的直连查询同样保留原有检查。

## 工程实现

1. [公共授权模块](../uqp-platform/uqp-authorization/src/main/java/io/uqp/authorization/TableAuthorizer.java) 使用企业已有的 `GET /accounts/{account}/data-roles` 和 `POST /table-grants`。企业协议以全局账号为主体，表用三个独立字段 `permissionName`、`schema`、`table` 精确匹配。租户范围由调用入口判定。同源的两个目录必须对应相同企业权限标识。
2. 只接受请求中的表。缺少某张表、操作没有匹配角色、同一表返回冲突授权时拒绝。无法取得有效依据时返回 `AUTHZ_UNAVAILABLE`。正常的无表常量查询无需取得表授权。角色和表授权分别在每个进程缓存 60 秒，超时重新读取，不使用过期授权或资源组历史身份兜底。不同副本短期内可能处在不同的缓存周期。企业侧策略生效后应等缓存过期再验收撤权。
3. [Gateway](../uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/api/UqpProxyInterceptor.java) 负责 Trino 解析、租户隔离、数据源与目录归属、资源组和表检查。`SHOW STATS` 也检查来源表。目录浏览、表结构探测沿用原有规则，能看到名称不代表能读数据。bd-cli、JDBC 和智能体继续使用原提交协议，`--agent` 强制只读。
4. [Workspace](../uqp-platform/uqp-workspace/src/main/java/io/uqp/workspace/gateway/TrinoStatementBridge.java) 提交前、读取执行结果和导出时，用当前凭据调用 `POST /uqp/v1/authorize`，内容为 `{"sql":"..."}`。数据源、目录、schema 及只读请求头与执行一致。该接口不提交 SQL、不占用执行槽。响应须包含允许决定、账号、租户和 64 位十六进制摘要。真实提交携带 `X-Uqp-Expected-Fingerprint`，网关重新判断并核对摘要。摘要仅用于比较，不能充当凭据。
5. Redis 结果键包含账号、租户、精确 SQL、目标、预览行数、只读标志和摘要。跨副本读取从 PostgreSQL 取原执行的 SQL，检查当前凭据和原摘要。原始记录丢失、旧会话没有摘要或目录映射变化时拒绝旧结果。已保存查询的只读运行跳过结果缓存的读取和写入。`query.resultCacheTtlSec: 0` 可关闭 Workspace 的 Redis 结果缓存，不关闭企业角色缓存。
6. [Spark Connect](../uqp-platform/uqp-workspace/src/main/java/io/uqp/workspace/domain/engineering/SparkTableAccess.java) 在创建执行会话之前解析单条 SQL，区分源表与目标表。支持常规 SELECT、非递归 WITH、JOIN、子查询、INSERT INTO、INSERT OVERWRITE 和受支持的建表语法。无法完整识别的方言、动态表、文件路径、表函数和会话控制会拒绝。原 SQL 交给 Spark 执行，服务端设置当前目录 `spark_catalog` 和经校验的 schema。Spark 的表决策使用 `SPARK_AUTHZ` 审计事件。

## 部署和验收

Workspace Helm 的示例值如下。把示例地址换成企业现有地址，把权限标识换成 Console 中同一数据的 Trino 目录所用值。使用 Workspace 可访问该地址的网络和证书配置。

```yaml
authz:
  url: "https://authz.example.internal"
sparkConnect:
  url: "sc://spark-connect.example.internal:15002"
  catalogPermissions: "spark_catalog=warehouse,sales=orders"
query:
  resultCacheTtlSec: 60
```

`UQP_AUTHZ_URL` 对应上面的 `authz.url`。Spark 交互查询和 ETL 提交前的业务表预检依赖授权服务。`UQP_SPARK_CATALOG_PERMISSIONS` 是完整目录名单，默认值为 `spark_catalog=spark,spark=spark`。显式配置会替换默认值。目录名大小写归一，企业权限标识保持原样。单段表名按当前 schema 解析，两段为 `schema.table`，三段为 `catalog.schema.table`。遇到与已登记目录重名的 schema 时请写全三段。上线前核对 Spark 的实际可见目录，禁止通过未登记的别名指向另一数据源。

**升级顺序**

1. 使用同一版本的源码构建两端。先升级所有共享及专用 Gateway。插件目录必须包含 `uqp-authorization-1.0.0-SNAPSHOT.jar`。验证现有网关路由能把 `POST /uqp/v1/authorize` 交给插件。旧版 Workspace 和 CLI 可以继续使用原提交接口。
2. 用有权账号和无权账号对同一张测试表分别预检，检查账号和租户与 Console 的解析一致。旧网关缺少新接口会让新版 Workspace 拒绝查询。待全部入口通过后再升级 Workspace 及配套前端。无新增数据库迁移。
3. 在共享看板先用有权账号刷新，再用无权账号打开。后者看不到前者的明细，刷新也不应返回表中数据。已授权账号可以重新运行。用两台 Workspace 副本分别轮询和下载同一条执行记录，在撤销表权限、等待权限缓存失效后重复操作，均应拒绝。复查 Trino 与 Spark 的同源表、跨表关联、源读目标写及无授权失败用例。
4. **回退** 先回退 Workspace 与其前端，再回退各 Gateway 及匹配的依赖。旧版本会恢复旧结果展示逻辑，回退期间应限制受影响共享资产及历史导出访问。已经显示、下载到设备或保存到本地的内容无法远程收回。此变更不会终止已提交到引擎的任务。

**边界** 本次覆盖走上述入口的业务表 SQL。企业 Airflow 直接提交的原生 Kubernetes Spark、Jupyter 任意代码、直接文件访问和引擎内部视图展开由相应执行环境控制。它们不能凭 Workspace 的测试推定已完成生产校验。共享计算架构、调度委托和集群部署不变。
