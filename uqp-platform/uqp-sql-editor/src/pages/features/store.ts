/**
 * Features（`/feature-store`）页的 mock 数据与本地状态。
 *
 * 参考笔记采集到的是一个空工作区：只有表头 `Table name | Owner | Online stores |
 * Last written | Tags | Comment`、两个单选切换、工具行控件与空态文案，没有任何数据行。
 * 因此这里的数据、特征列表、在线存储、标签全部是自行设计的。
 */

import { create } from 'zustand';

export type FeatureKind = 'feature-table' | 'feature-view';

export type FeatureSource = 'unity-catalog' | 'hive-metastore';

export interface FeatureTableRow {
  id: string;
  /** 完整表名，如 `main.features.customer_features`。 */
  name: string;
  catalog: string;
  owner: string;
  /** 已发布的在线存储。 */
  onlineStores: string[];
  /** ISO 时间；表格用相对时间展示。 */
  lastWritten: string;
  tags: string[];
  comment: string;
  kind: FeatureKind;
  source: FeatureSource;
  /** 特征列（搜索框文案里的 "feature"）。 */
  features: string[];
}

interface FeatureSeed {
  name: string;
  catalog: string;
  owner: string;
  onlineStores: string[];
  ageDays: number;
  tags: string[];
  comment: string;
  kind: FeatureKind;
  source: FeatureSource;
  features: string[];
}

const FEATURE_SEED: FeatureSeed[] = [
  {
    name: 'main.features.customer_features',
    catalog: 'main',
    owner: 'you@example.com',
    onlineStores: ['Customer Online Store'],
    ageDays: 1,
    tags: ['customer', 'gold'],
    comment: 'Daily aggregated customer features for segmentation.',
    kind: 'feature-table',
    source: 'unity-catalog',
    features: ['customer_id', 'lifetime_value', 'churn_score', 'tenure_days'],
  },
  {
    name: 'main.features.order_history',
    catalog: 'main',
    owner: 'you@example.com',
    onlineStores: ['Orders Online Store'],
    ageDays: 2,
    tags: ['orders', 'silver'],
    comment: 'Rolling 30/90 day order aggregates.',
    kind: 'feature-table',
    source: 'unity-catalog',
    features: ['customer_id', 'orders_30d', 'revenue_90d', 'avg_basket'],
  },
  {
    name: 'main.features.product_attributes',
    catalog: 'main',
    owner: 'retail_analytics',
    onlineStores: [],
    ageDays: 4,
    tags: ['product'],
    comment: 'Static product dimension attributes.',
    kind: 'feature-table',
    source: 'unity-catalog',
    features: ['product_id', 'category', 'brand', 'unit_price'],
  },
  {
    name: 'main.features.session_features',
    catalog: 'main',
    owner: 'mobility_team',
    onlineStores: ['Sessions Online Store'],
    ageDays: 6,
    tags: ['sessions', 'realtime'],
    comment: 'Session level features for the mobility models.',
    kind: 'feature-table',
    source: 'unity-catalog',
    features: ['session_id', 'trip_count', 'duration_minutes', 'device_type'],
  },
  {
    name: 'main.features.payment_behaviour',
    catalog: 'main',
    owner: 'platform_team',
    onlineStores: [],
    ageDays: 9,
    tags: ['payments', 'risk'],
    comment: 'Payment method mix and delinquency indicators.',
    kind: 'feature-table',
    source: 'unity-catalog',
    features: ['customer_id', 'payment_failures', 'installment_ratio', 'credit_band'],
  },
  {
    name: 'main.features.shipping_features',
    catalog: 'main',
    owner: 'analytics_engineering',
    onlineStores: [],
    ageDays: 12,
    tags: ['logistics'],
    comment: 'Transit time and carrier performance features.',
    kind: 'feature-table',
    source: 'unity-catalog',
    features: ['order_id', 'transit_days', 'carrier', 'delayed_flag'],
  },
  {
    name: 'main.features.web_clickstream',
    catalog: 'main',
    owner: 'mobility_team',
    onlineStores: ['Web Online Store'],
    ageDays: 15,
    tags: ['web', 'realtime'],
    comment: 'Clickstream derived features updated every hour.',
    kind: 'feature-table',
    source: 'unity-catalog',
    features: ['visitor_id', 'page_views', 'sessions', 'campaign_touch'],
  },
  {
    name: 'main.features.support_tickets',
    catalog: 'main',
    owner: 'platform_team',
    onlineStores: [],
    ageDays: 19,
    tags: ['support'],
    comment: 'Ticket volume and sentiment features.',
    kind: 'feature-table',
    source: 'unity-catalog',
    features: ['customer_id', 'tickets_30d', 'avg_resolution_hours', 'sentiment'],
  },
  {
    name: 'main.features.store_inventory',
    catalog: 'main',
    owner: 'retail_analytics',
    onlineStores: ['Inventory Online Store'],
    ageDays: 24,
    tags: ['inventory', 'gold'],
    comment: 'Store level stock features for replenishment.',
    kind: 'feature-table',
    source: 'unity-catalog',
    features: ['store_id', 'stock_on_hand', 'days_of_supply', 'stockout_days'],
  },
  {
    name: 'main.features.clickstream_rich',
    catalog: 'main',
    owner: 'mobility_team',
    onlineStores: [],
    ageDays: 33,
    tags: ['web'],
    comment: 'Enriched clickstream features, refreshes nightly.',
    kind: 'feature-table',
    source: 'unity-catalog',
    features: ['visitor_id', 'scroll_depth', 'bounce_rate'],
  },
  {
    name: 'main.features.credit_risk_inputs',
    catalog: 'main',
    owner: 'platform_team',
    onlineStores: [],
    ageDays: 41,
    tags: ['risk'],
    comment: 'Inputs for the credit risk model.',
    kind: 'feature-table',
    source: 'unity-catalog',
    features: ['customer_id', 'utilisation', 'missed_payments'],
  },
  {
    name: 'hive_metastore.features.legacy_customer_features',
    catalog: 'hive_metastore',
    owner: 'analytics_engineering',
    onlineStores: ['Legacy Online Store'],
    ageDays: 58,
    tags: ['customer', 'legacy'],
    comment: 'Legacy customer features kept for the Hive Metastore.',
    kind: 'feature-table',
    source: 'hive-metastore',
    features: ['customer_id', 'lifetime_value', 'segment'],
  },
  {
    name: 'hive_metastore.features.legacy_order_features',
    catalog: 'hive_metastore',
    owner: 'analytics_engineering',
    onlineStores: [],
    ageDays: 74,
    tags: ['orders', 'legacy'],
    comment: 'Legacy order aggregates used by the retired pipeline.',
    kind: 'feature-table',
    source: 'hive-metastore',
    features: ['customer_id', 'orders_30d', 'revenue_90d'],
  },
  {
    name: 'main.features.customer_360_view',
    catalog: 'main',
    owner: 'you@example.com',
    onlineStores: ['Customer Online Store'],
    ageDays: 1,
    tags: ['customer', 'view'],
    comment: 'Joined view over customer, order and payment features.',
    kind: 'feature-view',
    source: 'unity-catalog',
    features: ['customer_id', 'lifetime_value', 'churn_score', 'orders_30d'],
  },
  {
    name: 'main.features.churn_features_view',
    catalog: 'main',
    owner: 'ml_platform',
    onlineStores: [],
    ageDays: 5,
    tags: ['churn', 'view'],
    comment: 'Model-ready churn feature view.',
    kind: 'feature-view',
    source: 'unity-catalog',
    features: ['customer_id', 'churn_score', 'tenure_days'],
  },
  {
    name: 'main.features.realtime_sessions_view',
    catalog: 'main',
    owner: 'mobility_team',
    onlineStores: ['Sessions Online Store'],
    ageDays: 8,
    tags: ['sessions', 'realtime', 'view'],
    comment: 'Streaming feature view over the sessions table.',
    kind: 'feature-view',
    source: 'unity-catalog',
    features: ['session_id', 'trip_count', 'duration_minutes'],
  },
  {
    name: 'main.features.demand_features_view',
    catalog: 'main',
    owner: 'retail_analytics',
    onlineStores: [],
    ageDays: 16,
    tags: ['demand', 'view'],
    comment: 'Aggregated demand features per product and day.',
    kind: 'feature-view',
    source: 'unity-catalog',
    features: ['product_id', 'units_sold_7d', 'forecast_horizon'],
  },
  {
    name: 'hive_metastore.features.legacy_churn_view',
    catalog: 'hive_metastore',
    owner: 'analytics_engineering',
    onlineStores: [],
    ageDays: 63,
    tags: ['churn', 'legacy', 'view'],
    comment: 'Legacy churn view kept for the Hive Metastore.',
    kind: 'feature-view',
    source: 'hive-metastore',
    features: ['customer_id', 'churn_score'],
  },
];

const daysAgoIso = (days: number): string => new Date(Date.now() - days * 24 * 3600_000).toISOString();

const buildFeatureTables = (): FeatureTableRow[] =>
  FEATURE_SEED.map((seed, index) => ({
    id: `feature-${index + 1}`,
    name: seed.name,
    catalog: seed.catalog,
    owner: seed.owner,
    onlineStores: seed.onlineStores,
    lastWritten: daysAgoIso(seed.ageDays),
    tags: seed.tags,
    comment: seed.comment,
    kind: seed.kind,
    source: seed.source,
    features: seed.features,
  }));

export interface FeaturesState {
  tables: FeatureTableRow[];
  /** 修改备注。 */
  updateComment: (id: string, comment: string) => void;
  deleteTable: (id: string) => void;
}

export const useFeaturesStore = create<FeaturesState>((set) => ({
  tables: buildFeatureTables(),
  updateComment: (id, comment) =>
    set((state) => ({
      tables: state.tables.map((table) => (table.id === id ? { ...table, comment } : table)),
    })),
  deleteTable: (id) => set((state) => ({ tables: state.tables.filter((table) => table.id !== id) })),
}));

/** `Catalogs` 过滤用的目录清单（来自 mock 数据，去重后排序）。 */
export const FEATURE_CATALOGS = Array.from(new Set(FEATURE_SEED.map((seed) => seed.catalog))).sort();

/** `Tag` 过滤用的标签清单（来自 mock 数据，去重后排序）。 */
export const FEATURE_TAGS = Array.from(new Set(FEATURE_SEED.flatMap((seed) => seed.tags))).sort();
