import React, { Suspense, lazy, useEffect } from 'react';
import { EmptyState, Spinner, Toaster } from './components';
import { SideNav, TopNav } from './layout/Shell';
import { hasUnsavedTabChanges } from './lib/drafts';
import { isConsolePlane } from './lib/plane';
import { parseRouteHash } from './lib/router';
import { useGlobalHotkeys } from './lib/useGlobalHotkeys';
import { CommandPalette } from './overlays/CommandPalette';
import { GlobalSearch } from './overlays/GlobalSearch';
import { Modals } from './overlays/Modals';
import { LoginPage } from './pages/LoginPage';
import { useAppStore } from './store/appStore';

const SqlEditorPage = lazy(() => import('./editor/SqlEditorPage').then((m) => ({ default: m.SqlEditorPage })));
const QueriesPage = lazy(() => import('./pages/QueriesPage').then((m) => ({ default: m.QueriesPage })));
const QueryHistoryPage = lazy(() => import('./pages/QueryHistoryPage').then((m) => ({ default: m.QueryHistoryPage })));
const WarehousesPage = lazy(() => import('./pages/WarehousesPage').then((m) => ({ default: m.WarehousesPage })));
const CatalogExplorerPage = lazy(() =>
  import('./pages/CatalogExplorerPage').then((m) => ({ default: m.CatalogExplorerPage })),
);
const WorkspacePage = lazy(() => import('./pages/WorkspacePage').then((m) => ({ default: m.WorkspacePage })));
const RecentsPage = lazy(() => import('./pages/RecentsPage').then((m) => ({ default: m.RecentsPage })));
const NotebooksPage = lazy(() => import('./pages/NotebooksPage').then((m) => ({ default: m.NotebooksPage })));
const DashboardsPage = lazy(() => import('./pages/DashboardsPage').then((m) => ({ default: m.DashboardsPage })));
const AlertsPage = lazy(() => import('./pages/AlertsPage').then((m) => ({ default: m.AlertsPage })));
const JobsPage = lazy(() => import('./pages/JobsPage').then((m) => ({ default: m.JobsPage })));
const RunsPage = lazy(() => import('./pages/RunsPage').then((m) => ({ default: m.RunsPage })));
const VisualDataPrepPage = lazy(() =>
  import('./pages/VisualDataPrepPage').then((m) => ({ default: m.VisualDataPrepPage })),
);
const DataIngestionPage = lazy(() =>
  import('./pages/DataIngestionPage').then((m) => ({ default: m.DataIngestionPage })),
);
const ComputePage = lazy(() => import('./pages/ComputePage').then((m) => ({ default: m.ComputePage })));
const DiscoverPage = lazy(() => import('./pages/DiscoverPage').then((m) => ({ default: m.DiscoverPage })));
const MarketplacePage = lazy(() => import('./pages/MarketplacePage').then((m) => ({ default: m.MarketplacePage })));
const GeniePage = lazy(() => import('./pages/GeniePage').then((m) => ({ default: m.GeniePage })));
const AiGatewayPage = lazy(() => import('./pages/AiGatewayPage').then((m) => ({ default: m.AiGatewayPage })));
const PlaygroundPage = lazy(() => import('./pages/PlaygroundPage').then((m) => ({ default: m.PlaygroundPage })));
const AgentsPage = lazy(() => import('./pages/AgentsPage').then((m) => ({ default: m.AgentsPage })));
const ExperimentsPage = lazy(() => import('./pages/ExperimentsPage').then((m) => ({ default: m.ExperimentsPage })));
const FeaturesPage = lazy(() => import('./pages/FeaturesPage').then((m) => ({ default: m.FeaturesPage })));
const ModelsPage = lazy(() => import('./pages/ModelsPage').then((m) => ({ default: m.ModelsPage })));
const ServingPage = lazy(() => import('./pages/ServingPage').then((m) => ({ default: m.ServingPage })));
const GovernancePortalPage = lazy(() =>
  import('./pages/GovernancePortalPage').then((m) => ({ default: m.GovernancePortalPage })),
);

const RouteLoading: React.FC = () => (
  <div className="db-page">
    <div className="db-page__body" style={{ display: 'flex', alignItems: 'center', justifyContent: 'center', minHeight: 240 }}>
      <Spinner size={24} label="正在加载页面" />
    </div>
  </div>
);

const RouteFallback: React.FC = () => (
  <div className="db-page">
    <div className="db-page__body">
      <EmptyState icon="info" title="暂无内容" description="当前访问的页面地址未启用或不存在。" />
    </div>
  </div>
);

const RouteView: React.FC = () => {
  const route = useAppStore((s) => s.route);
  // Execution results belong to one viewer and one open page, including deep-linked assets.
  const viewer = useAppStore((s) => JSON.stringify([s.tenantId, s.userAccount, s.userRole]));
  const assetId = useAppStore((s) => s.navParams.id);
  const assetKey = JSON.stringify([viewer, assetId]);
  if (route.startsWith('gov-')) {
    return <GovernancePortalPage routeId={route} />;
  }
  switch (route) {
    case 'sql-editor':
      return <SqlEditorPage />;
    case 'queries':
      return <QueriesPage />;
    case 'query-history':
      return <QueryHistoryPage />;
    case 'sql-warehouses':
      return <WarehousesPage />;
    case 'catalog':
      return <CatalogExplorerPage />;
    case 'workspace':
      return <WorkspacePage />;
    case 'recents':
      return <RecentsPage />;
    case 'notebooks':
      return <NotebooksPage key={assetKey} />;
    case 'dashboards':
      return <DashboardsPage key={assetKey} />;
    case 'alerts':
      return <AlertsPage key={viewer} />;
    case 'jobs':
      return <JobsPage />;
    case 'runs':
      return <RunsPage />;
    case 'visual-data-prep':
      return <VisualDataPrepPage />;
    case 'data-ingestion':
      return <DataIngestionPage key={viewer} />;
    case 'compute':
      return <ComputePage />;
    case 'discover':
      return <DiscoverPage />;
    case 'marketplace':
      return <MarketplacePage />;
    case 'genie-agents':
      return <GeniePage key={assetKey} />;
    case 'ai-gateway':
      return <AiGatewayPage />;
    case 'playground':
      return <PlaygroundPage />;
    case 'agents':
      return <AgentsPage />;
    case 'experiments':
      return <ExperimentsPage />;
    case 'features':
      return <FeaturesPage key={viewer} />;
    case 'models':
      return <ModelsPage />;
    case 'serving':
      return <ServingPage />;
    default:
      return <RouteFallback />;
  }
};

export const App: React.FC = () => {
  const authStatus = useAppStore((s) => s.authStatus);
  const bootstrapFromServer = useAppStore((s) => s.bootstrapFromServer);
  const topNavHidden = useAppStore((s) => s.topNavHidden);
  const workspaceEnabled = useAppStore((s) => s.capabilities.workspace ?? true);
  useGlobalHotkeys();

  useEffect(() => {
    document.title = isConsolePlane() || !workspaceEnabled ? 'UQP 管理控制台' : 'UQP 统一湖仓工作台';
  }, [workspaceEnabled]);

  // 启动时向服务端校验统一 SSO 会话并加载当前租户上下文与数据资产
  useEffect(() => {
    void bootstrapFromServer();
  }, [bootstrapFromServer]);

  // 同步浏览器前进/后退与深链地址（如 #/sql-editor?id=...、#/dashboards?id=...、#/gov-tenants）
  useEffect(() => {
    if (authStatus !== 'ready') return;
    const applyHash = () => {
      const { route, params } = parseRouteHash();
      if (!workspaceEnabled && !route.startsWith('gov-')) return;
      const state = useAppStore.getState();
      state.navigate(route, params, { syncUrl: false });
      if (route === 'sql-editor' && params.id) {
        const exists = state.queries.some((q) => q.id === params.id);
        if (exists) state.openQueryInTab(params.id);
      }
    };
    if (window.location.hash) applyHash();
    window.addEventListener('hashchange', applyHash);
    return () => window.removeEventListener('hashchange', applyHash);
  }, [authStatus, workspaceEnabled]);

  // 存在未保存 SQL 草稿修改时，关闭/刷新标签页前给予浏览器二次确认提示
  useEffect(() => {
    const onBeforeUnload = (event: BeforeUnloadEvent) => {
      const st = useAppStore.getState();
      if (st.authStatus === 'ready' && hasUnsavedTabChanges(st.tabs)) {
        event.preventDefault();
        event.returnValue = '';
      }
    };
    window.addEventListener('beforeunload', onBeforeUnload);
    return () => window.removeEventListener('beforeunload', onBeforeUnload);
  }, []);

  if (authStatus === 'booting') {
    return (
      <div className="db-app" style={{ alignItems: 'center', justifyContent: 'center' }}>
        <Spinner size={28} label="正在校验统一登录会话" />
      </div>
    );
  }

  if (authStatus === 'login') {
    return (
      <>
        <LoginPage />
        <Toaster />
      </>
    );
  }

  return (
    <div className="db-app">
      {topNavHidden ? null : <TopNav />}
      <div className="db-body">
        {topNavHidden ? null : <SideNav />}
        <main className="db-main">
          <Suspense fallback={<RouteLoading />}>
            <RouteView />
          </Suspense>
        </main>
      </div>
      {workspaceEnabled ? (
        <>
          <CommandPalette />
          <GlobalSearch />
          <Modals />
        </>
      ) : null}
      <Toaster />
    </div>
  );
};

export default App;
