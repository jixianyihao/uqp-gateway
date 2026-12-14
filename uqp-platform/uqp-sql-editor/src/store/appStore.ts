import { create } from 'zustand';
import { getWorkspaceBackend } from '../api/backend';
import { httpWorkspaceBackend, WorkspaceHttpError } from '../api/httpBackend';
import type { BootstrapPayload, DatasourceEntry, QueryResult } from '../api/WorkspaceBackend';
import { toast } from '../components/Toast';
import { loadTabsDraft, saveTabsDraft } from '../lib/drafts';
import { isConsolePlane } from '../lib/plane';
import { parseRouteHash, syncRouteHash } from '../lib/router';
import { findWarehouse, queryFile, queryWarehouse, warehouseIdOf } from './savedQueries';
import {
  CURRENT_USER,
  DEFAULT_CAPABILITIES,
  DEFAULT_CATALOG,
  DEFAULT_SCHEMA,
  DEFAULT_SQL,
  DEFAULT_WAREHOUSE_ID,
  SEED_FAVORITE_TABLES,
  SEED_FILES,
  SEED_HISTORY,
  SEED_QUERIES,
  SEED_RECENTS,
  SEED_TENANTS,
  SEED_WAREHOUSES,
  hoursFromNow,
} from './seed';
import type {
  ChartConfig,
  Comment,
  EditorTab,
  HistoryEntry,
  LeftPanelId,
  ModalState,
  NavParams,
  ParameterType,
  PlatformCapabilities,
  QueryParameter,
  QuerySchedule,
  QueryVersion,
  RecentItem,
  RightPanelId,
  RouteId,
  SavedQuery,
  TabRunState,
  TenantInfo,
  UserRole,
  Warehouse,
  WorkspaceFile,
} from './types';

let counter = 0;
const uid = (prefix: string) => `${prefix}-${Date.now().toString(36)}-${(counter += 1).toString(36)}`;
const nowIso = () => new Date().toISOString();
const delay = (ms: number) => new Promise<void>((resolve) => globalThis.setTimeout(resolve, ms));

/**
 * 侧栏折叠态持久化键名。
 */
const SIDENAV_MODE_KEY = 'uqp_sidenav_mode';
const readSidebarCollapsed = (): boolean => {
  if (typeof window === 'undefined') return false;
  try {
    const raw = window.localStorage.getItem(SIDENAV_MODE_KEY);
    if (!raw) return false;
    const parsed: unknown = JSON.parse(raw);
    const value = typeof parsed === 'string' ? parsed : (parsed as { value?: string } | null)?.value;
    return value === 'collapsed';
  } catch {
    return false;
  }
};
const writeSidebarCollapsed = (collapsed: boolean): void => {
  if (typeof window === 'undefined') return;
  try {
    window.localStorage.setItem(SIDENAV_MODE_KEY, JSON.stringify({ version: 1, value: collapsed ? 'collapsed' : 'expanded' }));
  } catch {
    /* 隐私模式等场景下忽略 */
  }
};

const emptyRun = (): TabRunState => ({
  phase: 'idle',
  startedAt: null,
  durationMs: null,
  results: [],
  activeResult: 0,
  error: null,
  view: 'grid',
  chart: { type: 'bar', x: null, y: [], group: null },
  selectedRow: null,
  sort: null,
  executedSql: '',
});

const makeTab = (partial: Partial<EditorTab> = {}): EditorTab => ({
  id: uid('tab'),
  title: '未命名查询',
  queryId: null,
  sql: DEFAULT_SQL,
  savedSql: DEFAULT_SQL,
  catalog: DEFAULT_CATALOG,
  schema: DEFAULT_SCHEMA,
  warehouseId: DEFAULT_WAREHOUSE_ID,
  readOnly: true,
  limit: 1000,
  parameters: [],
  run: emptyRun(),
  versions: [],
  pinned: false,
  createdAt: nowIso(),
  ...partial,
});

const nextVersion = (versions: QueryVersion[], sql: string, author: string, comment: string): QueryVersion => ({
  id: uid('ver'),
  version: versions.reduce((max, v) => Math.max(max, v.version), 0) + 1,
  sql,
  savedAt: nowIso(),
  author,
  comment,
});

/** 运行中的查询控制器，按标签 id 索引。 */
const runControllers = new Map<string, AbortController>();
/** 仓库状态流转的令牌，防止过期的定时器覆盖新状态。 */
const warehouseTokens = new Map<string, number>();
/** 进行中的仓库启动 Promise，避免重复启动时提前执行查询。 */
const warehouseStartPromises = new Map<string, Promise<void>>();

function coerceParameter(param: QueryParameter): string | number | boolean | null {
  const raw = param.value.trim();
  if (raw === '') return null;
  if (param.type === 'number') {
    const value = Number(raw);
    return Number.isFinite(value) ? value : raw;
  }
  if (param.type === 'boolean') return raw.toLowerCase() === 'true' || raw === '1';
  return raw;
}

function parameterValues(parameters: QueryParameter[]): Record<string, string | number | boolean | null> {
  const values: Record<string, string | number | boolean | null> = {};
  for (const param of parameters) {
    if (param.name) values[param.name] = coerceParameter(param);
  }
  return values;
}

/** 把 SQL 里的 ${name} / '${name}' / :name / {{name}} 占位符解析成参数列表（忽略注释与双引号标识符）。 */
export function detectParameters(sql: string): string[] {
  const withoutCommentsAndIdents = sql.replace(/--[^\n]*|\/\*[\s\S]*?\*\/|"(?:""|[^"])*"|`[^`]*`/g, ' ');
  const names = new Set<string>();
  const dollarQuoted = /'\$\{([A-Za-z_][A-Za-z0-9_]*)\}'/g;
  const dollarBare = /\$\{([A-Za-z_][A-Za-z0-9_]*)\}/g;
  for (const match of withoutCommentsAndIdents.matchAll(dollarQuoted)) {
    names.add(match[1]);
  }
  const cleaned = withoutCommentsAndIdents.replace(/'(?:''|[^'])*'/g, ' ');
  const colon = /(?<!:):([A-Za-z_][A-Za-z0-9_]*)/g;
  const braces = /\{\{\s*([A-Za-z_][A-Za-z0-9_]*)\s*\}\}/g;
  for (const pattern of [dollarBare, colon, braces]) {
    let match: RegExpExecArray | null = pattern.exec(cleaned);
    while (match !== null) {
      names.add(match[1]);
      match = pattern.exec(cleaned);
    }
  }
  return [...names];
}

export const defaultChart = (result: QueryResult): ChartConfig => {
  const numeric: number[] = [];
  result.columns.forEach((col, i) => {
    if (/int|double|decimal|float|numeric/i.test(col.type)) numeric.push(i);
  });
  const x = result.columns.findIndex((col) => !/int|double|decimal|float|numeric/i.test(col.type));
  return { type: 'bar', x: x >= 0 ? x : 0, y: numeric.slice(0, 1), group: null };
};

export interface AppState {
  /* ---------- 真实认证会话、租户、角色与能力开关 ---------- */
  authStatus: 'booting' | 'login' | 'ready';
  loginMessage: string;
  userAccount: string;
  userDisplayName: string;
  visibleGovTenants: Array<{ id: string; name: string }>;
  reloadSeconds: number;
  dayOffset: string;
  sessionExpiresAt: string | null;
  gatewayPublicUrl: string;
  consolePublicUrl: string;
  datasources: DatasourceEntry[];
  bootstrapFromServer: () => Promise<void>;
  loginWithToken: (ssoToken: string) => Promise<void>;
  logoutSession: () => Promise<void>;
  handleSessionExpired: (message?: string) => void;
  refreshWorkspaceData: () => Promise<void>;
  refreshSavedQueries: () => Promise<void>;
  refreshHistory: () => Promise<void>;
  loadQueryComments: (queryId: string) => Promise<void>;

  tenantId: string;
  tenants: TenantInfo[];
  userRole: UserRole;
  adminTenants: string[];
  capabilities: PlatformCapabilities;
  setTenantId: (tenantId: string) => void;
  setUserRole: (role: UserRole) => void;
  setCapabilities: (capabilities: Partial<PlatformCapabilities>) => void;

  /* ---------- 导航 ---------- */
  route: RouteId;
  navParams: NavParams;
  navigate: (route: RouteId, params?: NavParams, options?: { syncUrl?: boolean; replace?: boolean }) => void;
  setNavParam: (key: keyof NavParams, value: string | undefined) => void;

  /* ---------- 外壳 ---------- */
  sidebarCollapsed: boolean;
  setSidebarCollapsed: (collapsed: boolean) => void;
  toggleSidebar: () => void;
  /** 分组标题的折叠状态（Analytics / Lakehouse / …）。 */
  navGroupCollapsed: Record<string, boolean>;
  toggleNavGroup: (label: string) => void;
  topNavHidden: boolean;
  toggleTopNav: () => void;

  /* ---------- 编辑器标签 ---------- */
  tabs: EditorTab[];
  activeTabId: string | null;
  /** 最近使用顺序（末尾最新），用于 Ctrl+E。 */
  tabHistory: string[];
  splitTabId: string | null;
  splitDirection: 'horizontal' | 'vertical';
  focusedPane: 'primary' | 'secondary';
  newTab: (partial?: Partial<EditorTab>) => string;
  openQueryInTab: (queryId: string) => string | null;
  openTablePreview: (fqn: string) => string | null;
  closeTab: (id: string) => void;
  closeOtherTabs: (id: string) => void;
  closeAllTabs: () => void;
  setActiveTab: (id: string, pane?: 'primary' | 'secondary') => void;
  updateTab: (id: string, patch: Partial<EditorTab>) => void;
  moveTab: (from: number, to: number) => void;
  duplicateTab: (id: string) => string | null;
  setSplitTab: (id: string | null) => void;
  setSplitDirection: (direction: 'horizontal' | 'vertical') => void;
  setFocusedPane: (pane: 'primary' | 'secondary') => void;
  openRecentTab: () => void;

  /* ---------- 编辑器面板 ---------- */
  leftPanel: LeftPanelId | null;
  rightPanel: RightPanelId | null;
  outputOpen: boolean;
  outputHeight: number;
  setLeftPanel: (id: LeftPanelId | null) => void;
  toggleLeftPanel: (id: LeftPanelId) => void;
  setRightPanel: (id: RightPanelId | null) => void;
  toggleRightPanel: (id: RightPanelId) => void;
  setOutputOpen: (open: boolean) => void;
  setOutputHeight: (height: number) => void;

  /* ---------- 运行 ---------- */
  runTab: (id: string, options?: { sql?: string; limit?: number | null }) => Promise<void>;
  cancelRun: (id: string) => void;
  setTabRun: (id: string, patch: Partial<TabRunState>) => void;

  /* ---------- 保存 ---------- */
  saveTab: (id: string) => void;
  saveTabAs: (id: string, name: string, description?: string) => void;
  revertTabToVersion: (id: string, versionId: string) => void;
  setTabParameters: (id: string, parameters: QueryParameter[]) => void;

  /* ---------- 查询 ---------- */
  queries: SavedQuery[];
  createQuery: (input: {
    name: string;
    description?: string;
    sql: string;
    catalog: string;
    schema: string;
    warehouseId: string | null;
  }) => SavedQuery;
  updateQuery: (id: string, patch: Partial<SavedQuery>) => void;
  deleteQuery: (id: string) => void;
  duplicateQuery: (id: string) => SavedQuery | null;
  toggleQueryFavorite: (id: string) => void;
  setQuerySchedule: (id: string, schedule: QuerySchedule | null) => void;

  /* ---------- 历史 ---------- */
  history: HistoryEntry[];
  deleteHistory: (id: string) => void;
  clearHistory: () => void;

  /* ---------- 仓库 ---------- */
  warehouses: Warehouse[];
  defaultWarehouseId: string;
  startWarehouse: (id: string, options?: { silent?: boolean }) => Promise<void>;
  stopWarehouse: (id: string) => Promise<void>;
  createWarehouse: (input: {
    name: string;
    kind: Warehouse['kind'];
    size: string;
    autoStopMinutes: number;
    minClusters: number;
    maxClusters: number;
    description: string;
    cid?: string;
    engine?: Warehouse['engine'];
  }) => Warehouse;
  updateWarehouse: (id: string, patch: Partial<Warehouse>) => void;
  deleteWarehouse: (id: string) => void;
  setDefaultWarehouse: (id: string) => void;

  /* ---------- 工作区文件 ---------- */
  files: WorkspaceFile[];
  createFolder: (parentId: string | null, name: string) => WorkspaceFile | null;
  renameFile: (id: string, name: string) => void;
  deleteFile: (id: string) => void;
  moveFile: (id: string, parentId: string | null) => void;

  /* ---------- 表与最近访问 ---------- */
  favoriteTables: string[];
  toggleFavoriteTable: (fqn: string) => void;
  recents: RecentItem[];
  addRecent: (item: Omit<RecentItem, 'id' | 'openedAt' | 'tenantId'>) => void;
  removeRecent: (id: string) => void;
  clearRecents: () => void;

  /* ---------- 评论 ---------- */
  comments: Record<string, Comment[]>;
  addComment: (key: string, body: string) => void;
  resolveComment: (key: string, id: string) => void;
  deleteComment: (key: string, id: string) => void;

  /* ---------- 全局浮层 ---------- */
  commandPaletteOpen: boolean;
  setCommandPaletteOpen: (open: boolean) => void;
  globalSearchOpen: boolean;
  setGlobalSearchOpen: (open: boolean) => void;
  modal: ModalState;
  setModal: (modal: ModalState) => void;
}

const initialParsedRoute = parseRouteHash();
const restoredDraft = loadTabsDraft(CURRENT_USER.tenantId, CURRENT_USER.account);
const initialTabs: EditorTab[] = restoredDraft
  ? restoredDraft.tabs.map((draft) =>
      makeTab({
        id: draft.id,
        title: draft.title,
        queryId: draft.queryId,
        sql: draft.sql,
        savedSql: draft.savedSql,
        catalog: draft.catalog,
        schema: draft.schema,
        warehouseId: draft.warehouseId,
        readOnly: draft.readOnly,
        limit: draft.limit,
        parameters: draft.parameters,
        pinned: draft.pinned,
        createdAt: draft.createdAt,
      }),
    )
  : [makeTab()];
const initialActiveTabId =
  restoredDraft?.activeTabId && initialTabs.some((t) => t.id === restoredDraft.activeTabId)
    ? restoredDraft.activeTabId
    : initialTabs[0].id;

export const useAppStore = create<AppState>((set, get) => {
  const patchTab = (id: string, patch: Partial<EditorTab>) =>
    set((state) => ({ tabs: state.tabs.map((tab) => (tab.id === id ? { ...tab, ...patch } : tab)) }));

  const pushHistory = (
    tab: EditorTab,
    executedSql: string,
    entry: Omit<HistoryEntry, 'id' | 'tenantId' | 'name' | 'sql' | 'catalog' | 'schema' | 'warehouseId' | 'user'>,
  ) => {
    const query = tab.queryId ? get().queries.find((q) => q.id === tab.queryId) : undefined;
      const item: HistoryEntry = {
        id: uid('hist'),
        tenantId: get().tenantId,
        name: query?.name ?? tab.title,
        sql: executedSql || tab.sql,
        catalog: tab.catalog,
        schema: tab.schema,
        warehouseId: tab.warehouseId,
        user: get().userAccount || CURRENT_USER.account,
        ...entry,
      };
    set((state) => ({ history: [item, ...state.history] }));
  };

  const isHttpMode = () => getWorkspaceBackend().mode === 'http';
  let queryRefreshId = 0;

  const applyBootstrapAndLoad = async (boot: BootstrapPayload) => {
    const draft = loadTabsDraft(boot.tenantId, boot.account);
    const [datasources, folders, queries, history, recents, favTables] = await Promise.all([
      httpWorkspaceBackend.listDatasources().catch(() => [] as DatasourceEntry[]),
      httpWorkspaceBackend.listFolders().catch(() => [] as WorkspaceFile[]),
      httpWorkspaceBackend.listQueries().catch(() => [] as SavedQuery[]),
      httpWorkspaceBackend.listHistory(150).catch(() => [] as HistoryEntry[]),
      httpWorkspaceBackend.listRecents().catch(() => [] as RecentItem[]),
      httpWorkspaceBackend.listFavoriteTables().catch(() => [] as string[]),
    ]);

    const ENGINE_PRIORITY: Record<string, number> = { TRINO: 0, SPARK: 1, MYSQL: 2, DORIS: 3, CLICKHOUSE: 4 };
    const sortedDatasources = [...datasources].sort((a, b) => {
      const ea = ENGINE_PRIORITY[a.engine] ?? 9;
      const eb = ENGINE_PRIORITY[b.engine] ?? 9;
      if (ea !== eb) return ea - eb;
      if (a.engine === 'TRINO') {
        const am = a.catalog === 'memory' ? 1 : 0;
        const bm = b.catalog === 'memory' ? 1 : 0;
        if (am !== bm) return am - bm;
      }
      return Number(a.cid) - Number(b.cid) || a.catalog.localeCompare(b.catalog);
    });

    const realWarehouses: Warehouse[] = sortedDatasources.map((ds) => ({
      id: warehouseIdOf(ds.cid, ds.catalog),
      cid: ds.cid,
      engine: ds.engine,
      name: `${ds.name}（${ds.catalog}）`,
      kind: ds.engine === 'SPARK' ? 'Spark' : ds.engine === 'TRINO' ? 'Trino' : 'DBProxy',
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
    const defaultDs = sortedDatasources[0];

    const starterSql = defaultDs
      ? `-- 当前数据源：${defaultDs.name}（编号 ${defaultDs.cid} · ${defaultDs.engine}）\n${defaultDs.engine === 'TRINO' ? `SHOW SCHEMAS FROM "${defaultDs.catalog}";\n` : 'SHOW DATABASES;\n'}`
      : 'SELECT 1 AS ok;\n';

    const restoredTabs: EditorTab[] = draft
      ? draft.tabs.map((d) =>
          makeTab({
            ...d,
            warehouseId: d.warehouseId ? queryWarehouse(d, realWarehouses)?.id ?? null : null,
            catalog: d.catalog || defaultDs?.catalog || '',
            schema: d.schema || '',
            readOnly: d.readOnly ?? true,
          }),
        )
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

    set({
      authStatus: 'ready',
      loginMessage: '',
      userAccount: boot.account,
      userDisplayName: boot.displayName || boot.account,
      tenantId: boot.tenantId,
      tenants: boot.tenants,
      userRole: boot.role,
      adminTenants: boot.adminTenants ?? [],
      visibleGovTenants: boot.visibleTenants ?? [],
      reloadSeconds: boot.reloadSeconds ?? 10,
      dayOffset: boot.dayOffset ?? '+08:00',
      sessionExpiresAt: boot.expiresAt ?? null,
      gatewayPublicUrl: boot.gatewayPublicUrl ?? '',
      consolePublicUrl: boot.consolePublicUrl ?? '',
      capabilities: boot.capabilities,
      datasources: sortedDatasources,
      warehouses: realWarehouses,
      defaultWarehouseId: defaultWh,
      files: [...folders, ...queries.map(queryFile)],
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
    });
  };

  return {
    /* ---------- 真实认证会话、租户、角色与能力开关 ---------- */
    authStatus: isHttpMode() ? 'booting' : 'ready',
    loginMessage: '',
    userAccount: isHttpMode() ? '' : CURRENT_USER.account,
    userDisplayName: isHttpMode() ? '' : CURRENT_USER.name,
    visibleGovTenants: isHttpMode() ? [] : SEED_TENANTS.map((t) => ({ id: t.id, name: t.name })),
    reloadSeconds: 10,
    dayOffset: '+08:00',
    sessionExpiresAt: null,
    gatewayPublicUrl: '',
    consolePublicUrl: '',
    datasources: [],

    bootstrapFromServer: async () => {
      if (!isHttpMode()) {
        set({ authStatus: 'ready' });
        return;
      }
      set({ authStatus: 'booting' });
      const loadConsoleSession = async (): Promise<boolean> => {
        try {
          const resp = await fetch('/api/v1/session', { credentials: 'same-origin', cache: 'no-store' });
          if (resp.ok) {
            const s = (await resp.json()) as Record<string, unknown>;
            const platformAdmin = Boolean(s.platformAdmin);
            const visible = Array.isArray(s.tenants) ? (s.tenants as Array<{ id: string; name: string }>) : [];
            const curRoute = get().route;
            const nextRoute: RouteId = curRoute.startsWith('gov-') ? curRoute : 'gov-overview';
            set({
              authStatus: 'ready',
              loginMessage: '',
              userAccount: String(s.account ?? ''),
              userDisplayName: String(s.account ?? ''),
              tenantId: visible[0]?.id ?? 'public',
              userRole: platformAdmin ? 'platform_admin' : 'tenant_admin',
              adminTenants: [],
              visibleGovTenants: visible,
              reloadSeconds: Number(s.reloadSeconds ?? 10),
              dayOffset: String(s.dayOffset ?? '+08:00'),
              sessionExpiresAt: typeof s.expiresAt === 'string' ? s.expiresAt : null,
              capabilities: {
                workspace: false,
                governance: true,
                dashboards: false,
                notebooks: false,
                jobs: false,
                lakehouseFull: false,
              },
              route: nextRoute,
            });
            return true;
          }
        } catch {
          /* fall through to login */
        }
        return false;
      };

      if (isConsolePlane()) {
        const ok = await loadConsoleSession();
        if (!ok) set({ authStatus: 'login', loginMessage: '' });
        return;
      }

      try {
        const boot = await httpWorkspaceBackend.getBootstrap();
        await applyBootstrapAndLoad(boot);
      } catch (err: unknown) {
        if (err instanceof WorkspaceHttpError && err.status === 404) {
          // 直接访问 uqp-console /ui/ 时（无 uqp-workspace 入口），自动回退到治理会话模式
          const ok = await loadConsoleSession();
          if (!ok) set({ authStatus: 'login', loginMessage: '' });
          return;
        }
        if (err instanceof WorkspaceHttpError && err.status === 401) {
          set({ authStatus: 'login', loginMessage: '' });
          return;
        }
        set({
          authStatus: 'login',
          loginMessage: err instanceof Error ? err.message : '无法获取当前会话，请重新登录。',
        });
      }
    },

    loginWithToken: async (ssoToken: string) => {
      const loginConsoleDirectly = async () => {
        const resp = await fetch('/api/v1/session', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
          credentials: 'same-origin',
          body: JSON.stringify({ token: ssoToken }),
        });
        if (!resp.ok) {
          const payload = (await resp.json().catch(() => null)) as { message?: string } | null;
          throw new Error(payload?.message || `登录失败（HTTP ${resp.status}）`);
        }
        await get().bootstrapFromServer();
        toast.success('登录成功', '已进入平台治理视图');
      };

      if (isConsolePlane()) {
        await loginConsoleDirectly();
        return;
      }

      try {
        const boot = await httpWorkspaceBackend.login(ssoToken);
        await applyBootstrapAndLoad(boot);
        toast.success('登录成功', `欢迎 ${boot.account} · 当前租户：${boot.tenantName ?? boot.tenantId}`);
      } catch (err: unknown) {
        if (err instanceof WorkspaceHttpError && err.status === 404) {
          await loginConsoleDirectly();
          return;
        }
        throw err;
      }
    },

    handleSessionExpired: (message) => {
      if (!isHttpMode()) return;
      if (get().authStatus === 'login') return;
      set({
        authStatus: 'login',
        loginMessage: message || '登录已过期，请重新登录。',
      });
    },

    refreshHistory: async () => {
      if (!isHttpMode()) return;
      const hist = await httpWorkspaceBackend.listHistory(150);
      set({ history: hist });
    },

    logoutSession: async () => {
      queryRefreshId++;
      if (isHttpMode()) {
        const consoleOnly = isConsolePlane() || get().capabilities.workspace === false;
        if (consoleOnly) {
          await fetch('/api/v1/session', { method: 'DELETE', credentials: 'same-origin' }).catch(() => undefined);
        } else {
          try {
            await httpWorkspaceBackend.logout();
          } catch {
            await fetch('/api/v1/session', { method: 'DELETE', credentials: 'same-origin' }).catch(() => undefined);
          }
        }
        const defaultRoute: RouteId = consoleOnly ? 'gov-overview' : 'sql-editor';
        syncRouteHash(defaultRoute, {}, true);
        set({
          authStatus: 'login',
          loginMessage: '您已安全退出登录。',
          adminTenants: [],
          route: defaultRoute,
          navParams: {},
          queries: [],
          files: [],
          history: [],
          recents: [],
          datasources: [],
          warehouses: [],
        });
      }
    },

    refreshWorkspaceData: async () => {
      if (!isHttpMode()) return;
      const boot = await httpWorkspaceBackend.getBootstrap();
      await applyBootstrapAndLoad(boot);
    },

    // CLI 可在当前页面打开期间新增查询。只同步查询列表，不重建编辑器和未保存的草稿。
    refreshSavedQueries: async () => {
      const { authStatus, capabilities, userAccount, tenantId, queries } = get();
      if (!isHttpMode() || authStatus !== 'ready' || capabilities.workspace === false) return;
      const id = ++queryRefreshId;
      const isCurrent = () => {
        const state = get();
        return (
          id === queryRefreshId &&
          state.authStatus === 'ready' &&
          state.userAccount === userAccount &&
          state.tenantId === tenantId &&
          state.queries === queries
        );
      };
      try {
        const fresh = await httpWorkspaceBackend.listQueries();
        if (!isCurrent()) return;
        const otherFiles = get().files.filter((file) => file.type !== 'query');
        set({ queries: fresh, files: [...otherFiles, ...fresh.map(queryFile)] });
      } catch (err) {
        if (isCurrent()) toast.error('刷新查询失败', err instanceof Error ? err.message : '请稍后重试');
      }
    },

    loadQueryComments: async (queryId: string) => {
      if (!isHttpMode() || !queryId) return;
      try {
        const list = await httpWorkspaceBackend.listComments(queryId);
        set((state) => ({ comments: { ...state.comments, [queryId]: list } }));
      } catch {
        /* ignore */
      }
    },

    tenantId: CURRENT_USER.tenantId,
    tenants: SEED_TENANTS,
    userRole: CURRENT_USER.role,
    adminTenants: [],
    capabilities: DEFAULT_CAPABILITIES,
    setTenantId: (nextTenantId) => {
      const state = get();
      if (state.tenantId === nextTenantId) return;
      // 按 租户 × 账号 隔离保存当前租户草稿，并恢复目标租户草稿
      saveTabsDraft(state.tenantId, CURRENT_USER.account, state.tabs, state.activeTabId);
      const loaded = loadTabsDraft(nextTenantId, CURRENT_USER.account);
      const nextTabs: EditorTab[] = loaded
        ? loaded.tabs.map((draft) =>
            makeTab({
              id: draft.id,
              title: draft.title,
              queryId: draft.queryId,
              sql: draft.sql,
              savedSql: draft.savedSql,
              catalog: draft.catalog,
              schema: draft.schema,
              warehouseId: draft.warehouseId,
              readOnly: draft.readOnly,
              limit: draft.limit,
              parameters: draft.parameters,
              pinned: draft.pinned,
              createdAt: draft.createdAt,
            }),
          )
        : [makeTab()];
      const nextActive =
        loaded?.activeTabId && nextTabs.some((t) => t.id === loaded.activeTabId) ? loaded.activeTabId : nextTabs[0].id;
      set({
        tenantId: nextTenantId,
        tabs: nextTabs,
        activeTabId: nextActive,
        tabHistory: [nextActive],
        splitTabId: null,
        focusedPane: 'primary',
      });
    },
    setUserRole: (userRole) => set({ userRole }),
    setCapabilities: (patch) => set((state) => ({ capabilities: { ...state.capabilities, ...patch } })),

    /* ---------- 导航 ---------- */
    route: initialParsedRoute.route,
    navParams: initialParsedRoute.params,
    navigate: (route, params, options) => {
      const nextParams = params ?? {};
      if (options?.syncUrl !== false) syncRouteHash(route, nextParams, options?.replace);
      set({ route, navParams: nextParams });
    },
    setNavParam: (key, value) =>
      set((state) => {
        const next = { ...state.navParams };
        if (value === undefined) delete next[key];
        else next[key] = value;
        syncRouteHash(state.route, next, true);
        return { navParams: next };
      }),

    /* ---------- 外壳 ---------- */
    sidebarCollapsed: readSidebarCollapsed(),
    setSidebarCollapsed: (collapsed) => {
      writeSidebarCollapsed(collapsed);
      set({ sidebarCollapsed: collapsed });
    },
    toggleSidebar: () => {
      const next = !get().sidebarCollapsed;
      writeSidebarCollapsed(next);
      set({ sidebarCollapsed: next });
    },
    navGroupCollapsed: {},
    toggleNavGroup: (label) =>
      set((state) => ({ navGroupCollapsed: { ...state.navGroupCollapsed, [label]: !state.navGroupCollapsed[label] } })),
    topNavHidden: false,
    toggleTopNav: () => set((state) => ({ topNavHidden: !state.topNavHidden })),

    /* ---------- 编辑器标签 ---------- */
    tabs: initialTabs,
    activeTabId: initialActiveTabId,
    tabHistory: [initialActiveTabId],
    splitTabId: null,
    splitDirection: 'horizontal',
    focusedPane: 'primary',

    newTab: (partial) => {
      const current = get();
      const defaultWhId = current.defaultWarehouseId || current.warehouses[0]?.id || DEFAULT_WAREHOUSE_ID;
      const defaultWh = current.warehouses.find((w) => w.id === defaultWhId);
      const httpDefaults: Partial<EditorTab> = isHttpMode()
        ? {
            sql: '',
            savedSql: '',
            warehouseId: defaultWh?.id ?? null,
            catalog: defaultWh?.tags?.catalog ?? '',
            schema: '',
            readOnly: true,
          }
        : {
            warehouseId: defaultWhId,
            readOnly: true,
          };
      const tab = makeTab({ ...httpDefaults, ...partial });
      syncRouteHash('sql-editor');
      set((state) => ({
        tabs: [...state.tabs, tab],
        activeTabId: tab.id,
        tabHistory: [...state.tabHistory.filter((id) => id !== tab.id), tab.id],
        focusedPane: 'primary',
        route: 'sql-editor',
        navParams: {},
      }));
      return tab.id;
    },

    openQueryInTab: (queryId) => {
      const state = get();
      const query = state.queries.find((q) => q.id === queryId);
      if (!query) return null;
      const existing = state.tabs.find((tab) => tab.queryId === queryId);
      if (existing) {
        syncRouteHash('sql-editor', { id: query.id });
        set({
          activeTabId: existing.id,
          tabHistory: [...state.tabHistory.filter((id) => id !== existing.id), existing.id],
          focusedPane: 'primary',
          route: 'sql-editor',
          navParams: { id: query.id },
        });
        return existing.id;
      }
      const warehouse = queryWarehouse(query, state.warehouses);
      const unbound = !query.cid && !query.warehouseId && !query.catalog && query.source !== 'bd-cli';
      const tab = makeTab({
        title: query.name,
        queryId: query.id,
        sql: query.sql,
        savedSql: query.sql,
        catalog: query.catalog || warehouse?.tags.catalog || '',
        schema: query.schema,
        warehouseId: warehouse?.id ?? (unbound ? state.defaultWarehouseId : null),
        versions: query.versions,
      });
      syncRouteHash('sql-editor', { id: query.id });
      set({
        tabs: [...state.tabs, tab],
        activeTabId: tab.id,
        tabHistory: [...state.tabHistory, tab.id],
        focusedPane: 'primary',
        route: 'sql-editor',
        navParams: { id: query.id },
      });
      get().addRecent({ kind: 'query', refId: query.id, name: query.name, path: query.owner });
      return tab.id;
    },

    openTablePreview: (fqn) => {
      const [catalog, schema, table] = fqn.split('.');
      if (!catalog || !schema || !table) return null;
      const sql = `-- 预览数据表 ${fqn}\nSELECT *\nFROM ${fqn}\nLIMIT 100;\n`;
      const matchedWh = get().warehouses.find((w) => w.tags.catalog === catalog);
      const id = get().newTab({
        title: table,
        sql,
        savedSql: sql,
        catalog,
        schema,
        ...(matchedWh ? { warehouseId: matchedWh.id } : {}),
      });
      get().addRecent({ kind: 'table', refId: fqn, name: table, path: `${catalog}.${schema}` });
      return id;
    },

    closeTab: (id) =>
      set((state) => {
        const index = state.tabs.findIndex((tab) => tab.id === id);
        if (index < 0) return state;
        runControllers.get(id)?.abort();
        runControllers.delete(id);
        const tabs = state.tabs.filter((tab) => tab.id !== id);
        const tabHistory = state.tabHistory.filter((tabId) => tabId !== id);
        let activeTabId = state.activeTabId;
        if (activeTabId === id) {
          const fallback = tabHistory[tabHistory.length - 1] ?? tabs[Math.min(index, tabs.length - 1)]?.id ?? null;
          activeTabId = fallback ?? null;
        }
        const splitTabId = state.splitTabId === id ? null : state.splitTabId;
        return {
          tabs,
          tabHistory,
          activeTabId,
          splitTabId,
          focusedPane: splitTabId ? state.focusedPane : 'primary',
        };
      }),

    closeOtherTabs: (id) =>
      set((state) => {
        const keep = state.tabs.filter((tab) => tab.id === id || tab.pinned);
        const keepIds = new Set(keep.map((tab) => tab.id));
        for (const tab of state.tabs) {
          if (!keepIds.has(tab.id)) {
            runControllers.get(tab.id)?.abort();
            runControllers.delete(tab.id);
          }
        }
        return {
          tabs: keep,
          activeTabId: keepIds.has(state.activeTabId ?? '') ? state.activeTabId : id,
          tabHistory: state.tabHistory.filter((tabId) => keepIds.has(tabId)),
          splitTabId: state.splitTabId && keepIds.has(state.splitTabId) ? state.splitTabId : null,
        };
      }),

    closeAllTabs: () => {
      for (const tab of get().tabs) runControllers.get(tab.id)?.abort();
      runControllers.clear();
      set({ tabs: [], activeTabId: null, tabHistory: [], splitTabId: null, focusedPane: 'primary' });
    },

    setActiveTab: (id, pane) =>
      set((state) => {
        if (!state.tabs.some((tab) => tab.id === id)) return state;
        const targetPane = pane ?? state.focusedPane;
        if (targetPane === 'secondary' && state.splitTabId) {
          return { splitTabId: id, focusedPane: 'secondary' };
        }
        return {
          activeTabId: id,
          focusedPane: 'primary',
          tabHistory: [...state.tabHistory.filter((tabId) => tabId !== id), id],
        };
      }),

    updateTab: (id, patch) => {
      if (patch.warehouseId !== undefined) {
        const state = get();
        const existing = state.tabs.find((t) => t.id === id);
        if (existing && patch.warehouseId !== existing.warehouseId) {
          const nextWh = findWarehouse(state.warehouses, patch.warehouseId, patch.catalog);
          const merged: Partial<EditorTab> = {
            ...patch,
            ...(nextWh ? { warehouseId: nextWh.id } : {}),
            ...(patch.catalog === undefined ? { catalog: nextWh?.tags.catalog ?? '' } : {}),
            ...(patch.schema === undefined ? { schema: '' } : {}),
          };
          patchTab(id, merged);
          return;
        }
      }
      patchTab(id, patch);
    },

    moveTab: (from, to) =>
      set((state) => {
        if (from === to || from < 0 || to < 0 || from >= state.tabs.length || to >= state.tabs.length) return state;
        const tabs = [...state.tabs];
        const [moved] = tabs.splice(from, 1);
        tabs.splice(to, 0, moved);
        return { tabs };
      }),

    duplicateTab: (id) => {
      const tab = get().tabs.find((t) => t.id === id);
      if (!tab) return null;
      const copy = makeTab({
        title: `${tab.title}（副本）`,
        sql: tab.sql,
        savedSql: tab.sql,
        catalog: tab.catalog,
        schema: tab.schema,
        warehouseId: tab.warehouseId,
        limit: tab.limit,
        parameters: tab.parameters,
      });
      set((state) => ({
        tabs: [...state.tabs, copy],
        activeTabId: copy.id,
        tabHistory: [...state.tabHistory, copy.id],
      }));
      return copy.id;
    },

    setSplitTab: (id) =>
      set((state) => {
        if (id === null) return { splitTabId: null, focusedPane: 'primary' };
        if (id === state.activeTabId) {
          // 分屏不能与主面板显示同一个标签：改成把当前标签留在主面板，右侧不打开
          return state;
        }
        return { splitTabId: id, focusedPane: 'secondary' };
      }),

    setFocusedPane: (pane) => set({ focusedPane: pane }),

    setSplitDirection: (direction) => set({ splitDirection: direction }),

    openRecentTab: () => {
      const state = get();
      const candidate = [...state.tabHistory].reverse().find((id) => id !== state.activeTabId);
      if (candidate) state.setActiveTab(candidate);
    },

    /* ---------- 编辑器面板 ---------- */
    // 窄屏（≤860px）下侧栏面板是抽屉，默认关闭，避免一打开就挡住编辑器。
    leftPanel: typeof window !== 'undefined' && window.innerWidth <= 860 ? null : 'catalog',
    rightPanel: null,
    outputOpen: true,
    outputHeight: 340,

    setLeftPanel: (id) => set({ leftPanel: id }),
    toggleLeftPanel: (id) => set((state) => ({ leftPanel: state.leftPanel === id ? null : id })),
    setRightPanel: (id) => set({ rightPanel: id }),
    toggleRightPanel: (id) => set((state) => ({ rightPanel: state.rightPanel === id ? null : id })),
    setOutputOpen: (open) => set({ outputOpen: open }),
    setOutputHeight: (height) => set({ outputHeight: Math.max(120, Math.min(900, height)) }),

    /* ---------- 运行 ---------- */
    setTabRun: (id, patch) =>
      set((state) => ({
        tabs: state.tabs.map((tab) => (tab.id === id ? { ...tab, run: { ...tab.run, ...patch } } : tab)),
      })),

    runTab: async (id, options) => {
      const state = get();
      const tab = state.tabs.find((t) => t.id === id);
      if (!tab) return;
      if (tab.run.phase === 'running' || tab.run.phase === 'starting-warehouse') return;

      const sql = (options?.sql ?? tab.sql).trim();
      if (!sql) {
        toast.warning('没有可执行的 SQL', '请先输入一条 SQL 语句。');
        return;
      }
      if (!tab.warehouseId) {
        toast.error('请先选择数据源引擎', '运行前请在工具栏选择目标数据源与引擎。');
        return;
      }
      const warehouse = findWarehouse(state.warehouses, tab.warehouseId, tab.catalog);
      if (!warehouse) {
        toast.error('数据源不可用', '当前选中的数据源引擎已不存在，请重新选择。');
        return;
      }

      const controller = new AbortController();
      runControllers.set(id, controller);
      const startedAt = Date.now();
      // limit 为 null 表示不注入 LIMIT
      const limit = options?.limit === null ? undefined : (options?.limit ?? tab.limit);

      state.setTabRun(id, {
        phase: warehouse.status === 'running' ? 'running' : 'starting-warehouse',
        startedAt,
        durationMs: null,
        results: [],
        activeResult: 0,
        error: null,
        selectedRow: null,
        sort: null,
        executedSql: sql,
        view: 'grid',
      });
      set({ outputOpen: true });

      try {
        if (warehouse.status !== 'running') {
          await get().startWarehouse(warehouse.id, { silent: true });
          if (controller.signal.aborted || !get().tabs.some((t) => t.id === id)) {
            if (get().tabs.some((t) => t.id === id)) {
              get().setTabRun(id, { phase: 'cancelled', durationMs: Date.now() - startedAt });
            }
            return;
          }
          get().setTabRun(id, { phase: 'running' });
        }

        const outcome = await getWorkspaceBackend().executeQuery({
          sql,
          tenantId: state.tenantId,
          cid: warehouse.cid,
          engine: warehouse.engine,
          queryId: tab.queryId,
          queryName: tab.title,
          limit,
          readOnly: tab.readOnly,
          parameters: parameterValues(tab.parameters),
          defaultCatalog: tab.catalog,
          defaultSchema: tab.schema,
          signal: controller.signal,
        });
        if (!get().tabs.some((t) => t.id === id)) return;

        const durationMs = Date.now() - startedAt;
        const lastResult = outcome.results[outcome.results.length - 1];
        const rowCount = outcome.results.reduce((sum, result) => sum + result.rowCount, 0);
        const cancelled = outcome.error?.code === 'CANCELLED';
        const latestTab = get().tabs.find((t) => t.id === id) ?? tab;

        get().setTabRun(id, {
          phase: cancelled ? 'cancelled' : outcome.error ? 'error' : 'success',
          durationMs,
          results: outcome.results,
          activeResult: Math.max(0, outcome.results.length - 1),
          error: outcome.error ?? null,
          chart: lastResult ? defaultChart(lastResult) : { type: 'bar', x: null, y: [], group: null },
        });

        if (isHttpMode()) {
          void httpWorkspaceBackend.listHistory(150).then((hist) => set({ history: hist })).catch(() => undefined);
        } else {
          pushHistory(latestTab, sql, {
            queryId: latestTab.queryId,
            startedAt: new Date(startedAt).toISOString(),
            durationMs,
            status: cancelled ? 'cancelled' : outcome.error ? 'failed' : 'success',
            rowCount,
            errorMessage: outcome.error?.message ?? null,
            source: 'sql-editor',
            statementCount: outcome.results.length + (outcome.error ? 1 : 0),
          });
        }

        if (latestTab.queryId) {
          const query = get().queries.find((q) => q.id === latestTab.queryId);
          if (query) {
            get().updateQuery(query.id, { runCount: query.runCount + 1, lastRunAt: nowIso() });
          }
        }
      } catch (err) {
        if (!get().tabs.some((t) => t.id === id)) return;
        const durationMs = Date.now() - startedAt;
        const message = err instanceof Error ? err.message : String(err);
        const errCode = err instanceof WorkspaceHttpError ? err.code : 'EXECUTION_ERROR';
        const httpStatus = err instanceof WorkspaceHttpError ? err.status : undefined;
        const latestTab = get().tabs.find((t) => t.id === id) ?? tab;
        get().setTabRun(id, {
          phase: 'error',
          durationMs,
          error: {
            code: errCode,
            message: message || '查询执行发生异常',
            statementIndex: 0,
            line: 0,
            column: 0,
            httpStatus,
          },
        });
        pushHistory(latestTab, sql, {
          queryId: latestTab.queryId,
          startedAt: new Date(startedAt).toISOString(),
          durationMs,
          status: 'failed',
          rowCount: 0,
          errorMessage: message || '查询执行发生异常',
          source: 'sql-editor',
          statementCount: 1,
        });
      } finally {
        runControllers.delete(id);
      }
    },

    cancelRun: (id) => {
      runControllers.get(id)?.abort();
      runControllers.delete(id);
    },

    /* ---------- 保存 ---------- */
    saveTab: (id) => {
      const state = get();
      const tab = state.tabs.find((t) => t.id === id);
      if (!tab) return;
      const query = tab.queryId ? state.queries.find((q) => q.id === tab.queryId) : undefined;
      if (!query) {
        set({ modal: { type: 'save-as', tabId: id } });
        return;
      }
      if (isHttpMode()) {
        const wh = state.warehouses.find((w) => w.id === tab.warehouseId);
        void httpWorkspaceBackend
          .updateQuery(query.id, {
            sql: tab.sql,
            cid: wh?.cid ?? null,
            engine: wh?.engine ?? 'TRINO',
            catalog: tab.catalog,
            schema: tab.schema,
            comment: '通过 SQL 编辑器保存',
          })
          .then((saved) => {
            set((s) => ({
              queries: s.queries.map((q) => (q.id === saved.id ? saved : q)),
            }));
            patchTab(id, { savedSql: saved.sql, versions: saved.versions, title: saved.name });
            toast.success('查询已保存至服务器', saved.name);
          })
          .catch((err: unknown) => toast.error('保存失败', err instanceof Error ? err.message : '请稍后重试'));
        return;
      }
      const version = nextVersion(query.versions, tab.sql, state.userAccount || CURRENT_USER.account, '通过 SQL 编辑器保存');
      const versions = [...query.versions, version];
      state.updateQuery(query.id, {
        sql: tab.sql,
        catalog: tab.catalog,
        schema: tab.schema,
        warehouseId: tab.warehouseId,
        updatedAt: nowIso(),
        versions,
      });
      patchTab(id, { savedSql: tab.sql, versions, title: query.name });
      toast.success('查询已保存', query.name);
    },

    saveTabAs: (id, name, description) => {
      const state = get();
      const tab = state.tabs.find((t) => t.id === id);
      if (!tab) return;
      if (isHttpMode()) {
        const wh = state.warehouses.find((w) => w.id === tab.warehouseId);
        void httpWorkspaceBackend
          .createQuery({
            name,
            description: description ?? '',
            sql: tab.sql,
            cid: wh?.cid ?? null,
            engine: wh?.engine ?? 'TRINO',
            catalog: tab.catalog,
            schema: tab.schema,
          })
          .then((saved) => {
            set((s) => ({
              queries: [saved, ...s.queries],
              files: [...s.files, queryFile(saved)],
              modal: null,
            }));
            patchTab(id, { queryId: saved.id, title: saved.name, savedSql: saved.sql, versions: saved.versions });
            toast.success('查询已保存至服务器', saved.name);
          })
          .catch((err: unknown) => toast.error('保存失败', err instanceof Error ? err.message : '请稍后重试'));
        return;
      }
      const query = state.createQuery({
        name,
        description,
        sql: tab.sql,
        catalog: tab.catalog,
        schema: tab.schema,
        warehouseId: tab.warehouseId,
      });
      patchTab(id, { queryId: query.id, title: query.name, savedSql: tab.sql, versions: query.versions });
      set({ modal: null });
      toast.success('查询已保存', query.name);
    },

    revertTabToVersion: (id, versionId) => {
      const tab = get().tabs.find((t) => t.id === id);
      if (!tab) return;
      const version = tab.versions.find((v) => v.id === versionId);
      if (!version) return;
      patchTab(id, { sql: version.sql });
      toast.info(`已回滚至版本 v${version.version}`, '点击保存后生效。');
    },

    setTabParameters: (id, parameters) => patchTab(id, { parameters }),

    /* ---------- 查询 ---------- */
    queries: isHttpMode() ? [] : SEED_QUERIES,

    createQuery: (input) => {
      const tenantId = get().tenantId;
      const account = get().userAccount || CURRENT_USER.account;
      const query: SavedQuery = {
        id: uid('query'),
        tenantId,
        name: input.name,
        description: input.description ?? '',
        sql: input.sql,
        catalog: input.catalog,
        schema: input.schema,
        warehouseId: input.warehouseId,
        owner: account,
        createdAt: nowIso(),
        updatedAt: nowIso(),
        tags: [],
        favorite: false,
        runCount: 0,
        lastRunAt: null,
        schedule: null,
        versions: [nextVersion([], input.sql, account, '初始版本')],
      };
      set((state) => ({
        queries: [query, ...state.queries],
        files: [
          ...state.files,
          {
            id: uid('file'),
            tenantId,
            name: query.name,
            type: 'query',
            parentId: 'f-you-queries',
            path: `/个人目录/${account}/我的查询/${query.name}`,
            owner: account,
            updatedAt: nowIso(),
            size: query.sql.length,
            queryId: query.id,
          },
        ],
      }));
      return query;
    },

    updateQuery: (id, patch) => {
      set((state) => ({
        queries: state.queries.map((query) => (query.id === id ? { ...query, ...patch } : query)),
        files: state.files.map((file) =>
          file.queryId === id && patch.name !== undefined
            ? { ...file, name: patch.name, path: file.path.replace(/[^/]+$/, patch.name), updatedAt: nowIso() }
            : file.queryId === id && patch.sql !== undefined
              ? { ...file, updatedAt: nowIso(), size: patch.sql.length }
              : file,
        ),
        tabs:
          patch.name !== undefined
            ? state.tabs.map((tab) => (tab.queryId === id ? { ...tab, title: patch.name as string } : tab))
            : state.tabs,
      }));
      if (isHttpMode()) {
        const remotePatch: Record<string, unknown> = {};
        if (patch.name !== undefined) remotePatch.name = patch.name;
        if (patch.description !== undefined) remotePatch.description = patch.description;
        if (patch.sql !== undefined) remotePatch.sql = patch.sql;
        if (patch.catalog !== undefined) remotePatch.catalog = patch.catalog;
        if (patch.schema !== undefined) remotePatch.schema = patch.schema;
        if (patch.tags !== undefined) remotePatch.tags = patch.tags;
        if (patch.folderId !== undefined) remotePatch.folderId = patch.folderId;
        if (patch.cid !== undefined) remotePatch.cid = patch.cid;
        if (Object.keys(remotePatch).length > 0) {
          void httpWorkspaceBackend
            .updateQuery(id, remotePatch)
            .then((saved) => {
              set((s) => ({
                queries: s.queries.map((q) => (q.id === saved.id ? saved : q)),
              }));
            })
            .catch((err: unknown) => {
              toast.error('保存查询变更失败', err instanceof Error ? err.message : '请稍后重试');
            });
        }
      }
    },

    deleteQuery: (id) => {
      if (isHttpMode()) {
        void httpWorkspaceBackend.deleteQuery(id).catch((err: unknown) => {
          toast.error('删除查询失败', err instanceof Error ? err.message : '请稍后重试');
        });
      }
      set((state) => ({
        queries: state.queries.filter((query) => query.id !== id),
        files: state.files.filter((file) => file.queryId !== id),
        tabs: state.tabs.map((tab) =>
          tab.queryId === id ? { ...tab, queryId: null, title: '未命名查询', versions: [] } : tab,
        ),
        recents: state.recents.filter((item) => !(item.kind === 'query' && item.refId === id)),
      }));
    },

    duplicateQuery: (id) => {
      const source = get().queries.find((q) => q.id === id);
      if (!source) return null;
      const sourceFile = get().files.find((f) => f.queryId === id);
      const tenantId = get().tenantId;
      const account = get().userAccount || CURRENT_USER.account;
      const copy: SavedQuery = {
        ...source,
        id: uid('query'),
        tenantId,
        name: `${source.name}（副本）`,
        owner: account,
        createdAt: nowIso(),
        updatedAt: nowIso(),
        runCount: 0,
        lastRunAt: null,
        favorite: false,
        versions: [nextVersion([], source.sql, account, `复制自「${source.name}」`)],
      };
      const parentId = sourceFile?.parentId ?? (isHttpMode() ? null : 'f-you-queries');
      const parentPath = parentId ? (get().files.find((f) => f.id === parentId)?.path ?? '') : '';
      const copyFile: WorkspaceFile = {
        id: uid('file'),
        tenantId,
        name: copy.name,
        type: 'query',
        parentId,
        path: `${parentPath}/${copy.name}`,
        owner: account,
        updatedAt: copy.updatedAt,
        size: copy.sql.length,
        queryId: copy.id,
      };
      set((state) => ({ queries: [copy, ...state.queries], files: [...state.files, copyFile] }));
      if (isHttpMode()) {
        const wh = queryWarehouse(source, get().warehouses);
        void httpWorkspaceBackend
          .createQuery({
            name: copy.name,
            description: source.description,
            sql: source.sql,
            folderId: parentId,
            cid: source.cid ?? wh?.cid ?? null,
            engine: wh?.engine ?? 'TRINO',
            catalog: source.catalog,
            schema: source.schema,
            tags: source.tags,
          })
          .then((saved) => {
            set((state) => ({
              queries: state.queries.map((q) => (q.id === copy.id ? saved : q)),
              files: state.files.map((f) => (f.id === copyFile.id ? queryFile(saved) : f)),
            }));
          })
          .catch((err: unknown) => {
            set((state) => ({
              queries: state.queries.filter((q) => q.id !== copy.id),
              files: state.files.filter((f) => f.id !== copyFile.id),
            }));
            toast.error('复制查询失败', err instanceof Error ? err.message : '请稍后重试');
          });
      }
      return copy;
    },

    toggleQueryFavorite: (id) => {
      if (isHttpMode()) {
        void httpWorkspaceBackend.toggleFavorite('query', id).catch(() => undefined);
      }
      set((state) => ({
        queries: state.queries.map((query) => (query.id === id ? { ...query, favorite: !query.favorite } : query)),
      }));
    },

    setQuerySchedule: (id, schedule) =>
      set((state) => ({
        queries: state.queries.map((query) => (query.id === id ? { ...query, schedule, updatedAt: nowIso() } : query)),
      })),

    /* ---------- 历史 ---------- */
    history: isHttpMode() ? [] : SEED_HISTORY,
    deleteHistory: (id) => {
      if (isHttpMode()) {
        void httpWorkspaceBackend.deleteHistory(id).catch((err: unknown) => {
          toast.error('删除历史记录失败', err instanceof Error ? err.message : '请稍后重试');
        });
      }
      set((state) => ({ history: state.history.filter((entry) => entry.id !== id) }));
    },
    clearHistory: () => {
      if (isHttpMode()) {
        const ids = get().history.map((h) => h.id);
        void Promise.allSettled(ids.map((id) => httpWorkspaceBackend.deleteHistory(id)));
      }
      set({ history: [] });
    },

    /* ---------- 仓库 ---------- */
    warehouses: isHttpMode() ? [] : SEED_WAREHOUSES,
    defaultWarehouseId: isHttpMode() ? '' : DEFAULT_WAREHOUSE_ID,

    startWarehouse: async (id, options) => {
      const warehouse = get().warehouses.find((w) => w.id === id);
      if (!warehouse || warehouse.status === 'running') return;
      if (warehouse.status === 'starting') {
        const pending = warehouseStartPromises.get(id);
        if (pending) await pending;
        return;
      }
      const token = (warehouseTokens.get(id) ?? 0) + 1;
      warehouseTokens.set(id, token);
      get().updateWarehouse(id, { status: 'starting' });
      const task = (async () => {
        await delay(1800);
        const current = get().warehouses.find((w) => w.id === id);
        if (!current || warehouseTokens.get(id) !== token) return;
        get().updateWarehouse(id, {
          status: 'running',
          activeClusters: Math.max(1, current.minClusters),
          lastStartedAt: nowIso(),
        });
        if (!options?.silent) toast.success(`${current.name} 已就绪`, '当前数据源引擎可接收查询。');
      })();
      warehouseStartPromises.set(id, task);
      try {
        await task;
      } finally {
        if (warehouseStartPromises.get(id) === task) warehouseStartPromises.delete(id);
      }
    },

    stopWarehouse: async (id) => {
      const warehouse = get().warehouses.find((w) => w.id === id);
      if (!warehouse || warehouse.status === 'stopped' || warehouse.status === 'stopping') return;
      const token = (warehouseTokens.get(id) ?? 0) + 1;
      warehouseTokens.set(id, token);
      get().updateWarehouse(id, { status: 'stopping' });
      await delay(1200);
      const current = get().warehouses.find((w) => w.id === id);
      if (!current || warehouseTokens.get(id) !== token) return;
      get().updateWarehouse(id, { status: 'stopped', activeClusters: 0 });
      toast.info(`${current.name} 已停止`);
    },

    createWarehouse: (input) => {
      const warehouse: Warehouse = {
        id: uid('ds'),
        cid: input.cid ?? String(100 + Math.floor(Math.random() * 900)),
        engine: input.engine ?? 'TRINO',
        name: input.name,
        kind: input.kind,
        size: input.size,
        status: 'stopped',
        autoStopMinutes: input.autoStopMinutes,
        minClusters: input.minClusters,
        maxClusters: input.maxClusters,
        activeClusters: 0,
        owner: CURRENT_USER.account,
        createdAt: nowIso(),
        lastStartedAt: null,
        tags: {},
        description: input.description,
      };
      set((state) => ({ warehouses: [warehouse, ...state.warehouses] }));
      return warehouse;
    },

    updateWarehouse: (id, patch) =>
      set((state) => ({
        warehouses: state.warehouses.map((warehouse) => (warehouse.id === id ? { ...warehouse, ...patch } : warehouse)),
      })),

    deleteWarehouse: (id) =>
      set((state) => {
        const remaining = state.warehouses.filter((warehouse) => warehouse.id !== id);
        const fallback = remaining[0]?.id ?? null;
        return {
          warehouses: remaining,
          defaultWarehouseId: state.defaultWarehouseId === id ? (fallback ?? '') : state.defaultWarehouseId,
          tabs: state.tabs.map((tab) => (tab.warehouseId === id ? { ...tab, warehouseId: fallback } : tab)),
        };
      }),

    setDefaultWarehouse: (id) => set({ defaultWarehouseId: id }),

    /* ---------- 工作区文件 ---------- */
    files: isHttpMode() ? [] : SEED_FILES,

    createFolder: (parentId, name) => {
      const parent = parentId ? get().files.find((file) => file.id === parentId) : undefined;
      if (isHttpMode()) {
        const tempId = uid('folder');
        const temp: WorkspaceFile = {
          id: tempId,
          tenantId: get().tenantId,
          name,
          type: 'folder',
          parentId,
          path: `${parent?.path ?? ''}/${name}`,
          owner: get().userAccount,
          updatedAt: nowIso(),
          size: null,
          queryId: null,
        };
        set((state) => ({ files: [...state.files, temp] }));
        void httpWorkspaceBackend
          .createFolder(parentId, name)
          .then((real) => {
            set((state) => ({
              files: state.files.map((f) => (f.id === tempId ? { ...real, path: `${parent?.path ?? ''}/${real.name}` } : f)),
            }));
          })
          .catch((err: unknown) => {
            set((state) => ({ files: state.files.filter((f) => f.id !== tempId) }));
            toast.error('新建文件夹失败', err instanceof Error ? err.message : '请稍后重试');
          });
        return temp;
      }
      const folder: WorkspaceFile = {
        id: uid('folder'),
        tenantId: get().tenantId,
        name,
        type: 'folder',
        parentId,
        path: `${parent?.path ?? ''}/${name}`,
        owner: CURRENT_USER.account,
        updatedAt: nowIso(),
        size: null,
        queryId: null,
      };
      set((state) => ({ files: [...state.files, folder] }));
      return folder;
    },

    renameFile: (id, name) => {
      const targetBefore = get().files.find((file) => file.id === id);
      if (!targetBefore) return;
      set((state) => {
        const target = state.files.find((file) => file.id === id);
        if (!target) return state;
        const oldPath = target.path;
        const newPath = oldPath.replace(/[^/]+$/, name);
        const rename = (file: WorkspaceFile): WorkspaceFile => {
          if (file.id === id) return { ...file, name, path: newPath, updatedAt: nowIso() };
          if (file.path === oldPath || file.path.startsWith(`${oldPath}/`)) {
            return { ...file, path: file.path.replace(oldPath, newPath) };
          }
          return file;
        };
        return {
          files: state.files.map(rename),
          queries: target.queryId
            ? state.queries.map((query) => (query.id === target.queryId ? { ...query, name, updatedAt: nowIso() } : query))
            : state.queries,
          tabs: target.queryId
            ? state.tabs.map((tab) => (tab.queryId === target.queryId ? { ...tab, title: name } : tab))
            : state.tabs,
        };
      });
      if (isHttpMode()) {
        const req = targetBefore.queryId
          ? httpWorkspaceBackend.updateQuery(targetBefore.queryId, { name })
          : httpWorkspaceBackend.updateFolder(id, { name });
        void req.catch((err: unknown) => {
          toast.error('重命名失败', err instanceof Error ? err.message : '请稍后重试');
          void get().refreshWorkspaceData();
        });
      }
    },

    deleteFile: (id) => {
      const targetBefore = get().files.find((file) => file.id === id);
      if (!targetBefore) return;
      set((state) => {
        const target = state.files.find((file) => file.id === id);
        if (!target) return state;
        const removed = new Set<string>([id]);
        let grew = true;
        while (grew) {
          grew = false;
          for (const file of state.files) {
            if (file.parentId && removed.has(file.parentId) && !removed.has(file.id)) {
              removed.add(file.id);
              grew = true;
            }
          }
        }
        const removedQueryIds = new Set(
          state.files.filter((file) => removed.has(file.id) && file.queryId).map((file) => file.queryId as string),
        );
        return {
          files: state.files.filter((file) => !removed.has(file.id)),
          queries: state.queries.filter((query) => !removedQueryIds.has(query.id)),
          tabs: state.tabs.map((tab) =>
            tab.queryId && removedQueryIds.has(tab.queryId)
              ? { ...tab, queryId: null, title: '未命名查询', versions: [] }
              : tab,
          ),
          recents: state.recents.filter(
            (item) => !(item.kind === 'query' && removedQueryIds.has(item.refId)),
          ),
        };
      });
      if (isHttpMode()) {
        const req = targetBefore.queryId
          ? httpWorkspaceBackend.deleteQuery(targetBefore.queryId)
          : httpWorkspaceBackend.deleteFolder(id);
        void req.catch((err: unknown) => {
          toast.error('删除失败', err instanceof Error ? err.message : '请稍后重试');
          void get().refreshWorkspaceData();
        });
      }
    },

    moveFile: (id, parentId) => {
      const targetBefore = get().files.find((file) => file.id === id);
      if (!targetBefore || targetBefore.parentId === parentId) return;
      set((state) => {
        const target = state.files.find((file) => file.id === id);
        if (!target || target.parentId === parentId) return state;
        const parent = parentId ? state.files.find((file) => file.id === parentId) : undefined;
        if (parent && (parent.id === id || parent.path.startsWith(`${target.path}/`))) return state;
        const oldPath = target.path;
        const newPath = `${parent?.path ?? ''}/${target.name}`;
        return {
          files: state.files.map((file) => {
            if (file.id === id) return { ...file, parentId, path: newPath, updatedAt: nowIso() };
            if (file.path.startsWith(`${oldPath}/`)) return { ...file, path: file.path.replace(oldPath, newPath) };
            return file;
          }),
        };
      });
      if (isHttpMode()) {
        const req = targetBefore.queryId
          ? httpWorkspaceBackend.updateQuery(targetBefore.queryId, { folderId: parentId })
          : httpWorkspaceBackend.updateFolder(id, { parentId });
        void req.catch((err: unknown) => {
          toast.error('移动失败', err instanceof Error ? err.message : '请稍后重试');
          void get().refreshWorkspaceData();
        });
      }
    },

    /* ---------- 表与最近访问 ---------- */
    favoriteTables: isHttpMode() ? [] : SEED_FAVORITE_TABLES,
    toggleFavoriteTable: (fqn) => {
      if (isHttpMode()) {
        void httpWorkspaceBackend.toggleFavorite('table', fqn).catch(() => undefined);
      }
      set((state) => ({
        favoriteTables: state.favoriteTables.includes(fqn)
          ? state.favoriteTables.filter((item) => item !== fqn)
          : [fqn, ...state.favoriteTables],
      }));
    },

    recents: isHttpMode() ? [] : SEED_RECENTS,
    addRecent: (item) => {
      if (isHttpMode()) {
        void httpWorkspaceBackend.recordRecent({ kind: item.kind, refId: item.refId, name: item.name, path: item.path }).catch(() => undefined);
      }
      set((state) => {
        const rest = state.recents.filter((recent) => !(recent.kind === item.kind && recent.refId === item.refId));
        return {
          recents: [{ ...item, id: uid('recent'), tenantId: state.tenantId, openedAt: nowIso() }, ...rest].slice(0, 30),
        };
      });
    },
    removeRecent: (id) => set((state) => ({ recents: state.recents.filter((item) => item.id !== id) })),
    clearRecents: () => set({ recents: [] }),

    /* ---------- 评论 ---------- */
    comments: (isHttpMode()
      ? ({} as Record<string, Comment[]>)
      : ({
        'q-top-customers': [
          {
            id: 'c-1',
            author: 'analytics_engineering',
            createdAt: new Date(Date.now() - 26 * 3600_000).toISOString(),
            body: '分享给财务团队前，建议补充最近 12 个月的时间分区条件。',
            resolved: false,
          },
          {
            id: 'c-2',
            author: CURRENT_USER.account,
            createdAt: new Date(Date.now() - 20 * 3600_000).toISOString(),
            body: '好的，已补充已完成订单状态过滤，下一版补上时间窗口参数。',
            resolved: false,
          },
        ],
      } as Record<string, Comment[]>)),
    addComment: (key, body) => {
      if (isHttpMode() && key.startsWith('qry-')) {
        void httpWorkspaceBackend
          .addComment(key, body)
          .then((saved) => {
            set((state) => ({ comments: { ...state.comments, [key]: [...(state.comments[key] ?? []), saved] } }));
          })
          .catch((err: unknown) => toast.error('发送评论失败', err instanceof Error ? err.message : '请稍后重试'));
        return;
      }
      set((state) => ({
        comments: {
          ...state.comments,
          [key]: [
            ...(state.comments[key] ?? []),
            { id: uid('comment'), author: state.userAccount || CURRENT_USER.account, createdAt: nowIso(), body, resolved: false },
          ],
        },
      }));
    },
    resolveComment: (key, id) => {
      if (isHttpMode() && key.startsWith('qry-')) {
        void httpWorkspaceBackend.toggleCommentResolved(key, id).catch(() => undefined);
      }
      set((state) => ({
        comments: {
          ...state.comments,
          [key]: (state.comments[key] ?? []).map((comment) =>
            comment.id === id ? { ...comment, resolved: !comment.resolved } : comment,
          ),
        },
      }));
    },
    deleteComment: (key, id) => {
      if (isHttpMode() && key.startsWith('qry-')) {
        void httpWorkspaceBackend.deleteComment(key, id).catch(() => undefined);
      }
      set((state) => ({
        comments: { ...state.comments, [key]: (state.comments[key] ?? []).filter((comment) => comment.id !== id) },
      }));
    },

    /* ---------- 全局浮层 ---------- */
    commandPaletteOpen: false,
    setCommandPaletteOpen: (open) => set({ commandPaletteOpen: open }),
    globalSearchOpen: false,
    setGlobalSearchOpen: (open) => set({ globalSearchOpen: open }),
    modal: null,
    setModal: (modal) => set({ modal }),
  };
});

// 按「租户 × 账号」自动将打开的标签页草稿持久化到 localStorage，防止误刷新丢失 SQL
if (typeof window !== 'undefined') {
  let prevTabs = useAppStore.getState().tabs;
  let prevActive = useAppStore.getState().activeTabId;
  useAppStore.subscribe((state) => {
    if (state.authStatus === 'ready' && (state.tabs !== prevTabs || state.activeTabId !== prevActive)) {
      prevTabs = state.tabs;
      prevActive = state.activeTabId;
      saveTabsDraft(state.tenantId, state.userAccount || CURRENT_USER.account, state.tabs, state.activeTabId);
    }
  });
}

export const selectActiveTab = (state: AppState): EditorTab | null =>
  state.tabs.find((tab) => tab.id === state.activeTabId) ?? null;

/** 当前聚焦的编辑器面板对应的标签。 */
export const selectFocusedTab = (state: AppState): EditorTab | null => {
  if (state.focusedPane === 'secondary' && state.splitTabId) {
    return state.tabs.find((tab) => tab.id === state.splitTabId) ?? null;
  }
  return selectActiveTab(state);
};

export const nextScheduleRun = (cadence: QuerySchedule['cadence']): string => {
  if (cadence === 'hourly') return hoursFromNow(1);
  if (cadence === 'daily') return hoursFromNow(24);
  return hoursFromNow(24 * 7);
};

export type { ParameterType };
