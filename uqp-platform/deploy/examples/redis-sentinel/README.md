# UQP Redis Sentinel

此 chart 在三个 Kubernetes 节点上部署 1 主 2 从和 3 个 Sentinel，每个 Pod 运行一个 Redis 和一个 Sentinel。Redis 关闭 RDB 和 AOF，数据与运行配置保存在内存型 `emptyDir`。三个数据 Pod 同时丢失后需要从业务系统恢复。

## 生产配置

使用 `values-production.yaml` 开启 TLS 和应用 ACL。Redis 数据端口 6379、Sentinel 端口 26379、主从复制和 Sentinel 节点通信均使用 TLS。应用使用服务端 CA 和具名 ACL 账号认证。默认 values 保留了明文测试环境的配置。

生产覆盖值为每份 Redis 数据集设置 `maxmemory: 12gb`，每个 Redis 容器预留 32 GiB，另计 Sentinel 和节点系统开销。估算依据是每天 400 万个需计量的唯一完成事件、去重窗口 9 天。在 Redis 8.8.4 上各写入 10 万个带过期时间的短、长查询 ID，增量内存分别约 127、191 字节/键，外推 3600 万个去重键约占 4.27–6.41 GiB。额度、查询归属、连接和复制也占内存，全量同步时可能同时保留两份数据。此数值用于初次选型；正式放量前应以现场键长和峰值测量 `used_memory`、容器 RSS、复制追平时间及 Kafka 消费延迟。

在目标命名空间预建两个 Secret。下表中的每个密码独立生成，使用至少 32 位十六进制字符。

| Secret | 键 | 使用方 |
|---|---|---|
| `redis-sentinel-auth` | `redis-password` | Redis 的内部 `default` 管理账号，用于启动保护、复制及 Sentinel 对 Redis 的管理 |
| 同上 | `sentinel-password` | Sentinel 的内部 `default` 管理账号，用于节点通信和启动保护 |
| 同上 | `quota-password` | `uqp-quota`，分析 Gateway 和 Meter 使用；可操作配额与计量键、执行 `WAIT` |
| 同上 | `discovery-password` | `uqp-discovery`，应用连接 Sentinel 查询主地址、订阅 `+switch-master` |
| `redis-sentinel-tls` | `ca.crt`、`tls.crt`、`tls.key` | PEM 格式 CA、公钥证书链、私钥，用于 Redis 和 Sentinel 的 TLS 监听 |

Redis 和 Sentinel 向客户端通告各 Pod 的完整域名。证书 DNS SAN 应包含以下三个名称，IP SAN 加入本地探针使用的 `127.0.0.1`。示例发布名为 `uqp-redis`、命名空间为 `uqp`，可替换成实际的发布名、命名空间和集群域名。

```text
uqp-redis-0.uqp-redis-headless.uqp.svc.cluster.local
uqp-redis-1.uqp-redis-headless.uqp.svc.cluster.local
uqp-redis-2.uqp-redis-headless.uqp.svc.cluster.local
```

将 CA 与相应角色的密码交付给 UQP。Sentinel 发现使用上述三个地址的 26379 端口，主组名为 `mymaster`。数据连接使用 Sentinel 返回的 Pod 域名，由客户端验证服务端证书与域名。Redis 和 Sentinel 的内部管理密码以及 TLS 私钥由服务端单独保管。

## 首次安装与故障恢复

```sh
helm install uqp-redis ./uqp-platform/deploy/examples/redis-sentinel -n uqp \
  -f ./uqp-platform/deploy/examples/redis-sentinel/values-production.yaml
```

全新环境确认允许从空库开始后，对 0 号 Pod 授予一次性建库许可。此操作在首次安装完成时解除启动等待，随后可以检查 StatefulSet 就绪。日常滚动维护和单节点故障由 Sentinel 和启动脚本处理。

```sh
kubectl -n uqp exec uqp-redis-0 -c redis -- touch /run/cache/allow-bootstrap
kubectl -n uqp rollout status statefulset/uqp-redis
```

三个 Pod 并行启动，headless Service 在 Pod 尚未就绪时也发布 DNS。Redis 重启后等至少两个 Sentinel 指向另一个存活的主节点，先绑定回环地址以副本身份同步，追平后开放对外连接。主节点的就绪探针要求至少一个符合写入延迟限制的副本。三个 Sentinel 都能被发现且 Redis 正在等待建库许可时，Redis Pod 仍显示未就绪。

若发生大面积故障，先核实所有幸存实例及业务记录，再决定是否创建空库。更换证书和账号时，确保各节点间凭据兼容并验证主从同步后再逐节点滚动。
