import type { IconName } from '../icons/Icon';
import type { RouteId } from '../store/types';

export interface NavItem {
  id: RouteId;
  label: string;
  icon: IconName;
}

export interface NavGroup {
  label: string | null;
  items: NavItem[];
}

/** 左侧工作区导航，与 Databricks 的分组一致。 */
export const NAV_GROUPS: NavGroup[] = [
  {
    label: null,
    items: [
      { id: 'new', label: 'New', icon: 'nav-new' },
      { id: 'workspace', label: 'Workspace', icon: 'nav-workspace' },
      { id: 'recents', label: 'Recents', icon: 'nav-recents' },
      { id: 'catalog', label: 'Catalog', icon: 'nav-catalog' },
      { id: 'jobs', label: 'Jobs & Pipelines', icon: 'nav-jobs' },
      { id: 'compute', label: 'Compute', icon: 'nav-compute' },
      { id: 'discover', label: 'Discover', icon: 'nav-discover' },
      { id: 'marketplace', label: 'Marketplace', icon: 'nav-marketplace' },
    ],
  },
  {
    label: 'Analytics',
    items: [
      { id: 'dashboards', label: 'Dashboards', icon: 'nav-dashboards' },
      { id: 'genie-agents', label: 'Genie Agents', icon: 'nav-genie' },
      { id: 'alerts', label: 'Alerts', icon: 'nav-alerts' },
      { id: 'visual-data-prep', label: 'Visual Data Prep', icon: 'nav-visual-data-prep' },
    ],
  },
  {
    label: 'Lakehouse',
    items: [
      { id: 'sql-editor', label: 'SQL Editor', icon: 'nav-sql-editor' },
      { id: 'queries', label: 'Queries', icon: 'nav-queries' },
      { id: 'query-history', label: 'Query History', icon: 'nav-query-history' },
      { id: 'sql-warehouses', label: 'SQL Warehouses', icon: 'nav-sql-warehouses' },
    ],
  },
  {
    label: 'Data Engineering',
    items: [
      { id: 'runs', label: 'Runs', icon: 'nav-runs' },
      { id: 'data-ingestion', label: 'Data Ingestion', icon: 'nav-data-ingestion' },
    ],
  },
  {
    label: 'AI/ML',
    items: [
      { id: 'playground', label: 'Playground', icon: 'nav-playground' },
      { id: 'agents', label: 'Agents', icon: 'nav-agents' },
      { id: 'ai-gateway', label: 'AI Gateway', icon: 'nav-ai-gateway' },
      { id: 'experiments', label: 'Experiments', icon: 'nav-experiments' },
      { id: 'features', label: 'Features', icon: 'nav-features' },
      { id: 'models', label: 'Models', icon: 'nav-models' },
      { id: 'serving', label: 'Serving', icon: 'nav-serving' },
    ],
  },
];

export const NAV_LABEL: Record<RouteId, string> = NAV_GROUPS.flatMap((group) => group.items).reduce(
  (acc, item) => ({ ...acc, [item.id]: item.label }),
  {} as Record<RouteId, string>,
);
