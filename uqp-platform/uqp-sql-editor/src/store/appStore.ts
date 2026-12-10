import { create } from 'zustand';
import { runQuery, type QueryResult } from '../mock';
import { toast } from '../components/Toast';
import {
  CURRENT_USER,
  DEFAULT_CATALOG,
  DEFAULT_SCHEMA,
  DEFAULT_SQL,
  DEFAULT_WAREHOUSE_ID,
  SEED_FAVORITE_TABLES,
  SEED_FILES,
  SEED_HISTORY,
  SEED_QUERIES,
  SEED_RECENTS,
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
  QueryParameter,
  QuerySchedule,
  QueryVersion,
  RecentItem,
  RightPanelId,
  RouteId,
  SavedQuery,
  TabRunState,
  Warehouse,
  WorkspaceFile,
} from './types';

let counter = 0;
const uid = (prefix: string) => `${prefix}-${Date.now().toString(36)}-${(counter += 1).toString(36)}`;
const nowIso = () => new Date().toISOString();
const delay = (ms: number) => new Promise<void>((resolve) => window.setTimeout(resolve, ms));

/**
 * 侧栏模式持久化。键名与 Databricks 一致（UnifiedSideNavMenuMode，版本 1，默认 expanded），
 * 这样刷新后仍保持用户上次的折叠/展开选择。
 */
const SIDENAV_MODE_KEY = 'UnifiedSideNavMenuMode';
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
  title: 'Untitled query',
  queryId: null,
  sql: DEFAULT_SQL,
  savedSql: DEFAULT_SQL,
  catalog: DEFAULT_CATALOG,
  schema: DEFAULT_SCHEMA,
  warehouseId: DEFAULT_WAREHOUSE_ID,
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

/** 把 SQL 里的 :name / {{name}} 占位符解析成参数列表。 */
export function detectParameters(sql: string): string[] {
  const names = new Set<string>();
  const colon = /:([A-Za-z_][A-Za-z0-9_]*)/g;
  const braces = /\{\{\s*([A-Za-z_][A-Za-z0-9_]*)\s*\}\}/g;
  for (const pattern of [colon, braces]) {
    let match: RegExpExecArray | null = pattern.exec(sql);
    while (match !== null) {
      names.add(match[1]);
      match = pattern.exec(sql);
    }
  }
  return [...names];
}

const defaultChart = (result: QueryResult): ChartConfig => {
  const numeric: number[] = [];
  result.columns.forEach((col, i) => {
    if (/int|double|decimal|float|numeric/i.test(col.type)) numeric.push(i);
  });
  const x = result.columns.findIndex((col) => !/int|double|decimal|float|numeric/i.test(col.type));
  return { type: 'bar', x: x >= 0 ? x : 0, y: numeric.slice(0, 1), group: null };
};

export interface AppState {
  /* ---------- 导航 ---------- */
  route: RouteId;
  navParams: NavParams;
  navigate: (route: RouteId, params?: NavParams) => void;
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
  addRecent: (item: Omit<RecentItem, 'id' | 'openedAt'>) => void;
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

const initialTab = makeTab();

export const useAppStore = create<AppState>((set, get) => {
  const patchTab = (id: string, patch: Partial<EditorTab>) =>
    set((state) => ({ tabs: state.tabs.map((tab) => (tab.id === id ? { ...tab, ...patch } : tab)) }));

  const pushHistory = (tab: EditorTab, entry: Omit<HistoryEntry, 'id' | 'name' | 'sql' | 'catalog' | 'schema' | 'warehouseId' | 'user'>) => {
    const query = tab.queryId ? get().queries.find((q) => q.id === tab.queryId) : undefined;
    const item: HistoryEntry = {
      id: uid('hist'),
      name: query?.name ?? tab.title,
      sql: tab.run.executedSql || tab.sql,
      catalog: tab.catalog,
      schema: tab.schema,
      warehouseId: tab.warehouseId,
      user: CURRENT_USER.email,
      ...entry,
    };
    set((state) => ({ history: [item, ...state.history] }));
  };

  return {
    /* ---------- 导航 ---------- */
    route: 'sql-editor',
    navParams: {},
    navigate: (route, params) => set({ route, navParams: params ?? {} }),
    setNavParam: (key, value) =>
      set((state) => {
        const next = { ...state.navParams };
        if (value === undefined) delete next[key];
        else next[key] = value;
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
    tabs: [initialTab],
    activeTabId: initialTab.id,
    tabHistory: [initialTab.id],
    splitTabId: null,
    splitDirection: 'horizontal',
    focusedPane: 'primary',

    newTab: (partial) => {
      const tab = makeTab(partial);
      set((state) => ({
        tabs: [...state.tabs, tab],
        activeTabId: tab.id,
        tabHistory: [...state.tabHistory.filter((id) => id !== tab.id), tab.id],
        focusedPane: 'primary',
        route: 'sql-editor',
      }));
      return tab.id;
    },

    openQueryInTab: (queryId) => {
      const state = get();
      const query = state.queries.find((q) => q.id === queryId);
      if (!query) return null;
      const existing = state.tabs.find((tab) => tab.queryId === queryId);
      if (existing) {
        set({
          activeTabId: existing.id,
          tabHistory: [...state.tabHistory.filter((id) => id !== existing.id), existing.id],
          focusedPane: 'primary',
          route: 'sql-editor',
        });
        return existing.id;
      }
      const tab = makeTab({
        title: query.name,
        queryId: query.id,
        sql: query.sql,
        savedSql: query.sql,
        catalog: query.catalog,
        schema: query.schema,
        warehouseId: query.warehouseId ?? state.defaultWarehouseId,
        versions: query.versions,
      });
      set({
        tabs: [...state.tabs, tab],
        activeTabId: tab.id,
        tabHistory: [...state.tabHistory, tab.id],
        focusedPane: 'primary',
        route: 'sql-editor',
      });
      get().addRecent({ kind: 'query', refId: query.id, name: query.name, path: query.owner });
      return tab.id;
    },

    openTablePreview: (fqn) => {
      const [catalog, schema, table] = fqn.split('.');
      if (!catalog || !schema || !table) return null;
      const sql = `-- Preview ${fqn}\nSELECT *\nFROM ${fqn}\nLIMIT 100;\n`;
      const id = get().newTab({
        title: table,
        sql,
        savedSql: sql,
        catalog,
        schema,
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

    updateTab: (id, patch) => patchTab(id, patch),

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
        title: `${tab.title} (copy)`,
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
    outputHeight: 300,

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
        toast.warning('Nothing to run', 'Write a SQL statement first.');
        return;
      }
      if (!tab.warehouseId) {
        toast.error('Select a warehouse', 'Choose a SQL warehouse before running the query.');
        return;
      }
      const warehouse = state.warehouses.find((w) => w.id === tab.warehouseId);
      if (!warehouse) {
        toast.error('Warehouse unavailable', 'The selected warehouse no longer exists.');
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

      if (warehouse.status !== 'running') await get().startWarehouse(warehouse.id, { silent: true });

      const outcome = await runQuery(sql, {
        limit,
        parameters: parameterValues(tab.parameters),
        defaultCatalog: tab.catalog,
        defaultSchema: tab.schema,
        signal: controller.signal,
      });
      runControllers.delete(id);
      if (!get().tabs.some((t) => t.id === id)) return;

      const durationMs = Date.now() - startedAt;
      const lastResult = outcome.results[outcome.results.length - 1];
      const rowCount = outcome.results.reduce((sum, result) => sum + result.rowCount, 0);
      const cancelled = outcome.error?.code === 'CANCELLED';

      get().setTabRun(id, {
        phase: cancelled ? 'cancelled' : outcome.error ? 'error' : 'success',
        durationMs,
        results: outcome.results,
        activeResult: Math.max(0, outcome.results.length - 1),
        error: outcome.error ?? null,
        chart: lastResult ? defaultChart(lastResult) : { type: 'bar', x: null, y: [], group: null },
      });

      pushHistory(tab, {
        queryId: tab.queryId,
        startedAt: new Date(startedAt).toISOString(),
        durationMs,
        status: cancelled ? 'cancelled' : outcome.error ? 'failed' : 'success',
        rowCount,
        errorMessage: outcome.error?.message ?? null,
        source: 'sql-editor',
        statementCount: outcome.results.length + (outcome.error ? 1 : 0),
      });

      if (tab.queryId) {
        const query = get().queries.find((q) => q.id === tab.queryId);
        if (query) {
          get().updateQuery(query.id, { runCount: query.runCount + 1, lastRunAt: nowIso() });
        }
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
      const version = nextVersion(query.versions, tab.sql, CURRENT_USER.email, 'Saved from the SQL editor');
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
      toast.success('Query saved', query.name);
    },

    saveTabAs: (id, name, description) => {
      const state = get();
      const tab = state.tabs.find((t) => t.id === id);
      if (!tab) return;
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
      toast.success('Query saved', query.name);
    },

    revertTabToVersion: (id, versionId) => {
      const tab = get().tabs.find((t) => t.id === id);
      if (!tab) return;
      const version = tab.versions.find((v) => v.id === versionId);
      if (!version) return;
      patchTab(id, { sql: version.sql });
      toast.info(`Reverted to version ${version.version}`, 'Save to keep this change.');
    },

    setTabParameters: (id, parameters) => patchTab(id, { parameters }),

    /* ---------- 查询 ---------- */
    queries: SEED_QUERIES,

    createQuery: (input) => {
      const query: SavedQuery = {
        id: uid('query'),
        name: input.name,
        description: input.description ?? '',
        sql: input.sql,
        catalog: input.catalog,
        schema: input.schema,
        warehouseId: input.warehouseId,
        owner: CURRENT_USER.email,
        createdAt: nowIso(),
        updatedAt: nowIso(),
        tags: [],
        favorite: false,
        runCount: 0,
        lastRunAt: null,
        schedule: null,
        versions: [nextVersion([], input.sql, CURRENT_USER.email, 'Initial version')],
      };
      set((state) => ({
        queries: [query, ...state.queries],
        files: [
          ...state.files,
          {
            id: uid('file'),
            name: query.name,
            type: 'query',
            parentId: 'f-you-queries',
            path: `/Users/${CURRENT_USER.email}/Queries/${query.name}`,
            owner: CURRENT_USER.email,
            updatedAt: nowIso(),
            size: query.sql.length,
            queryId: query.id,
          },
        ],
      }));
      return query;
    },

    updateQuery: (id, patch) =>
      set((state) => ({
        queries: state.queries.map((query) => (query.id === id ? { ...query, ...patch } : query)),
        files: state.files.map((file) =>
          file.queryId === id && patch.name !== undefined
            ? { ...file, name: patch.name, path: file.path.replace(/[^/]+$/, patch.name), updatedAt: nowIso() }
            : file.queryId === id && patch.sql !== undefined
              ? { ...file, updatedAt: nowIso(), size: patch.sql.length }
              : file,
        ),
      })),

    deleteQuery: (id) =>
      set((state) => ({
        queries: state.queries.filter((query) => query.id !== id),
        files: state.files.filter((file) => file.queryId !== id),
        tabs: state.tabs.map((tab) =>
          tab.queryId === id ? { ...tab, queryId: null, title: 'Untitled query', versions: [] } : tab,
        ),
        recents: state.recents.filter((item) => !(item.kind === 'query' && item.refId === id)),
      })),

    duplicateQuery: (id) => {
      const source = get().queries.find((q) => q.id === id);
      if (!source) return null;
      const copy: SavedQuery = {
        ...source,
        id: uid('query'),
        name: `${source.name} (copy)`,
        owner: CURRENT_USER.email,
        createdAt: nowIso(),
        updatedAt: nowIso(),
        runCount: 0,
        lastRunAt: null,
        favorite: false,
        versions: [nextVersion([], source.sql, CURRENT_USER.email, `Copied from ${source.name}`)],
      };
      set((state) => ({ queries: [copy, ...state.queries] }));
      return copy;
    },

    toggleQueryFavorite: (id) =>
      set((state) => ({
        queries: state.queries.map((query) => (query.id === id ? { ...query, favorite: !query.favorite } : query)),
      })),

    setQuerySchedule: (id, schedule) =>
      set((state) => ({
        queries: state.queries.map((query) => (query.id === id ? { ...query, schedule, updatedAt: nowIso() } : query)),
      })),

    /* ---------- 历史 ---------- */
    history: SEED_HISTORY,
    deleteHistory: (id) => set((state) => ({ history: state.history.filter((entry) => entry.id !== id) })),
    clearHistory: () => set({ history: [] }),

    /* ---------- 仓库 ---------- */
    warehouses: SEED_WAREHOUSES,
    defaultWarehouseId: DEFAULT_WAREHOUSE_ID,

    startWarehouse: async (id, options) => {
      const warehouse = get().warehouses.find((w) => w.id === id);
      if (!warehouse || warehouse.status === 'running' || warehouse.status === 'starting') return;
      const token = (warehouseTokens.get(id) ?? 0) + 1;
      warehouseTokens.set(id, token);
      get().updateWarehouse(id, { status: 'starting' });
      await delay(1800);
      const current = get().warehouses.find((w) => w.id === id);
      if (!current || warehouseTokens.get(id) !== token) return;
      get().updateWarehouse(id, {
        status: 'running',
        activeClusters: Math.max(1, current.minClusters),
        lastStartedAt: nowIso(),
      });
      if (!options?.silent) toast.success(`${current.name} started`, 'The warehouse is ready to run queries.');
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
      toast.info(`${current.name} stopped`);
    },

    createWarehouse: (input) => {
      const warehouse: Warehouse = {
        id: uid('wh'),
        name: input.name,
        kind: input.kind,
        size: input.size,
        status: 'stopped',
        autoStopMinutes: input.autoStopMinutes,
        minClusters: input.minClusters,
        maxClusters: input.maxClusters,
        activeClusters: 0,
        owner: CURRENT_USER.email,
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
    files: SEED_FILES,

    createFolder: (parentId, name) => {
      const parent = parentId ? get().files.find((file) => file.id === parentId) : undefined;
      const folder: WorkspaceFile = {
        id: uid('folder'),
        name,
        type: 'folder',
        parentId,
        path: `${parent?.path ?? ''}/${name}`,
        owner: CURRENT_USER.email,
        updatedAt: nowIso(),
        size: null,
        queryId: null,
      };
      set((state) => ({ files: [...state.files, folder] }));
      return folder;
    },

    renameFile: (id, name) =>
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
      }),

    deleteFile: (id) =>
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
        };
      }),

    moveFile: (id, parentId) =>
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
      }),

    /* ---------- 表与最近访问 ---------- */
    favoriteTables: SEED_FAVORITE_TABLES,
    toggleFavoriteTable: (fqn) =>
      set((state) => ({
        favoriteTables: state.favoriteTables.includes(fqn)
          ? state.favoriteTables.filter((item) => item !== fqn)
          : [fqn, ...state.favoriteTables],
      })),

    recents: SEED_RECENTS,
    addRecent: (item) =>
      set((state) => {
        const rest = state.recents.filter((recent) => !(recent.kind === item.kind && recent.refId === item.refId));
        return { recents: [{ ...item, id: uid('recent'), openedAt: nowIso() }, ...rest].slice(0, 30) };
      }),
    removeRecent: (id) => set((state) => ({ recents: state.recents.filter((item) => item.id !== id) })),
    clearRecents: () => set({ recents: [] }),

    /* ---------- 评论 ---------- */
    comments: {
      'q-top-customers': [
        {
          id: 'c-1',
          author: 'analytics_engineering',
          createdAt: new Date(Date.now() - 26 * 3600_000).toISOString(),
          body: 'Should we restrict this to the last 12 months before sharing with finance?',
          resolved: false,
        },
        {
          id: 'c-2',
          author: CURRENT_USER.email,
          createdAt: new Date(Date.now() - 20 * 3600_000).toISOString(),
          body: 'Good catch — added the order status filter, will add a date window next.',
          resolved: false,
        },
      ],
    },
    addComment: (key, body) =>
      set((state) => ({
        comments: {
          ...state.comments,
          [key]: [
            ...(state.comments[key] ?? []),
            { id: uid('comment'), author: CURRENT_USER.email, createdAt: nowIso(), body, resolved: false },
          ],
        },
      })),
    resolveComment: (key, id) =>
      set((state) => ({
        comments: {
          ...state.comments,
          [key]: (state.comments[key] ?? []).map((comment) =>
            comment.id === id ? { ...comment, resolved: !comment.resolved } : comment,
          ),
        },
      })),
    deleteComment: (key, id) =>
      set((state) => ({
        comments: { ...state.comments, [key]: (state.comments[key] ?? []).filter((comment) => comment.id !== id) },
      })),

    /* ---------- 全局浮层 ---------- */
    commandPaletteOpen: false,
    setCommandPaletteOpen: (open) => set({ commandPaletteOpen: open }),
    globalSearchOpen: false,
    setGlobalSearchOpen: (open) => set({ globalSearchOpen: open }),
    modal: null,
    setModal: (modal) => set({ modal }),
  };
});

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
