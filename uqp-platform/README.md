# 统一查询平台（UQP）

基于开源 trino-gateway 的统一查询入口：人工查询、调度作业、AI Agent 和在线服务（报表/大屏/数据产品）都经网关查询 Trino 和 Spark，按需也能查 MySQL、ClickHouse、Doris。本文写给接手的工程师：代码在哪，怎么构建、部署、测试和运维。设计与术语口径以这些文档为准：

- 概念与流程框架（术语唯一出处）：[docs/concepts.md](../docs/concepts.md)
- 需求与控制台说明：[docs/requirements.md](../docs/requirements.md)
- 概要设计：[docs/unified-query-gateway-hld.md](../docs/unified-query-gateway-hld.md)
- 详细设计：[docs/unified-query-gateway-lld.md](../docs/unified-query-gateway-lld.md)

使用现成 PostgreSQL、Kafka、企业服务及同命名空间自建零 PVC Redis Sentinel 的生产环境，请从[生产部署说明](deploy/k8s-production/README.md)开始。

## 1 平台是什么

- **一个入口**：客户端用标准 Trino 协议连网关（trino-cli、JDBC、BI 工具，或我们的 `bd-cli`），按数据源（编号 `cid`，或它对应的 catalog）选查哪里，不用知道底层连接和账号密码。
- **网关是唯一管事的地方**：认证、表权限、租户、资源组、限额、选路都在网关做。Trino Engine 和 Proxy 组（Spark Proxy / DB Proxy）只管执行，只认网关签名的请求。
- **分析网关与在线网关，同一个镜像。** 分析网关（`uqp-gateway`，承接分析入口）给人工查询、调度作业和 Agent 使用。在线网关（`uqp-gateway-serving`，承接在线入口）从 Console 定时拉取只读快照进行授权，查询时跳过配置库和分析配额。两组网关都能定位持有查询游标的 Proxy 组（Adapter）实例。在线入口默认使用 Trino 协议，自定义 HTTP 查询接口默认关闭。
- **Proxy 组执行与取页（`uqp-adapter`，零 Redis）。** Spark Proxy（`uqp-spark-adapter`）连接租户 Spark Engine（Spark Connect），DB Proxy（`uqp-db-adapter`）使用 JDBC 执行 MySQL、ClickHouse、Doris 查询。Proxy 组自身零 Redis 依赖，结果页留在原进程并通过 `queryId` 中的 `bootId + groupSlug` 结合 Headless Service DNS 与 `/livez` 实现翻页粘滞。原进程退出后游标失效，客户端自行决定是否重提 SQL。[归属与故障语义](../docs/architecture/README.md#分析查询链路uqp-gateway)
- **租户**：一条业务线一个租户，在 Trino、Spark 上各有一个配额（最多同时跑几个查询），另有一张能用哪些 Trino 路由组和 Spark Engine 的允许清单。
- **配置在线改**：限额、租户、资源组、数据源、token 都在 console 页面上改，网关定时重读，不用重启。
- **用量走 Kafka**：查询结束的记录写进 Kafka，由 `uqp-usage-meter` 累加到 Redis。

## 2 代码在哪

| 位置 | 内容 |
|---|---|
| `../trino-gateway/` | 基于开源 `trino-gateway` 的网关工程（含 `gateway-ha` 扩展点与 `uqp-gateway-plugin` 模块）；上游自带网页界面不构建、不使用 |
| `../trino-gateway/gateway-ha/` | 上游内核，加了扩展点：`io.trino.gateway.proxyserver.extension` 包和几处内核改动（清单见概要设计 §11.1、详细设计 §1.1），扩展点有契约测试 |
| `../trino-gateway/uqp-gateway-plugin/` | 平台模块（入口 `io.trino.gateway.uqp.UqpGatewayModule`）：认证、表权限、租户与资源组、Redis 并发占位、选路、在线模式；按配置里的 `uqp.mode` 跑成分析网关（`uqp-gateway`）或在线网关（`uqp-gateway-serving`） |
| `uqp-console/` | console：管理接口和网页（前端源码位于 `web/`，基于 React 19 + TypeScript + Vite 7，构建产物输出至 `src/main/resources/ui/`） |
| `uqp-adapter/` | Proxy 组（Adapter），一个镜像两种用法：Spark Proxy（`spark-adapter`）、DB Proxy（`db-adapter`） |
| `uqp-usage-meter/` | 计量服务：读 Kafka 里的完成记录，补放没释放的并发占位，把用量记进 Redis |
| `uqp-sql-parser/` | SQL 解析服务（Python + sqlglot），只给分析网关解析非 Trino 的 SQL |
| `bd-cli/` | 命令行工具，基于官方 trino-cli 484，生产客户端通过 `BD_CLI_CA_FILE` 或显式 truststore 信任网关，用 `--cid` 选数据源 |
| `deploy/k8s-local/` | 本机 K8s 部署：`infra/` 中间件和模拟的企业系统，`apps/` 平台服务，`docker/` Dockerfile，`scripts/` 构建、部署、测试脚本 |

Java 模块用 JDK 25（bd-cli 编译成 Java 11 字节码），本目录的 `pom.xml` 是它们的父工程；网关是单独的 Maven 工程。

## 3 准备

- Docker Desktop（本机或 WSL 2），打开 Kubernetes；kubectl 里要有上下文 `docker-desktop`（脚本默认用它）。下文的 kubectl 命令都假定当前上下文就是它：`kubectl config use-context docker-desktop`。
- 集群节点自己拉第三方镜像（Trino、PostgreSQL、MySQL、Kafka、Redis、Spark 等），要能访问镜像仓库。
- Bash（运行 `.sh`）、Python 3、Node.js 与 `pnpm`（或 `npm`，用于构建 `uqp-console/web` 前端）、OpenSSL（生成证书用，可用环境变量 `OPENSSL_BIN` 指定路径）。
- 构建镜像 `uqp-maven-builder:25`（JDK 25 + Maven）不用手动准备：`build.sh` 每次先用 `deploy/k8s-local/docker/Dockerfile.builder` 构建它。Maven 依赖缓存在 Docker 卷 `uqp-m2-cache`，第一次构建要联网下载。

## 4 构建和部署

```bash
cd uqp-platform/deploy/k8s-local/scripts
./build.sh      # 构建全部 jar 和镜像，默认跑单元测试
./deploy.sh     # 部署最近一次构建出的镜像
```

- `build.sh`：在构建镜像里编译（源码拷进容器，跳过 `target` 和 `.generated`），再构建 6 个镜像：`uqp-gateway`、`uqp-adapter`、`uqp-console`、`uqp-usage-meter`、`uqp-client`（带 bd-cli）、`uqp-sql-parser`。每次打新标签（构建时刻，如 `20261201-193000`），旧镜像不覆盖，标签记在 `deploy/k8s-local/.generated/image-tags.json`。
  - `--only gateway,adapter`：只构建一部分（可选 gateway、adapter、console、meter、client、parser）。
  - `--skip-tests`：跳过单元测试。
- `deploy.sh`：先补齐证书和密钥，并核对集群里正在用的没被换掉，再按固定顺序部署，每步等就绪。
  - 默认用 `image-tags.json` 里记的标签；`--tag <标签>` 让 6 个平台镜像都用这个标签。
  - `--context <上下文>`：换 kubectl 上下文。
  - 可以重复跑：已有的密钥不动，初始化任务重跑不重复写。
- 部署顺序、Redis、Kafka 主题、网络隔离、Trino Engine 保护上限、在线入口的细节见 [deploy/k8s-local/README.md](deploy/k8s-local/README.md)。

本机集群（命名空间 `uqp`）里除了平台服务，还有：

- PostgreSQL 15：配置库和 Trino 原生资源组库（承载 Trino Engine 保护上限）；
- Redis、Kafka；
- 单节点 Trino 484，只有 `tpch` 和 `memory` 两个 catalog；
- 真实的 Spark Connect 4.0.5，示例表每次启动重建；
- 模拟的企业系统（统一登录、HR、权限中心）和一个模拟业务库（MySQL）。

本机的 console 在新的配置库上预置三个数据源：10（Trino）、30（Spark）、48（模拟业务库）。

## 5 测试

### 单元测试

在构建镜像里跑。`build.sh` 默认就跑，不过就停下；但它同时会出新镜像、改 `image-tags.json`，下一次 `deploy.sh` 就会部署它。只想跑测试，在 `uqp-platform` 目录下：

```bash
# Java 模块：把 uqp-console 换成 uqp-adapter、uqp-usage-meter 或 bd-cli
docker run --rm -v uqp-m2-cache:/root/.m2 -v "$PWD:/src:ro" uqp-maven-builder:25 sh -c 'set -e; mkdir -p /b; tar -C /src --exclude=target --exclude=.generated -cf - . | tar -C /b -xf -; cd /b; mvn -B -T 1 -pl uqp-console -am test'

# SQL 解析服务
docker run --rm -v "$PWD/uqp-sql-parser:/src:ro" python:3.12-slim-bookworm sh -c 'cp -r /src /t && cd /t && pip install -q --require-hashes -r requirements-test.txt && python -m pytest -q'

# 部署脚本和清单
docker run --rm -v "$PWD/deploy/k8s-local:/src:ro" python:3.12 sh -c 'mkdir /t && tar -C /src --exclude=.generated --exclude=__pycache__ -cf - . | tar -C /t -xf - && cd /t/scripts && pip install -q pytest pyyaml && python -m pytest -q tests'
```

网关的测试用 `./build.sh --only gateway` 跑。它只跑平台自己的测试（`uqp-gateway-plugin` 和扩展点契约测试）；上游自带的测试要用 Docker（Testcontainers），不在这里跑。

### 端到端测试

平台部署好以后，在本机运行（要能用 kubectl 连上集群）：

```bash
cd uqp-platform/deploy/k8s-local/scripts
python3 verify-all-e2e.py              # 全部
python3 verify-all-e2e.py --list       # 各段的名称和要求
python3 verify-all-e2e.py e1 spark     # 只跑某几段
```

- 脚本先把自己拷进 `uqp-client` Pod（里面有 python3、平台 CA 和 bd-cli）。连网关、console、Trino 的检查在这个 Pod 里跑；看任务日志、Kafka、Redis、指标的检查在本机用 kubectl 跑。
- 每段的结果是 PASS、FAIL 或 SKIP，最后汇总；有 FAIL 时退出码为 1。改过共享设置的段落结束时会改回去，失败了也会。
- E3 段会把 console 停掉约一分钟、重启在线网关（`uqp-gateway-serving`）；别人正在用这套环境时加 `--no-outage`。
- 其他选项（例如租户检查 E7 的开关）见脚本开头的说明。

## 6 证书、密钥和密码

- 全部由 `deploy/k8s-local/scripts/init-certs-and-secrets.py` 生成，放在 `deploy/k8s-local/.generated/`，不进版本库，也不进镜像。`deploy.sh` 每次先运行它：只补缺少的，已有的不动。
- `.generated/` 要单独备份。丢了再重新生成，已加密的数据源密码就解不开、数据库也进不去；`deploy.sh` 发现它和集群里正在用的不一致会停下。
- 怎么轮换、一次换几项、换完重启哪些服务：见 [deploy/k8s-local/README.md](deploy/k8s-local/README.md) 的「证书、密钥和密码」。

## 7 本机登录 console

```bash
kubectl -n uqp port-forward svc/uqp-console 8443
```

- 浏览器打开 `https://localhost:8443/ui/`，先让浏览器信任 `deploy/k8s-local/.generated/ca.crt`（平台内部 CA）。
- 登录时贴一个统一登录的 token。本机用的是模拟的统一登录，测试 token 和对应账号在 `deploy/k8s-local/infra/05-mock-enterprise.yaml` 的 `USERS` 里：平台管理员可用 `person-vip`；若已运行 `python3 deploy/k8s-local/scripts/seed-realistic-tenants.py` 导入演示业务线租户，还可用 `person-hisilicon`、`person-flagship`、`person-tablet`、`person-iot`、`person-nova`、`person-wearable`、`person-swe` 以各自租户管理员视角登录。
- 能登录的是平台管理员和租户管理员：平台管理员是 `deploy/k8s-local/apps/03-console.yaml` 里 `UQP_CONSOLE_ADMINS` 列出的账号，租户管理员在「租户管理」页设置。

## 8 日常运维

bd-cli 的 JSON 输出按行生成对象。重复列名会依次选择未被原查询占用的后缀，例如两列均叫 `id` 时输出 `id`、`id_2`。Trino ARRAY 和 ROW 按位置输出 JSON 数组，普通 MAP 输出 JSON 对象，复合键 MAP 输出键值对数组。临时完整结果文件也使用这些规则。

- **看状态和日志**：
  ```bash
  kubectl -n uqp get pods
  kubectl -n uqp logs deploy/uqp-gateway              # 也可换成 uqp-gateway-serving、uqp-console、uqp-usage-meter、uqp-sql-parser
  kubectl -n uqp logs deployment/uqp-spark-adapter   # 两个 DB Proxy（uqp-db-adapter-analytic / uqp-db-adapter-serving）同样使用 Deployment
  ```
- **改配置**：限额、租户、资源组、分组规则、临时提额、服务账号和 token、按人吊销、入口允许网段、数据源、Trino 路由组和 Trino Engine 保护上限，都在 console 页面上改，不用重启。分析网关约 10 秒、在线网关约 30 秒、Trino Engine 保护上限约 1 秒后生效。每次修改都记在「审批与变更 → 变更记录」页，能改这个对象的人可以把它恢复到改动前。
- **看用量**：console「用量审计」页；到上限时可以临时提额，或者清零（清零不能撤销，会记进清零记录）。
- **自己查一下**（token 换成模拟统一登录里的测试 token）：
  ```bash
  kubectl -n uqp exec deploy/uqp-client -- bd-cli --access-token <测试 token> --cid 10 --execute "SELECT 1"
  ```
- **发新版本**：`./build.sh --only <组件>`，再 `./deploy.sh`；只有标签变了的服务会重启。Spark Proxy（`uqp-spark-adapter`）换版本时，旧实例要等正在跑的查询结束才退出（最长 30 分钟），所以 `deploy.sh` 在这一步最多等 40 分钟。
- **回退**：旧镜像都留在本机（例如 `docker image ls uqp-gateway`）。全量构建出的标签可以直接 `./deploy.sh --tag <标签>`；只退一个组件，就把 `.generated/image-tags.json` 里它的标签改回旧值，再跑 `deploy.sh`。
- **指标和告警**：见 [deploy/k8s-local/README.md](deploy/k8s-local/README.md) 的「指标与告警」。

## 9 常见问题

| 现象 | 原因和处理 |
|---|---|
| `deploy.sh` 说找不到 `image-tags.json`，或本机没有某个镜像 | 还没完整构建过：先跑一次不带 `--only` 的 `build.sh` |
| `deploy.sh` 一开始就停下，说主密钥、console 签发私钥、PostgreSQL 超级用户密码或内部 CA 和集群里的不一致 | `.generated/` 被删后重新生成了，或换成了旧备份。放回最新的备份，不要重新生成 |
| 找不到 openssl | 安装 OpenSSL（如 Ubuntu 下 `sudo apt install openssl`），或用环境变量 `OPENSSL_BIN` 指定 `openssl` 路径 |
| 任务 `uqp-kafka-topics` 或 `uqp-postgres-setup` 失败 | `deploy.sh` 会打出任务最后 40 行日志再停下；也可以看 `kubectl -n uqp logs job/uqp-postgres-setup` |
| `deploy.sh` 在 Spark Proxy（`uqp-spark-adapter`）这一步等很久 | 旧实例在等正在跑的查询结束，最长 30 分钟 |
| Redis 报错，新查询返回 503，但部分旧查询仍可翻页 | 检查自建 Redis Sentinel（`uqp-redis`）主从状态、TLS、ACL 与写入连通性（已启用租户临时额外并发或 `WAIT 1` 副本确认时，无法确认并发占位返回 503）。Proxy 组分页归属编码在 `queryId` 中、不依赖 Redis，已提交查询可继续凭 `nextUri` 找回原游标；原进程已丢失时由调用方决定是否安全重提 SQL。 |
| 只改了 `apps/` 或 `infra/` 里 ConfigMap 的内容（例如网关的 config.yaml），部署后没生效 | 镜像标签没变时 Pod 不会重启：`kubectl -n uqp rollout restart deploy/<名字>`（StatefulSet 用 `statefulset/<名字>`） |
| 表名没写全，被网关拒绝 | 写全表名，或在客户端设默认的 catalog 和 schema：trino-cli、bd-cli 用 `--catalog`、`--schema`，直接走 Trino 协议用请求头 `X-Trino-Catalog`、`X-Trino-Schema`。Spark 和数据库数据源只需要 schema：本机 Spark 是 `default`，模拟业务库是 `uqp_biz` |
| 非 Trino 数据源提示 `AMBIGUOUS_PERMISSION_NAME` | 同一 CID 的 catalog 别名共用一个权限名，大小写也必须一致。在管理台统一各别名的权限名后重试。需要不同物理目标和权限域时分别登记 CID。 |
| 查询返回 429 | 并发或用量到上限了（资源组、租户或 Spark Engine），返回里写了原因。到 console「用量审计」页看，需要时临时提额或清零 |
| console 上改了配置，查询还按旧的走 | 还没到网关的重读周期：分析网关约 10 秒，在线网关约 30 秒 |
| console 登录说 token 无效，或说不是管理员 | 换一个有效的测试 token；账号要在 `UQP_CONSOLE_ADMINS` 里，或是某个租户的管理员 |
| 浏览器说证书不受信任 | 信任 `deploy/k8s-local/.generated/ca.crt` |
