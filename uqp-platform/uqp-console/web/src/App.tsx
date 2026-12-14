import { Spinner } from '@uqp/ui';
import React, { Suspense, useEffect } from 'react';
import { ApiError, loadSession, refreshPendingBadge } from './api/client';
import { ConsoleShell } from './components/ConsoleShell';
import { LayerHost } from './components/LayerHost';
import { ToastHost } from './components/ToastHost';
import { PLATFORM_PAGES, TITLES } from './lib/nav';
import { navHref } from './lib/url';
import { LoginPage } from './pages/LoginPage';
import { NotAdminPage } from './pages/NotAdminPage';
import { useAppStore } from './store/appStore';

const PAGES: Record<string, React.LazyExoticComponent<React.ComponentType>> = {
  overview: React.lazy(() => import('./pages/OverviewPage')),
  usage: React.lazy(() => import('./pages/UsagePage')),
  tenants: React.lazy(() => import('./pages/TenantsPage')),
  resources: React.lazy(() => import('./pages/ResourcesPage')),
  'trino-routing': React.lazy(() => import('./pages/TrinoRoutingPage')),
  accounts: React.lazy(() => import('./pages/AccountsPage')),
  'my-resources': React.lazy(() => import('./pages/MyResourcesPage')),
  system: React.lazy(() => import('./pages/SystemPage')),
  'resource-groups': React.lazy(() => import('./pages/ResourceGroupsPage')),
  rules: React.lazy(() => import('./pages/RulesPage')),
  overrides: React.lazy(() => import('./pages/OverridesPage')),
  protection: React.lazy(() => import('./pages/ProtectionPage')),
  'query-guards': React.lazy(() => import('./pages/ProtectionPage').then((m) => ({ default: m.QueryGuardsPage }))),
  'service-accounts': React.lazy(() => import('./pages/ServiceAccountsPage')),
  'person-revocations': React.lazy(() => import('./pages/PersonRevocationsPage')),
  networks: React.lazy(() => import('./pages/NetworksPage')),
  datasources: React.lazy(() => import('./pages/DatasourcesPage')),
  'trino-backends': React.lazy(() => import('./pages/TrinoBackendsPage')),
  'trino-backstop': React.lazy(() => import('./pages/TrinoBackstopPage')),
  changes: React.lazy(() => import('./pages/ChangesPage')),
  guide: React.lazy(() => import('./pages/ModelGuidePage')),
};

function GovernanceView() {
  const route = useAppStore((s) => s.route);
  const platformAdmin = useAppStore((s) => s.platformAdmin);
  const navSeq = useAppStore((s) => s.navSeq);
  const tenant = useAppStore((s) => s.tenant);
  const known = Object.hasOwn(PAGES, route);
  const denied = !platformAdmin && PLATFORM_PAGES.has(route);

  useEffect(() => {
    if (!known) window.location.replace(navHref('overview'));
  }, [known, route]);

  if (!known) return null;
  if (denied) {
    return (
      <div className="page-body no-access">
        <h1 className="page-title">无权访问「{TITLES[route]}」</h1>
        <p>此页面仅对平台管理员开放。</p>
        <a href={navHref('my-resources')}>返回我的资源</a>
      </div>
    );
  }
  const Page = PAGES[route];
  return (
    <Suspense
      fallback={
        <div className="boot">
          <Spinner label="正在加载页面" size={24} />
        </div>
      }
    >
      <Page key={`${route}:${tenant}:${navSeq}`} />
    </Suspense>
  );
}

export function App() {
  const authStatus = useAppStore((s) => s.authStatus);
  const hasLayers = useAppStore((s) => s.layers.length > 0);
  const route = useAppStore((s) => s.route);

  useEffect(() => {
    const onHashChange = () => {
      useAppStore.getState().syncFromLocation();
      window.scrollTo(0, 0);
    };
    window.addEventListener('hashchange', onHashChange);
    return () => window.removeEventListener('hashchange', onHashChange);
  }, []);

  useEffect(() => {
    let alive = true;
    void loadSession().then(
      (session) => {
        if (alive) useAppStore.getState().setSession(session);
      },
      (err) => {
        if (!alive) return;
        const st = useAppStore.getState();
        if (err instanceof ApiError && err.code === 'NOT_ADMIN') st.showNotAdmin();
        else st.showLogin(err instanceof ApiError && err.status !== 401 ? err.message : '');
      },
    );
    return () => {
      alive = false;
    };
  }, []);

  useEffect(() => {
    if (authStatus === 'ready') void refreshPendingBadge();
  }, [authStatus]);

  useEffect(() => {
    const title =
      authStatus === 'ready' && Object.hasOwn(TITLES, route)
        ? TITLES[route]
        : authStatus === 'not-admin'
          ? '没有控制台管理权限'
          : '登录';
    document.title = `${title} · UQP 管理控制台`;
  }, [authStatus, route]);

  return (
    <>
      <div id="app" inert={hasLayers}>
        {authStatus === 'booting' && (
          <div className="boot">
            <Spinner label="正在加载控制台" size={24} />
          </div>
        )}
        {authStatus === 'login' && <LoginPage />}
        {authStatus === 'not-admin' && <NotAdminPage />}
        {authStatus === 'ready' && (
          <ConsoleShell>
            <GovernanceView />
          </ConsoleShell>
        )}
      </div>
      <LayerHost />
      <ToastHost />
    </>
  );
}
