# UQP 湖仓工作台统一前端

统一查询平台（UQP）面向企业内部用户与治理管理员的一体化前端工作台，整合 SQL 开发工作区、多引擎数据源目录、查询历史，以及租户/平台治理入口。

## 核心能力

- **统一交互与纯中文体验**：面向企业内部用户，全程中文术语（与 `docs/concepts.md` 对齐），东八区（`Asia/Shanghai`）时间展示，CSV 导出默认附带 UTF-8 BOM 以兼容 Windows Excel。
- **多租户与按角色导航**：顶栏内置租户上下文切换器；侧栏按角色权限分为「工作区」「数据分析」「租户治理」「平台治理」分区。
- **五引擎统一 SQL 编辑器**：支持 Trino / Spark / MySQL / Doris / ClickHouse 数据源切换、只读保护模式（禁写）、参数化 SQL、多语句执行、结果集图表与下载。
- **深链路由与代码分割**：支持 `#/<route>?id=&table=&folder=&q=` Hash 路由、浏览器前进后退，各业务页面按需懒加载。

## 环境要求

| 项 | 要求 | 说明 |
| --- | --- | --- |
| Node.js | 20.19+ 或 22.12+ | Vite 7 要求 |
| pnpm | 9.x | 锁定 `pnpm-lock.yaml` |

## 常用命令

```bash
cd uqp-platform/uqp-sql-editor
pnpm install --frozen-lockfile
pnpm dev        # 启动开发服务器（http://localhost:5174）
pnpm lint       # ESLint 代码检查
pnpm typecheck  # TypeScript 类型检查
pnpm test       # Vitest 单元测试
pnpm build      # 生产构建（产物输出至 dist/）
```

## 目录结构

```text
uqp-sql-editor/
├─ index.html / package.json / vite.config.ts / eslint.config.js
└─ src/
   ├─ main.tsx / App.tsx   入口、Hash 路由分发与按需懒加载
   ├─ layout/              统一壳层（顶栏、租户切换、按角色分组侧栏）
   ├─ editor/              SQL 编辑器（Monaco、工具栏、结果与图表、辅助面板）
   ├─ pages/               业务页面（工作区、查询、历史、目录、数据源、治理入口）
   ├─ components/          统一基础组件库（按钮、表格、弹窗、菜单、树等）
   ├─ overlays/            全局搜索、命令面板、快捷键与分享/定时弹窗
   ├─ store/               全局状态与工作区种子数据
   ├─ api/                 后端异步接口契约与错误码映射
   ├─ mock/                离线演示模式本地 SQL 解释器与样例数据
   └─ icons/ styles/ lib/  图标、设计 Token、路由与中文格式化工具
```
