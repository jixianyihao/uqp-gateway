import React, { useEffect, useState } from 'react';
import { Button, Input } from '../components';
import { isConsolePlane } from '../lib/plane';
import { queryReturnPath } from '../lib/router';
import { useAppStore } from '../store/appStore';

interface AuthConfigResp {
  oidcEnabled?: boolean;
  allowTokenLogin?: boolean;
  oidcLoginUrl?: string;
}

/** 企业统一 SSO 登录页：支持标准 OIDC (PKCE) 与企业 SSO Token，自动适配管理控制面与湖仓工作台面。 */
export const LoginPage: React.FC = () => {
  const loginMessage = useAppStore((s) => s.loginMessage);
  const loginWithToken = useAppStore((s) => s.loginWithToken);
  const consolePlane = isConsolePlane();

  const [token, setToken] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [authCfg, setAuthCfg] = useState<AuthConfigResp>({ oidcEnabled: false, allowTokenLogin: true });

  useEffect(() => {
    let alive = true;
    const configUrl = consolePlane ? '/api/v1/auth/config' : '/ws/api/v1/auth/config';
    const defaultLoginUrl = consolePlane ? '/api/v1/auth/oidc/login' : '/ws/api/v1/auth/oidc/login';
    void fetch(configUrl, { credentials: 'same-origin', cache: 'no-store' })
      .then((r) => (r.ok ? r.json() : null))
      .then((data: AuthConfigResp | null) => {
        if (alive && data) {
          setAuthCfg({
            oidcEnabled: Boolean(data.oidcEnabled),
            allowTokenLogin: data.allowTokenLogin !== false,
            oidcLoginUrl: data.oidcLoginUrl || defaultLoginUrl,
          });
        }
      })
      .catch(() => {});
    return () => {
      alive = false;
    };
  }, [consolePlane]);

  const submit = async (e: React.FormEvent) => {
    e.preventDefault();
    const trimmed = token.trim();
    if (!trimmed) {
      setError('请粘贴企业 SSO Token 后再登录。');
      return;
    }
    setBusy(true);
    setError(null);
    try {
      await loginWithToken(trimmed);
    } catch (err: unknown) {
      setError(err instanceof Error ? err.message : '登录失败，请检查 Token 后重试。');
    } finally {
      setBusy(false);
    }
  };

  return (
    <div
      style={{
        minHeight: '100vh',
        display: 'flex',
        alignItems: 'center',
        justifyContent: 'center',
        background: 'var(--db-bg-canvas)',
        padding: 24,
      }}
    >
      <div
        style={{
          width: '100%',
          maxWidth: 440,
          background: 'var(--db-bg-surface)',
          border: '1px solid var(--db-border)',
          borderRadius: 10,
          padding: '28px 28px 24px',
          boxShadow: '0 8px 30px rgba(15, 23, 42, 0.08)',
        }}
      >
        <div className="row gap-2" style={{ marginBottom: 16 }}>
          <span
            style={{
              display: 'inline-flex',
              alignItems: 'center',
              justifyContent: 'center',
              width: 34,
              height: 34,
              borderRadius: 8,
              background: '#1a73e8',
              color: '#fff',
              fontWeight: 700,
              fontSize: 13,
            }}
          >
            UQP
          </span>
          <div>
            <h1 style={{ fontSize: 18, margin: 0, fontWeight: 600 }}>
              {consolePlane ? 'UQP 管理控制台' : 'UQP 统一湖仓工作台'}
            </h1>
            <div className="muted" style={{ fontSize: 12 }}>
              {consolePlane
                ? '管理租户与数据源，分配计算配额，查看用量和审批'
                : '自助分析、复用查询、开发作业和跟踪运行'}
            </div>
          </div>
        </div>

        {loginMessage ? (
          <div
            style={{
              padding: '8px 12px',
              marginBottom: 12,
              borderRadius: 6,
              background: '#fef7e0',
              color: '#8c4700',
              fontSize: 12.5,
            }}
          >
            {loginMessage}
          </div>
        ) : null}

        {error ? (
          <div
            role="alert"
            style={{
              padding: '8px 12px',
              marginBottom: 12,
              borderRadius: 6,
              background: '#fce8e6',
              color: '#a50e0e',
              fontSize: 12.5,
            }}
          >
            {error}
          </div>
        ) : null}

        {authCfg.oidcEnabled ? (
          <div style={{ marginBottom: authCfg.allowTokenLogin ? 16 : 0 }}>
            <Button
              type="button"
              variant="primary"
              style={{ width: '100%' }}
              onClick={() => {
                const next = consolePlane
                  ? `/ui/${window.location.hash || '#/gov-overview'}`
                  : queryReturnPath(window.location.hash);
                const loginBase = authCfg.oidcLoginUrl || (consolePlane ? '/api/v1/auth/oidc/login' : '/ws/api/v1/auth/oidc/login');
                window.location.href = `${loginBase}?next=${encodeURIComponent(next)}`;
              }}
            >
              使用企业 OIDC 单点登录（PKCE）
            </Button>
            {authCfg.allowTokenLogin ? (
              <div
                className="muted"
                style={{
                  textAlign: 'center',
                  fontSize: 12,
                  margin: '14px 0 4px',
                  borderBottom: '1px solid var(--db-border)',
                  lineHeight: '0.1em',
                }}
              >
                <span style={{ background: 'var(--db-bg-surface)', padding: '0 10px' }}>或使用个人 SSO Token</span>
              </div>
            ) : null}
          </div>
        ) : null}

        {authCfg.allowTokenLogin ? (
          <form onSubmit={(e) => void submit(e)}>
            <label
              htmlFor="uqp-sso-token"
              style={{ display: 'block', fontSize: 13, fontWeight: 500, marginBottom: 6 }}
            >
              企业统一登录 Token（SSO Token）
            </label>
            <Input
              id="uqp-sso-token"
              type="password"
              value={token}
              autoFocus={!authCfg.oidcEnabled}
              autoComplete="off"
              placeholder="请粘贴从企业统一登录获取的个人 Token"
              onChange={(e) => setToken(e.target.value)}
            />
            <div className="muted" style={{ fontSize: 12, marginTop: 8, lineHeight: 1.55 }}>
              {consolePlane
                ? '平台管理员与租户管理员可在各自授权范围内管理资源。业务表读写权限由企业权限中心授予。'
                : '登录后可查看当前租户内获授权的分析和作业。运行查询时，系统会检查您对所用表的权限。'}
            </div>
            <div style={{ marginTop: 18, display: 'flex', justifyContent: 'flex-end' }}>
              <Button
                type="submit"
                variant={authCfg.oidcEnabled ? undefined : 'primary'}
                loading={busy}
                style={{ width: '100%' }}
              >
                {consolePlane ? '登录管理控制台' : '使用 Token 登录工作台'}
              </Button>
            </div>
          </form>
        ) : null}
      </div>
    </div>
  );
};
