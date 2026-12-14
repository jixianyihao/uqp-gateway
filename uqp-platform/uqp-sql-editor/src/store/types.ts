import type { GridSort } from '../components/DataGrid';
import type { QueryError, QueryResult } from '../api/WorkspaceBackend';

/** 统一平台左侧导航对应的页面路由（完整企业级湖仓平台 25 模块 + 19 项真实治理能力）。 */
export type RouteId =
  | 'new'
  | 'workspace'
  | 'recents'
  | 'catalog'
  | 'notebooks'
  | 'jobs'
  | 'compute'
  | 'discover'
  | 'marketplace'
  | 'dashboards'
  | 'genie-agents'
  | 'alerts'
  | 'visual-data-prep'
  | 'sql-editor'
  | 'queries'
  | 'query-history'
  | 'sql-warehouses'
  | 'runs'
  | 'data-ingestion'
  | 'approvals'
  | 'playground'
  | 'agents'
  | 'ai-gateway'
  | 'experiments'
  | 'features'
  | 'models'
  | 'serving'
  | 'gov-overview'
  | 'gov-my-resources'
  | 'gov-routing'
  | 'gov-trino-routing'
  | 'gov-accounts'
  | 'gov-usage'
  | 'gov-changes'
  | 'gov-tenants'
  | 'gov-resources'
  | 'gov-datasources'
  | 'gov-query-guards'
  | 'gov-system'
  | 'gov-guide'
  | 'gov-resource-groups'
  | 'gov-rules'
  | 'gov-overrides'
  | 'gov-protection'
  | 'gov-service-accounts'
  | 'gov-person-revocations'
  | 'gov-networks'
  | 'gov-trino-backends'
  | 'gov-trino-backstop';

export type LeftPanelId = 'workspace' | 'catalog' | 'parameters';
export type RightPanelId = 'version-history' | 'info' | 'assistant';

export type UserRole = 'member' | 'tenant_admin' | 'platform_admin';

export type EngineType = 'TRINO' | 'SPARK' | 'MYSQL' | 'DORIS' | 'CLICKHOUSE';

export interface TenantInfo {
  id: string;
  name: string;
  vipTier: 'NONE' | 'P0' | 'P1' | 'P2';
  dedicatedGateway: boolean;
  dedicatedEndpoint?: string;
  defaultResourceGroup: string;
  trinoQuota: number;
  sparkQuota: number;
}

export interface PlatformCapabilities {
  workspace?: boolean;
  governance: boolean;
  dashboards: boolean;
  notebooks: boolean;
  jobs: boolean;
  lakehouseFull?: boolean;
}

export type ParameterType = 'string' | 'number' | 'date' | 'boolean';

export interface QueryParameter {
  name: string;
  type: ParameterType;
  value: string;
}

export interface QuerySchedule {
  cadence: 'hourly' | 'daily' | 'weekly';
  time: string;
  timezone: string;
  paused: boolean;
  nextRunAt: string;
}

export interface QueryVersion {
  id: string;
  version: number;
  sql: string;
  savedAt: string;
  author: string;
  comment: string;
}

export type RunPhase = 'idle' | 'starting-warehouse' | 'running' | 'success' | 'error' | 'cancelled';

export type ChartType = 'bar' | 'line' | 'area' | 'pie' | 'scatter';

export interface ChartConfig {
  type: ChartType;
  /** X 轴列下标。 */
  x: number | null;
  /** Y 轴列下标（可多选）。 */
  y: number[];
  /** 分组列下标。 */
  group: number | null;
}

export interface TabRunState {
  phase: RunPhase;
  startedAt: number | null;
  durationMs: number | null;
  results: QueryResult[];
  /** 当前展示的结果（多语句时切换）。 */
  activeResult: number;
  error: QueryError | null;
  view: 'grid' | 'chart';
  chart: ChartConfig;
  selectedRow: number | null;
  sort: GridSort | null;
  /** 本次运行的 SQL 文本。 */
  executedSql: string;
}

export interface EditorTab {
  id: string;
  title: string;
  /** 关联的已保存查询。 */
  queryId: string | null;
  sql: string;
  /** 最近一次保存（或打开）时的内容，用来判断是否有未保存修改。 */
  savedSql: string;
  catalog: string;
  schema: string;
  /** 关联数据源/引擎节点 id（对应 UQP cid 或引擎配置）。 */
  warehouseId: string | null;
  /** 是否以只读安全模式执行（对应 X-Uqp-Read-Only: true）。 */
  readOnly: boolean;
  /** 运行时的默认 LIMIT。 */
  limit: number;
  parameters: QueryParameter[];
  run: TabRunState;
  versions: QueryVersion[];
  pinned: boolean;
  createdAt: string;
}

export interface SavedQuery {
  id: string;
  tenantId: string;
  source?: 'bd-cli' | 'workspace';
  cid?: string | null;
  folderId?: string | null;
  name: string;
  description: string;
  sql: string;
  catalog: string;
  schema: string;
  warehouseId: string | null;
  owner: string;
  createdAt: string;
  updatedAt: string;
  tags: string[];
  favorite: boolean;
  runCount: number;
  lastRunAt: string | null;
  schedule: QuerySchedule | null;
  versions: QueryVersion[];
}

export type HistoryStatus = 'success' | 'failed' | 'cancelled';

export interface HistoryEntry {
  id: string;
  tenantId: string;
  queryId: string | null;
  name: string;
  sql: string;
  catalog: string;
  schema: string;
  warehouseId: string | null;
  user: string;
  startedAt: string;
  durationMs: number;
  status: HistoryStatus;
  rowCount: number;
  errorMessage: string | null;
  source: 'sql-editor' | 'scheduled' | 'api';
  statementCount: number;
}

export type WarehouseStatus = 'running' | 'starting' | 'stopping' | 'stopped';
export type WarehouseKind = 'serverless' | 'pro' | 'classic' | 'Trino' | 'Spark' | 'DBProxy';

export interface Warehouse {
  id: string;
  /** UQP 数据源编号（cid）。 */
  cid: string;
  engine: EngineType;
  name: string;
  kind: WarehouseKind;
  size: string;
  status: WarehouseStatus;
  autoStopMinutes: number;
  minClusters: number;
  maxClusters: number;
  activeClusters: number;
  owner: string;
  createdAt: string;
  lastStartedAt: string | null;
  tags: Record<string, string>;
  description: string;
}

export type WorkspaceFileType = 'folder' | 'query' | 'notebook' | 'dashboard' | 'file';

export interface WorkspaceFile {
  id: string;
  tenantId: string;
  source?: SavedQuery['source'];
  name: string;
  type: WorkspaceFileType;
  parentId: string | null;
  path: string;
  owner: string;
  updatedAt: string;
  size: number | null;
  queryId: string | null;
}

export interface RecentItem {
  id: string;
  tenantId: string;
  kind: 'query' | 'table' | 'notebook' | 'dashboard';
  refId: string;
  name: string;
  path: string;
  openedAt: string;
}

export interface Comment {
  id: string;
  author: string;
  createdAt: string;
  body: string;
  resolved: boolean;
}

export type ModalState =
  | null
  | { type: 'create-warehouse' }
  | { type: 'edit-warehouse'; warehouseId: string }
  | { type: 'schedule'; tabId: string }
  | { type: 'share'; tabId: string }
  | { type: 'save-as'; tabId: string }
  | { type: 'rename-query'; queryId: string }
  | { type: 'delete-query'; queryId: string }
  | { type: 'query-details'; queryId: string }
  | { type: 'new-folder'; parentId: string | null }
  | { type: 'rename-file'; fileId: string }
  | { type: 'move-file'; fileId: string }
  | { type: 'delete-file'; fileId: string }
  | { type: 'keyboard-shortcuts' }
  | { type: 'feedback' };

export interface UserProfile {
  account: string;
  name: string;
  email: string;
  deptPath: string;
  role: UserRole;
  tenantId: string;
  workspace: string;
}

export interface NavParams {
  /** 数据目录选中的表（catalog.schema.table）。 */
  table?: string;
  /** 工作区展开的文件夹。 */
  folder?: string;
  /** 搜索词。 */
  q?: string;
  /** 列表页选中的条目或深链查询 id。 */
  id?: string;
  /** 列表页预置过滤值。 */
  filter?: string;
  /** 治理页子标签。 */
  tab?: string;
}
