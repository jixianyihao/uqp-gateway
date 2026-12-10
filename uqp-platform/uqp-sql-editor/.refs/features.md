# Features（/feature-store）参考

- H2「Features」+ `Send feedback`（22px/600，x=217, y=67）
- 头部：`Permissions` 按钮（无选中表时 disabled，testid `permissions-button`）；
  另有一条可关闭提示（`Close alert`）
- 类型切换（单选）：`Feature tables` | `Feature Views`
- 数据来源切换（单选）：`Unity Catalog` | `Hive Metastore`
- 工具行：`Catalogs`（listbox，aria「Open catalog dropdown」）、`Tag`（listbox，
  aria「Open tag dropdown」）、`Owned by me`、
  搜索框 `Filter by feature table, feature or description...` + `Search` 图标按钮、
  排序 `Sort by: Relevance`（combobox，aria「Dialog Combobox, selected option: Relevance」）
- 表格（role=table）列：`Table name | Owner | Online stores | Last written | Tags | Comment`
- 空态：「There are no tables available to be used as feature tables. Add a primary key to a
  table to use it as a feature table. Learn more about feature tables and Feature Engineering in
  Unity Catalog.」
- 该工作区无数据：行内菜单**未采集到**。
