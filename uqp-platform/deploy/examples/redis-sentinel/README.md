# UQP Redis Sentinel

此 chart 在三个 Kubernetes 节点上部署 1 主 2 从和 3 个 Sentinel，每个 Pod 运行一个 Redis 和一个 Sentinel。Redis 关闭 RDB 和 AOF，数据与运行配置保存在内存型 `emptyDir`。三个数据 Pod 同时丢失后需要从业务系统恢复。

## 生产配置

生产部署使用 `values-production.yaml`。默认 `applicationAcl: true`、`tls.enabled: false`，数据端口为 6379，Sentinel 发现端口为 26379。分析网关和 Meter 通过具名账号连接受控内网的 Redis。独立测试使用的基础 `values.yaml` 保留小容量、两个管理密码的演示配置。

[Redis 生产手册](../../../../docs/redis-sentinel-production.md#准备资源和凭据)维护容量基线、四个独立密码与具名账号的对应关系，以及跨集群 TLS 的配置。UQP 的同一份现场 `release.yaml` 用于初装、升级和迁移，见[生产 Helm 发布](../../k8s-production/README.md#helm-发布)。

## 首次安装与故障恢复

首次安装按[建主与只读巡检步骤](../../../../docs/redis-sentinel-production.md#安装-redis-与建立首个主库)执行。确认这是允许从空库开始的新 release、三个 Sentinel 全部指向 0 号 Pod 后，才向该 Pod 授予一次性建库许可。`check.py` 按 Pod 的传输模式校验完整冗余。其输出应为 `full_redundancy=true`，再执行[切主后的业务验收](../../k8s-production/README.md#redis-切主后的业务验收)。

三个 Pod 并行启动，headless Service 在 Pod 尚未就绪时也发布 DNS。Redis 重启后等至少两个 Sentinel 指向另一个存活的主节点，先绑定回环地址以副本身份同步，追平后开放对外连接。主节点的就绪探针要求至少一个符合写入延迟限制的副本。三个 Sentinel 都能被发现且 Redis 正在等待建库许可时，Redis Pod 仍显示未就绪。

若三个数据实例同时丢失，先冻结分析准入并核实幸存实例、后端在途查询与 Kafka 完成记录，再决定是否授权空主。按[全冷恢复与保证范围](../../../../docs/redis-sentinel-production.md#全冷恢复与保证范围)恢复有效窗口并核对用量。
