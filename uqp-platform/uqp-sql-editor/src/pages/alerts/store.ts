/**
 * Alerts 页（`/sql/alerts-v2`）的 mock 数据与本地状态。
 *
 * 原版采集时该工作区没有任何告警数据，参考笔记里只有空态、标签页与过滤片被采到，
 * 表格列、行内控件与详情都没有采集到。这里的表结构（名称 / 查询 / 条件 / 状态 /
 * 所有者 / 最近触发）与全部行都是按原版形态自行设计的 mock。
 */

import { create } from 'zustand';

export type AlertStatus = 'Active' | 'Paused' | 'Triggered';

export interface AlertRow {
  id: string;
  name: string;
  /** 触发条件对应的查询片段。 */
  query: string;
  /** 触发条件的自然语言描述。 */
  condition: string;
  status: AlertStatus;
  owner: string;
  /** 最近一次触发时间；从未触发过时为 null。 */
  lastTriggeredAt: string | null;
  /** ISO 时间；表格里用相对时间展示。 */
  modifiedAt: string;
  favorite: boolean;
  sharedWithMe: boolean;
  location: string;
  /** 调度周期。 */
  schedule: string;
  /** 是否是旧版告警（`Legacy alerts` 标签页）。 */
  legacy: boolean;
}

interface AlertSeed {
  name: string;
  query: string;
  condition: string;
  status: AlertStatus;
  owner: string;
  /** 距今多少小时；null 表示从未触发。 */
  ageHours: number | null;
  /** 距今多少小时被修改。 */
  modifiedHours: number;
  schedule: string;
  favorite?: boolean;
  shared?: boolean;
  legacy?: boolean;
}

const SEED_ALERTS: AlertSeed[] = [
  {
    name: 'Daily revenue drop',
    query: 'SELECT SUM(o_totalprice) FROM samples.tpch.orders WHERE o_orderdate = current_date()',
    condition: 'Total revenue below 90% of the 7-day average',
    status: 'Active',
    owner: 'analytics_engineering',
    ageHours: 2,
    modifiedHours: 5,
    schedule: 'Every hour',
  },
  {
    name: 'Orders without shipment',
    query: 'SELECT o_orderkey FROM samples.tpch.orders WHERE o_shipdate IS NULL',
    condition: 'More than 5 open orders',
    status: 'Active',
    owner: 'you@example.com',
    ageHours: 26,
    modifiedHours: 26,
    schedule: 'Every hour',
    favorite: true,
  },
  {
    name: 'Franchise sales below target',
    query:
      'SELECT franchiseID, SUM(totalPrice) FROM samples.bakehouse.sales_transactions GROUP BY franchiseID',
    condition: 'Revenue below 90% of the monthly target',
    status: 'Triggered',
    owner: 'retail_analytics',
    ageHours: 3,
    modifiedHours: 9,
    schedule: 'Every day at 08:00',
  },
  {
    name: 'Warehouse start failures',
    query:
      "SELECT event_id FROM system.event_log WHERE name = 'cluster_start' AND error_level = 'ERROR'",
    condition: 'Any new row',
    status: 'Active',
    owner: 'platform_team',
    ageHours: 51,
    modifiedHours: 51,
    schedule: 'Every hour',
  },
  {
    name: 'Taxi trip volume anomaly',
    query:
      'SELECT COUNT(*) FROM samples.nyctaxi.trips WHERE tpep_pickup_datetime > current_timestamp() - INTERVAL 1 HOUR',
    condition: 'Hourly count below 500',
    status: 'Paused',
    owner: 'mobility_team',
    ageHours: 74,
    modifiedHours: 74,
    schedule: 'Every hour',
  },
  {
    name: 'Customer balance top-up',
    query: 'SELECT c_name, c_acctbal FROM samples.tpch.customer WHERE c_acctbal < -500',
    condition: 'New negative balance',
    status: 'Active',
    owner: 'you@example.com',
    ageHours: 96,
    modifiedHours: 96,
    schedule: 'Every day at 09:00',
    favorite: true,
  },
  {
    name: 'Supplier price increase',
    query: 'SELECT ps_supplycost FROM samples.tpch.partsupp WHERE ps_supplycost > 500',
    condition: 'Any increase over 10%',
    status: 'Triggered',
    owner: 'finance_ops',
    ageHours: 120,
    modifiedHours: 120,
    schedule: 'Every day at 07:00',
  },
  {
    name: 'Query duration regression',
    query: 'SELECT query_id FROM system.query.history WHERE duration_ms > 30000',
    condition: 'Duration over 30 seconds',
    status: 'Active',
    owner: 'analytics_engineering',
    ageHours: 150,
    modifiedHours: 150,
    schedule: 'Every hour',
    shared: true,
  },
  {
    name: 'Return rate above threshold',
    query:
      'SELECT SUM(is_returned) / COUNT(*) FROM samples.bakehouse.sales_transactions',
    condition: 'Return rate above 8%',
    status: 'Active',
    owner: 'retail_analytics',
    ageHours: 200,
    modifiedHours: 200,
    schedule: 'Every day at 06:00',
  },
  {
    name: 'Marketing spend pacing',
    query: 'SELECT SUM(spend) FROM samples.nyctaxi.fhv_monthly_zones WHERE month = current_month()',
    condition: 'Spend above the monthly budget',
    status: 'Paused',
    owner: 'marketing_ops',
    ageHours: 260,
    modifiedHours: 260,
    schedule: 'Every day at 10:00',
  },
  {
    name: 'No-show shipments',
    query:
      "SELECT COUNT(*) FROM samples.tpch.lineitem WHERE l_shipdate IS NULL AND l_commitdate < current_date() - 7",
    condition: 'Any row',
    status: 'Active',
    owner: 'logistics_team',
    ageHours: 320,
    modifiedHours: 320,
    schedule: 'Every day at 06:00',
  },
  {
    name: 'High value customer churn risk',
    query: 'SELECT count(*) FROM samples.tpch.customer WHERE c_acctbal > 9000',
    condition: 'Count drops by 10%',
    status: 'Triggered',
    owner: 'retail_analytics',
    ageHours: 400,
    modifiedHours: 400,
    schedule: 'Every day at 08:00',
    shared: true,
  },
  {
    name: 'Inventory below reorder point',
    query:
      'SELECT itemID, SUM(quantity) FROM samples.bakehouse.sales_transactions GROUP BY itemID',
    condition: 'Stock below 100 units',
    status: 'Active',
    owner: 'you@example.com',
    ageHours: 480,
    modifiedHours: 480,
    schedule: 'Every day at 05:00',
    favorite: true,
  },
  {
    name: 'Nightly ETL completion',
    query: "SELECT count(*) FROM system.query.history WHERE statement LIKE '%INSERT%'",
    condition: 'Fewer than 1 statement',
    status: 'Active',
    owner: 'platform_team',
    ageHours: 620,
    modifiedHours: 620,
    schedule: 'Every day at 04:00',
  },
  {
    name: 'Campaign underperformance',
    query: 'SELECT AVG(conversion_rate) FROM samples.nyctaxi.fhv_monthly_zones',
    condition: 'Conversion rate below 2%',
    status: 'Paused',
    owner: 'marketing_ops',
    ageHours: 760,
    modifiedHours: 760,
    schedule: 'Every day at 09:00',
  },
  {
    name: 'Order value spike',
    query: 'SELECT o_orderkey, o_totalprice FROM samples.tpch.orders WHERE o_totalprice > 500000',
    condition: 'Any order above 500k',
    status: 'Active',
    owner: 'finance_ops',
    ageHours: 900,
    modifiedHours: 900,
    schedule: 'Every hour',
  },
  {
    name: 'Nightly sales summary',
    query:
      'SELECT * FROM samples.bakehouse.sales_transactions WHERE transactionDate = current_date()',
    condition: 'Always notify',
    status: 'Active',
    owner: 'retail_analytics',
    ageHours: 40,
    modifiedHours: 40,
    schedule: 'Every day at 08:00',
    legacy: true,
  },
  {
    name: 'Customer balance report',
    query: 'SELECT c_name, c_acctbal FROM samples.tpch.customer WHERE c_acctbal < 0',
    condition: 'Every day at 08:00',
    status: 'Paused',
    owner: 'finance_ops',
    ageHours: 90,
    modifiedHours: 90,
    schedule: 'Every day at 08:00',
    legacy: true,
  },
  {
    name: 'Franchise ranking',
    query:
      'SELECT franchiseID, SUM(totalPrice) FROM samples.bakehouse.sales_transactions GROUP BY franchiseID',
    condition: 'Every Monday',
    status: 'Active',
    owner: 'retail_analytics',
    ageHours: 160,
    modifiedHours: 160,
    schedule: 'Every Monday at 09:00',
    legacy: true,
  },
  {
    name: 'Lineitem aging report',
    query: "SELECT * FROM samples.tpch.lineitem WHERE l_shipdate < current_date() - 30",
    condition: 'Every day at 09:00',
    status: 'Active',
    owner: 'platform_team',
    ageHours: 240,
    modifiedHours: 240,
    schedule: 'Every day at 09:00',
    legacy: true,
  },
  {
    name: 'Taxi zone revenue',
    query: 'SELECT zone, sum(total_amount) FROM samples.nyctaxi.trips GROUP BY zone',
    condition: 'Every hour',
    status: 'Paused',
    owner: 'mobility_team',
    ageHours: 360,
    modifiedHours: 360,
    schedule: 'Every hour',
    legacy: true,
  },
  {
    name: 'Order status digest',
    query: 'SELECT o_orderstatus, COUNT(*) FROM samples.tpch.orders GROUP BY o_orderstatus',
    condition: 'Every day at 18:00',
    status: 'Triggered',
    owner: 'analytics_engineering',
    ageHours: 520,
    modifiedHours: 520,
    schedule: 'Every day at 18:00',
    legacy: true,
  },
];

const hoursAgoIso = (hours: number): string => new Date(Date.now() - hours * 3600_000).toISOString();

const locationFor = (owner: string): string =>
  owner === 'you@example.com' ? '/Users/you@example.com/Alerts' : '/Shared/Alerts';

const buildAlerts = (): AlertRow[] =>
  SEED_ALERTS.map((seed, index) => ({
    id: `alert-${index + 1}`,
    name: seed.name,
    query: seed.query,
    condition: seed.condition,
    status: seed.status,
    owner: seed.owner,
    lastTriggeredAt: seed.ageHours === null ? null : hoursAgoIso(seed.ageHours),
    modifiedAt: hoursAgoIso(seed.modifiedHours),
    favorite: seed.favorite ?? false,
    sharedWithMe: seed.shared ?? false,
    location: locationFor(seed.owner),
    schedule: seed.schedule,
    legacy: seed.legacy ?? false,
  }));

export interface AlertsState {
  alerts: AlertRow[];
  toggleFavorite: (id: string) => void;
}

export const useAlertsStore = create<AlertsState>((set) => ({
  alerts: buildAlerts(),
  toggleFavorite: (id) =>
    set((state) => ({
      alerts: state.alerts.map((alert) => (alert.id === id ? { ...alert, favorite: !alert.favorite } : alert)),
    })),
}));

/** 左侧筛选面板与 `Status` 过滤片共用的选项。 */
export const ALERT_STATUS_OPTIONS = [
  { value: 'favorited', label: 'Favorited' },
  { value: 'shared', label: 'Shared with me' },
] as const;

export type AlertStatusFilter = (typeof ALERT_STATUS_OPTIONS)[number]['value'];
