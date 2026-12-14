import { LoginPanel } from '@uqp/ui';
import { useEffect, useState } from 'react';
import { ApiError, loadAuthConfig, loadSession, loginErrorText, type AuthConfig } from '../api/client';
import { oidcLoginUrl } from '../lib/url';
import { useAppStore } from '../store/appStore';

function loginWithSso() {
  window.location.assign(oidcLoginUrl(window.location.hash));
}

async function loginWithToken(token: string) {
  try {
    const session = await loadSession(token);
    useAppStore.getState().setSession(session);
  } catch (err) {
    if (err instanceof ApiError && err.code === 'NOT_ADMIN') {
      useAppStore.getState().showNotAdmin();
      return;
    }
    throw new Error(loginErrorText(err), { cause: err });
  }
}

export function LoginPage() {
  const message = useAppStore((s) => s.loginMessage);
  const [config, setConfig] = useState<AuthConfig | null>(null);
  const [failed, setFailed] = useState(false);

  useEffect(() => {
    let alive = true;
    void loadAuthConfig().then(
      (options) => {
        if (alive) setConfig(options);
      },
      () => {
        if (alive) setFailed(true);
      },
    );
    return () => {
      alive = false;
    };
  }, []);

  return (
    <LoginPanel
      title="UQP 管理控制台"
      subtitle="管理租户、资源配额与平台变更"
      message={failed ? '暂时无法获取控制台登录方式，请重试。' : message}
      loading={!failed && !config}
      onSsoLogin={config?.oidcEnabled ? loginWithSso : undefined}
      onTokenLogin={config?.allowTokenLogin ? loginWithToken : undefined}
      onRetry={failed ? () => window.location.reload() : undefined}
    />
  );
}
