<a id="uqp-开发与本机部署docker-desktop-kubernetes"></a>

# UQP 企业级湖仓数据平台本机开发与部署

本机示例的 `uqp-client` 预设工作台地址，`bd-cli save` 和 `bd-cli run` 默认使用工作台。需要离线书签时加 `--local`。跨端验收可单独运行 `verify-all-e2e.py --only workspace_cli`，详见 [CLI 与 Workspace 手册](../../../docs/workspace-cli.md)。

本机环境用同一套集群联调 Workspace、Console、Trino 分析网关、用量计量和 `bd-cli`。模拟身份服务、本地 Airflow 演示 DAG 和单实例 JupyterLab 只供开发验证。生产环境分开部署[分析核心](../k8s-production/README.md#helm-发布)和[工作台](../k8s-workspace-production/README.md)，接入企业已有的 Airflow 与 Kubernetes Spark。

<a id="modules"></a>

## 代码目录

`uqp-platform/` 下有两个独立的 Maven 构建入口，均使用 JDK 25。平台服务、Redis 客户端和 `bd-cli` 由 [UQP 父 POM](../../pom.xml) 聚合，`bd-cli` 编译为 Java 11 字节码。网关源码在 `uqp-platform/trino-gateway/`，由[网关父 POM](../../trino-gateway/pom.xml) 聚合上游 Web UI、`gateway-ha` 和 `uqp-gateway-plugin`。CI 分别在两个目录运行 Maven。[CI 构建命令](../../../.github/workflows/uqp.yml)

| 模块 | 用途 |
|---|---|
| [gateway-ha](../../trino-gateway/gateway-ha) 和 [uqp-gateway-plugin](../../trino-gateway/uqp-gateway-plugin) | 通过[网关扩展点](../../../docs/unified-query-gateway-design.md#gateway-extension-points)接入身份、表授权、并发控制和 Trino 路由。 |
| [uqp-console](../../uqp-console) | 管理租户、数据源、资源组和审批。 |
| [uqp-workspace](../../uqp-workspace) | 查询与可视化、保存查询、ETL 开发、作业授权、运行记录与日志。交互式 SQL 走 Trino 网关，Spark Connect 由工作台直连。 |
| [uqp-sql-editor](../../uqp-sql-editor) | Workspace 和 Console 共用前端源码。`build.sh` 分别生成两份页面资源，随各自的 `src/main/resources/ui/` 发布。 |
| [uqp-usage-meter](../../uqp-usage-meter) | 消费 Kafka 完成事件，释放并发占位，将用量记入 Redis。 |
| [uqp-authorization](../../uqp-authorization) | 分析网关与工作台共用的企业表级授权模块。 |
| [bd-cli](../../bd-cli) | 基于 Trino CLI 484 的查询工具，支持用 `--cid` 选择数据源，用 `BD_CLI_CA_FILE` 或 truststore 信任网关。 |
| 本机部署 | [infra/](infra/) 提供依赖与模拟企业服务，[apps/](apps/) 保存 UQP 清单，[docker/](docker/) 和 [scripts/](scripts/) 提供构建、部署和测试入口。 |

## 构建与部署

从仓库根目录启动。开发机需有 Docker Desktop Kubernetes、`docker-desktop` context、Bash、Python 3、OpenSSL（可用 `OPENSSL_BIN` 指定）及前端的 Node.js 和 pnpm。首次构建需要访问镜像和依赖仓库，Maven 依赖会缓存在 `uqp-m2-cache`。本机 Trino 的 `tpch`、`memory` 和 `mysql` 目录由 [Trino 清单](infra/04-trino.yaml)配置，其中 `mysql` 连接模拟业务库。

**先确认镜像来源。** [Airflow](infra/11-airflow.yaml) 和 [JupyterLab](infra/12-jupyter.yaml) 分别引用 `localhost:30500/uqp-airflow:2.10.5` 与 `localhost:30500/uqp-jupyter:4.0.5`。这两个镜像需要另行准备，确保节点能拉取。`deploy.sh` 还会清理旧的在线网关、代理和独立解析服务。仅在专用本机测试集群执行。

```bash
cd uqp-platform/deploy/k8s-local/scripts
./build.sh      # 构建五个应用镜像，镜像标签取自构建时间
./deploy.sh     # 按顺序部署上一次构建出的镜像，每一步等就绪再继续
```

- 例如，只构建网关与工作台可运行 `./build.sh --only gateway,workspace`。`--skip-tests` 会跳过单元测试。
- `build.sh` 支持 `gateway,console,workspace,meter,client`，将镜像标签记录在 `.generated/image-tags.json`。
- 部署指定标签时，在脚本目录运行 `./deploy.sh --tag "$TAG"`，`TAG` 取已构建的镜像标签。
- 部署时先准备 Secret、网络规则和基础依赖。再由 `uqp-kafka-topics` 建主题、`uqp-postgres-setup` 建库，启动 Trino、Airflow、JupyterLab，最后发布平台应用。
- 平台服务的镜像标签由 `deploy.sh` 通过 kustomize 写入；`apps/` 下新增清单时同时加进 `apps/kustomization.yaml`。
- PostgreSQL、Redis 和 Kafka 使用 PVC。Workspace 在本机通过演示回调连接 Airflow，生产交接规则见[企业调度接入设计](../../../docs/architecture/airflow-integration.md)。

<a id="unit-tests"></a>

## 单元测试

在仓库内打开 Bash，先进入 `uqp-platform/`。Java 单测使用本机构建流程准备的 `uqp-maven-builder:25` 镜像和 `uqp-m2-cache` 缓存卷。

```bash
cd "$(git rev-parse --show-toplevel)/uqp-platform"

# Java 模块。可把 uqp-console 换成 uqp-workspace、uqp-authorization、uqp-usage-meter 或 bd-cli
docker run --rm -v uqp-m2-cache:/root/.m2 -v "$PWD:/src:ro" uqp-maven-builder:25 sh -c 'set -e; mkdir -p /b; tar -C /src --exclude=./trino-gateway --exclude=target --exclude=node_modules --exclude=.generated -cf - . | tar -C /b -xf -; cd /b; mvn -B -T 1 -pl uqp-console -am test'

# 前端
pnpm --dir uqp-sql-editor install --frozen-lockfile
pnpm --dir uqp-sql-editor test

# 本机部署脚本和清单
docker run --rm -v "$PWD/deploy/k8s-local:/src:ro" python:3.12 sh -c 'mkdir /t && tar -C /src --exclude=.generated --exclude=__pycache__ -cf - . | tar -C /t -xf - && cd /t/scripts && pip install -q pytest pyyaml && python -m pytest -q tests'
```

在同一 `uqp-platform/` 目录运行 `./deploy/k8s-local/scripts/build.sh --only gateway` 会测试网关插件与扩展点契约，随后构建本机网关镜像。上游集成测试使用 Docker Testcontainers。

## 端到端测试

从仓库的 `uqp-platform/deploy/k8s-local/` 目录运行。脚本先把自己拷进 uqp-client Pod，在那里发网络请求；看日志、Kafka、Redis、指标和扩缩容的检查在本机用 kubectl 做：

```bash
python3 scripts/verify-all-e2e.py --list
python3 scripts/verify-all-e2e.py --only workspace_cli  # CLI 与工作台共享个人查询
```

- 每部分结束时报 PASS、FAIL（第一处失败）或 SKIP（原因），有 FAIL 时退出码为 1。
- 选择用例前先核对依赖。脚本仍保留 `serving` 等旧版场景，默认全量执行会访问已移除的工作负载。部分清单和脚本单测也仍断言旧代理或独立解析器存在。
- 涉及配额、网络和租户的用例会修改本机配置。仅在隔离的测试环境执行，并核实测试后配置已恢复。

## 证书、密钥和密码

全部由 `scripts/init-certs-and-secrets.py` 生成，放在 `.generated/`（不进 git，也不进 Docker 构建上下文）。`deploy.sh` 每次先运行它：

- 只补缺少的，已有的一律保留，然后写出 `.generated/00-secrets.yaml` 供部署使用。
- 本机环境使用内部 CA、各应用证书、签名密钥、会话密钥和数据库、Redis、Spark Connect、Airflow、JupyterLab 的凭据。具体对象见[生成脚本](scripts/init-certs-and-secrets.py)。
- Workspace 仅挂载 `uqp-internal-tokens` 中的 `workspace` 键，用于访问 Console 的工作台内部接口。脚本仍生成兼容旧部署的 `serving`、`adapter` 值，当前清单没有这些代理或在线网关。
- console 写 Trino Engine 保护上限（底层 Trino 原生资源组）用自己的数据库账号（Secret `uqp-console-trino-rg`，含 `url`、`user`、`password`）：角色 `uqp_console_rg` 只能增删改查 `trino_rg` 库里的行（及对应序列），表由 Trino 自己建。
- 部署前会核对集群里正在用的主密钥、console 签发私钥、PostgreSQL 超级用户密码和内部 CA：内容变了、或本地少了最新的一版就停下（`.generated/` 丢了重新生成或换成旧备份，会让已加密的数据源密码解不开、数据库进不去）。轮换新增的版本、按下表删掉的旧版本不受影响。所以 `.generated/` 要单独备份。
- 业务模拟库（uqp-biz-mysql）的 `biz_ro` / `biz_rw` 密码是测试固定值，console 种子数据和 e2e 脚本都用它们，不属于平台密钥。

轮换某一项：`python3 init-certs-and-secrets.py --rotate <名称>`，然后运行 `deploy.sh`，再按脚本提示重启相关服务。

| 名称 | 做法 |
|---|---|
| `gateway-tls`、`console-tls`、`workspace-tls`、`relay-a-mtls`、`relay-b-mtls` | 用原 CA 重签叶子证书 |
| `master-key` | 新增下一个版本并设为当前版本；旧版本保留用于解密，console 重加密完旧数据后才能删 |
| `forward-sign`、`console-sign` | 新增下一个 kid；部署后再切换使用中的 kid，旧 kid 不再使用后删掉对应文件再部署 |
| `internal-token-workspace`、`session-key`、`jupyter-token`、`scs-token`、`redis-password`、`trino-shared-secret` | 重新生成并按脚本提示重启使用方 |
| `postgres-admin-password`、`trino-rg-password`、`console-trino-rg-password` | 重新生成；`uqp-postgres-setup` 在部署时把新密码设进数据库 |
| `postgres-superuser-password` | 重新生成，旧值留在 `values/postgres-superuser-password.previous`；部署时 `uqp-postgres-setup` 用旧值登录一次，把 PostgreSQL 超级用户改成新值。部署完成前不要再轮换这一项 |
| `biz-mysql-root-password` | 重新生成；业务模拟库重启时按新密码重建（它的数据本来就在启动时重建） |

内部 CA 采用双根过渡，见[系统设计的密钥轮换表](../../../docs/unified-query-gateway-design.md#key-rotation)。

### 一次换掉几项（例如泄露过的值）

在 `scripts` 目录下依次执行，例如：

```bash
python3 init-certs-and-secrets.py --rotate scs-token postgres-admin-password postgres-superuser-password
./deploy.sh
# 根据脚本输出逐个重启受影响的工作负载
```

`uqp-postgres-setup` 先切换 PostgreSQL 超级用户密码，再更新 `uqp_admin`。核对 `kubectl --context docker-desktop -n uqp logs job/uqp-postgres-setup`，确认相关服务读取新凭据后，按需执行查询和工作台的验证用例。

## Redis

本机清单部署一台 Redis，使用 `uqp-redis:6379` 和 PVC。分析网关或 Meter 连接异常时，先在本机集群检查服务端是否响应，再核对应用引用的 `uqp-redis-secret`。生产 Sentinel 的查主和切换使用[生产运行手册](../../../docs/redis-sentinel-production.md)。

```bash
kubectl --context docker-desktop -n uqp exec statefulset/uqp-redis -- redis-cli PING
```

- 要密码（Secret `uqp-redis-secret`）。网关在 `uqp.redis.uri` 里用 `${ENV:UQP_REDIS_PASSWORD}` 取它，usage meter 在 `UQP_REDIS_URI` 里用 `$(UQP_REDIS_PASSWORD)` 取它。进 Redis 容器执行 `redis-cli` 会自动带上密码。
- 内存上限 256MB，满了直接报错而不是淘汰键（淘汰会丢掉并发占位和用量）。每个计费查询的去重标记约 110 字节、留 9 天。生产容量应按实际事件量和保留窗口估算，见[生产容量基线](../../../docs/redis-sentinel-production.md#准备资源和凭据)。

## Kafka 审计主题

`uqp-audit-gateway`、`uqp-audit-adapter`、`uqp-audit-trino` 由任务 `uqp-kafka-topics` 创建。`uqp-audit-adapter` 保留给兼容订阅，当前部署没有 Adapter 生产者。每个主题 3 个分区，单条消息上限 5MiB，保留 7 天（usage meter 在 Redis 数据丢失后可从 7 天前重算用量）。Kafka 不再自动建主题，写错主题名会直接报错。生产主题由现场 Kafka 团队按[主题与 ACL 约定](../k8s-production/README.md#36-公共-kafka-主题与-acl-矩阵)创建。

## 网络隔离（NetworkPolicy）

`infra/10-network-policies.yaml` 为每个服务列出允许连它的 Pod：

| 服务 | 只接受 |
|---|---|
| 分析网关 8443 | `uqp-client`、Console、Workspace、Airflow、JupyterLab、中转 Pod 和获准的客户端命名空间 |
| 分析网关 9404 与计量服务 8081 | `monitoring` 命名空间 |
| Console 8443 | `uqp-client`、Workspace、带 `uqp.io/console-client=true` 标签的命名空间 |
| Workspace 8443 | `uqp-client`、本机 Airflow、带 `uqp.io/console-client=true` 或 `uqp.io/workspace-client=true` 标签的命名空间 |
| Trino 8080 | 分析网关、Console、`uqp-client` |
| Spark Connect 15002 | Workspace、Airflow、JupyterLab |
| Airflow 8080 与 JupyterLab 8888 | Workspace、`uqp-client` |
| Redis 6379 | 分析网关、用量计量服务、Workspace |
| PostgreSQL 5432 | 分析网关、Console、Trino、`uqp-postgres-setup`、Workspace、Airflow |
| Kafka 9092 | 分析网关、Trino、用量计量服务、`uqp-kafka-topics`、Kafka 自身 |

- 网络规则需要集群 CNI 支持。应使用测试 Pod 分别验证允许与拒绝场景，不能仅凭 `kubectl port-forward` 成功判定网络隔离有效。
- 模拟的企业服务（uqp-mock-enterprise）和业务模拟库（uqp-biz-mysql）代表集群外的系统，不加限制。
- 分别在两个终端运行 `kubectl --context docker-desktop -n uqp port-forward svc/uqp-workspace 8444:8443` 和 `kubectl --context docker-desktop -n uqp port-forward svc/uqp-console 8443:8443`。浏览器信任本机生成的 `.generated/ca.crt` 后，访问 `https://localhost:8444/` 进入工作台，访问 `https://localhost:8443/ui/` 进入 Console。

## 指标与告警

- 分析网关通过 JMX 代理在 9404 端口提供 Prometheus 指标，见 `docker/gateway-jmx-exporter.yaml`。计量服务的指标位于 `8081/metrics`。
- 本地没有 Prometheus，查看用：`kubectl -n uqp exec deploy/uqp-gateway -- curl -s localhost:9404/metrics`。
- 接入 Prometheus 后配这些告警：

| 条件（PromQL） | 级别 | 说明 |
|---|---|---|
| `uqp_config_age_seconds > 120`，持续 5 分钟 | 工单 | 分析网关读不到配置库，正用上一份配置 |
| `increase(uqp_config_reload_failures_total[10m]) > 0` | 工单 | 配置库有表读失败，同上 |
| `increase(uqp_audit_dropped_total[5m]) > 0`，持续 5 分钟 | 工单 | 审计记录在丢，查 Kafka |
| `increase(uqp_slot_bypassed_total[5m]) > 0` | 工单 | Redis 不可用，查询未经并发和用量检查直接放行 |
| `uqp_usage_meter_lag_seconds > 300`，持续 10 分钟 | 工单 | 本实例上次取到的完成事件已超过五分钟，检查 Redis 入账重试，并核对 Kafka 消费组各分区的积压 |
| `up{job=~".*uqp.*"} == 0`，持续 2 分钟 | 紧急 | 网关或 usage meter 没有指标，可能已停 |
| 证书剩余不足 30 天（如 blackbox 探测的 `probe_ssl_earliest_cert_expiry - time() < 30*86400`） | 工单 | 按上面的轮换表重签 |

## Trino

- **Trino Engine 保护上限**（底层由 Trino 原生资源组实现）只给单个 Trino Engine 兜底：Trino 从 PostgreSQL 的 `trino_rg` 库读取原生资源组配置（每秒刷新），按网关写入的 `uqp.wl` 标签把查询分到 `global` 下的三部分：`ETL`、`ADHOC`、`AGENT` 进 `analytic`，`SERVING` 进 `serving`，其余进 `other`。内存写绝对值。
- 表由 Trino 启动时自己创建。`uqp-postgres-setup` 只在这个 Trino Engine（environment `uqp_local_trino`）还没有任何原生资源组配置时写入初始值，按本机单节点（堆 1GB，查询可用约 0.7GB）定；重跑不会重复写，也不会覆盖 console 写过的值。之后在 console 的「资源池管理 → Trino Engine」（Trino Engine 保护上限）页面改，写入后约 1 秒生效。
- 通过 Trino 的 `mysql` 目录访问模拟业务库，Spark Connect 则在 Workspace 中单独连接。

<a id="在线入口"></a>

## 旧版在线入口迁移

本机清单已移除独立在线网关、DB Proxy、Spark Proxy 和 Python 解析器。旧环境的服务名和种子快照无法用于当前验收。迁移前确认没有仍在使用旧入口的调用方，保留原部署版本及其配置，便于按原版本恢复。

## 本机登录与排障

模拟登录账号见[模拟企业服务配置](infra/05-mock-enterprise.yaml)。首次进入 Console 可用 `person-vip` 登录。从测试客户端检查 Trino 分析入口。

```bash
kubectl --context docker-desktop -n uqp exec deploy/uqp-client -- bd-cli --access-token person-vip --cid 10 --execute 'SELECT 1'
```

| 现象 | 检查方法 |
|---|---|
| 构建标签缺失或部署时找不到镜像 | 首次运行完整的 `build.sh`。单组件回退时恢复 `.generated/image-tags.json` 中该组件的旧标签后重跑 `deploy.sh`。 |
| 初始化时报告证书或主密钥与集群不符 | 恢复最新的 `.generated/` 备份，凭据轮换见上节。 |
| 初始化任务失败或应用迟迟未就绪 | 核对初始化 Job 日志、Pod 事件和镜像拉取状态，尤其是单独准备的 Airflow 与 JupyterLab 镜像。 |
| 只修改 ConfigMap 后进程仍使用旧配置 | 核实所属工作负载，按需执行 `kubectl --context docker-desktop -n uqp rollout restart deployment/<名称>`。 |
| 查询返回 429 或配置尚未生效 | 在 Console「用量审计」核对配额和并发。分析网关约 10 秒重读配置。 |
| 表名无法解析或返回 `AMBIGUOUS_PERMISSION_NAME` | 设置正确的 catalog、schema，并统一同一 CID 各别名的权限名称。 |

## 演示业务线租户初始化

新环境默认只有 `public`（公共租户）。从 `uqp-platform/deploy/k8s-local/` 运行命令，并先按上文转发 Console 端口，可幂等导入 7 个演示业务线租户（平板PC测试、IOT、Nova、穿戴测试、旗舰测试、2012海思、软工）及其资源组、分组规则与服务账号：

```bash
python3 scripts/seed-realistic-tenants.py
```

- 导入会保留 `public` 租户及 `alice`、`bob` 的原有归属。导入后可在同一目录运行 `python3 scripts/verify-all-e2e.py --tenancy --only e7`，按当前环境核实测试所需的租户和数据源。
- 可用 `person-vip`（平台管理员）查看全部租户，或用 `person-tablet`、`person-iot`、`person-nova`、`person-wearable`、`person-flagship`、`person-hisilicon`、`person-swe` 体验对应租户管理员视角与规则试算。
