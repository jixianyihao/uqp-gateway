# Dashboards（/sql/dashboards）参考

- H2「Dashboards」22px/600（x=233, y=75）
- 头部动作：链接 `View samples gallery`；分裂按钮 `Create dashboard` + 右侧 caret（aria「Open dropdown」，
  aria-haspopup=menu），菜单项：
  - Create dashboard
  - Import dashboard from file
  - Import from Tableau
  - Import from Power BI
- 搜索框：placeholder `Search dashboards...`（aria「Search dashboards...」）+ `Clear search`
- 筛选 chip：`Domain`（listbox，aria「Domain filter」）、`Owned by me`、`Modified this week`、
  `Favorited`、`Certified`、`Popular`
- 左侧筛选面板（`Show all filters`，testid `filter-panel-toggle-button`），可折叠分组：
  - Location：输入框 `Select location`
  - Status：复选 `Certified` / `Deprecated` / `Favorited` / `Shared with me`
  - Popular
  - Last Modified：单选 `Within 24 hours` / `Within 7 days` / `Within 30 days`
  - Domains：`General` + 搜索框 `Search 1 Domains`
- 空态：H3「No results matched your search」18px/600 #6f6f6f +
  「Try using a different keyword or adjusting your filters」
- 有数据时是仪表板卡片网格（该工作区无数据，卡片结构与行内菜单**未采集到**）。
