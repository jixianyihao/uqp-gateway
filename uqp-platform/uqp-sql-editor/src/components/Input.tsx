import React, { forwardRef, useId } from 'react';
import { Icon, type IconName } from '../icons/Icon';

const cx = (...parts: Array<string | false | null | undefined>) => parts.filter(Boolean).join(' ');

export interface InputProps extends Omit<React.InputHTMLAttributes<HTMLInputElement>, 'size' | 'prefix'> {
  size?: 'small' | 'medium';
  icon?: IconName;
  /** 右侧操作区（清除按钮等）。 */
  suffix?: React.ReactNode;
  invalid?: boolean;
}

export const Input = forwardRef<HTMLInputElement, InputProps>(function Input(
  { size = 'medium', icon, suffix, invalid, className, ...rest },
  ref,
) {
  return (
    <div className="db-input-wrap">
      {icon ? (
        <span className="db-input-wrap__icon">
          <Icon name={icon} />
        </span>
      ) : null}
      <input
        ref={ref}
        className={cx(
          'db-input',
          size === 'small' && 'db-input--small',
          icon && 'db-input--icon-left',
          Boolean(suffix) && 'db-input--icon-right',
          invalid && 'db-input--invalid',
          className,
        )}
        {...rest}
      />
      {suffix ? <span className="db-input-wrap__suffix">{suffix}</span> : null}
    </div>
  );
});

export interface SearchInputProps extends Omit<InputProps, 'icon' | 'suffix' | 'onChange'> {
  value: string;
  onChange: (value: string) => void;
  /** 右侧快捷键提示，例如 Ctrl+P。 */
  shortcut?: string;
  onClear?: () => void;
}

export const SearchInput: React.FC<SearchInputProps> = ({ value, onChange, shortcut, onClear, ...rest }) => (
  <Input
    icon="search"
    value={value}
    onChange={(e) => onChange(e.target.value)}
    suffix={
      value ? (
        <button
          type="button"
          className="db-action db-action--small"
          aria-label="Clear search"
          onClick={() => {
            onChange('');
            onClear?.();
          }}
        >
          <Icon name="close" size={14} />
        </button>
      ) : shortcut ? (
        <span className="db-kbd" style={{ marginRight: 6 }}>
          {shortcut}
        </span>
      ) : undefined
    }
    {...rest}
  />
);

export interface TextareaProps extends React.TextareaHTMLAttributes<HTMLTextAreaElement> {
  mono?: boolean;
}

export const Textarea = forwardRef<HTMLTextAreaElement, TextareaProps>(function Textarea(
  { mono, className, ...rest },
  ref,
) {
  return <textarea ref={ref} className={cx('db-textarea', mono && 'db-textarea--mono', className)} {...rest} />;
});

export interface SelectOption {
  value: string;
  label: string;
  disabled?: boolean;
}

export interface SelectProps extends Omit<React.SelectHTMLAttributes<HTMLSelectElement>, 'size' | 'onChange'> {
  options: SelectOption[];
  size?: 'small' | 'medium';
  placeholder?: string;
  onChange?: (value: string) => void;
}

export const Select: React.FC<SelectProps> = ({ options, size = 'medium', placeholder, onChange, className, ...rest }) => (
  <div className="db-select-wrap">
    <select
      className={cx('db-select', size === 'small' && 'db-select--small', className)}
      onChange={(e) => onChange?.(e.target.value)}
      {...rest}
    >
      {placeholder ? (
        <option value="" disabled>
          {placeholder}
        </option>
      ) : null}
      {options.map((o) => (
        <option key={o.value} value={o.value} disabled={o.disabled}>
          {o.label}
        </option>
      ))}
    </select>
    <span className="db-select-wrap__chevron">
      <Icon name="chevron-down" />
    </span>
  </div>
);

export interface CheckboxProps {
  checked: boolean;
  onChange: (checked: boolean) => void;
  label?: React.ReactNode;
  disabled?: boolean;
  indeterminate?: boolean;
  className?: string;
  ariaLabel?: string;
}

export const Checkbox: React.FC<CheckboxProps> = ({
  checked,
  onChange,
  label,
  disabled,
  indeterminate,
  className,
  ariaLabel,
}) => {
  const id = useId();
  const boxState = indeterminate ? 'db-checkbox__box--indeterminate' : checked ? 'db-checkbox__box--checked' : undefined;
  return (
    <label htmlFor={id} className={cx('db-checkbox', disabled && 'db-checkbox--disabled', className)}>
      <input
        id={id}
        type="checkbox"
        className="db-checkbox__input"
        checked={checked}
        disabled={disabled}
        aria-label={ariaLabel}
        onChange={(e) => onChange(e.target.checked)}
      />
      <span className={cx('db-checkbox__box', boxState)}>
        {indeterminate ? <Icon name="minus" size={12} strokeWidth={2} /> : checked ? <Icon name="check" size={12} strokeWidth={2} /> : null}
      </span>
      {label ? <span>{label}</span> : null}
    </label>
  );
};

export interface RadioProps {
  checked: boolean;
  onChange: () => void;
  label?: React.ReactNode;
  disabled?: boolean;
  name?: string;
  className?: string;
}

export const Radio: React.FC<RadioProps> = ({ checked, onChange, label, disabled, name, className }) => {
  const id = useId();
  return (
    <label htmlFor={id} className={cx('db-radio', checked && 'db-radio--checked', className)}>
      <input
        id={id}
        type="radio"
        name={name}
        className="db-checkbox__input"
        checked={checked}
        disabled={disabled}
        onChange={onChange}
      />
      <span className="db-radio__dot" />
      {label ? <span>{label}</span> : null}
    </label>
  );
};

export interface SwitchProps {
  checked: boolean;
  onChange: (checked: boolean) => void;
  label?: React.ReactNode;
  disabled?: boolean;
  ariaLabel?: string;
  className?: string;
}

export const Switch: React.FC<SwitchProps> = ({ checked, onChange, label, disabled, ariaLabel, className }) => (
  <span
    role="switch"
    tabIndex={disabled ? -1 : 0}
    aria-checked={checked}
    aria-label={ariaLabel}
    aria-disabled={disabled ? true : undefined}
    className={cx('db-switch-row', className)}
    onClick={() => !disabled && onChange(!checked)}
    onKeyDown={(e) => {
      if (disabled) return;
      if (e.key === 'Enter' || e.key === ' ') {
        e.preventDefault();
        onChange(!checked);
      }
    }}
  >
    <span className={cx('db-switch', checked && 'db-switch--on', disabled && 'db-switch--disabled')}>
      <span className="db-switch__thumb" />
    </span>
    {label ? <span>{label}</span> : null}
  </span>
);

export interface FieldProps {
  label?: React.ReactNode;
  hint?: React.ReactNode;
  error?: React.ReactNode;
  required?: boolean;
  children: React.ReactNode;
  className?: string;
}

export const Field: React.FC<FieldProps> = ({ label, hint, error, required, children, className }) => (
  <div className={cx('db-field', className)}>
    {label ? (
      <div className="db-field__label">
        {label}
        {required ? <span style={{ color: 'var(--db-danger-text)' }}> *</span> : null}
      </div>
    ) : null}
    {children}
    {error ? <div className="db-field__error">{error}</div> : hint ? <div className="db-field__hint">{hint}</div> : null}
  </div>
);
