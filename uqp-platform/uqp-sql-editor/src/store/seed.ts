import type {
  HistoryEntry,
  RecentItem,
  SavedQuery,
  UserProfile,
  Warehouse,
  WorkspaceFile,
} from './types';

/** 相对当前时间往前推 n 天，返回 ISO 字符串。种子数据的时间始终保持「最近」。 */
export const daysAgo = (days: number, hours = 0, minutes = 0): string =>
  new Date(Date.now() - (days * 24 + hours) * 3600_000 - minutes * 60_000).toISOString();

export const hoursFromNow = (hours: number): string => new Date(Date.now() + hours * 3600_000).toISOString();

export const CURRENT_USER: UserProfile = {
  name: 'You',
  email: 'you@example.com',
  workspace: 'UQP Workspace',
  cloud: 'AWS',
  region: 'ap-southeast-1',
};

export const DEFAULT_CATALOG = 'samples';
export const DEFAULT_SCHEMA = 'tpch';
export const DEFAULT_WAREHOUSE_ID = 'wh-serverless-starter';

export const DEFAULT_SQL = `-- Explore the sample data
SELECT *
FROM samples.tpch.customer
LIMIT 100;
`;

export const SEED_WAREHOUSES: Warehouse[] = [
  {
    id: 'wh-serverless-starter',
    name: 'Serverless Starter Warehouse',
    kind: 'serverless',
    size: 'Serverless',
    status: 'stopped',
    autoStopMinutes: 10,
    minClusters: 1,
    maxClusters: 1,
    activeClusters: 0,
    owner: 'you@example.com',
    createdAt: daysAgo(32),
    lastStartedAt: daysAgo(1, 3),
    tags: { team: 'analytics', tier: 'starter' },
    description: 'Instantly available compute for ad hoc SQL. No cluster configuration required.',
  },
  {
    id: 'wh-shared',
    name: 'Shared SQL Warehouse',
    kind: 'pro',
    size: 'Medium',
    status: 'running',
    autoStopMinutes: 30,
    minClusters: 1,
    maxClusters: 3,
    activeClusters: 1,
    owner: 'platform_team',
    createdAt: daysAgo(120),
    lastStartedAt: daysAgo(0, 2, 15),
    tags: { team: 'platform', tier: 'shared' },
    description: 'Shared warehouse used by the BI dashboards and scheduled queries.',
  },
  {
    id: 'wh-bi',
    name: 'BI Warehouse',
    kind: 'pro',
    size: 'Small',
    status: 'stopped',
    autoStopMinutes: 15,
    minClusters: 1,
    maxClusters: 2,
    activeClusters: 0,
    owner: 'retail_analytics',
    createdAt: daysAgo(64),
    lastStartedAt: daysAgo(3, 5),
    tags: { team: 'retail', tier: 'bi' },
    description: 'Serves the executive dashboards. Sized for concurrency rather than scan volume.',
  },
  {
    id: 'wh-etl',
    name: 'ETL Warehouse',
    kind: 'classic',
    size: 'Large',
    status: 'stopped',
    autoStopMinutes: 60,
    minClusters: 1,
    maxClusters: 4,
    activeClusters: 0,
    owner: 'analytics_engineering',
    createdAt: daysAgo(210),
    lastStartedAt: daysAgo(6, 1),
    tags: { team: 'analytics', tier: 'etl' },
    description: 'Heavy scans for the nightly transformation jobs.',
  },
];

interface SeedQueryInput {
  id: string;
  name: string;
  description: string;
  sql: string;
  catalog: string;
  schema: string;
  warehouseId: string;
  owner: string;
  updatedDays: number;
  tags: string[];
  favorite: boolean;
  runCount: number;
  lastRunDays: number | null;
}

const SEED_QUERY_INPUTS: SeedQueryInput[] = [
  {
    id: 'q-top-customers',
    name: 'Top customers by revenue',
    description: 'Ranks customers by total order value across all completed orders.',
    sql: `SELECT
  c.c_name AS customer_name,
  n.n_name AS nation,
  c.c_mktsegment AS segment,
  count(o.o_orderkey) AS order_count,
  round(sum(o.o_totalprice), 2) AS total_revenue
FROM samples.tpch.orders o
JOIN samples.tpch.customer c ON o.o_custkey = c.c_custkey
JOIN samples.tpch.nation n ON c.c_nationkey = n.n_nationkey
WHERE o.o_orderstatus = 'F'
GROUP BY c.c_name, n.n_name, c.c_mktsegment
HAVING sum(o.o_totalprice) > 100000
ORDER BY total_revenue DESC
LIMIT 50;
`,
    catalog: 'samples',
    schema: 'tpch',
    warehouseId: 'wh-shared',
    owner: 'you@example.com',
    updatedDays: 1,
    tags: ['revenue', 'tpch'],
    favorite: true,
    runCount: 42,
    lastRunDays: 0,
  },
  {
    id: 'q-orders-by-status',
    name: 'Orders by status and priority',
    description: 'Distribution of orders across status and priority buckets.',
    sql: `SELECT
  o_orderstatus AS status,
  o_orderpriority AS priority,
  count(*) AS orders,
  round(avg(o_totalprice), 2) AS avg_price,
  round(sum(o_totalprice), 2) AS total_price
FROM samples.tpch.orders
GROUP BY o_orderstatus, o_orderpriority
ORDER BY status, priority;
`,
    catalog: 'samples',
    schema: 'tpch',
    warehouseId: 'wh-shared',
    owner: 'analytics_engineering',
    updatedDays: 3,
    tags: ['orders', 'tpch'],
    favorite: false,
    runCount: 18,
    lastRunDays: 2,
  },
  {
    id: 'q-taxi-daily',
    name: 'Daily taxi trips',
    description: 'Trip volume, distance and fares grouped by pickup day.',
    sql: `SELECT
  date_trunc('day', tpep_pickup_datetime) AS pickup_day,
  count(*) AS trips,
  round(sum(trip_distance), 1) AS total_distance,
  round(avg(fare_amount), 2) AS avg_fare,
  round(sum(total_amount), 2) AS revenue
FROM samples.nyctaxi.trips
GROUP BY date_trunc('day', tpep_pickup_datetime)
ORDER BY pickup_day;
`,
    catalog: 'samples',
    schema: 'nyctaxi',
    warehouseId: 'wh-bi',
    owner: 'mobility_team',
    updatedDays: 5,
    tags: ['mobility', 'daily'],
    favorite: true,
    runCount: 27,
    lastRunDays: 1,
  },
  {
    id: 'q-franchise-sales',
    name: 'Franchise sales performance',
    description: 'Revenue per franchise with the product mix that drives it.',
    sql: `SELECT
  f.name AS franchise,
  f.city AS city,
  count(t.transactionID) AS transactions,
  sum(t.quantity) AS units,
  round(sum(t.totalPrice), 2) AS revenue
FROM samples.bakehouse.sales_transactions t
JOIN samples.bakehouse.sales_franchises f ON t.franchiseID = f.franchiseID
GROUP BY f.name, f.city
ORDER BY revenue DESC;
`,
    catalog: 'samples',
    schema: 'bakehouse',
    warehouseId: 'wh-bi',
    owner: 'retail_analytics',
    updatedDays: 8,
    tags: ['retail', 'franchise'],
    favorite: false,
    runCount: 11,
    lastRunDays: 4,
  },
  {
    id: 'q-feature-drift',
    name: 'Feature drift check',
    description: 'Daily average of the model features to spot drift before training.',
    sql: `SELECT
  dt,
  feature,
  segment,
  round(avg(value), 4) AS avg_value,
  round(min(value), 4) AS min_value,
  round(max(value), 4) AS max_value,
  count(*) AS rows
FROM workspace.default.feature_daily
GROUP BY dt, feature, segment
ORDER BY dt DESC, feature;
`,
    catalog: 'workspace',
    schema: 'default',
    warehouseId: 'wh-etl',
    owner: 'you@example.com',
    updatedDays: 2,
    tags: ['ml', 'monitoring'],
    favorite: false,
    runCount: 9,
    lastRunDays: 1,
  },
  {
    id: 'q-untagged-tables',
    name: 'Tables without an owner tag',
    description: 'Governance check: tables missing the owner tag in the information schema.',
    sql: `SELECT
  table_catalog,
  table_schema,
  table_name,
  table_type
FROM system.information_schema.tables
WHERE table_schema <> 'information_schema'
ORDER BY table_catalog, table_schema, table_name;
`,
    catalog: 'system',
    schema: 'information_schema',
    warehouseId: 'wh-shared',
    owner: 'platform_team',
    updatedDays: 13,
    tags: ['governance'],
    favorite: false,
    runCount: 6,
    lastRunDays: 9,
  },
  {
    id: 'q-events-funnel',
    name: 'Event funnel by user',
    description: 'Event counts per user for the workspace event stream.',
    sql: `SELECT
  u.plan AS plan,
  e.event_type AS event_type,
  count(*) AS events,
  round(avg(length(e.payload)), 1) AS avg_payload_size
FROM workspace.default.my_events e
JOIN workspace.default.dim_users u ON e.user_id = u.user_id
WHERE u.is_active = true
GROUP BY u.plan, e.event_type
ORDER BY events DESC;
`,
    catalog: 'workspace',
    schema: 'default',
    warehouseId: 'wh-serverless-starter',
    owner: 'you@example.com',
    updatedDays: 6,
    tags: ['product', 'funnel'],
    favorite: false,
    runCount: 14,
    lastRunDays: 3,
  },
];

export const SEED_QUERIES: SavedQuery[] = SEED_QUERY_INPUTS.map((input) => ({
  id: input.id,
  name: input.name,
  description: input.description,
  sql: input.sql,
  catalog: input.catalog,
  schema: input.schema,
  warehouseId: input.warehouseId,
  owner: input.owner,
  createdAt: daysAgo(input.updatedDays + 20),
  updatedAt: daysAgo(input.updatedDays),
  tags: input.tags,
  favorite: input.favorite,
  runCount: input.runCount,
  lastRunAt: input.lastRunDays === null ? null : daysAgo(input.lastRunDays, 4),
  schedule: null,
  versions: [
    {
      id: `${input.id}-v1`,
      version: 1,
      sql: input.sql,
      savedAt: daysAgo(input.updatedDays + 20),
      author: input.owner,
      comment: 'Initial version',
    },
    {
      id: `${input.id}-v2`,
      version: 2,
      sql: input.sql,
      savedAt: daysAgo(input.updatedDays),
      author: input.owner,
      comment: 'Adjusted filters and output columns',
    },
  ],
}));

export const SEED_HISTORY: HistoryEntry[] = [
  {
    id: 'h-1',
    queryId: 'q-top-customers',
    name: 'Top customers by revenue',
    sql: SEED_QUERIES[0].sql,
    catalog: 'samples',
    schema: 'tpch',
    warehouseId: 'wh-shared',
    user: 'you@example.com',
    startedAt: daysAgo(0, 1, 12),
    durationMs: 1340,
    status: 'success',
    rowCount: 50,
    errorMessage: null,
    source: 'sql-editor',
    statementCount: 1,
  },
  {
    id: 'h-2',
    queryId: 'q-taxi-daily',
    name: 'Daily taxi trips',
    sql: SEED_QUERIES[2].sql,
    catalog: 'samples',
    schema: 'nyctaxi',
    warehouseId: 'wh-bi',
    user: 'you@example.com',
    startedAt: daysAgo(0, 4, 40),
    durationMs: 2210,
    status: 'success',
    rowCount: 30,
    errorMessage: null,
    source: 'sql-editor',
    statementCount: 1,
  },
  {
    id: 'h-3',
    queryId: null,
    name: 'Untitled query',
    sql: 'SELECT c_name, c_acctbal FROM samples.tpch.customer WHERE c_mktsegment = \'AUTOMOBILE\' ORDER BY c_acctbal DESC;',
    catalog: 'samples',
    schema: 'tpch',
    warehouseId: 'wh-serverless-starter',
    user: 'you@example.com',
    startedAt: daysAgo(1, 2, 5),
    durationMs: 820,
    status: 'success',
    rowCount: 214,
    errorMessage: null,
    source: 'sql-editor',
    statementCount: 1,
  },
  {
    id: 'h-4',
    queryId: null,
    name: 'Untitled query',
    sql: "SELECT o_orderkey, o_totalprice, o_shipdate FROM samples.tpch.orders WHERE o_orderdate > '2024-01-01' LIMIT 10;",
    catalog: 'samples',
    schema: 'tpch',
    warehouseId: 'wh-serverless-starter',
    user: 'you@example.com',
    startedAt: daysAgo(1, 6, 30),
    durationMs: 410,
    status: 'failed',
    rowCount: 0,
    errorMessage: '[UNRESOLVED_COLUMN] A column or function parameter with name `o_shipdate` cannot be resolved.',
    source: 'sql-editor',
    statementCount: 1,
  },
  {
    id: 'h-5',
    queryId: 'q-orders-by-status',
    name: 'Orders by status and priority',
    sql: SEED_QUERIES[1].sql,
    catalog: 'samples',
    schema: 'tpch',
    warehouseId: 'wh-shared',
    user: 'analytics_engineering',
    startedAt: daysAgo(2, 3, 10),
    durationMs: 980,
    status: 'success',
    rowCount: 15,
    errorMessage: null,
    source: 'scheduled',
    statementCount: 1,
  },
  {
    id: 'h-6',
    queryId: 'q-feature-drift',
    name: 'Feature drift check',
    sql: SEED_QUERIES[4].sql,
    catalog: 'workspace',
    schema: 'default',
    warehouseId: 'wh-etl',
    user: 'you@example.com',
    startedAt: daysAgo(3, 5, 45),
    durationMs: 3120,
    status: 'success',
    rowCount: 90,
    errorMessage: null,
    source: 'scheduled',
    statementCount: 1,
  },
  {
    id: 'h-7',
    queryId: 'q-franchise-sales',
    name: 'Franchise sales performance',
    sql: SEED_QUERIES[3].sql,
    catalog: 'samples',
    schema: 'bakehouse',
    warehouseId: 'wh-bi',
    user: 'retail_analytics',
    startedAt: daysAgo(4, 1, 20),
    durationMs: 1650,
    status: 'success',
    rowCount: 48,
    errorMessage: null,
    source: 'api',
    statementCount: 1,
  },
  {
    id: 'h-8',
    queryId: null,
    name: 'Untitled query',
    sql: 'SELECT * FROM samples.tpch.lineitem;',
    catalog: 'samples',
    schema: 'tpch',
    warehouseId: 'wh-etl',
    user: 'you@example.com',
    startedAt: daysAgo(5, 2, 55),
    durationMs: 640,
    status: 'cancelled',
    rowCount: 0,
    errorMessage: '[CANCELLED] The query was cancelled.',
    source: 'sql-editor',
    statementCount: 1,
  },
];

export const SEED_FILES: WorkspaceFile[] = [
  {
    id: 'f-shared',
    name: 'Shared',
    type: 'folder',
    parentId: null,
    path: '/Shared',
    owner: 'platform_team',
    updatedAt: daysAgo(2),
    size: null,
    queryId: null,
  },
  {
    id: 'f-users',
    name: 'Users',
    type: 'folder',
    parentId: null,
    path: '/Users',
    owner: 'platform_team',
    updatedAt: daysAgo(1),
    size: null,
    queryId: null,
  },
  {
    id: 'f-you',
    name: 'you@example.com',
    type: 'folder',
    parentId: 'f-users',
    path: '/Users/you@example.com',
    owner: 'you@example.com',
    updatedAt: daysAgo(0, 5),
    size: null,
    queryId: null,
  },
  {
    id: 'f-you-queries',
    name: 'Queries',
    type: 'folder',
    parentId: 'f-you',
    path: '/Users/you@example.com/Queries',
    owner: 'you@example.com',
    updatedAt: daysAgo(0, 5),
    size: null,
    queryId: null,
  },
  {
    id: 'f-you-dashboards',
    name: 'Dashboards',
    type: 'folder',
    parentId: 'f-you',
    path: '/Users/you@example.com/Dashboards',
    owner: 'you@example.com',
    updatedAt: daysAgo(7),
    size: null,
    queryId: null,
  },
  {
    id: 'f-shared-analytics',
    name: 'Analytics',
    type: 'folder',
    parentId: 'f-shared',
    path: '/Shared/Analytics',
    owner: 'analytics_engineering',
    updatedAt: daysAgo(1),
    size: null,
    queryId: null,
  },
  {
    id: 'f-shared-retail',
    name: 'Retail',
    type: 'folder',
    parentId: 'f-shared',
    path: '/Shared/Retail',
    owner: 'retail_analytics',
    updatedAt: daysAgo(4),
    size: null,
    queryId: null,
  },
  {
    id: 'f-q-top-customers',
    name: 'Top customers by revenue',
    type: 'query',
    parentId: 'f-you-queries',
    path: '/Users/you@example.com/Queries/Top customers by revenue',
    owner: 'you@example.com',
    updatedAt: daysAgo(1),
    size: 612,
    queryId: 'q-top-customers',
  },
  {
    id: 'f-q-feature-drift',
    name: 'Feature drift check',
    type: 'query',
    parentId: 'f-you-queries',
    path: '/Users/you@example.com/Queries/Feature drift check',
    owner: 'you@example.com',
    updatedAt: daysAgo(2),
    size: 498,
    queryId: 'q-feature-drift',
  },
  {
    id: 'f-q-events-funnel',
    name: 'Event funnel by user',
    type: 'query',
    parentId: 'f-you-queries',
    path: '/Users/you@example.com/Queries/Event funnel by user',
    owner: 'you@example.com',
    updatedAt: daysAgo(6),
    size: 447,
    queryId: 'q-events-funnel',
  },
  {
    id: 'f-q-orders-status',
    name: 'Orders by status and priority',
    type: 'query',
    parentId: 'f-shared-analytics',
    path: '/Shared/Analytics/Orders by status and priority',
    owner: 'analytics_engineering',
    updatedAt: daysAgo(3),
    size: 431,
    queryId: 'q-orders-by-status',
  },
  {
    id: 'f-q-untagged',
    name: 'Tables without an owner tag',
    type: 'query',
    parentId: 'f-shared-analytics',
    path: '/Shared/Analytics/Tables without an owner tag',
    owner: 'platform_team',
    updatedAt: daysAgo(13),
    size: 318,
    queryId: 'q-untagged-tables',
  },
  {
    id: 'f-q-franchise',
    name: 'Franchise sales performance',
    type: 'query',
    parentId: 'f-shared-retail',
    path: '/Shared/Retail/Franchise sales performance',
    owner: 'retail_analytics',
    updatedAt: daysAgo(8),
    size: 456,
    queryId: 'q-franchise-sales',
  },
  {
    id: 'f-q-taxi',
    name: 'Daily taxi trips',
    type: 'query',
    parentId: 'f-shared-analytics',
    path: '/Shared/Analytics/Daily taxi trips',
    owner: 'mobility_team',
    updatedAt: daysAgo(5),
    size: 402,
    queryId: 'q-taxi-daily',
  },
  {
    id: 'f-nb-exploration',
    name: 'Customer exploration',
    type: 'notebook',
    parentId: 'f-you',
    path: '/Users/you@example.com/Customer exploration',
    owner: 'you@example.com',
    updatedAt: daysAgo(9),
    size: 18_420,
    queryId: null,
  },
  {
    id: 'f-dash-revenue',
    name: 'Revenue overview',
    type: 'dashboard',
    parentId: 'f-you-dashboards',
    path: '/Users/you@example.com/Dashboards/Revenue overview',
    owner: 'you@example.com',
    updatedAt: daysAgo(7),
    size: 9_130,
    queryId: null,
  },
  {
    id: 'f-file-readme',
    name: 'README.md',
    type: 'file',
    parentId: 'f-shared',
    path: '/Shared/README.md',
    owner: 'platform_team',
    updatedAt: daysAgo(30),
    size: 2_048,
    queryId: null,
  },
];

export const SEED_RECENTS: RecentItem[] = [
  {
    id: 'r-1',
    kind: 'query',
    refId: 'q-top-customers',
    name: 'Top customers by revenue',
    path: '/Users/you@example.com/Queries',
    openedAt: daysAgo(0, 1),
  },
  {
    id: 'r-2',
    kind: 'table',
    refId: 'samples.tpch.customer',
    name: 'customer',
    path: 'samples.tpch',
    openedAt: daysAgo(0, 3),
  },
  {
    id: 'r-3',
    kind: 'query',
    refId: 'q-taxi-daily',
    name: 'Daily taxi trips',
    path: '/Shared/Analytics',
    openedAt: daysAgo(1, 2),
  },
  {
    id: 'r-4',
    kind: 'table',
    refId: 'samples.bakehouse.sales_transactions',
    name: 'sales_transactions',
    path: 'samples.bakehouse',
    openedAt: daysAgo(2, 1),
  },
  {
    id: 'r-5',
    kind: 'notebook',
    refId: 'f-nb-exploration',
    name: 'Customer exploration',
    path: '/Users/you@example.com',
    openedAt: daysAgo(3, 4),
  },
  {
    id: 'r-6',
    kind: 'dashboard',
    refId: 'f-dash-revenue',
    name: 'Revenue overview',
    path: '/Users/you@example.com/Dashboards',
    openedAt: daysAgo(5, 2),
  },
];

export const SEED_FAVORITE_TABLES: string[] = [
  'samples.tpch.customer',
  'samples.tpch.orders',
  'samples.bakehouse.sales_transactions',
];
