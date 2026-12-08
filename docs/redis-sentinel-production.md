# Redis Sentinel 生产操作手册

分析网关用 Redis 记录哪些查询正占用并发名额，Meter 用它记最近 7 天的用量。**同集群默认使用内网明文和独立账号密码。**

生产部署有一个主库、两个副本和三个 Sentinel，分布在三台 Kubernetes 节点。主库故障时，只要至少两个 Sentinel 能互通，且有可接替的副本，Sentinel 就会把一个副本提升为新主。这个过程叫切主。

| 你现在要做什么 | 从哪里开始 |
| --- | --- |
| 全新环境第一次上线 | [准备配置和密码](#准备资源和凭据) → [安装 Redis](#安装-redis-与建立首个主库) → [巡检](#redis-check) → [接入 UQP](#fresh-uqp) |
| 已有集群，日常检查或演练切主 | [巡检](#redis-check) → [验证网关和 Meter 是否恢复](#verify-failover) |
| 把正在使用的 Redis 换成新集群 | 先独立建好目标库，再按[迁移步骤](#migrate-redis)保留并核对旧账 |
| 三个 Redis 实例都丢了数据 | [按原配置重建，配额用量从零开始](#全冷恢复与保证范围) |

## 准备资源和凭据

### 两个 Helm 发布，各用哪份文件

| 部署对象 | 现场文件 | 要填什么 |
| --- | --- | --- |
| Redis 服务端 | `SERVER_VALUES` 指向现场 `values-production.yaml` | 填写 Redis 镜像 digest，保留 `applicationAcl: true` 和 `tls.enabled: false`。 |
| UQP 应用 | `UQP_VALUES` 指向完整的现场 `release.yaml`，首次安装、迁移、升级都用它 | 设置 `redisRequireReplicaAck: true`、`redisSentinel.masterName: mymaster` 和三个 Sentinel 的完整域名及端口 `26379`。保留现场域名、镜像和其他设置。[配置示例](../uqp-platform/deploy/k8s-production/README.md#准备-redis-和现场配置) |

**副本确认**指主库写入后，至少一个副本也收到了这次写入。分析网关取得确认才放行需要占并发名额的新查询；Meter 取得确认才向 Kafka 提交相应计量记录的消费进度。使用支持 Sentinel 和副本确认的网关、Meter 镜像。

Redis 节点之间，以及分析网关、Meter 到每个 Redis Pod，都要能解析完整域名并连通 `6379`（读写）和 `26379`（查主）。每个 Redis 容器起配 `32 GiB`，`maxmemory=12gb`；启动脚本固定 `noeviction`，内存满时拒绝写入。若要承受整区故障，确认三个 Pod 实际分散在三个可用区。[服务端生产配置](../uqp-platform/deploy/examples/redis-sentinel/values-production.yaml)

### 两个 Secret，四个密码

在现场密钥系统生成四个不同的密码，每个至少 32 个十六进制字符。Redis 端放在 `redis-sentinel-auth`，UQP 端放在 `uqp-redis-secret`，分别位于各自的命名空间。

| 用途 | Redis 端的键 | UQP 端怎样填 |
| --- | --- | --- |
| Redis 内部管理与复制 | `redis-password` | 仅 Redis 端使用 |
| Sentinel 内部管理与节点通信 | `sentinel-password` | 仅 Sentinel 端使用 |
| 网关、Meter 读写数据 | `quota-password` | `uri` 用 `redis://uqp-quota:<quota-password>@<Redis-Pod-完整域名>:6379/0` |
| 网关、Meter 询问谁是主库 | `discovery-password` | `sentinel-user=uqp-discovery`；**应用的 `sentinel-password` 填这一行的 `discovery-password`** |

分析网关和 Meter 使用相同的 Redis 数据库编号，示例为 `0`。首次部署前创建 Secret。迁移现有业务时，先准备新值，到[停旧 Meter](#switch-meter)后再替换现用的应用 Secret。

<details>
<summary>跨集群接入时配置 TLS</summary>

在 Redis 的现场 values 设置 `tls.enabled: true`，预建 Secret `redis-sentinel-tls`（`ca.crt`、`tls.crt`、`tls.key`）。证书 DNS SAN 覆盖三个 Pod 通告的完整域名，IP SAN 包含探针使用的 `127.0.0.1`。若限制 EKU，包含 `serverAuth` 和 `clientAuth`。UQP 命名空间预建 ConfigMap `uqp-redis-ca`（键 `ca.crt`），在同一份 `release.yaml` 设置 `redisSentinel.caConfigMap: uqp-redis-ca`，数据 URI 改用 `rediss://`。端口和账号分工相同。已有集群更换传输方式时，按迁移步骤新建目标集群。

</details>

### 设置操作终端

从仓库根目录或离线交付包根目录打开 Bash，使用 Helm、kubectl 和 Python 3.10+。先用 `kubectl config get-contexts -o name` 查集群名称，执行 `export CTX=现场集群名称`（替换为实际值），再在同一会话执行下段。默认同集群、同命名空间 `uqp-prod`；若 Redis 在别处，先设置 `REDIS_CTX`、`REDIS_NS`。现场 values 放在其他目录时，先把 `SERVER_VALUES`、`UQP_VALUES` 设为各自文件的绝对路径。

```bash
set -euo pipefail
: "${CTX:?请先设置 UQP 集群的 CTX}"
UQP_VALUES="${UQP_VALUES:-$PWD/release.yaml}"
NS="${NS:-uqp-prod}"
REDIS_CTX="${REDIS_CTX:-$CTX}"
REDIS_NS="${REDIS_NS:-$NS}"
REDIS_RELEASE="${REDIS_RELEASE:-uqp-redis}"
UQP_RELEASE=uqp
if [[ -f ./redis-sentinel-cache-0.2.0.tgz ]]; then
  SERVER_CHART=./redis-sentinel-cache-0.2.0.tgz
  SERVER_VALUES="${SERVER_VALUES:-./values-production.yaml}"
  APP_CHART=./uqp-0.3.0.tgz
else
  SERVER_CHART=uqp-platform/deploy/examples/redis-sentinel
  SERVER_VALUES="${SERVER_VALUES:-$SERVER_CHART/values-production.yaml}"
  APP_CHART=uqp-platform/deploy/k8s-production/chart
fi
```

<details>
<summary>定义 scli 和 rcli（建主、演练切主和迁移对账时使用）</summary>

在上述 Bash 会话执行一次。`scli` 向指定 Pod 的 Sentinel 发命令，`rcli` 向它的 Redis 发命令。两者都从目标容器读取凭据，普通只读巡检可直接运行后面的 `check.py`。

```bash
scli() {
  local pod=$1; shift
  kubectl --context "$REDIS_CTX" -n "$REDIS_NS" exec "pod/$pod" -c sentinel -- sh -c '
    export REDISCLI_AUTH="$SENTINEL_PASSWORD"
    if [ "$REDIS_TLS" = true ]; then set -- --tls --cacert /run/redis-tls/ca.crt "$@"; fi
    exec redis-cli -e --raw -p 26379 "$@"
  ' sh "$@"
}
rcli() {
  local pod=$1; shift
  kubectl --context "$REDIS_CTX" -n "$REDIS_NS" exec "pod/$pod" -c redis -- sh -c '
    export REDISCLI_AUTH="$REDIS_PASSWORD"
    if [ "$REDIS_TLS" = true ]; then set -- --tls --cacert /run/redis-tls/ca.crt "$@"; fi
    exec redis-cli -e --raw -p 6379 "$@"
  ' sh "$@"
}
```

</details>

## 安装 Redis 与建立首个主库

**只有确认目标是空库，并决定从空库启动时，才授权建主。** 已在运行的集群掉了一台主库，由 Sentinel 接管。三个实例都丢了数据时，先按[从空库恢复](#全冷恢复与保证范围)操作。

**1. 安装 Redis。** 核对 `SERVER_VALUES` 已指向目标集群的生产配置。先启动三个 Sentinel；此时 Redis 等待人工确认可以创建空主库，Pod 暂未就绪是预期现象。

```bash
helm --kube-context "$REDIS_CTX" -n "$REDIS_NS" lint "$SERVER_CHART" --strict -f "$SERVER_VALUES"
helm --kube-context "$REDIS_CTX" -n "$REDIS_NS" install "$REDIS_RELEASE" "$SERVER_CHART" -f "$SERVER_VALUES"
```

<a id="bootstrap-checks"></a>

**2. 核对目标。** 读取本次 StatefulSet 的唯一标识和实际集群域，确认列出的三个 Pod 属于本次发布。

```bash
STS_UID=$(kubectl --context "$REDIS_CTX" -n "$REDIS_NS" get "statefulset/${REDIS_RELEASE}" -o jsonpath='{.metadata.uid}')
CLUSTER_DOMAIN=$(kubectl --context "$REDIS_CTX" -n "$REDIS_NS" get "statefulset/${REDIS_RELEASE}" -o jsonpath='{.spec.template.spec.containers[?(@.name=="redis")].env[?(@.name=="CLUSTER_DOMAIN")].value}')
: "${STS_UID:?未找到新建的 StatefulSet}" "${CLUSTER_DOMAIN:?未读到 Redis 集群域}"
kubectl --context "$REDIS_CTX" -n "$REDIS_NS" get pod -l app.kubernetes.io/instance="$REDIS_RELEASE" -o wide
```

**3. 授权一次。** 先在当前会话定义上文的 `scli`。整段执行下面的检查：三个 Sentinel 都必须报告 0 号 Pod 的完整域名和 `6379`，且三个 Pod 均属于刚核对的 StatefulSet、没有正在删除。最后只让仍在等待首次启动的 0 号 Pod 建主。任何一项失败，按报错核实现场状态。

```bash
first_pod="${REDIS_RELEASE}-0"
expected=$(printf '%s\n6379' "${first_pod}.${REDIS_RELEASE}-headless.${REDIS_NS}.svc.${CLUSTER_DOMAIN:?}")
for i in 0 1 2; do
  pod="${REDIS_RELEASE}-$i"
  for attempt in {1..60}; do
    if reply=$(scli "$pod" SENTINEL get-master-addr-by-name mymaster 2>/dev/null); then break; fi
    reply=
    sleep 2
  done
  owner=$(kubectl --context "$REDIS_CTX" -n "$REDIS_NS" get "pod/$pod" -o jsonpath='{.metadata.ownerReferences[?(@.kind=="StatefulSet")].uid}{"/"}{.metadata.deletionTimestamp}')
  if [[ "$owner" != "${STS_UID:?}/" || "$reply" != "$expected" ]]; then
    printf '停止建主：%s 的归属、删除状态或 Sentinel 主地址不符合首次安装预期。\n' "$pod" >&2
    exit 1
  fi
done

kubectl --context "$REDIS_CTX" -n "$REDIS_NS" exec "pod/$first_pod" -c redis -- sh -ec '
  if ! tr "\000" "\n" < /proc/1/cmdline | grep -Fxq /opt/redis-sentinel/start.sh; then
    echo "Redis 容器已离开启动等待阶段，停止建主。" >&2
    exit 1
  fi
  set -C
  : > /run/cache/allow-bootstrap
'
```

**4. 等待就绪。** 授权成功后另起一条命令等待。若超时，检查 Pod 事件和容器日志。只有下一节巡检通过，才接入 UQP。

```bash
kubectl --context "$REDIS_CTX" -n "$REDIS_NS" rollout status "statefulset/${REDIS_RELEASE}" --timeout=10m
```

<a id="redis-check"></a>

## 巡检：确认一主两副本都可用

首次建主后，在原终端直接运行下段。日常巡检可从仓库或交付包根目录新开 Bash，只需设置 `export REDIS_CTX=实际集群名称`。下段默认检查 `uqp-prod` 命名空间的 `uqp-redis`，集群域为 `cluster.local`。现场值不同时设置对应的 `REDIS_NS`、`REDIS_RELEASE` 或 `CLUSTER_DOMAIN`。巡检需要 Python 3.10+、kubectl，以及查询 Pod 和执行 `pods/exec` 的权限。

```bash
CHECK=./check.py
if [[ ! -f "$CHECK" ]]; then
  CHECK=uqp-platform/deploy/examples/redis-sentinel/check.py
fi
python3 "$CHECK" --context "${REDIS_CTX:?请先设置 Redis 集群的 REDIS_CTX}" \
  --namespace "${REDIS_NS:-uqp-prod}" --release "${REDIS_RELEASE:-uqp-redis}" \
  --cluster-domain "${CLUSTER_DOMAIN:-cluster.local}"
```

**通过条件**是退出码 `0`、`full_redundancy: true`，且三个 Pod 的 `application_accounts_verified` 均为 `true`。这说明三个节点上的 Sentinel 指向同一主库，两个副本都已连上并完成同步，数据和发现账号也可用。

若未通过，先看输出里的 `problems` 或终端错误。副本还在同步就等待；Sentinel 报 `TILT` 时先检查节点时钟或长时间暂停，待 Sentinel 恢复再重跑。一个健康副本就可能让主库 Pod 就绪，巡检则要求两个都健康。**巡检失败时暂停上线或演练，无需重新授权建主。**

<a id="fresh-uqp"></a>

## 全新环境：接入 UQP

确认当前没有在跑的查询、也没有要保留的近 7 天用量。Redis 巡检通过后，准备好 UQP 的其他依赖，保持业务入口关闭，使用同一份现场配置发布。

```bash
helm --kube-context "$CTX" -n "$NS" upgrade --install "$UQP_RELEASE" "$APP_CHART" \
  -f "$UQP_VALUES" --wait --timeout 40m
kubectl --context "$CTX" -n "$NS" rollout status deployment/uqp-usage-meter --timeout=10m
```

按[首次接入步骤](../uqp-platform/deploy/k8s-production/README.md#首次接入的元数据)配置测试租户，先放行测试账号，通过下节的业务验收后再开放流量。

<a id="verify-failover"></a>

## 已运行的集群：切主后验证网关和 Meter

**日常故障由 Sentinel 自动选主。** 计划演练前先跑巡检并记下当前主 Pod，再用测试账号跑通一条**确实占用分析并发、能产生 CPU 计量的 Trino 业务表查询**。在维护窗口按[切主演练命令](../uqp-platform/deploy/k8s-production/README.md#redis-切主后的业务验收)发起一次切换；若现场已发生切主，直接从下表第一行检查。网关和 Meter 保持原进程，Meter 沿用原消费组。

| 要确认什么 | 看到什么才算通过 |
| --- | --- |
| Sentinel 已选出新主 | 三个 Sentinel 报告相同的新主，且与切换前不同。 |
| 分析网关已恢复 | 通过原分析网关重新提交业务表查询，返回预期结果，记下这次的 `queryId`。切换期间若无法取得副本确认，需要占并发名额的查询可能短暂返回 `503`。 |
| Meter 已恢复 | 找到同一 `queryId` 的 Trino 完成事件，确认 CPU 用量至少 1 毫秒，记下分区和 offset `N`。在**新主**的应用数据库查计量标记，值应为 `1`；**原 Meter 消费组**在该分区的 `CURRENT-OFFSET` 应至少为 `N+1`。 |
| 可以放量 | 核对网关和 Meter 的 Pod UID 与重启次数，确认原进程自行重连。复跑巡检确认两个副本都已追上。分别记录首笔查询成功和首笔计量确认的时间。 |

<a id="全新上线和从现有-redis-切换"></a>
<a id="migrate-redis"></a>

## 迁移已有 Redis：保留旧账，再换库

从固定地址迁到 Sentinel、换 Redis 集群或更换传输方式时，先独立建好目标空库并巡检。按[设置操作终端](#设置操作终端)把 `REDIS_CTX`、`REDIS_NS`、`REDIS_RELEASE` 指向目标库。新旧库在同一集群时，使用不同的 Redis 发布名或命名空间。

新旧库共用命名空间且凭据不同时，用 `existingSecret` 给目标指定独立 Secret。启用 TLS 时另设 `tls.existingSecret`。保留旧库、旧应用配置和旧消费组，直到验收完成。

1. **暂停新查询，等已提交的查完。** 暂停所有分析入口（包括内网直连）的新提交、定时任务、用量清零和 GitOps 自动发布。保留分页、取消、完成事件上报和旧 Meter 消费。核对 Trino、Spark 和各 Proxy 都无排队或运行查询，Proxy 的 `activeQueries`、`cachedResultBytes` 均为零。
2. **记下对账基准。** 等旧 Meter 处理完所有输入主题（含补录主题）的完成事件。记录每个分区的截止位点、旧消费组、日界时区、镜像和配置版本。保存今天及此前六个自然日内每个资源组、账号和引擎的日用量、去重标记、在途占位，以及清零或人工修正记录。静止旧库可用限速 `SCAN`、`GET`、`HSCAN` 并记下到期时间。
3. **确认新库有账可重放。** 对每个分区核对 Kafka 保留的最早位点至截止位点，覆盖完整 7 日窗口和迟到事件。记录缺失时，先从可信来源找回原始完成事件，通过 Meter 订阅的主题补录。人工清零不会出现在完成事件里，需用旧库日账和清零审计核对。[归档与补录](../uqp-platform/deploy/usage-archive/README.md#查询与恢复)

<a id="switch-meter"></a>

**4. 停旧 Meter 后再改连接。** 保存当前副本数，等待旧 Pod 全部退出。若 Meter 已停为零，先从最后正常的现场 `release.yaml` 或 Helm release 的实际 values 查出 `replicas.uqp-usage-meter`，将 `METER_RESTORE_REPLICAS` 设为该值。旧库从此保持只读。

```bash
METER_REPLICAS=$(kubectl --context "$CTX" -n "$NS" get deployment/uqp-usage-meter -o jsonpath='{.spec.replicas}')
if [[ "$METER_REPLICAS" == 0 ]]; then
  METER_REPLICAS=${METER_RESTORE_REPLICAS:?Meter 已停，请填写恢复时应有的副本数}
fi
[[ "$METER_REPLICAS" =~ ^[1-9][0-9]*$ ]] || { echo "Meter 恢复副本数须为正整数" >&2; exit 1; }
kubectl --context "$CTX" -n "$NS" scale deployment/uqp-usage-meter --replicas=0
meter_pods=$(kubectl --context "$CTX" -n "$NS" get pods -l app=uqp-usage-meter -o name)
if [[ -n "$meter_pods" ]]; then
  kubectl --context "$CTX" -n "$NS" wait --for=delete pod -l app=uqp-usage-meter --timeout=5m
fi
```

<a id="meter-replay"></a>

旧 Meter 已停止后，在现场 `release.yaml` 填目标库的三个 Sentinel 地址，更新 `uqp-redis-secret` 的 URI 和发现账号密码。同集群明文用 `redis://`，省略 `redisSentinel.caConfigMap`。在 `uqp-production-settings` 将 `UQP_KAFKA_GROUP_ID` 改成**从未使用过且有读取权限**的新组，保留原主题和 `UQP_USAGE_DAY_OFFSET`。新组从最早保留的位点重放。然后在同一 Bash 会话发布：

```bash
helm --kube-context "$CTX" -n "$NS" upgrade --install "$UQP_RELEASE" "$APP_CHART" \
  -f "$UQP_VALUES" --wait --timeout 40m
kubectl --context "$CTX" -n "$NS" scale deployment/uqp-usage-meter --replicas="$METER_REPLICAS"
kubectl --context "$CTX" -n "$NS" rollout status deployment/uqp-usage-meter --timeout=10m
```

若只改了外部 Secret 或 ConfigMap，已有进程仍可能使用旧环境变量。在入口关闭期间，滚动重启受影响的分析网关（含租户专属实例）和 Meter，确认新 Pod 已就绪并使用目标地址。

**5. 对账后分批开放。** 在 **Kafka 运维机**上确认新组在每个输入分区都追到了截止位点，且积压归零。

```bash
: "${KAFKA_BOOTSTRAP:?Kafka 地址}" "${KAFKA_ADMIN_CLIENT_CONFIG:?管理客户端配置文件}" "${NEW_GROUP:?本次回放的新组名}"
kafka-consumer-groups.sh --bootstrap-server "$KAFKA_BOOTSTRAP" \
  --command-config "$KAFKA_ADMIN_CLIENT_CONFIG" --group "$NEW_GROUP" --describe
```

回到 **Kubernetes 管理终端**，用 `scli` 找新主，再用 `rcli` 查账。`RG` 是资源组名，`ACCOUNT` 是账号，`DAY` 是业务时区的日期（`YYYYMMDD`），`REDIS_DB` 是应用 URI 中的数据库编号。

```bash
primary_addr=$(scli "${REDIS_RELEASE}-0" SENTINEL get-master-addr-by-name mymaster)
PRIMARY=${primary_addr%%.*}
rcli "$PRIMARY" -n "${REDIS_DB:?设置为应用 URI 中的数据库编号}" GET "uqp:usage:rg:{${RG:?}}:cpu:${DAY:?YYYYMMDD}"
rcli "$PRIMARY" -n "$REDIS_DB" HGET "uqp:usage:acct:{${RG}}:cpu:${DAY}" "${ACCOUNT:?}"
```

上例只查一天的 CPU 用量。恢复流量前，将所有资源组和账号的 CPU、Spark 日账及 1 日、7 日合计与旧账核对，确认没有残留占位和计量错误。有差额先查清零、迟到和重复事件；无法解释时保持入口关闭。先用测试租户验证并发准入、分页、取消和重复事件只计一次，再分批开放，保留已追平的新消费组。

## 日常监控、升级和回退

| 现场现象 | 怎么处理 |
| --- | --- |
| 查询返回 `429` 或 `503` | `429` 先查并发和配额；需要占位的查询返回 `503` 时查主库、健康副本和网关到 Redis 的连接。关注 `uqp_slot_bypassed_total`。 |
| 查询成功，计量没跟上 | 查对应完成事件、Meter 的 Redis 重试（`uqp_usage_meter_redis_retries_total`）、消费组各分区位点和处理错误。`uqp_usage_meter_lag_seconds` 表示正在处理的事件年龄。 |
| Redis 报 OOM 或 `NOREPLICAS` | 分别查 `INFO memory`、容器 RSS/OOMKilled，或查副本数和复制延迟。`evicted_keys` 应保持不增长。生产起配按每天 400 万条、保留 9 天估算，仅去重键每个实例约需 4.3–6.4 GiB；另留日账、复制缓冲和全量同步空间，容量按实测 RSS 峰值调整。 |
| 已有查询还能跑，网关却持续无法续租 | 暂停受影响租户所有入口的新提交，保留分页和取消，去引擎核对并排空仍在执行的查询。已绑定的并发占位约 360 秒会过期，引擎上的查询可能仍在跑。 |

**例行升级**前保留现场 values、镜像和凭据版本。确认巡检通过、Meter 已追平，每次只维护一个节点，等它恢复、巡检再次通过后再动下一台。升级后做第一笔真实查询和计量检查。已启用 TLS 的集群沿用原传输配置；轮换 CA 先同时信任新旧 CA，再换证、最后移除旧 CA。更换复制和 Sentinel 的单密码凭据按迁移流程切换到独立发布。

**迁移回退**取决于新库是否已接业务。尚未接业务时，保持入口关闭，恢复旧 Secret、配置、兼容镜像和旧消费组，确认旧组追平再放量。已经接业务时，重新冻结、排空和对账，把旧库追平后再切回。`helm rollback` 只回退发布配置，Redis 内存、Kafka 消费位点和外部 Secret 都要分别处理。

<a id="全冷恢复与保证范围"></a>
<a id="三个-redis-都丢了数据怎样从空库恢复"></a>

## 三份数据全丢后，按原配置重建，用量从零开始

**仅在确认三个 Redis 实例的数据都已丢失时执行。** 近 7 天已用配额和并发占位直接清零，租户配置的配额上限继续生效。单台 Pod 故障按[普通切主](#verify-failover)处理。

1. **停新查询和 Meter。** 在[操作终端](#设置操作终端)选定现场集群。暂停分析入口的新提交、管理写、自动发布和历史补录，让在跑的查询结束或取消。等这些查询的完成事件发到 Kafka，再按[停 Meter](#switch-meter)记下副本数并等旧 Pod 全部退出。
2. **按原配置重建 Redis。** 核对 Redis 的命名空间和发布名。原 Helm 发布仍在时，用下方命令卸载该 Redis 发布，等旧 Pod 全部退出。用原发布名、原 `SERVER_VALUES` 和原 Secret 按[首次安装](#安装-redis-与建立首个主库)建主并[巡检](#redis-check)。三个新 Sentinel 都会先指向 0 号 Pod。原发布和资源均已消失时，直接安装。若只剩同名资源，先核实归属并清理该 Redis 发布的残留。

   ```bash
   helm --kube-context "$REDIS_CTX" -n "$REDIS_NS" uninstall "$REDIS_RELEASE" \
     --cascade foreground --wait --timeout 10m
   ```

3. **跳过 Kafka 里积压的旧账。** 在 Kafka 运维机使用现场 `uqp-production-settings` 中的原 Meter 消费组，确认该组已无运行成员。将 `TOPIC` 依次设为 `UQP_KAFKA_TOPICS` 中的每个主题，各执行一次下段。默认是 `uqp-audit-trino` 和 `uqp-audit-adapter`，现场启用的补录主题也要包括。

   ```bash
   kafka-consumer-groups.sh --bootstrap-server "${UQP_KAFKA_BOOTSTRAP_SERVERS:?}" \
     --command-config "${KAFKA_ADMIN_CLIENT_CONFIG:?}" --group "${UQP_KAFKA_GROUP_ID:?}" \
     --reset-offsets --topic "${TOPIC:?填写一个 Meter 输入主题}" --to-latest --execute
   ```

   记下每个分区返回的 `NEW-OFFSET`，用原组的 `--describe` 核对 `CURRENT-OFFSET` 与它一致。这条命令只移动 Meter 的消费进度。清零后才投递的旧事件仍可能入账，今后补录时跳过清零前的历史。[Kafka 消费组操作](https://kafka.apache.org/41/operations/basic-kafka-operations/)

4. **恢复服务。** 回到记录副本数的终端，执行下段启动 Meter。用测试账号从分析网关运行一笔有 CPU 用量的业务查询。确认结果正确、新主上有这笔查询的计量标记、原消费组位点已越过该事件，再开放新查询，恢复管理写和自动发布。[业务验收命令](../uqp-platform/deploy/k8s-production/README.md#redis-切主后的业务验收)

   ```bash
   kubectl --context "$CTX" -n "$NS" scale deployment/uqp-usage-meter --replicas="${METER_REPLICAS:?}"
   kubectl --context "$CTX" -n "$NS" rollout status deployment/uqp-usage-meter --timeout=10m
   ```
