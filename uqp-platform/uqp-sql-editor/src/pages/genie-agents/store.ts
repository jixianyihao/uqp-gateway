/**
 * Genie Agents 页（`/genie`）的 mock 数据与本地状态。
 *
 * 第一行来自对原版页面的采集（`.refs/genie.md`）：名称、描述、18 小时前的修改时间、
 * `Databricks Workspace Service Principal` 这个 owner，以及空的 Tags 列。
 * 其余行、以及每行的域、标签、认证/弃用/共享/热门标记，都是按同样形态补齐的 mock，
 * 目的是让搜索、过滤片、左侧筛选面板、排序、视图切换与 Select columns 都能真的生效。
 */

import { create } from 'zustand';

export interface GenieAgent {
  id: string;
  name: string;
  description: string;
  /** ISO 时间；表格里用相对时间展示。 */
  modifiedAt: string;
  owner: string;
  tags: string[];
  domain: string;
  /** 工作区里的存放位置，供左侧筛选面板的 Location 输入框过滤。 */
  location: string;
  certified: boolean;
  deprecated: boolean;
  sharedWithMe: boolean;
  popular: boolean;
  /** 是否出现在「Suggested」分区。 */
  suggested: boolean;
  favorite: boolean;
  /** 被提问次数，用于 Relevance 排序。 */
  questionCount: number;
}

interface GenieSeed {
  name: string;
  description: string;
  /** 距今多少小时。 */
  ageHours: number;
  owner: string;
  domain: string;
  location: string;
  tags: string[];
  questionCount: number;
  certified?: boolean;
  deprecated?: boolean;
  shared?: boolean;
  popular?: boolean;
  suggested?: boolean;
  favorite?: boolean;
}

const SEED_AGENTS: GenieSeed[] = [
  {
    name: 'Bakehouse Sales Starter Space',
    description:
      'Welcome to AI/BI Genie, powered by the fictional bakery sales and inventory data. Here, you can ask natural language questions to uncover insights, review trends, and anal…',
    ageHours: 18,
    owner: 'Databricks Workspace Service Principal',
    domain: 'Sales',
    location: '/Shared/Genie Spaces',
    tags: [],
    questionCount: 128,
    popular: true,
    suggested: true,
  },
  {
    name: 'Retail Margin Explorer',
    description:
      'Ask about franchise profitability, product mix and top-selling items, then drill into the underlying transactions for any period you choose.',
    ageHours: 30,
    owner: 'retail_analytics',
    domain: 'Sales',
    location: '/Shared/Genie Spaces',
    tags: ['retail', 'margin'],
    questionCount: 96,
    certified: true,
    suggested: true,
  },
  {
    name: 'Inventory Turns Agent',
    description:
      'Track stock levels, turnover and reorder points for every warehouse, with plain-language answers about what needs attention this week.',
    ageHours: 52,
    owner: 'you@example.com',
    domain: 'Operations',
    location: '/Users/you@example.com/Genie Spaces',
    tags: ['inventory'],
    questionCount: 143,
    popular: true,
    suggested: true,
  },
  {
    name: 'Finance Close Companion',
    description:
      'Reconcile the monthly close checklist, surface unusual journal entries and summarize the variance drivers across the general ledger.',
    ageHours: 76,
    owner: 'finance_ops',
    domain: 'Finance',
    location: '/Shared/Genie Spaces',
    tags: ['finance', 'close'],
    questionCount: 61,
    certified: true,
    suggested: true,
  },
  {
    name: 'Marketing Campaign Insights',
    description:
      'Compare campaign spend, impressions and conversions across channels, and get a plain-language read on which campaigns are paying off.',
    ageHours: 96,
    owner: 'marketing_ops',
    domain: 'Marketing',
    location: '/Shared/Genie Spaces',
    tags: ['marketing'],
    questionCount: 48,
    suggested: true,
  },
  {
    name: 'Support Ticket Triage',
    description:
      'Summarize open support tickets by topic and urgency, and suggest the next action for the queue based on recent resolution times.',
    ageHours: 120,
    owner: 'you@example.com',
    domain: 'Operations',
    location: '/Users/you@example.com/Genie Spaces',
    tags: ['support'],
    questionCount: 35,
    shared: true,
  },
  {
    name: 'Customer Churn Signals',
    description:
      'Look for churn signals in the customer table, compare them with prior periods and explain what changed for the highest risk accounts.',
    ageHours: 150,
    owner: 'analytics_engineering',
    domain: 'Sales',
    location: '/Shared/Genie Spaces',
    tags: ['churn', 'retail'],
    questionCount: 87,
    popular: true,
  },
  {
    name: 'Supplier Spend Watch',
    description:
      'Watch supplier spend against contracted rates, highlight unusual invoices and summarize the categories that moved most this month.',
    ageHours: 190,
    owner: 'finance_ops',
    domain: 'Finance',
    location: '/Shared/Genie Spaces',
    tags: ['spend'],
    questionCount: 12,
    deprecated: true,
  },
  {
    name: 'Website Funnel Assistant',
    description:
      'Trace the marketing funnel from visit to signup, identify the biggest drop-off step and describe how it changed week over week.',
    ageHours: 240,
    owner: 'marketing_ops',
    domain: 'Marketing',
    location: '/Shared/Genie Spaces',
    tags: ['funnel'],
    questionCount: 29,
    shared: true,
  },
  {
    name: 'Warehouse Capacity Advisor',
    description:
      'Explain cluster utilization and queue times, and spot the patterns that point to over-provisioned or under-provisioned workloads.',
    ageHours: 300,
    owner: 'platform_team',
    domain: 'Operations',
    location: '/Shared/Genie Spaces',
    tags: ['cost', 'compute'],
    questionCount: 44,
    certified: true,
  },
  {
    name: 'Bakehouse Inventory Starter Space',
    description:
      'Start exploring the fictional bakery inventory data, ask about stock movements by franchise and compare turnover against the previous season.',
    ageHours: 340,
    owner: 'Databricks Workspace Service Principal',
    domain: 'Sales',
    location: '/Shared/Genie Spaces',
    tags: ['bakehouse'],
    questionCount: 78,
    suggested: true,
  },
  {
    name: 'Product Returns Analyzer',
    description:
      'Break down returned orders by product, reason and franchise, and highlight the categories whose return rate keeps climbing.',
    ageHours: 420,
    owner: 'retail_analytics',
    domain: 'Sales',
    location: '/Shared/Genie Spaces',
    tags: ['returns'],
    questionCount: 21,
    shared: true,
  },
  {
    name: 'Cash Flow Planner',
    description:
      'Model the incoming and outgoing cash of the next quarter, and describe which receivables are most likely to slip.',
    ageHours: 480,
    owner: 'finance_ops',
    domain: 'Finance',
    location: '/Shared/Genie Spaces',
    tags: ['cashflow'],
    questionCount: 17,
    certified: true,
  },
  {
    name: 'Campaign ROI Agent',
    description:
      'Compare return on ad spend across campaigns and channels, and call out the creative and keyword patterns behind the winners.',
    ageHours: 560,
    owner: 'marketing_ops',
    domain: 'Marketing',
    location: '/Shared/Genie Spaces',
    tags: ['roi'],
    questionCount: 66,
    popular: true,
  },
  {
    name: 'Store Performance Coach',
    description:
      'Compare franchise performance against the region, and get a coaching-ready summary of the two metrics that changed the most.',
    ageHours: 640,
    owner: 'you@example.com',
    domain: 'Sales',
    location: '/Users/you@example.com/Genie Spaces',
    tags: ['stores'],
    questionCount: 55,
    favorite: true,
  },
  {
    name: 'Ticket Backlog Watch',
    description:
      'Watch the support backlog by queue and severity, and describe how the aging mix moved since the start of the week.',
    ageHours: 720,
    owner: 'analytics_engineering',
    domain: 'Operations',
    location: '/Shared/Genie Spaces',
    tags: ['support'],
    questionCount: 33,
    popular: true,
  },
  {
    name: 'Pricing Band Explorer',
    description:
      'Explore how revenue responds to pricing bands, and compare the elasticity of the top franchises.',
    ageHours: 860,
    owner: 'retail_analytics',
    domain: 'Sales',
    location: '/Shared/Genie Spaces',
    tags: ['pricing'],
    questionCount: 40,
    favorite: true,
  },
  {
    name: 'Freight Cost Tracker',
    description:
      'Track freight cost per shipment and per franchise, and summarize the lanes whose cost per order moved the most.',
    ageHours: 960,
    owner: 'logistics_team',
    domain: 'Operations',
    location: '/Shared/Genie Spaces',
    tags: ['freight'],
    questionCount: 18,
    shared: true,
  },
  {
    name: 'Loyalty Cohort Analyst',
    description:
      'Compare retention across loyalty cohorts, and describe how the newest cohort behaves compared with the first two quarters.',
    ageHours: 1100,
    owner: 'analytics_engineering',
    domain: 'Marketing',
    location: '/Shared/Genie Spaces',
    tags: ['cohort'],
    questionCount: 26,
    certified: true,
  },
  {
    name: 'Renewal Forecast Agent',
    description:
      'Forecast upcoming renewals and the revenue at risk, then explain which contracts drive the biggest swings.',
    ageHours: 1280,
    owner: 'you@example.com',
    domain: 'Finance',
    location: '/Users/you@example.com/Genie Spaces',
    tags: ['renewal'],
    questionCount: 31,
    favorite: true,
  },
  {
    name: 'Procurement Cycle Reviewer',
    description:
      'Review the procurement cycle time by category and flag the orders that have been waiting on approval the longest.',
    ageHours: 1500,
    owner: 'finance_ops',
    domain: 'Operations',
    location: '/Shared/Genie Spaces',
    tags: ['procurement'],
    questionCount: 9,
    deprecated: true,
  },
  {
    name: 'Ad Spend Optimizer',
    description:
      'Find the ad spend that never converts, and suggest where the budget could be reallocated with the largest expected effect.',
    ageHours: 1700,
    owner: 'marketing_ops',
    domain: 'Marketing',
    location: '/Shared/Genie Spaces',
    tags: ['ads'],
    questionCount: 52,
    popular: true,
  },
  {
    name: 'Stock Anomaly Detector',
    description:
      'Spot stock movements that break the usual pattern for a product, and describe what the neighbouring records look like.',
    ageHours: 1900,
    owner: 'platform_team',
    domain: 'Operations',
    location: '/Shared/Genie Spaces',
    tags: ['anomaly'],
    questionCount: 14,
  },
  {
    name: 'Credit Risk Assistant',
    description:
      'Summarize the credit exposure of the top accounts and flag the balances that grew faster than their payment history.',
    ageHours: 2100,
    owner: 'risk_team',
    domain: 'Finance',
    location: '/Shared/Genie Spaces',
    tags: ['risk'],
    questionCount: 23,
    certified: true,
  },
  {
    name: 'Regional Sales Digest',
    description:
      'Summarize how each region tracked against plan, and point at the products that carried the quarter.',
    ageHours: 2400,
    owner: 'retail_analytics',
    domain: 'Sales',
    location: '/Shared/Genie Spaces',
    tags: ['digest'],
    questionCount: 11,
    shared: true,
  },
];

const hoursAgoIso = (hours: number): string => new Date(Date.now() - hours * 3600_000).toISOString();

const buildAgents = (): GenieAgent[] =>
  SEED_AGENTS.map((seed, index) => ({
    id: `genie-${index + 1}`,
    name: seed.name,
    description: seed.description,
    modifiedAt: hoursAgoIso(seed.ageHours),
    owner: seed.owner,
    tags: seed.tags,
    domain: seed.domain,
    location: seed.location,
    certified: seed.certified ?? false,
    deprecated: seed.deprecated ?? false,
    sharedWithMe: seed.shared ?? false,
    popular: seed.popular ?? false,
    suggested: seed.suggested ?? false,
    favorite: seed.favorite ?? false,
    questionCount: seed.questionCount,
  }));

export interface GenieAgentsState {
  agents: GenieAgent[];
  toggleFavorite: (id: string) => void;
}

export const useGenieAgentsStore = create<GenieAgentsState>((set) => ({
  agents: buildAgents(),
  toggleFavorite: (id) =>
    set((state) => ({
      agents: state.agents.map((agent) => (agent.id === id ? { ...agent, favorite: !agent.favorite } : agent)),
    })),
}));

/** 左侧筛选面板的域列表。原版采集时这个工作区里是 0 个域。 */
export const GENIE_DOMAINS = ['Sales', 'Finance', 'Marketing', 'Operations', 'General'];
