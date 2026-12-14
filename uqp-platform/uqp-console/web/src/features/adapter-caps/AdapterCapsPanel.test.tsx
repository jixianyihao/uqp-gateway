import { renderToStaticMarkup } from 'react-dom/server';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { useAppStore } from '../../store/appStore';
import { AdapterCapsPanel } from './AdapterCapsPanel';
import { capTargets, loadAdapterCaps, type CapData } from './model';

const datasources: CapData['datasources'] = [
  { cid: 1, name: '未限定分析组', engine: 'SPARK' },
  { cid: 2, name: '指定分析组', engine: 'spark', adapterGroupAnalytic: 'batch' },
  { cid: 3, name: '指定在线组', engine: 'SPARK', adapterGroupAnalytic: 'other', adapterGroupServing: 'online' },
  { cid: 4, name: '业务库', engine: 'MYSQL', adapterGroupAnalytic: 'db' },
  { cid: 5, name: '在线库', engine: 'DORIS', adapterGroupServing: 'db' },
];

afterEach(() => {
  vi.unstubAllGlobals();
  useAppStore.setState(useAppStore.getInitialState(), true);
});

describe('单实例并发上限的可选数据源', () => {
  it('尚未选定 Proxy 组时不列出数据源', () => {
    expect(capTargets(undefined, datasources)).toEqual([]);
  });

  it.each([
    [{ name: 'batch', kind: 'SPARK', entry: 'analytic' }, [1, 2]],
    [{ name: 'online', kind: 'spark', entry: 'SERVING' }, [3]],
    [{ name: 'db', kind: 'DB' }, [4, 5]],
  ] as const)('按 $name 组对应入口筛选', (group, cids) => {
    expect(capTargets(group, datasources).map((source) => source.cid)).toEqual(cids);
  });
});

function mockRequests(sources = Response.json({ datasources })) {
  const fetcher = vi.fn(async (path: string) => {
    if (path === '/api/v1/adapter-groups') {
      return Response.json({ adapterGroups: [{ name: 'db' }, { name: 'batch', kind: 'spark' }] });
    }
    if (path === '/api/v1/adapter-caps') {
      return Response.json({
        adapterCaps: [
          { adapterGroup: 'db', dataSource: '4', maxConcurrencyPerInstance: 8 },
          { adapterGroup: 'deleted', dataSource: '6', maxConcurrencyPerInstance: 3 },
          { adapterGroup: 'batch', dataSource: '*', maxConcurrencyPerInstance: 12 },
        ],
      });
    }
    if (path === '/api/v1/datasources') return sources;
    throw new Error(path);
  });
  vi.stubGlobal('fetch', fetcher);
}

describe('Proxy 单实例并发上限', () => {
  it('旧版保护上限页包含 DB 组和待清理的失效配置', async () => {
    mockRequests();
    const data = await loadAdapterCaps('DB');
    expect(data.groups.map((group) => group.name)).toEqual(['db']);
    expect(data.caps.map((cap) => cap.adapterGroup)).toEqual(['db', 'deleted']);
    const view = renderToStaticMarkup(<AdapterCapsPanel section kind="DB" data={data} error={null} reload={vi.fn()} />);
    expect(view).toContain('DB Proxy 单实例并发上限');
    expect(view).toContain('业务库');
    expect(view).toContain('该 Proxy 组已不存在');
    expect(view).toContain('编号 6');
  });

  it('资源池卡片仅显示 Spark 组，保留其余数据源的上限', async () => {
    mockRequests();
    const data = await loadAdapterCaps('SPARK');
    expect(data.groups.map((group) => group.name)).toEqual(['batch']);
    expect(data.caps.map((cap) => cap.adapterGroup)).toEqual(['batch']);
    const view = renderToStaticMarkup(<AdapterCapsPanel kind="SPARK" data={data} error={null} reload={vi.fn()} />);
    expect(view).toContain('Spark Proxy 单实例并发上限');
    expect(view).toContain('该组其余数据源');
    expect(view).toContain('12 个');
  });

  it('数据源名称查询失败时继续保留上限', async () => {
    mockRequests(Response.json({ code: 'INTERNAL_ERROR' }, { status: 500 }));
    const data = await loadAdapterCaps('DB');
    expect(data.datasources).toEqual([]);
    expect(data.caps).toHaveLength(2);
  });

  it('数据源请求返回管理员权限失效时中止加载', async () => {
    useAppStore.getState().setSession({ account: 'admin', platformAdmin: true });
    mockRequests(Response.json({ code: 'NOT_ADMIN' }, { status: 403 }));
    await expect(loadAdapterCaps('DB')).rejects.toMatchObject({ handled: true, code: 'NOT_ADMIN' });
    expect(useAppStore.getState().authStatus).toBe('not-admin');
  });
});
