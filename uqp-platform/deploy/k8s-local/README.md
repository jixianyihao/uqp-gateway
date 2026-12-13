# UQP 开发与本机部署（Docker Desktop Kubernetes）

本机示例的 `uqp-client` 预设工作台地址，`bd-cli save` 和 `bd-cli run` 默认使用工作台。需要离线书签时加 `--local`。跨端验收可单独运行 `verify-all-e2e.py --only workspace_cli`，详见 [CLI 与 Workspace 手册](../../../docs/workspace-cli.md)。

本手册包括模块源码、单元测试和本机 Kubernetes 联调。生产环境使用[Helm 发布手册](../k8s-production/README.md#helm-发布)。

<a id="modules"></a>

## 代码目录

`uqp-platform/` 下有两个独立的 Maven 构建入口，均使用 JDK 25。平台服务、Redis 客户端和 `bd-cli` 由 [UQP 父 POM](../../pom.xml) 聚合，`bd-cli` 编译为 Java 11 字节码。网关源码在 `uqp-platform/trino-gateway/`，由[网关父 POM](../../trino-gateway/pom.xml) 聚合上游 Web UI、`gateway-ha` 和 `uqp-gateway-plugin`。CI 分别在两个目录运行 Maven。[CI 构建命令](../../../.github/workflows/uqp.yml)

| 模块 | 用途 |
|---|---|
| [gateway-ha](../../trino-gateway/gateway-ha) 和 [uqp-gateway-plugin](../../trino-gateway/uqp-gateway-plugin) | 前者提供带契约测试的[网关扩展点](../../../docs/unified-query-gateway-design.md#gateway-extension-points)。后者从 `UqpGatewayModule` 接入身份、权限、并发占位和路由，由 `uqp.mode` 选择分析或在线入口。 |
| [uqp-console](../../uqp-console) | 管理接口与 UQP 网页。React 19、TypeScript、Vite 7 源码在 `web/`，构建结果随模块的 `src/main/resources/ui/` 发布。 |
| [uqp-adapter](../../uqp-adapter) | DB Proxy 和 Spark Proxy 共用镜像，分别连接业务数据库和 Spark Connect。 |
| [uqp-usage-meter](../../uqp-usage-meter) | 消费 Kafka 完成事件，释放并发占位，将用量记入 Redis。 |
| [uqp-sql-parser](../../uqp-sql-parser) | Python 与 sqlglot 服务，解析分析网关收到的非 Trino SQL。 |
| [bd-cli](../../bd-cli) | 基于 Trino CLI 484 的查询工具，支持用 `--cid` 选择数据源，用 `BD_CLI_CA_FILE` 或 truststore 信任网关。 |
| 本机部署 | [infra/](infra/) 提供依赖与模拟企业服务，[apps/](apps/) 保存 UQP 清单，[docker/](docker/) 和 [scripts/](scripts/) 提供构建、部署和测试入口。 |

## 构建与部署

从仓库根目录启动。开发机需有 Docker Desktop Kubernetes、`docker-desktop` context、Bash、Python 3 和 OpenSSL（可用 `OPENSSL_BIN` 指定）。首次构建需要访问镜像和依赖仓库，Maven 依赖会缓存在 `uqp-m2-cache`。本机运行 Trino 484（`tpch`、`memory`）、Spark Connect 4.0.5、测试 MySQL、PostgreSQL、Kafka、Redis 和模拟企业服务。

```bash
cd uqp-platform/deploy/k8s-local/scripts
./build.sh      # 构建全部 jar 和镜像，镜像标签取自构建时间
./deploy.sh     # 按顺序部署上一次构建出的镜像，每一步等就绪再继续
```

- 只构建一部分：`./build.sh --only gateway,adapter`；跳过单元测试：`--skip-tests`。
- `build.sh` 将六个本机镜像的标签记录在 `.generated/image-tags.json`。可选组件为 `gateway,adapter,console,meter,client,parser`。
- 部署指定标签时，在脚本目录运行 `./deploy.sh --tag "$TAG"`，`TAG` 取已构建的镜像标签。
- 部署顺序：Secret 和网络隔离规则 → PostgreSQL 15、Redis、Kafka、Spark Connect、模拟服务 → 建 Kafka 审计主题（任务 `uqp-kafka-topics`）→ 建库建用户（任务 `uqp-postgres-setup`）与 Trino → 平台服务。
- 平台服务的镜像标签由 `deploy.sh` 通过 kustomize 写入；`apps/` 下新增清单时同时加进 `apps/kustomization.yaml`。
- PostgreSQL、Redis、Kafka 的数据，以及在线网关（`uqp-gateway-serving`）最近一次拿到的配置快照，都在 PVC 上，重启不丢。

<a id="unit-tests"></a>

## 单元测试

在仓库内打开 Bash，先进入 `uqp-platform/`。Java 单测使用本机构建流程准备的 `uqp-maven-builder:25` 镜像和 `uqp-m2-cache` 缓存卷。

```bash
cd "$(git rev-parse --show-toplevel)/uqp-platform"

# Java 模块。在 -pl 后选择 uqp-console、uqp-adapter、uqp-usage-meter 或 bd-cli
docker run --rm -v uqp-m2-cache:/root/.m2 -v "$PWD:/src:ro" uqp-maven-builder:25 sh -c 'set -e; mkdir -p /b; tar -C /src --exclude=./trino-gateway --exclude=target --exclude=.generated -cf - . | tar -C /b -xf -; cd /b; mvn -B -T 1 -pl uqp-console -am test'

# SQL 解析服务
docker run --rm -v "$PWD/uqp-sql-parser:/src:ro" python:3.12-slim-bookworm sh -c 'cp -r /src /t && cd /t && pip install -q --require-hashes -r requirements-test.txt && python -m pytest -q'

# 本机部署脚本和清单
docker run --rm -v "$PWD/deploy/k8s-local:/src:ro" python:3.12 sh -c 'mkdir /t && tar -C /src --exclude=.generated --exclude=__pycache__ -cf - . | tar -C /t -xf - && cd /t/scripts && pip install -q pytest pyyaml && python -m pytest -q tests'
```

在同一 `uqp-platform/` 目录运行 `./deploy/k8s-local/scripts/build.sh --only gateway` 会测试网关插件与扩展点契约，随后构建本机网关镜像。上游集成测试使用 Docker Testcontainers。

## 端到端测试

从仓库的 `uqp-platform/deploy/k8s-local/` 目录运行。脚本先把自己拷进 uqp-client Pod，在那里发网络请求；看日志、Kafka、Redis、指标和扩缩容的检查在本机用 kubectl 做：

```bash
python3 scripts/verify-all-e2e.py            # 全部
python3 scripts/verify-all-e2e.py --list     # 各部分和它们的前提
python3 scripts/verify-all-e2e.py spark e2   # 只跑这几部分
```

- 每部分结束时报 PASS、FAIL（第一处失败）或 SKIP（原因），有 FAIL 时退出码为 1。
- `--tenancy` 加跑租户 E7；`--no-outage` 跳过 E3（把 console 缩到 0 约一分钟，并重启在线网关 `uqp-gateway-serving`）。
- 会改共享设置的部分（限额、网段、在线服务账号、租户）结束时改回原值，失败时也一样。

## 证书、密钥和密码

全部由 `scripts/init-certs-and-secrets.py` 生成，放在 `.generated/`（不进 git，也不进 Docker 构建上下文）。`deploy.sh` 每次先运行它：

- 只补缺少的，已有的一律保留，然后写出 `.generated/00-secrets.yaml` 供部署使用。
- 包括：内部 CA（10 年）和 4 张叶子证书（5 年：网关、console、两个跨集群中转）、转发签名密钥 `k1`、console 签发密钥 `c1`、数据源加密主密钥（按版本保存）、两个 console 内部 token、SCS token、在线入口查询号 HMAC 密钥、Redis 密码、PostgreSQL 的 postgres / uqp_admin / trino_rg / uqp_console_rg 密码、Trino 节点间共享密钥、业务模拟库 root 密码。token 和密码都是随机生成的。
- console 内部 token 一个调用方一份（Secret `uqp-internal-tokens`）：在线网关（`uqp-gateway-serving`）只挂 `serving`，只能取配置快照；DB Proxy（`uqp-db-adapter`）只挂 `adapter`，只能取数据源凭据；console 两份都挂；Spark Proxy（`uqp-spark-adapter`）不需要。两份都打不开 console 的管理接口，管理接口要先登录。
- console 写 Trino Engine 保护上限（底层 Trino 原生资源组）用自己的数据库账号（Secret `uqp-console-trino-rg`，含 `url`、`user`、`password`）：角色 `uqp_console_rg` 只能增删改查 `trino_rg` 库里的行（及对应序列），表由 Trino 自己建。
- 部署前会核对集群里正在用的主密钥、console 签发私钥、PostgreSQL 超级用户密码和内部 CA：内容变了、或本地少了最新的一版就停下（`.generated/` 丢了重新生成或换成旧备份，会让已加密的数据源密码解不开、数据库进不去）。轮换新增的版本、按下表删掉的旧版本不受影响。所以 `.generated/` 要单独备份。
- 业务模拟库（uqp-biz-mysql）的 `biz_ro` / `biz_rw` 密码是测试固定值，console 种子数据和 e2e 脚本都用它们，不属于平台密钥。

轮换某一项：`python3 init-certs-and-secrets.py --rotate <名称>`，然后运行 `deploy.sh`，再按脚本提示重启相关服务。

| 名称 | 做法 |
|---|---|
| `gateway-tls`、`console-tls`、`relay-a-mtls`、`relay-b-mtls` | 用原 CA 重签叶子证书 |
| `master-key` | 新增下一个版本并设为当前版本；旧版本保留用于解密，console 重加密完旧数据后才能删 |
| `forward-sign`、`console-sign` | 新增下一个 kid；部署后再切换使用中的 kid，旧 kid 不再使用后删掉对应文件再部署 |
| `internal-token-serving`、`internal-token-adapter`、`scs-token`、`serving-hmac`、`redis-password`、`trino-shared-secret` | 重新生成 |
| `postgres-admin-password`、`trino-rg-password`、`console-trino-rg-password` | 重新生成；`uqp-postgres-setup` 在部署时把新密码设进数据库 |
| `postgres-superuser-password` | 重新生成，旧值留在 `values/postgres-superuser-password.previous`；部署时 `uqp-postgres-setup` 用旧值登录一次，把 PostgreSQL 超级用户改成新值。部署完成前不要再轮换这一项 |
| `biz-mysql-root-password` | 重新生成；业务模拟库重启时按新密码重建（它的数据本来就在启动时重建） |

内部 CA 采用双根过渡，见[系统设计的密钥轮换表](../../../docs/unified-query-gateway-design.md#key-rotation)。

### 一次换掉几项（例如泄露过的值）

在 `scripts` 目录下依次执行，例如：

```bash
python3 init-certs-and-secrets.py --rotate scs-token postgres-admin-password postgres-superuser-password
./deploy.sh
kubectl --context docker-desktop -n uqp rollout restart <上一步脚本打印的服务>
```

部署时 `uqp-postgres-setup` 先把 PostgreSQL 超级用户换成新密码（日志里有 `superuser password switched to the rotated one`），再把 uqp_admin 设成新密码；重启后的 console、网关、Spark Proxy（`uqp-spark-adapter`）和 Spark Connect 用上新值。核对：`kubectl -n uqp logs job/uqp-postgres-setup` 没有报错，e2e 全部通过。

## Redis

本机清单部署一台 Redis，使用 `uqp-redis:6379` 和 PVC。分析网关或 Meter 连接异常时，先在本机集群检查服务端是否响应，再核对应用引用的 `uqp-redis-secret`。生产 Sentinel 的查主和切换使用[生产运行手册](../../../docs/redis-sentinel-production.md)。

```bash
kubectl --context docker-desktop -n uqp exec statefulset/uqp-redis -- redis-cli PING
```

- 要密码（Secret `uqp-redis-secret`）。网关在 `uqp.redis.uri` 里用 `${ENV:UQP_REDIS_PASSWORD}` 取它，usage meter 在 `UQP_REDIS_URI` 里用 `$(UQP_REDIS_PASSWORD)` 取它。进 Redis 容器执行 `redis-cli` 会自动带上密码。
- 内存上限 256MB，满了直接报错而不是淘汰键（淘汰会丢掉并发占位和用量）。每个计费查询的去重标记约 110 字节、留 9 天。生产容量应按实际事件量和保留窗口估算，见[生产容量基线](../../../docs/redis-sentinel-production.md#准备资源和凭据)。

## Kafka 审计主题

`uqp-audit-gateway`、`uqp-audit-adapter`、`uqp-audit-trino` 由任务 `uqp-kafka-topics` 建好：3 个分区，单条消息上限 5MiB，保留 7 天（usage meter 在 Redis 数据丢失后可从 7 天前重算用量）。Kafka 不再自动建主题，写错主题名会直接报错。生产主题由现场 Kafka 团队按[主题与 ACL 约定](../k8s-production/README.md#36-公共-kafka-主题与-acl-矩阵)创建。

## 网络隔离（NetworkPolicy）

`infra/10-network-policies.yaml` 为每个服务列出允许连它的 Pod：

| 服务 | 只接受 |
|---|---|
| 分析网关（`uqp-gateway`）8443 | uqp-client、console、跨集群中转 Pod（标签 `uqp.io/relay=true`）、带标签 `uqp.io/gateway-client=true` 的命名空间 |
| 在线网关（`uqp-gateway-serving`）8443 | uqp-client（本地模拟在线服务调用方）、中转 Pod、带上述标签的命名空间 |
| 两个网关的指标端口 9404 | `monitoring` 命名空间（Prometheus） |
| console 8443 | 在线网关、两组 DB Proxy（`uqp-db-adapter`）、uqp-client（e2e 登录后调管理接口） |
| DB Proxy（`uqp-db-adapter`）、Spark Proxy（`uqp-spark-adapter`）8080 | 分析网关与在线网关 |
| Trino 8080 | 分析网关与在线网关；console（登记 Trino Engine 时读 `/v1/info` 里的 environment，这个接口不用登录，其余接口都要网关签名）；uqp-client 只为 e2e 检查“不带网关签名直连 Trino 会被拒” |
| Spark Connect 15002 | Spark Proxy（`uqp-spark-adapter`） |
| SQL 解析服务 8090 | 分析网关 |
| Redis 6379 | 分析网关、usage meter |
| PostgreSQL 5432 | 分析网关、console、Trino、`uqp-postgres-setup` |
| Kafka 9092 | 网关、adapter、Trino、usage meter、`uqp-kafka-topics`、Kafka 自己 |

- 本机集群的网络插件 kindnet 会执行这些规则。Pod 总能收到本节点的流量，所以探针不受影响；`kubectl exec` 和 `kubectl port-forward` 不走 Pod 网络，也不受影响。
- 模拟的企业服务（uqp-mock-enterprise）和业务模拟库（uqp-biz-mysql）代表集群外的系统，不加限制。
- 本地打开 console：`kubectl -n uqp port-forward svc/uqp-console 8443`，浏览器访问 `https://localhost:8443/ui/`，信任 `.generated/ca.crt`。

## 指标与告警

- 两个网关在 9404 端口出 Prometheus 指标（镜像里的 JMX 代理，配置 `docker/gateway-jmx-exporter.yaml`）：JVM 指标，以及 `uqp_config_age_seconds`、`uqp_config_reload_failures_total`、`uqp_config_problems`、`uqp_serving_snapshot_age_seconds`、`uqp_slot_bypassed_total`、`uqp_audit_dropped_total`。usage meter 在 8081 的 `/metrics`（由 Prometheus Java 客户端输出，附带标准 `jvm_*`/`process_*` 指标）。Pod 上带 `prometheus.io/*` 注解。
- 本地没有 Prometheus，查看用：`kubectl -n uqp exec deploy/uqp-gateway -- curl -s localhost:9404/metrics`。
- 接入 Prometheus 后配这些告警：

| 条件（PromQL） | 级别 | 说明 |
|---|---|---|
| `uqp_config_age_seconds > 120`，持续 5 分钟 | 工单 | 分析网关读不到配置库，正用上一份配置 |
| `increase(uqp_config_reload_failures_total[10m]) > 0` | 工单 | 配置库有表读失败，同上 |
| `uqp_serving_snapshot_age_seconds > 300` | 工单 | 在线网关拿不到 console 快照，正用 PVC 上的缓存 |
| `increase(uqp_audit_dropped_total[5m]) > 0`，持续 5 分钟 | 工单 | 审计记录在丢，查 Kafka |
| `increase(uqp_slot_bypassed_total[5m]) > 0` | 工单 | Redis 不可用，查询未经并发和用量检查直接放行 |
| `uqp_usage_meter_lag_seconds > 300`，持续 10 分钟 | 工单 | 本实例上次取到的完成事件已超过五分钟，检查 Redis 入账重试，并核对 Kafka 消费组各分区的积压 |
| `up{job=~".*uqp.*"} == 0`，持续 2 分钟 | 紧急 | 网关或 usage meter 没有指标，可能已停 |
| 证书剩余不足 30 天（如 blackbox 探测的 `probe_ssl_earliest_cert_expiry - time() < 30*86400`） | 工单 | 按上面的轮换表重签 |

## Trino

- **Trino Engine 保护上限**（底层由 Trino 原生资源组实现）只给单个 Trino Engine 兜底：Trino 从 PostgreSQL 的 `trino_rg` 库读取原生资源组配置（每秒刷新），按网关写入的 `uqp.wl` 标签把查询分到 `global` 下的三部分：`ETL`、`ADHOC`、`AGENT` 进 `analytic`，`SERVING` 进 `serving`，其余进 `other`。内存写绝对值。
- 表由 Trino 启动时自己创建。`uqp-postgres-setup` 只在这个 Trino Engine（environment `uqp_local_trino`）还没有任何原生资源组配置时写入初始值，按本机单节点（堆 1GB，查询可用约 0.7GB）定；重跑不会重复写，也不会覆盖 console 写过的值。之后在 console 的「资源池管理 → Trino Engine」（Trino Engine 保护上限）页面改，写入后约 1 秒生效。
- 本地只有 `tpch` 和 `memory` 两个 catalog。加 Hive catalog 时必须设 `hive.non-managed-table-creates-enabled=false`，否则建表时指定已有数据的存储位置，就能读到自己没有权限的数据。

## 在线入口

- 在线网关（`uqp-gateway-serving`）走标准 Trino 协议；自定义的同步/异步 HTTP 接口（`/uqp/v1/query/**`）默认关闭，返回 403。
- 它不连配置库、Redis 和解析服务，每 30 秒通过 HTTPS 从 console 拉一次配置快照，存到 PVC `uqp-gateway-serving-cache`。console、PostgreSQL、Redis 都停了也照常服务；重启后先用 PVC 上的快照，PVC 也没有时才用 `apps/02-gateway-serving.yaml` 里的种子快照。

## 本机登录与排障

模拟登录账号见 [模拟企业服务配置](infra/05-mock-enterprise.yaml)。首次进入 Console 可用 `person-vip` 登录。预置数据源编号为 10（Trino）、30（Spark）和 48（测试 MySQL）。从测试客户端检查分析入口：

```bash
kubectl --context docker-desktop -n uqp exec deploy/uqp-client -- bd-cli --access-token person-vip --cid 10 --execute 'SELECT 1'
```

| 现象 | 检查方法 |
|---|---|
| 构建标签缺失或部署时找不到镜像 | 首次运行完整的 `build.sh`。单组件回退时恢复 `.generated/image-tags.json` 中该组件的旧标签后重跑 `deploy.sh`。 |
| 初始化时报告证书或主密钥与集群不符 | 恢复最新的 `.generated/` 备份，凭据轮换见上节。 |
| 初始化任务失败或 Proxy 滚动较慢 | 检查 Job 日志及旧实例的在途查询。Spark Proxy 最长排空 30 分钟，部署脚本最多等待 40 分钟。 |
| 只修改 ConfigMap 后进程仍使用旧配置 | 核实所属工作负载，按需执行 `kubectl --context docker-desktop -n uqp rollout restart deployment/<名称>`。 |
| 查询返回 429 或配置尚未生效 | 在 Console「用量审计」核对配额和并发。分析网关约 10 秒重读配置，在线网关约 30 秒刷新快照。 |
| 表名无法解析或返回 `AMBIGUOUS_PERMISSION_NAME` | 设置正确的 catalog、schema，并统一同一 CID 各别名的权限名称。 |

## 演示业务线租户初始化

新环境默认只有 `public`（公共租户）。从 `uqp-platform/deploy/k8s-local/` 运行命令，并先按上文转发 Console 端口，可幂等导入 7 个演示业务线租户（平板PC测试、IOT、Nova、穿戴测试、旗舰测试、2012海思、软工）及其资源组、分组规则与服务账号：

```bash
python3 scripts/seed-realistic-tenants.py
```

- 导入会保留 `public` 租户及 `alice`、`bob` 的原有归属。导入后在同一目录运行 `python3 scripts/verify-all-e2e.py --tenancy` 验证租户隔离。
- 可用 `person-vip`（平台管理员）查看全部租户，或用 `person-tablet`、`person-iot`、`person-nova`、`person-wearable`、`person-flagship`、`person-hisilicon`、`person-swe` 体验对应租户管理员视角与规则试算。
