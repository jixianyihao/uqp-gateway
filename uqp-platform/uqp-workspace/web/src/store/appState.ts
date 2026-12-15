import type { DatasourceEntry, QueryResult } from '../api/WorkspaceBackend';
import type {
  Comment,
  EditorTab,
  HistoryEntry,
  LeftPanelId,
  ModalState,
  NavParams,
  PlatformCapabilities,
  QueryParameter,
  QuerySchedule,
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

export interface SessionState {
  /* ---------- 真实认证会话、租户、角色与能力开关 ---------- */
  authStatus: 'booting' | 'login' | 'ready';
  loginMessage: string;
  userAccount: string;
  userDisplayName: string;
  gatewayPublicUrl: string;
  consolePublicUrl: string;
  datasources: DatasourceEntry[];
  bootstrapFromServer: () => Promise<void>;
  loginWithToken: (ssoToken: string) => Promise<void>;
  logoutSession: () => Promise<void>;
  handleSessionExpired: (message?: string) => void;
  refreshWorkspaceData: () => Promise<void>;
  refreshSavedQueries: (includeFolders?: boolean) => Promise<void>;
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
}

export interface AppState extends SessionState {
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
  /** 仅返回本次完整成功的最后一个结果集，供“运行并导出”使用。 */
  runTab: (id: string, options?: { sql?: string; limit?: number | null }) => Promise<QueryResult | undefined>;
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
  createFolder: (parentId: string | null, name: string) => Promise<WorkspaceFile | null>;
  renameFile: (id: string, name: string) => Promise<boolean>;
  deleteFile: (id: string) => Promise<boolean>;
  moveFile: (id: string, parentId: string | null) => Promise<boolean>;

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
