# Marketplace（/marketplace）参考

- H2「Databricks Marketplace」22px/600（x=283, y=67）
- 右上动作：`Send feedback`、`Learn`（菜单）、`My requests`、`Provider console`
- Hero：H1「Production apps. Deployed to your data.」32px/600 #1b3139（y≈212）；
  说明「Install apps from 20+ launch partners and run them natively in your governed Databricks
  workspace, with any data movement under your control.」；按钮 `Explore apps`、`Read the announcement`；
  副文案「20+ launch partners, ready on day one.」+「From global brands to specialist providers,
  across advertising, healthcare, finance, dev tools, and more.」
- 搜索框：placeholder `Search for products`（aria「Search bar」）
- 筛选：`Product`（多选 listbox）、`Category`（多选 listbox）、`Free`；左侧 `Show all filters` 开关
  （testid `filter-panel-toggle-button`）

## 分区（h3 18px/600，自上而下）

1. `Featured providers`（y≈546）— 供应商标识卡：Cotality、FactSet、IQVIA、Stripe、The Trade Desk + `View all providers`
2. `Staff picks`（y≈878）— 卡片：供应方名 + 可选 `Free` 徽标 + 产品名 + 描述，例如
   Rearc / Free / Daily Weather Observations | NOAA；FactSet / FactSet Fundamentals；
   S&P Global Energy / AI Ready Data；Komodo Health / Healthcare Map via Delta Sharing
3. `Apps`（y≈1419）— `View all`（testid `view-all-apps`）；卡片如 Slalom / Free /
   StewardOps: AI Accelerated Metadata Generation、Honeycomb Maps / Honeycomb Maps
4. `Agent skills`（y≈1959）— `View all`（testid `view-all-agent-skills`）
5. 后续分区（各自的 `View all` testid）：Popular（`view-all-popular`）、
   Free and instantly available（`view-all-free-and-instantly-available`）、
   New or recently updated（`view-all-new-or-recently-updated`）、Financial（`view-all-financial`）、
   Media（`view-all-media`）、Health and life sciences（`view-all-health-and-life-sciences`）、
   Retail（`view-all-retail`）、Transportation and logistics（`view-all-transportation-and-logistics`）、
   From Databricks（`view-all-from-databricks`）

卡片点击进入产品详情；本工作区未采集到详情页与行内菜单。
