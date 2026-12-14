import React, { Suspense, lazy, useEffect, useMemo } from 'react';
import { Button, EmptyState, Spinner } from '../components';
import { refreshPendingBadge } from '../governance/api/client';
import { LayerHost } from '../governance/components/LayerHost';
import { ToastHost } from '../governance/components/ToastHost';
import { PLATFORM_PAGES, TENANT_PAGES } from '../governance/lib/nav';
import { parseHash } from '../governance/lib/url';
import { useAppStore as useGovStore } from '../governance/store/appStore';
import '../governance/styles/app.css';
import { NAV_LABEL } from '../layout/nav';
import { isConsolePlane } from '../lib/plane';
import { useAppStore } from '../store/appStore';
import type { RouteId } from '../store/types';

const GOV_PAGES: Record<string, React.LazyExoticComponent<React.ComponentType>> = {
  overview: lazy(() => import('../governance/pages/OverviewPage')),
  usage: lazy(() => import('../governance/pages/UsagePage')),
  tenants: lazy(() => import('../governance/pages/TenantsPage')),
  resources: lazy(() => import('../governance/pages/ResourcesPage')),
  'trino-routing': lazy(() => import('../governance/pages/TrinoRoutingPage')),
  accounts: lazy(() => import('../governance/pages/AccountsPage')),
  'my-resources': lazy(() => import('../governance/pages/MyResourcesPage')),
  system: lazy(() => import('../governance/pages/SystemPage')),
  'resource-groups': lazy(() => import('../governance/pages/ResourceGroupsPage')),
  rules: lazy(() => import('../governance/pages/RulesPage')),
  overrides: lazy(() => import('../governance/pages/OverridesPage')),
  protection: lazy(() => import('../governance/pages/ProtectionPage')),
  'query-guards': lazy(() => import('../governance/pages/ProtectionPage').then((m) => ({ default: m.QueryGuardsPage }))),
  'service-accounts': lazy(() => import('../governance/pages/ServiceAccountsPage')),
  'person-revocations': lazy(() => import('../governance/pages/PersonRevocationsPage')),
  networks: lazy(() => import('../governance/pages/NetworksPage')),
  datasources: lazy(() => import('../governance/pages/DatasourcesPage')),
  'trino-backends': lazy(() => import('../governance/pages/TrinoBackendsPage')),
  'trino-backstop': lazy(() => import('../governance/pages/TrinoBackstopPage')),
  changes: lazy(() => import('../governance/pages/ChangesPage')),
  guide: lazy(() => import('../governance/pages/ModelGuidePage')),
};

function toGovKey(routeId: RouteId): string {
  if (routeId === 'gov-routing') return 'trino-routing';
  return routeId.startsWith('gov-') ? routeId.slice(4) : 'overview';
}

const ROLE_TEXT = {
  member: '租户成员',
  tenant_admin: '租户管理员',
  platform_admin: '平台管理员',
} as const;

export const GovernancePortalPage: React.FC<{ routeId: RouteId }> = ({ routeId }) => {
  const userAccount = useAppStore((s) => s.userAccount);
  const userRole = useAppStore((s) => s.userRole);
  const capabilities = useAppStore((s) => s.capabilities);
  const visibleTenants = useAppStore((s) => s.visibleGovTenants);
  const reloadSeconds = useAppStore((s) => s.reloadSeconds);
  const dayOffset = useAppStore((s) => s.dayOffset);
  const sessionExpiresAt = useAppStore((s) => s.sessionExpiresAt);
  const navParams = useAppStore((s) => s.navParams);
  const navigate = useAppStore((s) => s.navigate);

  const govTenant = useGovStore((s) => s.tenant);
  const setGovTenant = useGovStore((s) => s.setTenant);
  const govNavSeq = useGovStore((s) => s.navSeq);
  const govSetSession = useGovStore((s) => s.setSession);
  const govSyncFromLocation = useGovStore((s) => s.syncFromLocation);

  const govKey = toGovKey(routeId);
  const isPlatformOnly = PLATFORM_PAGES.has(govKey);
  const allowed =
    capabilities.governance &&
    (isPlatformOnly ? userRole === 'platform_admin' : userRole === 'platform_admin' || userRole === 'tenant_admin');

  // 将统一会话同步进治理状态机，实现一次 SSO 登录直通全部 19 个治理页
  useEffect(() => {
    if (!allowed || !userAccount) return;
    govSetSession({
      account: userAccount,
      expiresAt: sessionExpiresAt,
      platformAdmin: userRole === 'platform_admin',
      tenants: visibleTenants,
      reloadSeconds,
      dayOffset,
    });
    void refreshPendingBadge();
  }, [allowed, userAccount, sessionExpiresAt, userRole, visibleTenants, reloadSeconds, dayOffset, govSetSession]);

  // 路由或 tab 变更时同步 URL 查询参数到治理状态机
  useEffect(() => {
    if (!allowed) return;
    const parsed = parseHash(window.location.hash);
    useGovStore.setState({ route: govKey, params: parsed.params });
    govSyncFromLocation();
  }, [allowed, govKey, navParams.tab, navParams.filter, navParams.id, govSyncFromLocation]);

  const PageComponent = useMemo(() => GOV_PAGES[govKey] ?? GOV_PAGES.overview, [govKey]);
  const title = NAV_LABEL[routeId] ?? '平台治理';
  const showTenantFilter = TENANT_PAGES.has(govKey) && visibleTenants.length > 0;

  if (!allowed) {
    return (
      <div className="db-page">
        <div className="db-page__body">
          <EmptyState
            icon="shield"
            title="无权访问该治理页面（403）"
            description={`当前账号角色为「${ROLE_TEXT[userRole]}」，仅${isPlatformOnly ? '平台管理员' : '租户管理员或平台管理员'}可访问「${title}」。`}
            actions={
              capabilities.workspace && !isConsolePlane() ? (
                <Button variant="primary" onClick={() => navigate('sql-editor')}>
                  返回 SQL 编辑器
                </Button>
              ) : (
                <Button variant="primary" onClick={() => navigate(userRole === 'tenant_admin' ? 'gov-my-resources' : 'gov-overview')}>
                  {userRole === 'tenant_admin' ? '返回我的资源' : '返回治理总览'}
                </Button>
              )
            }
          />
        </div>
      </div>
    );
  }

  return (
    <div className="uqp-gov" style={{ flex: 1, minWidth: 0, overflow: 'auto', background: 'var(--paper)', padding: 0 }}>
      {showTenantFilter ? (
        <div
          style={{
            display: 'flex',
            alignItems: 'center',
            justifyContent: 'flex-end',
            gap: 10,
            padding: '8px 24px',
            background: 'var(--surface)',
            borderBottom: '1px solid var(--rule-soft)',
          }}
        >
          {visibleTenants.length === 1 ? (
            <span className="tenant-one">治理租户：{visibleTenants[0].name}</span>
          ) : (
            <div className="tenant-switch">
              <label htmlFor="uqp-gov-tenant-select">治理租户筛选</label>
              <select
                id="uqp-gov-tenant-select"
                aria-label="筛选治理租户"
                value={govTenant}
                onChange={(e) => setGovTenant(e.target.value)}
              >
                <option value="">全部租户</option>
                {visibleTenants.map((t) => (
                  <option key={t.id} value={t.id}>
                    {t.name}（{t.id}）
                  </option>
                ))}
              </select>
            </div>
          )}
        </div>
      ) : null}
      <div className="content" style={{ width: '100%', maxWidth: 'none', margin: 0, padding: 0 }}>
        <Suspense
          fallback={
            <div style={{ display: 'flex', justifyContent: 'center', padding: 48 }}>
              <Spinner size={24} label="正在加载治理模块" />
            </div>
          }
        >
          <PageComponent key={`${govKey}:${govTenant}:${govNavSeq}`} />
        </Suspense>
      </div>
      <div className="uqp-gov-host">
        <LayerHost />
        <ToastHost />
      </div>
    </div>
  );
};

export default GovernancePortalPage;
