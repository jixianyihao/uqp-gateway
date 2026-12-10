/**
 * Discover（`/search/discover`）页的 mock 数据与本地状态。
 *
 * 来自原版采集（`.refs/discover.md`）的部分：
 * - 横幅里的域卡片：Sales 48 assets、Marketing 25、Finance 17、Human Resources 34；
 * - `Browse by domain` 的 General 卡片：0 subdomains / The Databricks-managed default domain / 0 assets；
 * - Genie 推荐域的名单：Finance / People / Sales / Marketing / Procurement / Supply Chain /
 *   Operations / Legal and Compliance，全部为 `0 assets`。
 *
 * 资产列表、域的描述文案、Genie 推荐域的描述以及各域的资产数都是为了让搜索与筛选能真的生效而补的，
 * 原版未采集。
 */

import { create } from 'zustand';

export type AssetType = 'Table' | 'Notebook' | 'Job' | 'Dashboard' | 'Alert' | 'App' | 'Connection' | 'Page';

export interface Asset {
  id: string;
  name: string;
  type: AssetType;
  location: string;
  owner: string;
  domain: string;
  certified: boolean;
  deprecated: boolean;
  /** 是否来自其它工作区（只在 `All workspaces` 范围下出现）。 */
  shared: boolean;
  description: string;
  updatedAt: string;
}

export interface Domain {
  id: string;
  name: string;
  description: string;
  subdomains: number;
  assets: number;
}

export interface DomainRecommendation {
  id: string;
  name: string;
  description: string;
  assets: number;
}

const hoursAgoIso = (hours: number): string => new Date(Date.now() - hours * 3600_000).toISOString();

/** 横幅轮播里的域卡片（资产数来自原版采集）。 */
const BANNER_DOMAINS: Domain[] = [
  {
    id: 'domain-sales',
    name: 'Sales',
    description: 'Customer, order and revenue data for the sales organization.',
    subdomains: 4,
    assets: 48,
  },
  {
    id: 'domain-marketing',
    name: 'Marketing',
    description: 'Campaign, spend and lead data for marketing teams.',
    subdomains: 2,
    assets: 25,
  },
  {
    id: 'domain-finance',
    name: 'Finance',
    description: 'Billing, budget and financial close data.',
    subdomains: 3,
    assets: 17,
  },
  {
    id: 'domain-hr',
    name: 'Human Resources',
    description: 'Employee, headcount and recruiting data.',
    subdomains: 2,
    assets: 34,
  },
];

/** `Browse by domain` 分区里的域。General 是原版采集到的卡片，其余域是为了 `View all` 补的。 */
const WORKSPACE_DOMAINS: Domain[] = [
  {
    id: 'domain-general',
    name: 'General',
    description: 'The Databricks-managed default domain',
    subdomains: 0,
    assets: 0,
  },
  ...BANNER_DOMAINS,
  {
    id: 'domain-operations',
    name: 'Operations',
    description: 'Supply chain, logistics and service delivery data.',
    subdomains: 3,
    assets: 21,
  },
  {
    id: 'domain-legal',
    name: 'Legal and Compliance',
    description: 'Contracts, audits and regulatory records.',
    subdomains: 1,
    assets: 12,
  },
];

const RECOMMENDATION_SEED: DomainRecommendation[] = [
  {
    id: 'rec-finance',
    name: 'Finance',
    description: 'Billing, budget and financial close tables grouped by business area.',
    assets: 0,
  },
  {
    id: 'rec-people',
    name: 'People',
    description: 'Employee, recruiting and org structure tables grouped by business area.',
    assets: 0,
  },
  {
    id: 'rec-sales',
    name: 'Sales',
    description: 'Customer, order and pipeline tables grouped by business area.',
    assets: 0,
  },
  {
    id: 'rec-marketing',
    name: 'Marketing',
    description: 'Campaign, spend and lead tables grouped by business area.',
    assets: 0,
  },
  {
    id: 'rec-procurement',
    name: 'Procurement',
    description: 'Supplier, purchase order and contract tables grouped by business area.',
    assets: 0,
  },
  {
    id: 'rec-supply-chain',
    name: 'Supply Chain',
    description: 'Inventory, shipment and warehouse tables grouped by business area.',
    assets: 0,
  },
  {
    id: 'rec-operations',
    name: 'Operations',
    description: 'Service delivery and logistics tables grouped by business area.',
    assets: 0,
  },
  {
    id: 'rec-legal',
    name: 'Legal and Compliance',
    description: 'Contracts, audits and regulatory tables grouped by business area.',
    assets: 0,
  },
];

interface AssetSeed {
  name: string;
  type: AssetType;
  location: string;
  owner: string;
  domain: string;
  certified?: boolean;
  deprecated?: boolean;
  /** 来自其它工作区，只在 `All workspaces` 范围下出现。 */
  shared?: boolean;
  description: string;
  ageHours: number;
}

const ASSET_SEED: AssetSeed[] = [
  {
    name: 'customers',
    type: 'Table',
    location: 'main.sales.customers',
    owner: 'you@example.com',
    domain: 'Sales',
    certified: true,
    description: 'One row per customer with lifecycle stage and account owner.',
    ageHours: 6,
  },
  {
    name: 'orders',
    type: 'Table',
    location: 'main.sales.orders',
    owner: 'you@example.com',
    domain: 'Sales',
    certified: true,
    description: 'One row per order with amount, status and fulfilment dates.',
    ageHours: 6,
  },
  {
    name: 'daily_sales_report',
    type: 'Dashboard',
    location: '/Workspace/Users/you@example.com/daily_sales_report',
    owner: 'you@example.com',
    domain: 'Sales',
    description: 'Daily revenue and pipeline dashboard for the sales team.',
    ageHours: 24,
  },
  {
    name: 'churn_model',
    type: 'Notebook',
    location: '/Workspace/Shared/ml/churn_model',
    owner: 'ml-platform@example.com',
    domain: 'People',
    shared: true,
    description: 'Trains and evaluates the customer churn model.',
    ageHours: 48,
  },
  {
    name: 'etl_load_customers',
    type: 'Job',
    location: '/Workspace/Users/data-eng@example.com/etl_load_customers',
    owner: 'data-eng@example.com',
    domain: 'Sales',
    description: 'Nightly job that loads the customer dimension from the CRM.',
    ageHours: 12,
  },
  {
    name: 'stock_alerts',
    type: 'Alert',
    location: 'main.ops.alerts',
    owner: 'ops@example.com',
    domain: 'Operations',
    description: 'Alerts when a tracked product falls below its reorder threshold.',
    ageHours: 72,
  },
  {
    name: 'invoice_history',
    type: 'Table',
    location: 'main.finance.invoice_history',
    owner: 'finance@example.com',
    domain: 'Finance',
    certified: true,
    description: 'Issued invoices with payment status and settlement dates.',
    ageHours: 18,
  },
  {
    name: 'budget_plan',
    type: 'Dashboard',
    location: '/Workspace/Users/finance@example.com/budget_plan',
    owner: 'finance@example.com',
    domain: 'Finance',
    description: 'Budget versus actual dashboard by cost centre.',
    ageHours: 96,
  },
  {
    name: 'crm_connector',
    type: 'Connection',
    location: '/Workspace/Users/you@example.com/crm_connector',
    owner: 'you@example.com',
    domain: 'General',
    description: 'Connection to the CRM system used by the ingestion pipelines.',
    ageHours: 120,
  },
  {
    name: 'support_app',
    type: 'App',
    location: '/Workspace/Users/support@example.com/support_app',
    owner: 'support@example.com',
    domain: 'Operations',
    description: 'Bundles the support dashboards and notebooks into one app.',
    ageHours: 144,
  },
  {
    name: 'product_catalog',
    type: 'Table',
    location: 'main.marketing.product_catalog',
    owner: 'marketing@example.com',
    domain: 'Marketing',
    description: 'Product catalogue with attributes and merchandising tags.',
    ageHours: 30,
  },
  {
    name: 'campaign_metrics',
    type: 'Notebook',
    location: '/Workspace/Users/marketing@example.com/campaign_metrics',
    owner: 'marketing@example.com',
    domain: 'Marketing',
    shared: true,
    description: 'Builds the campaign metrics mart used by the marketing dashboards.',
    ageHours: 60,
  },
  {
    name: 'supplier_orders',
    type: 'Table',
    location: 'main.procurement.supplier_orders',
    owner: 'procurement@example.com',
    domain: 'Procurement',
    description: 'Purchase orders raised against each supplier.',
    ageHours: 84,
  },
  {
    name: 'warehouse_pickups',
    type: 'Table',
    location: 'main.ops.warehouse_pickups',
    owner: 'ops@example.com',
    domain: 'Supply Chain',
    description: 'Pickup events per warehouse and delivery window.',
    ageHours: 108,
  },
  {
    name: 'compliance_review',
    type: 'Job',
    location: '/Workspace/Users/governance@example.com/compliance_review',
    owner: 'governance@example.com',
    domain: 'Legal and Compliance',
    description: 'Collects evidence for the quarterly compliance review.',
    ageHours: 132,
  },
  {
    name: 'hr_headcount',
    type: 'Table',
    location: 'main.people.hr_headcount',
    owner: 'people@example.com',
    domain: 'People',
    description: 'Headcount by department, level and location.',
    ageHours: 40,
  },
  {
    name: 'onboarding_checklist',
    type: 'Page',
    location: '/Workspace/Users/people@example.com/onboarding_checklist',
    owner: 'people@example.com',
    domain: 'People',
    description: 'Shared onboarding checklist for new joiners.',
    ageHours: 156,
  },
  {
    name: 'revenue_forecast',
    type: 'Notebook',
    location: '/Workspace/Users/finance@example.com/revenue_forecast',
    owner: 'finance@example.com',
    domain: 'Finance',
    shared: true,
    description: 'Revenue forecast scenarios for the next four quarters.',
    ageHours: 180,
  },
  {
    name: 'ad_spend',
    type: 'Table',
    location: 'main.marketing.ad_spend',
    owner: 'marketing@example.com',
    domain: 'Marketing',
    deprecated: true,
    description: 'Daily ad spend per channel. Superseded by campaign_metrics.',
    ageHours: 204,
  },
  {
    name: 'nps_survey',
    type: 'Page',
    location: '/Workspace/Users/support@example.com/nps_survey',
    owner: 'support@example.com',
    domain: 'Operations',
    description: 'Net promoter score survey results and free-text feedback.',
    ageHours: 228,
  },
  {
    name: 'returns_processing',
    type: 'Job',
    location: '/Workspace/Users/ops@example.com/returns_processing',
    owner: 'ops@example.com',
    domain: 'Operations',
    description: 'Processes product returns and updates the inventory delta.',
    ageHours: 252,
  },
  {
    name: 'legacy_sales_view',
    type: 'Table',
    location: 'main.sales.legacy_sales_view',
    owner: 'sales-ops@example.com',
    domain: 'Sales',
    deprecated: true,
    description: 'Legacy flattened sales view. Use main.sales.orders instead.',
    ageHours: 276,
  },
];

const buildAssets = (): Asset[] =>
  ASSET_SEED.map((row, index) => ({
    id: `asset-${index + 1}`,
    name: row.name,
    type: row.type,
    location: row.location,
    owner: row.owner,
    domain: row.domain,
    certified: row.certified ?? false,
    deprecated: row.deprecated ?? false,
    shared: row.shared ?? false,
    description: row.description,
    updatedAt: hoursAgoIso(row.ageHours),
  }));

export interface DiscoverState {
  assets: Asset[];
  /** 横幅轮播用的域卡片（资产数来自原版采集）。 */
  bannerDomains: Domain[];
  /** `Browse by domain` 分区里的域。 */
  domains: Domain[];
  recommendations: DomainRecommendation[];
  /** 已经 `Create` 过的 Genie 推荐域 id。 */
  createdRecommendations: string[];
  /** 新建一个域（横幅上的 `Create domains`）。 */
  createDomain: (input: { name: string; description: string }) => void;
  /** 采纳一个 Genie 推荐域。 */
  createRecommendation: (id: string) => void;
}

let domainCounter = 0;

/**
 * 新建的域插在 `General` 之后，保证 `Browse by domain` 分区默认展示的那张卡片
 * 始终是原版采集到的 General。
 */
const insertDomain = (domains: Domain[], domain: Domain): Domain[] => {
  const generalIndex = domains.findIndex((item) => item.name === 'General');
  if (generalIndex < 0) return [...domains, domain];
  return [...domains.slice(0, generalIndex + 1), domain, ...domains.slice(generalIndex + 1)];
};

export const useDiscoverStore = create<DiscoverState>((set) => ({
  assets: buildAssets(),
  bannerDomains: BANNER_DOMAINS,
  domains: WORKSPACE_DOMAINS,
  recommendations: RECOMMENDATION_SEED,
  createdRecommendations: [],

  createDomain: (input) =>
    set((state) => ({
      domains: insertDomain(state.domains, {
        id: `domain-custom-${(domainCounter += 1)}`,
        name: input.name,
        description: input.description || 'Domain created in this workspace.',
        subdomains: 0,
        assets: 0,
      }),
    })),

  createRecommendation: (id) =>
    set((state) => {
      if (state.createdRecommendations.includes(id)) return { createdRecommendations: state.createdRecommendations };
      const recommendation = state.recommendations.find((item) => item.id === id);
      if (!recommendation) return { createdRecommendations: state.createdRecommendations };
      return {
        createdRecommendations: [...state.createdRecommendations, id],
        domains: insertDomain(state.domains, {
          id: `domain-rec-${(domainCounter += 1)}`,
          name: recommendation.name,
          description: recommendation.description,
          subdomains: 0,
          assets: recommendation.assets,
        }),
      };
    }),
}));

/** 左侧筛选面板 Type 分组里的类型（原版采集）。 */
export const FILTER_TYPES = [
  'Table',
  'Notebook',
  'Job',
  'Alert',
  'App',
  'Connection',
  'Dashboard',
] as const;

/** `More types` 下拉里的类型。 */
export const MORE_TYPES: Array<{ label: string; value: AssetType }> = [
  { label: 'Alerts', value: 'Alert' },
  { label: 'Apps', value: 'App' },
  { label: 'Connections', value: 'Connection' },
];
