# UQP SQL Editor

Databricks SQL Editor 的**全量前端复刻**（编辑器 + 周边页面 + 二级入口）。独立前端工程，**只做前端 UX：数据全部是 mock，不接后端**。

- 位置：`uqp-platform/uqp-sql-editor`（独立工程，不并入 `uqp-console/web`）
- 覆盖：SQL 编辑器、Queries、Query History、SQL Warehouses、Catalog / Workspace / Recents，以及 17 个工作区页面（Models、Data Ingestion、Jobs & Pipelines、Runs、Compute、Discover、Marketplace、Dashboards、Genie Agents、Alerts、Visual Data Prep、Playground、Agents、AI Gateway、Experiments、Features、Serving）
- 路由：24 个页面分支 + 未识别路由的 `RouteFallback` 兜底；左侧导航 5 组 25 项（`New` 是下拉触发器，不占路由）
- 文档：`docs/PRODUCT.md`（产品说明：范围、设计体系、实测尺寸、17 个页面逐页说明、已知偏差）；`.refs/`（原版参考笔记，保真度依据）

## 环境要求

| 项 | 要求 | 备注 |
| --- | --- | --- |
| Node.js | 20.19+ 或 22.12+ | Vite 7 的要求；开发时用 v24.19.0 验证 |
| pnpm | 9.x | `pnpm-lock.yaml` 为 lockfile 9.0；没有 pnpm 可 `corepack enable` 或 `npm i -g pnpm@9` |

## 快速开始

```bash
# 1. 取代码（当前在 feature/databricks-sql-editor 分支，尚未合入 main）
git clone git@github.com:jixianyihao/uqp-gateway.git
cd uqp-gateway
git checkout feature/databricks-sql-editor

# 2. 安装依赖
cd uqp-platform/uqp-sql-editor
pnpm install --frozen-lockfile

# 3. 启动开发服务器
pnpm dev        # http://localhost:5174
```

## 全部命令

| 命令 | 作用 | 说明 |
| --- | --- | --- |
| `pnpm dev` | 开发服务器 | 固定端口 5174（`--strictPort`），端口被占用会直接报错 |
| `pnpm build` | 生产构建 | 先 `typecheck` 再 `vite build`，产物在 `dist/` |
| `pnpm preview` | 预览构建产物 | 同样占用 5174 |
| `pnpm typecheck` | 类型检查 | `tsc -p tsconfig.json --noEmit` |
| `pnpm test` | 单元测试 | `vitest run`（`src/store/seed.test.ts`、`src/mock/__tests__/engine.test.ts`，共 42 个用例） |

换端口：`pnpm dev -- --port 5175`（`strictPort` 仍然生效）。

仓库里不含 `node_modules/` 与 `dist/`，换机器必须重新安装依赖并构建。

## 部署为静态站点

`dist/` 是纯静态产物，Vite 配置了 `base: './'`，放在任意子路径都能跑，不需要改配置。

```bash
npx serve dist                        # 临时验证
python3 -m http.server -d dist 8080   # 临时验证
```

nginx 示例：

```nginx
server {
    listen 80;
    root /var/www/uqp-sql-editor/dist;
    index index.html;

    location / {
        try_files $uri /index.html;
    }
}
```

体积提示：Monaco 全量打包，主 chunk 约 4.97 MB（gzip 约 1.3 MB）。

## 目录结构

```
uqp-sql-editor/
├─ index.html
├─ package.json / pnpm-lock.yaml / tsconfig.json / vite.config.ts
├─ README.md
├─ docs/PRODUCT.md        产品说明文档
├─ .refs/                 原版参考笔记
└─ src/
   ├─ main.tsx / App.tsx  入口与路由分发（RouteView + RouteFallback）
   ├─ layout/             Shell（顶栏 + 侧栏）、nav.ts（5 组导航）
   ├─ pages/              shared/ 共享列表页骨架；<slug>/ 业务页面 + store.ts
   ├─ editor/             SQL 编辑器（Monaco、工具栏、结果与图表、左右面板）
   ├─ components/         组件库（Button、Menu、Modal、Toast、DataGrid 等）
   ├─ overlays/           全局搜索、命令面板、全局弹窗
   ├─ store/              全局状态与工作区种子数据
   ├─ mock/               本地 SQL 解释器与样例数据
   └─ icons/ styles/ lib/ 图标、样式（--db-* token）、工具函数
```

## 已知限制

- **无后端**：所有写操作只改本地状态或弹 Toast，刷新页面即回到种子数据。
- **无真实计算**：SQL 结果来自 `src/mock/engine` 的本地解释器，只覆盖种子 catalog 里的表与函数，不等价于 Databricks SQL。
- **无 hash 路由**：只能从站点根路径进入，深链不生效。
- **数据量偏小**：多数页面只有 10–25 行 mock，分页控件在多数页面不会触发翻页。

逐页的「未按原版核实项」与本轮保真度修正记录见 `docs/PRODUCT.md` 第 8 节。
