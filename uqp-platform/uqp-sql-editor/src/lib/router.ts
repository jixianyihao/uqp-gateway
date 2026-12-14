import type { NavParams, RouteId } from '../store/types';

export const VALID_ROUTES: ReadonlySet<RouteId> = new Set<RouteId>([
  'workspace',
  'recents',
  'catalog',
  'notebooks',
  'jobs',
  'compute',
  'discover',
  'marketplace',
  'dashboards',
  'genie-agents',
  'alerts',
  'visual-data-prep',
  'sql-editor',
  'queries',
  'query-history',
  'sql-warehouses',
  'runs',
  'data-ingestion',
  'approvals',
  'playground',
  'agents',
  'ai-gateway',
  'experiments',
  'features',
  'models',
  'serving',
  'gov-overview',
  'gov-my-resources',
  'gov-routing',
  'gov-trino-routing',
  'gov-accounts',
  'gov-usage',
  'gov-changes',
  'gov-tenants',
  'gov-resources',
  'gov-datasources',
  'gov-query-guards',
  'gov-system',
  'gov-guide',
  'gov-resource-groups',
  'gov-rules',
  'gov-overrides',
  'gov-protection',
  'gov-service-accounts',
  'gov-person-revocations',
  'gov-networks',
  'gov-trino-backends',
  'gov-trino-backstop',
]);

export interface ParsedRoute {
  route: RouteId;
  params: NavParams;
}

const PARAM_KEYS: ReadonlyArray<keyof NavParams> = ['table', 'folder', 'q', 'id', 'filter', 'tab'];

export function parseRouteHash(hashStr?: string): ParsedRoute {
  const rawHash = hashStr ?? (typeof window !== 'undefined' ? window.location.hash : '');
  const cleaned = rawHash.replace(/^#\/?/, '');
  const qIndex = cleaned.indexOf('?');
  const rawRoute = (qIndex < 0 ? cleaned : cleaned.slice(0, qIndex)).trim();
  const route: RouteId = VALID_ROUTES.has(rawRoute as RouteId) ? (rawRoute as RouteId) : 'sql-editor';
  const search = new URLSearchParams(qIndex < 0 ? '' : cleaned.slice(qIndex + 1));
  const params: NavParams = {};
  for (const key of PARAM_KEYS) {
    const val = search.get(key);
    if (val !== null && val !== '') params[key] = val;
  }
  return { route, params };
}

export function buildRouteHash(route: RouteId, params?: NavParams): string {
  const search = new URLSearchParams();
  if (params) {
    for (const key of PARAM_KEYS) {
      const val = params[key];
      if (val !== undefined && val !== '') search.set(key, val);
    }
  }
  const qs = search.toString();
  return `#/${route}${qs ? `?${qs}` : ''}`;
}

/** OIDC 跳转只带查询定位信息。 */
export function queryReturnPath(hash: string): string {
  if (!/^#\/?(?:queries|sql-editor)\?/.test(hash)) return '/';
  const { route, params } = parseRouteHash(hash);
  return params.id ? '/' + buildRouteHash(route, { id: params.id }) : '/';
}

export function syncRouteHash(route: RouteId, params?: NavParams, replace = false): void {
  if (typeof window === 'undefined') return;
  const target = buildRouteHash(route, params);
  if (window.location.hash === target) return;
  if (replace) {
    window.history.replaceState(null, '', target);
  } else {
    window.location.hash = target;
  }
}
