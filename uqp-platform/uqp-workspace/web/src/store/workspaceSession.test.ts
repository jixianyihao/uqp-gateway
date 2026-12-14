import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { getWorkspaceBackend, setWorkspaceBackend } from '../api/backend';
import { httpWorkspaceBackend } from '../api/httpBackend';
import { useAppStore } from './appStore';

const backend = getWorkspaceBackend();
const original = useAppStore.getState();

beforeEach(() => {
  setWorkspaceBackend(httpWorkspaceBackend);
});

afterEach(() => {
  setWorkspaceBackend(backend);
  useAppStore.setState(original, true);
  vi.unstubAllGlobals();
});

describe('Workspace session', () => {
  it('keeps bootstrap, token login and logout on Workspace even when the endpoints return 404', async () => {
    const fetch = vi.fn(async (_url: string, _init: RequestInit) => Response.json({}, { status: 404 }));
    vi.stubGlobal('fetch', fetch);
    await original.bootstrapFromServer();
    expect(useAppStore.getState().authStatus).toBe('login');
    await expect(original.loginWithToken('example')).rejects.toMatchObject({ status: 404 });
    useAppStore.setState({ authStatus: 'ready' });
    await original.logoutSession();
    expect(useAppStore.getState().authStatus).toBe('ready');
    expect(fetch.mock.calls.map(([url, init]) => [url, init.method])).toEqual([
      ['/ws/api/v1/bootstrap', 'GET'],
      ['/ws/api/v1/session', 'POST'],
      ['/ws/api/v1/session', 'DELETE'],
    ]);
  });

  it('stops a delayed bootstrap at logout before it can load data', async () => {
    let resolve!: (value: Response) => void;
    const delayed = new Promise<Response>((complete) => {
      resolve = complete;
    });
    const fetch = vi.fn().mockReturnValueOnce(delayed).mockResolvedValueOnce(Response.json({}));
    vi.stubGlobal('fetch', fetch);
    const loading = original.bootstrapFromServer();
    await original.logoutSession();
    resolve(Response.json({ account: 'alice', tenantId: 'finance', role: 'platform_admin' }));
    await loading;
    expect(fetch).toHaveBeenCalledTimes(2);
    expect(useAppStore.getState()).toMatchObject({
      authStatus: 'login',
      userAccount: '',
      tenantId: '',
      userRole: 'member',
      tabs: [],
      comments: {},
      history: [],
    });
  });

  it('rejects an expired session during panel loading', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn(async (url: string) => {
        if (url.endsWith('/bootstrap')) return Response.json({ account: 'alice', tenantId: 'finance' });
        return Response.json({ code: 'TOKEN_REVOKED' }, { status: 401 });
      }),
    );
    await original.bootstrapFromServer();
    expect(useAppStore.getState()).toMatchObject({ authStatus: 'login', userAccount: '', tenantId: '', tabs: [] });
  });

  it('discards old comments and history even after the same user signs in again', async () => {
    let finish!: (value: Response) => void;
    const delayed = new Promise<Response>((complete) => {
      finish = complete;
    });
    const fetch = vi
      .fn()
      .mockReturnValueOnce(delayed)
      .mockResolvedValueOnce(Response.json({ history: [{ id: 'old' }] }));
    vi.stubGlobal('fetch', fetch);
    const pending = [original.loadQueryComments('qry-old'), original.refreshHistory()];
    original.handleSessionExpired();
    useAppStore.setState({
      authStatus: 'ready',
      userAccount: original.userAccount,
      tenantId: original.tenantId,
      comments: {},
      history: [],
    });
    finish(Response.json({ comments: [{ id: 'private', body: 'old' }] }));
    await Promise.all(pending);
    expect(useAppStore.getState().comments).toEqual({});
    expect(useAppStore.getState().history).toEqual([]);
  });

  it('only accepts tenant and role changes from the server in HTTP mode', () => {
    useAppStore.setState({ userRole: 'member', tenantId: 'sales', adminTenants: [] });
    original.setTenantId('public');
    original.setUserRole('platform_admin');
    expect(useAppStore.getState()).toMatchObject({ userRole: 'member', tenantId: 'sales', adminTenants: [] });
  });

  it('loads Workspace configuration for a token session and passes the token only once', async () => {
    const fetch = vi.fn(async (url: string, _init: RequestInit) =>
      Response.json(
        url === '/ws/api/v1/bootstrap'
          ? {
              account: 'alice',
              role: 'tenant_admin',
              tenantId: 'finance',
              adminTenants: ['finance'],
              consolePublicUrl: 'https://console.example.org/ui/',
            }
          : {},
      ),
    );
    vi.stubGlobal('fetch', fetch);
    await original.loginWithToken('example');
    expect(useAppStore.getState()).toMatchObject({
      authStatus: 'ready',
      userAccount: 'alice',
      userRole: 'tenant_admin',
      adminTenants: ['finance'],
      consolePublicUrl: 'https://console.example.org/ui/',
    });
    await original.logoutSession();
    expect(useAppStore.getState()).toMatchObject({
      authStatus: 'login',
      userRole: 'member',
      adminTenants: [],
      consolePublicUrl: '',
    });
    expect(fetch.mock.calls[0]).toEqual([
      '/ws/api/v1/session',
      expect.objectContaining({ method: 'POST', redirect: 'error', body: JSON.stringify({ token: 'example' }) }),
    ]);
    for (const [url, init] of fetch.mock.calls.slice(1)) {
      expect(url).toMatch(/^\/ws\/api\/v1\//);
      expect(init.body).toBeUndefined();
    }
  });

  it.each([undefined, '', ' ', 1, null])(
    'rejects an unresolved tenant (%s) before loading any data',
    async (tenantId) => {
      const fetch = vi.fn().mockResolvedValue(Response.json({ account: 'alice', tenantId, role: 'platform_admin' }));
      vi.stubGlobal('fetch', fetch);
      await original.bootstrapFromServer();
      expect(useAppStore.getState().authStatus).toBe('login');
      expect(fetch).toHaveBeenCalledExactlyOnceWith('/ws/api/v1/bootstrap', expect.anything());
    },
  );

  it('rejects a disabled Workspace before loading tenant data', async () => {
    const fetch = vi.fn().mockResolvedValue(
      Response.json({
        account: 'alice',
        role: 'platform_admin',
        tenantId: 'public',
        capabilities: { workspace: false },
      }),
    );
    vi.stubGlobal('fetch', fetch);
    await original.bootstrapFromServer();
    expect(useAppStore.getState().authStatus).toBe('login');
    expect(fetch).toHaveBeenCalledExactlyOnceWith('/ws/api/v1/bootstrap', expect.anything());
  });

  it('treats unrecognized roles as ordinary members', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue(
        Response.json({
          account: 'alice',
          tenantId: 'public',
          role: 'unknown',
          platformAdmin: true,
        }),
      ),
    );
    expect((await httpWorkspaceBackend.getBootstrap()).role).toBe('member');
  });
});
