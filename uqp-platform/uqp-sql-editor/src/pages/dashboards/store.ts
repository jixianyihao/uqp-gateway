/**
 * Dashboards 页的 mock 数据与本地状态。
 *
 * 原版工作区里没有仪表板数据（见 `.refs/dashboards.md`），所以这里的 18 个仪表板都是按
 * 原版页面上出现过的筛选项（Location / Status / Popular / Last Modified / Domains）
 * 补齐的 mock。Domains 只有一个 `General` —— 与原版采集到的 `Search 1 Domains` 一致。
 */

import { create } from 'zustand';
import { CURRENT_USER } from '../../store/seed';

export interface DashboardRow {
  id: string;
  name: string;
  description: string;
  /** 工作区里的位置，例如 `Workspace / Sales`。 */
  location: string;
  owner: string;
  /** ISO 时间；卡片里显示相对时间。 */
  modifiedAt: string;
  createdAt: string;
  domain: string;
  certified: boolean;
  deprecated: boolean;
  favorite: boolean;
  sharedWithMe: boolean;
  popular: boolean;
  views: number;
  tags: string[];
}

/** 原版左侧筛选面板的 Domains 分组里只有一个域。 */
export const DASHBOARD_DOMAINS = ['General'];

interface DashboardSeed {
  name: string;
  description: string;
  location: string;
  owner: string;
  /** 距今多少小时修改过。 */
  ageHours: number;
  createdDays: number;
  certified?: boolean;
  deprecated?: boolean;
  favorite?: boolean;
  sharedWithMe?: boolean;
  popular?: boolean;
  views: number;
  tags: string[];
}

const DASHBOARD_SEEDS: DashboardSeed[] = [
  {
    name: 'Revenue Overview',
    description: 'Bookings, pipeline and revenue movement for the current quarter.',
    location: 'Workspace / Sales',
    owner: CURRENT_USER.email,
    ageHours: 2,
    createdDays: 120,
    certified: true,
    favorite: true,
    popular: true,
    views: 1240,
    tags: ['revenue', 'exec'],
  },
  {
    name: 'Daily Pipeline Health',
    description: 'Pipeline coverage and stage velocity refreshed every morning.',
    location: 'Workspace / Sales',
    owner: CURRENT_USER.email,
    ageHours: 30,
    createdDays: 64,
    popular: true,
    views: 860,
    tags: ['pipeline'],
  },
  {
    name: 'Churn Watchlist',
    description: 'Accounts with declining usage and at-risk renewals.',
    location: 'Workspace / Customer Success',
    owner: CURRENT_USER.email,
    ageHours: 200,
    createdDays: 210,
    views: 412,
    tags: ['churn', 'customers'],
  },
  {
    name: 'Inventory Turnover',
    description: 'Stock rotation by warehouse, category and age band.',
    location: 'Workspace / Operations',
    owner: 'ops@example.com',
    ageHours: 5,
    createdDays: 88,
    popular: true,
    views: 733,
    tags: ['inventory', 'supply'],
  },
  {
    name: 'Marketing Attribution',
    description: 'Multi-touch attribution across paid and organic channels.',
    location: 'Workspace / Marketing',
    owner: 'growth@example.com',
    ageHours: 72,
    createdDays: 176,
    certified: true,
    views: 655,
    tags: ['attribution', 'marketing'],
  },
  {
    name: 'Cash Flow Forecast',
    description: 'Thirteen week cash projection with committed and forecast lines.',
    location: 'Workspace / Finance',
    owner: 'finance@example.com',
    ageHours: 340,
    createdDays: 320,
    certified: true,
    views: 588,
    tags: ['cash', 'finance'],
  },
  {
    name: 'Logistics SLA Tracker',
    description: 'On-time delivery against contract by lane and carrier.',
    location: 'Workspace / Operations',
    owner: 'ops@example.com',
    ageHours: 18,
    createdDays: 140,
    views: 297,
    tags: ['logistics', 'sla'],
  },
  {
    name: 'Support Queue Health',
    description: 'Backlog, first response time and escalation volume.',
    location: 'Workspace / Customer Success',
    owner: 'support@example.com',
    ageHours: 96,
    createdDays: 260,
    favorite: true,
    sharedWithMe: true,
    views: 344,
    tags: ['support'],
  },
  {
    name: 'Product Usage Deep Dive',
    description: 'Feature adoption and time-to-value for every workspace.',
    location: 'Workspace / Product',
    owner: CURRENT_USER.email,
    ageHours: 400,
    createdDays: 410,
    views: 921,
    tags: ['usage', 'product'],
  },
  {
    name: 'Ad Spend Efficiency',
    description: 'Spend, reach and conversion efficiency by campaign.',
    location: 'Workspace / Marketing',
    owner: 'growth@example.com',
    ageHours: 12,
    createdDays: 72,
    popular: true,
    views: 1043,
    tags: ['ads', 'marketing'],
  },
  {
    name: 'Headcount Plan vs Actual',
    description: 'Plan versus actual headcount by team and month.',
    location: 'Workspace / People',
    owner: 'people@example.com',
    ageHours: 260,
    createdDays: 300,
    deprecated: true,
    views: 189,
    tags: ['headcount'],
  },
  {
    name: 'Data Quality Scorecard',
    description: 'Freshness, completeness and documentation scores per domain.',
    location: 'Workspace / Data',
    owner: CURRENT_USER.email,
    ageHours: 8,
    createdDays: 54,
    certified: true,
    popular: true,
    views: 762,
    tags: ['quality', 'data'],
  },
  {
    name: 'Subscription Cohorts',
    description: 'Retention and expansion revenue by subscription cohort.',
    location: 'Workspace / Product',
    owner: 'product@example.com',
    ageHours: 520,
    createdDays: 520,
    views: 476,
    tags: ['retention', 'cohorts'],
  },
  {
    name: 'Regulatory Filing Tracker',
    description: 'Filing status, deadlines and outstanding sign-offs.',
    location: 'Workspace / Finance',
    owner: 'finance@example.com',
    ageHours: 150,
    createdDays: 190,
    views: 231,
    tags: ['compliance'],
  },
  {
    name: 'Warehouse Cost Explorer',
    description: 'Compute spend by workspace, job and warehouse size.',
    location: 'Workspace / Data',
    owner: CURRENT_USER.email,
    ageHours: 44,
    createdDays: 96,
    sharedWithMe: true,
    views: 618,
    tags: ['cost', 'compute'],
  },
  {
    name: 'NPS Trend Explorer',
    description: 'Net promoter score by segment with response volume.',
    location: 'Workspace / Customer Success',
    owner: 'support@example.com',
    ageHours: 640,
    createdDays: 640,
    views: 402,
    tags: ['nps'],
  },
  {
    name: 'Pricing Sensitivity Lab',
    description: 'Revenue impact of price changes across tiers and regions.',
    location: 'Workspace / Product',
    owner: 'product@example.com',
    ageHours: 20,
    createdDays: 34,
    favorite: true,
    views: 354,
    tags: ['pricing'],
  },
  {
    name: 'Partner Channel Performance',
    description: 'Pipeline and revenue sourced through each partner channel.',
    location: 'Workspace / Marketing',
    owner: 'growth@example.com',
    ageHours: 110,
    createdDays: 148,
    sharedWithMe: true,
    views: 267,
    tags: ['partners', 'marketing'],
  },
];

const hoursAgoIso = (hours: number): string => new Date(Date.now() - hours * 3_600_000).toISOString();
const daysAgoIso = (days: number): string => new Date(Date.now() - days * 86_400_000).toISOString();

const slug = (value: string): string =>
  value
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, '-')
    .replace(/(^-|-$)/g, '');

const buildDashboards = (): DashboardRow[] =>
  DASHBOARD_SEEDS.map((seed, index) => ({
    id: `dashboard-${index + 1}-${slug(seed.name)}`,
    name: seed.name,
    description: seed.description,
    location: seed.location,
    owner: seed.owner,
    modifiedAt: hoursAgoIso(seed.ageHours),
    createdAt: daysAgoIso(seed.createdDays),
    domain: DASHBOARD_DOMAINS[0],
    certified: seed.certified ?? false,
    deprecated: seed.deprecated ?? false,
    favorite: seed.favorite ?? false,
    sharedWithMe: seed.sharedWithMe ?? false,
    popular: seed.popular ?? false,
    views: seed.views,
    tags: seed.tags,
  }));

export interface DashboardsState {
  dashboards: DashboardRow[];
  /** 新建一个仪表板，插到列表最前面。 */
  createDashboard: (name: string) => void;
}

export const useDashboardsStore = create<DashboardsState>((set) => ({
  dashboards: buildDashboards(),
  createDashboard: (name) =>
    set((state) => ({
      dashboards: [
        {
          id: `dashboard-new-${slug(name)}-${state.dashboards.length + 1}`,
          name,
          description: 'Newly created dashboard.',
          location: 'Workspace / Data',
          owner: CURRENT_USER.email,
          modifiedAt: new Date().toISOString(),
          createdAt: new Date().toISOString(),
          domain: DASHBOARD_DOMAINS[0],
          certified: false,
          deprecated: false,
          favorite: false,
          sharedWithMe: false,
          popular: false,
          views: 0,
          tags: [],
        },
        ...state.dashboards,
      ],
    })),
}));
