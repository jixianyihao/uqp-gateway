import React, { forwardRef, useRef, useState } from 'react';
import { Button as BaseButton } from '@uqp/ui';
import { Icon, type IconName } from '../icons/Icon';
import { Popover, Tooltip, type Align, type Side } from './Overlay';

export type ButtonVariant = 'default' | 'primary' | 'danger' | 'ghost' | 'link';
export type ButtonSize = 'small' | 'medium';

const cx = (...parts: Array<string | false | null | undefined>) => parts.filter(Boolean).join(' ');

export interface ButtonProps extends React.ButtonHTMLAttributes<HTMLButtonElement> {
  variant?: ButtonVariant;
  size?: ButtonSize;
  icon?: IconName;
  iconRight?: IconName;
  loading?: boolean;
  block?: boolean;
  active?: boolean;
}

export const Button = forwardRef<HTMLButtonElement, ButtonProps>(function Button(
  {
    variant = 'default',
    size = 'medium',
    icon,
    iconRight,
    loading,
    block,
    active,
    className,
    children,
    disabled,
    type = 'button',
    ...rest
  },
  ref,
) {
  const iconOnly = !children && Boolean(icon || iconRight || loading);
  return (
    <BaseButton
      ref={ref}
      type={type}
      loading={loading}
      disabled={disabled}
      className={cx(
        'db-btn',
        variant !== 'default' && `db-btn--${variant}`,
        size === 'small' && 'db-btn--small',
        block && 'db-btn--block',
        active && 'db-btn--active',
        loading && 'db-btn--loading',
        iconOnly && 'db-btn--icon-only',
        className,
      )}
      {...rest}
    >
      {!loading && icon ? <Icon name={icon} /> : null}
      {children}
      {iconRight ? <Icon name={iconRight} /> : null}
    </BaseButton>
  );
});

export interface IconButtonProps extends React.ButtonHTMLAttributes<HTMLButtonElement> {
  icon: IconName;
  /** 无障碍名称，同时作为悬停提示。 */
  label: string;
  /** 提示里追加的快捷键文本。 */
  shortcut?: string;
  size?: ButtonSize;
  active?: boolean;
  tooltipSide?: Side;
  /** 不渲染悬停提示，只保留 aria-label。 */
  noTooltip?: boolean;
  iconSize?: number;
}

export const IconButton = forwardRef<HTMLButtonElement, IconButtonProps>(function IconButton(
  { icon, label, shortcut, size = 'medium', active, tooltipSide = 'bottom', noTooltip, iconSize, className, ...rest },
  ref,
) {
  const button = (
    <button
      ref={ref}
      type="button"
      aria-label={label}
      aria-pressed={active ? true : undefined}
      className={cx('db-action', size === 'small' && 'db-action--small', active && 'db-action--selected', className)}
      {...rest}
    >
      <Icon name={icon} size={iconSize} />
    </button>
  );
  if (noTooltip) return button;
  return (
    <Tooltip
      side={tooltipSide}
      content={
        shortcut ? (
          <>
            {label}
            <span className="db-tooltip__kbd">{shortcut}</span>
          </>
        ) : (
          label
        )
      }
    >
      {button}
    </Tooltip>
  );
});

export interface SplitButtonProps {
  label: React.ReactNode;
  icon?: IconName;
  onClick?: () => void;
  /** 下拉菜单内容（一般是 <Menu>）。 */
  menu: React.ReactNode;
  disabled?: boolean;
  loading?: boolean;
  size?: ButtonSize;
  variant?: ButtonVariant;
  align?: Align;
  menuClassName?: string;
  ariaLabel?: string;
}

export const SplitButton: React.FC<SplitButtonProps> = ({
  label,
  icon,
  onClick,
  menu,
  disabled,
  loading,
  size = 'medium',
  variant = 'default',
  align = 'end',
  menuClassName,
  ariaLabel,
}) => {
  const [open, setOpen] = useState(false);
  const caretRef = useRef<HTMLButtonElement | null>(null);
  return (
    <div className="db-split-btn">
      <Button variant={variant} size={size} icon={icon} onClick={onClick} disabled={disabled} loading={loading}>
        {label}
      </Button>
      <Button
        ref={caretRef}
        variant={variant}
        size={size}
        className="db-btn--icon-only"
        aria-label={ariaLabel ?? '更多操作'}
        aria-haspopup="menu"
        aria-expanded={open}
        disabled={disabled}
        onClick={() => setOpen((v) => !v)}
      >
        <Icon name="chevron-down" />
      </Button>
      <Popover open={open} anchor={caretRef.current} side="bottom" align={align} offset={4} className={menuClassName}>
        <div onClick={() => setOpen(false)}>{menu}</div>
      </Popover>
    </div>
  );
};
