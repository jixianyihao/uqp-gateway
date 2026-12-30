import type { EditorTab, SavedQuery, Warehouse, WorkspaceFile } from './types';

export type QueryScope = 'all' | 'mine' | 'bd-cli' | 'favorites' | 'scheduled';

export function queriesInScope(queries: SavedQuery[], scope: QueryScope, account: string, linkedId?: string) {
  if (linkedId) return queries.filter((query) => query.id === linkedId);
  switch (scope) {
    case 'mine':
      return queries.filter((query) => query.owner === account);
    case 'bd-cli':
      return queries.filter((query) => query.source === 'bd-cli');
    case 'favorites':
      return queries.filter((query) => query.favorite);
    case 'scheduled':
      return queries.filter((query) => query.schedule);
    default:
      return queries;
  }
}

export function queryFile(query: SavedQuery): WorkspaceFile {
  return {
    id: `qf-${query.id}`,
    tenantId: query.tenantId,
    type: 'query',
    source: query.source,
    name: query.name,
    parentId: query.folderId ?? null,
    path: `/${query.name}`,
    owner: query.owner,
    updatedAt: query.updatedAt,
    size: query.sql.length,
    queryId: query.id,
  };
}

/** 统一生成前端 Warehouse 唯一标识：cid-<cid>-<catalog>（无 catalog 时退化为 cid-<cid>）。 */
export function warehouseIdOf(cid: string, catalog?: string | null): string {
  const cleanCid = String(cid ?? '').trim();
  const cleanCatalog = String(catalog ?? '').trim();
  if (!cleanCid) return '';
  return cleanCatalog ? `cid-${cleanCid}-${cleanCatalog}` : `cid-${cleanCid}`;
}

/** 根据 warehouseId（兼容精确 ID 与旧版 cid-<cid>）及可选 catalog 解析匹配的 Warehouse。 */
export function findWarehouse(
  warehouses: Warehouse[],
  warehouseId: string | null | undefined,
  catalog?: string | null,
): Warehouse | undefined {
  if (!warehouseId) return undefined;
  const exact = warehouses.find((w) => w.id === warehouseId);
  if (exact) return exact;
  if (catalog) {
    const byCidCatalog = warehouses.find((w) => `cid-${w.cid}` === warehouseId && w.tags.catalog === catalog);
    if (byCidCatalog) return byCidCatalog;
  }
  const byCid = warehouses.filter((w) => `cid-${w.cid}` === warehouseId);
  return byCid.length === 1 ? byCid[0] : byCid[0];
}

// 一个 cid 可挂多个 Catalog。兼容旧响应的 cid-<id> 和编辑器保存的完整标识。
export function queryWarehouse(
  query: Pick<SavedQuery, 'cid' | 'catalog' | 'warehouseId' | 'engine'>,
  warehouses: Warehouse[],
): Warehouse | undefined {
  const matches = warehouses.filter((w) => {
    if (query.engine && query.engine.toUpperCase() !== w.engine) return false;
    if (query.catalog && (query.cid || w.tags.catalog) && query.catalog !== w.tags.catalog) return false;
    if (query.cid) return w.cid === query.cid;
    if (query.warehouseId) return query.warehouseId === w.id || query.warehouseId === `cid-${w.cid}`;
    return !!query.catalog && query.catalog === w.tags.catalog;
  });
  return matches.length === 1 ? matches[0] : undefined;
}

/** Mirror openQueryInTab defaults. Server queries store a cid and engine, while
 * older and bd-cli responses may have only a short id or the catalog. */
export function queryContextChanged(
  tab: Pick<EditorTab, 'warehouseId' | 'catalog' | 'schema'>,
  query: SavedQuery & { engine?: string },
  warehouses: Warehouse[],
): boolean {
  const saved = queryWarehouse(query, warehouses);
  if (tab.catalog !== (query.catalog || saved?.tags.catalog || '') || tab.schema !== query.schema) return true;
  if (!tab.warehouseId) return !!saved;
  const current = findWarehouse(warehouses, tab.warehouseId, tab.catalog);
  if (!current) return tab.warehouseId !== (saved?.id ?? query.warehouseId);
  const engine = query.engine?.toUpperCase() || saved?.engine;
  if (engine && current.engine !== engine) return true;
  return query.cid ? current.cid !== query.cid : current.id !== saved?.id;
}

/** 与 bd-cli 的 BdSqlText.PLACEHOLDER 保持一致，忽略注释与双引号/反引号标识符，只识别变量名，实际绑定在服务端完成。 */
export function savedQueryParameters(sql: string): string[] {
  const names = new Set<string>();
  const stripped = sql.replace(/--[^\r\n]*|\/\*[\s\S]*?\*\/|"(?:""|[^"])*"|`[^`]*`/g, ' ');
  for (const match of stripped.matchAll(/\$\{([A-Za-z_][A-Za-z0-9_]*)\}/g)) names.add(match[1]);
  return [...names].sort();
}
