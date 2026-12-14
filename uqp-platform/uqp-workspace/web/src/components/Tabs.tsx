import React from 'react';
import { Icon, type IconName } from '../icons/Icon';

const cx = (...parts: Array<string | false | null | undefined>) => parts.filter(Boolean).join(' ');

export interface TabItem {
  id: string;
  label: React.ReactNode;
  icon?: IconName;
  badge?: React.ReactNode;
  disabled?: boolean;
}

export interface TabsProps {
  tabs: TabItem[];
  value: string;
  onChange: (id: string) => void;
  /** 右侧操作区。 */
  actions?: React.ReactNode;
  className?: string;
  ariaLabel?: string;
}

/** 下划线标签页。 */
export const Tabs: React.FC<TabsProps> = ({ tabs, value, onChange, actions, className, ariaLabel }) => (
  <div role="tablist" aria-label={ariaLabel} className={cx('db-tabs', className)}>
    {tabs.map((tab) => (
      <button
        key={tab.id}
        type="button"
        role="tab"
        aria-selected={tab.id === value}
        disabled={tab.disabled}
        className={cx('db-tab', tab.id === value && 'db-tab--active')}
        onClick={() => onChange(tab.id)}
      >
        {tab.icon ? <Icon name={tab.icon} /> : null}
        {tab.label}
        {tab.badge !== undefined && tab.badge !== null ? <span className="db-badge">{tab.badge}</span> : null}
      </button>
    ))}
    {actions ? <div className="db-tabs__actions">{actions}</div> : null}
  </div>
);

export interface SegmentedOption {
  value: string;
  label: React.ReactNode;
  icon?: IconName;
  disabled?: boolean;
}

export interface SegmentedProps {
  options: SegmentedOption[];
  value: string;
  onChange: (value: string) => void;
  ariaLabel?: string;
  className?: string;
}

/** 分段控件。 */
export const Segmented: React.FC<SegmentedProps> = ({ options, value, onChange, ariaLabel, className }) => (
  <div role="radiogroup" aria-label={ariaLabel} className={cx('db-segmented', className)}>
    {options.map((opt) => (
      <button
        key={opt.value}
        type="button"
        role="radio"
        aria-checked={opt.value === value}
        disabled={opt.disabled}
        className={cx('db-segmented__item', opt.value === value && 'db-segmented__item--selected')}
        onClick={() => onChange(opt.value)}
      >
        {opt.icon ? <Icon name={opt.icon} /> : null}
        {opt.label}
      </button>
    ))}
  </div>
);
