# UQP 研发、本机联调与贡献指南

本指南面向研发与测试人员，涵盖代码目录、统一前端双面构建、Docker Desktop Kubernetes 本机环境、全量测试命令以及分支与提交规范。生产部署请阅读 [生产部署手册](deploy.md)。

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
| [uqp-sql-editor](../uqp-platform/uqp-sql-editor) | Workspace 与 Console 统一 React/TS 前端源码，双面构建分别打包进各自 `src/main/resources/ui/` |
| [uqp-usage-meter](../uqp-platform/uqp-usage-meter) | 消费 Kafka 完成事件，释放并发占位并幂等写入 Redis 1d/7d 用量 |
| [uqp-authorization](../uqp-platform/uqp-authorization) | 分析网关与 Workspace 共用的企业表级读写授权公共库 |
| [bd-cli](../uqp-platform/bd-cli) | 基于 Trino CLI 484 的分析命令行与智能体 `--agent` 入口 |
| [deploy/k8s-local](../uqp-platform/deploy/k8s-local) | 本机 K8s 联调：`infra/`（依赖与模拟企业服务）、`apps/`（平台清单）、`docker/` 与 `scripts/` |

---

## 2. 统一前端双面开发（`uqp-sql-editor`）

使用 **Node.js 22.12+** 与 **pnpm 10**。源码结构：`src/layout/`（导航与角色菜单）、`src/editor/`（SQL 编辑器、结果与图表）、`src/pages/`（湖仓业务页）、`src/governance/`（Console 治理页）、`src/api/`（后端适配）、`src/store/` 与 `src/mock/`。

```bash
cd uqp-platform/uqp-sql-editor
pnpm install --frozen-lockfile
pnpm dev             # 本地开发 http://localhost:5174（禁止 ?mock=1；无后端纯模拟须用 VITE_MOCK_MODE=true pnpm dev）
pnpm lint && pnpm typecheck && pnpm test

# 分别构建两套独立静态产物（Console 构建零 Monaco 依赖）
VITE_PLANE=workspace VITE_BASE=./    VITE_OUT_DIR=dist/workspace pnpm build
VITE_PLANE=console   VITE_BASE=/ui/  VITE_OUT_DIR=dist/console   pnpm build
```

---

## 3. 本机 Kubernetes 联调（Docker Desktop）

需备齐 Docker Desktop Kubernetes（`docker-desktop` context）、Bash、Python 3、OpenSSL、Node.js 与 pnpm。本机 Trino 预配 `tpch`、`memory` 与连接模拟业务库的 `mysql` Catalog；`uqp-client` 预设工作台地址（`bd-cli save`/`run` 默认走工作台，加 `--local` 切本地书签）。

### 3.1 构建、部署与访问入口

```bash
cd uqp-platform/deploy/k8s-local/scripts
./build.sh                       # 默认构建 gateway,console,workspace,meter,client（支持 --only / --skip-tests）
./build.sh --only jupyter,airflow # 首次联调按需准备本地 JupyterLab 与 Airflow 演示镜像
./deploy.sh                      # 依次初始化 Secret/依赖并部署最新镜像（指定版本用 --tag "$TAG"）
```

部署完成后在两个终端开启端口转发，信任 `.generated/ca.crt` 后浏览器访问（首次体验 Console/Workspace 可用平台管理员 `person-vip` 登录，全部演示账号见 [05-mock-enterprise.yaml](../uqp-platform/deploy/k8s-local/infra/05-mock-enterprise.yaml)）：

```bash
kubectl --context docker-desktop -n uqp port-forward svc/uqp-workspace 8444:8443   # https://localhost:8444/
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
| `postgres-admin-password` / `trino-rg-password` / `console-trino-rg-password` / `workspace-db-password` / `airflow-db-password` / `postgres-superuser-password` | 重新生成后由 `uqp-postgres-setup` 在部署时同步至 PostgreSQL（superuser 会暂存 `.previous`，部署完前勿二次轮换） |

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

# 2. 前端类型检查、Lint、单测与构建
pnpm --dir uqp-platform/uqp-sql-editor typecheck
pnpm --dir uqp-platform/uqp-sql-editor lint
pnpm --dir uqp-platform/uqp-sql-editor test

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
   - **范围**：选主责模块（`workspace`、`bd-cli`、`gateway`、`console`、`sql-editor`、`deploy`），正文列关联模块、验证覆盖与回退办法。
3. **提交前四项必查**：
   - 只暂存本次修改，执行 `git diff --cached --stat` 与 `git diff --cached --check`。
   - **严禁提交**个人 Token、Cookie、私钥、`.generated/`、真实数据样本、查询溢写与本机历史。
   - 用户可见参数、接口、权限或架构路径变更时，同步更新 `README.md` 与 `docs/` 下的对应手册；数据库仅用追加式 Flyway 迁移。
   - 跨端改动至少覆盖正常路径、未授权访问与重试/恢复，在 [PR 模板](../.github/pull_request_template.md) 明确区分真实执行、模拟依赖与未覆盖项（不自动执行提交、推送或发布）。
