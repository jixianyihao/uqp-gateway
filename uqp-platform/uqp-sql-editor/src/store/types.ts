import type { GridSort } from '../components/DataGrid';
import type { QueryError, QueryResult } from '../mock/types';

/** 左侧工作区导航对应的页面。 */
export type RouteId =
  | 'sql-editor'
  | 'queries'
  | 'query-history'
  | 'sql-warehouses'
  | 'catalog'
  | 'workspace'
  | 'recents'
  | 'new'
  | 'jobs'
  | 'compute'
  | 'discover'
  | 'marketplace'
  | 'dashboards'
  | 'genie-agents'
  | 'alerts'
  | 'visual-data-prep'
  | 'runs'
  | 'data-ingestion'
  | 'playground'
  | 'agents'
  | 'ai-gateway'
  | 'experiments'
  | 'features'
  | 'models'
  | 'serving';

export type LeftPanelId = 'workspace' | 'catalog' | 'parameters';
export type RightPanelId = 'version-history' | 'info' | 'genie';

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
  warehouseId: string | null;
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
export type WarehouseKind = 'serverless' | 'pro' | 'classic';

export interface Warehouse {
  id: string;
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
  name: string;
  email: string;
  workspace: string;
  cloud: string;
  region: string;
}

export interface NavParams {
  /** Catalog Explorer 里选中的表（catalog.schema.table）。 */
  table?: string;
  /** Workspace 里展开的文件夹。 */
  folder?: string;
  /** 搜索词。 */
  q?: string;
  /** 列表页里选中的条目 id（详情抽屉 / 深链用）。 */
  id?: string;
  /** 列表页里预置的过滤值（标签页 id 或过滤片 id）。 */
  filter?: string;
}
