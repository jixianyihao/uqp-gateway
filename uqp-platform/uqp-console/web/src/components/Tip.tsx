import React, { useEffect, useId, useRef, useState } from 'react';
import { HELP_GUIDE } from '../lib/guide';
import { helpText } from '../lib/help';
import { hashFor } from '../lib/url';

const POPOVER_SUPPORTED = typeof HTMLElement !== 'undefined' && 'popover' in HTMLElement.prototype;

export function anyPopoverOpen(): boolean {
  if (!POPOVER_SUPPORTED) return false;
  try {
    return Boolean(document.querySelector('.pop:popover-open'));
  } catch {
    return false;
  }
}

function isOpen(pop: HTMLElement | null): boolean {
  if (!pop) return false;
  try {
    return pop.matches(':popover-open');
  } catch {
    return false;
  }
}

function place(pop: HTMLElement, anchor: HTMLElement, align: 'start' | 'end' = 'start'): void {
  const r = anchor.getBoundingClientRect();
  const w = pop.offsetWidth;
  const ht = pop.offsetHeight;
  let left = align === 'end' ? r.right - w : r.left - 8;
  left = Math.max(8, Math.min(left, window.innerWidth - w - 8));
  let top = r.bottom + 6;
  if (top + ht > window.innerHeight - 8 && r.top - ht - 6 > 8) top = r.top - ht - 6;
  pop.style.left = `${Math.round(left)}px`;
  pop.style.top = `${Math.round(top)}px`;
}

export interface TipProps {
  helpKey?: string;
  text?: string;
  label?: string;
}

export const Tip: React.FC<TipProps> = ({ helpKey, text: rawText, label = '说明' }) => {
  const text = rawText ?? (helpKey ? helpText(helpKey) : '');
  const guideSection = helpKey ? HELP_GUIDE[helpKey] : undefined;
  const id = useId();
  const btnRef = useRef<HTMLButtonElement>(null);
  const popRef = useRef<HTMLDivElement>(null);
  const hoverTimer = useRef<number | null>(null);
  const [expanded, setExpanded] = useState(false);

  // 光标是 help，悬停却没反应会让人以为它是坏的：鼠标悬停即开，移开稍等再关。
  const canHover = () => window.matchMedia('(hover: hover)').matches;
  const show = () => {
    const pop = popRef.current;
    if (!pop || isOpen(pop)) return;
    try {
      pop.showPopover();
    } catch {
      // ignore
    }
  };
  const hide = () => {
    const pop = popRef.current;
    if (!pop || !isOpen(pop)) return;
    try {
      pop.hidePopover();
    } catch {
      // ignore
    }
  };
  const onEnter = () => {
    if (!canHover()) return;
    if (hoverTimer.current !== null) window.clearTimeout(hoverTimer.current);
    hoverTimer.current = window.setTimeout(show, 120);
  };
  const onLeave = () => {
    if (!canHover()) return;
    if (hoverTimer.current !== null) window.clearTimeout(hoverTimer.current);
    hoverTimer.current = window.setTimeout(hide, 160);
  };

  useEffect(() => {
    const pop = popRef.current;
    const btn = btnRef.current;
    if (!POPOVER_SUPPORTED || !pop || !btn) return;
    const close = () => {
      if (isOpen(pop)) pop.hidePopover();
    };
    // 滚动时跟着锚点走；锚点滚出视口才关闭，避免气泡孤零零地留在原地。
    const follow = () => {
      if (!isOpen(pop)) return;
      const r = btn.getBoundingClientRect();
      if (r.bottom < 0 || r.top > window.innerHeight) {
        pop.hidePopover();
        return;
      }
      place(pop, btn, 'start');
    };
    const onBeforeToggle = (e: Event) => {
      const te = e as ToggleEvent;
      if (te.newState === 'open') place(pop, btn, 'start');
    };
    const onToggle = (e: Event) => {
      const te = e as ToggleEvent;
      const open = te.newState === 'open';
      setExpanded(open);
      if (open) {
        place(pop, btn, 'start');
        window.addEventListener('scroll', follow, { capture: true, passive: true });
        window.addEventListener('resize', close, { passive: true });
      } else {
        window.removeEventListener('scroll', follow, { capture: true });
        window.removeEventListener('resize', close);
      }
    };
    pop.addEventListener('beforetoggle', onBeforeToggle);
    pop.addEventListener('toggle', onToggle);
    return () => {
      pop.removeEventListener('beforetoggle', onBeforeToggle);
      pop.removeEventListener('toggle', onToggle);
      window.removeEventListener('scroll', follow, { capture: true });
      window.removeEventListener('resize', close);
    };
  }, [text]);

  useEffect(
    () => () => {
      if (hoverTimer.current !== null) window.clearTimeout(hoverTimer.current);
    },
    [],
  );

  if (!text) return null;
  if (!POPOVER_SUPPORTED) {
    return (
      <span className="tip" title={text} role="img" aria-label={`${label}：${text}`}>
        ?
      </span>
    );
  }

  return (
    <span className="tip-wrap" onPointerEnter={onEnter} onPointerLeave={onLeave}>
      <button
        ref={btnRef}
        type="button"
        className="tip"
        aria-label={label}
        aria-describedby={id}
        aria-expanded={expanded}
        popoverTarget={id}
        onFocus={() => {
          const btn = btnRef.current;
          const pop = popRef.current;
          if (btn && pop && btn.matches(':focus-visible') && !isOpen(pop)) {
            try {
              pop.showPopover();
            } catch {
              // ignore
            }
          }
        }}
        onBlur={(e) => {
          const pop = popRef.current;
          if (guideSection && e.relatedTarget instanceof Node && pop?.contains(e.relatedTarget)) {
            return;
          }
          if (pop && isOpen(pop)) {
            try {
              pop.hidePopover();
            } catch {
              // ignore
            }
          }
        }}
      >
        ?
      </button>
      <div
        ref={popRef}
        id={id}
        className="pop"
        popover="auto"
        role={guideSection ? 'dialog' : 'tooltip'}
        aria-label={guideSection ? label : undefined}
        tabIndex={guideSection ? -1 : undefined}
        onPointerEnter={onEnter}
        onPointerLeave={onLeave}
      >
        {text}
        {guideSection ? (
          <a
            className="pop-link"
            href={hashFor('guide', { s: guideSection })}
            onClick={() => {
              const pop = popRef.current;
              if (pop && isOpen(pop)) {
                try {
                  pop.hidePopover();
                } catch {
                  /* ignore */
                }
              }
            }}
            onBlur={(e) => {
              const pop = popRef.current;
              const next = e.relatedTarget;
              if (pop && isOpen(pop) && !(next instanceof Node && (pop.contains(next) || next === btnRef.current))) {
                try {
                  pop.hidePopover();
                } catch {
                  /* ignore */
                }
              }
            }}
          >
            查看平台模型说明 →
          </a>
        ) : null}
      </div>
    </span>
  );
};

export interface MenuItem {
  label: string;
  onClick: () => void;
  danger?: boolean;
  disabled?: string | null | false;
}

export interface MoreMenuProps {
  items: Array<MenuItem | null | undefined | false>;
  label?: string;
  ariaLabel?: string;
}

export const MoreMenu: React.FC<MoreMenuProps> = ({ items, label = '更多', ariaLabel }) => {
  const list = items.filter((x): x is MenuItem => Boolean(x));
  const id = useId();
  const triggerRef = useRef<HTMLButtonElement>(null);
  const popRef = useRef<HTMLDivElement>(null);
  const [expanded, setExpanded] = useState(false);

  useEffect(() => {
    const pop = popRef.current;
    const trigger = triggerRef.current;
    if (!POPOVER_SUPPORTED || !pop || !trigger) return;
    const close = () => {
      if (isOpen(pop)) pop.hidePopover();
    };
    const onBeforeToggle = (e: Event) => {
      const te = e as ToggleEvent;
      if (te.newState === 'open') place(pop, trigger, 'end');
    };
    const onToggle = (e: Event) => {
      const te = e as ToggleEvent;
      const open = te.newState === 'open';
      setExpanded(open);
      if (open) {
        place(pop, trigger, 'end');
        const first =
          (pop.querySelector('.menu-item:not([aria-disabled="true"])') as HTMLElement | null) ||
          (pop.querySelector('.menu-item') as HTMLElement | null);
        first?.focus();
        window.addEventListener('scroll', close, { capture: true, passive: true });
        window.addEventListener('resize', close, { passive: true });
      } else {
        window.removeEventListener('scroll', close, { capture: true });
        window.removeEventListener('resize', close);
      }
    };
    pop.addEventListener('beforetoggle', onBeforeToggle);
    pop.addEventListener('toggle', onToggle);
    return () => {
      pop.removeEventListener('beforetoggle', onBeforeToggle);
      pop.removeEventListener('toggle', onToggle);
      window.removeEventListener('scroll', close, { capture: true });
      window.removeEventListener('resize', close);
    };
  }, [list.length]);

  if (!list.length) return null;

  if (!POPOVER_SUPPORTED) {
    return (
      <span className="row-actions">
        {list.map((it, i) => (
          <button
            key={i}
            type="button"
            className={`btn ${it.danger ? 'btn-text-danger' : 'btn-text'}`}
            disabled={Boolean(it.disabled)}
            title={it.disabled || undefined}
            onClick={it.onClick}
          >
            {it.label}
          </button>
        ))}
      </span>
    );
  }

  const onMenuKeyDown = (e: React.KeyboardEvent<HTMLDivElement>) => {
    if (e.key !== 'ArrowDown' && e.key !== 'ArrowUp') return;
    const pop = popRef.current;
    if (!pop) return;
    e.preventDefault();
    const all = [...pop.querySelectorAll<HTMLElement>('.menu-item')];
    if (!all.length) return;
    const i = all.indexOf(document.activeElement as HTMLElement);
    const next = e.key === 'ArrowDown' ? (i + 1) % all.length : (i - 1 + all.length) % all.length;
    all[next].focus();
  };

  return (
    <span className="menu-wrap">
      <button
        ref={triggerRef}
        type="button"
        className="btn btn-text caret"
        aria-label={ariaLabel || label}
        aria-haspopup="true"
        aria-expanded={expanded}
        aria-controls={id}
        popoverTarget={id}
      >
        {label}
      </button>
      <div ref={popRef} id={id} className="pop menu" popover="auto" onKeyDown={onMenuKeyDown}>
        {list.map((it, i) => {
          const reasonId = it.disabled ? `${id}-why-${i}` : undefined;
          return (
            <button
              key={i}
              type="button"
              className={it.danger ? 'menu-item is-danger' : 'menu-item'}
              aria-disabled={it.disabled ? 'true' : undefined}
              aria-describedby={reasonId}
              onClick={() => {
                if (it.disabled) return;
                popRef.current?.hidePopover();
                it.onClick();
              }}
            >
              {it.label}
              {it.disabled ? (
                <span id={reasonId} className="menu-reason">
                  {it.disabled}
                </span>
              ) : null}
            </button>
          );
        })}
      </div>
    </span>
  );
};
