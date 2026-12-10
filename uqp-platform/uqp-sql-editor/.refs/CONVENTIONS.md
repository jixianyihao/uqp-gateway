# 列表页实现约定（子代理必读）

本文件是 17 个导航页统一实现约定的唯一来源。动手前先读完本文件、对应页面的参考笔记、
样板页，再开始写。

## 0. 必读材料

| 材料 | 路径 | 用途 |
| --- | --- | --- |
| 页面参考 | `uqp-platform/uqp-sql-editor/.refs/<page>.md` | 原版页面的实测结构。**只按参考里写到的做。** |
| 样板页 | `src/pages/models/{store.ts,index.tsx}` | 已按参考实现并浏览器实测通过，照它的结构写 |
| 共享骨架 | `src/pages/shared/index.tsx` + `src/styles/pages-shared.css` | 尺寸来自原版实测，**优先复用，不要重写** |
| 组件库 | `src/components/index.ts` 及各组件文件 | 用之前先读对应文件确认 props |
| 图标 | `src/icons/paths.ts` | 229 个图标，键名自己读文件确认；**不要改这个文件** |
| 工具函数 | `src/lib/format.ts` | `formatRelativeTime` / `formatDate` / `formatDateTime` / `formatDuration` / `formatBytes` / `formatNumber` / `formatCount` / `copyText` |
| 当前用户 | `src/store/seed.ts` 的 `CURRENT_USER` | email 是 `you@example.com` |

参考笔记里标了「未采集」的部分：自己按原版形态设计 mock，并在最终报告里列出来。
**不要在任何地方声称这些部分与原版一致。**

## 1. 文件所有权（严格）

你**只能**创建/修改：

- `src/pages/<你负责的 slug>/**`
- `src/styles/pages-<slug>.css`（只有需要页面专属样式时才创建）

**绝对不要修改**：

- `src/App.tsx`、`src/main.tsx`
- `src/components/**`、`src/store/**`、`src/icons/**`、`src/lib/**`
- `src/styles/{tokens,base,components,app,pages-lakehouse,pages-catalog,pages-misc,pages-shared}.css`
- `src/pages/shared/**`、其它页面的目录
- `.refs/**`、仓库根目录的任何文件、`package.json`、`tsconfig.json`

如果确实需要共享层改动，**不要自己改**，写进报告里交给主会话。

## 2. 入口约定

- 入口文件：`src/pages/<slug>/index.tsx`
- 必须具名导出：`export const <PascalSlug>Page: React.FC`
  （例：`jobs` → `JobsPage`；`ai-gateway` → `AiGatewayPage`；`visual-data-prep` → `VisualDataPrepPage`）
- 不要 default export
- 页面专属样式文件由**页面自己 import**（主会话不会改 `main.tsx`）：
  在 `index.tsx` 顶部写 `import '../../styles/pages-<slug>.css';`。
  只有确实需要页面专属样式时才创建这个文件；不需要就不建、也不 import。
- 页面渲染在 `<main className="db-main">`（flex column、`overflow: hidden`）里；
  普通列表页根元素用 `<ListPage>`。三栏工作台这类特殊页面可以自己写根元素。
- 页面状态：本地 `useState` + `src/pages/<slug>/store.ts` 的 zustand store。
  **不要动 `src/store/appStore.ts`。**
- 深链：`useAppStore((s) => s.navParams)` 提供 `id?` / `filter?` / `q?`；
  在 `useState` 的初始化函数里读一次即可。
- 跨页跳转：`useAppStore((s) => s.navigate)(route, params)`；
  `RouteId` 见 `src/store/types.ts`，**不要新增 RouteId**。

## 3. 样式约定

- 只用 `--db-*` token（`src/styles/tokens.css`），不要写死颜色和字号。
- 页面专属类名一律用 `db-<slug>-` 前缀（slug 里的连字符保留，例：`db-data-ingestion-card`）。
- 不要在页面 CSS 里重新定义 `db-lp*`、`db-chip*` 或任何共享组件的类；
  需要微调时用自己的前缀类 + 更具体的选择器。
- `LpTable` 的列宽：知道原版比例就用 `grow`（与实测列宽成比例），不知道就按内容合理分配。

## 4. 数据约定

- 纯 mock：**不发任何网络请求**，不新增依赖。
- 种子数据写死成固定数组，不要用 `Math.random()`。
- 每个列表至少 8~25 行，保证搜索、筛选、排序、列选择、分页都真的能生效。
- 数据形态照参考里的示例行；示例行照抄，其余行按同样形态补齐。
- **不要**在界面上加「Sample data」「Mock」之类的标记（原版没有）。

## 5. 文案约定

- 界面文案用英文，与原版一致。
- 参考里出现过的标题、按钮文案、placeholder、aria-label 一律照抄。

## 6. 二级入口（必须做全，而且要真的能点）

参考里出现的每一个都要实现：

- 标签页：切换后内容、表格、空态都要跟着变
- 过滤片（chip / chip 菜单）与左侧筛选面板（`Show all filters` 开关）
- 搜索框：真的过滤数据
- 排序菜单 / 视图菜单 / `Select columns`：勾选真的增删列
- 行内控件：⋮ 菜单（**参考里采集到了才做**）、Favorite、Preview、标签 `+N` 溢出
- 创建按钮 / 分裂按钮的下拉菜单（参考里采集到了才做）
- 横幅：参考里写「可关闭」的就做成可关闭
- 空态：每个可能变空的视图都要有
- 分页：参考里有才做
- 行点击 → 详情：用 `Drawer` 或 `Modal`；参考没写详情内容就自己设计并写进报告

## 7. 质量门槛

- `pnpm typecheck` 必须 0 error（TS 严格模式 + `noUnusedLocals` / `noUnusedParameters`）。
- 验证命令：`cd uqp-platform\uqp-sql-editor; pnpm typecheck`。
  并行开发时别人的文件可能还没写完——**报错不在你自己的文件里就忽略**，只修自己的。
- 不要跑 `pnpm dev` / `pnpm build` / `pnpm test`（主会话负责；5174 端口已被占用）。
- 不要打开或操作浏览器。

## 8. 报告格式

完成后按这四点回报，简明即可：

1. 创建/修改的文件列表
2. 实现的二级入口清单
3. 「未按原版核实」清单（参考里未采集、由你自行设计的部分）
4. typecheck 结果（自己文件的错误数）
