import type { EngineType, PlatformCapabilities, RouteId, SavedQuery, TenantInfo, UserRole } from '../store/types';

export type ColumnType =
  | 'string'
  | 'int'
  | 'bigint'
  | 'double'
  | 'decimal'
  | 'boolean'
  | 'date'
  | 'timestamp'
  | 'binary'
  | 'array'
  | 'map'
  | 'struct'
  | 'null'
  | 'interval';

export interface ColumnMeta {
  name: string;
  type: ColumnType;
  nullable: boolean;
  comment?: string;
}

export interface TableMeta {
  catalog: string;
  schema: string;
  name: string;
  kind: 'table' | 'view';
  comment?: string;
  owner: string;
  columns: ColumnMeta[];
  rowCount: number;
  format: 'delta' | 'parquet' | 'csv' | 'view' | 'iceberg' | 'hive' | 'mysql' | 'doris' | 'clickhouse';
  createdAt: string;
  updatedAt: string;
  tags: Record<string, string>;
}

export interface SchemaMeta {
  catalog: string;
  name: string;
  comment?: string;
  owner: string;
  tables: TableMeta[];
}

export interface CatalogMeta {
  name: string;
  cid?: string;
  engine?: EngineType;
  dialect?: string;
  comment?: string;
  owner: string;
  schemas: SchemaMeta[];
}

export type CatalogNodeKind =
  | 'root'
  | 'catalog'
  | 'schema'
  | 'tableGroup'
  | 'table'
  | 'view'
  | 'column'
  | 'empty';

export interface CatalogTreeNode {
  id: string;
  label: string;
  kind: CatalogNodeKind;
  path: string;
  children?: CatalogTreeNode[];
  meta?: {
    catalog?: string;
    schema?: string;
    table?: string;
    column?: string;
    tableKind?: 'table' | 'view';
    type?: ColumnType;
    rowCount?: number;
  };
}

export interface CatalogSearchHit {
  kind: 'catalog' | 'schema' | 'table' | 'view' | 'column';
  name: string;
  path: string;
  catalog: string;
  schema?: string;
  table?: string;
  column?: string;
  type?: ColumnType;
}

export interface CompletionItem {
  label: string;
  kind: 'keyword' | 'function' | 'catalog' | 'schema' | 'table' | 'view' | 'column' | 'snippet';
  detail: string;
  insertText: string;
  sortText: string;
}

export interface QueryResultColumn {
  name: string;
  type: ColumnType;
}

export interface QueryResult {
  columns: QueryResultColumn[];
  rows: unknown[][];
  rowCount: number;
  truncated: boolean;
  durationMs: number;
  statementIndex: number;
  statementText: string;
  /** 真实后端执行 ID，用于触发带审计日志的服务器端结果导出 */
  executionId?: string;
}

export interface QueryError {
  message: string;
  /** 1-based line inside the original SQL text. */
  line: number;
  /** 1-based column inside the original SQL text. */
  column: number;
  statementIndex: number;
  code: string;
  /** 429 并发受限时由网关透传的重试等待秒数 */
  retryAfterSeconds?: number;
  /** 429 累计配额耗尽时由网关透传的重置时间（ISO） */
  resetAt?: string;
  /** 403 USE_DEDICATED_GATEWAY 时由网关返回的独占网关地址 */
  endpointUrl?: string;
  /** 403 TABLE_DENIED 时被拒绝的表清单 */
  deniedTables?: string[];
  /** HTTP 状态码 */
  httpStatus?: number;
}

export interface RunOutcome {
  results: QueryResult[];
  error?: QueryError;
}

export interface RunQueryRequest {
  sql: string;
  tenantId: string;
  cid?: string;
  engine?: EngineType;
  queryId?: string | null;
  queryName?: string;
  defaultCatalog?: string;
  defaultSchema?: string;
  readOnly?: boolean;
  limit?: number;
  parameters?: Record<string, string | number | boolean | null>;
  signal?: AbortSignal;
  delayMs?: number;
}

export interface DatasourceEntry {
  cid: string;
  catalog: string;
  name: string;
  engine: EngineType;
  dialect: string;
}

/** /statements 使用 Trino。目录名和方言描述底层数据，不能据此选择执行引擎。 */
export function isSqlSource(source: { engine: string }): boolean {
  return source.engine === 'TRINO';
}

/** 早期服务端未返回 engine，已明确记录其他执行引擎的查询不能自动改用 Trino。 */
export function isTrinoQuery(query: Pick<SavedQuery, 'engine'>): boolean {
  return !query.engine || query.engine.toUpperCase() === 'TRINO';
}

export interface AclEntry {
  id?: string;
  granteeKind: 'USER' | 'TENANT';
  granteeId: string;
  permission: 'VIEW' | 'EDIT';
  grantedBy?: string;
  createdAt?: string;
}

export interface QuotaSummary {
  tenantId: string;
  tenantName: string;
  dedicatedGateway: boolean;
  dedicatedEndpoint?: string | null;
  resourceGroup?: string | null;
  trinoQuota?: number;
  sparkQuota?: number;
  trinoCpu1dUsedSec: number;
  trinoCpu1dLimitSec: number;
  trinoCpu7dUsedSec: number;
  trinoCpu7dLimitSec: number;
  sparkUsedSec: number;
  sparkLimitSec: number;
  activeConcurrency: number;
  concurrencyLimit: number;
  liveUsageAvailable?: boolean;
  liveUsage?: Record<string, unknown>;
}

export interface BootstrapPayload {
  account: string;
  displayName: string;
  email?: string;
  deptPath?: string[];
  tenantId: string;
  tenantName?: string;
  vipTier?: 'NONE' | 'P0' | 'P1' | 'P2';
  trinoQuota?: number;
  sparkQuota?: number;
  defaultResourceGroup?: string | null;
  dedicatedGateway?: boolean;
  dedicatedEndpoint?: string | null;
  role: UserRole;
  adminTenants?: string[];
  tenants: TenantInfo[];
  capabilities: PlatformCapabilities;
  gatewayPublicUrl?: string;
  consolePublicUrl?: string;
}

export interface WorkspaceBackend {
  readonly mode: 'mock' | 'http';
  login?(ssoToken: string): Promise<BootstrapPayload>;
  logout?(): Promise<void>;
  getBootstrap(): Promise<BootstrapPayload>;
  listDatasources?(): Promise<DatasourceEntry[]>;
  listSchemas?(cid: string, engine: EngineType, catalog: string): Promise<string[]>;
  listTables?(cid: string, engine: EngineType, catalog: string, schema: string): Promise<string[]>;
  listColumns?(cid: string, engine: EngineType, catalog: string, schema: string, table: string): Promise<ColumnMeta[]>;
  previewTableByCid?(
    cid: string,
    engine: EngineType,
    catalog: string,
    schema: string,
    table: string,
    limit?: number,
  ): Promise<QueryResult>;
  downloadUrl?(executionId: string, format: 'csv' | 'json' | 'tsv'): string;
  getCatalogs(tenantId: string): Promise<CatalogMeta[]>;
  getCatalogTree(tenantId: string): Promise<CatalogTreeNode[]>;
  findTable(tenantId: string, catalog: string, schema: string, table: string): Promise<TableMeta | null>;
  previewTable(
    tenantId: string,
    catalog: string,
    schema: string,
    table: string,
    limit?: number,
  ): Promise<QueryResult | null>;
  searchCatalog(tenantId: string, query: string, limit?: number): Promise<CatalogSearchHit[]>;
  completeSql(
    sql: string,
    cursorOffset: number,
    context: { tenantId: string; defaultCatalog: string; defaultSchema: string },
  ): Promise<CompletionItem[]>;
  executeQuery(request: RunQueryRequest): Promise<RunOutcome>;
  runSavedQuery(query: SavedQuery, parameters: Record<string, string>, signal?: AbortSignal): Promise<RunOutcome>;
  getQuotaSummary(tenantId: string): Promise<QuotaSummary>;
}

export interface ErrorGuidance {
  code: string;
  title: string;
  detail: string;
  suggestion: string;
  retryable: boolean;
  canToggleReadOnly?: boolean;
  actionRoute?: RouteId;
  actionLabel?: string;
}
