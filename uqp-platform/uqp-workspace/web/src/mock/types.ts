/**
 * Public type surface of the mock data layer.
 *
 * The UI (schema browser, results grid, SQL editor) is written against these
 * exact shapes, so they must not drift.
 */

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
  format: 'delta' | 'parquet' | 'csv' | 'view';
  /** ISO timestamp. */
  createdAt: string;
  /** ISO timestamp. */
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
  /** Stable identifier, e.g. `samples/tpch/customer/c_custkey`. */
  id: string;
  /** Display label, e.g. `customer`, `Tables (8)`, `No data`. */
  label: string;
  kind: CatalogNodeKind;
  /** Dotted path, e.g. `samples.tpch.customer`. */
  path: string;
  /** Present when the node can be expanded; leaf nodes omit it. */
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

export interface QueryResultColumn {
  name: string;
  type: ColumnType;
}

export interface QueryResult {
  columns: QueryResultColumn[];
  /** Positional rows, same order as `columns`. */
  rows: unknown[][];
  rowCount: number;
  /** True when an injected LIMIT cut the result. */
  truncated: boolean;
  durationMs: number;
  statementIndex: number;
  statementText: string;
}

export interface QueryError {
  message: string;
  /** 1-based line inside the original SQL text. */
  line: number;
  /** 1-based column inside the original SQL text. */
  column: number;
  statementIndex: number;
  code: string;
}

export interface RunOptions {
  /** Injected as LIMIT when the statement has none. */
  limit?: number;
  parameters?: Record<string, string | number | boolean | null>;
  defaultCatalog?: string;
  defaultSchema?: string;
  signal?: AbortSignal;
  /** Simulated latency, default 900. */
  delayMs?: number;
}

export interface RunOutcome {
  results: QueryResult[];
  error?: QueryError;
}

export interface CompletionItem {
  label: string;
  kind: 'keyword' | 'function' | 'catalog' | 'schema' | 'table' | 'view' | 'column' | 'snippet';
  /** e.g. `samples.tpch`, `BIGINT`, `table`. */
  detail: string;
  /** Usually === label. */
  insertText: string;
  /** Lower === better. */
  sortText: string;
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
