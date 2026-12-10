/**
 * Compute（`/compute/serverless`）页的 mock 数据与本地状态。
 *
 * 前两行 Serverless 计算来自对原版页面的采集（`.refs/compute.md`）：
 * `Default Interactive Compute | Interactive | System default` 与
 * `Default Automated Compute | Automated | System default`。
 * 其余行按同样形态补齐，用来让搜索、分页、行内菜单都能真的生效。
 *
 * SQL 仓库 / AI Search / Apps / Lakebase 四个标签页的字段原版未采集，
 * 这里按工程里既有的仓库数据形态（name / size / kind / status / owner / createdAt）自行设计。
 */

import { create } from 'zustand';

export type ServerlessType = 'Interactive' | 'Automated';

export interface ServerlessCompute {
  id: string;
  name: string;
  type: ServerlessType;
  creator: string;
  description: string;
  policy: string;
  createdAt: string;
}

export type WarehouseClusterType = 'Serverless' | 'Pro' | 'Classic';
export type WarehouseState = 'running' | 'starting' | 'stopping' | 'stopped';

export interface SqlWarehouse {
  id: string;
  name: string;
  size: string;
  clusterType: WarehouseClusterType;
  state: WarehouseState;
  creator: string;
  autoStopMinutes: number;
  createdAt: string;
}

/** AI Search / Apps / Lakebase 三个标签页共用的资源形态（原版三个标签页都是空态）。 */
export interface SimpleResource {
  id: string;
  name: string;
  description: string;
  creator: string;
  createdAt: string;
}

export type ResourceKind = 'searchIndexes' | 'apps' | 'lakebaseDatabases';

export const RESOURCE_KINDS: ResourceKind[] = ['searchIndexes', 'apps', 'lakebaseDatabases'];

const hoursAgoIso = (hours: number): string => new Date(Date.now() - hours * 3600_000).toISOString();

interface ComputeSeed {
  name: string;
  type: ServerlessType;
  creator: string;
  description: string;
  policy: string;
  ageHours: number;
}

/** 前两行是原版采集到的示例行，其余行按同样形态补齐。 */
const COMPUTE_SEED: ComputeSeed[] = [
  {
    name: 'Default Interactive Compute',
    type: 'Interactive',
    creator: 'System default',
    description: 'Instantly available compute for ad hoc SQL. No cluster configuration required.',
    policy: 'Unlimited usage, billed per query.',
    ageHours: 720,
  },
  {
    name: 'Default Automated Compute',
    type: 'Automated',
    creator: 'System default',
    description: 'Compute used by scheduled jobs, dashboards and other automated workloads.',
    policy: 'Unlimited usage, billed per query.',
    ageHours: 720,
  },
  {
    name: 'Sales Analytics Interactive',
    type: 'Interactive',
    creator: 'you@example.com',
    description: 'Interactive compute for the sales analytics dashboards.',
    policy: 'Max 10 concurrent queries.',
    ageHours: 240,
  },
  {
    name: 'Finance Reporting Interactive',
    type: 'Interactive',
    creator: 'you@example.com',
    description: 'Interactive compute used by the monthly close reporting notebooks.',
    policy: 'Max 10 concurrent queries.',
    ageHours: 288,
  },
  {
    name: 'Ad Hoc Query Compute',
    type: 'Interactive',
    creator: 'analyst@example.com',
    description: 'Shared interactive compute for business analysts exploring data.',
    policy: 'Max 20 concurrent queries.',
    ageHours: 360,
  },
  {
    name: 'Nightly ETL Compute',
    type: 'Automated',
    creator: 'data-eng@example.com',
    description: 'Automated compute for the nightly ingestion and aggregation pipelines.',
    policy: 'Max 4 concurrent tasks.',
    ageHours: 432,
  },
  {
    name: 'Scheduled Report Compute',
    type: 'Automated',
    creator: 'you@example.com',
    description: 'Automated compute powering the scheduled dashboard refreshes.',
    policy: 'Max 8 concurrent tasks.',
    ageHours: 504,
  },
  {
    name: 'ML Feature Engineering',
    type: 'Interactive',
    creator: 'ml-platform@example.com',
    description: 'Interactive compute for feature engineering notebooks.',
    policy: 'Max 10 concurrent queries.',
    ageHours: 552,
  },
  {
    name: 'Marketing Campaign Extract',
    type: 'Automated',
    creator: 'marketing@example.com',
    description: 'Automated compute for campaign performance extractions.',
    policy: 'Max 4 concurrent tasks.',
    ageHours: 600,
  },
  {
    name: 'Support Ticket Analysis',
    type: 'Interactive',
    creator: 'support@example.com',
    description: 'Interactive compute for ad hoc support ticket analysis.',
    policy: 'Max 10 concurrent queries.',
    ageHours: 648,
  },
  {
    name: 'Inventory Reconciliation',
    type: 'Automated',
    creator: 'ops@example.com',
    description: 'Automated compute for the hourly inventory reconciliation job.',
    policy: 'Max 4 concurrent tasks.',
    ageHours: 696,
  },
  {
    name: 'Executive KPI Compute',
    type: 'Interactive',
    creator: 'you@example.com',
    description: 'Interactive compute for the executive KPI notebooks.',
    policy: 'Max 6 concurrent queries.',
    ageHours: 744,
  },
  {
    name: 'Product Usage Analytics',
    type: 'Interactive',
    creator: 'product@example.com',
    description: 'Interactive compute for product usage analysis.',
    policy: 'Max 10 concurrent queries.',
    ageHours: 792,
  },
  {
    name: 'Pipeline Backfill Compute',
    type: 'Automated',
    creator: 'data-eng@example.com',
    description: 'Automated compute for historical pipeline backfills.',
    policy: 'Max 4 concurrent tasks.',
    ageHours: 840,
  },
  {
    name: 'Customer Churn Model',
    type: 'Interactive',
    creator: 'ml-platform@example.com',
    description: 'Interactive compute for churn model training runs.',
    policy: 'Max 10 concurrent queries.',
    ageHours: 888,
  },
  {
    name: 'Regional Sales Rollup',
    type: 'Automated',
    creator: 'sales-ops@example.com',
    description: 'Automated compute for regional sales rollups.',
    policy: 'Max 4 concurrent tasks.',
    ageHours: 936,
  },
  {
    name: 'Data Science Sandbox',
    type: 'Interactive',
    creator: 'you@example.com',
    description: 'Interactive compute for exploratory data science work.',
    policy: 'Max 10 concurrent queries.',
    ageHours: 984,
  },
  {
    name: 'Governance Audit Compute',
    type: 'Automated',
    creator: 'governance@example.com',
    description: 'Automated compute for governance audit collection.',
    policy: 'Max 4 concurrent tasks.',
    ageHours: 1032,
  },
  {
    name: 'Streaming Ingest Compute',
    type: 'Automated',
    creator: 'streaming@example.com',
    description: 'Automated compute for continuous stream ingestion.',
    policy: 'Max 8 concurrent tasks.',
    ageHours: 1080,
  },
  {
    name: 'Embedded Analytics Compute',
    type: 'Interactive',
    creator: 'bi@example.com',
    description: 'Interactive compute backing embedded analytics queries.',
    policy: 'Max 20 concurrent queries.',
    ageHours: 1128,
  },
  {
    name: 'Forecast Simulation Compute',
    type: 'Interactive',
    creator: 'finance@example.com',
    description: 'Interactive compute for demand and revenue forecasting.',
    policy: 'Max 6 concurrent queries.',
    ageHours: 1176,
  },
  {
    name: 'Legacy Batch Extract',
    type: 'Automated',
    creator: 'data-eng@example.com',
    description: 'Automated compute for the legacy nightly batch extract.',
    policy: 'Max 4 concurrent tasks.',
    ageHours: 1224,
  },
  {
    name: 'Partner Portal Compute',
    type: 'Interactive',
    creator: 'partnerships@example.com',
    description: 'Interactive compute for the partner reporting portal.',
    policy: 'Max 10 concurrent queries.',
    ageHours: 1272,
  },
  {
    name: 'Quality Test Suite',
    type: 'Automated',
    creator: 'qa@example.com',
    description: 'Automated compute running the data quality test suite.',
    policy: 'Max 4 concurrent tasks.',
    ageHours: 1320,
  },
];

interface WarehouseSeed {
  name: string;
  size: string;
  clusterType: WarehouseClusterType;
  state: WarehouseState;
  creator: string;
  autoStopMinutes: number;
  ageHours: number;
}

const WAREHOUSE_SEED: WarehouseSeed[] = [
  { name: 'Serverless Starter Warehouse', size: '2X Small', clusterType: 'Serverless', state: 'stopped', creator: 'you@example.com', autoStopMinutes: 10, ageHours: 768 },
  { name: 'Starter Warehouse', size: '2X Small', clusterType: 'Serverless', state: 'running', creator: 'you@example.com', autoStopMinutes: 10, ageHours: 744 },
  { name: 'Analytics Warehouse', size: '4X Large', clusterType: 'Pro', state: 'running', creator: 'analytics@example.com', autoStopMinutes: 30, ageHours: 696 },
  { name: 'Reporting Warehouse', size: '2X Small', clusterType: 'Serverless', state: 'stopped', creator: 'finance@example.com', autoStopMinutes: 10, ageHours: 648 },
  { name: 'ML Workbench', size: '8X Large', clusterType: 'Pro', state: 'stopped', creator: 'ml-platform@example.com', autoStopMinutes: 60, ageHours: 600 },
  { name: 'Adhoc Sandbox', size: '2X Small', clusterType: 'Serverless', state: 'stopped', creator: 'you@example.com', autoStopMinutes: 10, ageHours: 552 },
  { name: 'ETL Warehouse', size: '4X Medium', clusterType: 'Classic', state: 'running', creator: 'data-eng@example.com', autoStopMinutes: 15, ageHours: 504 },
  { name: 'Marketing Warehouse', size: '2X Small', clusterType: 'Serverless', state: 'stopped', creator: 'marketing@example.com', autoStopMinutes: 10, ageHours: 456 },
  { name: 'Finance Close Warehouse', size: '4X Large', clusterType: 'Pro', state: 'running', creator: 'finance@example.com', autoStopMinutes: 45, ageHours: 408 },
  { name: 'Support Analytics', size: '2X Small', clusterType: 'Serverless', state: 'stopped', creator: 'support@example.com', autoStopMinutes: 10, ageHours: 360 },
  { name: 'Streaming Warehouse', size: '8X Large', clusterType: 'Classic', state: 'stopping', creator: 'streaming@example.com', autoStopMinutes: 20, ageHours: 312 },
  { name: 'Legacy BI Warehouse', size: '4X Medium', clusterType: 'Classic', state: 'stopped', creator: 'bi@example.com', autoStopMinutes: 30, ageHours: 264 },
];

const buildComputes = (): ServerlessCompute[] =>
  COMPUTE_SEED.map((row, index) => ({
    id: `compute-${index + 1}`,
    name: row.name,
    type: row.type,
    creator: row.creator,
    description: row.description,
    policy: row.policy,
    createdAt: hoursAgoIso(row.ageHours),
  }));

const buildWarehouses = (): SqlWarehouse[] =>
  WAREHOUSE_SEED.map((row, index) => ({
    id: `warehouse-${index + 1}`,
    name: row.name,
    size: row.size,
    clusterType: row.clusterType,
    state: row.state,
    creator: row.creator,
    autoStopMinutes: row.autoStopMinutes,
    createdAt: hoursAgoIso(row.ageHours),
  }));

export interface ComputeState {
  computes: ServerlessCompute[];
  warehouses: SqlWarehouse[];
  searchIndexes: SimpleResource[];
  apps: SimpleResource[];
  lakebaseDatabases: SimpleResource[];
  addCompute: (input: { name: string; type: ServerlessType }) => void;
  deleteCompute: (id: string) => void;
  addWarehouse: (input: { name: string; size: string; clusterType: WarehouseClusterType }) => void;
  addResource: (kind: ResourceKind, input: { name: string; description: string }) => void;
}

let resourceCounter = 0;

export const useComputeStore = create<ComputeState>((set) => ({
  computes: buildComputes(),
  warehouses: buildWarehouses(),
  searchIndexes: [],
  apps: [],
  lakebaseDatabases: [],

  addCompute: (input) =>
    set((state) => ({
      computes: [
        {
          id: `compute-custom-${(resourceCounter += 1)}`,
          name: input.name,
          type: input.type,
          creator: 'you@example.com',
          description:
            input.type === 'Interactive'
              ? 'Interactive compute for ad hoc SQL in this workspace.'
              : 'Automated compute for scheduled workloads in this workspace.',
          policy: 'Unlimited usage, billed per query.',
          createdAt: new Date().toISOString(),
        },
        ...state.computes,
      ],
    })),

  deleteCompute: (id) =>
    set((state) => ({ computes: state.computes.filter((compute) => compute.id !== id) })),

  addWarehouse: (input) =>
    set((state) => ({
      warehouses: [
        {
          id: `warehouse-custom-${(resourceCounter += 1)}`,
          name: input.name,
          size: input.size,
          clusterType: input.clusterType,
          state: 'stopped',
          creator: 'you@example.com',
          autoStopMinutes: 10,
          createdAt: new Date().toISOString(),
        },
        ...state.warehouses,
      ],
    })),

  addResource: (kind, input) =>
    set((state) => {
      const resource: SimpleResource = {
        id: `${kind}-${(resourceCounter += 1)}`,
        name: input.name,
        description: input.description || 'Created in this workspace.',
        creator: 'you@example.com',
        createdAt: new Date().toISOString(),
      };
      if (kind === 'searchIndexes') return { searchIndexes: [resource, ...state.searchIndexes] };
      if (kind === 'apps') return { apps: [resource, ...state.apps] };
      return { lakebaseDatabases: [resource, ...state.lakebaseDatabases] };
    }),
}));
