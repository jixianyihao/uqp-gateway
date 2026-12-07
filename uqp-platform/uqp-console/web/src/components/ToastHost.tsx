import React from 'react';
import { useAppStore } from '../store/appStore';

export const ToastHost: React.FC = () => {
  const toasts = useAppStore((s) => s.toasts);
  const removeToast = useAppStore((s) => s.removeToast);
  const okList = toasts.filter((t) => t.kind === 'ok');
  const errList = toasts.filter((t) => t.kind === 'error');

  return (
    <div className="toast-stack">
      <div id="toasts" className="toasts" role="status" aria-live="polite">
        {okList.map((t) => (
          <div key={t.id} className="toast toast-ok">
            <span className="toast-text">{t.message}</span>
            <button type="button" className="toast-close" aria-label="关闭提示" onClick={() => removeToast(t.id)}>
              ×
            </button>
          </div>
        ))}
      </div>
      <div id="alerts" className="toasts" role="alert" aria-live="assertive">
        {errList.map((t) => (
          <div key={t.id} className="toast toast-error">
            <span className="toast-text">{t.message}</span>
            <button type="button" className="toast-close" aria-label="关闭提示" onClick={() => removeToast(t.id)}>
              ×
            </button>
          </div>
        ))}
      </div>
    </div>
  );
};
