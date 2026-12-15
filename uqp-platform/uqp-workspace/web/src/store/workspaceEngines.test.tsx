import { renderToStaticMarkup } from 'react-dom/server';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { getWorkspaceBackend, setWorkspaceBackend } from '../api/backend';
import { httpWorkspaceBackend } from '../api/httpBackend';
import type { DatasourceEntry } from '../api/WorkspaceBackend';
import { toast } from '../components';
import * as drafts from '../lib/drafts';
import { DatasourcePicker, openSqlInEditor, useDefaultDatasource } from '../pages/lakehouse/shared';
import { newPrepForm, prepFlowBody } from '../pages/VisualDataPrepPage';
import { trinoExamples, WarehousesPage } from '../pages/WarehousesPage';
import * as store from './appStore';
import { SEED_QUERIES } from './seed';

const backend = getWorkspaceBackend();
const original = store.useAppStore.getState();
const mysql: DatasourceEntry = { cid: '17', catalog: 'mysql', dialect: 'mysql', engine: 'TRINO', name: '业务目录' };
const spark: DatasourceEntry = { ...mysql, engine: 'SPARK', name: 'ETL 通道', dialect: 'spark' };
const legacy: DatasourceEntry = { ...mysql, engine: 'MYSQL', name: '旧直连' };
const saved = { ...SEED_QUERIES[0], ...spark, id: 'old', tenantId: 't1', warehouseId: 'cid-17-mysql' };

async function bootstrap(catalogs: DatasourceEntry[]) {
  setWorkspaceBackend(httpWorkspaceBackend);
  vi.stubGlobal('fetch', vi.fn(async (url: string) => {
    if (url.endsWith('/bootstrap')) return Response.json({ account: 'alice', tenantId: 't1' });
    if (url.endsWith('/catalogs')) return Response.json({ catalogs });
    if (url.endsWith('/queries')) return Response.json({ queries: [saved] });
    return Response.json({});
  }));
  await original.bootstrapFromServer();
  return store.useAppStore.getState();
}

afterEach(() => {
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
  setWorkspaceBackend(backend);
  store.useAppStore.setState(original, true);
});

describe('Workspace engine boundaries', () => {
  it('targets the selected catalog in both connection examples when a cid hosts multiple catalogs', async () => {
    const state = await bootstrap([{ ...mysql, catalog: 'tpch' }, mysql]);
    expect(state.warehouses).toHaveLength(2);
    for (const wh of state.warehouses) {
      const examples = trinoExamples('https://gateway:8443/', wh.tags.catalog);
      expect(examples.cli).toContain(`--server https://gateway:8443 --catalog ${wh.tags.catalog} `);
      expect(examples.jdbc).toBe(`jdbc:trino://gateway:8443/${wh.tags.catalog}?SSL=true`);
    }
    expect(trinoExamples('https://gateway', 'bad;name').cli).toBe('');
  });

  it('retains Trino catalogs regardless of dialect and keeps Spark available only for engineering', async () => {
    const state = await bootstrap([legacy, spark, { ...legacy, engine: 'DORIS' }, { ...legacy, engine: 'CLICKHOUSE' }, mysql]);
    expect(state.datasources).toEqual([mysql, spark]);
    expect(state.warehouses).toMatchObject([{ id: 'cid-17-mysql', engine: 'TRINO', kind: 'Trino' }]);
    expect(state.defaultWarehouseId).toBe('cid-17-mysql');
    expect(state.tabs[0].sql).toContain('SHOW SCHEMAS FROM "mysql"');
    expect(await httpWorkspaceBackend.getCatalogs('t1')).toMatchObject([{ engine: 'TRINO', name: 'mysql' }]);
    expect(await httpWorkspaceBackend.listDatasources()).toEqual([mysql]);
    const form = { ...newPrepForm([spark]), name: '维测', schema: 'ods', table: 'events' };
    expect(prepFlowBody(form, state.datasources)).toMatchObject({ sourceEngine: 'SPARK' });
    vi.spyOn(store, 'useAppStore').mockImplementation((select) => select({
      ...state, capabilities: { ...state.capabilities, jobs: true, lakehouseFull: true },
    }));
    const html = renderToStaticMarkup(<WarehousesPage />);
    expect(html).toContain('Trino 查询目录');
    expect(html).toContain('前往作业调度');
    expect(html).not.toMatch(/旧直连|ETL 通道|>MYSQL<|>DORIS<|>CLICKHOUSE<|>SPARK</);
    const picker = renderToStaticMarkup(<DatasourcePicker value="17::mysql" onChange={vi.fn()} />);
    expect(picker).toContain('业务目录');
    expect(picker).not.toContain('ETL 通道');
  });

  it('does not fabricate an editor warehouse or expert default on Spark-only tenants', async () => {
    const state = await bootstrap([spark]);
    expect(state.warehouses).toEqual([]);
    expect(state.tabs[0]).toMatchObject({ warehouseId: null, catalog: '' });
    const Default = () => <span>{useDefaultDatasource().cid}</span>;
    vi.spyOn(store, 'useAppStore').mockImplementation((select) => select(state));
    expect(renderToStaticMarkup(<Default />)).toBe('<span></span>');
    expect(renderToStaticMarkup(<DatasourcePicker value="" onChange={vi.fn()} />)).toContain('当前租户暂无可用 Trino 数据源');
  });

  it('opens historical content without binding Spark to a Trino catalog with the same cid', async () => {
    const state = await bootstrap([spark, mysql]);
    const tab = state.openQueryInTab(saved.id);
    expect(store.useAppStore.getState().tabs.find((t) => t.id === tab)).toMatchObject({ sql: saved.sql, warehouseId: null });
    const error = vi.spyOn(toast, 'error').mockReturnValue('');
    openSqlInEditor('旧任务', 'SELECT 1', spark);
    expect(error).toHaveBeenCalledOnce();
    expect(store.useAppStore.getState().tabs).toHaveLength(2);
  });

  it('preserves a Spark binding on copies until the user explicitly selects the Trino mysql catalog', async () => {
    const state = await bootstrap([mysql]);
    const create = vi.spyOn(httpWorkspaceBackend, 'createQuery').mockResolvedValue({ ...saved, id: 'copy' });
    const execute = vi.spyOn(httpWorkspaceBackend, 'executeQuery');
    const tab = state.openQueryInTab(saved.id)!;
    await state.runTab(tab);
    expect(execute).not.toHaveBeenCalled();
    state.duplicateQuery(saved.id);
    state.saveTabAs(state.duplicateTab(tab)!, '副本');
    state.saveTabAs(tab, '另存');
    expect(create).toHaveBeenCalledTimes(3);
    for (const [body] of create.mock.calls) {
      expect(body).toMatchObject({ engine: 'SPARK', cid: '17', catalog: 'mysql' });
    }
    state.updateTab(tab, { warehouseId: state.warehouses[0].id });
    state.saveTabAs(tab, '切换后另存');
    expect(create).toHaveBeenLastCalledWith(expect.objectContaining({ engine: 'TRINO', cid: '17', catalog: 'mysql', schema: '' }));
  });

  it('restores an explicit Trino choice, leaves ambiguous old drafts unbound and honors deselection', async () => {
    const state = await bootstrap([spark, mysql]);
    const tab = state.openQueryInTab(saved.id)!;
    state.updateTab(tab, { warehouseId: state.warehouses[0].id });
    const selected = store.useAppStore.getState().tabs.find((t) => t.id === tab)!;
    const old = { ...selected, id: 'legacy', queryId: null, source: undefined };
    vi.spyOn(drafts, 'loadTabsDraft').mockReturnValue(drafts.serializeTabsDraft([selected, old], tab));
    const restored = await bootstrap([spark, mysql]);
    expect(restored.tabs[0].warehouseId).toBe('cid-17-mysql');
    expect(restored.tabs[1].warehouseId).toBeNull();
    restored.updateTab(tab, { warehouseId: null });
    const create = vi.spyOn(httpWorkspaceBackend, 'createQuery').mockResolvedValue({ ...saved, id: 'copy' });
    restored.saveTabAs(tab, '取消选择');
    expect(create).toHaveBeenCalledWith(expect.objectContaining({ engine: 'SPARK', cid: '17' }));
  });

  it('blocks incompatible statement and saved query requests before sending anything', async () => {
    const fetch = vi.fn();
    vi.stubGlobal('fetch', fetch);
    for (const engine of ['SPARK', 'MYSQL', 'CLICKHOUSE', 'DORIS'] as const) {
      await expect(httpWorkspaceBackend.executeQuery({ tenantId: 't1', sql: 'SELECT 1', engine })).rejects.toThrow('Trino');
      await expect(httpWorkspaceBackend.runSavedQuery({ id: 'old', engine }, {})).rejects.toThrow('Trino');
    }
    expect(fetch).not.toHaveBeenCalled();
  });
});
