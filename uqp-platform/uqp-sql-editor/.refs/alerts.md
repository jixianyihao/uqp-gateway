# Alerts（/sql/alerts-v2）参考

- H2「Alerts」22px/600（x=233, y=75）
- 头部动作：`Create alert`（链接样式主按钮）
- 标签页（31px 高）：`Alerts`（选中）| `Legacy alerts`
- 搜索框：placeholder `Search alerts...` + `Clear search`
- 筛选 chip：`Owned by me`、`Modified this week`、`Favorited`、
  `Status`（listbox，aria「Status, no option selected」）
- 左侧筛选面板（`Show all filters`，testid `filter-panel-toggle-button`）：
  Location（输入框 `Select location`）、Status（复选 `Favorited` / `Shared with me`）、
  Last Modified（单选 Within 24 hours / Within 7 days / Within 30 days）
- 空态：H3「No results matched your search」18px/600 #6f6f6f +
  「Try using a different keyword or adjusting your filters」
- 该工作区无告警数据：列表/卡片结构与行内菜单**未采集到**。
