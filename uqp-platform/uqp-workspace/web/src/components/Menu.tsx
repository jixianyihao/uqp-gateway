import React, { createContext, useCallback, useContext, useEffect, useRef, useState } from 'react';
import { Icon, type IconName } from '../icons/Icon';
import { Popover, type Align, type Side } from './Overlay';

const cx = (...parts: Array<string | false | null | undefined>) => parts.filter(Boolean).join(' ');

interface MenuContextValue {
  close: () => void;
  /** 子项角色：`menu` → `menuitem`，`listbox` → `option`。 */
  itemRole: 'menuitem' | 'option';
  /** 打开时是否把焦点移进菜单容器（点击触发器打开时为 true，悬停展开的二级菜单为 false）。 */
  autoFocus: boolean;
}
const MenuContext = createContext<MenuContextValue>({
  close: () => undefined,
  itemRole: 'menuitem',
  autoFocus: false,
});

const MENU_ITEM_SELECTOR =
  '[role="menuitem"]:not([aria-disabled="true"]),[role="option"]:not([aria-disabled="true"])';

function moveFocus(container: HTMLElement, delta: number | 'home' | 'end') {
  const items = Array.from(container.querySelectorAll<HTMLElement>(MENU_ITEM_SELECTOR)).filter(
    (el) => el.offsetParent !== null,
  );
  if (!items.length) return;
  const current = items.indexOf(document.activeElement as HTMLElement);
  let next: number;
  if (delta === 'home') next = 0;
  else if (delta === 'end') next = items.length - 1;
  else next = current < 0 ? (delta > 0 ? 0 : items.length - 1) : (current + delta + items.length) % items.length;
  items[next]?.focus();
}

export interface MenuProps extends React.HTMLAttributes<HTMLDivElement> {
  children: React.ReactNode;
  /** 弹出层角色：过滤片用 `listbox`（与原版一致），普通菜单用 `menu`。 */
  popupRole?: 'menu' | 'listbox';
}

/** 菜单容器：负责上下键/Home/End 导航。 */
export const Menu: React.FC<MenuProps> = ({ children, className, onKeyDown, popupRole = 'menu', ...rest }) => {
  const ref = useRef<HTMLDivElement | null>(null);
  const parent = useContext(MenuContext);
  const itemRole = popupRole === 'listbox' ? 'option' : 'menuitem';
  const { autoFocus } = parent;

  // 打开后把焦点移进容器，方向键 / Home / End 才能在子项间移动。
  // 菜单里带输入框时保持原有行为（不抢焦点），悬停展开的二级菜单也不抢焦点。
  // 浮层首帧还没定位（Popover 用 visibility: hidden 占位），所以等下一帧再移动焦点。
  useEffect(() => {
    if (!autoFocus) return;
    const el = ref.current;
    if (!el || el.contains(document.activeElement)) return;
    if (el.querySelector('input, textarea, select')) return;
    const frame = window.requestAnimationFrame(() => {
      if (el.isConnected) el.focus({ preventScroll: true });
    });
    return () => window.cancelAnimationFrame(frame);
  }, [autoFocus]);

  const handleKeyDown = (e: React.KeyboardEvent<HTMLDivElement>) => {
    onKeyDown?.(e);
    const el = ref.current;
    if (!el) return;
    if (e.key === 'ArrowDown') {
      e.preventDefault();
      moveFocus(el, 1);
    } else if (e.key === 'ArrowUp') {
      e.preventDefault();
      moveFocus(el, -1);
    } else if (e.key === 'Home') {
      e.preventDefault();
      moveFocus(el, 'home');
    } else if (e.key === 'End') {
      e.preventDefault();
      moveFocus(el, 'end');
    }
  };
  return (
    <MenuContext.Provider value={{ close: parent.close, itemRole, autoFocus }}>
      <div
        ref={ref}
        role={popupRole}
        tabIndex={-1}
        className={cx('db-menu', className)}
        onKeyDown={handleKeyDown}
        {...rest}
      >
        {children}
      </div>
    </MenuContext.Provider>
  );
};

export interface MenuItemProps extends Omit<React.HTMLAttributes<HTMLDivElement>, 'onSelect'> {
  icon?: IconName;
  label?: React.ReactNode;
  description?: React.ReactNode;
  /** 右侧次要信息（类型、大小等）。 */
  meta?: React.ReactNode;
  shortcut?: string;
  checked?: boolean;
  /** 左侧保留勾选位。 */
  checkable?: boolean;
  disabled?: boolean;
  danger?: boolean;
  selected?: boolean;
  trailingIcon?: IconName;
  onSelect?: () => void;
  /** 选中后是否关闭所在菜单，默认 true。 */
  closeOnSelect?: boolean;
}

export const MenuItem: React.FC<MenuItemProps> = ({
  icon,
  label,
  description,
  meta,
  shortcut,
  checked,
  checkable,
  disabled,
  danger,
  selected,
  trailingIcon,
  onSelect,
  closeOnSelect = true,
  className,
  children,
  onClick,
  onKeyDown,
  ...rest
}) => {
  const { close, itemRole } = useContext(MenuContext);
  const activate = () => {
    if (disabled) return;
    onSelect?.();
    if (closeOnSelect) close();
  };
  const isOption = itemRole === 'option';
  return (
    <div
      role={itemRole}
      tabIndex={disabled ? -1 : 0}
      aria-disabled={disabled ? true : undefined}
      aria-checked={isOption ? undefined : checked === undefined ? undefined : checked}
      aria-selected={isOption ? (checked ?? selected ?? false) : undefined}
      className={cx(
        'db-menu__item',
        danger && 'db-menu__item--danger',
        selected && 'db-menu__item--selected',
        className,
      )}
      onClick={(e) => {
        onClick?.(e);
        activate();
      }}
      onKeyDown={(e) => {
        onKeyDown?.(e);
        if (e.key === 'Enter' || e.key === ' ') {
          e.preventDefault();
          activate();
        }
      }}
      {...rest}
    >
      {(checkable || checked !== undefined) && (
        <span className="db-menu__check">{checked ? <Icon name="check" /> : null}</span>
      )}
      {icon ? <Icon name={icon} /> : null}
      {description ? (
        <span className="db-menu__label">
          <div>{label}</div>
          <div className="db-menu__desc">{description}</div>
        </span>
      ) : (
        <span className="db-menu__label">{label ?? children}</span>
      )}
      {meta ? <span className="db-menu__meta">{meta}</span> : null}
      {shortcut ? <span className="db-menu__meta">{shortcut}</span> : null}
      {trailingIcon ? <Icon name={trailingIcon} /> : null}
    </div>
  );
};

export const MenuSeparator: React.FC = () => <div role="separator" className="db-menu__separator" />;

export const MenuSection: React.FC<{ children: React.ReactNode }> = ({ children }) => (
  <div className="db-menu__section">{children}</div>
);

export interface SubMenuProps {
  label: React.ReactNode;
  icon?: IconName;
  disabled?: boolean;
  children: React.ReactNode;
  menuClassName?: string;
}

/** 二级菜单：悬停或点击展开到右侧。 */
export const SubMenu: React.FC<SubMenuProps> = ({ label, icon, disabled, children, menuClassName }) => {
  const [open, setOpen] = useState(false);
  const itemRef = useRef<HTMLDivElement | null>(null);
  const timer = useRef<number | null>(null);
  const clear = () => {
    if (timer.current) window.clearTimeout(timer.current);
    timer.current = null;
  };
  const openSoon = () => {
    clear();
    timer.current = window.setTimeout(() => setOpen(true), 120);
  };
  const closeSoon = () => {
    clear();
    timer.current = window.setTimeout(() => setOpen(false), 180);
  };
  useEffect(() => clear, []);
  const { close } = useContext(MenuContext);
  useEffect(() => {
    if (!open) return;
    // 父菜单关闭时一并收起
    return () => undefined;
  }, [open]);

  return (
    <>
      <div
        ref={itemRef}
        role="menuitem"
        tabIndex={disabled ? -1 : 0}
        aria-disabled={disabled ? true : undefined}
        aria-haspopup="menu"
        aria-expanded={open}
        className={cx('db-menu__item', 'db-menu__item--sub', open && 'db-menu__item--active')}
        onMouseEnter={() => !disabled && openSoon()}
        onMouseLeave={closeSoon}
        onClick={() => !disabled && setOpen((v) => !v)}
        onKeyDown={(e) => {
          if (disabled) return;
          if (e.key === 'Enter' || e.key === ' ' || e.key === 'ArrowRight') {
            e.preventDefault();
            e.stopPropagation();
            setOpen(true);
          }
        }}
      >
        {icon ? <Icon name={icon} /> : null}
        <span className="db-menu__label">{label}</span>
        <Icon name="chevron-right" />
      </div>
      <Popover
        open={open && !disabled}
        anchor={itemRef.current}
        side="right"
        align="start"
        offset={2}
        className={menuClassName}
        closeOnEscape={false}
        onClose={() => setOpen(false)}
      >
        <div onMouseEnter={clear} onMouseLeave={closeSoon}>
          <MenuContext.Provider value={{ close: () => { setOpen(false); close(); }, itemRole: 'menuitem', autoFocus: false }}>
            {children}
          </MenuContext.Provider>
        </div>
      </Popover>
    </>
  );
};

export interface DropdownProps {
  /** 触发器：会收到 aria-expanded / aria-haspopup。 */
  trigger: (props: { 'aria-expanded': boolean; 'aria-haspopup': 'menu' | 'listbox' }) => React.ReactNode;
  children: React.ReactNode;
  side?: Side;
  align?: Align;
  offset?: number;
  menuClassName?: string;
  matchWidth?: boolean;
  /** 受控开关。 */
  open?: boolean;
  onOpenChange?: (open: boolean) => void;
  disabled?: boolean;
  className?: string;
  /** 点击触发器外部关闭时的回调（受控模式下由外部处理）。 */
  onClose?: () => void;
  /** 触发器 `aria-haspopup` 的取值：过滤片用 `listbox`，其余用 `menu`。 */
  popupRole?: 'menu' | 'listbox';
}

/** 下拉菜单：点击触发器开合，点击外部或 Escape 关闭。 */
export const Dropdown: React.FC<DropdownProps> = ({
  trigger,
  children,
  side = 'bottom',
  align = 'start',
  offset = 4,
  menuClassName,
  matchWidth,
  open: openProp,
  onOpenChange,
  disabled,
  className,
  onClose,
  popupRole = 'menu',
}) => {
  const [internalOpen, setInternalOpen] = useState(false);
  const controlled = openProp !== undefined;
  const open = controlled ? openProp : internalOpen;
  const anchorRef = useRef<HTMLSpanElement | null>(null);

  const setOpen = useCallback(
    (next: boolean) => {
      if (controlled) onOpenChange?.(next);
      else setInternalOpen(next);
    },
    [controlled, onOpenChange],
  );
  const close = useCallback(() => {
    setOpen(false);
    onClose?.();
  }, [setOpen, onClose]);

  return (
    <>
      <span
        ref={anchorRef}
        className={cx('db-dropdown-anchor', className)}
        style={{ display: 'inline-flex', cursor: disabled ? 'not-allowed' : undefined }}
        onClick={() => !disabled && setOpen(!open)}
      >
        {trigger({ 'aria-expanded': open, 'aria-haspopup': popupRole })}
      </span>
      <Popover
        open={open && !disabled}
        anchor={anchorRef.current}
        side={side}
        align={align}
        offset={offset}
        matchWidth={matchWidth}
        className={menuClassName}
        onClose={close}
      >
        <MenuContext.Provider value={{ close, itemRole: 'menuitem', autoFocus: true }}>{children}</MenuContext.Provider>
      </Popover>
    </>
  );
};
