import React, { useEffect, useMemo, useRef, useState } from 'react';
import { Icon, type IconName } from '../icons/Icon';
import { Popover } from './Overlay';
import { SearchInput } from './Input';

const cx = (...parts: Array<string | false | null | undefined>) => parts.filter(Boolean).join(' ');

export interface ComboboxOption {
  value: string;
  label: string;
  description?: string;
  icon?: IconName;
  disabled?: boolean;
  group?: string;
}

export interface ComboboxProps {
  value: string | null | undefined;
  onChange: (value: string) => void;
  options: ComboboxOption[];
  placeholder?: string;
  searchPlaceholder?: string;
  emptyText?: string;
  size?: 'small' | 'medium';
  icon?: IconName;
  disabled?: boolean;
  ariaLabel?: string;
  className?: string;
  menuClassName?: string;
  /** 菜单宽度跟随触发器。 */
  matchWidth?: boolean;
  menuWidth?: number;
  header?: React.ReactNode;
  footer?: React.ReactNode;
  /** 为 false 时不显示搜索框。 */
  searchable?: boolean;
  /** 触发器里在标签后显示的次要文字。 */
  trailingText?: string;
}

/** 可搜索的下拉选择器。 */
export const Combobox: React.FC<ComboboxProps> = ({
  value,
  onChange,
  options,
  placeholder = 'Select…',
  searchPlaceholder = 'Search',
  emptyText = 'No results',
  size = 'medium',
  icon,
  disabled,
  ariaLabel,
  className,
  menuClassName,
  matchWidth = true,
  menuWidth,
  header,
  footer,
  searchable = true,
  trailingText,
}) => {
  const [open, setOpen] = useState(false);
  const [query, setQuery] = useState('');
  const [active, setActive] = useState(0);
  const anchorRef = useRef<HTMLButtonElement | null>(null);
  const listRef = useRef<HTMLDivElement | null>(null);

  const selected = useMemo(() => options.find((o) => o.value === value), [options, value]);
  const filtered = useMemo(() => {
    const q = query.trim().toLowerCase();
    if (!q) return options;
    return options.filter(
      (o) => o.label.toLowerCase().includes(q) || (o.description?.toLowerCase().includes(q) ?? false),
    );
  }, [options, query]);

  useEffect(() => {
    if (!open) {
      setQuery('');
      return;
    }
    setActive(Math.max(0, filtered.findIndex((o) => o.value === value)));
  }, [open]); // eslint-disable-line react-hooks/exhaustive-deps

  useEffect(() => {
    if (!open) return;
    const el = listRef.current?.querySelector<HTMLElement>('[data-active="true"]');
    el?.scrollIntoView({ block: 'nearest' });
  }, [active, open]);

  const commit = (opt: ComboboxOption) => {
    if (opt.disabled) return;
    onChange(opt.value);
    setOpen(false);
  };

  const onKeyDown = (e: React.KeyboardEvent) => {
    if (!open) return;
    if (e.key === 'ArrowDown') {
      e.preventDefault();
      setActive((i) => Math.min(filtered.length - 1, i + 1));
    } else if (e.key === 'ArrowUp') {
      e.preventDefault();
      setActive((i) => Math.max(0, i - 1));
    } else if (e.key === 'Enter') {
      e.preventDefault();
      const opt = filtered[active];
      if (opt) commit(opt);
    }
  };

  let lastGroup: string | undefined;

  return (
    <>
      <button
        ref={anchorRef}
        type="button"
        aria-label={ariaLabel}
        aria-haspopup="listbox"
        aria-expanded={open}
        disabled={disabled}
        className={cx('db-btn', size === 'small' && 'db-btn--small', className)}
        style={{ maxWidth: '100%' }}
        onClick={() => setOpen((v) => !v)}
        onKeyDown={onKeyDown}
      >
        {icon ? <Icon name={icon} /> : null}
        <span className="truncate" style={{ color: selected ? undefined : 'var(--db-text-subtle)' }}>
          {selected ? selected.label : placeholder}
        </span>
        {trailingText ? <span className="muted">{trailingText}</span> : null}
        <Icon name="chevron-down" />
      </button>
      <Popover
        open={open}
        anchor={anchorRef.current}
        side="bottom"
        align="start"
        offset={4}
        matchWidth={matchWidth}
        className={menuClassName}
        onClose={() => setOpen(false)}
      >
        <div className="db-menu" style={{ padding: 0, minWidth: menuWidth ?? (matchWidth ? undefined : 260) }} onKeyDown={onKeyDown}>
          {header ? <div className="db-menu__header">{header}</div> : null}
          {searchable ? (
            <div className="db-menu__search">
              <SearchInput
                size="small"
                autoFocus
                value={query}
                onChange={(v) => {
                  setQuery(v);
                  setActive(0);
                }}
                placeholder={searchPlaceholder}
              />
            </div>
          ) : null}
          <div ref={listRef} role="listbox" style={{ maxHeight: 320, overflowY: 'auto', padding: '4px 0' }}>
            {filtered.length === 0 ? (
              <div className="db-menu__item" aria-disabled="true" style={{ color: 'var(--db-text-subtle)' }}>
                {emptyText}
              </div>
            ) : (
              filtered.map((opt, i) => {
                const showGroup = opt.group !== undefined && opt.group !== lastGroup;
                lastGroup = opt.group;
                return (
                  <React.Fragment key={opt.value}>
                    {showGroup ? <div className="db-menu__section">{opt.group}</div> : null}
                    <div
                      role="option"
                      aria-selected={opt.value === value}
                      aria-disabled={opt.disabled ? true : undefined}
                      data-active={i === active ? 'true' : undefined}
                      className={cx(
                        'db-menu__item',
                        i === active && 'db-menu__item--active',
                        opt.value === value && 'db-menu__item--selected',
                      )}
                      onMouseEnter={() => setActive(i)}
                      onClick={() => commit(opt)}
                    >
                      {icon ? <Icon name={icon} /> : opt.icon ? <Icon name={opt.icon} /> : null}
                      <span className="db-menu__label">
                        <div>{opt.label}</div>
                        {opt.description ? <div className="db-menu__desc">{opt.description}</div> : null}
                      </span>
                      {opt.value === value ? <Icon name="check" /> : null}
                    </div>
                  </React.Fragment>
                );
              })
            )}
          </div>
          {footer ? <div className="db-menu__footer">{footer}</div> : null}
        </div>
      </Popover>
    </>
  );
};
