# Discover（/search/discover）参考

页面标题「Search - Databricks」；H2「Discover」22px/600（y≈187）。

## 搜索区

- 输入框 placeholder `Search across assets...` + `Clear search` 按钮 + `Search` 按钮（空输入时禁用）
- Scope 下拉：`Current workspace`
- 类型筛选 chip：`Notebooks` / `Tables` / `Jobs` / `Dashboards` / `More types`（listbox）/ `Domain`（listbox）/ `Pages` / `Owned by me` / `Certified`
- 右上动作：`Send feedback`、kebab `More actions`（testid `discover-kebab-trigger`）、`Edit`（菜单）、`Import`、`Add`（菜单）

## 左侧筛选面板

`Show all filters` 开关（testid `filter-panel-toggle-button`），分组可折叠：

- Type：Tables / Notebooks / Jobs / Alerts / Apps / Connections / Dashboards / `Show all`
- Location：输入框 `Select location`
- Status：复选 `Certified` / `Deprecated`
- Domains：`General` + 搜索框 `Search 1 Domains`

## 横幅（可关闭，`Dismiss banner`）

「Supercharge discovery with Domains」+ 说明「Help users find data that relates to their needs while
building a context layer for Genie by grouping assets with governed tags.」+ 按钮 `Create domains` /
`View recommended domains` / `Learn more` + `More create options` 菜单；右侧是域卡片轮播
（Sales 48 assets、Marketing 25、Finance 17、Human Resources 34，带 `Scroll right`）。

## 分区（h3 15px/500，自上而下）

1. `Browse by domain`（y≈610）— 副标题「Explore data and insights organized by business area.」+
   `View all`（testid `view-all-domains-section-heading`）；卡片 General：0 subdomains /
   The Databricks-managed default domain / 0 assets
2. `Domains suggested by Genie`（y≈876）— 副标题「AI-discovered domains, grouping related data and
   assets by business area or use case」+ `Learn more` + `View all`
   （testid `view-all-discovered-domains-section`）；卡片 Finance / People / Sales / Marketing /
   Procurement / Supply Chain / Operations / Legal and Compliance，各带描述、`0 assets`、`Create` 按钮
   与 `Actions for X domain recommendation` kebab
3. `Suggested assets`（y≈1354）+ `View all`（testid `view-all-discover.suggested-assets-section`）

无表格；卡片列表为主。行内菜单未采集到（无数据）。
