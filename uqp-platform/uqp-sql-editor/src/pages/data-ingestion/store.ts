/**
 * Data Ingestion 页的 mock 数据与本地状态。
 *
 * 连接器清单按 `.refs/data-ingestion.md` 采集到的部分写死：前 21 个是 GA（无徽标），
 * 接着 2 个带 `Genie Code`，再后面是带 `Preview` 的连接器——参考笔记里只列了节选，
 * 其余按同类形态补齐到 125 个（补的名字都是真实存在的 SaaS / 数据库 / 日志源）。
 * 连接与运行状态都是固定数组，不发任何网络请求。
 */

import { create } from 'zustand';

/* ------------------------------------------------------------------ 连接器 */

export type ConnectorBadge = 'genie-code' | 'preview';

export interface Connector {
  id: string;
  name: string;
  /** 卡片副标题：原版每张连接器卡都是「名称 + Databricks」。 */
  provider: string;
  badge: ConnectorBadge | null;
}

/** GA（无徽标）：参考笔记里的前 21 个。 */
const GA_CONNECTORS = [
  'Amazon S3',
  'Foreign Catalog',
  'OpenSharing',
  'Salesforce',
  'SQL Server',
  'Google Analytics Raw Data',
  'SAP Business Data Cloud',
  'Workday Reports',
  'ServiceNow',
  'Dynamics 365',
  'MySQL',
  'SharePoint',
  'Google Drive',
  'NetSuite',
  'Confluence',
  'Zendesk Support',
  'HubSpot',
  'Amazon Redshift',
  'Snowflake',
  'Azure Synapse Analytics',
  'Google BigQuery',
];

/** 带 `Genie Code` 徽标：参考笔记里的 2 个。 */
const GENIE_CODE_CONNECTORS = ['Zerobus Ingest', 'Zerobus Ingest REST'];

/**
 * 带 `Preview` 徽标：前 59 个是参考笔记里的节选，后面 43 个是按同样形态补的
 * （真实存在的数据库 / 数仓 / 流式 / SaaS / 广告 / 日志源）。
 */
const PREVIEW_CONNECTORS = [
  // —— 参考笔记节选 ——
  'PostgreSQL',
  'Oracle Database',
  'Teradata',
  'Jira',
  'Google Ads',
  'Workday HCM',
  'Microsoft 365 Unified Audit Logs',
  'CrowdStrike',
  'Okta System Logs',
  'Akamai WAF',
  'Meta Ads',
  'Outlook',
  'Salesforce Marketing Cloud',
  'TikTok Ads',
  'LinkedIn Ads',
  'Microsoft Advertising',
  'Reddit Ads',
  'Marketo',
  'GitHub',
  'Smartsheet',
  'Veeva Vault',
  'Apache Kafka',
  'Adobe Analytics',
  'Adobe Commerce',
  'Aha!',
  'Amplitude',
  'Anaplan',
  'Anthropic',
  'Asana',
  'Atlassian Audit Logs',
  'Azure DevOps',
  'Box Audit Logs',
  'Celigo',
  'Cribl',
  'GitLab',
  'Gmail',
  'Google Search Console',
  'Google Workspace',
  'Microsoft Entra ID',
  'Monday.com',
  'Microsoft Graph Logs',
  'Netskope Logs',
  'Notion',
  'Okta',
  'OpenAI',
  'Oracle Eloqua',
  'PagerDuty',
  'PayPal',
  'Pendo',
  'Productboard',
  'QuickBooks',
  'SendGrid',
  'Shopify',
  'Square',
  'Strac',
  'SurveyMonkey',
  'TeamDesk',
  'Verkada',
  'Vimeo',
  // —— 按同样形态补齐 ——
  'MongoDB',
  'Apache Cassandra',
  'Couchbase',
  'Amazon DynamoDB',
  'Amazon MSK',
  'Confluent Cloud',
  'Azure Event Hubs',
  'Azure Blob Storage',
  'Google Cloud Storage',
  'SingleStore',
  'SAP HANA',
  'Vertica',
  'Greenplum',
  'ClickHouse',
  'Neo4j',
  'Redis',
  'Elastic Cloud',
  'Splunk',
  'IBM Db2',
  'Google Cloud Bigtable',
  'Azure Cosmos DB',
  'Adobe Experience Manager',
  'Mailchimp',
  'Braze',
  'Klaviyo',
  'Freshworks',
  'Zoho CRM',
  'Pipedrive',
  'Intercom',
  'Gorgias',
  'Segment',
  'Snowplow',
  'Google Tag Manager',
  'Contentsquare',
  'Hotjar',
  'X Ads',
  'Snapchat Ads',
  'Pinterest Ads',
  'Apple Search Ads',
  'Amazon Ads',
  'Spotify Ads',
  'Stripe',
  'Zuora',
];

const buildConnectors = (): Connector[] => {
  const rows: Array<{ name: string; badge: ConnectorBadge | null }> = [
    ...GA_CONNECTORS.map((name) => ({ name, badge: null })),
    ...GENIE_CODE_CONNECTORS.map((name) => ({ name, badge: 'genie-code' as const })),
    ...PREVIEW_CONNECTORS.map((name) => ({ name, badge: 'preview' as const })),
  ];
  return rows.map((row, index) => ({
    id: `connector-${index + 1}`,
    name: row.name,
    provider: 'Databricks',
    badge: row.badge,
  }));
};

/* ------------------------------------------------------------------ 文件入口 */

export interface FileEntry {
  id: string;
  title: string;
  description: string;
}

/** 参考笔记里 `Files` 分区的两张入口卡，文案照抄。 */
export const FILE_ENTRIES: FileEntry[] = [
  {
    id: 'file-create-or-modify-table',
    title: 'Create or modify table',
    description: 'Upload tabular data files to create a new table or replace an existing one',
  },
  {
    id: 'file-upload-files-to-a-volume',
    title: 'Upload files to a volume',
    description: 'Store files of any format, such as PDFs, images and CSVs, in a Unity Catalog volume.',
  },
];

/* ------------------------------------------------------------------ 连接与管道 */

export type PipelineRunStatus =
  | 'Succeeded'
  | 'Running'
  | 'Failed'
  | 'Pending'
  | 'Cancelled'
  | 'Starting'
  | 'Stopped';

export interface Connection {
  id: string;
  name: string;
  source: string;
  pipelines: number;
  tables: number;
  pipelineRunStatus: PipelineRunStatus;
  /** ISO 时间；表格里用相对时间展示。null 表示还没同步过。 */
  mostRecentSync: string | null;
}

interface SeedConnection {
  name: string;
  source: string;
  pipelines: number;
  tables: number;
  status: PipelineRunStatus;
  /** 距最近一次同步的小时数；null 表示从未同步。 */
  ageHours: number | null;
}

/**
 * 参考笔记里 `Connections & Pipelines` 标签页没有采集到任何行（只有空态文案），
 * 下面的行是为了让 Source 多选、Filter connections、Pipeline run status 都能真的过滤而设计的。
 */
const SEED_CONNECTIONS: SeedConnection[] = [
  { name: 'salesforce-erp-invoices', source: 'Salesforce', pipelines: 2, tables: 14, status: 'Succeeded', ageHours: 2 },
  { name: 'postgres-orders-replica', source: 'PostgreSQL', pipelines: 1, tables: 32, status: 'Running', ageHours: 0.2 },
  { name: 'snowflake-finance-warehouse', source: 'Snowflake', pipelines: 3, tables: 88, status: 'Failed', ageHours: 26 },
  { name: 'google-ads-costs', source: 'Google Ads', pipelines: 1, tables: 6, status: 'Succeeded', ageHours: 5 },
  { name: 'hubspot-contacts', source: 'HubSpot', pipelines: 2, tables: 21, status: 'Pending', ageHours: null },
  { name: 'sharepoint-documents', source: 'SharePoint', pipelines: 1, tables: 4, status: 'Cancelled', ageHours: 72 },
  { name: 's3-raw-events', source: 'Amazon S3', pipelines: 4, tables: 152, status: 'Succeeded', ageHours: 0.75 },
  { name: 'mysql-operations', source: 'MySQL', pipelines: 1, tables: 9, status: 'Starting', ageHours: 0.07 },
  { name: 'ga4-web-analytics', source: 'Google Analytics Raw Data', pipelines: 2, tables: 12, status: 'Succeeded', ageHours: 8 },
  { name: 'servicenow-incidents', source: 'ServiceNow', pipelines: 1, tables: 17, status: 'Failed', ageHours: 48 },
  { name: 'bigquery-marketing', source: 'Google BigQuery', pipelines: 2, tables: 26, status: 'Succeeded', ageHours: 0.5 },
  { name: 'sap-bdc-finance', source: 'SAP Business Data Cloud', pipelines: 1, tables: 11, status: 'Stopped', ageHours: 144 },
];

const hoursAgoIso = (hours: number): string => new Date(Date.now() - hours * 3600_000).toISOString();

const buildConnections = (): Connection[] =>
  SEED_CONNECTIONS.map((row, index) => ({
    id: `connection-${index + 1}`,
    name: row.name,
    source: row.source,
    pipelines: row.pipelines,
    tables: row.tables,
    pipelineRunStatus: row.status,
    mostRecentSync: row.ageHours === null ? null : hoursAgoIso(row.ageHours),
  }));

/** `Source` 筛选片的候选项，按连接里出现的顺序去重。 */
export const SOURCE_OPTIONS: string[] = Array.from(new Set(SEED_CONNECTIONS.map((row) => row.source)));

/** `Pipeline run status` 筛选片的候选项。 */
export const PIPELINE_RUN_STATUSES: PipelineRunStatus[] = [
  'Succeeded',
  'Running',
  'Failed',
  'Pending',
  'Cancelled',
  'Starting',
  'Stopped',
];

/* ------------------------------------------------------------------ store */

export interface DataIngestionState {
  connectors: Connector[];
  connections: Connection[];
  /** 触发一次管道运行：把连接状态置为 Running。 */
  runPipeline: (id: string) => void;
}

export const useDataIngestionStore = create<DataIngestionState>((set) => ({
  connectors: buildConnectors(),
  connections: buildConnections(),
  runPipeline: (id) =>
    set((state) => ({
      connections: state.connections.map((connection) =>
        connection.id === id ? { ...connection, pipelineRunStatus: 'Running' } : connection,
      ),
    })),
}));
