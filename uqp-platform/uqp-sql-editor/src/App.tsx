import React from 'react';
import { EmptyState, Toaster } from './components';
import { SqlEditorPage } from './editor/SqlEditorPage';
import { SideNav, TopNav } from './layout/Shell';
import { useGlobalHotkeys } from './lib/useGlobalHotkeys';
import { CommandPalette } from './overlays/CommandPalette';
import { GlobalSearch } from './overlays/GlobalSearch';
import { Modals } from './overlays/Modals';
import { CatalogExplorerPage } from './pages/CatalogExplorerPage';
import { AgentsPage } from './pages/agents';
import { AiGatewayPage } from './pages/ai-gateway';
import { AlertsPage } from './pages/alerts';
import { ComputePage } from './pages/compute';
import { DashboardsPage } from './pages/dashboards';
import { DataIngestionPage } from './pages/data-ingestion';
import { DiscoverPage } from './pages/discover';
import { ExperimentsPage } from './pages/experiments';
import { FeaturesPage } from './pages/features';
import { GenieAgentsPage } from './pages/genie-agents';
import { JobsPage } from './pages/jobs';
import { MarketplacePage } from './pages/marketplace';
import { ModelsPage } from './pages/models';
import { PlaygroundPage } from './pages/playground';
import { QueriesPage } from './pages/QueriesPage';
import { QueryHistoryPage } from './pages/QueryHistoryPage';
import { RecentsPage } from './pages/RecentsPage';
import { RunsPage } from './pages/runs';
import { ServingPage } from './pages/serving';
import { VisualDataPrepPage } from './pages/visual-data-prep';
import { WarehousesPage } from './pages/WarehousesPage';
import { WorkspacePage } from './pages/WorkspacePage';
import { useAppStore } from './store/appStore';

/**
 * 兜底渲染：导航里的 24 个路由都已接线，`new` 只是下拉触发器、不会真正导航，
 * 所以这里实际上不会被访问到；保留一个确定的渲染结果，避免出现空白页。
 */
const RouteFallback: React.FC = () => (
  <div className="db-page">
    <div className="db-page__body">
      <EmptyState
        icon="info"
        title="Nothing to show"
        description="The selected workspace page is not part of this replica."
      />
    </div>
  </div>
);

const RouteView: React.FC = () => {
  const route = useAppStore((s) => s.route);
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
    case 'models':
      return <ModelsPage />;
    case 'data-ingestion':
      return <DataIngestionPage />;
    case 'jobs':
      return <JobsPage />;
    case 'runs':
      return <RunsPage />;
    case 'compute':
      return <ComputePage />;
    case 'discover':
      return <DiscoverPage />;
    case 'marketplace':
      return <MarketplacePage />;
    case 'dashboards':
      return <DashboardsPage />;
    case 'genie-agents':
      return <GenieAgentsPage />;
    case 'alerts':
      return <AlertsPage />;
    case 'visual-data-prep':
      return <VisualDataPrepPage />;
    case 'playground':
      return <PlaygroundPage />;
    case 'agents':
      return <AgentsPage />;
    case 'ai-gateway':
      return <AiGatewayPage />;
    case 'experiments':
      return <ExperimentsPage />;
    case 'features':
      return <FeaturesPage />;
    case 'serving':
      return <ServingPage />;
    default:
      return <RouteFallback />;
  }
};

export const App: React.FC = () => {
  const topNavHidden = useAppStore((s) => s.topNavHidden);
  useGlobalHotkeys();
  return (
    <div className="db-app">
      {topNavHidden ? null : <TopNav />}
      <div className="db-body">
        {topNavHidden ? null : <SideNav />}
        <main className="db-main">
          <RouteView />
        </main>
      </div>
      <CommandPalette />
      <GlobalSearch />
      <Modals />
      <Toaster />
    </div>
  );
};

export default App;
