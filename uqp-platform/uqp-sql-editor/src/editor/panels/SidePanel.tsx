import React from 'react';
import { IconButton } from '../../components';
import { Icon, type IconName } from '../../icons/Icon';

const cx = (...parts: Array<string | false | null | undefined>) => parts.filter(Boolean).join(' ');

export interface SidePanelProps {
  title: string;
  icon?: IconName;
  onClose: () => void;
  actions?: React.ReactNode;
  toolbar?: React.ReactNode;
  /** 固定在面板底部的操作区（不随内容滚动）。 */
  footer?: React.ReactNode;
  children: React.ReactNode;
  right?: boolean;
  className?: string;
}

/** 左右侧栏面板的外壳：40px 标题栏 + 可滚动内容区。 */
export const SidePanel: React.FC<SidePanelProps> = ({
  title,
  icon,
  onClose,
  actions,
  toolbar,
  footer,
  children,
  right,
  className,
}) => (
  <aside className={cx('db-side-panel', right && 'db-side-panel--right', className)} aria-label={title}>
    <div className="db-side-panel__header">
      {icon ? <Icon name={icon} /> : null}
      <span className="db-side-panel__title">{title}</span>
      {actions}
      <IconButton icon={right ? 'chevrons-right' : 'chevrons-left'} label={`Close ${title} panel`} onClick={onClose} />
    </div>
    {toolbar ? <div className="db-side-panel__toolbar">{toolbar}</div> : null}
    <div className="db-side-panel__body">{children}</div>
    {footer ? <div className="db-side-panel__footer">{footer}</div> : null}
  </aside>
);
