# UQP 的 Redis Sentinel 生产部署与恢复

适用于一个环境独占的一主二从、三个 Sentinel 和零 PVC 的 Redis。三个 Pod 分别落在三台 Kubernetes 节点上。分析网关（`uqp-gateway`）在转发需要占位的查询前、Meter 在提交计量事件的 Kafka 位点前，都要求同一 Redis 连接上的写入至少获得一个副本确认。在旧主独自存活、另外两台可通信的分区中，少数侧确认不足时停止新的配额放行和计量提交，多数侧选主且副本跟上后可继续服务。托管 Redis 固定可写地址仍可沿用原接入方式。[应用发布配置](../uqp-platform/deploy/k8s-production/README.md) · [Redis WAIT 的保证范围](https://redis.io/docs/latest/commands/wait/)

**上线边界。** 单个分析网关与 Redis 长时间失联时，在途查询仍可能执行和翻页。其 360 秒租约失效后，健康网关可能再次放行同一租户的新查询，突破并发上限。出现持续续租异常时，暂停受影响租户所有入口的新提交，保留分页和取消，从引擎核对并排空在途查询后再开放。要求任何故障下都不得超额的租户，需要持久化准入记录与后端终态核实。

## 准备资源和凭据

从交付包解压根目录或仓库根目录打开 Bash，在同一会话中先执行下方变量设置，再执行对应场景的代码块。需要 Helm、kubectl 和 Python 3.10+。首次安装、迁移和升级都使用同一份现场 UQP `release.yaml`，由 `UQP_VALUES` 指定。填写镜像摘要、`redisRequireReplicaAck: true`、`redisSentinel.masterName: mymaster` 和三个现场 Sentinel 地址。另用 `SERVER_VALUES` 指定 Redis 服务端的生产 values，填写现场镜像 digest。默认在同一集群的 `uqp-prod` 命名空间部署，使用明文 TCP 和具名账号。更改 Redis 发布名、命名空间或集群域时，同步更新三个地址和数据 URI。[UQP 生产发布手册](../uqp-platform/deploy/k8s-production/README.md#helm-发布)

```bash
set -euo pipefail
: "${CTX:?设置为 UQP 集群 context}"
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
  CHECK=./check.py
else
  SERVER_CHART=uqp-platform/deploy/examples/redis-sentinel
  SERVER_VALUES="${SERVER_VALUES:-$SERVER_CHART/values-production.yaml}"
  APP_CHART=uqp-platform/deploy/k8s-production/chart
  CHECK=$SERVER_CHART/check.py
fi
for path in "$SERVER_CHART" "$SERVER_VALUES" "$APP_CHART" "$CHECK" "$UQP_VALUES"; do
  test -r "$path"
done
```

- **容量。** 生产起配为每个 Redis `maxmemory=12gb`、`noeviction`、容器内存 request 和 limit 各 `32Gi`。三个实例存储相同数据，每台节点另外留足 Sentinel、系统和其他工作负载空间。按每个去重键约 127–191 字节、每天 400 万条、保留 9 天计算，仅去重键就约需 **4.3–6.4 GiB/实例**。还要算入日用量、账号哈希、在途槽、复制缓冲和内存碎片；全量重同步时可能同时保留新旧数据。上述值是容量估算。上线前用现场峰值负载至少覆盖一次全量重同步，记录 RSS 峰值、确认延迟和拒写率，再决定现场上限。
- **故障域。** Chart 强制不同节点、优先跨可用区。需要承受整区故障时，确认三个实例分散在三个真实可用区。三个实例之间以及每个分析网关、Meter 到三个实例的 6379/26379 均须互通，并能解析各 Pod 域名。PDB `minAvailable: 2` 用于计划驱逐。
- **镜像。** UQP 应用使用已包含 Sentinel 建池、证书主机名验证、分析网关与 Meter 副本确认的不可变镜像。Helm 发布版本与镜像 digest 分别核对。旧二进制只认识固定 URI，在滚动期间可能连到过期主地址或绕过副本确认。
- **Kafka 与时间。** 确认 Trino Engine、Proxy 组的完成事件均能到达现场配置的全部输入主题，包括启用的补录主题；核对自然日偏移 `UQP_USAGE_DAY_OFFSET`。准备可描述主题/组、核实保留窗口和各分区位点的运维账号。回放需要一个从未使用的消费组名称及该组的读取权限。

发布时使用服务端 `values-production.yaml`；基础 `values.yaml` 供小容量、两个管理密码的独立测试。服务端生产配置使用 `applicationAcl: true`、`tls.enabled: false`。在现场密钥管理系统生成四个互不相同、各至少含 32 个十六进制字符的密码。默认数据 URI 为 `redis://uqp-quota:<quota-password>@<Redis-Pod-完整域名>:6379/0`。分析网关和 Meter 使用同一数据库编号，通过 Sentinel 发现当前主库。完整 URI 和密码保留在 Secret 中。

| 放置位置 | 必备内容 |
|---|---|
| Redis 端 Secret `redis-sentinel-auth` | `redis-password`、`sentinel-password` 分别供 Redis 和 Sentinel 内部管理、复制或对等通信。数据账号 `uqp-quota` 使用 `quota-password`，发现账号 `uqp-discovery` 使用 `discovery-password`。 |
| UQP 端 Secret `uqp-redis-secret` | `uri` 使用 `uqp-quota`，供分析网关（含启用的租户专属分析网关）和 Meter 使用。另外配置 `sentinel-user=uqp-discovery`，**应用 Secret 的 `sentinel-password` 取服务端的 `discovery-password`**。 |

默认明文部署在 UQP 的 `redisSentinel` 中省略 `caConfigMap`，不需要 Redis 证书或 CA。明文连接上的账号、密码与业务数据通过受控内网传输。

**跨集群部署使用 TLS。** 在目标 Redis 的 `SERVER_VALUES` 中保留 `applicationAcl: true`，设置 `tls.enabled: true`。Redis 命名空间预建 Secret `redis-sentinel-tls`（`ca.crt`、`tls.crt`、`tls.key`）。证书 DNS SAN 覆盖三个 Pod 实际通告的完整域名，IP SAN 包含本地探针使用的 `127.0.0.1`。约束 EKU 时包含 `serverAuth` 和 `clientAuth`。UQP 命名空间预建 ConfigMap `uqp-redis-ca`（`ca.crt`），在同一份 `release.yaml` 设置 `redisSentinel.caConfigMap: uqp-redis-ca`，数据 URI 改用 `rediss://uqp-quota:…`。数据、发现和节点间通信同时使用 TLS，端口和四个密码的分工与明文相同。从每个 UQP 客户端所在网络确认三个通告域名均可解析、两个端口均可连接。已有集群改变传输方式时，按下文独立新建 Redis release 并切换。[服务端生产 values](../uqp-platform/deploy/examples/redis-sentinel/values-production.yaml)

## 安装 Redis 与建立首个主库

全新环境可以创建空库；迁移时目标是独立的新发布，旧库继续承担业务。本操作只对确认空白的新发布执行。已有集群突然不可用时从“全冷恢复”开始。三个 Pod 并行启动，Headless Service 在 Pod 就绪前即发布 DNS。Redis 与 Sentinel 各运行在自己的容器，关闭 RDB 和 AOF，数据及运行配置保存在内存型 `emptyDir`。重启的 Redis 需等至少两个 Sentinel 指向另一个存活主节点，先以副本在回环地址同步，追平后再开放外部连接。

```bash
helm --kube-context "$REDIS_CTX" -n "$REDIS_NS" lint "$SERVER_CHART" --strict -f "$SERVER_VALUES"
helm --kube-context "$REDIS_CTX" -n "$REDIS_NS" install "$REDIS_RELEASE" "$SERVER_CHART" -f "$SERVER_VALUES"
```

读取刚部署的 StatefulSet 标识和 Chart 配置的 DNS 域。后面的授权检查使用这两个实际值。

```bash
STS_UID=$(kubectl --context "$REDIS_CTX" -n "$REDIS_NS" get "statefulset/${REDIS_RELEASE}" -o jsonpath='{.metadata.uid}')
CLUSTER_DOMAIN=$(kubectl --context "$REDIS_CTX" -n "$REDIS_NS" get "statefulset/${REDIS_RELEASE}" -o jsonpath='{.spec.template.spec.containers[?(@.name=="redis")].env[?(@.name=="CLUSTER_DOMAIN")].value}')
: "${STS_UID:?未找到新建的 StatefulSet}" "${CLUSTER_DOMAIN:?未读到 Redis 集群域}"
kubectl --context "$REDIS_CTX" -n "$REDIS_NS" get pod -l app.kubernetes.io/instance="$REDIS_RELEASE" -o wide
```

先启动三个 Sentinel，再人工授权首个空主。首次安装单独执行 `helm install`，把等待就绪放在授权之后。下面的管理函数从目标 Pod 读取内部管理密码，按该容器的 `REDIS_TLS` 选择连接方式。后续查主、对账与切主演练沿用这两个函数。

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

确认这是刚安装的空库后，执行下面整段。它等待三个 Sentinel 可访问，逐个核对 Pod 归属和主地址，全部通过才授权 0 号 Pod 建主。此时 Redis 仍在等待授权，Pod 可以是 `Running` 且尚未 `Ready`。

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

授权命令成功后，**另起一条命令**等待 StatefulSet 就绪，再检查复制状态。启动脚本会在启动空主前删除一次性标记；若等待超时，先检查 Pod 事件和容器日志。

```bash
kubectl --context "$REDIS_CTX" -n "$REDIS_NS" rollout status "statefulset/${REDIS_RELEASE}" --timeout=10m
```

验收为三个 Sentinel 可用且指向同一主，两副本均 `master_link_status:up`，主库 `min_slaves_good_slaves:2`。主探针在该字段至少为 1 时可就绪。核对三个实例的 `CONFIG GET maxmemory maxmemory-policy` 和实际 requests/limits。应用发布后，从分析入口完成一次需占位的测试查询并核对计量写入与副本确认。启用 TLS 的环境另验服务端证书的有效期、信任链和主机名。[切主后的业务验收](../uqp-platform/deploy/k8s-production/README.md#redis-切主后的业务验收)

用下列只读巡检复核三个不同节点上的完整冗余。运行账号需有 Redis 命名空间的 Pod 查询和 `pods/exec` 权限。脚本按 Pod 的传输配置读取角色、复制状态与法定票数，用 `uqp-quota` 查询键是否存在，用 `uqp-discovery` 查主。只有返回码为 0、JSON 中的 `full_redundancy` 和各 Pod 的 `application_accounts_verified` 均为 `true`，才继续发布 UQP。若第二个副本尚在同步、Sentinel 仍在发现对端或处于 TILT，按输出核实原因，待收敛后重跑巡检；此时无需再次授权建主。自定义 kubeconfig 时追加 `--kubeconfig <路径>`。

```bash
python3 "$CHECK" --context "$REDIS_CTX" --namespace "$REDIS_NS" --release "$REDIS_RELEASE" \
  --cluster-domain "${CLUSTER_DOMAIN:?填写 StatefulSet 实际配置的集群域}"
```

## 全新上线和从现有 Redis 切换

**全新环境**确认没有已在跑的查询和本窗口内历史用量，已创建现场应用 Secret 和其余 UQP 发布依赖，TLS 环境另备 Redis CA 后，执行以下命令。保持分析入口关闭，直到 Meter 和分析网关（`uqp-gateway`）上线并通过下文的测试租户检查（在线网关 `uqp-gateway-serving` 与三个 Proxy 组不连接 Redis）。

```bash
helm --kube-context "$CTX" -n "$NS" upgrade --install "$UQP_RELEASE" "$APP_CHART" \
  -f "$UQP_VALUES" --wait --timeout 40m
kubectl --context "$CTX" -n "$NS" rollout status deployment/uqp-usage-meter --timeout=10m
```

**已有 Redis 或本窗口内存在业务历史**时，按以下顺序切换。若从 TLS 迁至明文，或由明文迁至 TLS，先用新的 `REDIS_RELEASE` 或独立 Redis 命名空间部署目标集群并完成上述查主、冗余和传输验收，旧集群保留原配置。在同一命名空间用新密码或证书时，给目标服务端单独命名 Secret，通过 `existingSecret`、`tls.existingSecret` 引用，保留旧集群正在使用的版本。每个 Sentinel 组内的 Redis、复制及 Sentinel 采用同一传输方式，应用的三个发现地址都属于同一个目标组。计划继续沿用已有 TLS 的环境，在日常升级中显式保留 `tls.enabled: true`、原地址、`rediss://` 与 CA。

1. **冻结新准入、管理变更和自动发布。** 暂停 GitOps 自动回滚、定时提交、所有能提交新查询的入口（包括集群内直连）和用量清零等写操作。旧分析网关、Proxy 组、Meter 暂时保留，让已有查询能够取页、取消、上报完成。记录旧 release revision、镜像 digest、Secret 版本、Kafka 组/主题/时区和目标变更。备份留在现场密钥系统。
2. **排空实际执行并建立旧库基准。** 从 Trino Engine、Spark Engine 和各 Proxy 组验证无排队或运行查询，Proxy 实例的 `activeQueries` 和 `cachedResultBytes` 已归零。等待完成事件全部发布，旧 Meter 在每个输入分区的已提交位点追至记录的截止位点；再次检查迟到事件和消费错误。记录有效 7 个自然日内**全部**资源组及账号的 CPU/Spark 日桶、去重标记和并发占位状态，并保存人工清零/修正审计。可对静止旧库用限速 `SCAN` 按 `uqp:usage:rg:*`、`uqp:usage:acct:*` 取 `GET`/分批 `HSCAN` 结果，同步记录键的到期时间。避免在生产用 `KEYS *`。旧库和其发布配置保留至迁移验收结束。
3. **确认能重建整个有效窗口。** 对每个分区记录 Kafka 最早、最新及截止位点，证明完整覆盖今天和之前六个自然日所需的完成记录、迟到记录及历史补录。保留不足时先从可信审计归档补齐并核对；结算窗口内有人工清零时，完成事件本身无法还原清零后的实际余额。以冻结旧库的日桶和重置审计逐项对账，对未能解释的差额保持入口关闭。[补录与历史归档](../uqp-platform/deploy/usage-archive/README.md)
4. **停旧 Meter，启动独立新消费组。** 记录完截止位点后将旧 Meter 缩至零并确认旧 Pod 已退出。从此刻起保持旧库只读。将现场 `release.yaml` 的三个发现地址、`uqp-redis-secret` 的数据 URI 和发现凭据一起切到目标库。目标是明文时使用 `redis://` 并移除 `redisSentinel.caConfigMap`，目标是 TLS 时使用 `rediss://` 并预置目标 CA。在 `uqp-production-settings` 中把 `UQP_KAFKA_GROUP_ID` 设为新建的组，保留所有输入主题及原日偏移。所有新 Meter 副本使用这同一个组。首次消费从保留的最早位点开始，Meter 跳过超出 7 日窗口的记录。

   ```bash
   METER_REPLICAS=$(kubectl --context "$CTX" -n "$NS" get deployment/uqp-usage-meter -o jsonpath='{.spec.replicas}')
   test "$METER_REPLICAS" -gt 0
   kubectl --context "$CTX" -n "$NS" scale deployment/uqp-usage-meter --replicas=0
   meter_pods=$(kubectl --context "$CTX" -n "$NS" get pods -l app=uqp-usage-meter -o name)
   if [[ -n "$meter_pods" ]]; then
     kubectl --context "$CTX" -n "$NS" wait --for=delete pod -l app=uqp-usage-meter --timeout=5m
   fi
   ```

   旧 Meter 退出后，完成上述 Secret、Sentinel 地址和新消费组的变更，核对 `UQP_VALUES` 指向更新后的现场文件。完成这些操作后，在同一 Bash 会话执行发布。

   ```bash
   helm --kube-context "$CTX" -n "$NS" upgrade --install "$UQP_RELEASE" "$APP_CHART" \
     -f "$UQP_VALUES" --wait --timeout 40m
   kubectl --context "$CTX" -n "$NS" scale deployment/uqp-usage-meter --replicas="$METER_REPLICAS"
   kubectl --context "$CTX" -n "$NS" rollout status deployment/uqp-usage-meter --timeout=10m
   ```

   若 UQP Pod 模板或镜像未变化，Secret/ConfigMap 注入的环境变量会继续使用旧值；在入口关闭、查询已排空期间重启相应 Deployments，核对所有新 Pod 的 UID、镜像和非敏感 Sentinel 配置。正常运行保留新组，使正常消费沿用本次已验证的位点。
5. **验账再放量。** 在 Kafka 运维机对每个输入分区确认新组已越过截止位点且 lag 归零，无计量解析/数据错误。按原时区逐 RG、逐账号、逐引擎与两个库的日桶核对，再核对 1 日/7 日合计。已知清零、迟到事件、跨午夜和恢复主题重复投递要逐笔解释；有缺失或重置历史时保留隔离，依据旧库有效日桶和授权审计修复后重验。确认新库无残留活跃占位，再受控放行测试租户，实跑并发上限、预期 429、异常 503、重复完成只计一次以及分页/取消。确认实际业务结果后分批恢复入口与自动发布。

   ```bash
   : "${KAFKA_BOOTSTRAP:?}" "${KAFKA_ADMIN_CLIENT_CONFIG:?}" "${NEW_GROUP:?}"
   kafka-consumer-groups.sh --bootstrap-server "$KAFKA_BOOTSTRAP" \
     --command-config "$KAFKA_ADMIN_CLIENT_CONFIG" --group "$NEW_GROUP" --describe
   primary_addr=$(scli "${REDIS_RELEASE}-0" SENTINEL get-master-addr-by-name mymaster)
   PRIMARY=${primary_addr%%.*}
   # REDIS_DB 取应用 uri 中的数据库编号（例如 0）；填入实际 rg、账号和日期，逐项核对有效日桶。
   rcli "$PRIMARY" -n "${REDIS_DB:?设置为应用 URI 中的数据库编号}" GET "uqp:usage:rg:{${RG:?}}:cpu:${DAY:?YYYYMMDD}"
   rcli "$PRIMARY" -n "$REDIS_DB" HGET "uqp:usage:acct:{${RG}}:cpu:${DAY}" "${ACCOUNT:?}"
   ```

## 日常监控、升级和回退

| 信号 | 操作 |
|---|---|
| Redis/Sentinel | 检查三张主地址视图、`CKQUORUM`、连接副本数、健康副本计数、复制 offset 差、全量同步次数、主变更事件和 Pod Ready。持续少于一个健康副本会导致拒写。 |
| 容量 | 跟踪 `INFO memory` 的 `used_memory`、`used_memory_rss` 和 `maxmemory`，以及容器工作集、OOMKilled、`INFO stats` 的 `evicted_keys`（预期不增长）、`INFO errorstats` 的 OOM 和 NOREPLICAS。预留处理时间；集群已满时切主仍然会拒写。 |
| UQP | 分开监控并发已满的 429、配额不可确认的 503 和 `uqp_slot_bypassed_total`。对 Meter 观察每分区 Kafka lag、`uqp_usage_meter_redis_retries_total`、`uqp_usage_meter_lag_seconds`，以及 `uqp_usage_meter_processed_total` 的计量、重复、解析及 Redis 错误趋势。 |

常规升级前等待三个 Sentinel 视图一致、两副本追平、业务用量无积压，保留完整 values、镜像版本与凭据版本。逐节点维护，每次等到另一副本能承接、原节点恢复为健康副本后再动下一台。更新代码或 ConfigMap 后检查实际 rollout 和首次成功业务写。单密码角色的轮换涉及复制和 Sentinel 对等凭据，优先按上述迁移流程切到独立 release。在 TLS 环境另保留证书版本。轮换 CA 时先让所有服务端和客户端同时信任新旧 CA，再逐步换证，最后移除旧 CA。

如果新库还未接收真实业务，可在入口仍关闭时恢复旧 Secret/配置、旧消费组与兼容镜像，并核对旧组追平后恢复流量。如果新库已接收业务，先按同样方式冻结入口、排空和对账，再把要回退到的旧库作为目标重建/追平。**单独执行 `helm rollback` 不会移动 Redis 内存、回拨 Kafka 位点或恢复外部 Secret。** 旧二进制需要可写固定 URI，必须同时恢复正确的接入方式；访问过期旧主会得到 `READONLY`。

## 全冷恢复与保证范围

当三个数据实例都丢失，保持新准入和管理写关闭，先检查幸存 Redis、真实后端查询、未发布的完成事件及可用审计材料。确认剩余查询已完成或确已取消，并明确接受从空库重建。对于仍存在的 StatefulSet，跳过 `helm install`，从读取其 UID 和集群域开始，核对三个 Sentinel 和等待建主的 Pod 后再授权。若它们指向其他节点或有存活主库，停止空库引导，先核实该节点的数据与复制状态。完成建主后，用全新 Kafka 组执行整个有效窗口的回放和对账。既有消费组的 committed offset 不会随 Redis 丢库自动倒退。分页结果依赖原 Proxy 实例进程（`uqp-spark-adapter` / `uqp-db-adapter`），无法从 Kafka 重建；需要由调用方确认查询结果后决定是否重新提交。

服务的恢复时间由检测、选举、首个健康副本、客户端重连及业务重试共同决定，现场以故障到**首笔成功准入/可核对的计量提交**衡量。单次演练的秒数不能代替生产 RTO。Redis 异步复制和 `WAIT 1` 无法提供所有故障下 RPO=0；整集群内存丢失的恢复边界取决于完整事件、已确认的管理变更和后端状态。pending 占位 60 秒，已绑定占位 360 秒并按查询访问续租，完成墓碑 60 秒；长时间无法绑定或续租的后端查询可能继续运行。计量按结束时间计入自然日，窗口 7 天，日桶和去重标记在事件日后第 9 天的起始时刻到期。对任何故障下都要求绝不突破的硬上限，需要事务化的持久准入记录和后端终态核实。[准入与租约实现](../uqp-platform/trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/quota/RedisQuotaManager.java) · [计量窗口与去重](../uqp-platform/uqp-usage-meter/src/main/java/io/uqp/meter/UsageStore.java)
