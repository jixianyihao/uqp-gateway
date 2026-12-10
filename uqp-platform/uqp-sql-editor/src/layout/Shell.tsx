import React, { useCallback, useEffect, useRef, useState } from 'react';
import { Avatar, Button, Dropdown, IconButton, Kbd, Menu, MenuItem, MenuSection, MenuSeparator, toast } from '../components';
import { Icon, type IconName } from '../icons/Icon';
import { useAppStore } from '../store/appStore';
import { CURRENT_USER } from '../store/seed';
import type { RouteId } from '../store/types';
import { NAV_GROUPS } from './nav';

const cx = (...parts: Array<string | false | null | undefined>) => parts.filter(Boolean).join(' ');

/** 自有标识：堆叠的查询层。不使用 Databricks 商标。 */
export const Logo: React.FC<{ size?: number }> = ({ size = 20 }) => (
  <svg width={size} height={size} viewBox="0 0 24 24" aria-hidden="true" style={{ flex: 'none' }}>
    <rect width="24" height="24" rx="5" fill="#2272b4" />
    <path d="M12 4.8 18.4 8.4 12 12 5.6 8.4z" fill="#ffffff" />
    <path d="M5.6 12.2 12 15.8l6.4-3.6" stroke="#ffffff" strokeWidth="1.7" fill="none" strokeLinecap="round" strokeLinejoin="round" />
    <path d="M5.6 15.9 12 19.5l6.4-3.6" stroke="#ffffff" strokeOpacity="0.7" strokeWidth="1.7" fill="none" strokeLinecap="round" strokeLinejoin="round" />
  </svg>
);

interface AppEntry {
  id: RouteId;
  label: string;
  icon: IconName;
}

const APPS: AppEntry[] = [
  { id: 'sql-editor', label: 'SQL Editor', icon: 'terminal' },
  { id: 'dashboards', label: 'Dashboards', icon: 'dashboard' },
  { id: 'genie-agents', label: 'Genie', icon: 'genie' },
  { id: 'workspace', label: 'Notebooks', icon: 'notebook' },
  { id: 'catalog', label: 'Catalog', icon: 'catalog' },
  { id: 'compute', label: 'Compute', icon: 'cpu' },
  { id: 'jobs', label: 'Jobs & Pipelines', icon: 'workflow' },
  { id: 'marketplace', label: 'Marketplace', icon: 'store' },
  { id: 'playground', label: 'Playground', icon: 'playground' },
];

/**
 * 顶栏的导航开关图标：外框 + 一根竖条。固定（展开）时竖条拉满高度并右移 1px，
 * 折叠时缩短，用来表达「侧栏是否占位」。
 */
const SideNavToggleIcon: React.FC<{ pinned: boolean }> = ({ pinned }) => (
  <svg width={16} height={16} viewBox="0 0 16 16" fill="none" aria-hidden="true" focusable="false" className="db-icon">
    <rect x="0.5" y="2.5" width="15" height="11" rx="1.5" stroke="currentColor" />
    <rect
      x="2.5"
      y="4.5"
      width="1"
      height="7"
      rx="0.5"
      fill="currentColor"
      style={{
        transform: pinned ? 'translateX(1px) scaleY(1.7142857142857142)' : 'translateX(0) scaleY(1)',
        transformOrigin: '3px 8px',
        transition: 'transform 80ms ease-out',
      }}
    />
  </svg>
);

export const TopNav: React.FC = () => {
  const route = useAppStore((s) => s.route);
  const navigate = useAppStore((s) => s.navigate);
  const collapsed = useAppStore((s) => s.sidebarCollapsed);
  const setGlobalSearchOpen = useAppStore((s) => s.setGlobalSearchOpen);
  const setRightPanel = useAppStore((s) => s.setRightPanel);
  const setModal = useAppStore((s) => s.setModal);

  return (
    <header className="db-topnav">
      <div className="db-topnav__left">
        <button
          type="button"
          className="db-topnav__sidenav-toggle"
          aria-label="Toggle navigation"
          title="Toggle navigation"
          aria-expanded={!collapsed}
          data-testid="side-nav-menu"
          onClick={() => window.dispatchEvent(new Event('toggleSideNav'))}
          onMouseEnter={() => window.dispatchEvent(new Event('enterSideNavMenu'))}
          onMouseLeave={() => window.dispatchEvent(new Event('leaveSideNavMenu'))}
        >
          <SideNavToggleIcon pinned={!collapsed} />
        </button>
        <button type="button" className="db-topnav__logo" onClick={() => navigate('sql-editor')}>
          <Logo />
          <span>UQP</span>
        </button>
      </div>

      <button type="button" className="db-topnav__search" onClick={() => setGlobalSearchOpen(true)} aria-label="Search">
        <Icon name="search" />
        <span className="db-topnav__search-text">Search</span>
        <Kbd>Ctrl+P</Kbd>
      </button>

      <div className="db-topnav__spacer" />

      <Dropdown
        align="end"
        trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
          <button type="button" className="db-topnav__trial" aria-expanded={expanded} aria-haspopup={haspopup}>
            <Icon name="sparkles" size={14} />
            Manage trial
          </button>
        )}
      >
        <Menu style={{ minWidth: 300 }}>
          <div className="db-workspace-menu">
            <div className="db-workspace-menu__current">
              <Logo size={28} />
              <div>
                <div className="db-workspace-menu__name">UQP Workspace</div>
                <div className="db-workspace-menu__meta">14 days left in your trial</div>
              </div>
            </div>
          </div>
          <MenuSection>Trial</MenuSection>
          <MenuItem
            icon="bolt"
            label="Upgrade to Standard"
            description="Remove the trial banner and raise the warehouse limits."
            onSelect={() => toast.info('Upgrade', 'Billing is not part of this front-end mock.')}
          />
          <MenuItem
            icon="users"
            label="Invite teammates"
            onSelect={() => toast.info('Invite', 'Workspace membership is mocked.')}
          />
          <MenuSeparator />
          <MenuItem icon="info" label="Trial details" onSelect={() => setModal({ type: 'feedback' })} />
        </Menu>
      </Dropdown>

      <Dropdown
        align="end"
        trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
          <Button variant="ghost" icon="globe" aria-expanded={expanded} aria-haspopup={haspopup}>
            {CURRENT_USER.workspace}
          </Button>
        )}
      >
        <Menu style={{ minWidth: 300 }}>
          <div className="db-workspace-menu__current">
            <Logo size={28} />
            <div>
              <div className="db-workspace-menu__name">{CURRENT_USER.workspace}</div>
              <div className="db-workspace-menu__meta">
                {CURRENT_USER.cloud} · {CURRENT_USER.region}
              </div>
            </div>
          </div>
          <MenuSection>Workspaces</MenuSection>
          <MenuItem icon="check" label={CURRENT_USER.workspace} selected onSelect={() => undefined} />
          <MenuItem
            icon="plus"
            label="Create workspace"
            onSelect={() => toast.info('Create workspace', 'Only one workspace exists in this mock.')}
          />
          <MenuSeparator />
          <MenuItem icon="settings" label="Workspace settings" onSelect={() => navigate('compute')} />
        </Menu>
      </Dropdown>

      <Button
        variant="ghost"
        icon="sparkles"
        onClick={() => {
          navigate('sql-editor');
          setRightPanel('genie');
        }}
      >
        <span className="db-editor-toolbar__label">Genie Code</span>
      </Button>

      <Dropdown
        align="end"
        trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
          <IconButton icon="apps" label="Apps" aria-expanded={expanded} aria-haspopup={haspopup} />
        )}
      >
        <div className="db-apps-grid">
          {APPS.map((app) => (
            <button
              key={app.id}
              type="button"
              className={cx('db-apps-grid__item', route === app.id && 'db-apps-grid__item--selected')}
              onClick={() => navigate(app.id)}
            >
              <Icon name={app.icon} size={20} />
              {app.label}
            </button>
          ))}
        </div>
      </Dropdown>

      <Dropdown
        align="end"
        trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
          <button type="button" aria-label="Account" aria-expanded={expanded} aria-haspopup={haspopup} style={{ display: 'inline-flex', borderRadius: '50%' }}>
            <Avatar name={CURRENT_USER.email} />
          </button>
        )}
      >
        <Menu className="db-user-menu">
          <div className="db-user-menu__header">
            <div className="db-workspace-menu__name">{CURRENT_USER.email}</div>
            <div className="db-workspace-menu__meta">
              {CURRENT_USER.workspace} · {CURRENT_USER.cloud}
            </div>
          </div>
          <MenuItem icon="user" label="Profile" onSelect={() => toast.info('Profile', 'Account settings are mocked.')} />
          <MenuItem icon="settings" label="Settings" onSelect={() => navigate('compute')} />
          <MenuItem icon="keyboard" label="Keyboard shortcuts" onSelect={() => setModal({ type: 'keyboard-shortcuts' })} />
          <MenuItem icon="feedback" label="Send feedback" onSelect={() => setModal({ type: 'feedback' })} />
          <MenuSeparator />
          <MenuItem
            icon="external-link"
            label="Sign out"
            onSelect={() => toast.info('Sign out', 'There is no session to end in this mock.')}
          />
        </Menu>
      </Dropdown>
    </header>
  );
};

type SideNavState = 'expanded' | 'collapsed' | 'flyout' | 'flyoutClosing';

/* 折叠态浮层的三个常量：左缘触发区宽度、悬停防抖、收起动画时长。 */
const EDGE_THRESHOLD = 8;
const EDGE_DELAY = 150;
const CLOSE_DELAY = 350;

export const SideNav: React.FC = () => {
  const route = useAppStore((s) => s.route);
  const navigate = useAppStore((s) => s.navigate);
  const collapsed = useAppStore((s) => s.sidebarCollapsed);
  const groupCollapsed = useAppStore((s) => s.navGroupCollapsed);
  const toggleNavGroup = useAppStore((s) => s.toggleNavGroup);
  const newTab = useAppStore((s) => s.newTab);

  /** 折叠态下是否以浮层展开。 */
  const [flyout, setFlyout] = useState(false);
  /** 浮层正在收起（350ms 动画中）。 */
  const [closing, setClosing] = useState(false);
  const [newOpen, setNewOpen] = useState(false);
  const navRef = useRef<HTMLElement | null>(null);
  const edgeTimer = useRef<number | null>(null);
  const closeTimer = useRef<number | null>(null);
  const newOpenRef = useRef(false);
  newOpenRef.current = newOpen;
  const flyoutRef = useRef(false);
  flyoutRef.current = flyout;

  const clearEdgeTimer = useCallback(() => {
    if (edgeTimer.current !== null) window.clearTimeout(edgeTimer.current);
    edgeTimer.current = null;
  }, []);
  const clearCloseTimer = useCallback(() => {
    if (closeTimer.current !== null) window.clearTimeout(closeTimer.current);
    closeTimer.current = null;
  }, []);

  /** 以浮层展开（鼠标贴近左缘、悬停顶栏开关或打开导航菜单时）。 */
  const openFlyout = useCallback(() => {
    clearEdgeTimer();
    clearCloseTimer();
    setClosing(false);
    setFlyout(true);
  }, [clearEdgeTimer, clearCloseTimer]);

  /** 收起浮层：外框宽度收拢 350ms 后回到完全折叠。浮层没展开时什么都不做。 */
  const startClosing = useCallback(() => {
    if (!flyoutRef.current) return;
    clearEdgeTimer();
    clearCloseTimer();
    setFlyout(false);
    setClosing(true);
    closeTimer.current = window.setTimeout(() => {
      closeTimer.current = null;
      setClosing(false);
    }, CLOSE_DELAY);
  }, [clearEdgeTimer, clearCloseTimer]);

  const scheduleClose = useCallback(
    (delay: number) => {
      // 浮层尚未展开时不能打断左缘悬停的待触发定时器。
      if (!flyoutRef.current) return;
      clearEdgeTimer();
      clearCloseTimer();
      if (delay <= 0) {
        startClosing();
        return;
      }
      closeTimer.current = window.setTimeout(() => {
        closeTimer.current = null;
        startClosing();
      }, delay);
    },
    [clearEdgeTimer, clearCloseTimer, startClosing],
  );

  // 固定（展开）时不需要浮层状态。
  useEffect(() => {
    if (!collapsed) {
      clearEdgeTimer();
      clearCloseTimer();
      setFlyout(false);
      setClosing(false);
    }
  }, [collapsed, clearEdgeTimer, clearCloseTimer]);

  // 固定状态变化时通知外部。
  const pinnedRef = useRef(!collapsed);
  useEffect(() => {
    if (pinnedRef.current === !collapsed) return;
    pinnedRef.current = !collapsed;
    window.dispatchEvent(new Event('sideNavPinnedStateChanged'));
  }, [collapsed]);

  // 窗口事件：开关、进入、离开、打开导航菜单。
  useEffect(() => {
    const onToggle = () => useAppStore.getState().toggleSidebar();
    const onEnter = () => {
      if (useAppStore.getState().sidebarCollapsed) openFlyout();
    };
    const onLeave = () => {
      if (!useAppStore.getState().sidebarCollapsed || newOpenRef.current) return;
      scheduleClose(EDGE_DELAY);
    };
    const onOpenMenu = () => {
      setNewOpen(true);
      if (useAppStore.getState().sidebarCollapsed) openFlyout();
    };
    window.addEventListener('toggleSideNav', onToggle);
    window.addEventListener('enterSideNavMenu', onEnter);
    window.addEventListener('leaveSideNavMenu', onLeave);
    window.addEventListener('openNavMenu', onOpenMenu);
    return () => {
      window.removeEventListener('toggleSideNav', onToggle);
      window.removeEventListener('enterSideNavMenu', onEnter);
      window.removeEventListener('leaveSideNavMenu', onLeave);
      window.removeEventListener('openNavMenu', onOpenMenu);
    };
  }, [openFlyout, scheduleClose]);

  // 折叠态下鼠标停在窗口左缘 8px 内 150ms 展开浮层。
  useEffect(() => {
    if (!collapsed) return;
    const onMove = (event: MouseEvent) => {
      if (event.clientX > EDGE_THRESHOLD) {
        clearEdgeTimer();
        return;
      }
      if (flyoutRef.current || edgeTimer.current !== null) return;
      edgeTimer.current = window.setTimeout(() => {
        edgeTimer.current = null;
        openFlyout();
      }, EDGE_DELAY);
    };
    window.addEventListener('mousemove', onMove);
    return () => {
      window.removeEventListener('mousemove', onMove);
      clearEdgeTimer();
    };
  }, [collapsed, openFlyout, clearEdgeTimer]);

  useEffect(
    () => () => {
      clearEdgeTimer();
      clearCloseTimer();
    },
    [clearEdgeTimer, clearCloseTimer],
  );

  const state: SideNavState = !collapsed ? 'expanded' : closing ? 'flyoutClosing' : flyout ? 'flyout' : 'collapsed';
  const overlay = collapsed && (flyout || closing);
  const hidden = collapsed && !flyout;

  const newMenu = (
    <Menu style={{ minWidth: 220 }}>
      <MenuItem icon="terminal" label="Query" shortcut="Ctrl+Alt+N" onSelect={() => newTab()} />
      <MenuItem icon="notebook" label="Notebook" onSelect={() => navigate('workspace')} />
      <MenuItem icon="dashboard" label="Dashboard" onSelect={() => navigate('dashboards')} />
      <MenuItem icon="genie" label="Genie space" onSelect={() => navigate('genie-agents')} />
      <MenuSeparator />
      <MenuItem icon="workflow" label="Job" onSelect={() => navigate('jobs')} />
      <MenuItem icon="data-ingestion" label="Ingestion pipeline" onSelect={() => navigate('data-ingestion')} />
      <MenuItem icon="folder-plus" label="Folder" onSelect={() => navigate('workspace')} />
    </Menu>
  );

  return (
    <div className={cx('db-sidenav-frame', overlay && 'db-sidenav-frame--overlay')} data-state={state}>
      <nav
        ref={navRef}
        className={cx('db-sidenav', hidden && 'db-sidenav--hidden')}
        aria-label="Side Navigation"
        data-testid="UnifiedSideNav"
        data-mode={collapsed ? 'collapsed' : 'expanded'}
        data-expanded={collapsed ? 'false' : 'true'}
        data-overlay={overlay ? 'true' : 'false'}
        onMouseEnter={() => {
          if (collapsed) openFlyout();
        }}
        onMouseLeave={() => {
          if (collapsed && flyout && !newOpen) startClosing();
        }}
      >
        <div className="db-sidenav__content">
          <div className="db-sidenav__list">
            {NAV_GROUPS.map((group) => {
              const label = group.label;
              const closed = label ? Boolean(groupCollapsed[label]) : false;
              return (
                <React.Fragment key={label ?? 'root'}>
                  {label ? (
                    <button
                      type="button"
                      className="db-sidenav__group"
                      aria-expanded={!closed}
                      data-state={closed ? 'closed' : 'open'}
                      onClick={() => toggleNavGroup(label)}
                    >
                      <span className="db-sidenav__group-label" title={label}>
                        {label}
                      </span>
                      <Icon name="nav-group-chevron" className="db-sidenav__group-chevron" />
                    </button>
                  ) : null}
                  {closed
                    ? null
                    : group.items.map((item) => {
                        if (item.id === 'new') {
                          return (
                            <Dropdown
                              key={item.id}
                              menuClassName="db-new-menu"
                              open={newOpen}
                              onOpenChange={(open) => {
                                if (open) {
                                  window.dispatchEvent(new Event('openNavMenu'));
                                  return;
                                }
                                setNewOpen(false);
                                if (collapsed && flyout && !navRef.current?.matches(':hover')) startClosing();
                              }}
                              trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
                                <button
                                  type="button"
                                  className="db-sidenav__item db-sidenav__item--new"
                                  data-testid="NewDropdown"
                                  aria-expanded={expanded}
                                  aria-haspopup={haspopup}
                                >
                                  <Icon name={item.icon} />
                                  <span className="db-sidenav__label" title={item.label}>
                                    {item.label}
                                  </span>
                                </button>
                              )}
                            >
                              {newMenu}
                            </Dropdown>
                          );
                        }
                        const selected = route === item.id;
                        return (
                          <a
                            key={item.id}
                            href={`#/${item.id}`}
                            aria-current={selected ? 'true' : 'false'}
                            className="db-sidenav__item"
                            onClick={(event) => {
                              event.preventDefault();
                              navigate(item.id);
                            }}
                          >
                            <Icon name={item.icon} />
                            <span className="db-sidenav__label" title={item.label}>
                              {item.label}
                            </span>
                          </a>
                        );
                      })}
                </React.Fragment>
              );
            })}
          </div>
        </div>
      </nav>
    </div>
  );
};
