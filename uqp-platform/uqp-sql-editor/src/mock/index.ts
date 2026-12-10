/**
 * Mock data layer and in-browser SQL engine for the Databricks SQL Editor replica.
 *
 * There is no backend: every query runs against deterministic in-memory sample
 * tables that are generated lazily on first access.
 */

import type {
  CatalogMeta,
  CatalogSearchHit,
  CatalogTreeNode,
  ColumnType,
  CompletionItem,
  QueryError,
  QueryResult,
  RunOptions,
  RunOutcome,
  TableMeta,
} from './types';
import {
  findTable as findTableImpl,
  getCatalogs as getCatalogsImpl,
  getCatalogTree as getCatalogTreeImpl,
  getSessionView,
  getTableRows,
  resetSession as resetSessionImpl,
  searchCatalog as searchCatalogImpl,
} from './store';
import { completeSql as completeSqlImpl } from './engine/completion';
import { createExecutionContext, executeSelectSql } from './engine/executor';
import { explain as explainImpl, runQuery as runQueryImpl } from './engine/run';
import { splitStatements as splitStatementsImpl } from './engine/tokenizer';
import { formatCell as formatCellImpl } from './format';

export type {
  CatalogMeta,
  CatalogNodeKind,
  CatalogSearchHit,
  CatalogTreeNode,
  ColumnMeta,
  ColumnType,
  CompletionItem,
  QueryError,
  QueryResult,
  QueryResultColumn,
  RunOptions,
  RunOutcome,
  SchemaMeta,
  TableMeta,
} from './types';

/** All catalogs, schemas and tables known to the mock. */
export function getCatalogs(): CatalogMeta[] {
  return getCatalogsImpl();
}

/** The hierarchy rendered by the schema browser. */
export function getCatalogTree(): CatalogTreeNode[] {
  return getCatalogTreeImpl();
}

/** Looks a table or view up by its fully qualified name. */
export function findTable(catalog: string, schema: string, table: string): TableMeta | undefined {
  return findTableImpl(catalog, schema, table);
}

/** Searches catalogs, schemas, tables, views and columns by name. */
export function searchCatalog(query: string, limit = 50): CatalogSearchHit[] {
  return searchCatalogImpl(query, limit);
}

/** Returns the first rows of a table, used by the data preview panel. */
export function previewTable(
  catalog: string,
  schema: string,
  table: string,
  limit = 50,
): QueryResult {
  const meta = findTableImpl(catalog, schema, table);
  if (!meta) {
    throw new Error(`The table or view \`${table}\` cannot be found.`);
  }

  let rows: unknown[][];
  const view = getSessionView(catalog, schema, table);
  if (view) {
    rows = executeSelectSql(view.sql, createExecutionContext({})).rows;
  } else {
    rows = getTableRows(catalog, schema, table) ?? [];
  }

  const limited = rows.slice(0, Math.max(0, limit));
  return {
    columns: meta.columns.map((column) => ({ name: column.name, type: column.type })),
    rows: limited,
    rowCount: limited.length,
    truncated: rows.length > limited.length,
    durationMs: 0,
    statementIndex: 0,
    statementText: '',
  };
}

/** Splits a SQL script into statements, trimmed and without trailing semicolons. */
export function splitStatements(sql: string): string[] {
  return splitStatementsImpl(sql);
}

/** Runs a SQL script against the in-memory sample data. */
export function runQuery(sql: string, options?: RunOptions): Promise<RunOutcome> {
  return runQueryImpl(sql, options);
}

/** Returns a readable physical plan for a statement. */
export function explain(
  sql: string,
  options?: Pick<RunOptions, 'defaultCatalog' | 'defaultSchema' | 'parameters'>,
): { plan: string; error?: QueryError } {
  return explainImpl(sql, options);
}

/** Context aware completion for the SQL editor. */
export function completeSql(
  sql: string,
  position: number,
  options?: Pick<RunOptions, 'defaultCatalog' | 'defaultSchema'>,
): CompletionItem[] {
  return completeSqlImpl(sql, position, options);
}

/** Renders a cell the way the results grid displays it. */
export function formatCell(value: unknown, type: ColumnType): string {
  return formatCellImpl(value, type);
}

/** Drops every table and view created with CREATE TABLE / CREATE VIEW. */
export function resetSession(): void {
  resetSessionImpl();
}
