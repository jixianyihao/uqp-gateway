import React, { lazy } from 'react';
import { EmptyState } from './components';
import { currentTenantRole } from './features/access/tenantAccess';
import { CommandPalette } from './overlays/CommandPalette';
import { GlobalSearch } from './overlays/GlobalSearch';
import { Modals } from './overlays/Modals';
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
const JobsPage = lazy(() => import('./features/jobs/JobsPage').then((m) => ({ default: m.JobsPage })));
const RunsPage = lazy(() => import('./features/jobs/RunsPage').then((m) => ({ default: m.RunsPage })));
const VisualDataPrepPage = lazy(() =>
  import('./pages/VisualDataPrepPage').then((m) => ({ default: m.VisualDataPrepPage })),
);
const DataIngestionPage = lazy(() =>
  import('./pages/DataIngestionPage').then((m) => ({ default: m.DataIngestionPage })),
);
const ApprovalsPage = lazy(() => import('./pages/ApprovalsPage').then((m) => ({ default: m.ApprovalsPage })));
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

const RouteFallback: React.FC = () => (
  <div className="db-page">
    <div className="db-page__body">
      <EmptyState icon="info" title="暂无内容" description="当前访问的页面地址未启用或不存在。" />
    </div>
  </div>
);

export const WorkspaceRouteView: React.FC = () => {
  const route = useAppStore((s) => s.route);
  // Execution results belong to one viewer and one open page, including deep-linked assets.
  const viewer = useAppStore((s) => JSON.stringify([s.tenantId, s.userAccount, currentTenantRole(s)]));
  const assetId = useAppStore((s) => s.navParams.id);
  const assetKey = JSON.stringify([viewer, assetId]);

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
      return <JobsPage key={viewer} />;
    case 'runs':
      return <RunsPage />;
    case 'visual-data-prep':
      return <VisualDataPrepPage key={viewer} />;
    case 'data-ingestion':
      return <DataIngestionPage key={viewer} />;
    case 'approvals':
      return <ApprovalsPage key={viewer} />;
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

export const WorkspaceOverlays: React.FC = () => (
  <>
    <CommandPalette />
    <GlobalSearch />
    <Modals />
  </>
);
