import React, { useEffect, useRef, useState } from 'react';
import { loginErrorText, refreshPendingBadge, request } from '../api/client';
import { Icon } from '../components/Icon';
import { useAppStore, type SessionInfo } from '../store/appStore';

export const LoginPage: React.FC = () => {
  const initialMsg = useAppStore((s) => s.loginMessage);
  const setSession = useAppStore((s) => s.setSession);
  const [token, setToken] = useState('');
  const [error, setError] = useState(initialMsg);
  const [busy, setBusy] = useState(false);
  const inputRef = useRef<HTMLInputElement>(null);

  useEffect(() => {
    document.title = '登录 · 统一查询平台控制台';
    setError(initialMsg);
    inputRef.current?.focus();
  }, [initialMsg]);

  const onSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    const trimmed = token.trim();
    if (!trimmed) {
      setError('请先粘贴登录 Token。');
      inputRef.current?.focus();
      return;
    }
    setBusy(true);
    setError('');
    try {
      const s = await request<SessionInfo>('POST', '/api/v1/session', { token: trimmed }, { auth: false });
      setSession(s);
      void refreshPendingBadge();
    } catch (err) {
      setError(loginErrorText(err));
      setBusy(false);
      inputRef.current?.focus();
      inputRef.current?.select();
    }
  };

  return (
    <main className="login">
      <div className="login-box">
        <div className="login-brand">
          <span className="login-mark" aria-hidden="true">
            <Icon name="layers" size={22} />
          </span>
          <span className="login-brand-text">Unified Query Platform</span>
        </div>
        <h1 className="login-title">统一查询平台控制台</h1>
        <form className="login-form" noValidate onSubmit={(e) => void onSubmit(e)}>
          <label className="field-label" htmlFor="login-token">
            登录 Token
          </label>
          <input
            ref={inputRef}
            id="login-token"
            className="input"
            type="password"
            placeholder="请粘贴统一登录 Token"
            autoComplete="off"
            spellCheck={false}
            aria-describedby="login-error"
            value={token}
            onChange={(e) => setToken(e.target.value)}
          />
          <p id="login-error" className="login-error" role="alert" hidden={!error}>
            {error}
          </p>
          <button type="submit" className="btn btn-primary btn-block" disabled={busy}>
            {busy ? '登录中…' : '登录'}
          </button>
        </form>
      </div>
    </main>
  );
};
