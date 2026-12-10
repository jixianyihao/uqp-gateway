# Data Ingestion（/ingestion → /ingestion/add-data）参考

- H2「Data Ingestion」22px/600（x=225, y=75）；右上 `Send feedback`
- 标签页（31px 高）：`Add data`（选中）| `Connections & Pipelines`

## 标签页 1：Add data（/ingestion/add-data）

- 引导文案：「Get started by connecting to a data source or uploading a local file.」
- 搜索框：placeholder `Search data sources` + `Show suggestions`（listbox）
- 分区 `Files`（两张入口卡）：
  - `Create or modify table` — Upload tabular data files to create a new table or replace an existing one
  - `Upload files to a volume` — Store files of any format, such as PDFs, images and CSVs, in a Unity Catalog volume.
- 分区 `Databricks connectors`：约 125 张连接器卡片，每张为「名称 + Databricks」，
  部分带 `Genie Code` 或 `Preview` 徽标。GA（无徽标）前 21 个：
  Amazon S3、Foreign Catalog、OpenSharing、Salesforce、SQL Server、Google Analytics Raw Data、
  SAP Business Data Cloud、Workday Reports、ServiceNow、Dynamics 365、MySQL、SharePoint、Google Drive、
  NetSuite、Confluence、Zendesk Support、HubSpot、Amazon Redshift、Snowflake、Azure Synapse Analytics、
  Google BigQuery；带 `Genie Code`：Zerobus Ingest、Zerobus Ingest REST；
  带 `Preview`（节选）：PostgreSQL、Oracle Database、Teradata、Jira、Google Ads、Workday HCM、
  Microsoft 365 Unified Audit Logs、CrowdStrike、Okta System Logs、Akamai WAF、Meta Ads、Outlook、
  Salesforce Marketing Cloud、TikTok Ads、LinkedIn Ads、Microsoft Advertising、Reddit Ads、Marketo、
  GitHub、Smartsheet、Veeva Vault、Apache Kafka、Adobe Analytics、Adobe Commerce、Aha!、Amplitude、
  Anaplan、Anthropic、Asana、Atlassian Audit Logs、Azure DevOps、Box Audit Logs、Celigo、Cribl、GitLab、
  Gmail、Google Search Console、Google Workspace、Microsoft Entra ID、Monday.com、Microsoft Graph Logs、
  Netskope Logs、Notion、Okta、OpenAI、Oracle Eloqua、PagerDuty、PayPal、Pendo、Productboard、QuickBooks、
  SendGrid、Shopify、Square、Strac、SurveyMonkey、TeamDesk、Verkada、Vimeo

## 标签页 2：Connections & Pipelines（/ingestion/connections）

- 筛选：`Source`（多选 listbox，aria「Source, multiselectable, 0 options selected」）、
  输入框 `Filter connections`
- 表格列：`Connection | Source | Pipelines | Tables | Pipeline run status | Most recent sync | Actions`
- 空态：「No connections found」+「Connections you create to ingest data will appear here.」
- 行内菜单未采集到（无数据）。
