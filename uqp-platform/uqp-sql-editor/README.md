# UQP 企业级湖仓数据平台前端

同一套前端源码分别构建 **Workspace 湖仓工作台** 和 **Console 管理控制台**。两者可以独立部署。用户登录后，导航依据服务端返回的角色和功能开关展示，实际操作由对应服务端授权。

| 用户任务 | 从哪里开始 |
| --- | --- |
| 问数后继续分析 | 接入个人凭据并开启跨端保存后，智能体通过 `bd-cli` 保存查询。在 Workspace 的「已保存查询」中找到它，点击「只读运行」查看结果和图表。每次运行都检查当前账号的表权限。[跨端分析手册](../../docs/workspace-cli.md) |
| 开发和运行作业 | 在 Workspace 配置任务、引用已获授权的查询。提交前逐个节点检查表读写权限。查看运行记录和脱敏日志分别受作业授权约束。[作业权限手册](../../docs/workspace-job-access.md) |
| 管理租户和资源 | 在 Console 维护数据源、资源组、路由、租户配额和审批。企业权限中心负责账号的数据角色和表级授权。[表权限说明](../../docs/table-authorization.md) |

## 计算与调度

- **交互分析**通过网关将 SQL 路由到 Trino。可查的数据源以环境已接入的 Catalog 和账号授权为准。控制台保留旧版代理与在线入口配置，当前分析网关只接收 Trino 数据源。
- **交互开发**可按需接入 JupyterLab 和 Spark Connect。Workspace 的直连 Spark SQL 与 Trino 共用表级读写授权规则。
- **批处理**可接入企业共享 Airflow，使用企业已有的 Kubernetes 原生 Spark 弹性算力。保存 Cron 表达式只记录计划，周期发布和补跑的实施范围见 [Airflow 接入设计](../../docs/architecture/airflow-integration.md)。

## 本地开发

使用 Node.js 22.12+ 和 pnpm 10，与仓库 CI 的主版本一致。

```bash
cd uqp-platform/uqp-sql-editor
pnpm install --frozen-lockfile
pnpm dev        # http://localhost:5174
pnpm lint
pnpm typecheck
pnpm test
pnpm build      # 默认输出到 dist/
```

开发服务器默认访问同源后端。仅体验查询编辑和示例数据时，可以打开 `http://localhost:5174/?mock=1`。模拟目录中的引擎名称用于展示，实际接入和权限验证需要对应的后端服务。

## 分别构建两个入口

以下命令在当前前端目录的 Bash 环境运行。各自输出到独立目录，Vite 构建时会清空对应的输出目录。

```bash
VITE_PLANE=workspace VITE_BASE=./ VITE_OUT_DIR=dist/workspace pnpm build
VITE_PLANE=console VITE_BASE=/ui/ VITE_OUT_DIR=dist/console pnpm build
```

`VITE_PLANE` 指定入口。未设置时，页面根据 URL 路径识别 `/ui/` 下的 Console。生产打包使用[项目构建脚本](../deploy/k8s-local/scripts/build.sh)将两套产物分别写入对应服务的资源目录。

## 目录结构

```text
uqp-sql-editor/
├─ index.html / package.json / vite.config.ts
└─ src/
   ├─ main.tsx / App.tsx   应用启动、会话校验和页面加载
   ├─ layout/              导航、租户切换和按角色展示的菜单
   ├─ editor/              SQL 编辑器、查询结果和图表
   ├─ pages/               数据分析、开发、作业及治理入口
   ├─ governance/          Console 治理页面、表单和接口
   ├─ components/          通用界面组件
   ├─ overlays/            全局搜索、命令面板和弹窗
   ├─ store/               应用状态和演示数据
   ├─ api/                 Workspace 接口和后端适配
   ├─ mock/                模拟查询和示例数据
   └─ icons/ styles/ lib/  图标、样式、路由和工具函数
```
