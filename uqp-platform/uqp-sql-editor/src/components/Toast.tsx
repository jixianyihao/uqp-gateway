import React, { useEffect } from 'react';
import { create } from 'zustand';
import { Icon, type IconName } from '../icons/Icon';
import { IconButton } from './Button';

const cx = (...parts: Array<string | false | null | undefined>) => parts.filter(Boolean).join(' ');

export type ToastKind = 'info' | 'success' | 'warning' | 'error';

export interface ToastInput {
  kind?: ToastKind;
  title: React.ReactNode;
  description?: React.ReactNode;
  /** 自动消失毫秒数；0 表示不自动消失。 */
  duration?: number;
  action?: { label: string; onClick: () => void };
}

interface ToastItem extends ToastInput {
  id: string;
  kind: ToastKind;
}

interface ToastState {
  toasts: ToastItem[];
  push: (toast: ToastInput) => string;
  dismiss: (id: string) => void;
  clear: () => void;
}

let seq = 0;

export const useToastStore = create<ToastState>((set) => ({
  toasts: [],
  push: (input) => {
    const id = `toast-${(seq += 1)}`;
    set((state) => ({ toasts: [...state.toasts, { kind: 'info', ...input, id }] }));
    return id;
  },
  dismiss: (id) => set((state) => ({ toasts: state.toasts.filter((t) => t.id !== id) })),
  clear: () => set({ toasts: [] }),
}));

/** 命令式通知入口。 */
export const toast = {
  info: (title: React.ReactNode, description?: React.ReactNode, opts?: Omit<ToastInput, 'kind' | 'title' | 'description'>) =>
    useToastStore.getState().push({ kind: 'info', title, description, ...opts }),
  success: (title: React.ReactNode, description?: React.ReactNode, opts?: Omit<ToastInput, 'kind' | 'title' | 'description'>) =>
    useToastStore.getState().push({ kind: 'success', title, description, ...opts }),
  warning: (title: React.ReactNode, description?: React.ReactNode, opts?: Omit<ToastInput, 'kind' | 'title' | 'description'>) =>
    useToastStore.getState().push({ kind: 'warning', title, description, ...opts }),
  error: (title: React.ReactNode, description?: React.ReactNode, opts?: Omit<ToastInput, 'kind' | 'title' | 'description'>) =>
    useToastStore.getState().push({ kind: 'error', title, description, ...opts }),
};

const KIND_ICON: Record<ToastKind, IconName> = {
  info: 'info',
  success: 'check-circle',
  warning: 'warning',
  error: 'error-circle',
};

const ToastView: React.FC<{ item: ToastItem }> = ({ item }) => {
  const dismiss = useToastStore((s) => s.dismiss);
  useEffect(() => {
    const duration = item.duration ?? 5000;
    if (!duration) return;
    const timer = window.setTimeout(() => dismiss(item.id), duration);
    return () => window.clearTimeout(timer);
  }, [item.id, item.duration, dismiss]);

  return (
    <div role="status" className={cx('db-toast', `db-toast--${item.kind}`)}>
      <span className="db-toast__icon">
        <Icon name={KIND_ICON[item.kind]} />
      </span>
      <div className="db-toast__body">
        <div className="db-toast__title">{item.title}</div>
        {item.description ? <div className="db-toast__desc">{item.description}</div> : null}
        {item.action ? (
          <div className="db-toast__actions">
            <button
              type="button"
              className="db-btn db-btn--link db-btn--small"
              onClick={() => {
                item.action?.onClick();
                dismiss(item.id);
              }}
            >
              {item.action.label}
            </button>
          </div>
        ) : null}
      </div>
      <IconButton icon="close" label="Close" size="small" onClick={() => dismiss(item.id)} />
    </div>
  );
};

/** 右上角通知栈。挂载一次即可。 */
export const Toaster: React.FC = () => {
  const toasts = useToastStore((s) => s.toasts);
  if (toasts.length === 0) return null;
  return (
    <div className="db-toaster">
      {toasts.map((item) => (
        <ToastView key={item.id} item={item} />
      ))}
    </div>
  );
};
