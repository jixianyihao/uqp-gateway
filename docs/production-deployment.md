# UQP 生产部署与企业接入手册

面向发布运维、公共数据库团队、身份权限团队和首个业务租户。UQP 团队交付两个查询入口、控制台、适配器、解析器和计量器，并负责租户专属 Spark Connect 池。本文约定已有公共服务怎样接入。部署命令使用 Bash，示例中的租户名、域名、仓库和存储前缀均须替换为现场值。

## 1. 申请资源与分工

| 负责人 | 上线前交付 | 消费方 |
|---|---|---|
| K8s 平台 | 应用命名空间、租户池命名空间、可执行 NetworkPolicy 的 CNI、内部 DNS、镜像仓库、入口与证书、Secret 分发、监控采集 | UQP 应用与租户计算池 |
| 公共 Redis | 单分片高可用主从、自动切主、固定可写域名、应用账号、TLS 信任链、内存和备份策略 | 分析 Gateway、Usage Meter |
| 公共 PG | 独立 UQP 配置库或专用 schema、应用角色、发布连接、备份恢复点；另提供 Trino 实际使用的资源组库连接 | 分析 Gateway、Console；资源组库只向需要的服务授权 |
| 公共 Kafka | broker、TLS/SASL 资料、三个审计主题、保留期、环境独立的消费组及对应 ACL；启用在线补录时申请独立恢复主题 | Gateway、Adapter、Trino 写事件，在线 Meter 和历史归档各自消费 |
| 企业身份与权限团队 | SSO 校验地址和 audience、HR 组织接口、账号角色和表授权接口、联调账号、允许和拒绝样例 | 分析 Gateway、Console |
| 数据与对象存储团队 | Trino 协调器及其转发验签、完成事件 listener；MySQL、Doris、ClickHouse 地址和业务账号；Hive Metastore URI、自建 S3 endpoint、region、bucket/prefix、租户 AK/SK 或等价身份 | Trino 转发组、DB Adapter、Spark 租户池 |

基础清单包含 8 个 Deployment，分别是两个 Gateway、Console、SQL Parser、Usage Meter 和三个 Adapter 池。默认每个 2 副本，合计 16 个应用 Pod，租户的 Spark Driver 和 Executor 另计。PG 保存配置。Redis 保存在线配额和 1 天/7 天用量计数（网站 Gateway 和三个 Adapter 池不依赖 Redis），结果页及数据库游标保存在执行查询的 Adapter。启用 Helm 的归档 CronJob 后，用量从公共 Kafka 批量写入 Iceberg，明细和消费 checkpoint 都保存在公共对象存储。从同时消费 Kafka 和 S3 收据的旧作业切换时，先排空旧收据，再迁移 checkpoint。[Helm 发布](../uqp-platform/deploy/k8s-production/README.md#helm-发布) · [历史用量部署与恢复](../uqp-platform/deploy/usage-archive/README.md#查询与恢复)

## 2. 公共 Redis 选型

生产支持两种单分片接入。托管服务提供跨故障域自动切主和固定可写域名；自管 Kubernetes 可部署零 PVC 的一主二从、三个 Sentinel，由分析 Gateway 和 Meter 通过三个 Sentinel 地址发现当前主库。自管环境的凭据、容量、Kafka 回放和切换步骤见[Redis Sentinel 生产部署与恢复](redis-sentinel-production.md)。原生 Redis Cluster 的分片路由与这两种接入方式不同，评估代理分片规格时需单独验证 Lua、事务语义和切主重连。[Gateway 客户端](../trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/quota/RedisQuotaManager.java) · [Meter 客户端](../uqp-platform/uqp-usage-meter/src/main/java/io/uqp/meter/UsageMeterApp.java)

| 申请项 | 交付约定 |
|---|---|
| 地址和环境隔离 | 首选每环境独立的托管实例。若共用实例，划出独占逻辑库并核对供应商对 `SELECT` 的支持。各角色在同一环境使用相同库号，配额与计量沿用一致的日期偏移。 |
| 凭据 | `uqp-redis-secret` 中的 `uri` 给分析 Gateway 和 Meter 使用（网站 Gateway 与三个 Adapter 池不连接 Redis）。URI 形如 `rediss://<user>:<encoded-password>@<writer-fqdn>:<port>/0`。各 JVM 信任服务端 CA。有 SAN 校验要求时，需验证错误域名会被拒绝。[Jedis 5.2 TLS 实现](https://github.com/redis/jedis/blob/v5.2.0/src/main/java/redis/clients/jedis/DefaultJedisSocketFactory.java#L82-L97) |
| 用途和内存 | 保存分析侧并发配额占位、1 天/7 天用量窗口及计量去重标记。按峰值查询速率和计量事件量估算内存，申请 `noeviction` 并监控内存余量、拒写及副本延迟。 |
| 权限和切主验收 | 配额和计量角色使用既有 Lua、哈希、有序集合和过期命令，Meter 另需 `PING`；启用 `redisRequireReplicaAck` 时还需授予 `+wait`。上线用真实角色分别演练占位、续租、释放及计量。 |

**Redis 故障时按入口验收。** 网站 Gateway 与三个 Adapter 池均不依赖 Redis：Adapter 查询归属直接编码在 `queryId`（`bootId` + `groupSlug`）中，由网关通过 Headless DNS 和 `/livez` 定位原执行进程，因此 Redis 故障不影响网站查询或 Adapter 取页/取消。若执行 Pod 已退出，该查询返回 `410 ADAPTER_OWNER_GONE`，由调用方决定是否重新提交。分析侧默认策略下，启用过租户临时并发的租户和引擎，在无法确认占位时返回 503；其余分析查询的配额占位异常可放行并计入 `uqp_slot_bypassed_total`。公共 Redis 与 UQP 团队应分别演练切主期间的配额与计量恢复。

**无 PVC 的 Sentinel 部署。** 在 1 主 2 从部署中，可以在生产 Helm values 或独立渲染器的 release JSON 设 `redisRequireReplicaAck: true`（默认关闭）。它为分析 Gateway 设置 `uqp.redis.require-replica-ack=true`，为 Meter 设置 `UQP_REDIS_REQUIRE_REPLICA_ACK=true`。先给两者的 Redis 数据账号授予 `+wait`。每笔新查询的并发占位写入后，Gateway 在同一连接上等待一个副本确认，再转发查询。Gateway 的等待时长取有效 Redis 套接字超时的一半、最多 1 秒，默认 100 毫秒。确认不足时，需要占位的新分析请求返回 503。Meter 在提交已处理计量事件的 Kafka 位点前也要求一个 Redis 副本确认，确认不足时保留位点并重试。客户端发现多数侧新主并有一个健康副本后，可恢复准入和计量。

启用时先暂停需要占位的新提交，排空此前按旧策略放行的查询并核对计量追平。部署支持该开关的 Gateway、Meter 镜像，确认所有实例都已重启加载新配置再恢复流量。直接应用独立渲染器的清单时，应显式滚动重启分析 Gateway；Meter 的 Pod 模板随开关变化，会自动滚动。副本确认覆盖新提交前的并发占位和 Meter 推进位点前的计量写入。日用量仍按查询完成事件异步累计，在途查询和消费积压期间可能超过日限额。后续故障如果提升了一份落后副本，仍可能丢失已确认写入。运行中查询的租约续期和三份内存同时丢失后的重建各有独立的恢复要求。[Redis WAIT 语义](https://redis.io/docs/latest/commands/wait/)

多实例 Adapter 归属路由（无 Redis，基于 `queryId` 内的 `bootId` + Headless `/livez` 发现）与原 Pod 退出后的 `410` 行为验收见[多实例与故障验收脚本](../uqp-platform/deploy/k8s-production/tests/real_adapter_owner.py)。

## 3. 公共 PostgreSQL 与凭据权限

推荐在公共 PG 实例上为每套环境划出独立数据库，或使用专用 schema 和对象 owner。分析 Gateway 与 Console 读取相同的 `UQP_DB_URL`、`UQP_DB_USER` 和 `uqp-postgres-secret/password`。在同一库和 schema 中，Gateway 使用 `flyway_schema_history`，Console 使用 `uqp_schema_history`。首次安装和升级都会检查迁移，生产渲染关闭演示数据。

| 连接 | 角色用途与边界 |
|---|---|
| UQP 配置库 | 应用角色需要 CONNECT、应用 schema 的 USAGE/CREATE，以及迁移既有自有对象、读写应用表和序列的权利。由 DBA 将 UQP 对象交给专用 owner；免授超级用户、建库及其他应用 schema 权限。当前部署由启动进程迁移，仅发运行时 DML 账号会阻碍首次安装或升级。 |
| 配置库发布连接 | 执行拓扑初始化的角色需要数据库 TEMP，以及对 `uqp_spark_pool`、`uqp_adapter_group` 的读取、插入和加锁权限。应用 JDBC 与发布机的 `PGSERVICE` 都执行下方查询，核对同一数据库和 `current_schema()`。连接按现场要求校验 TLS 主机名和 CA。 |
| Trino 资源组库 | Console 从独立 Secret `uqp-console-trino-rg` 中读取 `url/user/password`。DBA 提供目标 Trino 已使用的 `resource_groups`、`selectors` 表及所需结构，授权对应 schema 元数据可见、表读取/写入/行锁、生成主键所需序列及应用使用的 advisory lock。联调做一次资源组预览、应用和回读；只检查 Console 就绪不能验证这条连接。 |
| 业务数据源 | MySQL、Doris、ClickHouse 的账号按 `(cid, usage)` 在 Console 登记，使用主密钥加密保存。分析与网站凭据分开，网站库账号由 DBA 限为只读；租户和终端用户无需拿到任何配置库账号。 |

```sql
SELECT current_database(), current_schema(), current_user;
```

备份交付物包括应用 schema、迁移历史和仍在使用的 Console 加密主密钥版本；恢复演练要能解密历史数据源凭据并读回实际业务探针。资源组库若由另一团队维护，切换前同时核对配置版本与 Trino 所用 environment。[Console 迁移](../uqp-platform/uqp-console/src/main/java/io/uqp/console/SchemaMigration.java) · [资源组写入实现](../uqp-platform/uqp-console/src/main/java/io/uqp/console/tenant/TrinoBackstopWriter.java)

## 4. 企业登录、权限中心和租户集成

个人或代表个人运行的 CLI 通过 HTTPS 把企业 token 交给分析网关。企业 SSO 给出账号，HR 给出组织，权限中心给出数据角色与表授权。**租户、专属计算池、资源组及其配额由 UQP 管理。** 接口实现方用同一个稳定账号 ID 贯通 SSO 的 `sub`、HR、数据角色、Console 成员和审计。

| 系统 | UQP 发出的请求 | 成功响应示例及含义 |
|---|---|---|
| 企业 SSO | `POST <UQP_SSO_INTROSPECT_URL>`，表单 `token=<URL 编码的用户令牌>` | `{"active":true,"sub":"alice","aud":"uqp-gateway","exp":1893456000}`。使用现场约定的 `UQP_SSO_AUDIENCE`；`aud` 也支持字符串数组。无效 token 或错误 audience 首次校验返回 401，SSO 不可达时首次认证返回 503。 |
| HR | `GET <UQP_HR_URL>/employees/{account}` | `{"employeeId":"E42","deptPath":["D1","D12"]}`。路径使用稳定部门 ID，按根到叶排列。404 表示查无此人，影响后面的租户匹配。 |
| 权限中心 · 账号角色 | `GET <UQP_AUTHZ_URL>/accounts/{account}/data-roles` | `{"roles":["sales_reader"]}`。角色字符串与表授权中的角色原样匹配。 |
| 权限中心 · 批量表授权 | `POST <UQP_AUTHZ_URL>/table-grants`，JSON 请求体 `{"tables":[{"permissionName":"warehouse","schema":"sales","table":"orders"}]}` | `{"grants":[{"permissionName":"warehouse","schema":"sales","table":"orders","read":["sales_reader"],"write":[]}]}`。每个业务表按实际读/写动作检查角色交集，JOIN 的每张表都要通过。未返回对应授权或无交集时查询报 `TABLE_DENIED`。 |

与权限团队约定每个 catalog 对应的 `permissionName`。非 Trino 数据源有多个别名时，统一指向同一权限名。分析网关对上述外部调用默认超时 3 秒，Console 的 SSO 请求超时 5 秒。角色与表授权各缓存 60 秒。路由用的完整组织身份缓存 5 分钟，HR 或角色查询临时失败可复用一小时内的最后完整身份并短时重试。未命中授权缓存且权限服务不可用时，需表授权的查询可返回 `AUTHZ_UNAVAILABLE`。

**个人 token 的有效期要单独签认。** 网关对首次认证成功的 token 建立默认 12 小时的本地复用窗口，当前实现未用企业 SSO 的 `exp` 截短该窗口，窗口内也不会逐次向 SSO 复核。急撤走 UQP 的按人吊销并核对快照生效。若企业要求每个请求严格遵守原 token 到期或即时撤权，上线前须解决这个差异。[身份校验](../trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/auth/UqpAuthService.java) · [HR 与表权限客户端](../trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/spi/DefaultAccessAuthorizer.java)

上述默认客户端按约定发出表单或 JSON，使用 JVM 信任的 HTTPS 证书。若企业接口强制 OAuth 客户端凭据、额外签名头、专用 mTLS 客户端身份，或返回另一套字段，接入时由既有企业 API 代理做适配，或交付经联调的客户端实现。Gateway 与 Console 的登录分别经过各自的客户端，两处都要验收。

**接入一个租户时，按以下顺序联调。**

1. 平台管理员先登记计算目标，再在 Console 建租户，设置允许的 Trino 转发组及 Spark 池、该租户的默认资源组和并发/用量上限。分析入口的业务表授权由权限中心提供。确认 `public` 的默认资源和表授权符合未归属账号的预期。
2. 在租户归属中登记个人账号或部门 ID。对个人，显式 `PERSON` 映射优先，其次沿 HR 的 `deptPath` 从叶向根查 `DEPT` 映射，均无匹配则归 `public`。服务账号使用在 Console 登记的租户。客户端传的用户名、CID 和 client tag 都不能作为租户归属凭据。[租户匹配实现](../trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/tenant/TenantResolver.java)
3. 分析入口使用个人 token 或 Console 签发给 `ETL`、`AGENT` 服务账号的 JWT。第三方网站使用独立的 `SERVING` 服务账号、来源网段、逐 CID 授权和网站只读凭据，从网站入口访问。网站 Gateway 验证 JWT 签名，并从经过内部认证的 Console HTTPS 接口拉取配置快照，检查账号状态和 CID 授权。企业 HR 和在线表权限查询在分析入口执行。服务账号的 owner、租户、凭据有效期和吊销责任人应随接入记录交接。
4. 用真实企业身份验证四种结果：本租户允许表可读，另一张未授权表被拒，未归属账号落入预期的 `public` 策略，网站账号访问未授权 CID 被拒。分别以账号和查询 ID 核对租户、资源组及审计。若第三方已有自己的租户目录，维护其成员/部门到 UQP 的映射并演练转岗和离职；当前默认 HR 接口只提供组织路径。

第三方租户目录接入可先由平台管理员在 Console 同步。自动化对接使用同一组管理接口。`POST /api/v1/tenants` 建租户，`POST /api/v1/tenants/{id}/members` 登记成员，例如 `{"kind":"DEPT","value":"D12"}`。已归属其他租户时 POST 返回 409。已批准的转移用同一路径的 PUT。服务账号通过 `/api/v1/service-accounts` 登记，`POST /api/v1/service-accounts/{account}/tokens` 签发。成员变更要求 Console 平台管理员身份，第三方应用日常查询使用自己的查询凭据。数据角色用于表授权，也可用于资源组匹配；Console 管理权限单独授予。[租户管理 API](../uqp-platform/uqp-console/src/main/java/io/uqp/console/api/TenantHandler.java) · [服务账号 API](../uqp-platform/uqp-console/src/main/java/io/uqp/console/api/ServiceAccountHandler.java)

<a id="租户满额时给指定账号临时加并发"></a>

### 给租户或指定账号临时增加并发

平台管理员在 Console 的“临时提额”中选择租户并发，填写租户、引擎、额外并发、有效期和原因。**账号留空时，租户内所有账号共用新增名额；填写账号时，只有该账号能用新增名额。** 两种方式都走 `POST /api/v1/quota-overrides`。下面的申请给 `bi` 租户的 Trino 增加两个共享名额，有效期一小时。

```json
{"tenant":"bi","engine":"trino","extraConcurrency":2,"ttlSeconds":3600,"reason":"月结报表"}
```

在相同请求中加上 `"account":"alice"`，两个名额即为 Alice 专属。若把 `account` 拼成 `acount`，接口返回 400 并指出字段名。每个租户和引擎可同时有一份有效的共享提额和各账号自己的专属提额。同一范围的重复有效申请返回 409。Gateway 优先分配共享名额，共享已满才检查当前账号的专属名额。

**到期只改变新提交的准入上限。** 例如租户原有 1 个共享名额，临时增加 2 个，三条查询都在跑时到期，共享上限立即恢复为 1。三条查询均可继续取页和完成；共享在跑数降到 0 才能再接纳一条共享查询。若账号另有有效的专属名额，它仍可使用那份授权。创建和提前撤销经配置刷新传播，自然到期在 Redis 占位时核对截止时刻。Trino 和 Spark 分别计算；基础配额为 0、资源组并发、组内个人并发、日周用量或 Spark 池上限仍可阻止提交。

首次使用全租户共享提额前，先完成 Console 的 V4 数据库迁移，再升级所有 Console 和分析 Gateway。首次使用具名提额还需要支持专属占位的 Usage Meter。待相关实例都就绪、配置已刷新后再创建授权。Redis 的分析 Gateway 角色需要在租户 Lua 中使用 `TIME` 核对到期时刻，并对 `uqp:conc:tenant_extra_z:*` 和 `uqp:conc:tenant_extra_acct_z:*` 执行现有有序集合及过期操作。Meter 角色需要能从这两个前缀的集合中释放成员。第一次启用后，该租户和引擎持续要求 Redis 确认新占位，授权到期后仍然如此。网关暂时无法读到完整保护配置时，分析入口的 Trino、Spark 业务查询也需成功取得共享占位才可提交。

租户、成员或服务账号配置有一项未完整加载时，网关暂停发放新的租户临时名额，已有查询继续执行。回滚旧程序前，撤销有效授权，等运行中的专属查询完成、共享并发降到基础上限以内并核对占位，再切换旧版本。Redis 数据丢失、从较早备份恢复、提交绑定失败或失联超过占位租期，都可能使计数低于引擎实际在跑数；这时先暂停相关新提交，排空或核对实际查询和占位，再恢复准入。

本地通过真实 Console、分析 Gateway、PostgreSQL 和 Redis 提交查询，企业身份服务由本地测试服务提供 Alice 和 Bob 两个账号。

| 后端与授权 | 实际结果 |
| --- | --- |
| Trino 484，基础 1，账号留空加 2 | Alice 和 Bob 占满 3 个共享名额，两人再提交都收到 429。同时给 Alice 加专属名额后，Bob 仍无法使用。共享提额自然到期时，3 条 SQL 还在引擎中。之后共享占用从 3 降到 2、再降到 1，每一步都拒绝新提交，3 条原查询均返回预期结果。占用降到 0 后可以提交 1 条，第二条再次收到 429。[Trino 验收脚本](../uqp-platform/deploy/k8s-production/tests/real_tenant_extra.py) |
| Trino 484，共享 1，Alice 专属 2，有效期 90 秒 | Bob 占共享名额后，Alice 的两条 SQL 进入引擎；专属还有一个空位时，Bob 收到 429。Alice 的第三条也收到 429。Bob 的共享查询完成后，他的新 SQL 在两条专属 SQL 都还运行时进入引擎。两条专属 SQL 跨过授权截止时刻，分别返回 2 和 3。到期后即使空出专属名额，Alice 的新请求也收到 429。停掉 Redis 后，两个账号的新请求均返回 503，已接纳的 SQL 仍返回 5。[Trino 验收脚本](../uqp-platform/deploy/k8s-production/tests/real_tenant_extra.py) |
| Spark Connect 4.3.0，共享 1，Alice 专属 1 | 在 Executor 中同时观察到 Bob 的共享查询和 Alice 的专属查询。Redis 中两个查询分别占用各自的名额。Bob 和 Alice 再提交时都收到 429，释放测试任务后两条 SQL 分别返回 1 和 2。[Spark 验收脚本](../uqp-platform/deploy/k8s-production/tests/real_spark_tenant_extra.py) |
| Spark Connect 4.3.0，基础 1，账号留空加 2，Spark 池上限 2 | Bob 占用两个共享名额时，第三条收到 `429 POOL_FULL`。Bob 释放一个名额后 Alice 可以使用。75 秒后提额自然到期，Bob 和 Alice 的两条 SQL 继续执行并返回预期结果。共享占用为 2 和 1 时，新请求均收到 `429 TENANT_QUOTA_FULL`，全部完成后新查询成功。[Spark 验收脚本](../uqp-platform/deploy/k8s-production/tests/real_spark_tenant_extra.py) |

## 5. 租户 Spark Connect 池

生产 Connect 池使用 **Apache Spark 4.3.0、Scala 2.13**。本地用官方发行包验证了真实查询经 Kafka 进入 Iceberg：4.3.0 Driver 上报 CPU，独立归档作业使用 **Spark 4.0.5 和 Iceberg 1.10.2**。两条查询在 Driver 运行期间读出的 executor CPU 为 246 ms、432 ms，均与原生 task 事件逐项求和一致。Driver 首次启用 listener 时需要重启；之后每条查询完成即可发送。[Spark 4.3.0 发布说明](https://spark.apache.org/releases/spark-release-4-3-0.html) · [验收与性能口径](../uqp-platform/deploy/usage-archive/README.md#spark-connect-在线-stage-cpu)

每个隔离租户使用一个常驻 Connect Driver、一个专属 Spark Adapter 组和一把独立 token。Driver/Executor 由 UQP 计算平台团队部署；Hive Metastore 和 S3 只提供连接。首版用一个 Driver 和固定 Executor 数量。当前 UQP 渲染器只创建首组 Adapter，以下池部署参数由现场 GitOps 管理。

| 池对象 | 配置约定 |
|---|---|
| Driver | 在租户计算命名空间运行单副本 Driver，采用 Recreate 或等效的单活更新方式。Pod 通过 `spec.serviceAccountName` 指定 Driver 身份，仅在本命名空间管理 Spark 所需的 Executor Pod 和配套对象；预建低权限 `spark-executor` 身份给 Executor。回连专用 Headless Service 只选择本池 Driver，开放 7078/7079，设置 `publishNotReadyAddresses: true` 使启动中的 Executor 能解析地址。 |
| gRPC 和 token | Driver 从 Kubernetes Secret 注入 `SPARK_CONNECT_AUTHENTICATE_TOKEN`；对应 Adapter 从只读 Secret 挂载 `/etc/uqp/scs-token/token`。二者分属不同命名空间时，由密钥平台将同一池 token 同步至各自 Secret。Connect 客户端独立使用只发布 Ready 端点的内部 TLS Service，限制到对应 Adapter。若用同 Pod 的 HTTP/2 TLS 边车，Driver 将原生 gRPC 绑定到 loopback。Adapter 配 `sc://<池服务DNS>:443/;use_ssl=true`，私有 CA 用 `UQP_SPARK_CA_FILE`，证书 SAN 匹配服务 DNS。轮换时协调 Driver 重启、Adapter Secret 和在途查询。 |
| 网络 | Connect 客户端端口只允许本池 Adapter。按端口分开放行池内 Driver RPC、BlockManager、Executor 间 shuffle、DNS、K8s API、HMS 和 S3。验证实际 CNI 阻断普通 Pod 和其他租户访问，同时允许本池 Executor 回连 Driver。 |
| S3 权限 | 由数据团队为每租户分配 bucket/prefix 权限，查询账号按需授予 LIST/GET，承担写入的身份另约写权限。在 Driver 和 Executor 注入同一租户的 AWS 身份；S3 凭据、Connect token 和企业用户 token 各自独立。 |

以下为 Driver 容器前台入口。由 Pod 注入 `POD_NAME`、`POD_NAMESPACE`（Downward API）、`DRIVER_DNS`（本池 Headless Service DNS）和 `SPARK_IMAGE`（执行镜像 digest）。池参数文件只存非敏感配置。Driver 和 Executor 采用相同 Spark 4.3.0 发行版本。首参数 `--wait` 使启动脚本在前台运行，便于 K8s 管理进程生命周期。[Spark 4.3.0 启动脚本](https://github.com/apache/spark/blob/v4.3.0/sbin/start-connect-server.sh) · [Kubernetes client mode](https://spark.apache.org/docs/4.3.0/running-on-kubernetes.html#client-mode-networking)

```bash
exec /opt/spark/sbin/start-connect-server.sh --wait \
  --master k8s://https://kubernetes.default.svc:443 --deploy-mode client \
  --properties-file /etc/spark/pool/spark-defaults.conf \
  --conf "spark.kubernetes.namespace=${POD_NAMESPACE:?}" \
  --conf "spark.kubernetes.driver.pod.name=${POD_NAME:?}" \
  --conf "spark.driver.host=${DRIVER_DNS:?}" \
  --conf "spark.kubernetes.container.image=${SPARK_IMAGE:?}"
```

基础池参数如下。

```properties
spark.driver.bindAddress                          0.0.0.0
spark.driver.port                                 7078
spark.blockManager.port                           7079
spark.connect.grpc.binding.address                127.0.0.1
spark.connect.grpc.binding.port                   15002
spark.connect.session.manager.defaultSessionTimeout 4h
spark.ui.enabled                                  false
spark.executor.instances                          1
spark.kubernetes.authenticate.executor.serviceAccountName spark-executor
```

**租户池直接查询 Iceberg 表**需要与 Spark 4.3 匹配的 Iceberg 运行包。截至 2026-12-04，Apache Iceberg 在 Maven Central 发布的 Spark 4.x 运行包覆盖 4.0 和 4.1；本次生产目标池直读 HMS/S3 的组合尚待验收。已有适配 4.3 的现场运行包时，固定其版本与镜像摘要，在同一镜像读出已登记小表的已知值后，再启用下面的默认 catalog。历史用量归档继续使用它自己已验证的 4.0 运行包。[Iceberg 兼容矩阵](https://iceberg.apache.org/multi-engine-support/) · [Apache Iceberg 发行目录](https://repo.maven.apache.org/maven2/org/apache/iceberg/)

HMS、S3 地址、region 及寻址方式以提供方为准。Driver Pod 通过 `secretKeyRef` 注入租户的 `AWS_ACCESS_KEY_ID`、`AWS_SECRET_ACCESS_KEY`，Executor 从同命名空间的租户 Secret 获取相应值。使用私有 HTTPS 端点时，Driver 和 Executor 均须信任其 CA。

```properties
spark.sql.defaultCatalog                          ice
spark.sql.catalog.ice                             org.apache.iceberg.spark.SparkCatalog
spark.sql.catalog.ice.type                        hive
spark.sql.catalog.ice.uri                         thrift://hms.example.internal:9083
spark.sql.catalog.ice.warehouse                   s3://warehouse/tenant-a/
spark.sql.catalog.ice.io-impl                     org.apache.iceberg.aws.s3.S3FileIO
spark.sql.catalog.ice.s3.endpoint                 https://s3.example.internal
spark.sql.catalog.ice.s3.path-style-access        true
spark.sql.catalog.ice.client.region               us-east-1
spark.kubernetes.executor.secretKeyRef.AWS_ACCESS_KEY_ID     pool-s3:access-key
spark.kubernetes.executor.secretKeyRef.AWS_SECRET_ACCESS_KEY pool-s3:secret-key
```

此示例的 TLS 边车在 Pod 内转发至 `127.0.0.1:15002`，健康检查须走实际可达的入口。根据池预算设置 Driver/Executor 的 CPU、堆、堆外内存和临时磁盘。需要弹性时可启用 Executor 动态分配，显式设置 min/initial/max、shuffle tracking 并压测。Driver 重建后原会话与在途查询需要按失败处理，多个 Driver 共用轮询 Service 时仍需解决会话路由。[Iceberg catalog 配置](https://iceberg.apache.org/docs/latest/spark-configuration/) · [Iceberg S3 配置](https://iceberg.apache.org/docs/latest/aws/) · [Spark 4.3 动态分配](https://spark.apache.org/docs/4.3.0/job-scheduling.html#dynamic-resource-allocation)

增加第二个池时，为新 Adapter 组分配独立 Deployment、Headless Service、selector、网络策略、池 URL、Secret、组名和全局唯一的小写字母数字 slug。在 Console 建池，登记 `uqp_adapter_group` 中池名、Headless DNS、端口 8080 和策略。`stateful_set` 是兼容既有拓扑的字段，沿用工作负载名。随后关联租户允许池、默认资源组或匹配规则及 Spark 数据源 CID。上线用 A 租户凭据访问 B 池应失败，用 A 的企业身份经 Gateway 查询自己的池应成功。

**按查询采集 executor CPU（可选）**。在租户 Driver 镜像装入用 Spark 4.3.0 编译的 listener JAR，以及 `kafka-clients-3.9.2.jar` 和它的运行时依赖。以下设置加入该池的 `spark-defaults.conf`，已有 `spark.extraListeners` 时把类名追加到列表。池名取 Adapter 完成事件上报的 `spark_pool`，来源标识与该环境的用量归档一致。Kafka 客户端 TLS/SASL 属性文件通过 Driver 的只读 Secret 挂载。Driver 身份写专用主题，归档身份只读。池间需要独立授权时给各池分配各自的主题。[构建与加载](../uqp-platform/uqp-spark-stage-listener/README.md)

```properties
spark.extraListeners                 io.uqp.spark.StageCpuListener
spark.uqp.stageCpu.sourceId          prod-a
spark.uqp.stageCpu.sparkPool         analytics-a
spark.uqp.stageCpu.bootstrapServers   kafka.example.internal:9093
spark.uqp.stageCpu.topic             uqp-spark-stage-cpu
spark.uqp.stageCpu.kafkaProperties   /etc/spark/secrets/stage-cpu-producer.properties
```

切换此设置要排空并重启该池的 Driver。上线验收以实际业务 SQL 的平台查询 ID 核对指标主题和 Iceberg 关联结果，同时记录 listener 开关前后的查询 P95、Driver CPU 和有 CPU 读数的查询比例。[归档接入](../uqp-platform/deploy/usage-archive/README.md#spark-connect-在线-stage-cpu)

## 6. 首次上线与放量

1. **准备发行物。** 五个服务镜像推入目标 registry，以实际推送返回的 digest 填配置。采用本次离线交付时，基础 `uqp-20261203.4` 提供五个镜像与 CLI；再以五引擎验收包的整幅 Gateway 镜像更新 `images.uqp-gateway`，对应两个入口，配套领取 `verify_engines.py`。上线验收的版本应支持 `SHOW CATALOGS` 返回 `Catalog`、`Engine` 两列。
2. **注入现场参数。** 准备 `uqp-production-settings`、CA、Gateway/Console TLS 证书、转发和 Console 签名密钥、Console 加密主密钥、内部账号及三个 Kafka 客户端 Secret。私库拉取权限配到工作负载所用 ServiceAccount。Kafka 主题为 `uqp-audit-gateway`、`uqp-audit-trino`、`uqp-audit-adapter`；Trino 验证网关签名并由其 listener 上报完成事件。为两入口和管理入口配置不同来源网段、生产 DNS 与证书 SAN。完整对象名、key 和挂载位置以[配置输入清单](../uqp-platform/deploy/k8s-production/README.md#配置输入)为准。
3. **安装 UQP。** 在已有命名空间使用项目自带的 Helm Chart。从 `release.example.json` 复制出 `release.json`，填写命名空间、五个镜像 digest 和副本数。有可信上游代理时填写其确切 CIDR。Chart 默认创建 8 个常驻工作负载，历史用量归档 CronJob 按需开启。租户 Spark Connect 池按第 5 节单独发布。安装期间关闭外部业务流量。[Chart 与生产参数](../uqp-platform/deploy/k8s-production/README.md#helm-发布)

```bash
cd uqp-platform/deploy/k8s-production
: "${CTX:?目标集群 context}" "${NS:?与 release.json 相同的命名空间}"
helm lint ./chart -n "$NS" -f release.json
helm template uqp ./chart -n "$NS" -f release.json |
  kubectl --context "$CTX" -n "$NS" apply --dry-run=server -f -
helm upgrade --install uqp ./chart --kube-context "$CTX" -n "$NS" -f release.json
kubectl --context "$CTX" -n "$NS" rollout status deployment/uqp-console --timeout=10m
```

4. **初始化与登记。** Console 完成 Flyway 后，由数据库发布角色执行[首次拓扑初始化命令及全部 psql 参数](../uqp-platform/deploy/k8s-production/README.md#首次接入的元数据)。该事务登记分析与网站 DB Adapter 及一个 Spark 池和 Adapter 组。三个组名、slug、命名空间和集群 DNS 域必须与实际部署一致。随后在 Console 登记实际数据源、catalog 权限名、Trino 后端和转发组、数据库凭据、访问来源、租户与资源组。网站 Trino 标准协议路径要求一个稳定的协调器 URL；换址先排空在途页请求。
5. **验收后放量。** 在目标集群核对八个 Deployment、各 Service 的 EndpointSlice 和就绪探针。分析与网站 Gateway 使用 HTTPS `/uqp/readyz`，Console 使用 HTTPS `/readyz`，Adapter、Parser、Meter 各自使用 `/readyz`。新网站 Gateway Pod 首次启动需取到 Console 快照。先对一个受控租户放开分析入口，再对一个独立服务账号放开网站入口，两边分别记录 query ID 和预期结果。

```bash
kubectl --context "$CTX" -n "$NS" get deployment,pod,endpointslice
# 查询终端预先注入 BD_CLI_SERVER（分析入口）、BD_CLI_TOKEN、BD_CLI_CA_FILE。
# engine-probes.json 来自 engine-probes.example.json，替换为本站五个有权查询的小表。
python verify_engines.py engine-probes.json --cli /opt/uqp/bd-cli.jar > verification.json
```

| 放量检查 | 通过标准 |
|---|---|
| 五引擎和两入口 | 分析验收脚本退出 0，五条业务探针均有真实返回和后端 query ID。网站用独立 SERVING 账号和授权 CID 查已知记录、跟随下一页，并验证未授权 CID 被拒。 |
| 租户与权限 | 通过第 4 节正反例、Spark 跨池拒绝和本池成功查询，目标 K8s CNI 的隔离实际生效。核对转岗、账号吊销及表授权撤回后的生效时间。 |
| 用量与依赖故障 | 用同一 query ID 对齐引擎终态、Kafka 事件和 Iceberg 明细，对计入在线配额的查询核对 Redis。重启归档并回放同一事件，验证按查询去重。Redis 切主另测在途分页、重新准入和计数。单源部署接受生产者在 Kafka 确认前异常退出时的尾部缺失；启用独立收据的环境另验 Kafka 漏投后的补录。[恢复说明](../uqp-platform/deploy/usage-archive/README.md#查询与恢复) |
| 容量 | 按真实业务行宽测试 Doris 百万行和慢拉取，观察 Gateway 延迟、Adapter RSS/GC、缓存门槛、429、末页重试和连接回收。已有百万行基线为单列整数直达 Adapter，正式网关的小样本不能用作生产并发上限。 |

## 7. 扩缩容、监控和回滚

- **监控与告警。** 按 Pod 采集 Adapter `uqp_adapter_cached_result_bytes`、`uqp_adapter_result_cache_max_bytes`、`uqp_adapter_rejected_total`、`uqp_adapter_running_queries` 和 RSS。按增量监控配额绕过与审计丢弃，Kafka 从消费组已提交位点和分区末位点观测积压。将告警关联到租户、CID、query ID、实例和故障时间窗。[指标与采集端口](../uqp-platform/deploy/k8s-production/README.md#adapter-监控)
- **Adapter 缩容或升级。** 先把新提交导向其他组，或暂停受影响入口的新提交。逐 Pod 检查 `/readyz` 的 `activeQueries`、`cachedResultBytes`，等未取结果及末页重试窗口结束后再替换或缩容。SIGTERM 触发内置排空，DB 默认 120 秒、Spark 默认 1800 秒。新 Pod 有独立进程标识；旧 Pod 强制退出时，网关向客户端报告失败。SQL 写入是否已在后端生效，应由业务核实后决定是否重提。[部署迁移与回退](../uqp-platform/deploy/k8s-production/README.md#adapter-迁移)
- **回滚。** 停止放量，保留旧实例和可取页路径，恢复上一版受审清单、镜像 digest、环境设置、仍有效的密钥及入口指向。变更涉及 PG schema 或资源组时，先由 DBA 验证旧二进制与当前 schema 兼容；恢复备份走独立数据库恢复流程。Gateway 与 Meter 若涉及配额协议变更，按已验证的兼容版本组合回退。以同一份探针配置重新验收两入口、计量和首个租户，再开放流量。
