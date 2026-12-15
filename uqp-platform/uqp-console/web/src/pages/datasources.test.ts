import { afterEach, describe, expect, it, vi } from 'vitest';
import { useAppStore } from '../store/appStore';
import { editableSource, matchesSource, saveTrinoSource, sourceStatus, visibleTenants } from './datasources';

const path = '/api/v1/datasources';
const lookup = { path, method: 'GET' };
const draft = {
  cid: ' 10 ',
  name: ' 维测湖仓 ',
  status: 'ACTIVE',
  catalogs: [
    { uid: 1, name: ' datalake ', permissionName: ' ' },
    { uid: 2, name: ' archive ', permissionName: ' warehouse ' },
    { uid: 3, name: ' ', permissionName: '' },
  ],
};
const expected = {
  cid: '10',
  name: '维测湖仓',
  status: 'ACTIVE',
  catalogs: [
    { name: 'datalake', permissionName: 'datalake' },
    { name: 'archive', permissionName: 'warehouse' },
  ],
};
const existing = {
  ...expected,
  engine: 'TRINO',
  status: 'INACTIVE',
  updatedAt: '2026-10-01T00:00:00Z',
  authorizedTenants: ['mobile', 'tablet'],
  adapterGroupAnalytic: 'old-analytic',
  adapterGroupServing: 'old-serving',
  trinoClusterServing: 'old-cluster',
  secrets: [{ secretVersion: 2 }],
};

function transport(directory: unknown) {
  const requests: { path: string; method?: string; body?: unknown }[] = [];
  vi.stubGlobal('fetch', async (url: string, init: RequestInit) => {
    requests.push({
      path: url,
      method: init.method,
      ...(typeof init.body === 'string' ? { body: JSON.parse(init.body) } : {}),
    });
    return Response.json(init.method === 'GET' ? directory : { status: 'ok' });
  });
  return requests;
}

afterEach(() => {
  vi.unstubAllGlobals();
  useAppStore.setState(useAppStore.getInitialState(), true);
});

describe('Trino 数据源写入', () => {
  it('新建先按 CID 查重，只 POST Trino 目录及表单可编辑字段', async () => {
    const requests = transport({ datasources: [] });
    const input = { ...existing, ...draft, engine: 'SPARK' };
    await saveTrinoSource(null, input);
    expect(requests).toEqual([lookup, { path, method: 'POST', body: { ...expected, engine: 'TRINO' } }]);
  });

  it('编辑沿用原编号和停用状态，PUT 省略引擎、租户、连接和凭据', async () => {
    const requests = transport({ datasources: [existing] });
    const input = {
      ...existing,
      ...draft,
      status: existing.status,
      cid: '11',
      authorizedTenants: [],
      analyticSecret: null,
      servingSecret: null,
    };
    await saveTrinoSource(existing, input);
    expect(requests).toEqual([lookup, { path, method: 'PUT', body: { ...expected, status: 'INACTIVE' } }]);
  });

  it('允许管理员显式启用 INACTIVE 登记', async () => {
    const requests = transport({ datasources: [existing] });
    expect(sourceStatus(existing)).toBe('off');
    expect(editableSource(existing)).toBe(true);
    await saveTrinoSource(existing, draft);
    expect(requests).toEqual([lookup, { path, method: 'PUT', body: expected }]);
  });

  it.each(['TRINO', 'SPARK', 'MYSQL'])('新建 CID 与 %s 登记冲突时不触发后端 upsert', async (engine) => {
    const requests = transport({ datasources: [{ ...existing, engine, status: 'DISABLED' }] });
    await expect(saveTrinoSource(null, draft)).rejects.toMatchObject({ code: 'CID_EXISTS', field: 'cid' });
    expect(requests).toEqual([lookup]);
  });

  it.each([
    ['SPARK', 'ACTIVE', 'on'],
    ['MYSQL', 'ACTIVE', 'on'],
    ['TRINO', 'DISABLED', 'off'],
    ['TRINO', 'NEW_STATUS', 'unknown'],
    ['TRINO', undefined, 'unknown'],
  ] as const)('%s %s 登记只读，不会被隐式启用', async (engine, status, state) => {
    const row = { ...existing, engine, status };
    const requests = transport({ datasources: [row] });
    expect(sourceStatus(row)).toBe(state);
    expect(editableSource(row)).toBe(false);
    await expect(saveTrinoSource(row, draft)).rejects.toMatchObject({ code: 'DATASOURCE_READ_ONLY' });
    expect(requests).toEqual([]);
  });

  it.each([
    ['被移除', []],
    ['引擎改变', [{ ...existing, engine: 'SPARK' }]],
    ['已启用', [{ ...existing, status: 'ACTIVE' }]],
    ['已停用锁定', [{ ...existing, status: 'DISABLED' }]],
    ['已被他人更新', [{ ...existing, updatedAt: '2026-10-01T00:00:01Z' }]],
  ] as const)('编辑中数据源%s，终止更新', async (_, datasources) => {
    const requests = transport({ datasources });
    await expect(saveTrinoSource(existing, draft)).rejects.toMatchObject({ code: 'DATASOURCE_CHANGED' });
    expect(requests).toEqual([lookup]);
  });

  it('目录响应缺少列表时不能视为空列表创建数据源', async () => {
    const requests = transport({});
    await expect(saveTrinoSource(null, draft)).rejects.toMatchObject({ code: 'INVALID_DATASOURCES' });
    expect(requests).toEqual([lookup]);
  });
});

describe('目录可见范围', () => {
  it('平台管理员可按租户编号和名称搜索，其他账号禁止用搜索推测租户', () => {
    useAppStore.setState({ tenants: [{ id: 'mobile', name: '终端部门' }] });
    expect(visibleTenants(existing)).toBe('终端部门（mobile）、tablet');
    for (const keyword of [' MOBILE ', '终端', 'tablet']) {
      expect(matchesSource(existing, keyword, true)).toBe(true);
      expect(matchesSource(existing, keyword, false)).toBe(false);
    }
    expect(matchesSource(existing, 'WAREHOUSE', false)).toBe(true);
  });

  it('明确空授权列表表示全部租户，未返回字段时不推断可见范围', () => {
    expect(visibleTenants({ ...existing, authorizedTenants: [] })).toBe('全部租户');
    expect(visibleTenants({ ...existing, authorizedTenants: undefined })).toBe('');
  });
});
