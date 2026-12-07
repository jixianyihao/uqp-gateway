# UQP 的 Redis Sentinel 生产部署与恢复

适用于一个环境独占的一主二从、三个 Sentinel 和零 PVC 的 Redis。三个 Pod 分别落在三台 Kubernetes 节点上。分析网关（`uqp-gateway`）在转发需要占位的查询前、Meter 在提交计量事件的 Kafka 位点前，都要求同一 Redis 连接上的写入至少获得一个副本确认。在旧主独自存活、另外两台可通信的分区中，少数侧确认不足时停止新的配额放行和计量提交，多数侧选主且副本跟上后可继续服务。托管 Redis 固定可写地址仍可沿用原接入方式。[应用发布配置](../uqp-platform/deploy/k8s-production/README.md) · [Redis WAIT 的保证范围](https://redis.io/docs/latest/commands/wait/)

**上线判定。** 在“旧主与两个副本断开”的实测中，开启副本确认后，五个限额各为 1 的组只运行了五条 SQL。另一次实验中，只有一个分析网关实例长时间连不到 Redis，它仍能为在途查询正常翻页。经过完整的 360 秒租约周期，另一个健康分析网关实例又放行一条，PostgreSQL 同时执行两条同租户 SQL。健康对照组同期续租并持续返回 429。对合同约定任何故障下都不能超放的租户，应在持久准入与引擎终态核实接入前暂缓上线。出现长期续租异常时，暂停受影响租户所有入口的新提交，保留分页和取消，从引擎核对在途记录并排空后再开放。

## 准备资源和凭据

以下 Bash 命令从交付包解压根目录或仓库根目录执行，使用 Helm、kubectl 和 Python 3.10+。`UQP_VALUES` 指向现场完整配置，含已发布至现场镜像仓库的镜像标识。设置目标 Kubernetes context，核对两个 Helm 发布的命名空间、发布名与应用版本。示例使用 `uqp-prod`。若修改命名空间、集群域或 Redis 发布名，同步修改 Sentinel 的三个地址、各角色 URI 和证书 SAN。

```bash
set -euo pipefail
: "${CTX:?设置为目标集群 context}" "${UQP_VALUES:?设置为现场完整 UQP values 路径}"
NS=uqp-prod
REDIS_RELEASE=uqp-redis
UQP_RELEASE=uqp
if [[ -f ./redis-sentinel-cache-0.1.0.tgz ]]; then
  SERVER_CHART=./redis-sentinel-cache-0.1.0.tgz
  SERVER_VALUES=./values-production.yaml
  APP_CHART=./uqp-0.3.0.tgz
  CLIENT_OVERLAY=./redis-sentinel.example.yaml
  CHECK=./check.py
else
  SERVER_CHART=uqp-platform/deploy/examples/redis-sentinel
  SERVER_VALUES=$SERVER_CHART/values-production.yaml
  APP_CHART=uqp-platform/deploy/k8s-production/chart
  CLIENT_OVERLAY=uqp-platform/deploy/k8s-production/redis-sentinel.example.yaml
  CHECK=$SERVER_CHART/check.py
fi
for path in "$SERVER_CHART" "$SERVER_VALUES" "$APP_CHART" "$CLIENT_OVERLAY" "$CHECK" "$UQP_VALUES"; do
  test -r "$path"
done
K=(kubectl --context "$CTX" -n "$NS")
H=(helm --kube-context "$CTX" -n "$NS")
kubectl --context "$CTX" get nodes -L topology.kubernetes.io/zone
"${K[@]}" get namespace "$NS"
```

- **容量。** 生产起配为每个 Redis `maxmemory=12gb`、`noeviction`、容器内存 request 和 limit 各 `32Gi`。三个实例存储相同数据，每台节点另外留足 Sentinel、系统和其他工作负载空间。按 10 万条样本测得的每个去重键约 127–191 字节、每天 400 万条、保留 9 天计算，仅去重键就约需 **4.3–6.4 GiB/实例**。还要算入日用量、账号哈希、在途槽、复制缓冲和内存碎片；全量重同步时可能同时保留新旧数据。故障和内存压力演练使用 Redis `maxmemory=128mb`（128 MiB）。12gb/32Gi 配置已通过 Helm 渲染校验，尚未按生产规模压测；上线前用现场峰值负载至少覆盖一次全量重同步，记录 RSS 峰值、确认延迟和拒写率，再决定现场上限。
- **故障域。** chart 强制不同节点、优先跨可用区；需要承受整区故障时，确认三个实例分散在三个真实可用区。允许三个实例互连 6379/26379、应用访问这两个 TLS 端口以及 Pod DNS 解析。PDB `minAvailable: 2` 用于计划驱逐。资源和网络由现场平台预检。
- **镜像。** UQP 应用使用已包含 Sentinel 建池、证书主机名验证、分析网关与 Meter 副本确认的不可变镜像。Helm 发布版本与镜像 digest 分别核对。旧二进制只认识固定 URI，在滚动期间可能连到过期主地址或绕过副本确认。
- **Kafka 与时间。** 确认 Trino Engine、Proxy 组的完成事件均能到达现场配置的全部输入主题，包括启用的补录主题；核对自然日偏移 `UQP_USAGE_DAY_OFFSET`。准备可描述主题/组、核实保留窗口和各分区位点的运维账号。回放需要一个从未使用的消费组名称及该组的读取权限。

按以下分工通过现场密钥管理系统交付，所有 Redis 密码各自独立且至少为 32 位十六进制。应用各数据 URI 采用 `rediss://<ACL用户>:<已编码密码>@<数据Pod完整域名>:6379/0`，所有角色使用相同库号；启用 Sentinel 后客户端从三个发现地址取得当前主库。避免将 URI、私钥、Secret 导出或带有密码的命令写入工单和日志。

| 放置位置 | 必备内容 |
|---|---|
| Redis 端 Secret `redis-sentinel-auth` | `redis-password`、`sentinel-password` 是内部管理凭据。数据角色用 `quota-password`（供分析网关 `uqp-gateway` 与 Meter 使用），发现角色用 `discovery-password`。 |
| Redis 端 Secret `redis-sentinel-tls` | PEM 格式 `ca.crt`、`tls.crt`、`tls.key`。证书应覆盖 `uqp-redis-0.uqp-redis-headless.uqp-prod.svc.cluster.local` 以及对应的 1、2 号完整 DNS 名，含 `127.0.0.1` IP SAN。若用 EKU 限制用途，节点证书须同时包含 `serverAuth` 和 `clientAuth`，供入站 TLS、复制和 Sentinel 对等连接使用。 |
| UQP 端 ConfigMap `uqp-redis-ca` | `ca.crt` 为应用信任的 Redis/Sentinel CA 公钥证书。 |
| UQP 端 Secret `uqp-redis-secret` | `uri` 使用 `uqp-quota`（仅注入分析网关 `uqp-gateway` 和 Meter；在线网关 `uqp-gateway-serving` 与三个 Proxy 组不连接 Redis）。另外配置 `sentinel-user=uqp-discovery`，**应用 Secret 的 `sentinel-password` 取服务端的 `discovery-password`**。 |

[完整 ACL 与证书约定](../uqp-platform/deploy/examples/redis-sentinel/README.md) · [UQP Sentinel overlay](../uqp-platform/deploy/k8s-production/redis-sentinel.example.yaml)

## 安装 Redis 与建立首个主库

全新环境可以创建空库；迁移时目标是独立的新发布，旧库继续承担业务。本操作只对确认空白的新发布执行。已有集群突然不可用时从“全冷恢复”开始。

```bash
"${H[@]}" lint "$SERVER_CHART" --strict -f "$SERVER_VALUES"
"${H[@]}" install "$REDIS_RELEASE" "$SERVER_CHART" -f "$SERVER_VALUES"
"${K[@]}" get pod -l app.kubernetes.io/instance="$REDIS_RELEASE" -o wide
```

先启动三个 Sentinel，再人工授权首个空主。首次安装单独执行 `helm install`，把等待就绪放在授权之后。下面的管理函数在指定 Pod 内读取容器自身的凭据，使用 TLS，不向终端输出任何密码。

```bash
scli() {
  local pod=$1; shift
  "${K[@]}" exec "$pod" -c sentinel -- sh -c '
    export REDISCLI_AUTH="$SENTINEL_PASSWORD"
    exec redis-cli --tls --cacert /run/redis-tls/ca.crt --raw -p 26379 "$@"
  ' sh "$@"
}
rcli() {
  local pod=$1; shift
  "${K[@]}" exec "$pod" -c redis -- sh -c '
    export REDISCLI_AUTH="$REDIS_PASSWORD"
    exec redis-cli --tls --cacert /run/redis-tls/ca.crt --raw -p 6379 "$@"
  ' sh "$@"
}
for i in 0 1 2; do
  for attempt in {1..60}; do
    if [ "$(scli "$REDIS_RELEASE-$i" PING 2>/dev/null || true)" = PONG ]; then break; fi
    sleep 2
  done
  test "$(scli "$REDIS_RELEASE-$i" PING)" = PONG
  scli "$REDIS_RELEASE-$i" SENTINEL get-master-addr-by-name mymaster
done
```

首次建库应核实三个 Pod 是本轮的 UID、未处于删除中，三个 Sentinel 均响应并指向 **0 号**的完整域名与端口 6379。初始主尚未启动时，等待 Sentinel 完成彼此发现或等待 Redis Pod Ready 都可能阻塞引导。确认这是目标环境首次建库后执行一次：

```bash
"${K[@]}" exec "$REDIS_RELEASE-0" -c redis -- touch /run/cache/allow-bootstrap
"${K[@]}" rollout status statefulset/"$REDIS_RELEASE" --timeout=10m
for i in 0 1 2; do
  scli "$REDIS_RELEASE-$i" SENTINEL ckquorum mymaster
  scli "$REDIS_RELEASE-$i" SENTINEL get-master-addr-by-name mymaster
  rcli "$REDIS_RELEASE-$i" INFO replication
done
```

验收为三个 Sentinel 可用且指向同一主，两副本均 `master_link_status:up`，主库 `min_slaves_good_slaves:2`。主探针在该字段至少为 1 时可就绪。再核对三个实例的 `CONFIG GET maxmemory maxmemory-policy`、实际 requests/limits 和证书有效期。以对应应用账号从应用网络检查 Sentinel 查主、配额写和 `WAIT` 权限；要求连错 SAN 时客户端拒绝连接。

用下列只读巡检复核三个不同节点上的完整冗余。运行账号需有目标命名空间的 Pod 查询和 `pods/exec` 权限。脚本在 Pod 内读取角色、配置与法定票数，输出 JSON；正常时 `full_redundancy` 为 `true` 且返回码为 0。自定义 kubeconfig 时追加 `--kubeconfig <路径>`；集群域与默认 `cluster.local` 不同时传入实际域名。

```bash
python3 "$CHECK" --context "$CTX" --namespace "$NS" --release "$REDIS_RELEASE" \
  --cluster-domain "${CLUSTER_DOMAIN:-cluster.local}"
```

## 全新上线和从现有 Redis 切换

**全新环境**确认没有已在跑的查询和本窗口内历史用量、已创建现场应用 Secret、CA 和其余 UQP 发布依赖后，执行以下命令。保持分析入口关闭，直到 Meter 和分析网关（`uqp-gateway`）上线并通过下文的测试租户检查（在线网关 `uqp-gateway-serving` 与三个 Proxy 组不连接 Redis）。

```bash
"${H[@]}" upgrade --install "$UQP_RELEASE" "$APP_CHART" \
  -f "$UQP_VALUES" -f "$CLIENT_OVERLAY" --wait --timeout 40m
"${K[@]}" rollout status deployment/uqp-usage-meter --timeout=10m
```

**已有外部 Redis 或本窗口内存在业务历史**时，按以下顺序切换。

1. **冻结新准入、管理变更和自动发布。** 暂停 GitOps 自动回滚、定时提交、所有能提交新查询的入口（包括集群内直连）和用量清零等写操作。旧分析网关、Proxy 组、Meter 暂时保留，让已有查询能够取页、取消、上报完成。记录旧 release revision、镜像 digest、Secret 版本、Kafka 组/主题/时区和目标变更。备份留在现场密钥系统。
2. **排空实际执行并建立旧库基准。** 从 Trino Engine、Spark Engine 和各 Proxy 组验证无排队或运行查询，Proxy 实例的 `activeQueries` 和 `cachedResultBytes` 已归零。等待完成事件全部发布，旧 Meter 在每个输入分区的已提交位点追至记录的截止位点；再次检查迟到事件和消费错误。记录有效 7 个自然日内**全部**资源组及账号的 CPU/Spark 日桶、去重标记和并发占位状态，并保存人工清零/修正审计。可对静止旧库用限速 `SCAN` 按 `uqp:usage:rg:*`、`uqp:usage:acct:*` 取 `GET`/分批 `HSCAN` 结果，同步记录键的到期时间。避免在生产用 `KEYS *`。旧库和其发布配置保留至迁移验收结束。
3. **确认能重建整个有效窗口。** 对每个分区记录 Kafka 最早、最新及截止位点，证明完整覆盖今天和之前六个自然日所需的完成记录、迟到记录及历史补录。保留不足时先从可信审计归档补齐并核对；结算窗口内有人工清零时，完成事件本身无法还原清零后的实际余额。以冻结旧库的日桶和重置审计逐项对账，对未能解释的差额保持入口关闭。[补录与历史归档](../uqp-platform/deploy/usage-archive/README.md)
4. **停旧 Meter，启动独立新消费组。** 记录完截止位点后将旧 Meter 缩至零并确认旧 Pod 已退出。从此刻起保持旧库只读。用现场发布流程把 `uqp-redis-secret` 的 `uri` 和发现凭据切到新库、创建应用 CA ConfigMap，并在 `uqp-production-settings` 中把 `UQP_KAFKA_GROUP_ID` 设为新建的组，保留所有输入主题及原日偏移。所有新 Meter 副本使用这同一个组。首次消费从保留的最早位点开始，Meter 跳过超出 7 日窗口的记录。

   ```bash
   METER_REPLICAS=$("${K[@]}" get deployment/uqp-usage-meter -o jsonpath='{.spec.replicas}')
   test "$METER_REPLICAS" -gt 0
   "${K[@]}" scale deployment/uqp-usage-meter --replicas=0
   if [ -n "$("${K[@]}" get pods -l app=uqp-usage-meter -o name)" ]; then
     "${K[@]}" wait --for=delete pod -l app=uqp-usage-meter --timeout=5m
   fi
   # 由密钥/配置发布流程更新上文列出的应用 Secret、CA 和消费组，然后发布新客户端。
   "${H[@]}" upgrade --install "$UQP_RELEASE" "$APP_CHART" \
     -f "$UQP_VALUES" -f "$CLIENT_OVERLAY" --wait --timeout 40m
   "${K[@]}" scale deployment/uqp-usage-meter --replicas="$METER_REPLICAS"
   "${K[@]}" rollout status deployment/uqp-usage-meter --timeout=10m
   ```

   若 UQP Pod 模板或镜像未变化，Secret/ConfigMap 注入的环境变量会继续使用旧值；在入口关闭、查询已排空期间重启相应 Deployments，核对所有新 Pod 的 UID、镜像和非敏感 Sentinel 配置。正常运行保留新组，使正常消费沿用本次已验证的位点。
5. **验账再放量。** 在 Kafka 运维机对每个输入分区确认新组已越过截止位点且 lag 归零，无计量解析/数据错误。按原时区逐 RG、逐账号、逐引擎与两个库的日桶核对，再核对 1 日/7 日合计。已知清零、迟到事件、跨午夜和恢复主题重复投递要逐笔解释；有缺失或重置历史时保留隔离，依据旧库有效日桶和授权审计修复后重验。确认新库无残留活跃占位，再受控放行测试租户，实跑并发上限、预期 429、异常 503、重复完成只计一次以及分页/取消。确认实际业务结果后分批恢复入口与自动发布。

   ```bash
   : "${KAFKA_BOOTSTRAP:?}" "${KAFKA_ADMIN_CLIENT_CONFIG:?}" "${NEW_GROUP:?}"
   kafka-consumer-groups.sh --bootstrap-server "$KAFKA_BOOTSTRAP" \
     --command-config "$KAFKA_ADMIN_CLIENT_CONFIG" --group "$NEW_GROUP" --describe
   PRIMARY=$(scli "$REDIS_RELEASE-0" SENTINEL get-master-addr-by-name mymaster | head -1 | cut -d. -f1)
   # 填入实际 rg/account/日期；对账清单需覆盖所有有效日桶，下面仅示范读取一项。
   rcli "$PRIMARY" GET "uqp:usage:rg:{${RG:?}}:cpu:${DAY:?YYYYMMDD}"
   rcli "$PRIMARY" HGET "uqp:usage:acct:{${RG}}:cpu:${DAY}" "${ACCOUNT:?}"
   ```

## 日常监控、升级和回退

| 信号 | 操作 |
|---|---|
| Redis/Sentinel | 检查三张主地址视图、`CKQUORUM`、连接副本数、健康副本计数、复制 offset 差、全量同步次数、主变更事件和 Pod Ready。持续少于一个健康副本会导致拒写。 |
| 容量 | 跟踪 `INFO memory` 的 `used_memory`、`used_memory_rss` 和 `maxmemory`，以及容器工作集、OOMKilled、`INFO stats` 的 `evicted_keys`（预期不增长）、`INFO errorstats` 的 OOM 和 NOREPLICAS。预留处理时间；集群已满时切主仍然会拒写。 |
| UQP | 分开监控并发已满的 429、配额不可确认的 503 和 `uqp_slot_bypassed_total`。对 Meter 观察每分区 Kafka lag、`uqp_usage_meter_redis_retries_total`、`uqp_usage_meter_lag_seconds`，以及 `uqp_usage_meter_processed_total` 的计量、重复、解析及 Redis 错误趋势。 |

常规升级前等待三个 Sentinel 视图一致、两副本追平、业务用量无积压；保留证书、完整 values 和镜像版本。逐节点维护，每次等到另一副本能承接、原节点恢复为健康副本后再动下一台。更新代码或 ConfigMap 后检查实际 rollout 和首次成功业务写。三个实例共用单套 TLS 服务端证书和部分对等凭据；CA 轮换先让所有服务端和客户端同时信任新旧 CA，再逐步换证，最后移除旧 CA。单密码角色不支持无缝新旧双密码滚动，尤其是复制和 Sentinel 对等凭据。优先按上述迁移流程切换到新凭据的独立 release；原地轮换须安排停准入与可恢复的维护窗口。

如果新库还未接收真实业务，可在入口仍关闭时恢复旧 Secret/配置、旧消费组与兼容镜像，并核对旧组追平后恢复流量。如果新库已接收业务，先按同样方式冻结入口、排空和对账，再把要回退到的旧库作为目标重建/追平。**单独执行 `helm rollback` 不会移动 Redis 内存、回拨 Kafka 位点或恢复外部 Secret。** 旧二进制需要可写固定 URI，必须同时恢复正确的接入方式；访问过期旧主会得到 `READONLY`。

## 全冷恢复与保证范围

当三个数据实例都丢失，保持新准入和管理写关闭，先检查幸存 Redis、真实后端查询、未发布的完成事件及可用审计材料。确认剩余查询已完成或确已取消，明确接受从空库重建，再按安装章节授权一次性空主，并以全新 Kafka 组执行整个有效窗口的回放和对账。既有消费组的 committed offset 不会随 Redis 丢库自动倒退。分页结果依赖原 Proxy 实例进程（`uqp-spark-adapter` / `uqp-db-adapter`），无法从 Kafka 重建；需要由调用方确认查询结果后决定是否重新提交。

服务的恢复时间由检测、选举、首个健康副本、客户端重连及业务重试共同决定，现场以故障到**首笔成功准入/可核对的计量提交**衡量。单次演练的秒数不能代替生产 RTO。Redis 异步复制和 `WAIT 1` 无法提供所有故障下 RPO=0；整集群内存丢失的恢复边界取决于完整事件、已确认的管理变更和后端状态。pending 占位 60 秒，已绑定占位 360 秒并按查询访问续租，完成墓碑 60 秒；长时间无法绑定或续租的后端查询可能继续运行。计量按结束时间计入自然日，窗口 7 天，日桶和去重标记在事件日后第 9 天的起始时刻到期。对任何故障下都要求绝不突破的硬上限，需要事务化的持久准入记录和后端终态核实。[准入与租约实现](../trino-gateway/uqp-gateway-plugin/src/main/java/io/trino/gateway/uqp/quota/RedisQuotaManager.java) · [计量窗口与去重](../uqp-platform/uqp-usage-meter/src/main/java/io/uqp/meter/UsageStore.java)
