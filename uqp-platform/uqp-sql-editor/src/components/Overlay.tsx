import React, { createContext, useCallback, useContext, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import { createPortal } from 'react-dom';

/** 把内容渲染到 body，避免被父级 overflow 裁剪。 */
export const Portal: React.FC<{ children: React.ReactNode; container?: Element | null }> = ({
  children,
  container,
}) => createPortal(children, container ?? document.body);

export type Side = 'top' | 'bottom' | 'left' | 'right';
export type Align = 'start' | 'center' | 'end';

export interface AnchorOptions {
  side?: Side;
  align?: Align;
  offset?: number;
}

interface Box {
  width: number;
  height: number;
}

const MARGIN = 8;

/** 计算浮层坐标：先按期望方向摆放，空间不足时翻转，最后夹在视口内。 */
export function computePosition(
  anchor: DOMRect,
  panel: Box,
  opts: AnchorOptions = {},
  viewport: Box = { width: window.innerWidth, height: window.innerHeight },
): { top: number; left: number } {
  const side = opts.side ?? 'bottom';
  const align = opts.align ?? 'start';
  const offset = opts.offset ?? 4;
  let top = 0;
  let left = 0;

  if (side === 'bottom' || side === 'top') {
    top = side === 'bottom' ? anchor.bottom + offset : anchor.top - offset - panel.height;
    left =
      align === 'start'
        ? anchor.left
        : align === 'end'
          ? anchor.right - panel.width
          : anchor.left + anchor.width / 2 - panel.width / 2;
    if (side === 'bottom' && top + panel.height > viewport.height - MARGIN && anchor.top - offset - panel.height > MARGIN) {
      top = anchor.top - offset - panel.height;
    }
    if (side === 'top' && top < MARGIN && anchor.bottom + offset + panel.height < viewport.height - MARGIN) {
      top = anchor.bottom + offset;
    }
  } else {
    left = side === 'right' ? anchor.right + offset : anchor.left - offset - panel.width;
    top =
      align === 'start'
        ? anchor.top
        : align === 'end'
          ? anchor.bottom - panel.height
          : anchor.top + anchor.height / 2 - panel.height / 2;
    if (side === 'right' && left + panel.width > viewport.width - MARGIN && anchor.left - offset - panel.width > MARGIN) {
      left = anchor.left - offset - panel.width;
    }
    if (side === 'left' && left < MARGIN && anchor.right + offset + panel.width < viewport.width - MARGIN) {
      left = anchor.right + offset;
    }
  }

  left = Math.max(MARGIN, Math.min(left, viewport.width - panel.width - MARGIN));
  top = Math.max(MARGIN, Math.min(top, viewport.height - panel.height - MARGIN));
  return { top: Math.round(top), left: Math.round(left) };
}

interface PopoverParentValue {
  /** 子浮层把自己的根节点登记到父浮层：父浮层把其中的点击视为内部点击。 */
  registerChild: (node: HTMLElement) => () => void;
}
const PopoverParentContext = createContext<PopoverParentValue | null>(null);

export interface PopoverProps {
  open: boolean;
  anchor: Element | null;
  onClose?: () => void;
  side?: Side;
  align?: Align;
  offset?: number;
  /** 浮层宽度跟随锚点。 */
  matchWidth?: boolean;
  className?: string;
  role?: string;
  children: React.ReactNode;
  /** 点击外部时关闭，默认 true。 */
  closeOnOutside?: boolean;
  /** 按 Escape 时关闭，默认 true。 */
  closeOnEscape?: boolean;
  /** 这些元素视为「内部」，点击它们不会关闭。 */
  ignore?: Array<Element | null | undefined>;
  zIndex?: number;
  /** 传给浮层根节点的 ref。 */
  panelRef?: React.Ref<HTMLDivElement>;
}

/** 锚定浮层：用于下拉菜单、选择器、提示等。 */
export const Popover: React.FC<PopoverProps> = ({
  open,
  anchor,
  onClose,
  side = 'bottom',
  align = 'start',
  offset = 4,
  matchWidth = false,
  className,
  role,
  children,
  closeOnOutside = true,
  closeOnEscape = true,
  ignore,
  zIndex = 1000,
  panelRef,
}) => {
  const localRef = useRef<HTMLDivElement | null>(null);
  const parent = useContext(PopoverParentContext);
  const [childNodes, setChildNodes] = useState<HTMLElement[]>([]);
  const registerChild = useCallback((node: HTMLElement) => {
    setChildNodes((prev) => (prev.includes(node) ? prev : [...prev, node]));
    return () => setChildNodes((prev) => prev.filter((item) => item !== node));
  }, []);
  const parentValue = useMemo(() => ({ registerChild }), [registerChild]);
  const setRefs = useCallback(
    (node: HTMLDivElement | null) => {
      localRef.current = node;
      if (typeof panelRef === 'function') panelRef(node);
      else if (panelRef) (panelRef as React.MutableRefObject<HTMLDivElement | null>).current = node;
    },
    [panelRef],
  );
  const [pos, setPos] = useState<{ top: number; left: number; width?: number }>({ top: -9999, left: -9999 });

  const reposition = useCallback(() => {
    const panel = localRef.current;
    if (!anchor || !panel) return;
    const rect = anchor.getBoundingClientRect();
    const next = computePosition(rect, { width: panel.offsetWidth, height: panel.offsetHeight }, { side, align, offset });
    setPos({ top: next.top, left: next.left, width: matchWidth ? rect.width : undefined });
  }, [anchor, side, align, offset, matchWidth]);

  useLayoutEffect(() => {
    if (!open) return;
    reposition();
    const onScrollOrResize = () => reposition();
    window.addEventListener('resize', onScrollOrResize);
    window.addEventListener('scroll', onScrollOrResize, true);
    // 内容尺寸变化（例如异步加载的列表）后重新定位
    let ro: ResizeObserver | null = null;
    if (typeof ResizeObserver !== 'undefined' && localRef.current) {
      ro = new ResizeObserver(() => reposition());
      ro.observe(localRef.current);
    }
    return () => {
      window.removeEventListener('resize', onScrollOrResize);
      window.removeEventListener('scroll', onScrollOrResize, true);
      ro?.disconnect();
    };
  }, [open, reposition, children]);

  useEffect(() => {
    if (!open || !parent) return;
    const node = localRef.current;
    if (!node) return;
    return parent.registerChild(node);
  }, [open, parent]);

  useEffect(() => {
    if (!open) return;
    const onPointerDown = (e: PointerEvent) => {
      if (!closeOnOutside) return;
      const target = e.target as Node | null;
      if (!target) return;
      if (localRef.current?.contains(target)) return;
      if (anchor?.contains(target)) return;
      if (ignore?.some((el) => el?.contains(target))) return;
      // 子浮层（二级菜单等）通过 portal 渲染在 body 上，不在当前节点里
      if (childNodes.some((el) => el.contains(target))) return;
      onClose?.();
    };
    const onKeyDown = (e: KeyboardEvent) => {
      if (closeOnEscape && e.key === 'Escape') {
        e.stopPropagation();
        onClose?.();
      }
    };
    document.addEventListener('pointerdown', onPointerDown, true);
    document.addEventListener('keydown', onKeyDown, true);
    return () => {
      document.removeEventListener('pointerdown', onPointerDown, true);
      document.removeEventListener('keydown', onKeyDown, true);
    };
  }, [open, closeOnOutside, closeOnEscape, anchor, ignore, onClose, childNodes]);

  if (!open) return null;

  return (
    <Portal>
      <div
        ref={setRefs}
        role={role}
        className={className ? `db-popover ${className}` : 'db-popover'}
        style={{
          position: 'fixed',
          top: pos.top,
          left: pos.left,
          width: pos.width,
          zIndex,
          visibility: pos.top === -9999 ? 'hidden' : 'visible',
        }}
      >
        <PopoverParentContext.Provider value={parentValue}>{children}</PopoverParentContext.Provider>
      </div>
    </Portal>
  );
};

export interface TooltipProps {
  content: React.ReactNode;
  side?: Side;
  delay?: number;
  disabled?: boolean;
  children: React.ReactNode;
}

/** 悬停提示。内容为空时不渲染。 */
export const Tooltip: React.FC<TooltipProps> = ({ content, side = 'bottom', delay = 350, disabled, children }) => {
  const anchorRef = useRef<HTMLSpanElement | null>(null);
  const timer = useRef<number | null>(null);
  const [open, setOpen] = useState(false);

  const show = () => {
    if (disabled || !content) return;
    if (timer.current) window.clearTimeout(timer.current);
    timer.current = window.setTimeout(() => setOpen(true), delay);
  };
  const hide = () => {
    if (timer.current) window.clearTimeout(timer.current);
    setOpen(false);
  };
  useEffect(() => () => { if (timer.current) window.clearTimeout(timer.current); }, []);

  const empty = useMemo(() => content === null || content === undefined || content === '', [content]);

  return (
    <span
      ref={anchorRef}
      className="db-tooltip-anchor"
      onMouseEnter={show}
      onMouseLeave={hide}
      onFocus={show}
      onBlur={hide}
      onPointerDown={hide}
    >
      {children}
      <Popover
        open={open && !empty}
        anchor={anchorRef.current}
        side={side}
        align="center"
        offset={6}
        className="db-tooltip"
        role="tooltip"
        closeOnOutside={false}
        closeOnEscape={false}
        zIndex={2000}
      >
        {content}
      </Popover>
    </span>
  );
};
