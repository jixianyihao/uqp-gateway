import { LoginPanel } from '@uqp/ui';
import { useEffect, useState } from 'react';
import { queryReturnPath } from '../lib/router';
import { useAppStore } from '../store/appStore';

interface AuthConfig {
  oidcEnabled: boolean;
  allowTokenLogin: boolean;
}

function loginWithOidc() {
  const next = queryReturnPath(window.location.hash);
  window.location.href = `/ws/api/v1/auth/oidc/login?next=${encodeURIComponent(next)}`;
}

export function LoginPage() {
  const loginMessage = useAppStore((s) => s.loginMessage);
  const loginWithToken = useAppStore((s) => s.loginWithToken);
  const [authCfg, setAuthCfg] = useState<AuthConfig | null>(null);
  const [error, setError] = useState('');
  const [attempt, setAttempt] = useState(0);

  useEffect(() => {
    const controller = new AbortController();
    void fetch('/ws/api/v1/auth/config', {
      credentials: 'same-origin',
      cache: 'no-store',
      signal: controller.signal,
    })
      .then(async (response) => {
        if (!response.ok) throw new Error();
        const config: AuthConfig = await response.json();
        if (typeof config.oidcEnabled !== 'boolean' || typeof config.allowTokenLogin !== 'boolean') throw new Error();
        if (controller.signal.aborted) return;
        if (!config.oidcEnabled && !config.allowTokenLogin) {
          setError('工作台尚未启用登录方式，请联系管理员。');
          return;
        }
        setAuthCfg(config);
      })
      .catch(() => {
        if (!controller.signal.aborted) setError('无法加载工作台登录配置，请重试。');
      });
    return () => controller.abort();
  }, [attempt]);

  const retry = () => {
    setError('');
    setAttempt((n) => n + 1);
  };

  return (
    <LoginPanel
      title="UQP 湖仓工作台"
      subtitle="自助分析、复用查询、开发作业和跟踪运行"
      message={error || loginMessage}
      loading={!authCfg && !error}
      onRetry={error ? retry : undefined}
      onSsoLogin={authCfg?.oidcEnabled ? loginWithOidc : undefined}
      onTokenLogin={authCfg?.allowTokenLogin ? loginWithToken : undefined}
    />
  );
}
