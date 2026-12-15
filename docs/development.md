# UQP 研发、本机联调与贡献指南

核对本轮 ETL、定时任务和 Agent 分析的实现范围、测试与预留接口，请看 [Workspace 差距矩阵与验收进度](architecture/workspace-gap-progress.md)。

本指南面向研发与测试人员，涵盖代码目录、Workspace 与 Console 的前端开发和构建、Docker Desktop Kubernetes 本机环境、全量测试命令以及分支与提交规范。生产部署请阅读 [生产部署手册](deploy.md)。

---

<a id="modules"></a>

## 1. 代码目录与构建入口

`uqp-platform/` 包含两个独立的 Maven 构建入口（均使用 **JDK 25**，参见 [CI 流水线](../.github/workflows/uqp.yml)）：
- 平台服务、共享授权与 CLI：[uqp-platform/pom.xml](../uqp-platform/pom.xml)（`bd-cli` 编译为 Java 11 字节码）。
- 网关核心与扩展插件：[uqp-platform/trino-gateway/pom.xml](../uqp-platform/trino-gateway/pom.xml)（聚合上游 Web UI、`gateway-ha` 与 `uqp-gateway-plugin`）。

| 模块 | 用途 |
| --- | --- |
| [gateway-ha](../uqp-platform/trino-gateway/gateway-ha) / [uqp-gateway-plugin](../uqp-platform/trino-gateway/uqp-gateway-plugin) | 基于[网关扩展点](design.md#gateway-extension-points)实现认证、表授权、并发控制与 Trino 路由 |
| [uqp-console](../uqp-platform/uqp-console) | 租户、数据源、资源组、Trino 原生保护上限与审批控制面 |
| [uqp-workspace](../uqp-platform/uqp-workspace) | 湖仓查询、可视化、资产/作业/日志 ACL、Spark Connect 直连与 Airflow/Jupyter 集成 |
| [uqp-workspace/web](../uqp-platform/uqp-workspace/web) | 工作台前端，包含 Monaco SQL 编辑器、分析资产、数据开发与数据审批 |
| [uqp-console/web](../uqp-platform/uqp-console/web) | 管理控制台前端，包含租户、资源与平台变更管理，不依赖 Monaco |
| [uqp-ui](../uqp-platform/uqp-ui) | 共享展示组件包 `@uqp/ui`，导出 `Button`、`Spinner`、`LoginPanel` 和样式 |
| [uqp-usage-meter](../uqp-platform/uqp-usage-meter) | 消费 Kafka 完成事件，释放并发占位并幂等写入 Redis 1d/7d 用量 |
| [uqp-authorization](../uqp-platform/uqp-authorization) | 分析网关与 Workspace 共用的企业表级读写授权公共库 |
| [bd-cli](../uqp-platform/bd-cli) | 基于 Trino CLI 484 的分析命令行与智能体 `--agent` 入口 |
| [deploy/k8s-local](../uqp-platform/deploy/k8s-local) | 本机 K8s 联调：`infra/`（依赖与模拟企业服务）、`apps/`（平台清单）、`docker/` 与 `scripts/` |

---

<a id="web-apps"></a>

## 2. 独立开发和构建 Workspace 与 Console

使用 **Node.js 22.12+** 和 **pnpm 10**。下列 Bash 命令从仓库根目录执行。两个 React/TypeScript 应用各有 `package.json`、`pnpm-lock.yaml` 和 Vite 配置，可以只安装和启动当前开发的应用。

| 改动内容 | 代码位置 | 约束 |
| --- | --- | --- |
| 工作台作业、运行记录、编辑表单与授权弹窗 | [features/jobs](../uqp-platform/uqp-workspace/web/src/features/jobs) | 当前租户管理资格由 [tenantAccess](../uqp-platform/uqp-workspace/web/src/features/access/tenantAccess.ts) 统一判断。具体作业操作仍以服务端为准 |
| 工作台登录和初始化 | [sessionSlice.ts](../uqp-platform/uqp-workspace/web/src/store/sessionSlice.ts) 与 [loadWorkspace.ts](../uqp-platform/uqp-workspace/web/src/store/loadWorkspace.ts) | 会话管理负责登录、退出和迟到响应。初始化负责数据源、个人资产与草稿装载。线上租户和角色由服务端提供 |
| Console 单实例并发上限 | [features/adapter-caps](../uqp-platform/uqp-console/web/src/features/adapter-caps) | 资源池和保护上限两个入口复用数据筛选与编辑规则 |
| 通用展示 | [uqp-ui/src](../uqp-platform/uqp-ui/src) | 仅包含渲染、样式和交互回调。各应用保留接口、路由、权限判断与存储 |

安装任一前端的依赖后，在仓库根目录运行 `node uqp-platform/check-web-boundaries.mjs`。CI 同样检查两个应用的源码导入和包依赖，禁止跨应用引用、Console 引入 Monaco、共享组件直接访问网络或浏览器存储。

### 2.1 启动开发服务器

```bash
# 终端一，Workspace 开发入口 http://localhost:5174/
pnpm --dir uqp-platform/uqp-workspace/web install --frozen-lockfile
pnpm --dir uqp-platform/uqp-workspace/web dev

# 终端二，Console 开发入口 http://localhost:5175/ui/
pnpm --dir uqp-platform/uqp-console/web install --frozen-lockfile
pnpm --dir uqp-platform/uqp-console/web dev
```

两套 Vite 开发服务器均未配置 API 代理。Workspace 请求同源 `/ws/api/v1/`，Console 请求同源 `/api/v1/`。测试真实登录和接口时，请使用第 3 节的后端入口，或在各自的开发域名下转发对应 API。

离线调试工作台编辑器时，可改用 `VITE_MOCK_MODE=true pnpm --dir uqp-platform/uqp-workspace/web dev` 启动 Workspace。`?mock=1` 不会启用模拟模式。

### 2.2 修改共享展示组件

两个应用都以 `file:../../uqp-ui` 引用 `@uqp/ui`。共享包提供组件和 CSS，路由、登录回调、API 请求与业务状态留在各自应用中。

修改共享包后，重新执行两端的安装命令并重启开发服务器，再运行[两端的检查](#unit-tests)。如果仍加载旧文件，在对应的 `install --frozen-lockfile` 命令后加 `--force` 刷新本地依赖。若修改了共享包的依赖声明，先在两端分别运行 `pnpm install` 更新各自的锁文件。

### 2.3 构建静态文件和后端 JAR

默认构建将静态文件输出到各自的 `web/dist/`。Workspace 使用相对资源路径 `./`，Console 使用 `/ui/`。两个应用的资源路径分别固定在各自的 Vite 配置中。

```bash
pnpm --dir uqp-platform/uqp-workspace/web build
pnpm --dir uqp-platform/uqp-console/web build
```

要让后端直接提供页面，选择对应的一组命令。先用 `VITE_OUT_DIR` 将产物写入该模块的 `src/main/resources/ui/`，再由 Maven 打包。Vite 会先清空指定的输出目录。

```bash
# Workspace，后端入口 /
VITE_OUT_DIR=../src/main/resources/ui pnpm --dir uqp-platform/uqp-workspace/web build
mvn -f uqp-platform/pom.xml -B -ntp -pl uqp-workspace -am package

# Console，后端入口 /ui/
VITE_OUT_DIR=../src/main/resources/ui pnpm --dir uqp-platform/uqp-console/web build
mvn -f uqp-platform/pom.xml -B -ntp -pl uqp-console -am package
```

本机镜像构建脚本优先使用 pnpm 按锁文件安装和打包。只有 npm 的环境沿用原有构建方式，需要先在对应的 `web/` 安装依赖。只构建工作台时，执行 `./uqp-platform/deploy/k8s-local/scripts/build.sh --only workspace`。只构建控制台时，将参数改为 `--only console`。

---

## 3. 本机 Kubernetes 联调（Docker Desktop）

需备齐 Docker Desktop Kubernetes（`docker-desktop` context）、Bash、Python 3、OpenSSL、Node.js 与 pnpm。本机 Trino 预配 `tpch`、`memory` 与连接模拟业务库的 `mysql` Catalog；`uqp-client` 预设工作台地址（`bd-cli save`/`run` 默认走工作台，加 `--local` 切本地书签）。

### 3.1 构建、部署与访问入口

先按[本机 Airflow 托管说明](architecture/airflow-hosting.md)准备执行主体和凭据。调度器健康只说明服务在线，验收还需检查是否载入已批准的作业。

```bash
cd uqp-platform/deploy/k8s-local/scripts
./build.sh                       # 默认构建 gateway,console,workspace,meter,client（支持 --only / --skip-tests）
./build.sh --only jupyter,airflow # 准备 JupyterLab 及版本固定的 Airflow 3.4.1 镜像
./deploy.sh                      # 依次初始化 Secret/依赖并部署最新镜像（指定版本用 --tag "$TAG"）
```

部署完成后信任 `.generated/ca.crt`，在独立终端分别启动下面的本机端口转发。在 Workspace 选择单点登录。浏览器通过回环地址访问模拟授权页，Workspace 在集群内兑换授权码。默认合成账号为平台管理员，参见 [05-mock-enterprise.yaml](../uqp-platform/deploy/k8s-local/infra/05-mock-enterprise.yaml)。

模拟登录使用一次性授权码和 PKCE，每次登录签发一枚新的 30 分钟访问令牌。到期后请重新走单点登录。直接使用固定样本做一次性冒烟时，网关以首次验证时间限制其有效期。反复提交同一固定样本不能延长有效期。此模拟服务为单副本，重启后需重新登录。

```bash
kubectl --context docker-desktop -n uqp port-forward svc/uqp-workspace 8444:8443   # https://localhost:8444/
kubectl --context docker-desktop -n uqp port-forward --address 127.0.0.1 svc/uqp-mock-enterprise 28091:8091
kubectl --context docker-desktop -n uqp port-forward svc/uqp-console   8443:8443   # https://localhost:8443/ui/
# 幂等导入 7 个演示业务线租户（需先转发 Console 8443）：
cd uqp-platform/deploy/k8s-local && python3 scripts/seed-realistic-tenants.py
# 测试客户端冒烟：
kubectl --context docker-desktop -n uqp exec deploy/uqp-client -- bd-cli --access-token person-vip --cid 10 --execute 'SELECT 1'
```

### 3.2 本机证书、密钥轮换与常用诊断

`scripts/init-certs-and-secrets.py` 将证书、密钥与凭据生成在 `.generated/`（不进 git，修改主密钥或丢失备份会导致已加密数据源密码无法解密）。单/多项轮换：`python3 init-certs-and-secrets.py --rotate <名称...>` → `./deploy.sh` → 按脚本输出重启受影响工作负载。

| 可轮换项 | 行为说明 |
| --- | --- |
| `gateway-tls` / `console-tls` / `workspace-tls` / `relay-a-mtls` / `relay-b-mtls` | 用原内部 CA 重签叶子证书 |
| `master-key` | 新增下一版本并设为活跃版本，旧版保留供解密，重加密完成后再清理 |
| `forward-sign` / `console-sign` | 新增下一 `kid`，切换生效且旧 Token 过期后删除旧文件再部署 |
| `internal-token-workspace` / `session-key` / `airflow-api-password` / `airflow-webserver-secret` / `jupyter-token` / `scs-token` / `redis-password` / `trino-shared-secret` | 重新生成对应 Secret 并重启消费方 |
| `airflow-db-password` | 本机 Airflow 3.4.1 的独立 PostgreSQL 仅在首次初始化时使用该值。轮换时须同步修改库内角色密码并更新 Secret 和 Pod，保留数据卷 |
| `postgres-admin-password` / `trino-rg-password` / `console-trino-rg-password` / `workspace-db-password` / `postgres-superuser-password` | 重新生成后由 `uqp-postgres-setup` 在部署时同步至 PostgreSQL（superuser 会暂存 `.previous`，部署完前勿二次轮换） |

- **常用诊断**：
  - Redis：`kubectl --context docker-desktop -n uqp exec statefulset/uqp-redis -- redis-cli PING`（上限 `256MB`、`noeviction`）。
  - 指标：`kubectl --context docker-desktop -n uqp exec deploy/uqp-gateway -- curl -s localhost:9404/metrics`。
  - 网络隔离：[10-network-policies.yaml](../uqp-platform/deploy/k8s-local/infra/10-network-policies.yaml) 限制 Pod 间访问（不能仅凭 `port-forward` 判定策略生效）。
  - 改 ConfigMap 后进程仍用旧值 → `kubectl --context docker-desktop -n uqp rollout restart deployment/<名称>`；网关每 ~10 秒自动重载 PG 配置；Trino 原生保护上限写入后 ~1 秒生效。

---

<a id="unit-tests"></a>

## 4. 单元测试与端到端验收

按改动影响范围从仓库根目录执行对应测试（Java 单测也可直接用本机 `uqp-maven-builder:25` 与 `uqp-m2-cache` 卷运行）：

```bash
# 1. Java 模块单测（可按需替换模块，如 uqp-console,uqp-workspace,uqp-authorization,uqp-usage-meter,bd-cli）
mvn -f uqp-platform/pom.xml -B -ntp -pl uqp-workspace,bd-cli -am test
# 网关插件与扩展点测试（含构建网关镜像）
./uqp-platform/deploy/k8s-local/scripts/build.sh --only gateway

# 2. 每个前端运行与 CI 相同的检查
(cd uqp-platform/uqp-workspace/web && pnpm install --frozen-lockfile && pnpm lint && pnpm typecheck && pnpm test && pnpm build)
(cd uqp-platform/uqp-console/web && pnpm install --frozen-lockfile && pnpm lint && pnpm typecheck && pnpm test && pnpm build)

# 3. Helm Chart（核心 + 工作台）与归档单测
python3 -m unittest discover -s uqp-platform/deploy/k8s-production -p "test_*.py" -v
python3 -m unittest discover -s uqp-platform/deploy/k8s-workspace-production -p "test_*.py" -v
python3 -m unittest discover -s uqp-platform/deploy/usage-archive -p "test_*.py" -v
python3 -m unittest discover -s uqp-platform/deploy/usage-archive/receipts -p "test_*.py" -v

# 4. 本机清单与网络策略 pytest
docker run --rm -v "$PWD/uqp-platform/deploy/k8s-local:/src:ro" python:3.12 sh -c 'mkdir /t && tar -C /src --exclude=.generated --exclude=__pycache__ -cf - . | tar -C /t -xf - && cd /t/scripts && pip install -q pytest pyyaml && python -m pytest -q tests'

# 5. 本机 K8s 端到端验收（默认覆盖 All-in-Trino 现行架构；--tenancy 含演示租户用例；--only 可单跑）
cd uqp-platform/deploy/k8s-local
python3 scripts/verify-all-e2e.py --list
python3 scripts/verify-all-e2e.py --only workspace_cli
```

---

## 5. 贡献、分支与提交规范

1. **一次只解决一个问题**：围绕一个用户可验收的行为组织跨端改动，保证单次变更可独立验证与回退；无关重构与格式化另行提交。开始前先核对 `git status --short`。
2. **分支与提交格式**：新分支用 `<类型>/<简短英文主题>`（如 `feat/workspace-cli-queries`），提交标题用 `类型(范围): 动作和结果`（破坏兼容性在范围后加 `!` 并写迁移/回退方案）：
   - **类型**：`feat`（新能力）、`fix`（修缺陷）、`perf`（附同口径基准）、`refactor`（不改外部行为）、`test`/`docs`/`ci`/`build`。
   - **范围**：选主责模块（`workspace`、`bd-cli`、`gateway`、`console`、`uqp-ui`、`deploy`），正文列关联模块、验证覆盖与回退办法。
3. **提交前四项必查**：
   - 只暂存本次修改，执行 `git diff --cached --stat` 与 `git diff --cached --check`。
   - **严禁提交**个人 Token、Cookie、私钥、`.generated/`、真实数据样本、查询溢写与本机历史。
   - 用户可见参数、接口、权限或架构路径变更时，同步更新 `README.md` 与 `docs/` 下的对应手册；数据库仅用追加式 Flyway 迁移。
   - 跨端改动至少覆盖正常路径、未授权访问与重试/恢复，在 [PR 模板](../.github/pull_request_template.md) 明确区分真实执行、模拟依赖与未覆盖项（不自动执行提交、推送或发布）。
