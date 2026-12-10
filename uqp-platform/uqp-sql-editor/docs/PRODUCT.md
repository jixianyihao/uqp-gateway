# UQP SQL Editor — 产品说明文档

> 工程路径：`uqp-platform/uqp-sql-editor/`
> 技术栈：React 19 + TypeScript + zustand + Vite 7 + Monaco Editor 0.58
> 文档版本：对应当前工作区代码（2026-12）

---

## 1. 产品定位与范围

### 1.1 这是什么

`uqp-sql-editor` 是 **Databricks 工作区 SQL Editor 的纯前端复刻**。它用一套 mock 数据与本地模拟引擎，重建了 Databricks 工作区左侧导航所覆盖的主要页面外观与交互，目标是「打开就能用、点哪都有反馈」的前端演示工程。

工程本身没有服务端：所有数据来自 `src/store/seed.ts`（工作区种子）、`src/pages/<slug>/store.ts`（各页本地种子）与 `src/mock/**`（catalog 规格与 SQL 模拟引擎）。

### 1.2 复刻范围

| 范围 | 内容 |
| --- | --- |
| 工作区外壳 | 顶栏（产品标识、搜索、试用/工作区/应用/账号菜单）、左侧导航（5 个分组、25 个导航项、展开/折叠/悬停浮层） |
| 全局能力 | 全局搜索（Ctrl+P）、命令面板（Ctrl+Shift+P）、Toast、Modal / Drawer / Popover / Tooltip、13 组全局快捷键 |
| SQL 编辑器 | 多标签 + 分屏、Monaco SQL 编辑（补全、主题、格式化）、运行与结果（表格 / 图表）、参数、版本历史、调度、分享、评论、Genie Code 面板 |
| 列表页 | 17 个业务页面 + Queries / Query History / SQL Warehouses / Workspace / Recents / Catalog Explorer，共用一套「共享列表页骨架」 |
| 数据 | 3 个 catalog、18 张表；7 条已保存查询；8 条运行历史；4 个 SQL 仓库；17 个工作区文件；6 条最近访问 |

### 1.3 明确不做的事

- **无后端**：不发任何网络请求，不新增后端依赖；所有「提交 / 保存 / 同步」类动作只弹 Toast 提示。
- **无真实计算**：SQL 运行结果由 `src/mock/engine/**`（分词 → 解析 → 执行 → 格式化）本地生成，不连接任何 Databricks 服务。
- **无真实身份**：当前用户固定为 `you@example.com` / `UQP Workspace` / `AWS` / `ap-southeast-1`（`src/store/seed.ts` 的 `CURRENT_USER`）。
- **不接外部链接**：所有「Learn more / Documentation / Send feedback / Upgrade / Sign out」等入口都只弹 Toast。
- **不创建真实资源**：Job、Pipeline、连接器、仪表板、模型、Agent、Marketplace 申请等「创建」动作都是本地 mock 状态变更或提示。
- **未实现真实编辑器**：Monaco 只用 SQL 语言 + 一个 worker；没有 notebook / Python / R 运行时。

---

## 2. 信息架构

### 2.1 左侧导航（5 组 / 25 项）

来源：`src/layout/nav.ts` 的 `NAV_GROUPS`。

| 分组 | 导航项（`RouteId` → 导航名） |
| --- | --- |
| *(无标题，根组)* | `new` → New（是下拉菜单，不是页面）、`workspace` → Workspace、`recents` → Recents、`catalog` → Catalog、`jobs` → Jobs & Pipelines、`compute` → Compute、`discover` → Discover、`marketplace` → Marketplace |
| **Analytics** | `dashboards` → Dashboards、`genie-agents` → Genie Agents、`alerts` → Alerts、`visual-data-prep` → Visual Data Prep |
| **Lakehouse** | `sql-editor` → SQL Editor、`queries` → Queries、`query-history` → Query History、`sql-warehouses` → SQL Warehouses |
| **Data Engineering** | `runs` → Runs、`data-ingestion` → Data Ingestion |
| **AI/ML** | `playground` → Playground、`agents` → Agents、`ai-gateway` → AI Gateway、`experiments` → Experiments、`features` → Features、`models` → Models、`serving` → Serving |

- 分组标题（`Analytics` / `Lakehouse` / `Data Engineering` / `AI/ML`）本身是**可折叠按钮**，点击切换该组的展开状态（`navGroupCollapsed`，按分组名记忆）。
- `New` 是一个下拉按钮，菜单项：`Query`（Ctrl+Alt+N）、`Notebook`、`Dashboard`、`Genie space`、`—`、`Job`、`Ingestion pipeline`、`Folder`。
- 导航项图标来自 `src/icons/paths.ts`（229 个图标）。

### 2.2 顶栏

来源：`src/layout/Shell.tsx` 的 `TopNav`。从左到右：

| 位置 | 内容 |
| --- | --- |
| 最左 | 侧栏开关按钮（`aria-label="Toggle navigation"`，`data-testid="side-nav-menu"`）+ 产品标识按钮（堆叠查询层 Logo + 文字 `UQP`，点击回到 SQL Editor） |
| 中偏左 | 全局搜索按钮（放大镜 + 文案 `Search` + `Kbd` 提示 `Ctrl+P`） |
| 中偏右 | `Manage trial` 按钮（`sparkles` 图标）：菜单含 `Upgrade to Standard` / `Invite teammates` / `Trial details`（打开反馈弹窗），头部显示 `UQP Workspace` + `14 days left in your trial` |
| 右侧 | 工作区切换按钮（显示当前工作区名）：菜单含当前工作区（勾选态）、`Create workspace`、`Workspace settings`（跳转 Compute） |
| 右侧 | `Genie Code` 按钮（跳转 SQL Editor 并打开右侧 Genie 面板） |
| 右侧 | Apps 九宫格按钮（9 个应用：SQL Editor / Dashboards / Genie / Notebooks / Catalog / Compute / Jobs & Pipelines / Marketplace / Playground） |
| 最右 | 账号头像菜单：`Profile`、`Settings`（跳转 Compute）、`Keyboard shortcuts`（打开快捷键弹窗）、`Send feedback`、`Sign out` |

顶栏整体可以被隐藏（`topNavHidden`），入口在 SQL 编辑器右栏图标按钮与命令面板里。

### 2.3 路由与导航方式

- **无 hash 路由、无 react-router**。路由状态在 `src/store/appStore.ts`：`route: RouteId` + `navParams: NavParams`，切换由 `navigate(route, params?)` 完成（`navigate: (route, params) => set({ route, navParams: params ?? {} })`）。
- 初始路由是 `sql-editor`。
- 侧栏项渲染为 `<a href="#/<id>">`，但 `onClick` 里 `preventDefault()` 后调用 `navigate(item.id)`，**地址栏不会变化**。
- 深链参数通过 `navParams` 传递：`table`（Catalog）、`folder`（Workspace）、`q`（搜索词）、`id`（选中的条目，用于详情弹层）、`filter`（预置过滤值，如 `owned-by-me` / `favorited` / `certified` / `popular` / `free` / `connections` / `modified-this-week`）。
- 渲染分发在 `src/App.tsx` 的 `RouteView`：`switch (route)`。`RouteId` 共 25 个（`src/store/types.ts`），其中 `new` 只是下拉触发器、不产生路由分支，`RouteView` 实际有 **24 个 `case` 分支**；未识别的路由落到 `RouteFallback` 兜底（`EmptyState`：标题 `Nothing to show`，说明 `The selected workspace page is not part of this replica.`）。

---

## 3. 设计体系

### 3.1 `--db-*` token 体系

全部设计变量集中在 `src/styles/tokens.css` 的 `:root`，工程内任何地方都不写死颜色与字号。

| 分组 | 代表 token |
| --- | --- |
| 文字 | `--db-text-base` / `--db-text-strong`（#161616）、`--db-text-subtle`（#6f6f6f）、`--db-text-disabled`（#a2a2a2）、`--db-text-inverse` |
| 表面 | `--db-surface-base`（#ffffff）、`--db-surface-subtle`（#f7f7f7）、`--db-surface-strong`、`--db-surface-hover`（#5252520a）、`--db-surface-active`、`--db-surface-disabled`（#ebebeb）、`--db-surface-backdrop` |
| 边框 | `--db-border-base`（#ebebeb）、`--db-border-subtle`、`--db-border-strong`（#6f6f6f）、`--db-border-hover`、`--db-border-disabled` |
| 强调色 | `--db-accent-surface` / `--db-accent-text` / `--db-accent-border`（#2272b4）、`--db-accent-surface-hover`（#0e538b）、`--db-accent-surface-active`（#04355d） |
| 语义色 | `--db-danger`（#c82d4c）、`--db-success`（#277c43）、`--db-warning`（#be501e）、`--db-info`（#694596）及各自的 surface / border |
| 字体 | `--db-font-family`、`--db-mono`、`--db-font-size-xs`(11) / `sm`(12) / `base`(13) / `md`(13) / `lg`(18) / `xl`(22) / `2xl`(32)、对应 `--db-line-height-*`、字重 400/500/600/700 |
| 间距 | 4px 网格：`--db-space-0-5`(2) … `--db-space-10`(40) |
| 圆角 | `--db-radius-sm`(4) / `md`(4) / `lg`(8) / `xl`(12) / `pill`(999) |
| 阴影 | `--db-shadow-card`、`--db-shadow-card-hover` 等 |
| 可视化 | `--db-viz-category-1` … `--db-viz-category-10`（图表配色板，`src/editor/ResultChart.tsx`） |

### 3.2 共享列表页骨架

`src/pages/shared/index.tsx` 提供 17 个业务页面共用的结构件，样式在 `src/styles/pages-shared.css`（类名统一 `db-lp*` / `db-chip*`）：

| 组件 | 作用 |
| --- | --- |
| `ListPage` | 页面容器（`db-lp`，可 `flush` 去左右内边距） |
| `PageTitle` | 标题区（标题 / 徽标 / 副标题 / 右侧动作区） |
| `LpTabs` | 标签页（`role="tablist"`，可带徽标、禁用态） |
| `LpSearch` | 搜索框（48px 大搜索框 / 32px `compact` 输入框，带 `Clear search`） |
| `LpToolbar` / `LpSpacer` | 工具行容器 |
| `Chip` / `ChipMenu` / `ChipIconButton` | 过滤片（普通片 / 带菜单的片 / 只有图标的片，如 `Show all filters`） |
| `GhostMenu` / `LinkButton` | 工具行右侧的无边框下拉按钮 / 文字链按钮 |
| `FilterPanel` / `FilterSection` / `FilterCheckboxList` | 左侧筛选面板（可折叠分组、复选列表） |
| `LpBody` / `LpMain` | 主体两栏（筛选面板 + 内容区） |
| `SectionRow` / `SectionTitle` / `LpControls` / `LpSection` / `LpSectionHead` / `ViewAllButton` | 分区标题行与分区容器 |
| `LpTable` | 表格（表头 sticky、可排序、行内操作区、表头操作区、空态插槽） |
| `CellText` / `RowLink` / `MetaText` / `TagList` / `RowIconButton` / `FavoriteButton` | 单元格内容件（`TagList` 超出折叠成 `+N`） |
| `LpEmpty` / `LpBanner` / `LpPager` | 空态 / 可关闭横幅 / 分页（`Previous` `Next` + `N / page`） |
| `LpCards` / `LpCard` | 卡片网格（`repeat(auto-fill, minmax(248px, 1fr))`） |

**过滤片弹出层的角色与焦点**（`src/components/Menu.tsx`）：

- 过滤片类菜单的弹出层是 `role="listbox"`，子项是 `role="option"` 并带 `aria-selected`；多选过滤片额外带 `aria-multiselectable`（`ChipMenu` 的 `multiselectable` 参数、`jobs/controls.tsx` 的 `MultiSelectFilter`、Features 页的 `FilterListbox`、Data Ingestion 的 `Source` 列表框）。列定制这类菜单传 `popupRole="menu"`，子项是 `role="menuitem"`。
- 弹出层打开后**下一帧**把焦点移入菜单容器（`requestAnimationFrame`），方向键 / `Home` / `End` 才能在子项间移动；菜单里含 `input` / `textarea` / `select` 时不抢焦点，悬停展开的二级菜单也不抢焦点。

### 3.3 实测尺寸表

来源：`src/styles/pages-shared.css`（数值来自对原版页面的实测，文件注释里标了「实测」出处）。

| 元素 | 尺寸 / 样式 |
| --- | --- |
| 页面容器 `.db-lp` | 左右内边距 32px（实测内容左缘 233px ＝ 侧栏 200px + 1px 边框） |
| 标题区 `.db-lp__header` | `padding-top: 24px` |
| 页面标题 `.db-lp__title` | 22px / 600 / line-height 28px |
| 副标题 `.db-lp__subtitle` | 12px / line-height 16px |
| 标签页行 `.db-lp__tabs` | `margin-top: 16px`，间距 16px，底部 1px 分隔线 |
| 标签页 `.db-lp__tab` | 高 31px（`padding: 4px 0 7px`），13px / 600 / line-height 20px；选中态底部 2px 指示条 |
| 大搜索框 `.db-lp__search` | 高 48px，圆角 16px，边框 1px #cbcbcb，阴影 `0 3px 6px rgba(0,0,0,.05)`，`margin-top: 16px` |
| 紧凑搜索框 `.db-lp__search--compact` | 高 32px，圆角用 `--db-input-radius`，无阴影 |
| 过滤片行 `.db-lp__chips` | `margin-top: 14px`，间距 8px，可换行 |
| 过滤片 `.db-chip` | 高 32px，胶囊圆角 999px，13px / 400 / line-height 18px，1px 边框 |
| 工具行控件 `.db-lp__ghost` | 高 32px，圆角 4px，无边框，13px / 400 / line-height 20px |
| 文字链按钮 `.db-lp__linkbtn` | 高 32px，13px / line-height 20px，强调色 |
| 主体两栏 `.db-lp__body` | 间距 24px，`margin-top: 16px` |
| 左侧筛选面板 `.db-lp__filters` | 宽 260px，分组间距 16px，右侧留白 8px |
| 筛选分组标题 `.db-lp__filtersection-title` | 高 24px，13px / 600 / line-height 20px |
| 内容区 `.db-lp__main` | 右侧留白 16px（实测表格滚动容器留白） |
| 分区标题 `.db-lp__sectiontitle` | 15px / 500 / line-height 24px；计数 13px / 400（Marketplace 页在 `pages-marketplace.css` 里覆盖为 18px / 600） |
| 分区容器 `.db-lp__section` | `margin-top: 24px`；标题行下方留白 8px |
| 表格行 `.db-lp__row` | 最小高 37px |
| 表头 `.db-lp__cell--header` | 13px / 700，padding 8px，sticky 置顶 |
| 单元格 `.db-lp__cell` | padding 6px 8px，底部 1px #ebebeb 分隔线，13px / line-height 18px |
| 行内操作列 `.db-lp__cell--actions` | 宽 56px |
| 次要文字 `.db-lp__meta` | 12px / line-height 16px |
| 行内图标按钮 `.db-lp__iconbtn` | 24 × 24，圆角 4px |
| 空态 `.db-lp__empty` | padding 64px 24px；标题 18px / 600 / line-height 24px；描述 13px / line-height 20px |
| 横幅 `.db-lp__banner` | `margin-top: 16px`，padding 12px 16px，圆角 4px，13px / line-height 20px |
| 卡片网格 `.db-lp__cards` | `repeat(auto-fill, minmax(248px, 1fr))`，间距 12px |
| 卡片 `.db-lp__card` | padding 12px，圆角 8px，1px 边框 |
| 分页 `.db-lp__pager` | 13px；按钮高 32px，padding 0 12px，圆角 4px |
| 窄屏 | `@media (max-width: 900px)`：内边距降到 16px，两栏改单列 |

---

## 4. 全局能力

### 4.1 侧栏展开 / 折叠 / 左缘浮层

来源：`src/layout/Shell.tsx` 的 `SideNav`。

- 顶栏开关按钮派发 `toggleSideNav` 事件 → `useAppStore.toggleSidebar()`，折叠状态持久化在 `localStorage` 的 `UnifiedSideNavMenuMode`。
- **左缘悬停浮层**：折叠态下鼠标进入窗口左缘 8px 内（`EDGE_THRESHOLD = 8`）并停留 150ms（`EDGE_DELAY`）即以浮层形式展开侧栏；浮层收起动画 350ms（`CLOSE_DELAY`）。鼠标悬停顶栏开关或打开 `New` 菜单也会触发浮层展开。
- 侧栏 DOM 状态标记在 `data-state`：`expanded` / `collapsed` / `flyout` / `flyoutClosing`。
- 分组折叠状态按分组名（`Analytics` 等）分别记忆。

### 4.2 全局搜索（Ctrl+P）

来源：`src/overlays/GlobalSearch.tsx` + `src/overlays/PaletteOverlay.tsx`。

- 快捷键：`Ctrl+P`（另有 `Ctrl+K` 别名，见 4.6）。
- 浮层 placeholder：`Search tables, queries, files and pages`；无结果文案：`No matches`。
- 搜索分组：`Recent`（最近 8 条）、`Tables`（catalog 表，最多 14 条）、`Queries`（全部已保存查询）、`Workspace files`（非文件夹）、`SQL warehouses`、`Pages`（除 `New` 外的全部导航项）。
- 选中行为：查询 → 在编辑器打开；表 → 跳 Catalog Explorer 并选中该表；文件 → 打开其所在文件夹；仓库 → 跳 SQL Warehouses；页面 → 跳对应路由。
- 最多显示 60 条结果；`↑` `↓` 移动、`Enter` 打开、`Esc` 关闭。

### 4.3 命令面板（Ctrl+Shift+P）

来源：`src/overlays/CommandPalette.tsx`。

- placeholder `Search actions`；无结果文案 `No matching actions`。
- 分组：
  - **Editor**：`Run query`（Ctrl+Enter）、`Cancel running query`、`New query`、`Save query`（Ctrl+S）、`Save query as…`、`Duplicate query`、`Close tab`（Ctrl+Alt+W）、`Close all tabs`、`Switch to recent tab`（Ctrl+E）、`Add split view` / `Close split view`（Ctrl+Alt+\）。
  - **Panels**：`Toggle Catalog panel`（Ctrl+Alt+C）、`Toggle Workspace panel`（Ctrl+Alt+E）、`Toggle Parameters panel`（Ctrl+Alt+R）、`Toggle Version history`、`Toggle Query details`、`Open Genie Code`（Ctrl+I）、`Show output` / `Hide output`、`Show/Hide top navigation bar`、`Toggle navigation`（Ctrl+Alt+S）。
  - **Go to**：全部导航项（标题为导航名，副标题为所属分组）。
  - **Warehouses**：`Use <仓库名> for this query`；状态为 `stopped` 时追加 `Start <仓库名>`；为 `running` 时追加 `Stop <仓库名>`。
  - **Queries**：全部已保存查询（关键词含描述与 SQL 前 120 字符）。
  - **Help**：`Keyboard shortcuts`、`Send feedback`。
- 运行中的标签页会把 `Cancel running query` 提到首位。

### 4.4 Toast

来源：`src/components/Toast.tsx`。

- 四种类型：`info` / `success` / `warning` / `error`，各有固定图标。
- 命令式 API：`toast.info(title, description?, opts?)` / `.success` / `.warning` / `.error`。
- 默认自动消失 5000ms；`duration: 0` 表示常驻；可带一个 `action` 按钮。

### 4.5 弹层与抽屉

| 组件 | 位置 | 说明 |
| --- | --- | --- |
| `Modal` | `src/components/Modal.tsx` | `role="dialog"` `aria-modal="true"`；点遮罩或 `Esc` 关闭；可设宽度、`footer`、`footerBetween`（左中右三段 footer） |
| `Drawer` | 同上 | 右侧抽屉，默认宽 480px，可设宽度、标题、footer；同样支持遮罩点击与 `Esc` |
| `Menu` / `Dropdown` | `src/components/Menu.tsx` | 菜单容器（`role="menu"` 或 `role="listbox"`）与下拉触发器；子项 `role="menuitem"` / `role="option"`；打开后下一帧自动聚焦菜单容器，方向键 / `Home` / `End` 在子项间移动 |
| `Popover` | `src/components/Overlay.tsx` | 锚定浮层（side / align / offset / matchWidth），用于 Data Ingestion 的 `Show suggestions` 列表等 |
| `Tooltip` | 同上 | 悬停提示 |
| `Portal` | 同上 | Portal 挂载 |
| 全局弹窗 | `src/overlays/Modals.tsx` | 按 `store.modal.type` 渲染：`save-as`（保存查询）、`schedule`（调度）、`share`（分享）、`rename-query`、`delete-query`、`query-details`、`keyboard-shortcuts`、`feedback` |

> 注：`ModalState` 里还有 `create-warehouse` / `edit-warehouse` / `new-folder` / `rename-file` / `move-file` / `delete-file` 六种类型，但它们由各自页面本地实现（SQL Warehouses、Workspace 页面），全局 `Modals` 组件不处理这六种类型。

### 4.6 键盘快捷键

来源：`src/lib/useGlobalHotkeys.ts`（`mod` 在 macOS 为 ⌘，其它平台为 Ctrl）与 `src/lib/useHotkeys.ts`。

| 快捷键 | 作用 | 生效范围 |
| --- | --- | --- |
| `Ctrl+P` | 打开全局搜索 | 全局（输入框内也生效） |
| `Ctrl+K` | 打开全局搜索（`Ctrl+P` 被宿主截走时的别名） | 全局（输入框内也生效） |
| `Ctrl+Shift+P` | 打开命令面板 | 全局（输入框内也生效） |
| `Ctrl+Alt+S` | 展开 / 折叠左侧导航 | 全局 |
| `Ctrl+Alt+C` | 切换 Catalog 面板 | 仅 SQL Editor |
| `Ctrl+Alt+E` | 切换 Workspace 面板 | 仅 SQL Editor |
| `Ctrl+Alt+R` | 切换 Parameters 面板 | 仅 SQL Editor |
| `Ctrl+Alt+W` | 关闭当前标签页 | 仅 SQL Editor |
| `Ctrl+Alt+\` | 添加 / 关闭分屏视图 | 仅 SQL Editor |
| `Ctrl+E` | 切回最近使用的标签页 | 仅 SQL Editor |
| `Ctrl+S` | 保存当前标签页 | 仅 SQL Editor（输入框内也生效） |
| `Ctrl+Enter` | 运行当前标签页 | 仅 SQL Editor（输入框内也生效） |
| `Ctrl+I` | 打开 Genie Code 面板 | 仅 SQL Editor |

快捷键弹窗（`Keyboard shortcuts`，从账号菜单或命令面板打开）分三组：

- **Query**：`Run query` → Ctrl+Enter；`Cancel running query` → Ctrl+Enter (while running)；`Save query` → Ctrl+S；`Generate SQL with Genie Code` → Ctrl+I；`Format query` → `Edit › Format query`
- **Panels**：`Catalog panel` → Ctrl+Alt+C；`Workspace panel` → Ctrl+Alt+E；`Parameters panel` → Ctrl+Alt+R；`Toggle navigation` → Ctrl+Alt+S；`Command palette` → Ctrl+Shift+P；`Global search` → Ctrl+P
- **Tabs and views**：`Close current tab` → Ctrl+Alt+W；`Switch to recent tab` → Ctrl+E；`Add split view` → Ctrl+Alt+\；`Find in editor` → Ctrl+F；`Toggle comment` → Ctrl+/

> `Ctrl+F`、`Ctrl+/`、`Ctrl+A`、`Ctrl+Z`、`Ctrl+Shift+Z` 由 Monaco 自身命令处理（`src/editor/MonacoEditor.tsx` 的 `ACTION_IDS`），不在全局热键表里。

---

## 5. SQL 编辑器

路由 `sql-editor`，页面组件 `src/editor/SqlEditorPage.tsx`。

### 5.1 整体布局

```
┌ 左栏图标 ┬ 左侧面板 ┬ 标签页 / 工具栏 / 编辑器 / 输出面板 ┬ 右侧面板 ┬ 右栏图标 ┐
```

- **左栏图标**（`role="toolbar"`，aria `Left panels`）：`Workspace`（Ctrl+Alt+E）、`Catalog`（Ctrl+Alt+C）、`Parameters`（Ctrl+Alt+R）。三者是互斥的左侧面板。
- **右侧面板**互斥三选一：`Version history` / `Query details` / `Genie Code`。
- **右栏图标**：`Hide/Show top navigation bar`、`Version history`、`Query details`、`Genie Code`、弹性占位、`Command palette`（Ctrl+Shift+P）。
- 中央区域自上而下：标签页 → 工具栏 → 编辑器（可分屏） → 输出面板。

### 5.2 多标签与分屏

来源：`src/editor/TabBar.tsx`、`src/store/appStore.ts`。

- 标签项显示文件图标（已保存查询为 `file-code`，未保存为 `file`）、标题、关闭按钮。
- **未保存标记**：SQL 与 `savedSql` 不一致时，关闭按钮变成一个圆点（`db-tabbar__dirty`），aria 变为 `Close <标题> (unsaved changes)`。
- **关闭**：点关闭按钮 / 中键点击（`onAuxClick` button===1）。
- **重命名**：双击标签，或聚焦后按 `Enter`，输入框内改名；`Enter` 提交、`Esc` 取消、失焦提交；改名会同步更新已保存查询的名称。
- **拖拽排序**：标签可拖动，落点显示 drop-before / drop-after 指示。
- **新建**：标签栏末尾的 `+` 按钮（`aria-label="New query"`）。
- **标签操作菜单**（chevron 按钮）：`Switch to recent tab`（Ctrl+E）、`Switch to left tab`、`Switch to right tab`、`Close all tabs`、`Close current tab`（Ctrl+Alt+W）、`Add split view`（Ctrl+Alt+\）/ `Add vertical split view`；已有分屏时只显示 `Close split view`。
- **分屏**：`splitTabId` + `splitDirection`（horizontal / vertical）双栏两个 Monaco 实例，点击任一栏更新 `focusedPane`；运行 / 保存会作用到聚焦的那一栏。

### 5.3 Monaco 编辑

来源：`src/editor/MonacoEditor.tsx`。

- 语言 `sql`，自定义主题 `uqp-light`（关键字 `#0e538b` 加粗、字符串 `#277c43`、数字 `#be501e`、注释 `#8a8a8a` 斜体、类型 `#694596`）。
- **补全**：`.` 触发 `registerCompletionItemProvider`，数据来自 `src/mock/engine/completion.ts`（keyword / function / catalog / schema / table / view / column / snippet 八类）。
- 每个标签一个 `ITextModel`，标签关闭时 `disposeEditorModel` 释放；视图状态（滚动/选区）按标签记忆。
- 对外句柄 `MonacoEditorHandle`：`getText` / `getSelectionText` / `getCursorOffset` / `setText` / `insertText` / `execute(action)`（`undo` `redo` `find` `comment` `selectAll`）。

### 5.4 工具栏

来源：`src/editor/EditorToolbar.tsx`。

| 控件 | 行为 |
| --- | --- |
| **Run 分裂按钮** | 主按钮文案随状态变化：运行中为 `Cancel`（danger），否则 `runAll` 为真时 `Run all`、为假时 `Run`；右侧带 LIMIT 徽标（默认 `1000`）。下拉菜单：`Run all statements`（勾选项）、`LIMIT <n>`（勾选项，带 info 图标）、子菜单 `Run and download all rows` → `CSV` / `JSON` / `TSV` |
| **命名空间选择器** | Combobox，placeholder `Select catalog`、搜索占位 `Search catalogs and schemas`，按 catalog 分组列出 schema |
| **⋮ More actions** | `Search actions`（Ctrl+Shift+P）；子菜单 **File**：`New query`、`Open recent tab`（Ctrl+E）、`Save`（Ctrl+S）、`Save as…`、`Duplicate query`、`Export as .sql`、`Close tab`（Ctrl+Alt+W）、`Close all tabs`；子菜单 **Edit**：`Undo`（Ctrl+Z）、`Redo`（Ctrl+Shift+Z）、`Find`（Ctrl+F）、`Format query`、`Toggle comment`（Ctrl+/）、`Select all`（Ctrl+A）；子菜单 **View**：`Catalog panel` / `Workspace panel` / `Parameters` / `Version history` / `Query details` / `Genie Code` / `Hide–Show output` / `Close–Add split view` / `Hide top navigation bar`；子菜单 **Help**：`Keyboard shortcuts`、`Documentation`、`Send feedback`；末尾 `Send feedback` |
| **Generate** | 打开右侧 Genie Code 面板 |
| **仓库选择按钮** | 显示仓库名与状态点；菜单头部显示状态与 `集群 active/max`；`Select warehouse` 分组（勾选当前仓库）、`Active resources` 子菜单、`More…` 子菜单（`Start warehouse` / `Stop warehouse` / `Manage SQL warehouses`）、`Customize your default warehouse…` |
| **Schedule** | 未保存的查询禁用；打开调度弹窗 |
| **Save** | 无改动时禁用 |
| **Comments** | 菜单内是评论列表（作者、相对时间、Resolve / Delete），底部输入框 + `Comment` 按钮；标题显示 `Comments` 或 `Comments (N open)` |
| **Share** | 打开分享弹窗 |

**响应式收敛**（`useElementWidth`）：工具栏宽度 ≤ 540px 时命名空间选择器 / `Generate` / `Schedule` / `Save` 收进 ⋮ 菜单；≤ 330px 时仓库选择与 `Share` 也收进 ⋮ 菜单，只留 Run 与 ⋮。

### 5.5 运行与结果

来源：`src/editor/OutputPanel.tsx`、`src/store/appStore.ts` 的 `runTab`。

- 运行阶段（`RunPhase`）：`idle` → `starting-warehouse` → `running` → `success` / `error` / `cancelled`。
- 输出面板各阶段文案：
  - 启动仓库：`Starting <仓库名>…` + `The query runs as soon as the warehouse is ready.`
  - 运行中：`Running…` + 当前 SQL 首行摘要
  - 空闲：`Run the query to see results` + `Run` 按钮
  - 已取消：`Query cancelled` + `No results were returned.`
  - 出错：`Statement N failed at line L, pos C` + 错误信息
  - 无结果：`No results`
- **多语句**：多个结果集时输出面板头部出现 `Result 1` `Result 2` … 标签（带行数），可切换。
- **结果视图**：`Segmented` 切换 `Table` / `Chart`。
- **表格**：`DataGrid`（可排序、行选中、空态 `The query returned no rows.`）。
- **页脚统计**：行数（截断时附 `· limited to <limit>`）、多语句时附 `· <总行数> across <语句数> statements`、耗时、`catalog.schema`。
- **页脚动作**：`Download`（CSV / JSON / TSV）、`Copy`（TSV 到剪贴板）、`Add to dashboard`（模拟 400ms 后提示 `Added to dashboard`）。
- 输出面板可折叠（chevron 按钮），面板上边缘有拖拽条（双击复位到 300px，最小 120px）。

### 5.6 图表

来源：`src/editor/ResultChart.tsx`。自绘 SVG，无图表库。

- 图表类型（`Segmented`）：`Bar`、`Line`、`Area`、`Pie`、`Scatter`。
- `X axis` 下拉：选择结果集里的任意列。
- `Y axis` 下拉：多选，且**只列出数值型列**（列类型匹配 `int|double|decimal|float|numeric`）；无数值列时菜单显示 `No numeric columns`。
- `Group by` 下拉：`No grouping` 或任意列。
- 提示文案：`Pick at least one numeric column for the Y axis.`
- 分类上限 40，超出时只画前 40 个（按首系列数值降序），并提示 `Showing the top 40 categories`；饼图把第 9 名之后合并为 `Other`。
- 配色取 `--db-viz-category-1` … `-10`；条形 / 面积 / 饼图以 0 为基线。

### 5.7 左侧面板

| 面板 | 内容 |
| --- | --- |
| **Workspace**（`src/editor/panels/WorkspacePanel.tsx`） | 工作区文件树，可打开查询 / 在编辑器中新建 |
| **Catalog**（`CatalogPanel.tsx`） | catalog → schema → 表 / 视图树，可把表插入编辑器 |
| **Parameters**（`ParametersPanel.tsx`） | 自动识别 SQL 中的 `:name` 与 `{{name}}` 参数；`Add parameter` 按钮自动命名 `paramN`；类型下拉 `String` / `Number` / `Date` / `Boolean`；已识别的参数名只读并带 `Used in the query` 标记，手工添加的参数可删除；空态：`No parameters` + `Use :name or {{name}} in the query and the parameter shows up here with a value.` |

### 5.8 右侧面板

| 面板 | 内容 |
| --- | --- |
| **Version history**（`VersionHistoryPanel.tsx`） | 版本倒序列表；最新版本带 `Current` 标签；每条有 `Copy SQL` 与 `Restore version`（当前版本禁用）；点条目展开 SQL（默认只显示前 5 行）；空态 `No versions yet` + `Save the query to create the first version. Every save adds an entry here.` + `Save` 按钮 |
| **Query details**（`QueryDetailsPanel.tsx`） | 可编辑 `Name` 与 `Description`（未保存的查询禁用描述）；`SQL warehouse` 下拉（含 `None`）；键值表：Owner / Catalog / Schema / Default limit / Created / Updated / Runs / Last run / Versions / Query ID；`Schedule` 区块（未调度显示 `Not scheduled.`，按钮 `Add schedule` / `Edit schedule`）；`Tags`；收藏按钮 `Add to favorites` / `Remove from favorites` |
| **Genie Code**（`GeniePanel.tsx`） | 右侧对话面板。引导语 `Ask for SQL` + `Describe what you want to query. Genie drafts SQL against the sample catalog — nothing leaves the browser.`；6 条建议：`Top customers by revenue`、`Orders by status and priority`、`Daily taxi trips`、`Franchise sales performance`、`Feature drift check`、`Event funnel by user`；命中规则时返回对应种子查询的 SQL，否则基于当前 catalog/schema 生成 `SELECT * FROM … LIMIT 100;` 起始语句；助手消息带 `Insert into editor` 与 `Run` 两个按钮；输入框 `Ask Genie to write a query`，`Enter` 发送 / `Shift+Enter` 换行；思考中显示 `Drafting SQL…` |

### 5.9 调度与分享

**调度弹窗**（`src/overlays/Modals.tsx` 的 `ScheduleModal`）：

- 未保存的查询：提示 `Save the query first` — `Schedules belong to a saved query. Save this query, then add a schedule.`，按钮 `Save query`。
- 已保存：`Frequency`（`Hourly` / `Daily` / `Weekly`）、`Time`（time 输入）、`Timezone`（UTC / America/Los_Angeles / America/New_York / Europe/London / Europe/Berlin / Asia/Shanghai / Asia/Singapore / Asia/Tokyo）、`Pause this schedule` 开关；显示 `Next run <相对时间>`。
- Footer：`Remove schedule`（danger，仅已有调度时出现）/ `Cancel` / `Save schedule`。

**分享弹窗**（`ShareModal`）：

- 未保存的查询：提示 `Save the query first` — `Sharing works on saved queries. Save this query to get a link and permissions.`
- 已保存：只读链接 `<origin>/editor/queries/<id>`；`Workspace access` 下拉（`Only people added below` / `Everyone in the workspace can view` / `Everyone in the workspace can run`）；`Add people`（邮箱输入 + 权限下拉 `Can view` / `Can run` / `Can edit` + `Add` 按钮）；人员列表（Owner 带 `Owner` 标签且权限固定 `Can edit`，其他人可改权限 / 删除）；Footer：`Copy link` / `Done`。

**保存查询弹窗**（`SaveAsModal`）：`Name`（必填，重名报 `A query with this name already exists.`）、`Description`（占位 `What does this query answer?`）、提示 `Saved to /Users/you@example.com/Queries`；Footer `Cancel` / `Save`。

### 5.10 关联页面

#### Queries（`src/pages/QueriesPage.tsx`）

- 标题 `Queries`，副标题 `Saved queries in this workspace`，右侧 `Create query`（打开新标签）。
- 工具行：`Search queries` 搜索框；四个 pill `All queries` / `My queries` / `Favorites` / `Scheduled`；`All owners` 下拉；排序下拉 `Last updated` / `Name` / `Runs`。
- 表格列：`Name`（左侧带收藏星标）、`Description`、`Owner`、`Updated`、`Runs`、`Last run`、`Tags`，行尾 ⋮ 菜单：`Open in SQL editor`、`Run now`、`Rename`、`Duplicate`、`Add/Remove from favorites`、`Delete`。
- 分页：每页 15 条。
- 运行结果弹窗 `Results · <查询名>`：多语句时显示 `Statement 1 / Statement 2 …` 页签；Footer 显示 `Duration <时长>` 与行数，`Open in SQL editor`、`Download CSV`；出错时显示错误文本 + `Copy error`。
- 另有重命名弹窗与删除确认弹窗。
- 空态：`No queries match your filters` + `Reset filters`。
- 种子数据：7 条已保存查询。

#### Query History（`src/pages/QueryHistoryPage.tsx`）

- 标题 `Query History`，副标题 `<n> runs recorded in this session`，右侧 `Refresh`、`Clear history`。
- 工具行：`Search name or SQL`；`Time range`（`Last hour` / `Last 24 hours` / `Last 7 days` / `Last 30 days` / `All`）；`Filter by user`（`All users` / `Me` / 具体用户）；`Filter by warehouse`；`Filter by status`（`All` / `Succeeded` / `Failed` / `Cancelled`）；`Filter by source`（`All` / `SQL editor` / `Scheduled` / `API`）。
- 表格列：`Name`（含单行 SQL 预览）、`Started`、`Duration`、`User`、`Warehouse`、`Status`、`Source`（带色标签），行尾 ⋮ 菜单：`View details`、`Open in SQL editor`、`Delete`；点行也打开详情。
- 详情弹窗 `Query · <名称>`：状态 / 开始时间 / 时长 / 用户 / 仓库 / catalog / 行数 / 语句数 / 来源；错误信息；`SQL` 区块带 `Copy` 与 `Download .sql`。
- 清空确认弹窗 `Clear query history`。
- 分页：每页 15 条。种子数据：8 条历史记录。

#### SQL Warehouses（`src/pages/WarehousesPage.tsx`）

- 标题 `SQL Warehouses`，副标题 `Compute used to run SQL queries`。
- 标签页：`Serverless` / `SQL warehouses` / `AI Search` / `Apps` / `Lakebase`；后三个是空态页（`No AI Search indexes` / `No apps` / `No Lakebase instances`）。
- 工具行：`Search warehouses`；pill `All` / `Running` / `Stopped`；`Create SQL warehouse`。
- 表格列：`Name`（状态点 + 描述 + `Default` 标签）、`Type`（Serverless / Pro / Classic）、`Size`、`Clusters`（active/max）、`Auto stop`、`Owner`、`Last started`；行尾 ⋮ 菜单：`Start` / `Stop`、`Open in SQL editor`、`Set as default`、`Edit`、`Delete`。
- 新建 / 编辑弹窗：Name（必填，重名报错）、Type（Segmented）、Size（`2X-Small` … `4X-Large` 共 8 档，每档带 DBU 与并发说明）、Auto stop（10/15/30/60/120 分钟）、Min/Max clusters（非 Serverless 校验 max ≥ min）、Description。
- 详情抽屉：状态、集群、auto stop、连接串（JDBC / ODBC，按仓库 id 派生）、标签。
- 种子数据：4 个 SQL 仓库。

---

## 6. 各页面说明

> 以下 17 页共用第 3.2 节的共享列表页骨架（Playground 例外，见 6.12）。**「未按原版核实项」**一栏严格对应 `.refs/<slug>.md` 里标注「未采集 / 工作区无数据 / 未核实」的部分：这些内容都是自行设计的 mock，**不代表与原版一致**。

### 6.1 Models（路由 id `models`，AI/ML 组）

| 项 | 内容 |
| --- | --- |
| 标题 | `Registered Models`，副标题 `Share and serve machine learning models.` + `Learn more` 链接 |
| 标签页 | `Unity Catalog`（默认）/ `Workspace Model Registry` |
| 搜索 | placeholder 随标签页切换：`Search Unity Catalog models...` / `Search Workspace Model Registry models...` |
| 过滤片 | `Show all filters`（仅图标）、`Domain`（菜单，多选）、`Owned by me`、`Favorited`、`Certified` |
| 筛选面板 | `Location`（输入框 `Select location`）、`Status`（`Certified` / `Deprecated` / `Favorited`）、`Domains`（输入框 `Search 1 Domains` + `General` 复选） |
| 分区标题 | `All Unity Catalog models` / `All Workspace Model Registry models` |
| 右侧控件 | `Send feedback`、排序菜单（`Modified` / `Name` / `Location` / `Owner`，默认 Modified 降序）、视图菜单（`List` / `Grid`） |
| 表格 | `Name`（固定列）+ 可选 `Location` / `Modified` / `Owner` / `Tags` / `Description` / `Aliases`；表头尾列 `Select columns`（勾选真的增删列） |
| 行内控件 | `Favorite`、`Preview`（**原版本页无行内 ⋮ 菜单，实现也没加**） |
| 详情 | 点击名称或 `Preview` 打开 Modal：描述 + 键值表（Location / Owner / Modified / Domain / Tags / Aliases / Status） |
| 空态 | `No models found`（描述随标签页变化） |
| mock 规模 | 25 行模型（`src/pages/models/store.ts` 的 `SEED_ROWS`）；域名只有 `General` 一个 |

**未按原版核实项**（`.refs/models.md` 的「未采集」段）：

- `Workspace Model Registry` 标签页内容（原版未切换）→ 本实现给出空态文案，**自行设计**。
- 模型详情页（原版未进入）→ 本实现用 Modal 预览，**自行设计**。
- `Select columns` 的可选列清单（原版未展开）→ 6 个可选项**自行设计**。
- 排序菜单与视图菜单的选项（原版未展开）→ 4 个排序项 + List/Grid **自行设计**。
- 前 12 行照抄采集到的示例行，其余行、第二个标签、描述、别名、认证 / 弃用标记均为**自行补齐**。

### 6.2 Data Ingestion（路由 id `data-ingestion`，Data Engineering 组）

| 项 | 内容 |
| --- | --- |
| 标题 | `Data Ingestion`，右上 `Send feedback` |
| 标签页 | `Add data`（默认）/ `Connections & Pipelines` |
| **Add data** | 引导文案 `Get started by connecting to a data source or uploading a local file.`；搜索框 placeholder `Search data sources`（`role="combobox"`）+ `Show suggestions` 按钮 → 建议列表（`role="listbox"`，最多 8 条，空时 `No suggestions`）；`Files` 分区两张卡：`Create or modify table`（Upload tabular data files to create a new table or replace an existing one）、`Upload files to a volume`（Store files of any format, such as PDFs, images and CSVs, in a Unity Catalog volume.）；`Databricks connectors` 分区连接器卡片网格 |
| 连接器徽标 | `Genie Code`（紫色 Tag）/ `Preview`（柠檬色 Tag），GA 连接器无徽标；卡片副标题统一为 `Databricks` |
| **Connections & Pipelines** | `Source` 多选过滤片（`aria-label` 为 `Source, multiselectable, N options selected`，选中数只进 aria，不另显示计数徽标）；`Filter connections` 输入框；表格列 `Connection` / `Source` / `Pipelines` / `Tables` / `Pipeline run status` / `Most recent sync` + `Actions` 列 |
| 行内动作 | `Run pipeline`（play，把该连接状态置为 `Running` + Toast `Pipeline started for <名称>`）、`View connection details`（eye） |
| 空态 | Add data：`No data sources found`；Connections：`No connections found` + `Connections you create to ingest data will appear here.` |
| mock 规模 | 125 张连接器卡（21 GA + 2 Genie Code + 102 Preview）、12 条连接 |

**未按原版核实项**（`.refs/data-ingestion.md`）：

- 原版 `Connections & Pipelines` 标签页**没有采集到任何行**（只有空态文案）→ 表格列（含 `Pipeline run status` 列）、行内动作、12 条连接数据**全部自行设计**。
- 原版连接器约 125 张，参考笔记只列了 GA 前 21 个 + 2 个 `Genie Code` + 一段 `Preview` 节选 → 实现补齐到 125 张，其中**多出的 Preview 连接器（约 44 个）自行设计**。
- `Show suggestions` 列表的行为（条数上限、选中即填入搜索框）**自行设计**。

### 6.3 Jobs & Pipelines（路由 id `jobs`，根组）

| 项 | 内容 |
| --- | --- |
| 标题 | `Jobs & Pipelines`；外壳留白收紧为左右 16px、头部 `padding-top: 16px`（`src/styles/pages-jobs.css` 的 `.db-lp.db-jobs-page`）；ZeroOps 促销横幅**独占一行、靠右**（`.db-jobs__promorow`，`margin-top: 32px`，`justify-content: flex-end`）：`ZeroOps` + `Run and monitor your jobs with ZeroOps.` + `Open ZeroOps` 按钮 + 关闭按钮（`aria-label="Dismiss"`） |
| 标签页 | `Jobs & pipelines`（默认）/ `Runs`，右侧 `Send feedback` |
| 创建区 | `Create new` 可折叠区块（默认展开），三张卡：`Ingestion pipeline`（Ingest data from apps, databases and files）、`ETL pipeline`（Build ETL pipelines using SQL and Python）、`Job`（Orchestrate notebooks, pipelines, queries and more） |
| 工具行 | `Filter by name or ID substring` 紧凑搜索框；单选组 `All` / `Jobs` / `Pipelines` / `Owned by me` / `Accessible by me` / `Favorites`；`Tags` 多选过滤片；`Run as` 多选过滤片（`data-testid="run-as-filters"`）；右侧 `Create` 下拉按钮（`aria-haspopup=menu`）：`Job` / `ETL pipeline` / `Ingestion pipeline` |
| 表格 | 默认列 `Name` / `Type` / `Tags` / `Run as` / `Trigger` / `Recent runs`；表头尾列 `Customize columns`（12 个可定制项：Name、Type、Tags、ID、Run as、Created by、Location、Tasks、Compute、Trigger、Trigger details、Recent runs；默认显示 6 个） |
| `Recent runs` | 状态点序列，aria 为 `Recent runs: Succeeded, Failed, …` |
| 详情 | 点击名称打开抽屉（520px）：类型 + 键值表（ID / Type / Tags / Run as / Created by / Location / Tasks / Compute / Trigger / Recent runs） |
| 空态 | `No jobs or pipelines found.` |
| mock 规模 | 16 个 Job / Pipeline |

**未按原版核实项**（`.refs/jobs.md`）：

- 原版工作区**没有任务数据**，行内操作菜单**未采集** → 本实现**不加行内 ⋮ 菜单**，只用名称链接打开抽屉，属**自行设计**。
- 16 条任务数据、`Create new` 折叠区交互、`Recent runs` 状态点样式均为**自行设计**。
- 促销横幅（ZeroOps）按参考允许做成可关闭横幅，文案照抄。

### 6.4 Runs（路由 id `runs`，Data Engineering 组）

Runs 与 Jobs 共用外壳（`src/pages/jobs/Shell.tsx`），路由独立、默认标签页为 `Runs`，标题仍是 `Jobs & Pipelines`；外壳留白同样收紧为左右 16px、头部 `padding-top: 16px`。

| 项 | 内容 |
| --- | --- |
| 工具行 | `Name` 多选过滤片（`aria` 为 `Name, multiselectable, N options selected`）；单选组 `All` / `Jobs` / `Pipelines`；`Run as` 多选过滤片（`data-testid="run-as-filter-label"`）；`Start:` 与 `End:` 两个 `datetime-local` 输入（aria `Start time from` / `Start time to`），各带 `Clear date` 按钮；`Run status` 单选过滤片（未选时 aria `Run status, no option selected`）；`Error code` 单选过滤片；`Run ID` 文本输入；右侧 `Create` 下拉（同 Jobs 的三个入口） |
| 直方图 | 工具行与表格之间的堆叠柱状图（`src/pages/runs/RunHistogram.tsx`），x 轴为日期刻度，y 轴 0..N，图例 `Failed` / `Skipped` / `Succeeded` |
| 表格 | 默认可见 9 列：`Start time` / `Name` / `Type` / `Run as` / `Launched` / `Duration` / `Status` / `Error code` / `Run parameters`；`Status` 与 `Error code` 是**固定列**（始终显示、不进 `Customize columns`）；`Customize columns` 可定制 9 项：`Start time` / `End time` / `Run ID` / `Name` / `Type` / `Run as` / `Launched` / `Duration` / `Run parameters`，其中 `End time` 与 `Run ID` **默认隐藏** |
| 详情 | 点击名称打开抽屉（520px）：Run ID / Start time / End time / Duration / Status / Error code / Launched / Run as / Run parameters |
| 空态 | `No runs found.` |
| mock 规模 | 20 条运行记录 |

**未按原版核实项**（`.refs/runs.md`）：

- 原版工作区**无运行数据**，行内操作菜单**未采集** → 本实现**不加行内 ⋮ 菜单**，属**自行设计**。
- 20 条运行数据、直方图的分桶粒度与配色、`Clear date` 的清空行为均为**自行设计**。

### 6.5 Compute（路由 id `compute`，根组）

| 项 | 内容 |
| --- | --- |
| 标题 | `Compute - Serverless`，副标题 `Manage serverless compute usage across your workspace.` + `Learn more` |
| 标签页 | `Serverless`（默认）/ `SQL warehouses` / `AI Search` / `Apps` / `Lakebase`（带 `Preview` 徽标） |
| 主按钮 | 随标签页变化：`Create serverless compute` / `Create SQL warehouse` / `Create AI Search index` / `Create app` / `Create database` |
| Serverless 表格 | 列 `Name` / `Type` / `Creator`；行尾 `Actions` 菜单（`aria-haspopup=menu`）：`Edit permissions` / `Copy compute ID` / `Delete` |
| 分页 | `Previous` / `Next` + 页大小下拉（`Select page size`，选项 10 / 20 / 50 / 100，默认 `20 / page`） |
| SQL warehouses 标签页 | 表格列 `Name` / `Size` / `Cluster Type` / `State` / `Creator` + 同样的分页 |
| AI Search / Apps / Lakebase | 卡片网格（`Name` / 描述 / `创建者 · 日期`），无数据时给空态（`No AI Search indexes` / `No apps yet` / `No Lakebase databases`）并带创建按钮 |
| 创建弹窗 | Name + Type（Serverless 标签页：`Interactive` / `Automated`）/ Cluster Type + Size（`2X Small` … `16X Large`）/ Description |
| 删除确认 | `Delete serverless compute` |
| 详情抽屉 | Serverless：Type / Creator / Compute ID / Policy / Created / Description；Warehouse：Size / Cluster Type / State / Creator / Auto stop / Created |
| 空态 | `No serverless compute found` / `No SQL warehouses found` / `No matching resources` |
| mock 规模 | 24 个 Serverless 计算、12 个 SQL 仓库、AI Search / Apps / Lakebase 各 0 条（可现场创建） |

**未按原版核实项**（`.refs/compute.md`）：

- 参考**只采集到 `Serverless` 标签页** → `SQL warehouses` / `AI Search` / `Apps` / `Lakebase` 四个标签页的字段、卡片形态、空态文案、创建表单**全部自行设计**。
- 行内 `Actions` 菜单的三项按采集实现，但**删除的真实语义**（原版行为）未采集。
- 分页的页大小选项（10 / 20 / 50 / 100）**自行设计**（参考只记了 `20 / page`）。

### 6.6 Discover（路由 id `discover`，根组）

| 项 | 内容 |
| --- | --- |
| 标题 | `Discover` |
| 右上动作 | `Send feedback`；kebab `More actions`（`data-testid="discover-kebab-trigger"`）→ `Export search results` / `Save this search` / `View search history`；`Edit` 菜单 → `Edit search` / `Manage filters`；`Import` 按钮；`Add` 菜单 → `Add table` / `Add notebook` / `Add dashboard` |
| 搜索区 | 输入框 placeholder `Search across assets...` + `Clear search` + `Search` 按钮（空输入禁用）；`Scope` 下拉（`Current workspace` / `All workspaces`） |
| 过滤片 | `Show all filters`（`data-testid="filter-panel-toggle-button"`）、`Notebooks`、`Tables`、`Jobs`、`Dashboards`、`More types`（下拉：All types / Alerts / Apps / Connections）、`Domain`（下拉）、`Pages`、`Owned by me`、`Certified` |
| 横幅 | 可关闭（`aria-label="Dismiss banner"`）：`Supercharge discovery with Domains` + 说明 + `Create domains` / `View recommended domains` / `Learn more` / `More create options`（`Create domain from assets` / `Import domain definition`）；右侧域卡片轮播（`Sales` 48 assets、`Marketing` 25、`Finance` 17、`Human Resources` 34），带 `Scroll left` / `Scroll right` |
| 筛选面板 | `Type`（Tables / Notebooks / Jobs / Alerts / Apps / Connections / Dashboards + `Show all`）、`Location`（`Select location`）、`Status`（`Certified` / `Deprecated`）、`Domains`（`Search 7 Domains`，按实际域数量动态生成 + 复选） |
| 分区 1 | `Browse by domain` + 副标题 `Explore data and insights organized by business area.` + `View all`（`data-testid="view-all-domains-section-heading"`）；卡片显示 `X subdomains`、描述、`X assets`，点卡片即按该域过滤 |
| 分区 2 | `Domains suggested by Genie` + 副标题 `AI-discovered domains, grouping related data and assets by business area or use case` + `Learn more` + `View all`（`data-testid="view-all-discovered-domains-section"`）；卡片：名称、描述、`0 assets`、`Create` 按钮（已创建后显示 `Created` 并禁用）、kebab `Actions for <域> domain recommendation` → `Create domain` / `Copy domain name` / `Dismiss recommendation` |
| 分区 3 | `Suggested assets` + `View all`（`data-testid="view-all-discover.suggested-assets-section"`）；卡片显示类型图标、名称、`Certified` / `Deprecated` 标签、描述、`类型 · 位置`、`负责人 · 相对时间`；点卡片打开详情抽屉（Type / Location / Owner / Domain / Status / Last modified） |
| 空态 | `No assets found` + `No asset matches the current search and filters.` |
| mock 规模 | 22 条资产、4 张横幅域卡、7 个工作区域（`General` + 4 + `Operations` + `Legal and Compliance`）、8 个 Genie 推荐域 |

**未按原版核实项**（`.refs/discover.md`）：

- 原版**没有表格**，以卡片列表为主；**资产列表本身、各域的描述文案与资产数、Genie 推荐域的描述**全部**自行设计**（只有横幅域的资产数与推荐域名单来自采集）。
- `Suggested assets` 的资产卡片结构与详情抽屉**自行设计**。
- 原版无数据，**行内菜单未采集**；本实现里唯一的行内菜单是 Genie 推荐域卡片的 kebab，属**自行设计**。

### 6.7 Marketplace（路由 id `marketplace`，根组）

| 项 | 内容 |
| --- | --- |
| 标题 | `Databricks Marketplace` |
| 右上动作 | `Send feedback`；`Learn` 菜单（`What is the Databricks Marketplace?` / `Browse the product catalog` / `Provider documentation` / `Read the announcement`）；`My requests`；`Provider console` |
| Hero | H1 `Production apps. Deployed to your data.`；说明 `Install apps from 20+ launch partners and run them natively in your governed Databricks workspace, with any data movement under your control.`；按钮 `Explore apps` / `Read the announcement`；页脚 `20+ launch partners, ready on day one.` + `From global brands to specialist providers, across advertising, healthcare, finance, dev tools, and more.` |
| 搜索 | placeholder `Search for products`，aria `Search bar` |
| 过滤片 | `Show all filters`（`data-testid="filter-panel-toggle-button"`）、`Product`（多选过滤片，弹出层 `role="listbox"` + `aria-multiselectable`，aria `Product filter`：App / Agent skill / Dataset / AI function）、`Category`（多选过滤片，同样是 listbox + `aria-multiselectable`，aria `Category filter`：Financial / Media / Health and life sciences / Retail / Transportation and logistics / Advertising / Developer tools）、`Free` |
| 筛选面板 | `Product type`（带计数）、`Category`（带计数）、`Provider` |
| 分区（13 个，每个都有 `View all`） | `Featured providers`（`view-all-featured-providers`，按钮文案 `View all providers`；默认只显示 Cotality / FactSet / IQVIA / Stripe / The Trade Desk）、`Staff picks`、`Apps`、`Agent skills`、`Popular`、`Free and instantly available`、`New or recently updated`、`Financial`、`Media`、`Health and life sciences`、`Retail`、`Transportation and logistics`、`From Databricks` |
| 产品卡片 | 供应方名 + 可选 `Free` 标签 + 产品名 + 描述 + `类型 · 分类` |
| 供应方卡片 | 两字母缩写标识 + 名称 + 描述 |
| 详情 | 产品弹窗：Provider / Product / Category / Pricing / Last updated / Description，付费产品有 `Request access` 按钮；供应方弹窗：描述、分类、产品数与该供应方的产品列表（点产品跳到产品弹窗） |
| `My requests` | 弹窗列出已申请产品（种子预置 2 条），空时 `No requests` |
| 空态 | `No products found` |
| mock 规模 | 50 个产品、20 个供应方、2 条预置申请 |

**未按原版核实项**（`.refs/marketplace.md`）：

- **产品详情页与行内菜单未采集** → 本实现用 Modal 展示产品字段并提供 `Request access`，属**自行设计**。
- 除采集样本外的 50 个产品、20 个供应方、分类归属与描述文案**自行设计**。
- 分区标题的**字号**：已与原版一致（18px / 600，样式覆盖见 `src/styles/pages-marketplace.css` 的 `.db-marketplace .db-lp__sectiontitle`，作用在页面根节点 `ListPage className="db-marketplace"` 上）。

### 6.8 Dashboards（路由 id `dashboards`，Analytics 组）

| 项 | 内容 |
| --- | --- |
| 标题 | `Dashboards` |
| 头部动作 | 链接 `View samples gallery`；分裂按钮 `Create dashboard`（右侧 caret，aria `Open dropdown`）→ 菜单 `Create dashboard` / `Import dashboard from file` / `Import from Tableau` / `Import from Power BI` |
| 搜索 | placeholder `Search dashboards...` + `Clear search` |
| 过滤片 | `Show all filters`（`data-testid="filter-panel-toggle-button"`）、`Domain`（多选过滤片，弹出层 `role="listbox"` + `aria-multiselectable`，aria `Domain filter`）、`Owned by me`、`Modified this week`、`Favorited`、`Certified`、`Popular` |
| 筛选面板 | `Location`（`Select location`）、`Status`（`Certified` / `Deprecated` / `Favorited` / `Shared with me`）、`Popular`（复选）、`Last Modified`（单选 `Within 24 hours` / `Within 7 days` / `Within 30 days`）、`Domains`（`Search 1 Domains` + `General`） |
| 内容 | 仪表板卡片网格（图标 + 名称 + 描述 + `Certified` / `Deprecated` 标签 + 位置 / 负责人 / 相对时间），点卡片打开详情弹窗 |
| 详情 | 描述、Location、Owner、Last modified、Domain、Tags、Status、Views |
| 创建 | `Create dashboard` 弹窗（输入名称 → 插到列表最前） |
| 空态 | `No results matched your search` + `Try using a different keyword or adjusting your filters` |
| mock 规模 | 18 个仪表板 |

**未按原版核实项**（`.refs/dashboards.md`）：

- 原版工作区**没有仪表板数据**，卡片结构与行内菜单**未采集** → 卡片网格、详情弹窗内容、`Create dashboard` 弹窗**全部自行设计**。
- 18 条仪表板数据**自行设计**（域仍只有原版采集到的 `General` 一个）。

### 6.9 Genie Agents（路由 id `genie-agents`，Analytics 组）

| 项 | 内容 |
| --- | --- |
| 标题 | `Genie Agents`，右上主按钮 `New` |
| 横幅 | 可关闭（`aria-label="Dismiss Genie One banner"`）：`Take your agents further in Genie One` + `Genie One is the AI coworker for business teams. Start a conversation across all your agents, dashboards, documents, and more.` + 按钮 `Explore Genie One` |
| 搜索 | placeholder `Search Genie Agents...` + `Clear search` |
| 过滤片 | `Show all filters`（`data-testid="filter-panel-toggle-button"`）、`Domain`（过滤片，弹出层 `role="listbox"`、子项 `role="option"`，aria `Domain filter`；实现为多选但**没有** `aria-multiselectable`——原版 aria 只记了 `Domain filter`，是否多选未采集）、`Owned by me`、`Modified this week`、`Favorited`、`Certified`、`Popular` |
| 筛选面板 | `Location`（`Select location`）、`Status`（`Certified` / `Deprecated` / `Favorited` / `Shared with me`）、`Popular`、`Last Modified`（`Within 24 hours` / `Within 7 days` / `Within 30 days`）、`Domains`（`Search 5 Domains`，按实际域数量动态生成 + 复选） |
| 分区 | `Suggested`（默认取过滤后前 5 条）与 `All Agents` |
| 右侧控件 | `Send feedback`、排序菜单（`Relevance` / `Name` / `Modified` / `Owner`，默认 Relevance 降序；Relevance 权重 = 推荐 +3 / 热门 +2 / 认证 +1 + 被提问次数/100）、视图菜单（`List` / `Grid`）、`Select columns` |
| 表格 | `Name`（固定列）+ 可选 `Description` / `Modified` / `Owner` / `Tags`；行内控件 `Favorite` 与 `Preview`（**原版本页无行内 ⋮ 菜单，实现也没加**） |
| 详情 | Modal：描述 + 键值表（Location / Owner / Modified / Domain / Tags / Questions） |
| 空态 | `No results matched your search` + `Try using a different keyword or adjusting your filters` |
| mock 规模 | 25 个 Agent；域名 5 个（Sales / Finance / Marketing / Operations / General） |

**未按原版核实项**（`.refs/genie.md`）：

- 原版该工作区采集到的是 **0 个域**（搜索框写死 `Search 0 Domains`），本实现**自造了 5 个域**（Sales / Finance / Marketing / Operations / General）供 `Domain` 过滤使用——这部分**自行设计**；搜索框文案已改为按实际域数量动态生成（`Search 5 Domains`），不再写死 `Search 0 Domains`。
- `Suggested` 分区展示几条（原版只记了分区标题位置，未记条数）**自行设计**（取前 5 条）。

### 6.10 Alerts（路由 id `alerts`，Analytics 组）

| 项 | 内容 |
| --- | --- |
| 标题 | `Alerts`，头部动作 `Create alert`（链接样式主按钮） |
| 标签页 | `Alerts`（默认）/ `Legacy alerts` |
| 搜索 | placeholder `Search alerts...` + `Clear search` |
| 过滤片 | `Show all filters`（`data-testid="filter-panel-toggle-button"`）、`Owned by me`、`Modified this week`、`Favorited`、`Status`（菜单，未选时 aria `Status, no option selected`） |
| 筛选面板 | `Location`（`Select location`）、`Status`（`Favorited` / `Shared with me`）、`Last Modified`（`Within 24 hours` / `Within 7 days` / `Within 30 days`） |
| 表格 | `Name` / `Query` / `Condition` / `Status`（Tag：Active / Paused / Triggered）/ `Owner` / `Last triggered`；行内控件 `Favorite`；点行打开详情弹窗（Status / Owner / Schedule / Location / Last triggered / Modified / Query） |
| 空态 | `No results matched your search` + `Try using a different keyword or adjusting your filters` |
| mock 规模 | 22 条告警（16 条新告警 + 6 条 Legacy，两个标签页按 `legacy` 标记分流） |

**未按原版核实项**（`.refs/alerts.md`）：

- 原版工作区**没有告警数据**，列表 / 卡片结构与行内菜单**未采集** → 表格列（`Name` / `Query` / `Condition` / `Status` / `Owner` / `Last triggered`）、`Favorite` 行内控件、详情弹窗内容**全部自行设计**。
- 22 条告警数据**自行设计**。

### 6.11 Visual Data Prep（路由 id `visual-data-prep`，Analytics 组）

| 项 | 内容 |
| --- | --- |
| 标题 | `Visual data prep` |
| 头部动作 | 分裂按钮 `New`（右侧 caret，aria `Open dropdown`）→ 菜单 `New visual data prep` / `Import file` |
| 横幅 | 可关闭（`aria-label="Dismiss No-code data prep banner"`）：H2 `No-code data prep` + `Lakeflow Designer is a visual no-code, AI native experience for data preparation and analytics. Explore data through a drag-and-drop canvas and natural language.` + 按钮 `Get started with Designer` / `Watch demo` |
| 搜索 | placeholder `Search visual data prep files...` + `Clear search` |
| 过滤片 | `Show all filters`（`data-testid="filter-panel-toggle-button"`）、`Owned by me`、`Modified this week`、`Favorited` |
| 筛选面板 | `Location`（`Select location`）、`Status`（`Certified` / `Deprecated` / `Favorited` / `Shared with me`）、`Last Modified`（`Within 24 hours` / `Within 7 days` / `Within 30 days`）、`Domains`（`Search 1 Domains` + `General`） |
| 表格 | `Name` / `Type`（Tag：`Designer file` / `Imported file` / `Recipe`）/ `Source` / `Modified` / `Owner`；行内控件 `Favorite`；点行打开详情弹窗（Type / Source / Owner / Location / Domain / Modified / Status） |
| 空态 | `No results matched your search` + `Try using a different keyword or adjusting your filters` |
| mock 规模 | 15 个 Designer 文件 |

**未按原版核实项**（`.refs/visual-data-prep.md`）：

- 原版工作区**没有文件**，列表结构与行内菜单**未采集** → 表格列、`Favorite` 行内控件、详情弹窗**全部自行设计**。
- 15 条文件数据**自行设计**。

### 6.12 Playground（路由 id `playground`，AI/ML 组）

三栏工作台（`src/pages/playground/index.tsx`），不是标准列表页。

| 区域 | 内容 |
| --- | --- |
| 标题栏 | H1 `Playground` + 右侧链接 `Provide feedback`（带外链图标） |
| 工具行 | 左侧齿轮按钮 `Configure endpoint`（`aria-haspopup=dialog`）；模型下拉（`data-testid="genai.playground.model-menu-v2-trigger"`，默认 `GPT OSS 120B`，共 6 个模型：`GPT OSS 120B` / `DBRX Instruct` / `Llama 3.3 70B Instruct` / `Claude Sonnet 4.5` / `Gemini 2.5 Pro` / `Qwen3 235B`）；`Tools` 按钮（打开工具弹窗）；带边框的 `Get code` 下拉（按语言生成代码片段，打开弹窗）；右侧三个图标按钮 `Clear History`（无历史时禁用）/ `Remove this endpoint`（只剩一个端点时禁用）/ `Add endpoint` |
| 主体 | 无历史时两张卡：**Prototype an Agent**（`Add a pre-built tool from the catalog system.ai` + `Choose` 菜单列出工具目录 + 示例条 `"Calculate the 15th Fibonacci number"` + 芯片 `system.ai.python_exec` + `Try`；第二行 `Add your own tool` + `Add` 菜单 `Function` / `External endpoint` / `MCP server` + `Create tool` 按钮）与 **Start with an example**（`Function calling` / `Summarization` / `Document Q&A`，各带 `Try`）。有历史后换成会话记录（角色 `You` / 模型名，流式输出） |
| 底部 | `Add system prompt`（展开为 textarea + 关闭按钮）；输入框 placeholder `Start typing ...`（aria `Prompt Input`），`Enter` 发送 / `Shift+Enter` 换行；发送按钮 aria `Send`（空输入禁用）；页脚 `Models called in Playground may be subject to license requirements and/or use policies. Learn more` |
| 弹窗 | `Configure endpoint`（端点配置）、`Tools`（工具目录勾选）、`Add endpoint`（名称 + 模型）、`Create tool`（名称 + 描述）、`Get code`（按语言生成代码片段，可复制） |
| mock 规模 | 6 个模型、5 个内置工具（`system.ai.python_exec` / `system.ai.web_search` / `system.ai.sql_query` / `system.ai.vector_search` / `get_distance_between_locations`）、1 个初始端点、3 个示例 |

**未按原版核实项**（`.refs/playground.md`）：

- 参考笔记**没有明确标注「未采集」段**，但助手回复内容是本地 mock 规则生成的流式文本（`buildAssistantReply`），**不是真实模型输出**——这一点属于自行设计。
- 参考只给了 2 个工具示例，实现补齐到 5 个内置工具；`Get code` 生成的语言与代码片段属**自行设计**。

### 6.13 Agents（路由 id `agents`，AI/ML 组）

| 项 | 内容 |
| --- | --- |
| 标题 | H1 `Agents` + `Beta` 徽标；副标题 `Agent Bricks allows you to develop custom agents on Databricks infrastructure.` + `Learn more` |
| 头部动作 | `Agents (Legacy)` 切换按钮（切换到旧版列结构并隐藏引导区）；`New agent` 下拉 → `Build an agent`（Create it with the CLI and run it on Agent Bricks.）/ `Document Intelligence agent`（Extract, parse, or classify documents with a pre-built pipeline.） |
| 引导区 | 可折叠（aria `Collapse setup guide` / `Expand setup guide`，默认展开）：H3 `Get started with agents` + `Ship agents as code with a single CLI. Run locally with hot-reload and automatic tracing. Deploy governed, monitored agents in one command.`；标签页 `AI Assistant` / `CLI`；`Copy prompt` 按钮；AI Assistant 页显示 3 条提示词步骤 + `Show more`；CLI 页显示命令块 |
| 工具行 | `Type` 下拉（`All types` / `Build an agent` / `Document Intelligence agent`，aria `Type: <当前值>`）；`Created by me` 过滤片；`Status` 下拉（`All statuses` / `Running` / `Stopped` / `Failed` / `Draft`）；`Search by name` 紧凑搜索框（aria `Search agents`） |
| 表格 | 新版列 `Name` / `Type` / `Status` / `Created by` / `Created`；Legacy 版列 `Name` / `Created by` / `Created`；点行打开详情弹窗（Type / Status / Created by / Created / Last modified / Tools），footer 含 `Delete agent` |
| 空态 | `No agents yet.` + `Create an agent to get started.` |
| mock 规模 | 10 个 Agent |

**未按原版核实项**（`.refs/agents.md`）：

- 原版工作区**没有 agent 数据**，**表格列与行内菜单未采集** → 新版列、Legacy 列、详情弹窗（含 `Delete agent`）**全部自行设计**。
- 10 条 agent 数据**自行设计**。
- 参考里 `Document Intelligence agent` 的描述被截断为「Extract, parse, or classify documents with …」，本实现补成「… with a pre-built pipeline.」，属**自行设计**。
- `CLI` 标签页的命令清单（`agentbricks login` / `init` / `dev` / `tools add` / `deploy`）原版未采集，**自行设计**。

### 6.14 AI Gateway（路由 id `ai-gateway`，AI/ML 组）

| 项 | 内容 |
| --- | --- |
| 标题 | H2 `Unity Gateway`，`Send feedback` 文字链渲染在 H2 内；副标题 `Govern and access your AI.` + `Learn more` 链接 |
| 头部动作 | `What's new` 按钮（打开弹窗）；`Govern` 下拉（`aria-label="Govern"`）：`Governance policies` / `Audit logs` / `Manage providers` / `Usage and rate limits` |
| 标签页 | 7 个按钮式标签页（共享 `LpTabs`，`role="tablist"`）：`Models`（默认）/ `Providers` / `MCPs` / `Skills` / `Coding & Work Agents` / `Agent registry` / `Labs` |
| 工具行 | 左侧 `Show all filters` 图标按钮（`data-testid="filter-panel-toggle-button"`，`aria-pressed`）；`Labs` 多选过滤片（`aria-label="Labs filter"`，弹出层 `role="listbox"` + `aria-multiselectable`，4 项：General / Preview / Workspace / Sandbox）；`Capabilities` 多选过滤片（`aria-label="Capabilities filter"`，6 项：Chat completion / Code completion / Embeddings / Reranking / Vision / Image generation）；`Owned by me` 过滤片；`Add custom model` 主按钮（`plus` 图标）；紧凑搜索框（placeholder / aria 随标签页切换：`Search models` / `Search providers` / `Search MCPs` / `Search skills` / `Search agents` / `Search registered agents` / `Search labs`）；右侧 `Select columns` 图标按钮（`aria-label="Select columns"`，`aria-haspopup="menu"`） |
| 筛选面板 | `Provider`（复选列表，来自模型数据去重）/ `Capabilities`（复选列表）/ `Location`（输入框 `Select location`）/ `Last Modified`（单选：`Any time` / `Within 30 days` / `Within 6 months` / `Within 1 year`） |
| 表格（`Models` 标签页） | 固定列 `Model`；可定制 5 列 `Capabilities` / `Total tokens (7d)` / `Provider` / `Last modified` / `Location`（默认全部可见，勾选真的增删列）；行内控件只有 `Copy` 图标按钮（**原版没有行内 ⋮ 菜单，实现也没加**）；表头可点排序 |
| 表格（其余 6 个标签页） | 固定列 `Name`；可定制 5 列 `Description` / `Status` / 计数列 / `Owner` / `Last modified`（默认全部可见）；计数列表头随标签页变化：Providers → `Models`、MCPs → `Tools`、Skills → `Prompts`、Coding & Work Agents → `Tasks`、Agent registry → `Versions`、Labs → `Models` |
| 二级入口 | `Select columns` 菜单（5 项，`closeOnSelect={false}`）；`Add custom model` 弹窗（`Name` / `Provider` / `Description`，footer `Cancel` / `Add model`）；`What's new` 弹窗（`Preview` 标签 + 两段说明）；模型详情弹窗（`Provider` / `Capabilities` / `Total tokens (7d)` / `Last modified` / `Location` / `Owner` / `Lab` / `Origin`）；条目详情弹窗（`Status` / 计数列 / `Owner` / `Last modified` / `Tags`） |
| 空态 | 按标签页：`No models found` / `No providers found` / `No MCP servers found` / `No skills found` / `No agents found` / `No registered agents found` / `No labs found`；说明统一为 `No <单数> matches the current search or filters.`；`Models` 标签页额外给 `Add custom model` 按钮 |
| mock 规模 | 12 个模型（`src/pages/ai-gateway/store.ts` 的 `MODEL_SEED`，模型名 / 供应方 / 最后修改 / 位置照抄 `.refs/ai-gateway.md`）、8 个 Providers、6 个 MCPs、5 个 Skills、4 个 Coding & Work Agents、4 个 Agent registry、4 个 Labs；`Add custom model` 新增的模型插到最前 |

**未按原版核实项**（`.refs/ai-gateway.md`）：

- 参考笔记**没有独立的「未采集」段**，只采集了 `Models` 标签页（标题、头部动作、7 个标签页名、工具行控件与 12 行表格数据）。`Providers` / `MCPs` / `Skills` / `Coding & Work Agents` / `Agent registry` / `Labs` 六个标签页的列结构、计数列名、状态取值与空态文案**无法从参考核实**，均属**自行设计**。
- `Govern` 菜单的 4 个菜单项、`What's new` 弹窗文案、`Add custom model` 弹窗、模型 / 条目详情弹窗、筛选面板的 4 个分区**参考未采集**，属**自行设计**。
- `Labs` / `Capabilities` 两个过滤片的选项清单、筛选面板里的供应方与能力清单**参考未采集**，属**自行设计**。
- 参考写明原版 `Capabilities` 与 `Total tokens (7d)` 两列在该工作区是空的；实现补了 mock 值，好让排序与列选择能真的生效——这部分**自行设计**。
- 行内只保留参考采集到的 `Copy` 图标按钮（参考未采集到行内 ⋮ 菜单，实现也没有加）。

### 6.15 Experiments（路由 id `experiments`，AI/ML 组）

| 项 | 内容 |
| --- | --- |
| 标题 | H2 `Experiments`；头部动作 `Send feedback` 文字链（在标题行右侧，不在 H2 内） |
| 横幅 | 可关闭（`aria-label="Dismiss MLflow introduction"`）：H3 `Build better agents with MLflow` + `Use MLflow Tracing and Evaluation to understand, improve, and monitor your agents.` + 按钮 `Explore MLflow` |
| 标签页 | `All`（默认）/ `Agents` / `Machine learning` / `Forecasting`（带 `Preview` 徽标） |
| 工具行 | 排序菜单 `Recent`（`aria-label="Sort experiments"`，选项 `Recent` / `Name` / `Last modified` / `Created by`）；单选组 `Owned by me` / `All`（`role="radiogroup"`，`aria-label="Experiment owner"`）；`Filters` 过滤片（`aria-label="Filters"`，`aria-haspopup="dialog"`）；`Select columns` 图标按钮（`aria-label="Select columns"`，`aria-haspopup="menu"`）；紧凑搜索框（placeholder / aria `Filter experiments`）；右侧分裂按钮：主按钮 `Create experiment`（`aria-label="Create experiment"`）+ caret 按钮（`aria-label="More create options"`） |
| 筛选弹层 | `role="dialog"`、`aria-label="Experiment filters"`；`Created by`（输入框，占位 `Filter by creator`）/ `Last modified`（单选 `Any time` / `Within 7 days` / `Within 30 days`）/ `Tags`（复选，16 个标签）；底部 `Clear filters` / `Apply` |
| 创建菜单 | `Create experiment` 的 caret 菜单：`Blank experiment` / `Machine learning experiment` / `Forecasting experiment` |
| 表格 | 首列是复选框列（表头 `Select all`，行内 `Select <名称>`）；固定列 `Name`；可定制 4 列 `Type` / `Description` / `Created by` / `Last modified`（默认全部可见）；行内控件 `Favorite` + ⋮ 菜单（`aria-label="More actions for <名称>"`）：`Open in MLflow` / `Copy experiment name` / `Add to favorites`（已收藏时为 `Remove from favorites`）/ `Delete experiment` |
| 分区标题 | `All experiments` / `Agent experiments` / `Machine learning experiments` / `Forecasting experiments` + 行数；右侧 `N selected` + `Clear selection` + `Send feedback` |
| 详情 | 点击名称打开抽屉（480px）：描述 + 键值表（`Type` / `Created by` / `Created` / `Last modified` / `Tags`） |
| 弹窗 | 创建弹窗（`Name` / `Type` 单选 `Agents` · `Machine learning` · `Forecasting` / `Description`，footer `Cancel` / `Create`）；删除确认弹窗 `Delete experiment` + `Delete <名称>? Runs and traces of this experiment are removed as well.` |
| 空态 | 无数据：标题 `No experiments yet`，说明 `There are no experiments created yet.` + 链接 `Learn more about experiments.` + 按钮 `Create experiment`；有数据但被过滤空：`No experiments match your filters` + `Try using a different keyword or clearing the filters.` |
| mock 规模 | 12 条 experiment（`src/pages/experiments/store.ts` 的 `EXPERIMENT_SEED`）、3 种类型、16 个标签 |

**未按原版核实项**（`.refs/experiments.md`）：

- 参考只采集到一个**空工作区**（表头 `Name | Type | Description | Created by | Last modified` 与空态文案），**没有采集到任何行**；12 条数据、类型与标签的取值**无法从参考核实**，属**自行设计**。
- 参考写明「行内菜单与创建菜单项未采集到」→ 本实现的行内 ⋮ 菜单（4 项）、`Create experiment` 的 3 个创建菜单项、`Filters` 弹层内容、详情抽屉、创建 / 删除弹窗**全部自行设计**。
- 排序菜单的 4 个选项、复选框列与批量选择交互**参考未采集**，属**自行设计**。

### 6.16 Features（路由 id `features`，AI/ML 组）

| 项 | 内容 |
| --- | --- |
| 标题 | H2 `Features`，`Send feedback` 文字链渲染在 H2 内 |
| 头部动作 | `Permissions` 按钮（`data-testid="permissions-button"`，未选中任何行时禁用） |
| 提示条 | 可关闭（`aria-label="Close alert"`）：`Feature tables require a primary key in Unity Catalog. Online stores can only be published for tables that have one.` |
| 工具行（第一行） | 单选组 `Feature tables` / `Feature Views`（`role="radiogroup"`，`aria-label="Feature type"`）；单选组 `Unity Catalog` / `Hive Metastore`（`aria-label="Data source"`） |
| 工具行（第二行） | `Catalogs` 列表框（`aria-label="Open catalog dropdown"`，`aria-haspopup="listbox"`，弹出层 `role="listbox"` + `aria-multiselectable`，2 项：main / hive_metastore）；`Tag` 列表框（`aria-label="Open tag dropdown"`，17 个标签）；`Owned by me` 过滤片；紧凑搜索框（placeholder / aria `Filter by feature table, feature or description...`）+ `Search` 图标按钮（`aria-label="Search"`）；已应用的搜索显示成 `Search: <词>` 过滤片（`aria-label="Clear applied search"`）；排序下拉（`Combobox`，`aria-label="Dialog Combobox, selected option: <当前项>"`，4 项：`Sort by: Relevance` / `Sort by: Last written` / `Sort by: Table name` / `Sort by: Owner`） |
| 表格 | 首列是复选框列（表头 `Select all`）；列 `Table name` / `Owner` / `Online stores` / `Last written` / `Tags` / `Comment`（**没有列定制菜单**，列固定）；行内 ⋮ 菜单（`aria-label="More actions for <表名>"`）：`View features` / `Copy table name` / `Edit comment` / `Delete feature table` |
| 分区标题 | `Feature tables` / `Feature views` + 行数；右侧 `N selected` + `Clear selection` + `Send feedback` |
| 详情 | 点击名称打开抽屉（480px）：备注 + 键值表（`Owner` / `Catalog` / `Type` / `Data source` / `Online stores` / `Last written` / `Tags` / `Features`） |
| 弹窗 | `Permissions` 弹窗（每个选中表一行权限下拉，aria `Permission for <表名>`，选项 `Read` / `Write` / `Manage`，footer `Cancel` / `Save`）；`Edit comment` 弹窗（备注文本域，aria `Feature table comment`，footer `Cancel` / `Save`）；`Delete feature table` 确认弹窗 + `Delete <名称>? Published online stores for this table are removed as well.` |
| 空态 | `Feature tables`：标题 `No feature tables available`，说明 `There are no tables available to be used as feature tables. Add a primary key to a table to use it as a feature table.` + 链接 `Learn more about feature tables and Feature Engineering in Unity Catalog.`；`Feature Views`：标题 `No feature views available`，说明 `There are no feature views available to be used as feature views. Create a feature view on top of a feature table.` |
| mock 规模 | 18 行（13 个 feature table + 5 个 feature view，`src/pages/features/store.ts` 的 `FEATURE_SEED`）、2 个 catalog（main / hive_metastore）、17 个标签 |

**未按原版核实项**（`.refs/features.md`）：

- 参考只采集到一个**空工作区**（表头 `Table name | Owner | Online stores | Last written | Tags | Comment`、两组单选、工具行控件与空态文案），**没有采集到任何行**；18 行数据、catalog 与标签清单**无法从参考核实**，属**自行设计**。
- 参考写明「行内菜单未采集到」→ 本实现的行内 ⋮ 菜单（4 项）、`Permissions` 弹窗、详情抽屉、`Edit comment` 与删除弹窗、提示条文案**全部自行设计**。
- `Feature Views` 分支的空态文案、排序下拉的 4 个选项与 Relevance 打分公式**参考未采集**，属**自行设计**。

### 6.17 Serving（路由 id `serving`，AI/ML 组）

| 项 | 内容 |
| --- | --- |
| 标题 | H2 `Serving endpoints`，`Send feedback` 文字链渲染在 H2 内；头部主按钮 `Create serving endpoint` |
| 横幅 | 不可关闭的两段信息横幅（`role="status"`）：`Important: Foundation model serving (e.g. GPT 5.2) has moved to Unity Gateway. Click here to access the legacy experience.`；`New foundation models launched after October 15 will only be available in Unity Gateway. Learn how to migrate.`（`here` 与 `Learn how to migrate.` 是链接） |
| 工具行 | `Owned by me` 过滤片；紧凑搜索框（placeholder / aria `Filter serving endpoints by name`）；右侧 `Select columns` 胶囊菜单（`aria-label="Select columns"`，`aria-haspopup="menu"`——原版实测是 `menu`，不是 listbox） |
| 列定制 | 8 个可选列：`Served entities` / `Tags` / `Task` / `Created by` / `Last modified` / `Inference tables` / `Usage tracking` / `Rate limits`；**默认勾选前 5 个**（`Served entities` / `Tags` / `Task` / `Created by` / `Last modified`），`Inference tables` / `Usage tracking` / `Rate limits` 默认隐藏；`Name` 与 `State` 是**固定列**，不在菜单里 |
| 表格 | `Name`（固定）/ `State`（固定，Tag：Ready / Not ready / Updating / Stopped）+ 上述可定制列；行内 ⋮ 菜单（`aria-label="More actions for <名称>"`）：`View details` / `Copy endpoint name` / `Delete endpoint` |
| 分区标题 | `Serving endpoints` + 行数；右侧 `Send feedback` |
| 详情 | 点击名称打开抽屉（480px）：描述 + 键值表（`State` / `Task` / `Created by` / `Last modified` / `Served entities` / `Tags` / `Inference tables` / `Usage tracking` / `Rate limits`） |
| 弹窗 | 创建弹窗（`Name` / `Task` / `Served entities` / `Tags` / `Description`，footer `Cancel` / `Create`）；`Delete serving endpoint` 确认弹窗 + `Delete <名称>? Entities served by this endpoint stop working immediately.` |
| 空态 | 无 endpoint：标题 `No endpoints found`，说明 `There are no endpoints created yet.` + 链接 `Learn more about Model Serving.` + 按钮 `Create an endpoint`；被过滤空：`No endpoints found` + `No serving endpoint matches the current search or filters.` |
| mock 规模 | 12 个 endpoint（`src/pages/serving/store.ts` 的 `ENDPOINT_SEED`）、4 种状态（Ready / Not ready / Updating / Stopped）、5 种任务类型（chat / embeddings / transcription / reranking / image-generation） |

**未按原版核实项**（`.refs/serving.md` 的「未采集」段）：

- 原版工作区**没有 endpoint**，因此**行内 ⋮ 菜单、行操作、endpoint 详情页均未采集** → 本实现的行内菜单（3 项）、详情抽屉、创建弹窗、删除确认弹窗**全部自行设计**。
- 参考写明**排序控件未出现**（原版空态下工具行只有 `Owned by me`、搜索框与 `Select columns`）→ 本实现表格支持点表头排序，属**自行设计**。
- 参考写明 **`State` 的取值集合未采集** → 本实现自定了 `Ready` / `Not ready` / `Updating` / `Stopped` 四种状态，属**自行设计**。
- 12 条 endpoint 数据、任务类型清单、已服务实体 / 标签 / 推理表 / 用量与限流数值**参考未采集**，均属**自行设计**。

---

## 7. 运行与验证

### 7.1 命令

工作目录：`uqp-platform/uqp-sql-editor`

| 命令 | 作用 | 备注 |
| --- | --- | --- |
| `pnpm install` | 安装依赖 | React 19.3.1、Monaco 0.58.0、zustand 5.1.0、Vite 7.3.8、Vitest 5.1.2、TypeScript 6.0.3 |
| `pnpm dev` | 开发服务器 | Vite，**端口 5174**（`--strictPort`） |
| `pnpm typecheck` | 类型检查 | `tsc -p tsconfig.json --noEmit` |
| `pnpm test` | 单元测试 | `vitest run`（现有用例：`src/store/seed.test.ts`、`src/mock/__tests__/engine.test.ts`） |
| `pnpm build` | 生产构建 | 先 `typecheck` 再 `vite build`，输出到 `dist/`（`base: './'`） |
| `pnpm preview` | 预览构建产物 | 同样占用 5174 端口 |

**最近一次验证（2026-12-10，本轮收尾时执行）**

| 检查 | 结果 |
| --- | --- |
| `pnpm typecheck` | 0 error |
| `pnpm test` | 2 个测试文件 / 42 个用例全部通过 |
| `pnpm build` | 成功（先 typecheck 再 `vite build`，产物在 `dist/`） |
| 浏览器全量终检 | 24 个路由页面全部真实渲染、无占位标记、`pageErrors: []`（占位页移除后执行） |
| 本轮复核 | Marketplace / Discover / Alerts / Genie Agents / AI Gateway / Serving 的弹出层角色、`aria-multiselectable`、Hero 标题色、分区标题字号、域搜索框计数逐项实测通过；dev server 重启后抽检 5 个页面同样无页面报错 |

> 开发期注意：Vite dev server 偶尔会返回未失效的旧模块（本轮曾出现磁盘已改、浏览器仍跑旧代码的情况）。界面与源码不一致时先刷新页面，仍不一致就重启 `pnpm dev`。

### 7.2 目录结构

```
uqp-sql-editor/
├─ .refs/                     原版参考笔记（CONVENTIONS.md + 每个页面一份 .md）
├─ docs/PRODUCT.md            本文档
├─ index.html
├─ package.json / pnpm-lock.yaml / tsconfig.json / vite.config.ts
├─ dist/                      构建产物
└─ src/
   ├─ main.tsx / App.tsx      入口与路由分发（RouteView：24 个 case 分支 + RouteFallback 兜底）
   ├─ layout/                 Shell.tsx（TopNav + SideNav）、nav.ts（NAV_GROUPS）
   ├─ pages/
   │  ├─ shared/              共享列表页骨架（index.tsx）
   │  ├─ <slug>/              业务页面目录，每个带一份 store.ts（zustand 本地状态与种子）：
   │  │                       本文档已覆盖 17 个（models / data-ingestion / jobs / runs / compute /
   │  │                       discover / marketplace / dashboards / genie-agents / alerts /
   │  │                       visual-data-prep / playground / agents / ai-gateway / experiments /
   │  │                       features / serving）；jobs 与 runs 是多文件目录
   │  │                       （jobs/controls.tsx · JobsPanel.tsx · Shell.tsx，
   │  │                       runs/RunHistogram.tsx · RunsPanel.tsx）
   │  ├─ QueriesPage.tsx / QueryHistoryPage.tsx / WarehousesPage.tsx
   │  └─ WorkspacePage.tsx / RecentsPage.tsx / CatalogExplorerPage.tsx
   ├─ editor/                 SQL 编辑器：SqlEditorPage / TabBar / EditorToolbar /
   │                          MonacoEditor / OutputPanel / ResultChart / sql.ts
   │                          └─ panels/（Catalog / Workspace / Parameters / VersionHistory / QueryDetails / Genie）
   ├─ components/             组件库：Button、Menu、Modal(Modal/Drawer)、Input、Combobox、
   │                          Tabs、Tree、DataGrid、Toast、Splitter、Misc、Overlay
   ├─ overlays/                PaletteOverlay（命令面板与全局搜索共用）、GlobalSearch、
   │                          CommandPalette、Modals（全局弹窗）
   ├─ store/                  appStore.ts（全局 zustand）、seed.ts（工作区种子）、types.ts
   ├─ mock/                   catalog-spec.ts（3 个 catalog / 18 张表）、sample-data.ts、
   │                          engine/（tokenizer → parser → executor → formatting → completion）
   ├─ lib/                    format.ts、useHotkeys.ts、useGlobalHotkeys.ts、useElementWidth.ts
   ├─ icons/                  paths.ts（229 个图标）、Icon.tsx
   └─ styles/                 tokens.css、base.css、components.css、app.css、
                              pages-shared.css（共享列表页骨架尺寸）、pages-<slug>.css（页面专属）
```

---

## 8. 已知偏差与限制

### 8.1 各页「未按原版核实项」汇总

| 页面 | 未按原版核实的部分 |
| --- | --- |
| Models | `Workspace Model Registry` 标签页内容、模型详情页、`Select columns` 清单、排序 / 视图菜单选项 |
| Data Ingestion | `Connections & Pipelines` 的表格与行内动作、12 条连接数据、约 44 个补齐的 Preview 连接器、`Show suggestions` 列表行为 |
| Jobs & Pipelines | 行内操作菜单（原版无数据未采集）、16 条任务数据、`Create new` 折叠区交互、`Recent runs` 状态点样式 |
| Runs | 行内操作菜单、20 条运行数据、直方图分桶与配色 |
| Compute | `SQL warehouses` / `AI Search` / `Apps` / `Lakebase` 四个标签页的全部字段与交互、删除语义、页大小选项 |
| Discover | 资产列表本身、域描述与资产数、推荐域描述、资产卡片结构与详情抽屉、行内菜单 |
| Marketplace | 产品详情页、行内菜单、50 个产品与 20 个供应方的数据与分类 |
| Dashboards | 卡片结构、详情弹窗、`Create dashboard` 弹窗、18 条仪表板数据 |
| Genie Agents | 5 个域（自造）、`Suggested` 分区条数 |
| Alerts | 表格列、`Favorite` 行内控件、详情弹窗、22 条告警数据 |
| Visual Data Prep | 表格列、`Favorite` 行内控件、详情弹窗、15 条文件数据 |
| Playground | 助手回复内容（本地 mock）、补齐到 5 个的内置工具、`Get code` 代码片段 |
| Agents | 表格列与 Legacy 列、详情弹窗与 `Delete agent`、10 条数据、`Document Intelligence agent` 描述补全、CLI 提示词清单 |
| AI Gateway | `Providers` / `MCPs` / `Skills` / `Coding & Work Agents` / `Agent registry` / `Labs` 六个标签页的列与计数列名、空态文案、`Govern` 菜单项、`What's new` 与 `Add custom model` 弹窗、模型 / 条目详情弹窗、筛选面板分区、`Labs` / `Capabilities` 选项清单、模型的能力与 token 用量 mock 值 |
| Experiments | 12 条 experiment 数据、类型与标签取值、行内 ⋮ 菜单、创建菜单项、`Filters` 弹层内容、详情抽屉、创建 / 删除弹窗、排序选项 |
| Features | 18 行数据、catalog 与标签清单、行内 ⋮ 菜单、`Permissions` 弹窗、详情抽屉、提示条文案、`Feature Views` 空态、排序选项与 Relevance 打分公式 |
| Serving | 12 条 endpoint 数据、`State` 取值集合、任务类型清单、行内 ⋮ 菜单、详情抽屉、创建 / 删除弹窗、排序控件 |

### 8.2 代码与参考笔记的不一致

| # | 页面 | 不一致点 |
| --- | --- | --- |
| 1 | Genie Agents | 参考记原版工作区 **0 个域**（搜索框写死 `Search 0 Domains`），实现**另外自造了 5 个域**（Sales / Finance / Marketing / Operations / General）供 `Domain` 过滤使用——与原版实测状态不符。搜索框文案已改为按实际域数量动态生成（`Search 5 Domains`），不再写死 `Search 0 Domains`。 |
| 2 | Data Ingestion | 参考记「约 125 张」连接器卡，参考笔记里只列了 GA 21 个 + Genie Code 2 个 + Preview 节选；实现精确造了 125 张（Preview 补到 102 个），数量是自行设定的。 |
| 3 | Models | 参考记原版表格 26 行（表头 + 25 行），实现同样是 25 行模型；一致，但注释里「前 12 行来自采集」指的是前 12 行**示例**照抄，其余 13 行为补齐。 |
| 4 | Agents | 参考里 `Document Intelligence agent` 的描述以「…」截断，实现补全为「Extract, parse, or classify documents with a pre-built pipeline.」，措辞不是原版实测。 |

### 8.3 全局已知限制

- **无后端**：所有写操作只改本地 zustand 状态或弹 Toast，刷新页面即回到种子数据（唯一持久化项是侧栏折叠状态 `localStorage.UnifiedSideNavMenuMode`）。
- **无真实计算**：SQL 结果来自 `src/mock/engine/**` 的本地解释器，只覆盖种子 catalog 里的表与函数；不等价于 Databricks SQL。
- **无真实跳转**：所有 `Learn more` / `Documentation` / `Send feedback` / `Upgrade` / `Sign out` / `Provider console` 等都只弹 Toast。
- **无真实文件操作**：Data Ingestion 的上传、Marketplace 的申请、Dashboards 的导入等都不打开文件选择器。
- **无 hash 路由**：无法通过 URL 直接定位某个页面或深链到某条记录；`navParams` 只在应用内部传递。
- **占位页已移除**：原来的 `src/pages/PlaceholderPage.tsx` 与 `src/pages/placeholderData.ts` 已删除，`pages-misc.css` 里的占位卡规则也一并移除；未识别的路由由 `src/App.tsx` 的 `RouteFallback` 兜底（`EmptyState`：标题 `Nothing to show`，说明 `The selected workspace page is not part of this replica.`）。
- **分页与虚拟滚动**：共享骨架的 `LpTable` 一次性渲染全部行，没有实现原版的虚拟滚动；原版 Models / Genie Agents 采集到的「虚拟滚动」行为未复刻。
- **图表自绘**：`ResultChart` 是手写 SVG，坐标轴刻度、标签旋转角度等细节未与原版逐像素对齐。
- **数据量偏小**：多数页面只有 10–25 行 mock（低于原版常见规模），分页控件在多数页面因此不会触发翻页。
- **响应式只做到窄屏降级**：`pages-shared.css` 只在 900px 断点做了两栏改单列，未做更细的断点。

### 8.4 本轮保真度修正（已完成）

1. **过滤片弹出层统一语义**：弹出层改为 `role="listbox"`、子项 `role="option"` 并带 `aria-selected`，多选过滤片补 `aria-multiselectable`；涉及 `src/components/Menu.tsx`、`src/pages/shared/index.tsx` 的 `ChipMenu`、`src/pages/jobs/controls.tsx` 的 `MultiSelectFilter` / `SingleSelectFilter`，以及 models / marketplace / dashboards / alerts / ai-gateway 的过滤片。
2. **弹出层打开后移焦**：下一帧（`requestAnimationFrame`）把焦点移入菜单容器，方向键 / `Home` / `End` 可在子项间移动；含 `input` / `textarea` / `select` 的菜单与悬停展开的二级菜单不抢焦点。
3. **Runs 固定列**：`Status` 与 `Error code` 改为固定列（不进 `Customize columns`），默认可见列改为原版的 9 列（`End time` 与 `Run ID` 默认隐藏）。
4. **Compute 搜索框**：删除原版没有的搜索框，`src/styles/pages-compute.css` 里对应的 toolbar / search 规则一并移除。
5. **Data Ingestion 过滤片**：删除原版没有的 `Pipeline run status` 过滤片，选中数并入 `Source` 的 aria-label（`Source, multiselectable, N options selected`）；`Pipeline run status` 只保留为表格列。
6. **Jobs / Runs 外壳留白**：纵向留白按原版实测收紧为 16px（左右 16px、头部 `padding-top: 16px`），ZeroOps 横幅改为独占一行、靠右（`.db-jobs__promorow`）。
7. **移除占位页与占位数据**：`src/pages/PlaceholderPage.tsx`、`src/pages/placeholderData.ts` 已删除，`pages-misc.css` 移除占位卡规则，`src/App.tsx` 改用 `RouteFallback` 兜底。
8. **Marketplace**：Hero 标题色改为 `#1b3139`；`Learn` 菜单去掉双层 `role="menu"` 嵌套，只保留 `GhostMenu` 内的一层。
9. **Genie / Discover**：筛选面板的 `Domains` 搜索框改为按实际域数量动态计数（`Search 5 Domains` / `Search 7 Domains`），不再写死 `Search 0 Domains`。
10. **Discover**：`Import` 按钮改为 ghost 样式。
11. **Serving**：`Select columns` 的弹出层角色改为 `menu`（依据原版实测的 `aria-haspopup="menu"`，见 `.refs/serving.md`）。
12. **仍保留的已知偏差**：`TagList` 的 `+1` 溢出按钮实现为 menu，原版是 dialog；AI Gateway / Serving / Features 的 `Send feedback` 渲染在 `<h2>` 内（原版是紧跟 H2 之后），视觉一致但语义不同。
