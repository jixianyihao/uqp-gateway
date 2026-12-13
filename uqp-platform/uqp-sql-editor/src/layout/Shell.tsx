import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { getWorkspaceBackend } from '../api/backend';
import { Avatar, Button, Dropdown, Kbd, Menu, MenuItem, MenuSection, MenuSeparator, Tag, toast } from '../components';
import { Icon } from '../icons/Icon';
import { buildRouteHash } from '../lib/router';
import { useAppStore } from '../store/appStore';
import type { UserRole } from '../store/types';
import { getNavGroups } from './nav';

const cx = (...parts: Array<string | false | null | undefined>) => parts.filter(Boolean).join(' ');

const ROLE_LABEL: Record<UserRole, string> = {
  member: '数据分析师',
  tenant_admin: '租户管理员',
  platform_admin: '平台管理员',
};

/** Workspace 和 Console 共用的 UQP 标识。 */
export const Logo: React.FC<{ size?: number }> = ({ size = 20 }) => (
  <svg width={size} height={size} viewBox="0 0 24 24" aria-hidden="true" style={{ flex: 'none' }}>
    <rect width="24" height="24" rx="5" fill="#2272b4" />
    <path d="M12 4.8 18.4 8.4 12 12 5.6 8.4z" fill="#ffffff" />
    <path
      d="M5.6 12.2 12 15.8l6.4-3.6"
      stroke="#ffffff"
      strokeWidth="1.7"
      fill="none"
      strokeLinecap="round"
      strokeLinejoin="round"
    />
    <path
      d="M5.6 15.9 12 19.5l6.4-3.6"
      stroke="#ffffff"
      strokeOpacity="0.7"
      strokeWidth="1.7"
      fill="none"
      strokeLinecap="round"
      strokeLinejoin="round"
    />
  </svg>
);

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
  const navigate = useAppStore((s) => s.navigate);
  const collapsed = useAppStore((s) => s.sidebarCollapsed);
  const setGlobalSearchOpen = useAppStore((s) => s.setGlobalSearchOpen);
  const setRightPanel = useAppStore((s) => s.setRightPanel);
  const setModal = useAppStore((s) => s.setModal);
  const userAccount = useAppStore((s) => s.userAccount);
  const userDisplayName = useAppStore((s) => s.userDisplayName);
  const logoutSession = useAppStore((s) => s.logoutSession);
  const tenantId = useAppStore((s) => s.tenantId);
  const tenants = useAppStore((s) => s.tenants);
  const setTenantId = useAppStore((s) => s.setTenantId);
  const userRole = useAppStore((s) => s.userRole);
  const setUserRole = useAppStore((s) => s.setUserRole);
  const capabilities = useAppStore((s) => s.capabilities);
  const consolePublicUrl = useAppStore((s) => s.consolePublicUrl);
  const workspaceEnabled = capabilities.workspace ?? true;
  const isMock = getWorkspaceBackend().mode === 'mock';

  const currentTenant = useMemo(
    () => tenants.find((item) => item.id === tenantId) ?? tenants[0],
    [tenants, tenantId],
  );

  return (
    <header className="db-topnav">
      <div className="db-topnav__left">
        <button
          type="button"
          className="db-topnav__sidenav-toggle"
          aria-label="展开或折叠侧边栏"
          title="展开或折叠侧边栏"
          aria-expanded={!collapsed}
          onClick={() => window.dispatchEvent(new Event('toggleSideNav'))}
          onMouseEnter={() => window.dispatchEvent(new Event('enterSideNavMenu'))}
          onMouseLeave={() => window.dispatchEvent(new Event('leaveSideNavMenu'))}
        >
          <SideNavToggleIcon pinned={!collapsed} />
        </button>
        <button
          type="button"
          className="db-topnav__logo"
          onClick={() => navigate(workspaceEnabled ? 'sql-editor' : 'gov-overview')}
        >
          <Logo />
          <span>{workspaceEnabled ? 'UQP 湖仓工作台' : 'UQP 管理控制台'}</span>
        </button>
      </div>

      {workspaceEnabled ? (
        <button
          type="button"
          className="db-topnav__search"
          onClick={() => setGlobalSearchOpen(true)}
          aria-label="全局搜索"
        >
          <Icon name="search" />
          <span className="db-topnav__search-text">搜索查询、数据表与文件…</span>
          <Kbd>Ctrl+P</Kbd>
        </button>
      ) : null}

      <div className="db-topnav__spacer" />

      {workspaceEnabled ? (
        <Dropdown
        align="end"
        trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
          <Button variant="ghost" icon="globe" aria-expanded={expanded} aria-haspopup={haspopup}>
            <span>租户：{currentTenant?.name ?? tenantId}</span>
            {currentTenant?.dedicatedGateway ? <Tag tone="accent">独占网关</Tag> : null}
          </Button>
        )}
      >
        <Menu style={{ minWidth: 300 }}>
          <div className="db-workspace-menu__current">
            <Logo size={28} />
            <div>
              <div className="db-workspace-menu__name">
                {currentTenant?.name}（{currentTenant?.id}）
              </div>
              <div className="db-workspace-menu__meta">
                默认资源组：{currentTenant?.defaultResourceGroup} · Trino 配额 {currentTenant?.trinoQuota} / Spark 配额{' '}
                {currentTenant?.sparkQuota}
              </div>
            </div>
          </div>
          {isMock ? (
            <>
              <MenuSection>切换租户上下文（离线预览）</MenuSection>
              {tenants.map((tenant) => (
                <MenuItem
                  key={tenant.id}
                  icon={tenant.id === tenantId ? 'check' : 'globe'}
                  label={`${tenant.name}（${tenant.id}）`}
                  description={
                    tenant.dedicatedGateway
                      ? `独占网关 · Trino ${tenant.trinoQuota} / Spark ${tenant.sparkQuota}`
                      : `共享网关 · Trino ${tenant.trinoQuota} / Spark ${tenant.sparkQuota}`
                  }
                  selected={tenant.id === tenantId}
                  onSelect={() => {
                    setTenantId(tenant.id);
                    toast.info('已切换租户视角', `当前租户：${tenant.name}（${tenant.id}）`);
                  }}
                />
              ))}
            </>
          ) : (
            <div style={{ padding: '8px 12px', fontSize: 12, color: 'var(--db-text-secondary)' }}>
              查询归属租户由企业 HR 部门与租户映射自动裁定，所有工作区查询、历史与共享均在当前租户内严格隔离。
            </div>
          )}
          {userRole === 'platform_admin' && capabilities.governance ? (
            <>
              <MenuSeparator />
              <MenuItem icon="settings" label="管理全平台租户" onSelect={() => navigate('gov-tenants')} />
            </>
          ) : null}
        </Menu>
      </Dropdown>
      ) : null}

      {workspaceEnabled && consolePublicUrl && (userRole === 'platform_admin' || userRole === 'tenant_admin') ? (
        <a
          href={consolePublicUrl}
          target="_blank"
          rel="noopener noreferrer"
          className="db-btn db-btn--ghost"
          style={{ textDecoration: 'none' }}
          title="前往独立部署的 UQP 管理控制台"
        >
          <Icon name="external-link" />
          <span className="db-editor-toolbar__label">管理控制台</span>
        </a>
      ) : null}

      {workspaceEnabled ? (
        <Button
          variant="ghost"
          icon="sparkles"
          onClick={() => {
            navigate('sql-editor');
            setRightPanel('assistant');
          }}
        >
          <span className="db-editor-toolbar__label">SQL 助手</span>
        </Button>
      ) : null}

      <Dropdown
        align="end"
        trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
          <button
            type="button"
            aria-label="当前账号与角色"
            aria-expanded={expanded}
            aria-haspopup={haspopup}
            style={{ display: 'inline-flex', alignItems: 'center', gap: 6, borderRadius: 20, padding: '2px 8px 2px 2px' }}
          >
            <Avatar name={userDisplayName || userAccount} />
            <span style={{ fontSize: 12.5, fontWeight: 500, color: 'var(--db-text-base)' }}>{userAccount}</span>
          </button>
        )}
      >
        <Menu className="db-user-menu" style={{ minWidth: 260 }}>
          <div className="db-user-menu__header">
            <div className="db-workspace-menu__name">
              {userDisplayName || userAccount}（{userAccount}）
            </div>
            <div className="db-workspace-menu__meta">
              {ROLE_LABEL[userRole]} · 租户 {currentTenant?.name ?? tenantId}
            </div>
          </div>
          {isMock ? (
            <>
              <MenuSection>预览角色视角（离线模式）</MenuSection>
              {(['platform_admin', 'tenant_admin', 'member'] as UserRole[]).map((role) => (
                <MenuItem
                  key={role}
                  icon={userRole === role ? 'check' : 'user'}
                  label={ROLE_LABEL[role]}
                  selected={userRole === role}
                  onSelect={() => {
                    setUserRole(role);
                    toast.info('已切换角色视角', `当前视角：${ROLE_LABEL[role]}`);
                  }}
                />
              ))}
              <MenuSeparator />
            </>
          ) : null}
          <MenuItem icon="keyboard" label="快捷键说明" onSelect={() => setModal({ type: 'keyboard-shortcuts' })} />
          <MenuSeparator />
          <MenuItem
            icon="external-link"
            label="退出登录"
            onSelect={() => {
              if (isMock) toast.info('当前为离线演示模式');
              else void logoutSession();
            }}
          />
        </Menu>
      </Dropdown>
    </header>
  );
};

type SideNavState = 'expanded' | 'collapsed' | 'flyout' | 'flyoutClosing';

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
  const userRole = useAppStore((s) => s.userRole);
  const capabilities = useAppStore((s) => s.capabilities);

  const navGroups = useMemo(() => getNavGroups(userRole, capabilities), [userRole, capabilities]);

  const [flyout, setFlyout] = useState(false);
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

  const openFlyout = useCallback(() => {
    clearEdgeTimer();
    clearCloseTimer();
    setClosing(false);
    setFlyout(true);
  }, [clearEdgeTimer, clearCloseTimer]);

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

  useEffect(() => {
    if (!collapsed) {
      clearEdgeTimer();
      clearCloseTimer();
      setFlyout(false);
      setClosing(false);
    }
  }, [collapsed, clearEdgeTimer, clearCloseTimer]);

  const pinnedRef = useRef(!collapsed);
  useEffect(() => {
    if (pinnedRef.current === !collapsed) return;
    pinnedRef.current = !collapsed;
    window.dispatchEvent(new Event('sideNavPinnedStateChanged'));
  }, [collapsed]);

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
      <MenuItem icon="terminal" label="新建 SQL 查询" shortcut="Ctrl+Alt+N" onSelect={() => newTab()} />
      <MenuItem icon="notebook" label="新建交互式笔记本" onSelect={() => navigate('notebooks', { filter: 'create' })} />
      <MenuItem icon="nav-dashboards" label="新建 BI 仪表板" onSelect={() => navigate('dashboards', { filter: 'create' })} />
      <MenuItem icon="nav-alerts" label="新建 SQL 告警" onSelect={() => navigate('alerts', { filter: 'create' })} />
      <MenuItem icon="nav-jobs" label="新建定时作业" onSelect={() => navigate('jobs', { filter: 'create' })} />
      <MenuItem
        icon="nav-visual-data-prep"
        label="新建可视化数据准备"
        onSelect={() => navigate('visual-data-prep', { filter: 'create' })}
      />
      <MenuSeparator />
      <MenuItem
        icon="folder-plus"
        label="新建工作区文件夹"
        onSelect={() => {
          navigate('workspace');
          useAppStore.getState().setModal({ type: 'new-folder', parentId: null });
        }}
      />
    </Menu>
  );

  return (
    <div className={cx('db-sidenav-frame', overlay && 'db-sidenav-frame--overlay')} data-state={state}>
      <nav
        ref={navRef}
        className={cx('db-sidenav', hidden && 'db-sidenav--hidden')}
        aria-label="主导航"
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
            {navGroups.map((group) => {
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
                            href={buildRouteHash(item.id)}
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
