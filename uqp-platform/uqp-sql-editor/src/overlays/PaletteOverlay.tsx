import React, { useEffect, useMemo, useRef, useState } from 'react';
import { createPortal } from 'react-dom';
import { Icon, type IconName } from '../icons/Icon';

const cx = (...parts: Array<string | false | null | undefined>) => parts.filter(Boolean).join(' ');

export interface PaletteItem {
  id: string;
  group: string;
  title: string;
  subtitle?: string;
  icon: IconName;
  shortcut?: string;
  /** 额外的匹配词。 */
  keywords?: string;
  onSelect: () => void;
}

export interface PaletteOverlayProps {
  open: boolean;
  onClose: () => void;
  placeholder: string;
  items: PaletteItem[];
  emptyText?: string;
  /** 打开时预填的查询词。 */
  initialQuery?: string;
}

const MAX_RESULTS = 60;

/** 命令面板与全局搜索共用的列表浮层。 */
export const PaletteOverlay: React.FC<PaletteOverlayProps> = ({ open, onClose, placeholder, items, emptyText, initialQuery }) => {
  const [query, setQuery] = useState('');
  const [active, setActive] = useState(0);
  const inputRef = useRef<HTMLInputElement | null>(null);
  const listRef = useRef<HTMLDivElement | null>(null);

  useEffect(() => {
    if (!open) return;
    setQuery(initialQuery ?? '');
    setActive(0);
    const timer = window.setTimeout(() => inputRef.current?.focus(), 0);
    return () => window.clearTimeout(timer);
  }, [open, initialQuery]);

  const results = useMemo(() => {
    const q = query.trim().toLowerCase();
    if (!q) return items.slice(0, MAX_RESULTS);
    const terms = q.split(/\s+/);
    return items
      .filter((item) => {
        const haystack = `${item.title} ${item.subtitle ?? ''} ${item.group} ${item.keywords ?? ''}`.toLowerCase();
        return terms.every((term) => haystack.includes(term));
      })
      .slice(0, MAX_RESULTS);
  }, [items, query]);

  useEffect(() => {
    setActive(0);
  }, [query]);

  useEffect(() => {
    if (!open) return;
    const el = listRef.current?.querySelector<HTMLElement>('[data-active="true"]');
    el?.scrollIntoView({ block: 'nearest' });
  }, [active, open]);

  useEffect(() => {
    if (!open) return;
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape') {
        event.preventDefault();
        event.stopPropagation();
        onClose();
      } else if (event.key === 'ArrowDown') {
        event.preventDefault();
        setActive((index) => Math.min(results.length - 1, index + 1));
      } else if (event.key === 'ArrowUp') {
        event.preventDefault();
        setActive((index) => Math.max(0, index - 1));
      } else if (event.key === 'Enter') {
        event.preventDefault();
        const item = results[active];
        if (item) {
          onClose();
          item.onSelect();
        }
      }
    };
    document.addEventListener('keydown', onKeyDown, true);
    return () => document.removeEventListener('keydown', onKeyDown, true);
  }, [open, results, active, onClose]);

  if (!open) return null;

  let lastGroup = '';

  return createPortal(
    <div
      className="db-overlay"
      onMouseDown={(event) => {
        if (event.target === event.currentTarget) onClose();
      }}
    >
      <div role="dialog" aria-modal="true" aria-label={placeholder} className="db-modal db-palette" onMouseDown={(e) => e.stopPropagation()}>
        <div className="db-palette__input">
          <Icon name="search" />
          <input
            ref={inputRef}
            value={query}
            placeholder={placeholder}
            aria-label={placeholder}
            onChange={(event) => setQuery(event.target.value)}
          />
          <span className="db-kbd">Esc</span>
        </div>
        <div ref={listRef} className="db-palette__list" role="listbox">
          {results.length === 0 ? (
            <div className="db-palette__item" aria-disabled="true" style={{ color: 'var(--db-text-subtle)' }}>
              {emptyText ?? 'No results'}
            </div>
          ) : (
            results.map((item, index) => {
              const showGroup = item.group !== lastGroup;
              lastGroup = item.group;
              return (
                <React.Fragment key={item.id}>
                  {showGroup ? <div className="db-palette__group">{item.group}</div> : null}
                  <div
                    role="option"
                    aria-selected={index === active}
                    data-active={index === active ? 'true' : undefined}
                    className={cx('db-palette__item', index === active && 'db-palette__item--active')}
                    onMouseEnter={() => setActive(index)}
                    onClick={() => {
                      onClose();
                      item.onSelect();
                    }}
                  >
                    <Icon name={item.icon} />
                    <span className="db-palette__item-title">
                      {item.title}
                      {item.subtitle ? <span className="db-palette__item-meta"> · {item.subtitle}</span> : null}
                    </span>
                    {item.shortcut ? <span className="db-kbd">{item.shortcut}</span> : null}
                  </div>
                </React.Fragment>
              );
            })
          )}
        </div>
        <div className="db-palette__footer">
          <span className="db-palette__hint">
            <span className="db-kbd">↑</span>
            <span className="db-kbd">↓</span>
            to navigate
          </span>
          <span className="db-palette__hint">
            <span className="db-kbd">Enter</span>
            to open
          </span>
          <span className="db-palette__hint">
            <span className="db-kbd">Esc</span>
            to close
          </span>
        </div>
      </div>
    </div>,
    document.body,
  );
};
