# UQP 生产应用清单

首次安装和日常升级都从本页的 [Helm 发布](#helm-发布)执行。公共 PostgreSQL、Kafka 和企业身份接口的准备工作见[生产部署与企业接入手册](../../../docs/production-deployment.md)。

生产安装包括两个 release。UQP Chart 发布网关、Console、DB Proxy、Spark Proxy、解析器和 Meter；Redis Chart 在三个节点部署 1 主 2 副本和 3 个 Sentinel。PostgreSQL、Kafka、Trino、Spark Connect、业务库和企业身份服务均使用现场提供的地址和凭据。启用历史归档时接入已有 HMS 和 S3，启用监控时对接现有 Prometheus。[外部资源交接](../../../docs/production-deployment.md#1-申请资源与分工) · [Redis Chart](../examples/redis-sentinel)

## Helm 发布

从本目录使用 [UQP Chart](chart) 将 8 个 Deployment 装进已有命名空间。默认每个工作负载 2 个副本。三个 Proxy 组（`uqp-db-adapter-analytic`、`uqp-db-adapter-serving`、`uqp-spark-adapter`）各有一个 Headless Service，供网关发现各组实例。每个命名空间部署一份 UQP release。发布前由运维团队准备好[配置、证书和凭据](#配置输入)，将私库拉取权限交给工作负载，并为实际入口和监控设置[允许访问的命名空间标签](#网络与缓存)。

### 准备 Redis 和现场配置

Redis 服务端和 UQP 是两个独立的 Helm release。首次部署先按 [Redis Sentinel 运行手册](../../../docs/redis-sentinel-production.md#安装-redis-与建立首个主库)安装 Redis。使用服务端的生产 values，将 `image` 设为节点能拉取的内网 Redis 镜像。新建空库时，确认三个 Sentinel 都指向 0 号 Pod 后再授权首次建主，随后运行 `check.py`，应得到 `full_redundancy=true`。从固定地址 Redis 迁移时，按[迁移与对账流程](../../../docs/redis-sentinel-production.md#全新上线和从现有-redis-切换)冻结、排空和对账；执行其中的 UQP 发布步骤时，使用本页已经包含 Sentinel 配置的完整 values。

对 UQP，在发布目录维护一份完整的现场文件 `release.yaml`。下面以命名空间 `uqp-prod`、Redis 发布名 `uqp-redis` 为例，使用同集群明文 Redis。按现场填写三条 Sentinel 域名和五个已发布镜像的实际 digest。使用私库凭据时，`imagePullSecrets` 填 Secret 名称字符串。已有环境应在原有完整 values 上合入这些字段，保留副本、资源、路由、监控等现场设置。

```yaml
namespace: uqp-prod
imagePullSecrets: [corp-registry-cred]
images:
  uqp-gateway: registry.corp.internal/uqp/uqp-gateway@sha256:<digest>
  uqp-console: registry.corp.internal/uqp/uqp-console@sha256:<digest>
  uqp-adapter: registry.corp.internal/uqp/uqp-adapter@sha256:<digest>
  uqp-sql-parser: registry.corp.internal/uqp/uqp-sql-parser@sha256:<digest>
  uqp-usage-meter: registry.corp.internal/uqp/uqp-usage-meter@sha256:<digest>
redisRequireReplicaAck: true
redisSentinel:
  masterName: mymaster
  nodes:
    - uqp-redis-0.uqp-redis-headless.uqp-prod.svc.cluster.local:26379
    - uqp-redis-1.uqp-redis-headless.uqp-prod.svc.cluster.local:26379
    - uqp-redis-2.uqp-redis-headless.uqp-prod.svc.cluster.local:26379
```

应用 Secret 中的 `uri` 默认使用 `redis://` 和数据账号 `uqp-quota`。分析网关和 Meter 用独立的 `uqp-discovery` 账号向 Sentinel 发现当前主库。启用 `redisRequireReplicaAck` 后，网关放行需要占位的查询前、Meter 提交已计量事件的 Kafka 位点前，写入均须取得至少一个 Redis 副本确认。[配置输入](#配置输入)

跨集群或现场启用 Redis TLS 时，服务端设置 `tls.enabled: true` 并提供证书，应用 Secret 的 `uri` 使用 `rediss://`，同一份 `release.yaml` 设置 `redisSentinel.caConfigMap: uqp-redis-ca`。两客户端须能解析三个 Pod 的通告域名并连接每个 Pod 的 6379 和 26379，证书须覆盖这些域名。ACL 和副本确认配置沿用上例。[凭据与 TLS 约定](../../../docs/redis-sentinel-production.md#准备资源和凭据)

### 同一份 values 验证、安装和升级

源码发布在本手册所在目录执行，离线发布在已核验的交付包根目录执行。将现场 `UQP_VALUES` 设为完整配置的绝对路径（默认当前目录的 `release.yaml`）。首次安装期间保持对外业务入口关闭。升级前保留上一版现场配置和 Helm revision，确认应用兼容当前 PG 迁移，排空将被替换的 Adapter。每次发布都对本次完整文件依次执行下列命令；`CTX` 是目标集群 context，`NS` 与文件中的 `namespace` 一致。

```bash
set -euo pipefail
: "${CTX:?目标集群 context}" "${NS:?目标命名空间}"
UQP_VALUES="${UQP_VALUES:-$PWD/release.yaml}"
if [[ -d ./chart ]]; then APP_CHART=./chart; else APP_CHART=./uqp-0.3.0.tgz; fi
helm lint "$APP_CHART" --strict -n "$NS" -f "$UQP_VALUES"
helm template uqp "$APP_CHART" -n "$NS" -f "$UQP_VALUES" |
  kubectl --context "$CTX" -n "$NS" apply --dry-run=server -f -
helm upgrade --install uqp "$APP_CHART" --kube-context "$CTX" -n "$NS" \
  -f "$UQP_VALUES" --wait --timeout 40m
```

发布后核对分析网关和 Meter 的 Deployment。若启用了租户专属分析网关，把对应的 `uqp-gateway-<name>` 也加入下方命令。每一行都应显示现场的 `masterName` 和三条 Sentinel 地址。仅轮换了外部 Secret 等环境变量来源时，已有进程仍持有旧值，应在维护窗口滚动重启这些 Deployment，等新 Pod 就绪后验收。

```bash
kubectl --context "$CTX" -n "$NS" get deployment uqp-gateway uqp-usage-meter \
  -o 'custom-columns=APP:.metadata.name,MASTER:.spec.template.spec.containers[0].env[?(@.name=="UQP_REDIS_SENTINEL_MASTER")].value,NODES:.spec.template.spec.containers[0].env[?(@.name=="UQP_REDIS_SENTINEL_NODES")].value'
```

首次安装待 Console 完成迁移后，执行[拓扑初始化](#首次接入的元数据)，登记测试租户、凭据和数据源。开放业务流量前，先允许测试账号访问分析网关，运行[五引擎探针](#五种引擎的端到端验收)并完成[切主验收](#redis-切主后的业务验收)。

| 现场配置 | Helm values |
|---|---|
| 副本、容器资源与 JVM | `replicas.<工作负载名>`、`resources.<工作负载名>.requests` / `limits` 与 `jvmOptions.<JVM 工作负载名>`。副本数至少为 1；2 个及以上副本生成 PDB。生产默认按固定堆比例（`InitialRAMPercentage=MaxRAMPercentage`，Guaranteed 内存）配置。 |
| 私有仓库和上游代理 | `imagePullSecrets` 填同命名空间的 Secret 名称列表。`trustedProxyCidrs.analytic` 和 `.serving` 各自只填实际可信代理网段。 |
| 在线快照 PVC | 在共享 RWX 存储上可设置 `servingSnapshotCache.enabled: true`、`storageClassName`、`accessModes: [ReadWriteMany]` 和 `size: 64Mi`。已有 PVC 用 `existingClaim`。 |
| Prometheus | 集群具备 Prometheus Operator CRD 后可启用 `monitoring.podMonitor.enabled` 和 `monitoring.prometheusRule.enabled`。私有 CA 使用 `monitoring.podMonitor.consoleTls.caConfigMap` 与 `caConfigMapKey`，采集标签和周期分别由 `monitoring.labels` 和 `interval` 指定。[告警及处置](../../../docs/production-deployment.md#72-内置-prometheus-告警规则速查) |
| 租户专属网关 | 向同一份 values 添加 `dedicatedGateways`，并在 Console 登记交付。[资源、网段和配置示例](../../../docs/production-deployment.md#按租户部署独占网关分析入口--在线入口) |
| 历史用量 | 默认关闭。设置 `archive.enabled: true` 和 `archive.image` 的完整 digest，启用 UQP 归档 CronJob。默认每五分钟消费公共 Kafka，批量提交 Iceberg；归档使用独立的持久 checkpoint。 |
| 可选的 Spark executor CPU | 在已启用的归档作业上设置 `archive.stageCPU.enabled: true`。租户 Driver 启用 listener，归档设置中提供 `UQP_STAGE_CPU_TABLE` 及独立的 `UQP_STAGE_CPU_CHECKPOINT`。[Driver 和归档接入](../usage-archive/README.md#spark-connect-在线-stage-cpu) |

例如，已有 RWX 存储与 Prometheus Operator 的环境，可把下列选项合入同一份现场 `release.yaml`，存储类名、CA 与监控标签按环境填写。

```yaml
servingSnapshotCache:
  enabled: true
  storageClassName: corp-rwx-storage
  accessModes: [ReadWriteMany]
  size: 64Mi
monitoring:
  podMonitor:
    enabled: true
    consoleTls:
      caConfigMap: uqp-ca-bundle
      caConfigMapKey: ca.crt
  prometheusRule:
    enabled: true
  interval: 30s
  labels:
    release: kube-prometheus-stack
```

归档默认引用已有的 ConfigMap `uqp-usage-archive-settings` 和 Secret `uqp-usage-archive-config`、`uqp-usage-archive-s3`。ConfigMap 提供 `ARCHIVE_SOURCE_ID`、`ARCHIVE_TABLE`、`ARCHIVE_BROKERS`、`ARCHIVE_CHECKPOINT`。两个 Secret 分别提供 Spark/Kafka 客户端配置和 S3 凭据。归档表和 checkpoint 使用环境自己的 HMS 与 S3。[归档镜像、权限与存储设置](../usage-archive/README.md)

从曾同时消费 Kafka 和 S3 收据的旧 CronJob 切换时，先停止新增收据，让旧作业处理完积压，暂停调度并等活动 Job 退出。保留旧 checkpoint，在原 `ARCHIVE_SOURCE_ID` 和历史表上为 Kafka 单源任务分配新的 `ARCHIVE_CHECKPOINT`。新作业从 Kafka 仍保留的记录重放，Iceberg 按查询键去重；切换前核对主题保留期覆盖尚未归档的记录。沿用旧双源 checkpoint 会触发来源校验并使作业退出。使用引擎原生指标补录的部署可继续在归档 ConfigMap 指定 `UQP_ARCHIVE_PROFILE_PLAN`。

回滚前通过 history 选取已验收的 revision，确认它使用当前 Redis 接入方式。外部 Secret、Redis 数据、PG 迁移与 Kafka 位点由相应恢复流程管理。

```bash
helm history uqp --kube-context "$CTX" -n "$NS"
# 需要回退时，将 REV 设为已验收的 revision
helm rollback uqp "${REV:?已验收的 revision}" --kube-context "$CTX" -n "$NS" --wait --timeout 40m
```

维护方修改源码中的基础对象后，在本手册所在目录执行 `python chart/generate_core.py` 更新随包对象。

已通过 kubectl 或 GitOps 管理同名资源的环境，应先确定由哪个工具负责发布。迁移演练可在独立命名空间部署，使用隔离的配置库、Redis、Kafka 主题和归档 checkpoint 验证。生产切换前排空旧查询，保留可回退的入口和路由。采用 Argo CD 渲染 Chart 的环境，通过 Git 回退 values 和 Chart 版本、由 Argo CD 同步。现有清单发布流程见[离线渲染](#离线渲染)。

### Redis 切主后的业务验收

在预发或安排好的维护窗口，用同一分析入口、测试账号和已启用并发配额的资源组贯穿演练。普通 Sentinel 切主沿用原 Meter 消费组。准备好 CLI 的令牌、CA 和分析入口 `BD_CLI_SERVER`，将 `TRINO_CATALOG` 和 `PROBE_SQL` 设为该账号有权访问的 Trino 目录和业务表只读查询。管理终端使用 [Redis 手册](../../../docs/redis-sentinel-production.md#安装-redis-与建立首个主库)中的 `REDIS_CTX`、`REDIS_NS`、`REDIS_RELEASE` 和 `scli`、`rcli`。同集群按 UQP 的 context 和命名空间初始化；跨集群演练时指向实际 Redis 集群。

1. **记录基线。** 使用 Redis 手册已初始化的 `CHECK` 路径，运行 `python3 "$CHECK" --context "$REDIS_CTX" --namespace "$REDIS_NS" --release "$REDIS_RELEASE"`（自定义集群域时加 `--cluster-domain`），确认 `full_redundancy=true`，记下 `role=master` 的 Pod。先在当前主库上按步骤 3、4 跑通同一条查询，确认结果符合预期、CPU 用量至少 1 毫秒，且能查到该次计量。记录分析网关和 Meter 的 Pod UID 和重启次数，演练期间让客户端自行重连。`SELECT 1` 和元数据查询通常会跳过占位。
2. **发起一次计划切主。** 由 Redis 运维在一个健康 Sentinel 上执行一次 `scli "$REDIS_RELEASE-0" SENTINEL FAILOVER mymaster`，记下发起时间。用 `for i in 0 1 2; do scli "$REDIS_RELEASE-$i" SENTINEL GET-MASTER-ADDR-BY-NAME mymaster; done` 查看三个 Sentinel 的结果。待它们返回同一新主且与基线不同，记下新主的 Pod 名 `NEW_PRIMARY`。从发起切换时起按固定间隔串行提交探针，副本确认不足时可能短暂返回 503。
3. **确认网关恢复准入。** 通过分析网关执行 `bd-cli --server "$BD_CLI_SERVER" --agent --catalog "$TRINO_CATALOG" --execute "$PROBE_SQL"`。记录新主选出后提交的、第一笔返回预期结果且摘要无错误的查询，保留成功时间和真实后端 `queryId`。若独立测试组并发上限为 1，可另开终端在首条查询运行时提交第二条，应返回 429；等首条结束并释放占位后再提交，应成功。
4. **确认 Meter 写入并提交。** 在 Kafka 运维端以该 `queryId` 查找 Trino 完成事件。匹配 `metadata.queryId`（若有 `eventPayload` 包装则取其内层），从 `context.clientTags` 取网关追加的最后一个 `uqp.rg=…` 作为 `RG`，并确认 `statistics.cpuTime` 至少为 1 毫秒。记下该记录的主题、分区、offset `N`。用下面的命令在**新主**读取计量标记，再从 Kafka 运维机检查**原 Meter 消费组**。Broker 地址和组名取自该环境的 `uqp-production-settings`。

```bash
# NEW_PRIMARY 为新主 Pod 名；RG 和 QUERY_ID 来自本次探针，REDIS_DB 与应用 uri 一致
rcli "${NEW_PRIMARY:?}" -n "${REDIS_DB:-0}" GET "uqp:metered:{${RG:?}}:${QUERY_ID:?}"
kafka-consumer-groups.sh --bootstrap-server "${UQP_KAFKA_BOOTSTRAP_SERVERS:?}" \
  --command-config "${KAFKA_ADMIN_CLIENT_CONFIG:?}" --group "${UQP_KAFKA_GROUP_ID:?}" --describe
```

通过条件是新主返回 `1`，且该主题、该分区的 `CURRENT-OFFSET` 至少为 `N+1`。对照 Pod UID 和重启次数，确认原网关和 Meter 进程完成了自动重连。分别记录从发起切主到首笔成功准入、到首次同时满足两项计量条件的耗时。最后复跑 `check.py`，确认 `full_redundancy=true`，两个副本均已连上新主并结束全量同步。若查询已成功但计量标记或位点未到，检查 Meter 的 Redis 重试、完成事件和该分区积压，待两条业务链路均通过再放量。

2026-12-07 隔离环境实测了明文链路。暂停 Redis 主进程后，三个 Sentinel 按默认选举参数自动选出新主。切换前后分别通过同一分析网关查询 Trino 的 `tpch.tiny.lineitem`，两次查询均返回预期结果。新主上两笔查询的计量标记均为 `1`，原 Meter 消费组的提交位点从 1 推进到 2，网关和 Meter 进程均未重启。另一次演练中，两个副本都无法确认写入时，网关拒绝新准入，Meter 保留原位点。副本恢复后，Meter 继续消费，重复投递同一事件时用量只累计一次。

## Adapter 迁移

Chart 0.2.0 起把分析入口 DB Proxy、在线入口 DB Proxy 和 Spark Proxy 三组工作负载（`uqp-db-adapter-analytic`、`uqp-db-adapter-serving`、`uqp-spark-adapter`）由 StatefulSet 改为 Deployment。每条新查询在签发 `queryId` 时嵌入当前进程的 128 位 `bootId` 与 `groupSlug`，不依赖 Redis。查询进行中若客户端或 Gateway 切换实例，Gateway 直接通过该组的 Headless DNS 与 `/livez` 定位 `bootId` 对应的 Pod IP，取页、重试末页、取消都回到原执行进程；原 Pod 退出后返回 `410 ADAPTER_OWNER_GONE`。三个 Adapter Deployment 均采用 `maxSurge: 1, maxUnavailable: 0`（滚动排空期间短暂存在 `N+1` 副本连接余量），并配合 10 秒排空前 `/readyz` 宽限期（`UQP_PRE_DRAIN_GRACE_SEC=10`）与 Gateway 侧 8 秒新 `bootId` DNS 传播宽限期，避免滚动发布期间的提交抖动与误判 `410`。新旧 Adapter 镜像、Gateway 镜像和 Chart 版本应作为同一发布组合核验。

首次安装直接使用上面的 Helm 命令。从 0.1.0 迁移时为 Adapter 查询安排维护窗口。仅依靠 kube rollout 不能保留 JDBC 游标。

1. 记录 `helm history` 的旧 revision、旧镜像及完整 values。把支持 Deployment `bootId` 路由的新 Gateway 和 Adapter 镜像 digest 填入发布文件（无需修改 `uqp-redis-secret`）。暂缓 GitOps 自动同步。关闭三组的新提交，保留旧分页和取消入口，逐 Pod 核对 `activeQueries` 和 `cachedResultBytes` 已归零。
2. 缩容原三个 StatefulSet 并等待旧 Pod 全部退出。Headless Service、外部 Secret、PG 组记录继续供原命名空间使用。
3. 用全套 values 升级 Helm release，等待 Gateway 和所有 Adapter 就绪。对三个 Proxy 组分别提交多页查询，从第二个 Gateway 拉下一页并取消。确认旧 Pod 退出、查询归属和错误行为后恢复新提交。

```bash
# 已暂停新提交并确认在途查询全部排空
adapters=(uqp-db-adapter-analytic uqp-db-adapter-serving uqp-spark-adapter)
for app in "${adapters[@]}"; do
  kubectl --context "$CTX" -n "$NS" scale "statefulset/$app" --replicas=0
  kubectl --context "$CTX" -n "$NS" wait --for=delete pod -l "app=$app" --timeout=40m
done
```

旧 Pod 全部退出后，执行[同一份 values 验证、安装和升级](#同一份-values-验证安装和升级)中的发布命令。

Helm 连集群发布时需要在此命名空间读取 StatefulSet；发现旧控制器时还需列举 Pod，确认其已退出。离线 `helm template` 和 GitOps 渲染阶段看不到现场状态，由发布流程执行同样的排空检查。

跨此版本回退时同样先停新提交并排空，再把三个新版 Deployment 缩到 0，确认 Pod 退出，随后以 `helm rollback` 恢复 0.1.0 的 revision。部署工具和现场入口各只保留一个发布者，避免回退时新旧控制器同时接流量。GitOps 和手工清单发布按相同顺序操作。

2026-12-04 在独立 Kubernetes 1.36.1 集群用 Helm 4.3.2 验证了全新安装、升级、回滚和 0.1.0 ↔ 0.2.0 迁移。三个旧控制器有副本或有残留 Pod 时，升级按预期被拒绝。两个命名空间共检查九个 revision，每次都用真实 Parser 的 HTTP 接口解析出 `sales.orders`。其余七个工作负载在该集群验证了资源规格；生产连通性由放量前的五引擎探针覆盖。Helm 3.22.1 与 4.3.2 均通过本地打包和渲染回归。

另一次运行时验收使用三个真实 Gateway、两个 Proxy 组共三个 DB Proxy（`uqp-db-adapter`）实例和 MySQL 8.4（零 Redis 依赖）。冷启动的 Gateway 通过 `queryId` 内的 `bootId` 与 Headless `/livez` 发现，能够完成 320 行、7 页、约 5 MiB 的既有查询。替换原 Adapter 后，该查询返回 `410 ADAPTER_OWNER_GONE`，另一组继续取页。所有已接纳 SQL 各只执行一次，同页、末页重取以及跨 Gateway 取消也通过。该测试用隔离 Docker DNS 模拟 Headless Service。[复现脚本](tests/real_adapter_owner.py)

## 从源码构建

在干净的工作目录构建，构建脚本会使用该目录的 `target/image-context` 和本地镜像标签文件。构建环境需要 Bash 和 Docker。以下命令从项目根目录生成供分析/在线网关、三个 Proxy 组（Adapter）、Console、解析器和计量器使用的五个镜像。

```bash
release_tag='uqp-rc-20261203'
./uqp-platform/deploy/k8s-local/scripts/build.sh --only gateway,adapter,console,meter,parser --tag "$release_tag"
```

独立发布 bd-cli 时，可用 JDK 25 和 Maven 在干净源码目录构建。下面的命令生成 `uqp-platform/bd-cli/target/bd-cli-1.0.0-SNAPSHOT.jar`，客户端通过 `BD_CLI_CA_FILE` 选用本环境 CA。

```bash
mvn -B -f uqp-platform/pom.xml -pl bd-cli -am clean package
```

发布平台将镜像推至目标 registry 后，在发布参数中填入该仓库返回的镜像摘要。本地 Docker image ID 用于识别本机验收版本。

## 构建并移交发行包

从源码制作发行包需要 Python 3.12+、Git、Bash 和支持 `linux/amd64` 平台选择的 Docker Engine。本地验证使用 Docker Engine 29.9.3、Corretto 25 和 Maven 3.9.9。首次从空缓存构建时需要能够下载项目锁定的基础镜像、Maven 和 Python 依赖。发布测试使用隔离的夹具。生产 PostgreSQL、Redis 和 Kafka 凭据只在部署和验收时提供；尤其不要将使用 `flushDB()` 的配额测试连接到业务 Redis。

以下步骤供发布团队使用。离线交付目录以一个已经核验的 `artifacts/` 存放 UQP 镜像包、CLI 和原始发布清单。两份 Chart、Redis 服务端 values、巡检、拓扑 SQL、验收工具及 Redis 镜像包放在它的上一级。构建机使用 Bash、Git、Helm、Python 3.12+、Docker 以及 GNU `sha256sum`。选择未使用的本地镜像标签，在仓库根目录指定发布提交 `REV`、标签 `RELEASE_TAG` 与尚不存在的绝对目录 `DELIVERY`。

```bash
set -euo pipefail
: "${REV:?发布提交或标签}" "${RELEASE_TAG:?镜像标签}" "${DELIVERY:?新的交付目录绝对路径}"
[[ "$DELIVERY" = /* ]]
mkdir "$DELIVERY"
commit=$(git rev-parse --verify "$REV^{commit}")
sources=$(mktemp -d)
trap 'rm -rf -- "$sources"' EXIT
git archive "$commit:uqp-platform/deploy" | tar -xf - -C "$sources"
prod="$sources/k8s-production"
redis="$sources/examples/redis-sentinel"
python3 "$prod/release.py" build --repo "$PWD" --rev "$commit" --tag "$RELEASE_TAG" \
  --output "$DELIVERY/artifacts" --save-images
python3 "$prod/release.py" verify "$DELIVERY/artifacts"
```

在同一个 Bash 会话继续。Redis 使用服务端 values 锁定的镜像，单独留存 linux/amd64 副本。五个 UQP 服务的 `images.tar` 由上一步生成。启用归档或其他可选组件时，现场还需预先镜像相应工作负载。

```bash
git archive --format=tar.gz --prefix=source/ --output="$DELIVERY/source.tar.gz" "$commit"
helm package "$prod/chart" -d "$DELIVERY"
helm package "$redis" -d "$DELIVERY"
cp "$redis/values-production.yaml" "$redis/check.py" "$prod/bootstrap-topology.sql" \
   "$prod/release.py" "$prod/verify_engines.py" "$prod/engine-probes.example.json" "$DELIVERY/"
redis_source=$(awk '$1 == "image:" {print $2}' "$redis/values-production.yaml")
[[ "$redis_source" == *@sha256:* ]]
docker pull --platform linux/amd64 "$redis_source"
docker tag "$redis_source" "uqp-redis-transfer:$RELEASE_TAG"
docker image save --platform linux/amd64 -o "$DELIVERY/redis-image.tar" "uqp-redis-transfer:$RELEASE_TAG"
(
  cd "$DELIVERY"
  sha256sum artifacts/SHA256SUMS source.tar.gz ./*.tgz values-production.yaml check.py bootstrap-topology.sql \
    release.py verify_engines.py engine-probes.example.json redis-image.tar > DELIVERY-SHA256SUMS
  sha256sum DELIVERY-SHA256SUMS
)
```

随包的 `source.tar.gz` 保存本次发布提交的源码和全部运行手册。通过独立可信渠道发送最后一行的 SHA-256 摘要。内网接收方在交付包根目录执行下列命令，现场通过环境变量提供可信摘要、镜像标签和目标仓库。先核验外层部署物与内层清单，再用交付的 `release.py` 验证原始 UQP 发行包。用现场有权限的账户登录内网镜像仓库后导入并推送。

```bash
set -euo pipefail
: "${DELIVERY_SHA256:?交付摘要}" "${RELEASE_TAG:?镜像标签}" "${REGISTRY:?内网仓库含项目路径}"
printf '%s  DELIVERY-SHA256SUMS\n' "$DELIVERY_SHA256" | sha256sum -c -
sha256sum -c DELIVERY-SHA256SUMS
python3 ./release.py verify ./artifacts
tar -xzf source.tar.gz
docker image load -i ./artifacts/images.tar
docker image load -i ./redis-image.tar
for image in uqp-gateway uqp-console uqp-adapter uqp-sql-parser uqp-usage-meter; do
  docker tag "$image:$RELEASE_TAG" "$REGISTRY/$image:$RELEASE_TAG"
  docker push "$REGISTRY/$image:$RELEASE_TAG"
done
docker tag "uqp-redis-transfer:$RELEASE_TAG" "$REGISTRY/redis:$RELEASE_TAG"
docker push "$REGISTRY/redis:$RELEASE_TAG"
```

把各次推送返回的仓库 digest 填入对应配置。五个 UQP 镜像填入现场 `release.yaml`。将 `values-production.yaml` 复制到交付目录外的现场文件，在其中把 `image` 改成内网 Redis 的 `仓库/redis@sha256:…`，令 `SERVER_VALUES` 指向此文件的绝对路径。确认集群节点能以现场凭据拉取这些镜像。保留已核验的交付原件。离线阅读本手册使用 `source/uqp-platform/deploy/k8s-production/README.md`，Redis 专册在 `source/docs/redis-sentinel-production.md`。保持 Shell 工作目录为交付包根目录，依次执行 [Redis 建主](../../../docs/redis-sentinel-production.md#安装-redis-与建立首个主库)、[UQP 发布](#同一份-values-验证安装和升级)和[拓扑初始化](#首次接入的元数据)。五引擎探针使用同目录的 `verify_engines.py`、现场 `engine-probes.json` 和 `--cli ./artifacts/bd-cli.jar`。

### 已部署环境的只读检查

在部署及配置完成后，从获准访问入口的终端使用正式发布的 CLI。通过环境管理工具注入授权的 `BD_CLI_TOKEN` 和生产 CA 文件路径 `BD_CLI_CA_FILE`。将 `UQP_GATEWAY_HOST` 设为实际网关主机名及端口，`UQP_SMOKE_CATALOG` 设为该账号获准的数据源 catalog，在线入口使用 `c<cid>`。以下调用通过 HTTPS 提交只读 SQL，预期退出码为 0，标准输出仅一行 `1`。

```sh
: "${BD_CLI_TOKEN:?missing access token}" "${BD_CLI_CA_FILE:?missing CA file}"
java -jar artifacts/bd-cli.jar \
  --server "https://${UQP_GATEWAY_HOST:?missing gateway host}" \
  --catalog "${UQP_SMOKE_CATALOG:?missing authorized catalog}" \
  --read-only --client-tags release-smoke --output-format TSV --execute 'SELECT 1'
```

### 五种引擎的端到端验收

在能访问**分析网关**的客户端设置 `BD_CLI_SERVER`、`BD_CLI_TOKEN` 和信任网关证书的 `BD_CLI_CA_FILE`。将 `engine-probes.example.json` 复制成环境自己的 `engine-probes.json`，为每种引擎选一个已授权的目录、一条读取稳定小表的 SQL 和预期的一行 JSON。选用固定记录，避免使用不断变化的业务总量。Spark Engine 使用 Iceberg 时，请选 Hive Metastore 中登记的真实 Iceberg 表，以覆盖其对 S3 文件的读取。

```sh
python verify_engines.py engine-probes.json --cli /opt/uqp/bd-cli.jar
```

已安装 `bd-cli` 时可省略 `--cli`。脚本只需要 Python 标准库；凭据由 CLI 从运行环境读取。它向同一网关执行一次 `SHOW CATALOGS`，核对每个目录的 `Engine`，再用只读 Agent 模式查询五个真实后端。标准输出是一份 JSON 报告，包含各引擎的目录、查询 ID 和结果。任何目录缺失、类型错误、查询失败、超时、截断或结果不符都会返回非零退出码，其他可用引擎仍会接受检查。目录查询失败则整次验收失败。运行不需要 kubectl 或集群管理权限。

2026-12-04 在隔离的本地环境用发布构建分别连接了以下五种引擎。现场验收应使用上面的脚本覆盖生产入口、租户授权和实际目录。

| 引擎 | 已验证的行为 |
| --- | --- |
| Doris 4.1.3 | 两台 Gateway 交替取页，9 个数据页返回 0 到 999999 共 100 万个整数。逐行连续，总和为 499999500000。Redis 7 中该查询的一条归属记录占 208 字节。另用 320 行、每行 16 KiB 的结果验证了末页重试。 |
| MySQL 8.4 | Redis 停机后，新启动的 Gateway 取完原查询的 7 页。新查询被拒绝，数据库执行次数为 0。原 Adapter 被替换后，旧查询返回 410。[故障验收与复现](#adapter-迁移) |
| ClickHouse 26.8.52.10 | 两台 Gateway 交替取回 320 行、约 5 MiB 的结果，共 6 页。逐页校验内容哈希，并重复取回末页。 |
| Spark Connect 4.3.0 | 扫描与 shuffle 查询均完成，Driver 在线时 Kafka 与 Iceberg 的 executor CPU 总值与原生任务事件相符。当前复现脚本通过查询 ID 与 Adapter `/livez` 核对查询归属。[实测读数与复现步骤](../usage-archive/README.md#spark-connect-在线-stage-cpu) |
| Trino 484 | 在线入口的原生 Trino 查询返回 1536 行。关闭 Redis 后，冷启动的 Gateway 取完剩余 1409 行；随后新提交的 `SELECT 73` 也跨 Gateway 取回了 73。使用原生查询 ID，归属 Redis 的读取次数为 0。 |

## 离线渲染

首次安装可使用示例中的独立命名空间 `uqp-prod`。从本地演示集群迁移时，先在新的命名空间部署生产应用，验证外部依赖与业务查询后，再切换入口流量。直接对同名开发工作负载做 server-side apply 会合并其已有配置，可能使同一环境变量同时含有 `value` 和 `valueFrom`，Kubernetes 会拒绝更新。已有生产部署正常沿用原命名空间。

在本目录使用 Python 3.10+ 和 PyYAML 6。将 `release.example.json` 复制为环境自己的 `release.json`，填写目标命名空间和五个发布镜像的完整 registry 路径及真实 SHA-256 摘要。注册表域名使用 FQDN 或显式端口。私有注册表拉取凭据需配置到命名空间的默认 ServiceAccount。网关经过可信反向代理时，可在发布文件中增加 `trustedProxyCidrs`，分别填写 `analytic`、`serving` 的代理 CIDR 数组；直连时省略。

```shell
python -B render.py release.json --output manifests.yaml
python -B -m unittest discover -s . -p test_render.py -v
```

命令仅访问本地文件。示例中的 `<digest>`、缺少的镜像、浮动标签和 `0.0.0.0/0` 代理信任范围均会使渲染失败。输出供 GitOps 或发布平台审核。容器默认采用生产级 CPU/内存配额（内存 requests 等于 limits）与固定百分比 `JAVA_TOOL_OPTIONS`，可通过 `resources` 和 `jvmOptions` 按工作负载覆盖。

## 副本与维护

八个工作负载均默认运行两个副本。可在发布文件的 `replicas` 对象里只写需要覆盖的工作负载名与正整数，例如 `{"uqp-gateway": 3, "uqp-spark-adapter": 1}`。完整名称见 `release.example.json`。每个应用按主机名优先分散 Pod，跨主机容错需要至少两个可调度节点和足够资源。两个及以上副本各自拥有 `maxUnavailable: 1` 的 PodDisruptionBudget，用于限制节点维护等自愿驱逐。单副本部署须为节点维护安排停机窗口。将副本数降到 1 时，GitOps 同步应一并清理旧预算。

DB Proxy（`uqp-db-adapter`）扩容会增加后端可能打开的 JDBC 连接数。DB Proxy 和 Spark Proxy 的单实例并发上限按实例生效，扩容前需核对后端容量。新请求可分配给健康实例，已提交的查询仍在原 Pod 上执行和取页，缩容前应排空对应实例。

计量器副本共用同一 `UQP_KAFKA_GROUP_ID`。Kafka 按分区分派工作，多出的副本可在故障后接手。增加计量吞吐前需核对主题分区数，共享的客户端配置中应省略 `group.instance.id`，以便每个副本获得独立成员身份。

五种引擎的输入、输出和计算量由独立归档 CronJob 写入 Iceberg。若要补回 Kafka 漏投，请为 Trino、所有 Adapter 和 S3 收据入口配置独立投递。三个 Adapter 工作负载均读取收据 URL、CA 和令牌；可选的 `UQP_JDBC_RESOURCE_TRACE_ENABLED` 只传入两类 DB Proxy（分析/在线 `uqp-db-adapter`），由现场决定是否启用 Doris/MySQL 审计关联。在线 Meter 可通过 `uqp-production-settings.UQP_KAFKA_TOPICS` 增加受限恢复主题。[用量归档和引擎指标补录手册](../usage-archive/README.md)

计量器的 `/readyz` 要求实例已加入消费组、组协调器已应答订阅主题的只读位点查询，且 Redis 已应答 `PING`。已入组的空闲副本也可以就绪。Kafka 使用本消费组和主题的查询权限，Redis 账号需要 `PING` 权限。消费线程在轮询间隙检查，两次检查至少间隔 10 秒，Kafka 查询超时 2 秒，Redis 连接和读超时各 2 秒。HTTP 探针直接读最近的结果；初次检查、任一检查失败或结果已超过 90 秒时返回 503。批处理和重试退避可能推迟下一次检查。`/livez` 继续报告消费循环是否存活。

计量器的 `uqp_usage_meter_lag_seconds` 表示本实例最近一次处理的事件年龄。初次启动或空轮询后显示 0，Kafka 不可达时也可能显示 0。监控应另采集业务消费组各分区的已提交位点与日志末位点。排查时使用有查看位点权限的运维账号：

```shell
kafka-consumer-groups.sh --bootstrap-server "$UQP_KAFKA_BOOTSTRAP_SERVERS" --command-config "$KAFKA_ADMIN_CLIENT_CONFIG" --group "$UQP_KAFKA_GROUP_ID" --describe
```

## 配置输入

在目标命名空间预先提供以下对象。Pod 用显式 key 引用读取所需配置。变更环境变量、网关静态配置或 Kafka 客户端属性后，发布平台应滚动更新相应工作负载。

| `uqp-production-settings` ConfigMap 的键 | 值和使用者 |
| --- | --- |
| `UQP_DB_URL`、`UQP_DB_USER` | 分析网关和 Console 共用的 PostgreSQL 配置库 JDBC URL 与角色；首次启动需能执行各自的 Flyway 迁移。按数据库要求配置 TLS 信任及连接/读超时。 |
| `UQP_SSO_INTROSPECT_URL`、`UQP_SSO_AUDIENCE`、`UQP_HR_URL`、`UQP_AUTHZ_URL` | 企业 SSO introspection 完整地址和 audience、HR 与权限中心的基础地址。企业 HTTPS 证书链应受对应 Java 客户端信任。 |
| `UQP_CONSOLE_ADMINS`、`UQP_CONSOLE_SIGN_KID`、`UQP_FORWARD_SIGN_KID` | 用逗号分隔的平台管理员账号、Console 签发私钥版本、分析网关与在线网关的转发私钥版本。 |
| `UQP_DEFAULT_TRINO_DATASOURCE`、`UQP_USAGE_DAY_OFFSET` | 已登记的默认 Trino 数据源 CID、网关/Console/计量器共用的自然日偏移。 |
| `UQP_KAFKA_BOOTSTRAP_SERVERS`、`UQP_KAFKA_GROUP_ID` | broker 列表和环境专属计量消费组。准备审计主题 `uqp-audit-gateway`、`uqp-audit-trino`、`uqp-audit-adapter`。外部 Trino 需要产生约定格式的完成事件。 |
| `DB_ANALYTIC_GROUP_NAME`、`DB_ANALYTIC_GROUP_SLUG`、`DB_SERVING_GROUP_NAME`、`DB_SERVING_GROUP_SLUG`、`SPARK_GROUP_NAME`、`SPARK_GROUP_SLUG` | 三个 Proxy 组的真实名称与全局唯一的小写字母数字 slug，必须与配置库记录相同。 |
| `UQP_SPARK_CONNECT_URL` | Spark Engine 的 Connect 地址，TLS 连接使用驱动支持的 `sc://host:port/;use_ssl=true` 格式。 |
| `UQP_SPARK_CA_FILE`（可选） | Spark Connect TLS 默认使用 JVM 信任库。使用私有 CA 时，在 `uqp-production-settings` 设置 `/etc/uqp/ca/ca.crt`，将签发 CA 的 PEM 证书放入 `uqp-ca-bundle` 的 `ca.crt`。此时 Spark 连接只信任该文件中的 CA，URL 主机名应与服务证书的 SAN 匹配。更新 CA 后，排空并滚动重启 `uqp-spark-adapter` Deployment。 |

| 同一命名空间内的已有对象 | 键或文件 |
| --- | --- |
| Secret `uqp-postgres-secret`、`uqp-redis-secret` | PG 使用 `password`。Redis 应用凭据供共享及专属分析网关和 Meter 使用，按 [Redis 凭据表](../../../docs/redis-sentinel-production.md#准备资源和凭据)填写。 |
| ConfigMap `uqp-redis-ca`（启用 Redis TLS 时） | `ca.crt` 供分析网关与 Meter 校验 Redis 数据和 Sentinel 端点证书。 |
| Secret `uqp-console-trino-rg` | `url`、`user`、`password`，连接已建表的 Trino 原生资源组库（承载 Trino Engine 保护上限）。目标 Trino Engine 需使用该原生资源组库。 |
| Secret `uqp-gateway-tls`、`uqp-console-tls` | 网关使用合并 PEM `server.pem`；Console 使用 `tls.crt`、`tls.key`。证书 SAN 应覆盖实际客户端名称及内部调用所用的 `uqp-gateway.<namespace>.svc`、`uqp-console.<namespace>.svc`。 |
| ConfigMap `uqp-ca-bundle` | `ca.crt` 为内部 HTTPS 调用的信任 CA。 |
| Secret `uqp-forward-sign-private`、`uqp-forward-sign-public`、`uqp-console-sign-private`、`uqp-console-sign-public` | 活跃私钥 `<kid>.key`、对应公钥 `<kid>.pem`，轮换期保留仍在使用的验证公钥。外部 Trino 同样需要网关转发验签公钥。 |
| Secret `uqp-console-master-key` | `active-version` 填正整数（如 `2`），及所需版本的 `v<N>.key`，每个密钥文件为 Base64 编码的 32 字节 AES 密钥。 |
| Secret `uqp-serving-hmac`、`uqp-scs-token`、`uqp-internal-tokens` | 分别提供 `key`、`token`、`serving` 与 `adapter`。在线网关（`uqp-gateway-serving`）与 DB Proxy（`uqp-db-adapter`）分别只挂载自己的内部 token。 |
| Secret `uqp-kafka-gateway`、`uqp-kafka-adapter`、`uqp-kafka-meter` | 各自的 `client.properties` 与采用的 truststore/keystore 文件，整个 Secret 挂载到 `/etc/uqp/kafka`。按角色配置 Kafka TLS/SASL 和主题权限。网关通过 `uqp.kafka.client-config-file` 读取，Adapter 与计量器通过 `UQP_KAFKA_CLIENT_CONFIG_FILE` 读取。 |

## 首次接入的元数据

Console 完成 Flyway 迁移后，由数据库发布流程在该环境的配置库执行 `bootstrap-topology.sql`。以下命令从源码的本手册目录或离线交付包根目录执行。脚本登记一个 Spark Engine 及三个 Proxy 组。先在发布环境导出下列变量，六个组名称和 slug 直接使用 `uqp-production-settings` 的同名值。`UQP_NAMESPACE` 取发布清单的命名空间，`UQP_CLUSTER_DOMAIN` 取集群 DNS 域（通常为 `cluster.local`），`UQP_SPARK_POOL_NAME` 取真实 Spark Engine 名称，`UQP_SPARK_POOL_INITIAL_CONCURRENCY` 是该 Spark Engine 初始总并发上限，0 表示不限。

在能访问配置库的发布机上，使用 Bash 和 PostgreSQL 的 psql 客户端。设置 `PGSERVICE` 指向本站的 libpq 服务配置，选择与 Console 相同的数据库及 schema，并通过服务配置和受限的密码文件提供 TLS 与认证。数据库发布角色需能读取、插入、锁定下面两张表，并能创建临时表。

```shell
: "${PGSERVICE:?}"
psql -X --no-password \
  -v "namespace=${UQP_NAMESPACE:?}" -v "cluster_domain=${UQP_CLUSTER_DOMAIN:?}" \
  -v "db_analytic_name=${DB_ANALYTIC_GROUP_NAME:?}" -v "db_analytic_slug=${DB_ANALYTIC_GROUP_SLUG:?}" \
  -v "db_serving_name=${DB_SERVING_GROUP_NAME:?}" -v "db_serving_slug=${DB_SERVING_GROUP_SLUG:?}" \
  -v "spark_name=${SPARK_GROUP_NAME:?}" -v "spark_slug=${SPARK_GROUP_SLUG:?}" \
  -v "spark_pool=${UQP_SPARK_POOL_NAME:?}" -v "initial_pool_concurrency=${UQP_SPARK_POOL_INITIAL_CONCURRENCY:?}" \
  -f bootstrap-topology.sql
```

| `uqp_adapter_group.kind / entry` | `stateful_set` 及 Headless Service 名称 | `spark_pool` |
| --- | --- | --- |
| `DB / analytic` | `uqp-db-adapter-analytic` | NULL |
| `DB / serving` | `uqp-db-adapter-serving` | NULL |
| `SPARK / analytic` | `uqp-spark-adapter` | `UQP_SPARK_POOL_NAME` |

新组使用 `<Service>.<namespace>.svc.<cluster-domain>`、业务端口 8080 和初始策略 `ROUND_ROBIN`。重复执行会补齐缺失记录，并保留在 Console 调整过的调度策略和 Spark Engine 并发上限。已有名称、slug、服务、分析入口 Spark Engine 归属或部署身份发生冲突时，事务整体回滚；核对配置库和发布参数后再运行。并发发布或管理写入会短暂互斥；锁等待超时可重试。

通过 Console 的管理入口登记真实 Trino Engine 与 Trino 路由组、默认 Trino CID 及 catalog、租户允许清单与默认资源组、业务库数据源及其加密凭据，并可继续维护 Spark Engine。配置入口允许网段；在线入口调用还需有效的 `SERVING` 服务账号和在线服务数据源授权。对应元数据生效后应分别通过真实业务表查询验证执行、翻页与完成计量。

生产在线网关（`uqp-gateway-serving`）启用 `uqp.serving.trino-protocol.require-single-coordinator=true`。标准 Trino 协议跨副本取页要求在线入口 Trino 数据源共用一个协调器 URL，可使用多个指向该 URL 的 Trino Engine 名称。该地址也须稳定指向持有这些查询的协调器。多个地址会使新的标准协议 Trino 查询返回 `MULTIPLE_SERVING_TRINO_COORDINATORS`。更换协调器地址前先停止接收这类新查询，待旧查询取完结果或取消，再切换配置。

## Adapter 监控

两个 DB Proxy 组（分析/在线入口）和 Spark Proxy 组都在 Pod 的 `metrics` 端口提供 `http://<pod-ip>:8090/metrics`。配置 Prometheus 按 Pod 发现目标，读取 `prometheus.io/scrape`、`prometheus.io/path` 和 `prometheus.io/port` 注解。入站策略仅允许带 `uqp.io/monitoring-client=true` 标签的命名空间访问 8090。Headless Service 的 8080 供对应网关提交、取页和取消查询，Kubernetes 探针也通过 8080 检查 `/readyz`。

| 指标 | 按 Pod 观察的含义 |
| --- | --- |
| `uqp_adapter_cached_result_bytes`、`uqp_adapter_result_cache_max_bytes` | 已缓存的结果字节数及接纳新查询的门槛，含待取行和供客户端重试的最近一页。 |
| `uqp_adapter_running_queries` | 已进入执行驱动且尚未返回的查询数。 |
| `uqp_adapter_draining` | 1 表示实例正在排空，0 表示正常接收查询。 |
| `uqp_adapter_rejected_total` | 因容量不足返回 `ADAPTER_FULL`（HTTP 429）的累计次数。`reason="concurrency"` 表示未取得并发名额，`reason="result_cache"` 表示结果缓存达到门槛。 |
| `uqp_audit_dropped_total{source="adapter"}` | 本进程累计丢失的审计记录数，与 `/readyz` 的 `droppedAuditRecords` 对应。按增量告警，发现丢失时用查询引擎记录核对计量。 |

运行数和拒单数按实例统计。Spark Proxy（`uqp-spark-adapter`）连接本组配置的 Spark Engine，结果缓存达到门槛时也可能在查询数据源凭证之前拒单。按 Pod 排查可直接定位需要处理的实例。

## 网络与缓存

NetworkPolicy 要求集群 CNI 支持并执行策略。按调用来源为命名空间设置 `uqp.io/analytic-client=true`、`uqp.io/serving-client=true` 或 `uqp.io/console-client=true`。监控命名空间使用 `uqp.io/monitoring-client=true`。这些标签授权该命名空间的 Pod 访问相应 Service，仅授予运维管控的命名空间。Kubernetes 入站策略会合并，同一工作负载已有的宽泛放行策略也应一并核对。外部流量通过已授权命名空间内的入口或代理进入；服务保持 ClusterIP。

主查询网关（`uqp-gateway`）可访问 SQL 解析器、DB Proxy、Spark Proxy 与同命名空间自建 Redis Sentinel（6379/26379）；在线网关（若启用）可访问在线入口 DB Proxy。DB Proxy、可选在线网关和已授权的管理客户端可连接 Console。应用清单限定入站来源；外部 PostgreSQL、Kafka、Spark、Trino、企业服务、自建 Redis Sentinel 节点间与 DNS 的出站放行由环境网络策略负责。

每个在线网关（`uqp-gateway-serving`）Pod 独享一个 64 MiB `emptyDir`，同一 Pod 内进程重启可复用最近一次快照。新 Pod 首次启动依赖 Console 返回有效快照。运行中的实例可继续使用已加载的快照，Pod 替换后需要重新拉取。

Console 返回 304 时只刷新运行中实例的快照年龄。进程离线重启后，快照年龄从最后一次完整写入缓存时算起。磁盘写入失败时，网关立即使用本次有效配置，下一轮不带 `If-None-Match` 重试下载完整快照。

已启用在线入口 JSON 异步接口的部署，升级前须先排空使用旧查询号和游标的请求。新版签名绑定提交查询的服务账号，同一账号更换 JWT 后仍可继续取页或取消。

每个 Adapter 实例按待取行和可重取的最近一页估算 JSON 字节数。初始门槛为 JVM 最大堆的 1/8，可在对应 Deployment 的 Adapter 容器环境变量 `UQP_RESULT_CACHE_MAX_BYTES` 中设置正整数字节数。查看 `/readyz` 的 `cachedResultBytes` 和 `resultCacheMaxBytes` 可核对占用和门槛。达到门槛时，新提交返回 HTTP 429 和 `Retry-After`，已有查询仍可取页、发心跳或取消。已接纳查询可以继续产生结果，JVM 对象、驱动和在途响应也会占用额外内存，Pod 内存预算应按实测留出余量。
