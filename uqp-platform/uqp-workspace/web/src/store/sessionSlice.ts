import type { StoreApi } from 'zustand';
import { getWorkspaceBackend } from '../api/backend';
import { httpWorkspaceBackend, WorkspaceHttpError } from '../api/httpBackend';
import { toast } from '../components/Toast';
import { loadTabsDraft, saveTabsDraft } from '../lib/drafts';
import { syncRouteHash } from '../lib/router';
import type { AppState, SessionState } from './appState';
import { loadWorkspace, type MakeTab } from './loadWorkspace';
import { queryFile } from './savedQueries';
import { withFilePaths } from './workspaceFiles';
import { CURRENT_USER, DEFAULT_CAPABILITIES, SEED_TENANTS } from './seed';

export const isHttpMode = () => getWorkspaceBackend().mode === 'http';

export function createSessionSlice(
  set: StoreApi<AppState>['setState'],
  get: StoreApi<AppState>['getState'],
  makeTab: MakeTab,
  cancelRuns: () => void,
) {
  let generation = 0;
  let queryRefreshId = 0;
  let historyRefreshId = 0;

  // A new login, even for the same account, must never receive late responses from the previous session.
  const captureSession = () => {
    const expected = generation;
    const { tenantId, userAccount } = get();
    return () => expected === generation && get().tenantId === tenantId && get().userAccount === userAccount;
  };

  const clearSession = (loginMessage: string) => {
    generation++;
    cancelRuns();
    set({
      authStatus: 'login',
      loginMessage,
      userAccount: '',
      userDisplayName: '',
      tenantId: '',
      tenants: [],
      userRole: 'member',
      adminTenants: [],
      capabilities: DEFAULT_CAPABILITIES,
      consolePublicUrl: '',
      gatewayPublicUrl: '',
      datasources: [],
      warehouses: [],
      defaultWarehouseId: '',
      files: [],
      queries: [],
      history: [],
      recents: [],
      comments: {},
      favoriteTables: [],
      tabs: [],
      activeTabId: null,
      tabHistory: [],
      splitTabId: null,
      focusedPane: 'primary',
      modal: null,
      commandPaletteOpen: false,
      globalSearchOpen: false,
    });
  };

  const load = async (id: number, token?: string) => {
    const boot =
      token === undefined ? await httpWorkspaceBackend.getBootstrap() : await httpWorkspaceBackend.login(token);
    if (id !== generation) return;
    const workspace = await loadWorkspace(boot, makeTab);
    if (id !== generation) return;
    cancelRuns();
    set(workspace);
    return boot;
  };

  const session: SessionState = {
    authStatus: isHttpMode() ? 'booting' : 'ready',
    loginMessage: '',
    userAccount: isHttpMode() ? '' : CURRENT_USER.account,
    userDisplayName: isHttpMode() ? '' : CURRENT_USER.name,
    gatewayPublicUrl: '',
    consolePublicUrl: '',
    datasources: [],
    tenantId: isHttpMode() ? '' : CURRENT_USER.tenantId,
    tenants: isHttpMode() ? [] : SEED_TENANTS,
    userRole: isHttpMode() ? 'member' : CURRENT_USER.role,
    adminTenants: [],
    capabilities: DEFAULT_CAPABILITIES,

    bootstrapFromServer: async () => {
      if (!isHttpMode()) {
        set({ authStatus: 'ready' });
        return;
      }
      set({ authStatus: 'booting' });
      const request = ++generation;
      try {
        await load(request);
      } catch (err) {
        if (request !== generation) return;
        clearSession(
          err instanceof WorkspaceHttpError && err.status === 401
            ? ''
            : err instanceof Error
              ? err.message
              : '无法获取当前会话，请重新登录。',
        );
      }
    },

    loginWithToken: async (ssoToken) => {
      const boot = await load(++generation, ssoToken);
      if (boot) toast.success('登录成功', `欢迎 ${boot.account} · 当前租户：${boot.tenantName ?? boot.tenantId}`);
    },

    handleSessionExpired: (message) => {
      if (isHttpMode() && get().authStatus !== 'login') clearSession(message || '登录已过期，请重新登录。');
    },

    logoutSession: async () => {
      if (!isHttpMode()) return;
      const id = ++generation;
      try {
        await httpWorkspaceBackend.logout();
      } catch (err) {
        if (id !== generation) return;
        if (!(err instanceof WorkspaceHttpError && err.status === 401)) {
          toast.error('退出登录失败', '无法确认工作台会话已注销，请重试。');
          return;
        }
      }
      if (id !== generation) return;
      clearSession('您已安全退出登录。');
      syncRouteHash('sql-editor', {}, true);
      set({ route: 'sql-editor', navParams: {} });
    },

    refreshWorkspaceData: async () => {
      if (!isHttpMode() || get().authStatus !== 'ready') return;
      const request = ++generation;
      try {
        await load(request);
      } catch (err) {
        if (request !== generation) return;
        if (err instanceof WorkspaceHttpError && (err.status === 401 || err.code === 'AUTHZ_UNAVAILABLE')) {
          clearSession(err.message);
        }
        throw err;
      }
    },

    refreshHistory: async () => {
      if (!isHttpMode()) return;
      const currentSession = captureSession();
      const id = ++historyRefreshId;
      const history = await httpWorkspaceBackend.listHistory(150);
      if (id === historyRefreshId && currentSession()) set({ history });
    },

    // 文件浏览器同步目录，查询列表只获取查询。两者都保留编辑器和未保存的草稿。
    refreshSavedQueries: async (includeFolders = false) => {
      const { authStatus, userAccount, tenantId, queries, files } = get();
      if (!isHttpMode() || authStatus !== 'ready') return;
      const currentSession = captureSession();
      const id = ++queryRefreshId;
      const isCurrent = () => {
        const state = get();
        return (
          currentSession() &&
          id === queryRefreshId &&
          state.authStatus === 'ready' &&
          state.userAccount === userAccount &&
          state.tenantId === tenantId &&
          state.queries === queries &&
          state.files === files
        );
      };
      try {
        const [fresh, folders] = await Promise.all([
          httpWorkspaceBackend.listQueries(),
          includeFolders ? httpWorkspaceBackend.listFolders() : undefined,
        ]);
        if (!isCurrent()) return;
        const others = files.filter((file) => file.type !== 'query' && (!folders || file.type !== 'folder'));
        set({ queries: fresh, files: withFilePaths([...others, ...(folders ?? []), ...fresh.map(queryFile)]) });
      } catch (err) {
        if (isCurrent()) toast.error('刷新查询失败', err instanceof Error ? err.message : '请稍后重试');
      }
    },

    loadQueryComments: async (queryId: string) => {
      if (!isHttpMode() || !queryId) return;
      const currentSession = captureSession();
      try {
        const list = await httpWorkspaceBackend.listComments(queryId);
        if (currentSession()) set((state) => ({ comments: { ...state.comments, [queryId]: list } }));
      } catch {
        /* ignore */
      }
    },

    // Online identity is determined by the server. These controls are for the offline preview only.
    setTenantId: (tenantId) => {
      if (isHttpMode()) return;
      const state = get();
      if (state.tenantId === tenantId || !state.tenants.some((t) => t.id === tenantId)) return;
      generation++;
      cancelRuns();
      saveTabsDraft(state.tenantId, state.userAccount, state.tabs, state.activeTabId);
      const draft = loadTabsDraft(tenantId, state.userAccount);
      const tabs = draft ? draft.tabs.map((tab) => makeTab(tab)) : [makeTab()];
      const activeTabId = tabs.find((tab) => tab.id === draft?.activeTabId)?.id ?? tabs[0].id;
      set({
        tenantId,
        tabs,
        activeTabId,
        tabHistory: [activeTabId],
        splitTabId: null,
        focusedPane: 'primary',
        adminTenants: state.userRole === 'tenant_admin' ? [tenantId] : [],
      });
    },
    setUserRole: (userRole) => {
      if (!isHttpMode()) set({ userRole, adminTenants: userRole === 'tenant_admin' ? [get().tenantId] : [] });
    },
    setCapabilities: (patch) => {
      if (!isHttpMode()) set((state) => ({ capabilities: { ...state.capabilities, ...patch } }));
    },
  };
  return { session, captureSession };
}
