import { httpWorkspaceBackend, WorkspaceHttpError } from '../api/httpBackend';
import { isSqlSource, type BootstrapPayload } from '../api/WorkspaceBackend';
import { loadTabsDraft } from '../lib/drafts';
import type { AppState } from './appState';
import { queryFile, queryWarehouse, warehouseIdOf } from './savedQueries';
import type { EditorTab, Warehouse } from './types';
import { withFilePaths } from './workspaceFiles';

export type MakeTab = (partial?: Partial<EditorTab>) => EditorTab;

// A single unavailable panel may be empty. Losing the session while loading must stop the whole bootstrap.
async function loadPanel<T>(request: Promise<T[]>): Promise<T[]> {
  try {
    return await request;
  } catch (error) {
    if (error instanceof WorkspaceHttpError && (error.status === 401 || error.code === 'AUTHZ_UNAVAILABLE'))
      throw error;
    return [];
  }
}

export async function loadWorkspace(boot: BootstrapPayload, makeTab: MakeTab): Promise<Partial<AppState>> {
  const draft = loadTabsDraft(boot.tenantId, boot.account);
  const [datasources, folders, queries, history, recents, favTables] = await Promise.all([
    loadPanel(httpWorkspaceBackend.listDatasources('workspace')),
    loadPanel(httpWorkspaceBackend.listFolders()),
    loadPanel(httpWorkspaceBackend.listQueries()),
    loadPanel(httpWorkspaceBackend.listHistory(150)),
    loadPanel(httpWorkspaceBackend.listRecents()),
    loadPanel(httpWorkspaceBackend.listFavoriteTables()),
  ]);

  const sortedDatasources = datasources.filter((ds) => isSqlSource(ds) || ds.engine === 'SPARK').sort((a, b) => {
    if (a.engine !== b.engine) return isSqlSource(a) ? -1 : 1;
    if (a.engine === 'TRINO') {
      const am = a.catalog === 'memory' ? 1 : 0;
      const bm = b.catalog === 'memory' ? 1 : 0;
      if (am !== bm) return am - bm;
    }
    return Number(a.cid) - Number(b.cid) || a.catalog.localeCompare(b.catalog);
  });

  const sqlSources = sortedDatasources.filter(isSqlSource);
  const realWarehouses: Warehouse[] = sqlSources.map((ds) => ({
    id: warehouseIdOf(ds.cid, ds.catalog),
    cid: ds.cid,
    engine: ds.engine,
    name: `${ds.name}（${ds.catalog}）`,
    kind: 'Trino',
    size: ds.dialect,
    status: 'running',
    autoStopMinutes: 0,
    minClusters: 1,
    maxClusters: 1,
    activeClusters: 1,
    owner: 'uqp-platform',
    createdAt: '',
    lastStartedAt: null,
    tags: { catalog: ds.catalog, dialect: ds.dialect },
    description: `数据源编号 ${ds.cid} · 目录 ${ds.catalog} · 引擎 ${ds.engine}`,
  }));
  const defaultWh = realWarehouses[0]?.id ?? '';
  const defaultDs = sqlSources[0];

  const starterSql = defaultDs
    ? `-- 当前数据源：${defaultDs.name}（编号 ${defaultDs.cid} · Trino）\nSHOW SCHEMAS FROM "${defaultDs.catalog}";\n`
    : 'SELECT 1 AS ok;\n';

  const restoredTabs: EditorTab[] = draft
    ? draft.tabs.map((d) => {
        const saved = queries.find((q) => q.id === d.queryId);
        // An explicit draft selection can differ from the last saved query. Old drafts have no engine.
        const source = d.source ?? (saved && { engine: saved.engine, cid: saved.cid });
        const ambiguous = !source?.engine && datasources.some((ds) => !isSqlSource(ds)
          && (d.warehouseId === warehouseIdOf(ds.cid, ds.catalog) || d.warehouseId === warehouseIdOf(ds.cid))
          && (!d.catalog || ds.catalog === d.catalog));
        const matched = d.warehouseId && (!d.queryId || saved) && !ambiguous
          ? queryWarehouse({ ...d, engine: source?.engine }, realWarehouses)
          : undefined;
        return makeTab({
          ...d,
          source,
          warehouseId: matched?.id ?? null,
          catalog: d.catalog || matched?.tags.catalog || '',
          schema: d.schema || '',
          readOnly: d.readOnly ?? true,
        });
      })
    : [
        makeTab({
          title: '新建查询',
          sql: starterSql,
          savedSql: starterSql,
          catalog: defaultDs?.catalog ?? '',
          schema: '',
          warehouseId: defaultWh || null,
          readOnly: true,
        }),
      ];
  const activeId =
    draft?.activeTabId && restoredTabs.some((t) => t.id === draft.activeTabId) ? draft.activeTabId : restoredTabs[0].id;

  return {
    authStatus: 'ready',
    loginMessage: '',
    userAccount: boot.account,
    userDisplayName: boot.displayName || boot.account,
    tenantId: boot.tenantId,
    tenants: boot.tenants,
    userRole: boot.role,
    adminTenants: boot.adminTenants ?? [],
    gatewayPublicUrl: boot.gatewayPublicUrl ?? '',
    consolePublicUrl: boot.consolePublicUrl ?? '',
    capabilities: boot.capabilities,
    datasources: sortedDatasources,
    warehouses: realWarehouses,
    defaultWarehouseId: defaultWh,
    files: withFilePaths([...folders, ...queries.map(queryFile)]),
    queries,
    history,
    recents,
    favoriteTables: favTables,
    comments: {},
    tabs: restoredTabs,
    activeTabId: activeId,
    tabHistory: [activeId],
    splitTabId: null,
    focusedPane: 'primary',
  };
}
