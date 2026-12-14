import { useId, useRef, useState, type FormEvent } from 'react';
import { Button } from './Button';
import { Spinner } from './Spinner';

export interface LoginPanelProps {
  title: string;
  subtitle: string;
  message?: string | null;
  loading?: boolean;
  onSsoLogin?: () => void;
  onTokenLogin?: (token: string) => Promise<void>;
  onRetry?: () => void;
}

/** The host supplies the enabled actions and owns authentication, redirects and session state. */
export function LoginPanel({ title, subtitle, message, loading, onSsoLogin, onTokenLogin, onRetry }: LoginPanelProps) {
  const fieldId = useId();
  const input = useRef<HTMLInputElement>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!onTokenLogin || busy || loading) return;
    const token = input.current?.value.trim();
    if (!token) {
      setError('请输入企业统一登录 Token。');
      input.current?.focus();
      return;
    }
    setBusy(true);
    setError('');
    try {
      await onTokenLogin(token);
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : '登录失败，请重试。');
    } finally {
      if (input.current) input.current.value = '';
      setBusy(false);
    }
  }

  return (
    <main className="uqp-login">
      <section aria-labelledby={fieldId + '-title'}>
        <header>
          <span aria-hidden="true">UQP</span>
          <div>
            <h1 id={fieldId + '-title'}>{title}</h1>
            <p>{subtitle}</p>
          </div>
        </header>
        {message && <p className="uqp-login-message" role="status">{message}</p>}
        {loading ? <div className="uqp-login-loading"><Spinner />正在获取登录方式</div> : (
          <>
            {onSsoLogin && (
              <Button className="uqp-login-primary" onClick={onSsoLogin} disabled={busy}>企业统一登录</Button>
            )}
            {onTokenLogin && (
              <form onSubmit={submit}>
                <label htmlFor={fieldId}>{onSsoLogin ? '或使用个人 SSO Token' : '企业统一登录 Token'}</label>
                <input id={fieldId} ref={input} type="password" autoComplete="off" spellCheck={false}
                  placeholder="请输入个人 Token" disabled={busy} aria-describedby={error ? fieldId + '-error' : undefined} />
                {error && <p role="alert" id={fieldId + '-error'}>{error}</p>}
                <Button type="submit" loading={busy} className={onSsoLogin ? undefined : 'uqp-login-primary'}>
                  {busy ? '正在登录' : '使用 Token 登录'}
                </Button>
              </form>
            )}
            {!onSsoLogin && !onTokenLogin && !message && <p role="alert">当前没有可用的登录方式。</p>}
            {onRetry && <Button onClick={onRetry} disabled={busy}>重新加载登录方式</Button>}
          </>
        )}
      </section>
    </main>
  );
}
