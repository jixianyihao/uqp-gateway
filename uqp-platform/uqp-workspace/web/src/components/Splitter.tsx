import React, { useCallback, useEffect, useRef, useState } from 'react';

const cx = (...parts: Array<string | false | null | undefined>) => parts.filter(Boolean).join(' ');

export interface SplitterProps {
  direction?: 'horizontal' | 'vertical';
  /** 第一个面板的初始尺寸（px）。 */
  initialSize: number;
  minSize?: number;
  maxSize?: number;
  /** 写入 localStorage 的键；传入后尺寸会被记住。 */
  storageKey?: string;
  /** 第一个面板是否折叠。 */
  collapsed?: boolean;
  /** 第二个面板在起始侧时（拖动方向相反）。 */
  reverse?: boolean;
  onSizeChange?: (size: number) => void;
  /** 两个面板。 */
  children: React.ReactNode;
  className?: string;
  handleLabel?: string;
}

const readStored = (key: string | undefined, fallback: number) => {
  if (!key) return fallback;
  try {
    const raw = window.localStorage.getItem(`uqp.splitter.${key}`);
    const value = raw ? Number(raw) : NaN;
    return Number.isFinite(value) ? value : fallback;
  } catch {
    return fallback;
  }
};

/** 可拖拽分割条，双击复位。 */
export const Splitter: React.FC<SplitterProps> = ({
  direction = 'horizontal',
  initialSize,
  minSize = 120,
  maxSize = 1200,
  storageKey,
  collapsed,
  reverse,
  onSizeChange,
  children,
  className,
  handleLabel = 'Resize',
}) => {
  const [size, setSize] = useState(() => readStored(storageKey, initialSize));
  const [dragging, setDragging] = useState(false);
  const containerRef = useRef<HTMLDivElement | null>(null);
  const [first, second] = React.Children.toArray(children);

  const apply = useCallback(
    (next: number) => {
      const clamped = Math.max(minSize, Math.min(maxSize, next));
      setSize(clamped);
      onSizeChange?.(clamped);
      if (storageKey) {
        try {
          window.localStorage.setItem(`uqp.splitter.${storageKey}`, String(Math.round(clamped)));
        } catch {
          /* 忽略存储失败 */
        }
      }
    },
    [minSize, maxSize, onSizeChange, storageKey],
  );

  useEffect(() => {
    if (!dragging) return;
    const onMove = (e: PointerEvent) => {
      const el = containerRef.current;
      if (!el) return;
      const rect = el.getBoundingClientRect();
      const raw =
        direction === 'horizontal' ? e.clientX - rect.left : e.clientY - rect.top;
      const limit = direction === 'horizontal' ? rect.width : rect.height;
      const next = reverse ? limit - raw : raw;
      apply(next);
    };
    const onUp = () => {
      setDragging(false);
      document.body.style.cursor = '';
      document.body.style.userSelect = '';
    };
    document.body.style.cursor = direction === 'horizontal' ? 'col-resize' : 'row-resize';
    document.body.style.userSelect = 'none';
    window.addEventListener('pointermove', onMove);
    window.addEventListener('pointerup', onUp);
    return () => {
      window.removeEventListener('pointermove', onMove);
      window.removeEventListener('pointerup', onUp);
    };
  }, [dragging, direction, reverse, apply]);

  const firstSize = collapsed ? 0 : size;
  const firstStyle: React.CSSProperties =
    direction === 'horizontal' ? { width: firstSize, flex: 'none' } : { height: firstSize, flex: 'none' };

  return (
    <div
      ref={containerRef}
      className={cx('db-splitter', direction === 'vertical' ? 'db-splitter--vertical' : 'db-splitter--horizontal', className)}
    >
      {firstSize > 0 ? (
        <div className="db-splitter__pane" style={firstStyle}>
          {first}
        </div>
      ) : null}
      {collapsed ? null : (
        <div
          role="separator"
          aria-orientation={direction === 'horizontal' ? 'vertical' : 'horizontal'}
          aria-label={handleLabel}
          tabIndex={-1}
          className={cx('db-splitter__handle', dragging && 'db-splitter__handle--dragging')}
          onPointerDown={(e) => {
            e.preventDefault();
            setDragging(true);
          }}
          onDoubleClick={() => apply(initialSize)}
        />
      )}
      <div className="db-splitter__pane" style={{ flex: '1 1 auto' }}>
        {second}
      </div>
    </div>
  );
};
