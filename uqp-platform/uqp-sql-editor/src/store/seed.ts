import type {
  HistoryEntry,
  PlatformCapabilities,
  RecentItem,
  SavedQuery,
  TenantInfo,
  UserProfile,
  Warehouse,
  WorkspaceFile,
} from './types';

/** 相对当前时间往前推 n 天，返回 ISO 字符串。 */
export const daysAgo = (days: number, hours = 0, minutes = 0): string =>
  new Date(Date.now() - (days * 24 + hours) * 3600_000 - minutes * 60_000).toISOString();

export const hoursFromNow = (hours: number): string => new Date(Date.now() + hours * 3600_000).toISOString();

export const SEED_TENANTS: TenantInfo[] = [
  {
    id: 'public',
    name: '公共租户',
    vipTier: 'NONE',
    dedicatedGateway: false,
    defaultResourceGroup: 'rg_public_default',
    trinoQuota: 20,
    sparkQuota: 8,
  },
  {
    id: 'flagship',
    name: '旗舰业务线',
    vipTier: 'P0',
    dedicatedGateway: true,
    defaultResourceGroup: 'rg_flagship_default',
    trinoQuota: 60,
    sparkQuota: 24,
  },
  {
    id: 'iot',
    name: 'IOT 业务线',
    vipTier: 'P1',
    dedicatedGateway: false,
    defaultResourceGroup: 'rg_iot_default',
    trinoQuota: 30,
    sparkQuota: 12,
  },
];

export const DEFAULT_CAPABILITIES: PlatformCapabilities = {
  governance: true,
  dashboards: true,
  notebooks: true,
  jobs: true,
  lakehouseFull: true,
};

export const CURRENT_USER: UserProfile = {
  account: 'zhangsan',
  name: '张三',
  email: 'zhangsan@corp.internal',
  deptPath: '/公司/数据平台部/数据工程组',
  role: 'platform_admin',
  tenantId: 'public',
  workspace: 'UQP 统一湖仓工作台',
};

export const DEFAULT_CATALOG = 'samples';
export const DEFAULT_SCHEMA = 'tpch';
export const DEFAULT_WAREHOUSE_ID = 'ds-trino-analytic';

export const DEFAULT_SQL = `-- 快速浏览样例客户数据
SELECT *
FROM samples.tpch.customer
LIMIT 100;
`;

export const SEED_WAREHOUSES: Warehouse[] = [
  {
    id: 'ds-trino-analytic',
    cid: '10',
    engine: 'TRINO',
    name: 'Trino 湖仓分析引擎（默认）',
    kind: 'serverless',
    size: '默认路由组',
    status: 'running',
    autoStopMinutes: 30,
    minClusters: 1,
    maxClusters: 4,
    activeClusters: 2,
    owner: 'platform_admin',
    createdAt: daysAgo(120),
    lastStartedAt: daysAgo(0, 2, 15),
    tags: { 引擎: 'TRINO', 入口: '分析入口', 路由组: 'analytic_default' },
    description: '面向日常即席分析（ADHOC）与跨库表探测的 Trino 引擎，按租户资源组自动限流与路由。',
  },
  {
    id: 'ds-spark-pool',
    cid: '30',
    engine: 'SPARK',
    name: 'Spark Connect 批处理引擎',
    kind: 'pro',
    size: '弹性计算池',
    status: 'running',
    autoStopMinutes: 60,
    minClusters: 1,
    maxClusters: 3,
    activeClusters: 1,
    owner: 'platform_admin',
    createdAt: daysAgo(90),
    lastStartedAt: daysAgo(0, 4, 10),
    tags: { 引擎: 'SPARK', 代理: 'Spark Proxy', 场景: '大表扫描' },
    description: '经 Spark Proxy 转发至 Spark Connect 计算池，适合大表聚合、离线加工与特征核验。',
  },
  {
    id: 'ds-mysql-biz',
    cid: '48',
    engine: 'MYSQL',
    name: 'MySQL 业务只读库',
    kind: 'classic',
    size: '直连保护',
    status: 'running',
    autoStopMinutes: 15,
    minClusters: 1,
    maxClusters: 2,
    activeClusters: 1,
    owner: 'retail_analytics',
    createdAt: daysAgo(64),
    lastStartedAt: daysAgo(1, 5),
    tags: { 引擎: 'MYSQL', 代理: 'DB Proxy', 保护: '只读护栏' },
    description: '经 DB Proxy 托管凭据只读访问业务 MySQL，受直连库保护规则限制单次返回行数与时长。',
  },
  {
    id: 'ds-doris-bi',
    cid: '52',
    engine: 'DORIS',
    name: 'Doris 实时报表库',
    kind: 'pro',
    size: '高并发',
    status: 'stopped',
    autoStopMinutes: 30,
    minClusters: 1,
    maxClusters: 2,
    activeClusters: 0,
    owner: 'analytics_engineering',
    createdAt: daysAgo(45),
    lastStartedAt: daysAgo(3, 1),
    tags: { 引擎: 'DORIS', 代理: 'DB Proxy', 场景: '多维报表' },
    description: '适用于高并发明细与多维指标聚合查询，可配合在线入口支撑核心看板。',
  },
  {
    id: 'ds-ck-logs',
    cid: '61',
    engine: 'CLICKHOUSE',
    name: 'ClickHouse 埋点日志库',
    kind: 'classic',
    size: '宽表检索',
    status: 'stopped',
    autoStopMinutes: 20,
    minClusters: 1,
    maxClusters: 2,
    activeClusters: 0,
    owner: 'mobility_team',
    createdAt: daysAgo(30),
    lastStartedAt: daysAgo(5, 2),
    tags: { 引擎: 'CLICKHOUSE', 代理: 'DB Proxy', 场景: '日志检索' },
    description: '承接高频事件流与设备埋点检索，查询前建议按日期分区过滤。',
  },
];

interface SeedQueryInput {
  id: string;
  tenantId: string;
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
    tenantId: 'public',
    name: '高价值客户营收排行',
    description: '按已完成订单汇总客户总消费金额并取前 50 名。',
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
    warehouseId: 'ds-trino-analytic',
    owner: 'zhangsan',
    updatedDays: 1,
    tags: ['营收分析', 'tpch'],
    favorite: true,
    runCount: 42,
    lastRunDays: 0,
  },
  {
    id: 'q-orders-by-status',
    tenantId: 'public',
    name: '订单状态与优先级分布',
    description: '统计不同订单状态与优先级维度的订单量与客单价。',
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
    warehouseId: 'ds-trino-analytic',
    owner: 'analytics_engineering',
    updatedDays: 3,
    tags: ['订单分析', 'tpch'],
    favorite: false,
    runCount: 18,
    lastRunDays: 2,
  },
  {
    id: 'q-taxi-daily',
    tenantId: 'public',
    name: '每日出行订单趋势',
    description: '按天汇总出行订单量、里程、均价与总金额。',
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
    warehouseId: 'ds-doris-bi',
    owner: 'mobility_team',
    updatedDays: 5,
    tags: ['出行数据', '日报'],
    favorite: true,
    runCount: 27,
    lastRunDays: 1,
  },
  {
    id: 'q-franchise-sales',
    tenantId: 'public',
    name: '门店销售业绩汇总',
    description: '统计各城市门店的交易笔数、销量与销售额。',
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
    warehouseId: 'ds-mysql-biz',
    owner: 'retail_analytics',
    updatedDays: 8,
    tags: ['零售', '门店业绩'],
    favorite: false,
    runCount: 11,
    lastRunDays: 4,
  },
  {
    id: 'q-feature-drift',
    tenantId: 'public',
    name: '模型特征分布巡检',
    description: '按天监控核心特征均值、极值与样本量，及时识别偏移。',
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
    warehouseId: 'ds-spark-pool',
    owner: 'zhangsan',
    updatedDays: 2,
    tags: ['数据质量', '特征监控'],
    favorite: false,
    runCount: 9,
    lastRunDays: 1,
  },
  {
    id: 'q-untagged-tables',
    tenantId: 'public',
    name: '元信息表资产清点',
    description: '查询系统元信息视图，盘点各目录与库下的数据表清单。',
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
    warehouseId: 'ds-trino-analytic',
    owner: 'platform_admin',
    updatedDays: 13,
    tags: ['数据治理'],
    favorite: false,
    runCount: 6,
    lastRunDays: 9,
  },
  {
    id: 'q-events-funnel',
    tenantId: 'public',
    name: '活跃用户事件漏斗统计',
    description: '按套餐类型与事件类型统计活跃用户的事件分布。',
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
    warehouseId: 'ds-trino-analytic',
    owner: 'zhangsan',
    updatedDays: 6,
    tags: ['用户行为', '漏斗'],
    favorite: false,
    runCount: 14,
    lastRunDays: 3,
  },
];

export const SEED_QUERIES: SavedQuery[] = SEED_QUERY_INPUTS.map((input) => ({
  id: input.id,
  tenantId: input.tenantId,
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
      comment: '初始版本',
    },
    {
      id: `${input.id}-v2`,
      version: 2,
      sql: input.sql,
      savedAt: daysAgo(input.updatedDays),
      author: input.owner,
      comment: '优化过滤条件与输出列',
    },
  ],
}));

export const SEED_HISTORY: HistoryEntry[] = [
  {
    id: 'h-1',
    tenantId: 'public',
    queryId: 'q-top-customers',
    name: '高价值客户营收排行',
    sql: SEED_QUERIES[0].sql,
    catalog: 'samples',
    schema: 'tpch',
    warehouseId: 'ds-trino-analytic',
    user: 'zhangsan',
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
    tenantId: 'public',
    queryId: 'q-taxi-daily',
    name: '每日出行订单趋势',
    sql: SEED_QUERIES[2].sql,
    catalog: 'samples',
    schema: 'nyctaxi',
    warehouseId: 'ds-doris-bi',
    user: 'zhangsan',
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
    tenantId: 'public',
    queryId: null,
    name: '未命名查询',
    sql: "SELECT c_name, c_acctbal FROM samples.tpch.customer WHERE c_mktsegment = 'AUTOMOBILE' ORDER BY c_acctbal DESC;",
    catalog: 'samples',
    schema: 'tpch',
    warehouseId: 'ds-trino-analytic',
    user: 'zhangsan',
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
    tenantId: 'public',
    queryId: null,
    name: '未命名查询',
    sql: "SELECT o_orderkey, o_totalprice, o_shipdate FROM samples.tpch.orders WHERE o_orderdate > '2024-01-01' LIMIT 10;",
    catalog: 'samples',
    schema: 'tpch',
    warehouseId: 'ds-trino-analytic',
    user: 'zhangsan',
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
    tenantId: 'public',
    queryId: 'q-orders-by-status',
    name: '订单状态与优先级分布',
    sql: SEED_QUERIES[1].sql,
    catalog: 'samples',
    schema: 'tpch',
    warehouseId: 'ds-trino-analytic',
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
    tenantId: 'public',
    queryId: 'q-feature-drift',
    name: '模型特征分布巡检',
    sql: SEED_QUERIES[4].sql,
    catalog: 'workspace',
    schema: 'default',
    warehouseId: 'ds-spark-pool',
    user: 'zhangsan',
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
    tenantId: 'public',
    queryId: 'q-franchise-sales',
    name: '门店销售业绩汇总',
    sql: SEED_QUERIES[3].sql,
    catalog: 'samples',
    schema: 'bakehouse',
    warehouseId: 'ds-mysql-biz',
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
    tenantId: 'public',
    queryId: null,
    name: '未命名查询',
    sql: 'SELECT * FROM samples.tpch.lineitem;',
    catalog: 'samples',
    schema: 'tpch',
    warehouseId: 'ds-spark-pool',
    user: 'zhangsan',
    startedAt: daysAgo(5, 2, 55),
    durationMs: 640,
    status: 'cancelled',
    rowCount: 0,
    errorMessage: '[CANCELLED] 查询已被用户取消。',
    source: 'sql-editor',
    statementCount: 1,
  },
];

export const SEED_FILES: WorkspaceFile[] = [
  {
    id: 'f-shared',
    tenantId: 'public',
    name: '租户共享目录',
    type: 'folder',
    parentId: null,
    path: '/租户共享目录',
    owner: 'platform_admin',
    updatedAt: daysAgo(2),
    size: null,
    queryId: null,
  },
  {
    id: 'f-users',
    tenantId: 'public',
    name: '个人目录',
    type: 'folder',
    parentId: null,
    path: '/个人目录',
    owner: 'platform_admin',
    updatedAt: daysAgo(1),
    size: null,
    queryId: null,
  },
  {
    id: 'f-you',
    tenantId: 'public',
    name: 'zhangsan',
    type: 'folder',
    parentId: 'f-users',
    path: '/个人目录/zhangsan',
    owner: 'zhangsan',
    updatedAt: daysAgo(0, 5),
    size: null,
    queryId: null,
  },
  {
    id: 'f-you-queries',
    tenantId: 'public',
    name: '我的查询',
    type: 'folder',
    parentId: 'f-you',
    path: '/个人目录/zhangsan/我的查询',
    owner: 'zhangsan',
    updatedAt: daysAgo(0, 5),
    size: null,
    queryId: null,
  },
  {
    id: 'f-shared-analytics',
    tenantId: 'public',
    name: '通用分析',
    type: 'folder',
    parentId: 'f-shared',
    path: '/租户共享目录/通用分析',
    owner: 'analytics_engineering',
    updatedAt: daysAgo(1),
    size: null,
    queryId: null,
  },
  {
    id: 'f-shared-retail',
    tenantId: 'public',
    name: '零售业务',
    type: 'folder',
    parentId: 'f-shared',
    path: '/租户共享目录/零售业务',
    owner: 'retail_analytics',
    updatedAt: daysAgo(4),
    size: null,
    queryId: null,
  },
  {
    id: 'f-q-top-customers',
    tenantId: 'public',
    name: '高价值客户营收排行',
    type: 'query',
    parentId: 'f-you-queries',
    path: '/个人目录/zhangsan/我的查询/高价值客户营收排行',
    owner: 'zhangsan',
    updatedAt: daysAgo(1),
    size: 612,
    queryId: 'q-top-customers',
  },
  {
    id: 'f-q-feature-drift',
    tenantId: 'public',
    name: '模型特征分布巡检',
    type: 'query',
    parentId: 'f-you-queries',
    path: '/个人目录/zhangsan/我的查询/模型特征分布巡检',
    owner: 'zhangsan',
    updatedAt: daysAgo(2),
    size: 498,
    queryId: 'q-feature-drift',
  },
  {
    id: 'f-q-events-funnel',
    tenantId: 'public',
    name: '活跃用户事件漏斗统计',
    type: 'query',
    parentId: 'f-you-queries',
    path: '/个人目录/zhangsan/我的查询/活跃用户事件漏斗统计',
    owner: 'zhangsan',
    updatedAt: daysAgo(6),
    size: 447,
    queryId: 'q-events-funnel',
  },
  {
    id: 'f-q-orders-status',
    tenantId: 'public',
    name: '订单状态与优先级分布',
    type: 'query',
    parentId: 'f-shared-analytics',
    path: '/租户共享目录/通用分析/订单状态与优先级分布',
    owner: 'analytics_engineering',
    updatedAt: daysAgo(3),
    size: 431,
    queryId: 'q-orders-by-status',
  },
  {
    id: 'f-q-untagged',
    tenantId: 'public',
    name: '元信息表资产清点',
    type: 'query',
    parentId: 'f-shared-analytics',
    path: '/租户共享目录/通用分析/元信息表资产清点',
    owner: 'platform_admin',
    updatedAt: daysAgo(13),
    size: 318,
    queryId: 'q-untagged-tables',
  },
  {
    id: 'f-q-franchise',
    tenantId: 'public',
    name: '门店销售业绩汇总',
    type: 'query',
    parentId: 'f-shared-retail',
    path: '/租户共享目录/零售业务/门店销售业绩汇总',
    owner: 'retail_analytics',
    updatedAt: daysAgo(8),
    size: 456,
    queryId: 'q-franchise-sales',
  },
  {
    id: 'f-q-taxi',
    tenantId: 'public',
    name: '每日出行订单趋势',
    type: 'query',
    parentId: 'f-shared-analytics',
    path: '/租户共享目录/通用分析/每日出行订单趋势',
    owner: 'mobility_team',
    updatedAt: daysAgo(5),
    size: 402,
    queryId: 'q-taxi-daily',
  },
];

export const SEED_RECENTS: RecentItem[] = [
  {
    id: 'r-1',
    tenantId: 'public',
    kind: 'query',
    refId: 'q-top-customers',
    name: '高价值客户营收排行',
    path: '/个人目录/zhangsan/我的查询',
    openedAt: daysAgo(0, 1),
  },
  {
    id: 'r-2',
    tenantId: 'public',
    kind: 'table',
    refId: 'samples.tpch.customer',
    name: 'customer',
    path: 'samples.tpch',
    openedAt: daysAgo(0, 3),
  },
  {
    id: 'r-3',
    tenantId: 'public',
    kind: 'query',
    refId: 'q-taxi-daily',
    name: '每日出行订单趋势',
    path: '/租户共享目录/通用分析',
    openedAt: daysAgo(1, 2),
  },
  {
    id: 'r-4',
    tenantId: 'public',
    kind: 'table',
    refId: 'samples.bakehouse.sales_transactions',
    name: 'sales_transactions',
    path: 'samples.bakehouse',
    openedAt: daysAgo(2, 1),
  },
];

export const SEED_FAVORITE_TABLES: string[] = [
  'samples.tpch.customer',
  'samples.tpch.orders',
  'samples.bakehouse.sales_transactions',
];
