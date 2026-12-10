# Visual data prep（/editor/designer-files）参考

- H2「Visual data prep」22px/600（x=233, y=75）
- 头部：分裂按钮 `New` + caret（aria「Open dropdown」，aria-haspopup=menu），菜单项：
  - New visual data prep
  - Import file
- 可关闭横幅（`Dismiss No-code data prep banner`）：H2「No-code data prep」22px/600 +
  「Lakeflow Designer is a visual no-code, AI native experience for data preparation and analytics.
  Explore data through a drag-and-drop canvas and natural language.」+
  按钮 `Get started with Designer`、`Watch demo`
- 搜索框：placeholder `Search visual data prep files...` + `Clear search`
- 筛选 chip：`Owned by me`、`Modified this week`、`Favorited`
- 左侧筛选面板（`Show all filters`，testid `filter-panel-toggle-button`）：
  Location（输入框 `Select location`）、Status（复选 Certified / Deprecated / Favorited /
  Shared with me）、Last Modified（单选 Within 24 hours / Within 7 days / Within 30 days）、
  Domains（`General` + 搜索框 `Search 1 Domains`）
- 空态：H3「No results matched your search」18px/600 #6f6f6f +
  「Try using a different keyword or adjusting your filters」
- 该工作区无文件：列表结构与行内菜单**未采集到**。
