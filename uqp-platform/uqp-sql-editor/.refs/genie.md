# Genie Agents（/genie）参考

- H2「Genie Agents」22px/600（x=233, y=75）
- 头部主按钮：`New`
- 搜索框：placeholder `Search Genie Agents...` + `Clear search`
- 筛选 chip：`Domain`（listbox，aria「Domain filter」）、`Owned by me`、`Modified this week`、
  `Favorited`、`Certified`、`Popular`
- 左侧筛选面板（`Show all filters`，testid `filter-panel-toggle-button`）：
  Location（输入框 `Select location`）、Status（复选 Certified / Deprecated / Favorited /
  Shared with me）、Popular、Last Modified（单选 Within 24 hours / Within 7 days / Within 30 days）、
  Domains（搜索框 `Search 0 Domains`）
- 可关闭横幅（`Dismiss Genie One banner`）：「Take your agents further in Genie One」+
  「Genie One is the AI coworker for business teams. Start a conversation across all your agents,
  dashboards, documents, and more.」+ 按钮 `Explore Genie One`
- 分区：H3「Suggested」15px/500（y≈332）、H3「All Agents」（y≈594）
- 右侧控件：`Send feedback`、排序菜单 `Relevance`（aria-haspopup=menu）、视图菜单 `List`
  （aria-haspopup=menu）、`Select columns` 按钮
- 表格（role=table，虚拟滚动，共 25 行）：列 `Name | Description | Modified | Owner | Tags`
  - 行示例：`Bakehouse Sales Starter Space` | 「Welcome to AI/BI Genie, powered by the fictional
    bakery sales and inventory data. Here, you can ask natural language questions to uncover
    insights, review trends, and anal…」| `18 hours ago` | `Databricks Workspace Service Principal` | `-`
  - 行内控件：名称是链接；按钮 `Favorite`（aria-pressed 切换）与 `Preview`；**没有行内 ⋮ 菜单**
- 行内菜单项未采集到（无 ⋮ 按钮）。
