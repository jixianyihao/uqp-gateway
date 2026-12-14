import React, { createContext, useCallback, useContext, useId, useRef, useState } from 'react';
import { ApiError } from '../api/client';
import { effect, toast, type SheetContext } from '../store/appStore';
import { Btn } from './Primitives';
import { Tip } from './Tip';

export const FormDirtyContext = createContext<(() => void) | null>(null);

export function useFormDirty(): (() => void) | null {
  return useContext(FormDirtyContext);
}

export interface SelectOption {
  value: string;
  label: string;
  disabled?: boolean;
  title?: string;
  why?: string;
}

/* ---------------- 字段外壳 ---------------- */

export interface FieldProps {
  label?: string;
  labelPrefix?: string;
  htmlFor?: string;
  required?: boolean;
  tipKey?: string;
  hint?: React.ReactNode;
  error?: string | null;
  className?: string;
  labelClass?: string;
  name?: string;
  children: React.ReactNode;
}

const FieldContext = createContext<Pick<FieldProps, 'htmlFor' | 'required' | 'error'> | null>(null);

export const Field: React.FC<FieldProps> = ({
  label,
  labelPrefix,
  htmlFor,
  required,
  tipKey,
  hint,
  error,
  className,
  labelClass,
  name,
  children,
}) => (
  <div className={['field', error ? 'has-error' : null, className].filter(Boolean).join(' ')} data-field={name || undefined}>
    {label ? (
      <div className={['field-label', labelClass].filter(Boolean).join(' ')}>
        {htmlFor ? (
          <label htmlFor={htmlFor}>
            {labelPrefix ? <span className="gf-prefix">{`${labelPrefix} · `}</span> : null}
            {label}
          </label>
        ) : (
          <span>
            {labelPrefix ? <span className="gf-prefix">{`${labelPrefix} · `}</span> : null}
            {label}
          </span>
        )}
        {required ? (
          <span className="req" aria-hidden="true">
            *
          </span>
        ) : null}
        {tipKey ? <Tip helpKey={tipKey} label={`${label}说明`} /> : null}
      </div>
    ) : null}
    <FieldContext.Provider value={{ htmlFor, required, error }}>{children}</FieldContext.Provider>
    {hint ? <p className="field-hint">{hint}</p> : null}
    {error ? <p className="field-error" id={htmlFor ? `${htmlFor}-error` : undefined}>{error}</p> : null}
  </div>
);

export const FormSection: React.FC<{ title: string; tipKey?: string; desc?: string }> = ({ title, tipKey, desc }) => (
  <div className="form-section">
    <h3 className="form-section-title">
      {title}
      {tipKey ? <Tip helpKey={tipKey} label={`${title}说明`} /> : null}
    </h3>
    {desc ? <p className="form-section-desc">{desc}</p> : null}
  </div>
);

export const FormErrorBanner: React.FC<{ message?: string | null }> = ({ message }) =>
  message ? (
    <div className="form-error" role="alert">
      {message}
    </div>
  ) : null;

/* ---------------- 数字输入（留空=null，未改保持原值） ---------------- */

export function parseNumText(text: string, integer = true): number | null {
  const s = text.trim().replace(/[,，]/g, '');
  if (!s) return null;
  if (!(integer ? /^\d+$/ : /^\d+(\.\d+)?$/).test(s)) return Number.NaN;
  return Number(s);
}

export function validateNum(
  v: number | null,
  opts: { integer?: boolean; min?: number; max?: number; required?: boolean } = {},
): string | null {
  if (v === null || v === undefined) return opts.required ? '请填写这一项。' : null;
  if (Number.isNaN(v)) return opts.integer === false ? '请填写数字。' : '请填写整数。';
  if (opts.min !== undefined && v < opts.min) return `不能小于 ${opts.min}。`;
  if (opts.max !== undefined && v > opts.max) return `不能大于 ${opts.max}。`;
  return null;
}

export const NumberInput: React.FC<{
  id?: string;
  value: string;
  onChange: (raw: string) => void;
  placeholder?: string;
  integer?: boolean;
  suffix?: string;
  disabled?: boolean;
  ariaLabel?: string;
}> = ({ id, value, onChange, placeholder = '不限', integer = true, suffix, disabled, ariaLabel }) => {
  const context = useContext(FieldContext);
  const field = id && id === context?.htmlFor ? context : null;
  const input = (
    <input
      id={id}
      type="text"
      className="input input-num"
      inputMode={integer ? 'numeric' : 'decimal'}
      placeholder={placeholder}
      autoComplete="off"
      value={value}
      disabled={disabled}
      aria-label={ariaLabel}
      aria-required={field?.required}
      aria-invalid={field?.error ? true : undefined}
      aria-describedby={field?.error ? `${id}-error` : undefined}
      onChange={(e) => onChange(e.target.value)}
    />
  );
  if (!suffix) return input;
  return (
    <span className="compound">
      {input}
      <span className="suffix">{suffix}</span>
    </span>
  );
};

/* ---------------- 时长输入（秒为单位） ---------------- */

export type DurationUnit = 's' | 'm' | 'h' | 'd';
const DUR_UNITS: Record<DurationUnit, [number, string]> = {
  s: [1, '秒'],
  m: [60, '分钟'],
  h: [3600, '小时'],
  d: [86400, '天'],
};

export interface DurationState {
  text: string;
  unit: DurationUnit;
  original: number | null;
  touched: boolean;
}

export function initDurationState(
  value: number | null | undefined,
  units: DurationUnit[] = ['s', 'm', 'h'],
  defaultUnit?: DurationUnit,
): DurationState {
  const fallback = defaultUnit || units[units.length - 1];
  if (value === null || value === undefined) {
    return { text: '', unit: fallback, original: null, touched: false };
  }
  const secs = Number(value);
  let unit = units[0];
  for (const u of units) {
    if (secs === 0 ? u === fallback : secs % DUR_UNITS[u][0] === 0) unit = u;
  }
  const text = String(Math.round((secs / DUR_UNITS[unit][0]) * 1000) / 1000);
  return { text, unit, original: secs, touched: false };
}

export function readDurationSeconds(st: DurationState): number | null {
  if (!st.touched) return st.original;
  const s = st.text.trim();
  if (!s) return null;
  if (!/^\d+(\.\d+)?$/.test(s)) return Number.NaN;
  return Math.round(Number(s) * DUR_UNITS[st.unit][0]);
}

export const DurationInput: React.FC<{
  id?: string;
  state: DurationState;
  onChange: (next: DurationState) => void;
  units?: DurationUnit[];
  placeholder?: string;
  presets?: Array<{ label: string; value: number }>;
  disabled?: boolean;
}> = ({ id, state: st, onChange, units = ['s', 'm', 'h'], placeholder = '不限', presets, disabled }) => {
  const markDirty = useFormDirty();
  return (
    <span className="compound">
      <input
        id={id}
        type="text"
        className="input input-num"
        inputMode="decimal"
        placeholder={placeholder}
        autoComplete="off"
        disabled={disabled}
        value={st.text}
        onChange={(e) => onChange({ ...st, text: e.target.value, touched: true })}
      />
      <select
        className="input input-unit"
        aria-label="单位"
        disabled={disabled}
        value={st.unit}
        onChange={(e) => onChange({ ...st, unit: e.target.value as DurationUnit, touched: true })}
      >
        {units.map((u) => (
          <option key={u} value={u}>
            {DUR_UNITS[u][1]}
          </option>
        ))}
      </select>
      {presets && presets.length ? (
        <span className="presets">
          {presets.map((p) => (
            <button
              key={p.value}
              type="button"
              className="btn btn-text preset"
              disabled={disabled}
              onClick={() => {
                const init = initDurationState(p.value, units, st.unit);
                onChange({ ...init, touched: true });
                markDirty?.();
              }}
            >
              {p.label}
            </button>
          ))}
        </span>
      ) : null}
    </span>
  );
};

/* ---------------- 字节输入（字节为单位） ---------------- */

export type ByteUnit = 'KiB' | 'MiB' | 'GiB' | 'TiB';
const BYTE_UNITS: ReadonlyArray<[ByteUnit, number]> = [
  ['KiB', 1024],
  ['MiB', 1024 ** 2],
  ['GiB', 1024 ** 3],
  ['TiB', 1024 ** 4],
];
const BYTE_SIZE: Record<ByteUnit, number> = {
  KiB: 1024,
  MiB: 1024 ** 2,
  GiB: 1024 ** 3,
  TiB: 1024 ** 4,
};

export interface ByteState {
  text: string;
  unit: ByteUnit;
  original: number | null;
  touched: boolean;
}

export function initByteState(value: number | null | undefined, defaultUnit: ByteUnit = 'MiB'): ByteState {
  if (value === null || value === undefined) {
    return { text: '', unit: defaultUnit, original: null, touched: false };
  }
  const b = Number(value);
  let unit: ByteUnit | null = null;
  for (const [name, size] of BYTE_UNITS) {
    if (b !== 0 && b % size === 0) unit = name;
  }
  if (!unit) unit = b === 0 ? defaultUnit : 'MiB';
  const text = String(Math.round((b / BYTE_SIZE[unit]) * 1000) / 1000);
  return { text, unit, original: b, touched: false };
}

export function readByteValue(st: ByteState): number | null {
  if (!st.touched) return st.original;
  const s = st.text.trim();
  if (!s) return null;
  if (!/^\d+(\.\d+)?$/.test(s)) return Number.NaN;
  return Math.round(Number(s) * BYTE_SIZE[st.unit]);
}

export const ByteInput: React.FC<{
  id?: string;
  state: ByteState;
  onChange: (next: ByteState) => void;
  placeholder?: string;
  disabled?: boolean;
}> = ({ id, state: st, onChange, placeholder = '不限', disabled }) => (
  <span className="compound">
    <input
      id={id}
      type="text"
      className="input input-num"
      inputMode="decimal"
      placeholder={placeholder}
      autoComplete="off"
      disabled={disabled}
      value={st.text}
      onChange={(e) => onChange({ ...st, text: e.target.value, touched: true })}
    />
    <select
      className="input input-unit"
      aria-label="单位"
      disabled={disabled}
      value={st.unit}
      onChange={(e) => onChange({ ...st, unit: e.target.value as ByteUnit, touched: true })}
    >
      {BYTE_UNITS.map(([name]) => (
        <option key={name} value={name}>
          {name}
        </option>
      ))}
    </select>
  </span>
);

/* ---------------- 单选 / 分段 / 多选 ---------------- */

export const RadioGroup: React.FC<{
  options: ReadonlyArray<SelectOption>;
  value: string;
  onChange: (v: string) => void;
  disabled?: boolean;
}> = ({ options, value, onChange, disabled }) => {
  const name = useId();
  return (
    <div role="radiogroup" className="choices">
      {options.map((o) => {
        const dis = Boolean(disabled || o.disabled);
        return (
          <label key={o.value} className={dis ? 'choice is-disabled' : 'choice'} title={o.title}>
            <input
              type="radio"
              name={name}
              value={o.value}
              checked={o.value === value}
              disabled={dis}
              onChange={() => onChange(o.value)}
            />
            <span>{o.label}</span>
          </label>
        );
      })}
    </div>
  );
};

export const Segmented: React.FC<{
  options: ReadonlyArray<SelectOption>;
  value: string;
  onChange: (v: string) => void;
  label?: string;
}> = ({ options, value, onChange, label }) => {
  const name = useId();
  return (
    <div role="radiogroup" className="segmented" aria-label={label}>
      {options.map((o) => (
        <label key={o.value}>
          <input
            type="radio"
            name={name}
            value={o.value}
            checked={o.value === value}
            onChange={() => onChange(o.value)}
          />
          {o.label}
        </label>
      ))}
    </div>
  );
};

export const CheckboxGroup: React.FC<{
  options: ReadonlyArray<SelectOption>;
  values: ReadonlyArray<string>;
  onChange: (next: string[]) => void;
}> = ({ options, values, onChange }) => (
  <div role="group" className="choices">
    {options.map((o) => {
      const checked = values.includes(o.value);
      return (
        <label key={o.value} className={o.disabled ? 'choice is-disabled' : 'choice'} title={o.why}>
          <input
            type="checkbox"
            value={o.value}
            checked={checked}
            disabled={o.disabled}
            onChange={(e) => {
              if (e.target.checked) onChange([...values, o.value]);
              else onChange(values.filter((v) => v !== o.value));
            }}
          />
          <span>{o.label}</span>
          {o.why ? <span className="sr-only">{o.why}</span> : null}
        </label>
      );
    })}
  </div>
);

/* ---------------- 标签列表输入 ---------------- */

const TAG_SEP = /[\s,，;；、]+/;

export const TagInput: React.FC<{
  id?: string;
  values: string[];
  onChange: (next: string[]) => void;
  placeholder?: string;
  validate?: (tag: string) => string | null;
  normalize?: (tag: string) => string;
  suggestions?: ReadonlyArray<string | { value: string; label?: string }>;
  onError?: (err: string | null) => void;
  ariaLabel?: string;
}> = ({
  id,
  values,
  onChange,
  placeholder = '输入后按回车',
  validate,
  normalize = (s) => s,
  suggestions,
  onError,
  ariaLabel,
}) => {
  const listId = useId();
  const inputRef = useRef<HTMLInputElement>(null);
  const [draft, setDraft] = useState('');
  const markDirty = useFormDirty();

  const commit = (text: string): string | null => {
    if (!text.trim()) return null;
    const next = [...values];
    const bad: string[] = [];
    let err: string | null = null;
    for (const part of text.split(TAG_SEP)) {
      const t = normalize(part.trim());
      if (!t) continue;
      const e = validate ? validate(t) : null;
      if (e) {
        bad.push(part.trim());
        err = err || e;
      } else if (!next.includes(t)) {
        next.push(t);
      }
    }
    const changed = next.length !== values.length;
    setDraft(bad.join(' '));
    onChange(next);
    if (changed) markDirty?.();
    onError?.(err);
    return err;
  };

  return (
    <div
      className="tags"
      onClick={(e) => {
        if (e.target === e.currentTarget) inputRef.current?.focus();
      }}
    >
      <ul className="tag-list">
        {values.map((t) => (
          <li key={t} className="chip">
            <span>{t}</span>
            <button
              type="button"
              className="chip-x"
              aria-label={`移除 ${t}`}
              onClick={() => {
                onChange(values.filter((x) => x !== t));
                markDirty?.();
                inputRef.current?.focus();
              }}
            >
              ×
            </button>
          </li>
        ))}
      </ul>
      <input
        ref={inputRef}
        id={id}
        type="text"
        className="tag-entry"
        placeholder={placeholder}
        autoComplete="off"
        spellCheck={false}
        aria-label={ariaLabel}
        list={suggestions && suggestions.length ? listId : undefined}
        value={draft}
        onChange={(e) => {
          const val = e.target.value;
          setDraft(val);
          if (/[,，;；\n]/.test(val)) commit(val);
        }}
        onKeyDown={(e) => {
          if (e.nativeEvent.isComposing) return;
          if (e.key === 'Enter' || e.key === ',' || e.key === '，' || e.key === ';') {
            e.preventDefault();
            commit(draft);
          } else if (e.key === 'Backspace' && !draft && values.length) {
            onChange(values.slice(0, -1));
            markDirty?.();
          }
        }}
        onBlur={() => {
          if (draft.trim()) commit(draft);
        }}
      />
      {suggestions && suggestions.length ? (
        <datalist id={listId}>
          {suggestions.map((s, i) => {
            const val = typeof s === 'string' ? s : s.value;
            const lbl = typeof s === 'string' ? undefined : s.label;
            return (
              <option key={i} value={val}>
                {lbl}
              </option>
            );
          })}
        </datalist>
      ) : null}
    </div>
  );
};

/* ---------------- 面板/对话框表单通用容器 ---------------- */

export interface FormSheetRemove {
  label: string;
  onClick: () => void;
  disabled?: string | null | false;
}

export interface FormSheetProps {
  sheet: SheetContext;
  kind?: 'panel' | 'modal';
  submitText?: string;
  busyText?: string;
  cancelText?: string;
  doneText?: string | ((result: unknown) => string | null | undefined) | null;
  danger?: boolean;
  closeOnDone?: boolean;
  remove?: FormSheetRemove | null;
  fieldForCode?: Record<string, string>;
  onValidate?: () => { fieldErrors?: Record<string, string | null>; banner?: string | null } | boolean;
  onConfirm?: () => Promise<boolean>;
  onSubmit: () => Promise<unknown>;
  onDirty?: () => void;
  onApiFieldError?: (field: string, message: string) => boolean | void;
  children: React.ReactNode;
}

export const FormSheet: React.FC<FormSheetProps> = ({
  sheet,
  kind = 'panel',
  submitText = '保存',
  busyText,
  cancelText = '取消',
  doneText,
  danger = false,
  closeOnDone = true,
  remove,
  fieldForCode,
  onValidate,
  onConfirm,
  onSubmit,
  onDirty,
  onApiFieldError,
  children,
}) => {
  const formId = useId();
  const formRef = useRef<HTMLFormElement>(null);
  const dirtyRef = useRef(false);
  const sheetRef = useRef(sheet);
  sheetRef.current = sheet;
  const onDirtyRef = useRef(onDirty);
  onDirtyRef.current = onDirty;
  const [busy, setBusy] = useState(false);
  const [banner, setBanner] = useState<string | null>(null);

  const markDirty = useCallback(() => {
    dirtyRef.current = true;
    sheetRef.current.markDirty();
    onDirtyRef.current?.();
  }, []);

  const handleFormActivity = (e: React.FormEvent<HTMLFormElement>) => {
    if ((e.target as HTMLElement | null)?.closest?.('[data-no-dirty="true"]')) return;
    markDirty();
  };

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (busy) return;
    setBanner(null);
    if (onValidate) {
      const vr = onValidate();
      if (vr === false) return;
      if (typeof vr === 'object') {
        if (vr.banner) {
          setBanner(vr.banner);
          return;
        }
        if (vr.fieldErrors && Object.values(vr.fieldErrors).some(Boolean)) return;
      }
    }
    if (onConfirm) {
      const ok = await onConfirm();
      if (!ok) return;
    }
    setBusy(true);
    try {
      const res = await onSubmit();
      if (res === false) return;
      dirtyRef.current = false;
      sheet.markClean();
      if (closeOnDone) sheet.close();
      const resolvedDone = doneText === undefined ? effect('已保存') : doneText;
      const text = typeof resolvedDone === 'function' ? resolvedDone(res) : resolvedDone;
      if (text) toast(text);
    } catch (err) {
      if (err && typeof err === 'object' && 'handled' in err && (err as ApiError).handled) return;
      if (err instanceof ApiError) {
        const mappedField = err.field || (fieldForCode ? fieldForCode[err.code] : undefined);
        if (mappedField && onApiFieldError) {
          const handled = onApiFieldError(mappedField, err.message);
          const escaped =
            typeof CSS !== 'undefined' && CSS.escape
              ? CSS.escape(mappedField)
              : mappedField.replace(/["\\]/g, '\\$&');
          const fieldEl = formRef.current?.querySelector<HTMLElement>(
            `[name="${escaped}"], [data-field="${escaped}"]`,
          );
          const hasRenderedField = Boolean(fieldEl);
          if (handled === false || !hasRenderedField) {
            setBanner(err.message);
          } else if (fieldEl) {
            const focusTarget = fieldEl.matches('input, select, textarea')
              ? fieldEl
              : fieldEl.querySelector<HTMLElement>(
                  'input:not([type="hidden"]):not([disabled]), select:not([disabled]), textarea:not([disabled])',
                ) || fieldEl.querySelector<HTMLElement>('input, select, textarea');
            focusTarget?.focus();
          }
        } else {
          setBanner(err.message);
        }
      } else {
        console.error(err);
        setBanner('操作未完成，请刷新页面后重试。');
      }
    } finally {
      setBusy(false);
    }
  };

  const bodyClass = kind === 'modal' ? 'modal-body' : 'panel-body';
  const footerClass = kind === 'modal' ? 'modal-footer' : 'panel-footer';

  return (
    <>
      <div className={bodyClass}>
        <form
          ref={formRef}
          id={formId}
          className="form"
          noValidate
          onSubmit={handleSubmit}
          onInput={handleFormActivity}
          onChange={handleFormActivity}
        >
          <FormDirtyContext.Provider value={markDirty}>
            <FormErrorBanner message={banner} />
            {children}
          </FormDirtyContext.Provider>
        </form>
      </div>
      <div className={footerClass}>
        <div className="footer-start">
          {remove ? (
            <Btn
              kind="text-danger"
              title={remove.disabled || undefined}
              onClick={() => (remove.disabled ? toast(remove.disabled) : remove.onClick())}
            >
              {remove.label}
            </Btn>
          ) : null}
        </div>
        <Btn onClick={() => void sheet.requestClose()}>{cancelText}</Btn>
        <Btn type="submit" form={formId} kind={danger ? 'danger' : 'primary'} disabled={busy}>
          {busy ? busyText || `${submitText}中…` : submitText}
        </Btn>
      </div>
    </>
  );
};
