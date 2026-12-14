import { useEffect, useState, type ReactNode } from 'react';
import { logout } from '../api/client';
import { fmtClock } from '../lib/format';
import { navTargetFor, PLATFORM_NAV, TENANT_NAV, TENANT_PAGES, type NavItem } from '../lib/nav';
import { navHref } from '../lib/url';
import { useAppStore } from '../store/appStore';
import { Icon } from './Icon';
import { Btn } from './Primitives';

const COLLAPSE_KEY = 'uqp-console-nav-collapsed';
const NARROW_QUERY = '(max-width: 780px)';

function readCollapsed() {
  try {
    return sessionStorage.getItem(COLLAPSE_KEY) === '1';
  } catch {
    return false;
  }
}

function TenantFilter() {
  const route = useAppStore((s) => s.route);
  const tenants = useAppStore((s) => s.tenants);
  const tenant = useAppStore((s) => s.tenant);
  const setTenant = useAppStore((s) => s.setTenant);
  if (!TENANT_PAGES.has(route) || tenants.length === 0) return null;
  if (tenants.length === 1) return <span className="tenant-one">{tenants[0].name}</span>;

  return (
    <div className="tenant-switch">
      <label htmlFor="tenant-filter" className="tenant-label">
        租户
      </label>
      <select
        id="tenant-filter"
        className="tenant-filter"
        aria-label="筛选治理租户"
        value={tenant}
        onChange={(event) => setTenant(event.target.value)}
      >
        <option value="">全部租户</option>
        {tenants.map((t) => (
          <option key={t.id} value={t.id}>
            {t.name}（{t.id}）
          </option>
        ))}
      </select>
    </div>
  );
}

function NavigationItem({ item, target }: { item: NavItem; target: ReturnType<typeof navTargetFor> }) {
  const pending = useAppStore((s) => s.pendingBadge);
  const active = target.key === item.key;
  const [expanded, setExpanded] = useState(active);
  const subId = `nav-sub-${item.key}`;

  useEffect(() => {
    if (active) setExpanded(true);
  }, [active]);

  return (
    <li className="nav-item">
      <div className="nav-row">
        <a
          href={navHref(item.key)}
          className={active ? 'nav-link is-active' : 'nav-link'}
          aria-current={active && !(item.children && expanded) ? 'page' : undefined}
        >
          <Icon name={item.key} />
          <span className="nav-text">{item.text}</span>
          {item.badge && pending > 0 && <span className="nav-badge">{pending}</span>}
        </a>
        {item.children && (
          <button
            type="button"
            className="nav-caret"
            aria-expanded={expanded}
            aria-controls={subId}
            aria-label={`展开或收起${item.text}`}
            onClick={() => setExpanded(!expanded)}
          >
            <Icon name="chevron-right" size={16} />
          </button>
        )}
      </div>
      {item.children && (
        <ul id={subId} className="nav-sub" hidden={!expanded}>
          {item.children.map((child) => (
            <li key={child.text}>
              <a
                className="nav-link nav-sub-link"
                href={navHref(item.key, child.tab)}
                aria-current={active && (child.tab || '') === target.tab ? 'page' : undefined}
              >
                {child.text}
              </a>
            </li>
          ))}
        </ul>
      )}
    </li>
  );
}

export function ConsoleShell({ children }: { children: ReactNode }) {
  const account = useAppStore((s) => s.account);
  const expiresAt = useAppStore((s) => s.expiresAt);
  const platformAdmin = useAppStore((s) => s.platformAdmin);
  const route = useAppStore((s) => s.route);
  const tab = useAppStore((s) => s.params.get('tab') || '');
  const [collapsed, setCollapsed] = useState(readCollapsed);
  const [narrow, setNarrow] = useState(() => typeof window !== 'undefined' && window.matchMedia(NARROW_QUERY).matches);
  const [mobileOpen, setMobileOpen] = useState(false);
  const groups = platformAdmin ? PLATFORM_NAV : TENANT_NAV;
  const target = navTargetFor(route, tab, platformAdmin);
  const menuOpen = narrow ? mobileOpen : !collapsed;

  useEffect(() => {
    const mq = window.matchMedia(NARROW_QUERY);
    const onChange = () => {
      setNarrow(mq.matches);
      setMobileOpen(false);
    };
    mq.addEventListener('change', onChange);
    return () => mq.removeEventListener('change', onChange);
  }, []);

  useEffect(() => {
    if (!mobileOpen) return;
    const onKey = (event: KeyboardEvent) => {
      if (event.key === 'Escape') setMobileOpen(false);
    };
    document.addEventListener('keydown', onKey);
    return () => document.removeEventListener('keydown', onKey);
  }, [mobileOpen]);

  function toggleMenu() {
    if (narrow) {
      setMobileOpen(!mobileOpen);
      return;
    }
    setCollapsed(!collapsed);
    try {
      sessionStorage.setItem(COLLAPSE_KEY, collapsed ? '' : '1');
    } catch {
      // 禁用存储时仍可折叠菜单。
    }
  }

  return (
    <>
      <header className="topbar">
        <button type="button" className="skip-link" onClick={() => document.getElementById('main')?.focus()}>
          跳到正文
        </button>
        <button
          type="button"
          className="btn btn-ghost btn-icon menu-toggle"
          aria-label="展开或收起菜单"
          aria-controls="sidenav"
          aria-expanded={menuOpen}
          onClick={toggleMenu}
        >
          <Icon name="menu" />
        </button>
        <a className="brand" href={navHref('overview')} onClick={() => setMobileOpen(false)}>
          <span className="brand-mark">UQP</span>
          <span className="brand-main">管理控制台</span>
        </a>
        <TenantFilter />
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
        {mobileOpen && <div className="sidenav-scrim" aria-hidden="true" onClick={() => setMobileOpen(false)} />}
        <nav
          id="sidenav"
          className={mobileOpen ? 'sidenav open' : 'sidenav'}
          aria-label="主导航"
          inert={!menuOpen}
          onClick={(event) => {
            if ((event.target as HTMLElement).closest('a')) setMobileOpen(false);
          }}
        >
          <div className="nav-body">
            {groups.map((group) => (
              <div key={group.group || 'overview'} className="nav-group">
                {group.group && <div className="nav-group-title">{group.group}</div>}
                <ul className="nav-list" aria-label={group.group}>
                  {group.items.map((item) => (
                    <NavigationItem key={item.key} item={item} target={target} />
                  ))}
                </ul>
              </div>
            ))}
          </div>
        </nav>
        <main id="main" className="main" tabIndex={-1} inert={mobileOpen}>
          <div className="content">{children}</div>
        </main>
      </div>
    </>
  );
}
