import React from 'react';
import { Icon, type IconName } from '../icons/Icon';

const cx = (...parts: Array<string | false | null | undefined>) => parts.filter(Boolean).join(' ');

export type TagTone =
  | 'neutral'
  | 'teal'
  | 'indigo'
  | 'purple'
  | 'coral'
  | 'lemon'
  | 'lime'
  | 'turquoise'
  | 'brown'
  | 'pink'
  | 'success'
  | 'danger'
  | 'warning'
  | 'accent';

export interface TagProps {
  children: React.ReactNode;
  tone?: TagTone;
  icon?: IconName;
  large?: boolean;
  className?: string;
  title?: string;
}

export const Tag: React.FC<TagProps> = ({ children, tone = 'neutral', icon, large, className, title }) => (
  <span className={cx('db-tag', tone !== 'neutral' && `db-tag--${tone}`, large && 'db-tag--lg', className)} title={title}>
    {icon ? <Icon name={icon} size={12} /> : null}
    {children}
  </span>
);

export type StatusTone =
  | 'running'
  | 'starting'
  | 'stopping'
  | 'stopped'
  | 'error'
  | 'pending'
  | 'success'
  | 'failed'
  | 'cancelled';

const STATUS_LABEL: Record<StatusTone, string> = {
  running: 'Running',
  starting: 'Starting',
  stopping: 'Stopping',
  stopped: 'Stopped',
  error: 'Error',
  pending: 'Pending',
  success: 'Succeeded',
  failed: 'Failed',
  cancelled: 'Cancelled',
};

export interface StatusIndicatorProps {
  status: StatusTone;
  label?: React.ReactNode;
  className?: string;
}

export const StatusIndicator: React.FC<StatusIndicatorProps> = ({ status, label, className }) => (
  <span className={cx('db-status', `db-status--${status}`, className)}>
    <span className="db-status__dot" />
    {label ?? STATUS_LABEL[status]}
  </span>
);

export const Spinner: React.FC<{ size?: number; label?: string; className?: string }> = ({
  size = 16,
  label = 'Loading',
  className,
}) => <Icon name="loader" size={size} className={cx('db-spinner', className)} aria-label={label} role="img" />;

export interface EmptyStateProps {
  icon?: IconName;
  title?: React.ReactNode;
  description?: React.ReactNode;
  actions?: React.ReactNode;
  compact?: boolean;
  className?: string;
}

export const EmptyState: React.FC<EmptyStateProps> = ({ icon, title, description, actions, compact, className }) => (
  <div className={cx('db-empty', compact && 'db-empty--compact', className)}>
    {icon ? <Icon name={icon} size={compact ? 24 : 40} strokeWidth={1} className="db-empty__icon" /> : null}
    {title ? <div className="db-empty__title">{title}</div> : null}
    {description ? <div className="db-empty__desc">{description}</div> : null}
    {actions ? <div className="db-empty__actions">{actions}</div> : null}
  </div>
);

export const Skeleton: React.FC<{ width?: number | string; height?: number | string; className?: string }> = ({
  width = '100%',
  height = 16,
  className,
}) => <div className={cx('db-skeleton', className)} style={{ width, height }} />;

export type AlertTone = 'info' | 'success' | 'warning' | 'error';

const ALERT_ICON: Record<AlertTone, IconName> = {
  info: 'info',
  success: 'check-circle',
  warning: 'warning',
  error: 'error-circle',
};

export interface AlertProps {
  tone?: AlertTone;
  title?: React.ReactNode;
  children?: React.ReactNode;
  actions?: React.ReactNode;
  className?: string;
}

export const Alert: React.FC<AlertProps> = ({ tone = 'info', title, children, actions, className }) => (
  <div role={tone === 'error' ? 'alert' : 'status'} className={cx('db-alert', `db-alert--${tone}`, className)}>
    <span className="db-alert__icon">
      <Icon name={ALERT_ICON[tone]} />
    </span>
    <div className="db-alert__body">
      {title ? <div className="db-alert__title">{title}</div> : null}
      {children}
      {actions ? <div style={{ marginTop: 8, display: 'flex', gap: 8 }}>{actions}</div> : null}
    </div>
  </div>
);

export interface BreadcrumbItem {
  label: React.ReactNode;
  icon?: IconName;
  onClick?: () => void;
}

export const Breadcrumb: React.FC<{ items: BreadcrumbItem[]; className?: string }> = ({ items, className }) => (
  <nav aria-label="Breadcrumb" className={cx('db-breadcrumb', className)}>
    {items.map((item, i) => {
      const last = i === items.length - 1;
      return (
        <React.Fragment key={i}>
          {i > 0 ? <Icon name="chevron-right" size={12} /> : null}
          {item.onClick && !last ? (
            <button type="button" className="db-breadcrumb__item db-breadcrumb__item--link" onClick={item.onClick}>
              {item.icon ? <Icon name={item.icon} size={14} /> : null}
              {item.label}
            </button>
          ) : (
            <span className={cx('db-breadcrumb__item', last && 'db-breadcrumb__item--current')}>
              {item.icon ? <Icon name={item.icon} size={14} /> : null}
              {item.label}
            </span>
          )}
        </React.Fragment>
      );
    })}
  </nav>
);

export interface PaginationProps {
  page: number;
  pageCount: number;
  onChange: (page: number) => void;
  className?: string;
}

export const Pagination: React.FC<PaginationProps> = ({ page, pageCount, onChange, className }) => {
  if (pageCount <= 1) return null;
  const pages: Array<number | 'gap'> = [];
  for (let i = 1; i <= pageCount; i += 1) {
    if (i === 1 || i === pageCount || Math.abs(i - page) <= 1) pages.push(i);
    else if (pages[pages.length - 1] !== 'gap') pages.push('gap');
  }
  return (
    <nav aria-label="Pagination" className={cx('db-pagination', className)}>
      <button
        type="button"
        className="db-pagination__item"
        aria-label="Previous page"
        disabled={page <= 1}
        onClick={() => onChange(page - 1)}
      >
        <Icon name="chevron-left" size={14} />
      </button>
      {pages.map((p, i) =>
        p === 'gap' ? (
          <span key={`gap-${i}`} className="db-pagination__ellipsis">
            …
          </span>
        ) : (
          <button
            key={p}
            type="button"
            aria-current={p === page ? 'page' : undefined}
            className={cx('db-pagination__item', p === page && 'db-pagination__item--selected')}
            onClick={() => onChange(p)}
          >
            {p}
          </button>
        ),
      )}
      <button
        type="button"
        className="db-pagination__item"
        aria-label="Next page"
        disabled={page >= pageCount}
        onClick={() => onChange(page + 1)}
      >
        <Icon name="chevron-right" size={14} />
      </button>
    </nav>
  );
};

export const Avatar: React.FC<{ name: string; size?: 'sm' | 'md' | 'lg'; tone?: 'accent' | 'neutral'; className?: string }> = ({
  name,
  size = 'md',
  tone = 'accent',
  className,
}) => {
  const initials = name
    .split(/[\s.@_-]+/)
    .filter(Boolean)
    .slice(0, 2)
    .map((part) => part[0]?.toUpperCase() ?? '')
    .join('');
  return (
    <span
      className={cx('db-avatar', size === 'lg' && 'db-avatar--lg', size === 'sm' && 'db-avatar--sm', tone === 'neutral' && 'db-avatar--neutral', className)}
      title={name}
    >
      {initials || '?'}
    </span>
  );
};

export const Kbd: React.FC<{ children: React.ReactNode; className?: string }> = ({ children, className }) => (
  <kbd className={cx('db-kbd', className)}>{children}</kbd>
);

export const Card: React.FC<{ title?: React.ReactNode; actions?: React.ReactNode; children: React.ReactNode; className?: string }> = ({
  title,
  actions,
  children,
  className,
}) => (
  <div className={cx('db-card', className)}>
    {title || actions ? (
      <div className="db-card__header">
        <div className="spacer">{title}</div>
        {actions}
      </div>
    ) : null}
    <div className="db-card__body">{children}</div>
  </div>
);

export interface KeyValueItem {
  label: React.ReactNode;
  value: React.ReactNode;
}

export const KeyValueList: React.FC<{ items: KeyValueItem[]; className?: string }> = ({ items, className }) => (
  <dl className={cx('db-kv', className)} style={{ margin: 0 }}>
    {items.map((item, i) => (
      <React.Fragment key={i}>
        <dt className="db-kv__k">{item.label}</dt>
        <dd className="db-kv__v" style={{ margin: 0 }}>
          {item.value}
        </dd>
      </React.Fragment>
    ))}
  </dl>
);

export const Divider: React.FC<{ vertical?: boolean; className?: string }> = ({ vertical, className }) => (
  <div className={cx('db-divider', vertical && 'db-divider--vertical', className)} role="separator" />
);
