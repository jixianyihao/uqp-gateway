import { afterEach, describe, expect, it, vi } from 'vitest';
import { useAppStore } from '../store/appStore';
import { api, loadAuthConfig, loadSession, logout, refreshPendingBadge, refreshSession } from './client';

const session = {
  account: 'alice',
  platformAdmin: false,
  tenants: [{ id: 'sales', name: '销售部' }],
};

afterEach(() => {
  vi.unstubAllGlobals();
  for (const toast of useAppStore.getState().toasts) useAppStore.getState().removeToast(toast.id);
  useAppStore.setState(useAppStore.getInitialState(), true);
});

describe('终止 Trino 查询', () => {
  it.each([
    ['NETWORK', new TypeError('offline')],
    ['TIMEOUT', Object.assign(new Error('timeout'), { name: 'AbortError' })],
  ] as const)('%s 时先核对查询和占位', async (code, error) => {
    const fetcher = vi.fn().mockRejectedValue(error);
    vi.stubGlobal('fetch', fetcher);
    await expect(api.post('/api/v1/queries/cancel', { queryId: 'q1' })).rejects.toMatchObject({
      code, message: expect.stringMatching(/终止结果未确认.*操作记录.*Trino 查询状态和并发占位/),
    });
    expect(fetcher).toHaveBeenCalledTimes(1);
  });

  it.each([200, 502])('HTTP %s 缺少有效回执时不能确认终止结果', async (status) => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(new Response('<html/>', { status })));
    await expect(api.post('/api/v1/queries/cancel', { queryId: 'q1' })).rejects.toMatchObject({
      code: 'CANCEL_UNCONFIRMED',
    });
  });
});

describe('Console 会话', () => {
  it('读取 Console 登录配置，使用同源会话和请求标识完成登录与退出', async () => {
    const config = { oidcEnabled: true, allowTokenLogin: true };
    const fetcher = vi
      .fn()
      .mockResolvedValueOnce(Response.json(config))
      .mockResolvedValueOnce(Response.json({ code: 'LOGIN_REQUIRED' }, { status: 401 }))
      .mockResolvedValueOnce(Response.json(session))
      .mockResolvedValueOnce(new Response(null, { status: 204 }));
    vi.stubGlobal('fetch', fetcher);

    await expect(loadAuthConfig()).resolves.toEqual(config);
    await expect(loadSession()).rejects.toMatchObject({ status: 401 });
    useAppStore.getState().setSession(await loadSession('test-token'));
    expect(useAppStore.getState()).toMatchObject({ authStatus: 'ready', tenant: 'sales' });
    await logout();

    expect(fetcher.mock.calls.map(([url, init]) => [url, init.method])).toEqual([
      ['/api/v1/auth/config', 'GET'],
      ['/api/v1/session', 'GET'],
      ['/api/v1/session', 'POST'],
      ['/api/v1/session', 'DELETE'],
    ]);
    for (const [, init] of fetcher.mock.calls) {
      expect(init).toMatchObject({
        headers: { 'X-Requested-With': 'UQP-Console' },
        cache: 'no-store',
        credentials: 'same-origin',
      });
    }
    expect(fetcher.mock.calls[2][1]).toMatchObject({
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ token: 'test-token' }),
    });
    expect(useAppStore.getState()).toMatchObject({ authStatus: 'login', account: null, tenant: '', tenants: [] });
  });

  it('无效配置不能开启 Token 登录，非 JSON 会话不能进入控制台', async () => {
    vi.stubGlobal(
      'fetch',
      vi
        .fn()
        .mockResolvedValueOnce(Response.json({ oidcEnabled: true, allowTokenLogin: 'false' }))
        .mockResolvedValueOnce(new Response('<html></html>')),
    );
    await expect(loadAuthConfig()).rejects.toMatchObject({ code: 'INVALID_AUTH_CONFIG' });
    await expect(loadSession()).rejects.toMatchObject({ code: 'INVALID_SESSION' });
  });

  it.each([
    [401, 'LOGIN_REQUIRED', 'login'],
    [403, 'NOT_ADMIN', 'not-admin'],
  ] as const)('%s %s 清理账户、租户与审批状态', async (status, code, authStatus) => {
    useAppStore.getState().setSession(session);
    useAppStore.getState().setPendingBadge(3);
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json({ code }, { status })));

    await expect(api.get('/api/v1/usage')).rejects.toMatchObject({ code, handled: true });
    expect(useAppStore.getState()).toMatchObject({
      authStatus,
      account: null,
      platformAdmin: false,
      tenants: [],
      tenant: '',
      pendingBadge: 0,
    });
  });

  it.each([
    [403, 'PLATFORM_ADMIN_ONLY'],
    [401, 'BAD_TOKEN'],
  ] as const)('%s %s 不应清除有效的管理会话', async (status, code) => {
    useAppStore.getState().setSession(session);
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json({ code }, { status })));

    await expect(api.get('/api/v1/usage')).rejects.toMatchObject({ code, handled: false });
    expect(useAppStore.getState()).toMatchObject({ authStatus: 'ready', account: 'alice' });
  });

  it('延迟返回的会话刷新和待办不会覆盖退出后的状态', async () => {
    useAppStore.getState().setSession(session);
    vi.stubGlobal(
      'fetch',
      vi
        .fn()
        .mockResolvedValueOnce(Response.json(session))
        .mockResolvedValueOnce(Response.json({ approvals: [{ id: 1 }] })),
    );
    const pending = Promise.all([refreshSession(), refreshPendingBadge()]);
    useAppStore.getState().showLogin();
    await pending;
    expect(useAppStore.getState()).toMatchObject({ authStatus: 'login', account: null, pendingBadge: 0 });
  });
});
