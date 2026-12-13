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
    if (consolePlane) return;
    let alive = true;
    void fetch('/ws/api/v1/auth/config', { credentials: 'same-origin' })
      .then((r) => (r.ok ? r.json() : null))
      .then((data: AuthConfigResp | null) => {
        if (alive && data) {
          setAuthCfg({
            oidcEnabled: Boolean(data.oidcEnabled),
            allowTokenLogin: data.allowTokenLogin !== false,
            oidcLoginUrl: data.oidcLoginUrl || '/ws/api/v1/auth/oidc/login',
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
                ? '多租户配额隔离 · 路由与查询护栏 · 平台统一治理'
                : '统一 Trino 联邦分析 · Spark ETL · Airflow 调度 · Jupyter 实例'}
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

        {!consolePlane && authCfg.oidcEnabled ? (
          <div style={{ marginBottom: authCfg.allowTokenLogin ? 16 : 0 }}>
            <Button
              type="button"
              variant="primary"
              style={{ width: '100%' }}
              onClick={() => {
                const next = queryReturnPath(window.location.hash);
                window.location.href = `${authCfg.oidcLoginUrl || '/ws/api/v1/auth/oidc/login'}?next=${encodeURIComponent(next)}`;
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

        {consolePlane || authCfg.allowTokenLogin ? (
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
                ? '仅限平台管理员与租户管理员登录；登录后可管理租户配额、路由分组、数据源凭证与查询安全红线。'
                : '登录成功后系统将按企业 HR 部门路径与租户规则自动解析您的归属租户与数据权限，所有查询与资产均在租户内严格隔离。'}
            </div>
            <div style={{ marginTop: 18, display: 'flex', justifyContent: 'flex-end' }}>
              <Button
                type="submit"
                variant={!consolePlane && authCfg.oidcEnabled ? undefined : 'primary'}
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
