import type { SavedQuery, Warehouse, WorkspaceFile } from './types';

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

// 一个 cid 可挂多个 Catalog。兼容旧响应的 cid-<id> 和编辑器保存的完整标识。
export function queryWarehouse(
  query: Pick<SavedQuery, 'cid' | 'catalog' | 'warehouseId'>,
  warehouses: Warehouse[],
): Warehouse | undefined {
  const matches = warehouses.filter((w) => {
    if (query.catalog && (query.cid || w.tags.catalog) && query.catalog !== w.tags.catalog) return false;
    if (query.cid) return w.cid === query.cid;
    if (query.warehouseId) return query.warehouseId === w.id || query.warehouseId === `cid-${w.cid}`;
    return !!query.catalog && query.catalog === w.tags.catalog;
  });
  return matches.length === 1 ? matches[0] : undefined;
}

/** 与 bd-cli 的 BdSqlText.PLACEHOLDER 保持一致，只识别变量名，实际绑定在服务端完成。 */
export function savedQueryParameters(sql: string): string[] {
  const names = new Set<string>();
  for (const match of sql.matchAll(/\$\{([A-Za-z_][A-Za-z0-9_]*)\}/g)) names.add(match[1]);
  return [...names].sort();
}
