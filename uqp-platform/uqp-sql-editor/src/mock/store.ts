import {
  CATALOG_SPECS,
  INFORMATION_SCHEMA_COLUMNS,
  INFORMATION_SCHEMA_VIEWS,
  TABLE_SPECS,
  type InformationSchemaView,
} from './catalog-spec';
import { generateSampleRows } from './sample-data';
import type {
  CatalogMeta,
  CatalogSearchHit,
  CatalogTreeNode,
  ColumnMeta,
  SchemaMeta,
  TableMeta,
} from './types';

export interface SessionTable {
  catalog: string;
  schema: string;
  name: string;
  columns: ColumnMeta[];
  rows: unknown[][];
  comment?: string;
  owner: string;
}

export interface SessionView {
  catalog: string;
  schema: string;
  name: string;
  sql: string;
  columns?: ColumnMeta[];
  owner: string;
  comment?: string;
}

interface SessionState {
  tables: Map<string, SessionTable>;
  views: Map<string, SessionView>;
  currentCatalog: string | null;
  currentSchema: string | null;
}

export const INFORMATION_SCHEMA_CATALOG = 'system';
export const INFORMATION_SCHEMA_SCHEMA = 'information_schema';

function key(catalog: string, schema: string, name: string): string {
  return `${catalog}.${schema}.${name}`.toLowerCase();
}

const session: SessionState = {
  tables: new Map(),
  views: new Map(),
  currentCatalog: null,
  currentSchema: null,
};

const rowCache = new Map<string, unknown[][]>();

function buildBaseCatalogs(): CatalogMeta[] {
  const catalogs: CatalogMeta[] = [];

  for (const catalogSpec of CATALOG_SPECS) {
    const catalog: CatalogMeta = {
      name: catalogSpec.name,
      comment: catalogSpec.comment,
      owner: catalogSpec.owner,
      schemas: [],
    };
    for (const schemaSpec of catalogSpec.schemas) {
      const schema: SchemaMeta = {
        catalog: catalogSpec.name,
        name: schemaSpec.name,
        comment: schemaSpec.comment,
        owner: schemaSpec.owner,
        tables: [],
      };
      catalog.schemas.push(schema);
    }
    catalogs.push(catalog);
  }

  const findSchema = (catalogName: string, schemaName: string): SchemaMeta | undefined =>
    catalogs
      .find((catalog) => catalog.name === catalogName)
      ?.schemas.find((schema) => schema.name === schemaName);

  for (const spec of TABLE_SPECS) {
    const schema = findSchema(spec.catalog, spec.schema);
    if (!schema) continue;
    schema.tables.push({
      catalog: spec.catalog,
      schema: spec.schema,
      name: spec.name,
      kind: spec.kind,
      comment: spec.comment,
      owner: spec.owner,
      columns: spec.columns,
      rowCount: spec.rowCount,
      format: spec.format,
      createdAt: spec.createdAt,
      updatedAt: spec.updatedAt,
      tags: spec.tags,
    });
  }

  for (const viewName of INFORMATION_SCHEMA_VIEWS) {
    const schema = findSchema(INFORMATION_SCHEMA_CATALOG, INFORMATION_SCHEMA_SCHEMA);
    if (!schema) continue;
    schema.tables.push({
      catalog: INFORMATION_SCHEMA_CATALOG,
      schema: INFORMATION_SCHEMA_SCHEMA,
      name: viewName,
      kind: 'view',
      comment: `Metadata view exposing ${viewName.replace(/s$/, '')} information`,
      owner: 'system',
      columns: INFORMATION_SCHEMA_COLUMNS[viewName],
      rowCount: 0,
      format: 'view',
      createdAt: '2023-01-01T00:00:00.000Z',
      updatedAt: '2023-01-01T00:00:00.000Z',
      tags: { domain: 'system', layer: 'metadata' },
    });
  }

  // Row counts of the metadata views are derived from the metadata itself.
  for (const catalog of catalogs) {
    for (const schema of catalog.schemas) {
      for (const table of schema.tables) {
        if (table.format !== 'view') continue;
        const viewName = table.name as InformationSchemaView;
        table.rowCount = buildInformationSchemaRows(viewName, catalogs).length;
      }
    }
  }

  return catalogs;
}

const BASE_CATALOGS = buildBaseCatalogs();

/** Rows of a `system.information_schema` view, computed from the catalog metadata. */
export function buildInformationSchemaRows(
  view: InformationSchemaView,
  catalogs: CatalogMeta[],
): unknown[][] {
  const rows: unknown[][] = [];
  for (const catalog of catalogs) {
    for (const schema of catalog.schemas) {
      switch (view) {
        case 'catalogs':
          rows.push([catalog.name, catalog.owner, catalog.comment ?? null]);
          break;
        case 'schemata':
          rows.push([catalog.name, schema.name, schema.owner, schema.comment ?? null]);
          break;
        case 'tables':
          for (const table of schema.tables) {
            if (table.kind !== 'table') continue;
            rows.push([
              table.catalog,
              table.schema,
              table.name,
              'BASE TABLE',
              table.comment ?? null,
              table.owner,
              table.rowCount,
              table.createdAt,
              table.updatedAt,
            ]);
          }
          break;
        case 'views':
          for (const table of schema.tables) {
            if (table.kind !== 'view') continue;
            rows.push([
              table.catalog,
              table.schema,
              table.name,
              table.format === 'view' && table.catalog === INFORMATION_SCHEMA_CATALOG
                ? 'SELECT * FROM system.information_schema.' + table.name
                : 'VIEW',
              'NO',
              table.comment ?? null,
            ]);
          }
          break;
        case 'columns':
          for (const table of schema.tables) {
            table.columns.forEach((column, index) => {
              rows.push([
                table.catalog,
                table.schema,
                table.name,
                column.name,
                index + 1,
                column.type.toUpperCase(),
                column.nullable ? 'YES' : 'NO',
                column.comment ?? null,
              ]);
            });
          }
          break;
        default:
          break;
      }
    }
  }
  return rows;
}

/** The whole catalog, including objects created during this session. */
export function getCatalogs(): CatalogMeta[] {
  const catalogs: CatalogMeta[] = BASE_CATALOGS.map((catalog) => ({
    ...catalog,
    schemas: catalog.schemas.map((schema) => ({
      ...schema,
      tables: schema.tables.map((table) => ({
        ...table,
        columns: table.columns.map((column) => ({ ...column })),
        tags: { ...table.tags },
      })),
    })),
  }));

  for (const table of session.tables.values()) {
    const schema = ensureSchema(catalogs, table.catalog, table.schema);
    schema.tables.push({
      catalog: table.catalog,
      schema: table.schema,
      name: table.name,
      kind: 'table',
      comment: table.comment ?? 'Table created in this session',
      owner: table.owner,
      columns: table.columns,
      rowCount: table.rows.length,
      format: 'delta',
      createdAt: new Date(0).toISOString(),
      updatedAt: new Date(0).toISOString(),
      tags: { origin: 'session' },
    });
  }

  for (const view of session.views.values()) {
    const schema = ensureSchema(catalogs, view.catalog, view.schema);
    schema.tables.push({
      catalog: view.catalog,
      schema: view.schema,
      name: view.name,
      kind: 'view',
      comment: view.comment ?? 'View created in this session',
      owner: view.owner,
      columns: view.columns ?? [],
      rowCount: 0,
      format: 'view',
      createdAt: new Date(0).toISOString(),
      updatedAt: new Date(0).toISOString(),
      tags: { origin: 'session' },
    });
  }

  return catalogs;
}

function ensureSchema(catalogs: CatalogMeta[], catalogName: string, schemaName: string): SchemaMeta {
  let catalog = catalogs.find((candidate) => candidate.name === catalogName);
  if (!catalog) {
    catalog = { name: catalogName, owner: 'you@example.com', schemas: [] };
    catalogs.push(catalog);
  }
  let schema = catalog.schemas.find((candidate) => candidate.name === schemaName);
  if (!schema) {
    schema = { catalog: catalogName, name: schemaName, owner: 'you@example.com', tables: [] };
    catalog.schemas.push(schema);
  }
  return schema;
}

/** Looks a table or view up by its fully qualified name. */
export function findTable(catalog: string, schema: string, table: string): TableMeta | undefined {
  const wanted = `${catalog}.${schema}.${table}`.toLowerCase();
  for (const candidate of getCatalogs()) {
    for (const candidateSchema of candidate.schemas) {
      for (const candidateTable of candidateSchema.tables) {
        if (
          `${candidateTable.catalog}.${candidateTable.schema}.${candidateTable.name}`.toLowerCase() ===
          wanted
        ) {
          return candidateTable;
        }
      }
    }
  }
  return undefined;
}

/**
 * Finds a table by a possibly partial reference: `t`, `schema.t` or
 * `catalog.schema.t`. Used by the completion engine.
 */
export function findTableByReference(parts: string[]): TableMeta | undefined {
  const name = (parts[parts.length - 1] ?? '').toLowerCase();
  if (!name) return undefined;
  if (parts.length >= 3) {
    return findTable(parts[parts.length - 3], parts[parts.length - 2], parts[parts.length - 1]);
  }
  const catalogs = getCatalogs();
  if (parts.length === 2) {
    for (const catalog of catalogs) {
      for (const schema of catalog.schemas) {
        if (schema.name.toLowerCase() !== parts[0].toLowerCase()) continue;
        const table = schema.tables.find((candidate) => candidate.name.toLowerCase() === name);
        if (table) return table;
      }
    }
    return undefined;
  }
  for (const catalog of catalogs) {
    for (const schema of catalog.schemas) {
      const table = schema.tables.find((candidate) => candidate.name.toLowerCase() === name);
      if (table) return table;
    }
  }
  return undefined;
}

/**
 * Rows of a table. Sample data is generated lazily on first access and cached
 * afterwards; metadata views are computed on the fly.
 */
export function getTableRows(catalog: string, schema: string, table: string): unknown[][] | undefined {
  const sessionKey = key(catalog, schema, table);
  const sessionTable = session.tables.get(sessionKey);
  if (sessionTable) return sessionTable.rows;

  if (
    catalog.toLowerCase() === INFORMATION_SCHEMA_CATALOG &&
    schema.toLowerCase() === INFORMATION_SCHEMA_SCHEMA &&
    (INFORMATION_SCHEMA_VIEWS as readonly string[]).includes(table.toLowerCase())
  ) {
    return buildInformationSchemaRows(
      table.toLowerCase() as InformationSchemaView,
      getCatalogs(),
    );
  }

  const cacheKey = sessionKey;
  const cached = rowCache.get(cacheKey);
  if (cached) return cached;

  const generated = generateSampleRows(cacheKey);
  if (!generated) return undefined;
  rowCache.set(cacheKey, generated);
  return generated;
}

/** True when the given name refers to a `system.information_schema` view. */
export function isInformationSchemaView(catalog: string, schema: string, table: string): boolean {
  return (
    catalog.toLowerCase() === INFORMATION_SCHEMA_CATALOG &&
    schema.toLowerCase() === INFORMATION_SCHEMA_SCHEMA &&
    (INFORMATION_SCHEMA_VIEWS as readonly string[]).includes(table.toLowerCase())
  );
}

export function getSessionView(catalog: string, schema: string, table: string): SessionView | undefined {
  return session.views.get(key(catalog, schema, table));
}

export function getSessionTable(catalog: string, schema: string, table: string): SessionTable | undefined {
  return session.tables.get(key(catalog, schema, table));
}

export function putSessionTable(table: SessionTable): void {
  session.tables.set(key(table.catalog, table.schema, table.name), table);
}

export function putSessionView(view: SessionView): void {
  session.views.set(key(view.catalog, view.schema, view.name), view);
}

export function dropSessionObject(catalog: string, schema: string, table: string): boolean {
  const sessionKey = key(catalog, schema, table);
  const removedTable = session.tables.delete(sessionKey);
  const removedView = session.views.delete(sessionKey);
  return removedTable || removedView;
}

export function hasSessionObject(catalog: string, schema: string, table: string): boolean {
  const sessionKey = key(catalog, schema, table);
  return session.tables.has(sessionKey) || session.views.has(sessionKey);
}

export function setCurrentNamespace(catalog: string, schema: string): void {
  session.currentCatalog = catalog;
  session.currentSchema = schema;
}

export function getCurrentNamespace(): { catalog: string | null; schema: string | null } {
  return { catalog: session.currentCatalog, schema: session.currentSchema };
}

/** Drops every table and view created with CREATE TABLE / CREATE VIEW. */
export function resetSession(): void {
  session.tables.clear();
  session.views.clear();
  session.currentCatalog = null;
  session.currentSchema = null;
}

const CATALOG_GROUPS: { label: string; path: string; members: string[] }[] = [
  { label: 'My organization', path: 'organization', members: ['workspace', 'system'] },
  { label: 'Shares received', path: 'shares', members: ['samples'] },
];

/** The tree rendered by the schema browser. */
export function getCatalogTree(): CatalogTreeNode[] {
  const catalogs = getCatalogs();
  const groups: CatalogTreeNode[] = [];

  for (const group of CATALOG_GROUPS) {
    const children = catalogs
      .filter((catalog) => group.members.includes(catalog.name))
      .map((catalog) => buildCatalogNode(catalog));
    if (!children.length) continue;
    groups.push({
      id: `root/${group.path}`,
      label: group.label,
      kind: 'root',
      path: group.path,
      children,
    });
  }

  // Any catalog that is not explicitly grouped is treated as a shared one.
  const grouped = new Set(CATALOG_GROUPS.flatMap((group) => group.members));
  const rest = catalogs.filter((catalog) => !grouped.has(catalog.name)).map((catalog) => buildCatalogNode(catalog));
  if (rest.length) {
    const shares = groups.find((group) => group.path === 'shares');
    if (shares) shares.children = [...(shares.children ?? []), ...rest];
    else groups.push({ id: 'root/shares', label: 'Shares received', kind: 'root', path: 'shares', children: rest });
  }

  return groups;
}

function buildCatalogNode(catalog: CatalogMeta): CatalogTreeNode {
  return {
    id: catalog.name,
    label: catalog.name,
    kind: 'catalog',
    path: catalog.name,
    children: catalog.schemas.map((schema) => buildSchemaNode(schema)),
    meta: { catalog: catalog.name },
  };
}

function buildSchemaNode(schema: SchemaMeta): CatalogTreeNode {
  const tables = schema.tables.filter((table) => table.kind === 'table');
  const views = schema.tables.filter((table) => table.kind === 'view');
  const children: CatalogTreeNode[] = [];

  if (tables.length) {
    children.push({
      id: `${schema.catalog}/${schema.name}/tables`,
      label: `Tables (${tables.length})`,
      kind: 'tableGroup',
      path: `${schema.catalog}.${schema.name}.tables`,
      children: tables.map((table) => buildTableNode(table)),
      meta: { catalog: schema.catalog, schema: schema.name },
    });
  }
  if (views.length) {
    children.push({
      id: `${schema.catalog}/${schema.name}/views`,
      label: `Views (${views.length})`,
      kind: 'tableGroup',
      path: `${schema.catalog}.${schema.name}.views`,
      children: views.map((table) => buildTableNode(table)),
      meta: { catalog: schema.catalog, schema: schema.name },
    });
  }
  if (!children.length) {
    children.push({
      id: `${schema.catalog}/${schema.name}/empty`,
      label: 'No data',
      kind: 'empty',
      path: `${schema.catalog}.${schema.name}`,
      meta: { catalog: schema.catalog, schema: schema.name },
    });
  }

  return {
    id: `${schema.catalog}/${schema.name}`,
    label: schema.name,
    kind: 'schema',
    path: `${schema.catalog}.${schema.name}`,
    children,
    meta: { catalog: schema.catalog, schema: schema.name },
  };
}

function buildTableNode(table: TableMeta): CatalogTreeNode {
  const id = `${table.catalog}/${table.schema}/${table.name}`;
  return {
    id,
    label: table.name,
    kind: table.kind === 'view' ? 'view' : 'table',
    path: `${table.catalog}.${table.schema}.${table.name}`,
    children: table.columns.map((column) => ({
      id: `${id}/${column.name}`,
      label: column.name,
      kind: 'column',
      path: `${table.catalog}.${table.schema}.${table.name}.${column.name}`,
      meta: {
        catalog: table.catalog,
        schema: table.schema,
        table: table.name,
        column: column.name,
        type: column.type,
      },
    })),
    meta: {
      catalog: table.catalog,
      schema: table.schema,
      table: table.name,
      tableKind: table.kind,
      rowCount: table.rowCount,
    },
  };
}

function matchRank(candidate: string, query: string): number {
  const value = candidate.toLowerCase();
  if (value === query) return 0;
  if (value.startsWith(query)) return 1;
  if (value.includes(query)) return 2;
  return 3;
}

/** Searches catalogs, schemas, tables, views and columns by name. */
export function searchCatalog(query: string, limit = 50): CatalogSearchHit[] {
  const trimmed = query.trim().toLowerCase();
  if (!trimmed) return [];
  const catalogs = getCatalogs();
  const hits: { hit: CatalogSearchHit; rank: number; order: number }[] = [];
  let order = 0;

  for (const catalog of catalogs) {
    const catalogRank = matchRank(catalog.name, trimmed);
    if (catalogRank < 3) {
      hits.push({
        hit: { kind: 'catalog', name: catalog.name, path: catalog.name, catalog: catalog.name },
        rank: catalogRank,
        order: order++,
      });
    }
    for (const schema of catalog.schemas) {
      const schemaRank = matchRank(schema.name, trimmed);
      if (schemaRank < 3) {
        hits.push({
          hit: {
            kind: 'schema',
            name: schema.name,
            path: `${catalog.name}.${schema.name}`,
            catalog: catalog.name,
            schema: schema.name,
          },
          rank: schemaRank,
          order: order++,
        });
      }
      for (const table of schema.tables) {
        const tableRank = matchRank(table.name, trimmed);
        if (tableRank < 3) {
          hits.push({
            hit: {
              kind: table.kind === 'view' ? 'view' : 'table',
              name: table.name,
              path: `${catalog.name}.${schema.name}.${table.name}`,
              catalog: catalog.name,
              schema: schema.name,
              table: table.name,
            },
            rank: tableRank,
            order: order++,
          });
        }
        for (const column of table.columns) {
          const columnRank = matchRank(column.name, trimmed);
          if (columnRank >= 3) continue;
          hits.push({
            hit: {
              kind: 'column',
              name: column.name,
              path: `${catalog.name}.${schema.name}.${table.name}.${column.name}`,
              catalog: catalog.name,
              schema: schema.name,
              table: table.name,
              column: column.name,
              type: column.type,
            },
            rank: columnRank,
            order: order++,
          });
        }
      }
    }
  }

  hits.sort((a, b) => a.rank - b.rank || a.order - b.order);
  const capped = Math.max(0, Math.min(limit, 200));
  return hits.slice(0, capped).map((entry) => entry.hit);
}
