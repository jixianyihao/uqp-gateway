import React, { Suspense, useEffect, useMemo, useState } from 'react';
import { ApiError, logout, refreshPendingBadge, request } from './api/client';
import { Icon } from './components/Icon';
import { LayerHost } from './components/LayerHost';
import { Btn, LoadingBlock } from './components/Primitives';
import { ToastHost } from './components/ToastHost';
import { fmtClock } from './lib/format';
import {
  navTargetFor,
  PLATFORM_NAV,
  PLATFORM_PAGES,
  TENANT_NAV,
  TENANT_PAGES,
  TITLES,
} from './lib/nav';
import { navHref } from './lib/url';
import { LoginPage } from './pages/LoginPage';
import { NotAdminPage } from './pages/NotAdminPage';
import { useAppStore, type SessionInfo } from './store/appStore';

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

const COLLAPSE_KEY = 'uqp-console-nav-collapsed';
/** 窄屏断点：与 app.css 里抽屉式导航的断点一致。 */
const NARROW_QUERY = '(max-width: 780px)';

function readCollapsed(): boolean {
  try {
    return (
      sessionStorage.getItem(COLLAPSE_KEY) === '1' &&
      !window.matchMedia(NARROW_QUERY).matches
    );
  } catch {
    return false;
  }
}

export const App: React.FC = () => {
  const authStatus = useAppStore((s) => s.authStatus);
  const account = useAppStore((s) => s.account);
  const expiresAt = useAppStore((s) => s.expiresAt);
  const platformAdmin = useAppStore((s) => s.platformAdmin);
  const tenants = useAppStore((s) => s.tenants);
  const tenant = useAppStore((s) => s.tenant);
  const pendingBadge = useAppStore((s) => s.pendingBadge);
  const route = useAppStore((s) => s.route);
  const params = useAppStore((s) => s.params);
  const navSeq = useAppStore((s) => s.navSeq);
  const layersCount = useAppStore((s) => s.layers.length);
  const setSession = useAppStore((s) => s.setSession);
  const showLogin = useAppStore((s) => s.showLogin);
  const setTenant = useAppStore((s) => s.setTenant);
  const syncFromLocation = useAppStore((s) => s.syncFromLocation);

  const [collapsed, setCollapsed] = useState<boolean>(readCollapsed);
  const [mobileOpen, setMobileOpen] = useState(false);
  const [isNarrow, setIsNarrow] = useState(() => window.matchMedia(NARROW_QUERY).matches);
  const [expandedSubs, setExpandedSubs] = useState<Record<string, boolean>>({});

  useEffect(() => {
    const onHashChange = () => {
      if (useAppStore.getState().account) {
        syncFromLocation();
        window.scrollTo(0, 0);
      }
    };
    window.addEventListener('hashchange', onHashChange);
    return () => window.removeEventListener('hashchange', onHashChange);
  }, [syncFromLocation]);

  useEffect(() => {
    let alive = true;
    (async () => {
      try {
        const s = await request<SessionInfo>('GET', '/api/v1/session', undefined, { auth: false });
        if (!alive) return;
        setSession(s);
        void refreshPendingBadge();
      } catch (err) {
        if (!alive) return;
        const msg = err instanceof ApiError && err.status !== 401 ? err.message : '';
        showLogin(msg);
      }
    })();
    return () => {
      alive = false;
    };
  }, [setSession, showLogin]);

  const effectiveRoute = useMemo(() => {
    if (!PAGES[route] || (PLATFORM_PAGES.has(route) && !platformAdmin)) return 'overview';
    return route;
  }, [route, platformAdmin]);

  useEffect(() => {
    if (authStatus !== 'ready') return;
    if (effectiveRoute !== route) {
      window.location.replace('#/overview');
      return;
    }
    document.title = `${TITLES[effectiveRoute] || '概览'} · 统一查询平台控制台`;
  }, [authStatus, effectiveRoute, route]);

  const navTarget = useMemo(
    () => navTargetFor(effectiveRoute, params.get('tab') || '', platformAdmin),
    [effectiveRoute, params, platformAdmin],
  );

  useEffect(() => {
    setExpandedSubs((prev) => (prev[navTarget.key] ? prev : { ...prev, [navTarget.key]: true }));
  }, [navTarget.key]);

  useEffect(() => {
    if (!mobileOpen) return;
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape' && useAppStore.getState().layers.length === 0) {
        setMobileOpen(false);
      }
    };
    document.addEventListener('keydown', onKey);
    return () => document.removeEventListener('keydown', onKey);
  }, [mobileOpen]);

  // 抽屉只属于窄屏：视口回到宽屏就收掉，否则遮罩会一直盖在正文上。
  useEffect(() => {
    const mq = window.matchMedia(NARROW_QUERY);
    const onChange = () => {
      setIsNarrow(mq.matches);
      setMobileOpen(false);
    };
    mq.addEventListener('change', onChange);
    return () => mq.removeEventListener('change', onChange);
  }, []);

  const handleToggleMenu = () => {
    if (isNarrow) {
      setMobileOpen((v) => !v);
    } else {
      setCollapsed((v) => {
        const next = !v;
        try {
          sessionStorage.setItem(COLLAPSE_KEY, next ? '1' : '');
        } catch {
          // ignore
        }
        return next;
      });
    }
  };

  const navGroups = platformAdmin ? PLATFORM_NAV : TENANT_NAV;
  const badgeTarget = platformAdmin ? 'changes' : 'my-resources';
  const showTenantSwitcher = TENANT_PAGES.has(effectiveRoute) && tenants.length > 0;
  const PageComponent = PAGES[effectiveRoute] || PAGES.overview;

  return (
    <>
      <div id="app" className="app" aria-busy={authStatus === 'booting' ? 'true' : undefined} inert={layersCount > 0 || undefined}>
        {authStatus === 'booting' ? (
          <p className="boot">正在加载…</p>
        ) : authStatus === 'login' ? (
          <LoginPage />
        ) : (
          <>
            <header className="topbar">
              <button
                type="button"
                className="skip-link"
                onClick={() => document.getElementById('main')?.focus()}
              >
                跳到正文
              </button>
              <button
                id="menu-toggle"
                type="button"
                className="btn btn-ghost btn-icon menu-toggle"
                aria-label="展开或收起菜单"
                aria-controls="sidenav"
                aria-expanded={isNarrow ? mobileOpen : !collapsed}
                onClick={handleToggleMenu}
              >
                <Icon name="menu" />
                <span className="sr-only">菜单</span>
              </button>
              <a className="brand" href="#/overview">
                <span className="brand-mark" aria-hidden="true">
                  UQP
                </span>
                <span className="brand-main">统一查询平台</span>
                <span className="brand-sub">控制台</span>
              </a>
              {showTenantSwitcher ? (
                tenants.length === 1 ? (
                  <span className="tenant-one">{tenants[0].name}</span>
                ) : (
                  <div id="tenant-switch" className="tenant-switch">
                    <label htmlFor="tenant-select">租户</label>
                    <select
                      id="tenant-select"
                      aria-label="筛选租户"
                      value={tenant}
                      onChange={(e) => setTenant(e.target.value)}
                    >
                      <option value="">全部租户</option>
                      {tenants.map((t) => (
                        <option key={t.id} value={t.id}>
                          {t.name}
                        </option>
                      ))}
                    </select>
                  </div>
                )
              ) : null}
              <div className="who">
                <span className="who-name" title={expiresAt ? `登录有效到 ${fmtClock(expiresAt)}` : undefined}>
                  <span className="who-account">{account}</span>
                  <span className={platformAdmin ? 'who-role-pill is-platform' : 'who-role-pill'}>
                    {platformAdmin ? '平台管理员' : '租户管理员'}
                  </span>
                </span>
                <Btn kind="text" onClick={() => void logout()}>
                  退出
                </Btn>
              </div>
            </header>

            <div className={collapsed ? 'shell is-collapsed' : 'shell'}>
              {mobileOpen ? (
                <div className="sidenav-scrim" aria-hidden="true" onClick={() => setMobileOpen(false)} />
              ) : null}
              <nav
                id="sidenav"
                className={mobileOpen ? 'sidenav open' : 'sidenav'}
                aria-label="主导航"
                onClick={(e) => {
                  if ((e.target as HTMLElement).closest('a')) setMobileOpen(false);
                }}
              >
                <div className="nav-body">
                  {navGroups.map((g, gi) => {
                    const gid = `nav-${g.items[0].key}`;
                    return (
                      <div key={gi} className="nav-group">
                        {g.group ? (
                          <div className="nav-group-title" id={gid}>
                            {g.group}
                          </div>
                        ) : null}
                        <ul className="nav-list" aria-labelledby={g.group ? gid : undefined}>
                          {g.items.map((item) => {
                            const kids = item.children || [];
                            const routeOn = navTarget.key === item.key;
                            const subOpen = Boolean(expandedSubs[item.key]);
                            const anyChildOn =
                              routeOn && kids.some((c) => (c.tab || '') === navTarget.tab);
                            const showBadge = Boolean(item.badge && item.key === badgeTarget && pendingBadge > 0);
                            const subId = `nav-sub-${item.key}`;
                            return (
                              <li
                                key={item.key}
                                className={routeOn ? 'nav-item is-active' : 'nav-item'}
                                data-key={item.key}
                              >
                                <div className={kids.length ? 'nav-row has-children' : 'nav-row'}>
                                  <a
                                    className={routeOn ? 'nav-link is-active' : 'nav-link'}
                                    href={navHref(item.key)}
                                    data-route={item.key}
                                    data-role="parent"
                                    aria-current={routeOn && !anyChildOn ? 'page' : undefined}
                                  >
                                    <Icon name={item.key} />
                                    <span className="nav-text">{item.text}</span>
                                    {item.badge ? (
                                      <span className="nav-badge" data-badge-for={item.key} hidden={!showBadge}>
                                        {showBadge ? String(pendingBadge) : ''}
                                      </span>
                                    ) : null}
                                  </a>
                                  {kids.length ? (
                                    <button
                                      type="button"
                                      className="nav-caret"
                                      aria-expanded={subOpen}
                                      aria-controls={subId}
                                      aria-label={`展开或收起${item.text}`}
                                      onClick={() =>
                                        setExpandedSubs((prev) => ({ ...prev, [item.key]: !prev[item.key] }))
                                      }
                                    >
                                      <Icon name="chevron-right" size={16} />
                                    </button>
                                  ) : null}
                                </div>
                                {kids.length ? (
                                  <ul className="nav-sub" id={subId} hidden={!subOpen}>
                                    {kids.map((c, ci) => {
                                      const on = routeOn && (c.tab || '') === navTarget.tab;
                                      return (
                                        <li key={ci}>
                                          <a
                                            className="nav-link nav-sub-link"
                                            href={navHref(item.key, c.tab)}
                                            data-route={item.key}
                                            data-tab={c.tab || ''}
                                            aria-current={on ? 'page' : undefined}
                                          >
                                            <span className="nav-text">{c.text}</span>
                                          </a>
                                        </li>
                                      );
                                    })}
                                  </ul>
                                ) : null}
                              </li>
                            );
                          })}
                        </ul>
                      </div>
                    );
                  })}
                </div>
              </nav>

              <main id="main" className="main" tabIndex={-1}>
                <div id="content" className="content">
                  {authStatus === 'not-admin' ? (
                    <NotAdminPage />
                  ) : (
                    <Suspense fallback={<div className="page"><LoadingBlock /></div>}>
                      <PageComponent key={`${effectiveRoute}:${tenant}:${navSeq}`} />
                    </Suspense>
                  )}
                </div>
              </main>
            </div>
          </>
        )}
      </div>
      <LayerHost />
      <ToastHost />
    </>
  );
};

export default App;
