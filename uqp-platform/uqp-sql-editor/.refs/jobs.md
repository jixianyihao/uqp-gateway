# Jobs & Pipelines（/jobs）参考

实测自用户工作区（2026-12-10）。外壳：main 起点 x=201（侧栏 200 + 1px）、y=49；
标题 H2「Jobs & Pipelines」22px/600 #161616，位于 (217,67)。

## 页面骨架

- 右上角有一条工作区促销横幅（ZeroOps + 「Open ZeroOps」按钮）。属于试用推广，mock 里可做成可关闭横幅。
- 标签页（31px 高，y≈199）：`Jobs & pipelines`（默认选中）| `Runs`；右侧链接 `Send feedback`。
- 「Create new」折叠区（默认展开，y≈247），三张入口卡：
  - Ingestion pipeline — Ingest data from apps, databases and files
  - ETL pipeline — Build ETL pipelines using SQL and Python
  - Job — Orchestrate notebooks, pipelines, queries and more

## 工具栏（y≈381，控件 32px 高）

- 搜索框 placeholder：`Filter by name or ID substring`
- 单选组：`All` | `Jobs` | `Pipelines` | `Owned by me` | `Accessible by me` | `Favorites`
- 多选筛选按钮 `Tags`（aria「Tags, multiselectable, 0 options selected」）
- 多选筛选按钮 `Run as`（testid `run-as-filters`）
- 右侧 `Create` 下拉按钮（aria-haspopup=menu），菜单项：
  - Job — Orchestrate notebooks, pipelines, queries and more
  - ETL pipeline — Build ETL pipelines using SQL and Python
  - Ingestion pipeline — Ingest data from popular apps, databases and file sources

## 表格（role=table）

- 默认列：`Name | Type | Tags | Run as | Trigger | Recent runs`
- 表头右侧 `Customize columns` 图标按钮（24×24，aria-haspopup=menu），可选列：
  Name, Type, Tags, ID, Run as, Created by, Location, Tasks, Compute, Trigger, Trigger details, Recent runs
- 空态文案：`No jobs or pipelines found.`
- 行内操作菜单：该工作区没有任务数据，**未采集到**（实现时不要声称与原版一致）。
