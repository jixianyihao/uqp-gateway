import { afterEach, describe, expect, it, vi } from 'vitest';
import { getWorkspaceBackend, setWorkspaceBackend } from '../api/backend';
import { httpWorkspaceBackend } from '../api/httpBackend';
import { parseRouteHash } from '../lib/router';
import { defaultChart, useAppStore } from './appStore';
import { queriesInScope, queryContextChanged, queryWarehouse, savedQueryParameters } from './savedQueries';
import { SEED_QUERIES, SEED_WAREHOUSES } from './seed';
import type { SavedQuery } from './types';

const cli: SavedQuery = {
  ...SEED_QUERIES[0],
  id: 'qry-cli',
  name: '订单数',
  sql: 'SELECT status, count(*) AS total FROM orders GROUP BY status',
  owner: 'alice',
  tenantId: 'finance',
  source: 'bd-cli',
  cid: '10',
  warehouseId: 'cid-10',
  catalog: 'mysql',
  schema: 'shop',
};
const warehouses = ['tpch', 'mysql'].map((catalog) => ({
  ...SEED_WAREHOUSES[0],
  id: `cid-10-${catalog}`,
  tags: { catalog },
}));
const original = useAppStore.getState();
const backend = getWorkspaceBackend();

afterEach(() => {
  setWorkspaceBackend(backend);
  useAppStore.setState(original, true);
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

describe('bd-cli saved queries', () => {
  it('uses the signed-in account and only locates already visible queries via a link', () => {
    const shared = { ...cli, id: 'qry-shared', owner: 'bob', source: 'workspace' as const };
    const visible = [shared, cli];
    expect(queriesInScope(visible, 'mine', 'alice')).toEqual([cli]);
    expect(queriesInScope(visible, 'mine', 'bob')).toEqual([shared]);
    expect(queriesInScope(visible, 'bd-cli', 'bob')).toEqual([cli]);
    const { route, params } = parseRouteHash('#/queries?id=qry-cli');
    expect(route).toBe('queries');
    expect(queriesInScope(visible, 'favorites', 'alice', params.id)).toEqual([cli]);
    expect(queriesInScope(visible, 'all', 'alice', 'qry-invisible')).toEqual([]);
  });

  it('refreshes the HTTP list and files without touching the local draft, then opens the correct catalog', async () => {
    setWorkspaceBackend(httpWorkspaceBackend);
    const fetch = vi.fn().mockResolvedValue(Response.json({ queries: [cli] }));
    vi.stubGlobal('fetch', fetch);
    vi.spyOn(httpWorkspaceBackend, 'recordRecent').mockResolvedValue();
    const folder = original.files.find((f) => f.type === 'folder')!;
    useAppStore.setState({ userAccount: 'alice', tenantId: 'finance', warehouses, queries: [], files: [folder] });
    original.updateTab(original.tabs[0].id, { sql: 'SELECT unsaved' });
    const before = useAppStore.getState();
    await before.refreshSavedQueries();
    const after = useAppStore.getState();
    expect(after.tabs).toBe(before.tabs);
    expect(after.activeTabId).toBe(before.activeTabId);
    expect(after.queries).toEqual([cli]);
    expect(after.files).toEqual([
      folder,
      expect.objectContaining({ queryId: cli.id, source: 'bd-cli', owner: 'alice' }),
    ]);
    const tabId = after.openQueryInTab(cli.id);
    expect(useAppStore.getState().tabs.find((t) => t.id === tabId)).toMatchObject({
      warehouseId: 'cid-10-mysql',
      catalog: 'mysql',
      schema: 'shop',
      readOnly: true,
      sql: cli.sql,
    });
    expect(fetch).toHaveBeenCalledTimes(1);
    expect(fetch).toHaveBeenCalledWith('/ws/api/v1/queries', expect.objectContaining({ method: 'GET' }));
  });

  it('keeps the previous list on malformed responses and discards responses after an account switch', async () => {
    setWorkspaceBackend(httpWorkspaceBackend);
    const fetch = vi
      .fn()
      .mockResolvedValueOnce(Response.json({}))
      .mockResolvedValueOnce(Response.json({ queries: [cli] }));
    vi.stubGlobal('fetch', fetch);
    await original.refreshSavedQueries();
    expect(useAppStore.getState().queries).toBe(original.queries);
    const pending = original.refreshSavedQueries();
    useAppStore.setState({ userAccount: 'bob', queries: [] });
    await pending;
    expect(useAppStore.getState().queries).toEqual([]);
  });

  it('never falls back to an arbitrary catalog or cid', () => {
    expect(queryWarehouse({ ...cli, cid: null }, warehouses)?.id).toBe('cid-10-mysql');
    expect(queryWarehouse({ ...cli, cid: null, warehouseId: null }, warehouses)?.id).toBe('cid-10-mysql');
    expect(queryWarehouse({ ...cli, catalog: '' }, warehouses)).toBeUndefined();
    expect(queryWarehouse({ ...cli, cid: '99' }, warehouses)).toBeUndefined();
    expect(queryWarehouse({ ...cli, catalog: 'missing' }, warehouses)).toBeUndefined();
  });

  it('recognizes saved contexts with exact, legacy or absent bd-cli warehouse IDs', () => {
    const tab = { warehouseId: 'cid-10-mysql', catalog: 'mysql', schema: 'shop' };
    expect(queryContextChanged(tab, { ...cli, warehouseId: tab.warehouseId }, warehouses)).toBe(false);
    expect(queryContextChanged(tab, cli, warehouses)).toBe(false);
    expect(queryContextChanged({ ...tab, warehouseId: 'cid-10' }, cli, warehouses)).toBe(false);
    expect(queryContextChanged(tab, { ...cli, warehouseId: null }, warehouses)).toBe(false);
    expect(queryContextChanged(tab, { ...cli, warehouseId: null, cid: null }, warehouses)).toBe(false);
    expect(queryContextChanged(tab, { ...cli, catalog: '', warehouseId: null }, [warehouses[1]])).toBe(false);
  });

  it('requires saving catalog, schema, connection and engine changes even when SQL is unchanged', () => {
    const tab = { warehouseId: 'cid-10-mysql', catalog: 'mysql', schema: 'shop' };
    const other = { ...warehouses[1], cid: '42', id: 'cid-42-mysql' };
    expect(queryContextChanged({ ...tab, catalog: 'tpch' }, cli, warehouses)).toBe(true);
    expect(queryContextChanged({ ...tab, schema: 'quality' }, cli, warehouses)).toBe(true);
    expect(queryContextChanged({ ...tab, warehouseId: other.id }, cli, [...warehouses, other])).toBe(true);
    expect(queryContextChanged(tab, { ...cli, engine: 'SPARK' }, warehouses)).toBe(true);
  });

  it('saves a context-only edit with the selected engine without overwriting server SQL', async () => {
    setWorkspaceBackend(httpWorkspaceBackend);
    const spark = { ...warehouses[1], cid: '42', id: 'cid-42-mysql', engine: 'SPARK' as const };
    const sources = [...warehouses, spark];
    const saved = { ...cli, cid: spark.cid, warehouseId: spark.id, engine: spark.engine, schema: 'quality' };
    const tab = {
      ...original.tabs[0], queryId: cli.id, warehouseId: 'cid-42', catalog: cli.catalog,
      schema: saved.schema, sql: cli.sql, savedSql: cli.sql,
    };
    const update = vi.spyOn(httpWorkspaceBackend, 'updateQuery').mockResolvedValue(saved);
    useAppStore.setState({ tabs: [tab], queries: [cli], warehouses: sources });
    original.saveTab(tab.id);
    expect(update).toHaveBeenCalledWith(cli.id, {
      cid: '42', engine: 'SPARK', catalog: 'mysql', schema: 'quality', comment: expect.any(String),
    });
    await vi.waitFor(() => expect(useAppStore.getState().queries[0]).toBe(saved));
    expect(queryContextChanged(tab, saved, sources)).toBe(false);
  });

  it('detects unique bd-cli variables in numeric and quoted positions', () => {
    expect(savedQueryParameters(cli.sql)).toEqual([]);
    expect(savedQueryParameters("SELECT '${region}', ${_min1}, ${Region}, ${_min1}")).toEqual([
      'Region',
      '_min1',
      'region',
    ]);
    expect(savedQueryParameters("SELECT '${1bad}', '${a-b}', '{{name}}', ':name'")).toEqual([]);
    expect(
      savedQueryParameters("-- ${in_line_comment}\n/* ${in_block_comment} */\nSELECT \"${in_ident}\", '${real}', ${limit_n}"),
    ).toEqual(['limit_n', 'real']);
  });

  it('ignores an older refresh when the list has already changed', async () => {
    setWorkspaceBackend(httpWorkspaceBackend);
    let finish!: (queries: SavedQuery[]) => void;
    const older = new Promise<SavedQuery[]>((resolve) => {
      finish = resolve;
    });
    vi.spyOn(httpWorkspaceBackend, 'listQueries').mockReturnValueOnce(older).mockResolvedValueOnce([cli]);
    const pending = original.refreshSavedQueries();
    await original.refreshSavedQueries();
    finish([]);
    await pending;
    expect(useAppStore.getState().queries).toEqual([cli]);
  });

  it('runs by encoded ID and string parameters only, then polls the statement for chartable rows', async () => {
    const fetch = vi
      .fn()
      .mockResolvedValueOnce(Response.json({ id: 'exec-id', status: 'RUNNING' }))
      .mockResolvedValueOnce(
        Response.json({
          id: 'exec-id',
          status: 'SUCCEEDED',
          columns: [
            { name: 'status', type: 'varchar' },
            { name: 'total', type: 'bigint' },
          ],
          rows: [['PAID', 12]],
        }),
      );
    vi.stubGlobal('fetch', fetch);
    const parameters = { region: "O'Brien", minimum: '001.20' };
    const query = { ...cli, id: 'qry/test', sql: "SELECT '${region}', ${minimum}" };
    const { results } = await httpWorkspaceBackend.runSavedQuery(query, parameters);
    expect(fetch.mock.calls[0][0]).toBe('/ws/api/v1/queries/qry%2Ftest/run');
    expect(fetch.mock.calls[0][1].method).toBe('POST');
    expect(JSON.parse(fetch.mock.calls[0][1].body)).toEqual({ limit: 1000, parameters });
    expect(fetch.mock.calls[1][0]).toBe('/ws/api/v1/statements/exec-id');
    expect(fetch.mock.calls[1][1].method).toBe('GET');
    expect(results[0].rows).toEqual([['PAID', 12]]);
    expect(defaultChart(results[0])).toMatchObject({ x: 0, y: [1] });
  });

  it('never falls back to client SQL if a saved query is no longer authorized', async () => {
    const fetch = vi.fn().mockResolvedValue(Response.json({ code: 'FORBIDDEN' }, { status: 403 }));
    vi.stubGlobal('fetch', fetch);
    await expect(httpWorkspaceBackend.runSavedQuery(cli, {})).rejects.toMatchObject({ status: 403 });
    expect(fetch).toHaveBeenCalledTimes(1);
    expect(JSON.parse(fetch.mock.calls[0][1].body)).toEqual({ limit: 1000, parameters: {} });
  });

  it('still submits edited SQL through statements even when a query ID is present', async () => {
    const fetch = vi.fn().mockResolvedValue(Response.json({ id: 'edited', status: 'SUCCEEDED' }));
    vi.stubGlobal('fetch', fetch);
    const sql = 'SELECT 2';
    const { results } = await httpWorkspaceBackend.executeQuery({ sql, tenantId: cli.tenantId, queryId: cli.id });
    expect(fetch.mock.calls[0][0]).toBe('/ws/api/v1/statements');
    expect(JSON.parse(fetch.mock.calls[0][1].body)).toMatchObject({ sql, queryId: cli.id });
    expect(results[0].statementText).toBe(sql);
  });
});
