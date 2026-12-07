# UQP 生产应用清单

首次上线按[生产部署与企业接入手册](../../../docs/production-deployment.md)准备公共 PostgreSQL 与 Kafka、部署同命名空间自建零 PVC Redis Sentinel（[redis-sentinel](../examples/redis-sentinel)）、对接企业权限与租户，并完成灰度验收。本目录提供应用清单、拓扑初始化和运维脚本。

从 `k8s-local/apps` 读取工作负载和 Service，渲染网关、Console、DB Proxy（`uqp-db-adapter`）、Spark Proxy（`uqp-spark-adapter`）、解析器、计量器以及相应的入站 NetworkPolicy。PostgreSQL、Kafka、Trino、Spark Connect、企业身份服务和生产命名空间由外部环境提供；Redis 默认通过本仓库 [redis-sentinel](../examples/redis-sentinel) Chart 在同命名空间自建（1 主 2 从 + 3 Sentinel，零 PVC，亦兼容外部托管固定地址 Redis）。

## Helm 发布

从本目录使用 [UQP Chart](chart) 将 8 个 Deployment 装进已有命名空间。默认每个工作负载 2 个副本。三个 Proxy 组（`uqp-db-adapter-analytic`、`uqp-db-adapter-serving`、`uqp-spark-adapter`）各有一个 Headless Service，供网关发现各组实例。每个命名空间部署一份 UQP release。发布前由运维团队准备好[配置、证书和凭据](#配置输入)，将私库拉取权限交给工作负载，并为实际入口和监控设置[允许访问的命名空间标签](#网络与缓存)。

复制 `release.example.json` 为 `release.json`，填入目标命名空间和五个镜像在生产 registry 中的真实 digest。该 JSON 可直接作为 Helm values 使用。以下示例将完整配置保存在这一个文件中。如果将环境覆盖项放在第二份文件，每次 lint、template、安装和升级都传入同一套有序参数，例如 `-f release.json -f site.yaml`。漏传第二份文件会使其中的归档开关等设置回到默认值。命令中的 `CTX` 是目标 Kubernetes context，`NS` 与发布文件的 `namespace` 一致。首次安装期间保持业务入口关闭。

```bash
: "${CTX:?目标集群 context}" "${NS:?目标命名空间}"
helm lint ./chart -n "$NS" -f release.json
helm template uqp ./chart -n "$NS" -f release.json |
  kubectl --context "$CTX" -n "$NS" apply --dry-run=server -f -
helm upgrade --install uqp ./chart --kube-context "$CTX" -n "$NS" -f release.json
kubectl --context "$CTX" -n "$NS" rollout status deployment/uqp-console --timeout=10m
```

Console 完成迁移后，执行[首次拓扑初始化](#首次接入的元数据)，登记租户、凭据和数据源。逐个确认 Deployment 的 rollout，再运行[五引擎探针](#五种引擎的端到端验收)。首次发布命令返回只表示 Kubernetes 接受了此次 release。

| 现场配置 | Helm values |
|---|---|
| 副本、容器资源与 JVM | `replicas.<工作负载名>`、`resources.<工作负载名>.requests` / `limits` 与 `jvmOptions.<JVM 工作负载名>`。副本数至少为 1；2 个及以上副本生成 PDB。生产默认按固定堆比例（`InitialRAMPercentage=MaxRAMPercentage`，Guaranteed 内存）配置。 |
| 私有仓库和上游代理 | `imagePullSecrets` 填同命名空间的 Secret 名称列表。`trustedProxyCidrs.analytic` 和 `.serving` 各自只填实际可信代理网段。 |
| 历史用量 | 默认关闭。设置 `archive.enabled: true` 和 `archive.image` 的完整 digest，启用 UQP 归档 CronJob。默认每五分钟消费公共 Kafka，批量提交 Iceberg；归档使用独立的持久 checkpoint。 |
| 可选的 Spark executor CPU | 在已启用的归档作业上设置 `archive.stageCPU.enabled: true`。租户 Driver 启用 listener，归档设置中提供 `UQP_STAGE_CPU_TABLE` 及独立的 `UQP_STAGE_CPU_CHECKPOINT`。[Driver 和归档接入](../usage-archive/README.md#spark-connect-在线-stage-cpu) |

Chart 0.3.0 支持原生 Redis Sentinel。使用这版 Gateway、Adapter 和 Meter 镜像，将 [Sentinel 客户端配置](redis-sentinel.example.yaml) 作为最后一份 values 同时传给 lint、template 和 upgrade。把三个 Pod 域名改为现场域名，保留 `redisRequireReplicaAck: true`。服务端安装、从现有 Redis 迁移及全量重建流程见[无 PVC Sentinel 运行手册](../../../docs/redis-sentinel-production.md)。

归档默认引用已有的 ConfigMap `uqp-usage-archive-settings` 和 Secret `uqp-usage-archive-config`、`uqp-usage-archive-s3`。ConfigMap 提供 `ARCHIVE_SOURCE_ID`、`ARCHIVE_TABLE`、`ARCHIVE_BROKERS`、`ARCHIVE_CHECKPOINT`。两个 Secret 分别提供 Spark/Kafka 客户端配置和 S3 凭据。归档表和 checkpoint 使用环境自己的 HMS 与 S3。[归档镜像、权限与存储设置](../usage-archive/README.md)

从曾同时消费 Kafka 和 S3 收据的旧 CronJob 切换时，先停止新增收据，让旧作业处理完积压，暂停调度并等活动 Job 退出。保留旧 checkpoint，在原 `ARCHIVE_SOURCE_ID` 和历史表上为 Kafka 单源任务分配新的 `ARCHIVE_CHECKPOINT`。新作业从 Kafka 仍保留的记录重放，Iceberg 按查询键去重；切换前核对主题保留期覆盖尚未归档的记录。沿用旧双源 checkpoint 会触发来源校验并使作业退出。使用引擎原生指标补录的部署可继续在归档 ConfigMap 指定 `UQP_ARCHIVE_PROFILE_PLAN`。

升级前保留上一版的完整 values，按生产手册排空将被替换的 Adapter，确认旧版二进制兼容已执行的 PG 迁移。以下命令使用同一 release 和命名空间。超时按现场排空和拉镜像的时间调整。回滚前通过 history 选取已验收的 revision；外部 Secret、PG 数据和 Kafka/Iceberg checkpoint 由各自的发布或恢复流程管理。

```bash
helm upgrade uqp ./chart --kube-context "$CTX" -n "$NS" -f release.json --wait --timeout 40m
helm history uqp --kube-context "$CTX" -n "$NS"
# 需要回退时，将 REV 设为已验收的 revision
helm rollback uqp "${REV:?已验收的 revision}" --kube-context "$CTX" -n "$NS" --wait --timeout 40m
```

离线交付可在发布机执行 `helm package ./chart`，将生成的 `.tgz` 与实际镜像摘要一起移交。安装和升级命令中的 `./chart` 可直接换成该归档路径。

Chart 包中已包含基础对象，安装现场只需 Helm 和集群访问权限。维护方修改原有生产清单后，在本目录执行 `python chart/generate_core.py` 更新随包对象。CI 会重新生成并比对清单，同时检查 Helm 打包后的渲染结果。

已通过 kubectl 或 GitOps 管理同名资源的环境，应先确定由哪个工具负责发布。迁移演练可在独立命名空间部署，使用隔离的配置库、Redis、Kafka 主题和归档 checkpoint 验证。生产切换前排空旧查询，保留可回退的入口和路由。采用 Argo CD 渲染 Chart 的环境，通过 Git 回退 values 和 Chart 版本、由 Argo CD 同步。现有清单发布流程见[离线渲染](#离线渲染)。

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
helm upgrade uqp ./chart --kube-context "$CTX" -n "$NS" -f release.json --wait --timeout 40m
```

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

发布入口要求 Python 3.12+、Git、Bash 和支持 `linux/amd64` 平台选择及 OCI 归档的 Docker Engine。本地验证使用 Docker Engine 29.9.3、Corretto 25 和 Maven 3.9.9。首次从空缓存构建时需要能够下载项目锁定的基础镜像、Maven 和 Python 依赖。发布测试使用隔离的夹具。生产 PostgreSQL、Redis 和 Kafka 凭据只在部署和验收时提供；尤其不要将使用 `flushDB()` 的配额测试连接到业务 Redis。

先检出发行提交。在空的 Docker 标签和输出目录上，从仓库根目录运行以下命令。`--rev` 指定的提交树是实际构建输入；工作区未提交文件、`target/` 和 `.generated/` 不参与构建。有本机 Maven 缓存时可加 `--seed-cache uqp-m2-cache` 复用第三方依赖。

```sh
python uqp-platform/deploy/k8s-production/release.py build \
  --repo . --rev release/uqp-20261203.2 --tag uqp-20261203.2 \
  --output /var/tmp/uqp-release/artifacts --save-images
python uqp-platform/deploy/k8s-production/release.py verify /var/tmp/uqp-release/artifacts
```

`artifacts/` 内含五个服务的发布清单、无内置开发 CA 的可运行 `bd-cli.jar`、`SHA256SUMS`，以及选择 `--save-images` 时生成的单个 `images.tar`。发布清单分别记录提交、tree、本地镜像标识、平台 manifest、应用载荷及 CLI 散列。镜像归档和 JAR 以本次收据为准，不同构建时刻可能产生不同的摘要。

从完整发行目录接收离线包时，先通过可信渠道核对该目录校验清单的摘要，再核验整包。以下命令在具有 Git、Python 及 Docker 的接收端执行，`checkout` 是新的源码目录。

```sh
sha256sum -c SHA256SUMS
git clone -b release/uqp-20261203.2 source.bundle checkout
git -C checkout rev-parse HEAD 'HEAD^{tree}'
python checkout/uqp-platform/deploy/k8s-production/release.py verify artifacts
docker image load --input artifacts/images.tar
java -jar artifacts/bd-cli.jar --version
```

核对 Git 输出与 `artifacts/release-manifest.json` 的 `source.commit`、`source.tree`。将镜像加载到干净的 Docker 镜像存储中可独立验证恢复结果；生产发布使用目标 registry 返回的摘要。各项已执行的环境验收见发行目录中的 `VERIFICATION.md`。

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
| Spark Connect 4.3.0 | 扫描和 shuffle 查询的 Redis 归属均与执行 Adapter 的 `/livez` 一致。Connect 在线时，Kafka 和 Iceberg 中的 executor CPU 分别为 552 ms 和 750 ms，与原生任务事件汇总按毫秒取整后相符。[测试条件与采集延迟](../usage-archive/README.md) |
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
| Secret `uqp-postgres-secret`、`uqp-redis-secret` 与 ConfigMap `uqp-redis-ca` | PG 使用 `password`。自建 Redis Sentinel 模式下，`uqp-redis-secret` 提供 `uri`（`uqp-quota` 账号）、`sentinel-user`（`uqp-discovery`）与 `sentinel-password`（取 `redis-sentinel-auth/discovery-password`），`uqp-redis-ca` 提供 `ca.crt`；仅主查询网关（`uqp-gateway`）与 Meter 连接 Redis，Proxy 组与可选在线网关不连接 Redis。 |
| Secret `uqp-console-trino-rg` | `url`、`user`、`password`，连接已建表的 Trino 原生资源组库（承载 Trino Engine 保护上限）。目标 Trino Engine 需使用该原生资源组库。 |
| Secret `uqp-gateway-tls`、`uqp-console-tls` | 网关使用合并 PEM `server.pem`；Console 使用 `tls.crt`、`tls.key`。证书 SAN 应覆盖实际客户端名称及内部调用所用的 `uqp-gateway.<namespace>.svc`、`uqp-console.<namespace>.svc`。 |
| ConfigMap `uqp-ca-bundle` | `ca.crt` 为内部 HTTPS 调用的信任 CA。 |
| Secret `uqp-forward-sign-private`、`uqp-forward-sign-public`、`uqp-console-sign-private`、`uqp-console-sign-public` | 活跃私钥 `<kid>.key`、对应公钥 `<kid>.pem`，轮换期保留仍在使用的验证公钥。外部 Trino 同样需要网关转发验签公钥。 |
| Secret `uqp-console-master-key` | `active-version` 及所需版本的 `v<N>.key`，每个密钥文件为 Base64 编码的 32 字节 AES 密钥。 |
| Secret `uqp-serving-hmac`、`uqp-scs-token`、`uqp-internal-tokens` | 分别提供 `key`、`token`、`serving` 与 `adapter`。在线网关（`uqp-gateway-serving`）与 DB Proxy（`uqp-db-adapter`）分别只挂载自己的内部 token。 |
| Secret `uqp-kafka-gateway`、`uqp-kafka-adapter`、`uqp-kafka-meter` | 各自的 `client.properties` 与采用的 truststore/keystore 文件，整个 Secret 挂载到 `/etc/uqp/kafka`。按角色配置 Kafka TLS/SASL 和主题权限。网关通过 `uqp.kafka.client-config-file` 读取，Adapter 与计量器通过 `UQP_KAFKA_CLIENT_CONFIG_FILE` 读取。 |

## 首次接入的元数据

Console 完成 Flyway 迁移后，由数据库发布流程在该环境的配置库执行本目录的 `bootstrap-topology.sql`。脚本登记一个 Spark Engine 及三个 Proxy 组。先在发布环境导出下列变量，六个组名称和 slug 直接使用 `uqp-production-settings` 的同名值。`UQP_NAMESPACE` 取发布清单的命名空间，`UQP_CLUSTER_DOMAIN` 取集群 DNS 域（通常为 `cluster.local`），`UQP_SPARK_POOL_NAME` 取真实 Spark Engine 名称，`UQP_SPARK_POOL_INITIAL_CONCURRENCY` 是该 Spark Engine 初始总并发上限，0 表示不限。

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
