import React, { useEffect, useRef } from 'react';
import { createPortal } from 'react-dom';
import { IconButton } from './Button';

const cx = (...parts: Array<string | false | null | undefined>) => parts.filter(Boolean).join(' ');

function useDismiss(open: boolean, onClose: () => void, overlayRef: React.RefObject<HTMLDivElement | null>) {
  useEffect(() => {
    if (!open) return;
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        e.stopPropagation();
        onClose();
      }
    };
    document.addEventListener('keydown', onKeyDown, true);
    return () => document.removeEventListener('keydown', onKeyDown, true);
  }, [open, onClose]);

  useEffect(() => {
    if (!open) return;
    // 打开时把焦点移进浮层，关闭后归还
    const previous = document.activeElement as HTMLElement | null;
    const first = overlayRef.current?.querySelector<HTMLElement>(
      'input:not(:disabled), textarea:not(:disabled), select:not(:disabled), [data-autofocus]',
    );
    first?.focus();
    return () => previous?.focus?.();
  }, [open, overlayRef]);
}

export interface ModalProps {
  open: boolean;
  onClose: () => void;
  title?: React.ReactNode;
  children: React.ReactNode;
  footer?: React.ReactNode;
  width?: number;
  className?: string;
  center?: boolean;
  hideClose?: boolean;
  /** 底部按钮靠两端分布。 */
  footerBetween?: boolean;
  bodyClassName?: string;
}

export const Modal: React.FC<ModalProps> = ({
  open,
  onClose,
  title,
  children,
  footer,
  width = 560,
  className,
  center,
  hideClose,
  footerBetween,
  bodyClassName,
}) => {
  const overlayRef = useRef<HTMLDivElement | null>(null);
  useDismiss(open, onClose, overlayRef);
  if (!open) return null;
  return createPortal(
    <div
      ref={overlayRef}
      className={cx('db-overlay', center && 'db-overlay--center')}
      onMouseDown={(e) => {
        if (e.target === e.currentTarget) onClose();
      }}
    >
      <div
        role="dialog"
        aria-modal="true"
        className={cx('db-modal', className)}
        style={{ width }}
        onMouseDown={(e) => e.stopPropagation()}
      >
        {(title || !hideClose) && (
          <div className="db-modal__header">
            <div className="db-modal__title">{title}</div>
            {!hideClose && <IconButton icon="close" label="Close" onClick={onClose} />}
          </div>
        )}
        <div className={cx('db-modal__body', bodyClassName)}>{children}</div>
        {footer ? (
          <div className={cx('db-modal__footer', footerBetween && 'db-modal__footer--between')}>{footer}</div>
        ) : null}
      </div>
    </div>,
    document.body,
  );
};

export interface DrawerProps {
  open: boolean;
  onClose: () => void;
  title?: React.ReactNode;
  children: React.ReactNode;
  footer?: React.ReactNode;
  width?: number;
  className?: string;
}

export const Drawer: React.FC<DrawerProps> = ({ open, onClose, title, children, footer, width = 480, className }) => {
  const overlayRef = useRef<HTMLDivElement | null>(null);
  useDismiss(open, onClose, overlayRef);
  if (!open) return null;
  return createPortal(
    <div
      ref={overlayRef}
      className="db-overlay"
      style={{ padding: 0, justifyContent: 'flex-end' }}
      onMouseDown={(e) => {
        if (e.target === e.currentTarget) onClose();
      }}
    >
      <div role="dialog" aria-modal="true" className={cx('db-drawer', className)} style={{ width }}>
        <div className="db-drawer__header">
          <div className="db-modal__title">{title}</div>
          <IconButton icon="close" label="Close" onClick={onClose} />
        </div>
        <div className="db-drawer__body">{children}</div>
        {footer ? <div className="db-drawer__footer">{footer}</div> : null}
      </div>
    </div>,
    document.body,
  );
};
