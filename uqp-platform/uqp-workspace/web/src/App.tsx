import React, { Suspense, useEffect } from 'react';
import { Spinner, Toaster } from './components';
import { SideNav, TopNav } from './layout/Shell';
import { hasUnsavedTabChanges } from './lib/drafts';
import { parseRouteHash } from './lib/router';
import { useGlobalHotkeys } from './lib/useGlobalHotkeys';
import { LoginPage } from './pages/LoginPage';
import { useAppStore } from './store/appStore';
import { WorkspaceOverlays, WorkspaceRouteView } from './WorkspaceRouteView';

const RouteLoading: React.FC = () => (
  <div className="db-page">
    <div className="db-page__body" style={{ display: 'flex', alignItems: 'center', justifyContent: 'center', minHeight: 240 }}>
      <Spinner size={24} label="正在加载页面" />
    </div>
  </div>
);

export const App: React.FC = () => {
  const authStatus = useAppStore((s) => s.authStatus);
  const bootstrapFromServer = useAppStore((s) => s.bootstrapFromServer);
  const topNavHidden = useAppStore((s) => s.topNavHidden);
  useGlobalHotkeys();

  // 启动时向服务端校验统一 SSO 会话并加载当前租户上下文与数据资产
  useEffect(() => {
    void bootstrapFromServer();
  }, [bootstrapFromServer]);

  // 同步浏览器前进/后退与深链地址（如 #/sql-editor?id=...、#/dashboards?id=...）
  useEffect(() => {
    if (authStatus !== 'ready') return;
    const applyHash = () => {
      const { route, params } = parseRouteHash();
      const state = useAppStore.getState();
      state.navigate(route, params, { syncUrl: false });
      if (route === 'sql-editor' && params.id) {
        const exists = state.queries.some((q) => q.id === params.id);
        if (exists) state.openQueryInTab(params.id);
      }
    };
    if (window.location.hash) applyHash();
    window.addEventListener('hashchange', applyHash);
    return () => window.removeEventListener('hashchange', applyHash);
  }, [authStatus]);

  // 存在未保存 SQL 草稿修改时，关闭/刷新标签页前给予浏览器二次确认提示
  useEffect(() => {
    const onBeforeUnload = (event: BeforeUnloadEvent) => {
      const st = useAppStore.getState();
      if (st.authStatus === 'ready' && hasUnsavedTabChanges(st.tabs)) {
        event.preventDefault();
        event.returnValue = '';
      }
    };
    window.addEventListener('beforeunload', onBeforeUnload);
    return () => window.removeEventListener('beforeunload', onBeforeUnload);
  }, []);

  if (authStatus === 'booting') {
    return (
      <div className="db-app" style={{ alignItems: 'center', justifyContent: 'center' }}>
        <Spinner size={28} label="正在校验统一登录会话" />
      </div>
    );
  }

  if (authStatus === 'login') {
    return (
      <>
        <LoginPage />
        <Toaster />
      </>
    );
  }

  return (
    <div className="db-app">
      {topNavHidden ? null : <TopNav />}
      <div className="db-body">
        {topNavHidden ? null : <SideNav />}
        <main className="db-main">
          <Suspense fallback={<RouteLoading />}>
            <WorkspaceRouteView />
          </Suspense>
        </main>
      </div>
      <WorkspaceOverlays />
      <Toaster />
    </div>
  );
};

export default App;
