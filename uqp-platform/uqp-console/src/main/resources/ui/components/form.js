// 表单：字段外壳（标签、一行提示、错误）、常用输入控件、校验与提交。
// 控件约定：{ el, input?, id?, get(), set(v), focus(), validate?(), isGroup?, selfLabelled?, bindError? }

import { h, uid } from '../lib/dom.js';
import { tip } from './tip.js';

/* ---------------- 控件 ---------------- */

/** size: 'wide'（地址等，占满一行）| 'short' | 默认（名称、下拉，最宽 320px） */
export function textInput({ value = '', placeholder, maxLength, list, type = 'text', inputmode, disabled, readOnly, autocomplete = 'off', size } = {}) {
  const id = uid('in');
  const input = h('input', {
    id,
    type,
    class: ['input', size ? `input-${size}` : null],
    value: value ?? '',
    placeholder,
    maxlength: maxLength,
    inputmode,
    disabled,
    readOnly,
    autocomplete,
    spellcheck: 'false',
  });
  if (list) input.setAttribute('list', list);
  return {
    el: input,
    input,
    id,
    get: () => input.value.trim(),
    set: (v) => { input.value = v ?? ''; },
    focus: () => input.focus(),
  };
}

export function textArea({ value = '', rows = 2, placeholder, maxLength } = {}) {
  const id = uid('ta');
  const input = h('textarea', { id, class: 'input', rows, placeholder, maxlength: maxLength, value: value ?? '' });
  return {
    el: input,
    input,
    id,
    get: () => input.value.trim(),
    set: (v) => { input.value = v ?? ''; },
    focus: () => input.focus(),
  };
}

/**
 * 整数输入。留空返回 null。用户没动过时原样返回初始值，
 * 避免“打开再保存”悄悄改掉库里的值。
 */
export function numberInput({ value = null, min = 0, max, placeholder = '不限', integer = true, blankZero = false } = {}) {
  const id = uid('num');
  const input = h('input', {
    id,
    type: 'text',
    class: 'input input-num',
    inputmode: integer ? 'numeric' : 'decimal',
    placeholder,
    autocomplete: 'off',
  });
  let original = value;
  let touched = false;
  input.addEventListener('input', () => { touched = true; });
  const set = (v) => {
    original = v ?? null;
    touched = false;
    input.value = v === null || v === undefined || (blankZero && Number(v) === 0) ? '' : String(v);
  };
  const get = () => {
    if (!touched) return original;
    const s = input.value.trim().replace(/[,，]/g, '');
    if (!s) return null;
    if (!(integer ? /^\d+$/ : /^\d+(\.\d+)?$/).test(s)) return NaN;
    return Number(s);
  };
  const validate = () => {
    const v = get();
    if (Number.isNaN(v)) return integer ? '请填不带小数的数字。' : '请填数字。';
    if (v !== null && min !== null && min !== undefined && v < min) return `不能小于 ${min}。`;
    if (v !== null && max !== null && max !== undefined && v > max) return `不能大于 ${max}。`;
    return null;
  };
  set(value);
  return { el: input, input, id, get, set, validate, focus: () => input.focus() };
}

/** 在控件后面加单位文字，例如“个”。 */
export function withSuffix(control, suffix) {
  return { ...control, el: h('span', { class: 'compound' }, control.el, h('span', { class: 'suffix' }, suffix)) };
}

/** 下拉框。value 为空串表示“未选”，get() 返回 null。当前值不在选项里时补上。 */
export function selectInput({ options, value = '', disabled, size } = {}) {
  const id = uid('sel');
  const opts = [...options];
  const cur = value ?? '';
  if (cur !== '' && !opts.some((o) => String(o.value) === String(cur))) {
    opts.push({ value: cur, label: `${cur}（当前值）` });
  }
  const sel = h('select', { id, class: ['input', size ? `input-${size}` : null], disabled },
    opts.map((o) => h('option', { value: o.value ?? '', disabled: o.disabled }, o.label)));
  sel.value = String(cur);
  return {
    el: sel,
    input: sel,
    id,
    get: () => (sel.value === '' ? null : sel.value),
    set: (v) => { sel.value = v ?? ''; },
    focus: () => sel.focus(),
    setOptions(list, keep = true) {
      const prev = sel.value;
      sel.replaceChildren(...list.map((o) => h('option', { value: o.value ?? '', disabled: o.disabled }, o.label)));
      if (keep && list.some((o) => String(o.value ?? '') === prev)) sel.value = prev;
    },
  };
}

/** 单选组。 */
export function radioGroup({ options, value, disabled } = {}) {
  const name = uid('radio');
  const inputs = [];
  const el = h('div', { role: 'radiogroup', class: 'choices' },
    options.map((o) => {
      const id = uid('r');
      const input = h('input', { type: 'radio', id, name, value: o.value, checked: o.value === value, disabled: disabled || o.disabled });
      inputs.push(input);
      return h('label', { class: ['choice', disabled || o.disabled ? 'is-disabled' : null], for: id, title: o.title || null }, input, h('span', null, o.label));
    }));
  return {
    el,
    isGroup: true,
    inputs,
    get: () => (inputs.find((i) => i.checked) || {}).value ?? null,
    set: (v) => inputs.forEach((i) => { i.checked = i.value === v; }),
    focus: () => (inputs.find((i) => i.checked && !i.disabled) || inputs.find((i) => !i.disabled) || inputs[0]).focus(),
  };
}

/** 两三个选项的切换，外观像一组按钮（单选组的另一种样子）。 */
export function segmented({ options, value, label } = {}) {
  const name = uid('seg');
  const inputs = [];
  const el = h('div', { role: 'radiogroup', class: 'segmented', 'aria-label': label || null },
    options.map((o) => {
      const input = h('input', { type: 'radio', name, value: o.value, checked: o.value === value });
      inputs.push(input);
      return h('label', null, input, o.label);
    }));
  return {
    el,
    isGroup: true,
    inputs,
    get: () => (inputs.find((i) => i.checked) || {}).value ?? null,
    set: (v) => inputs.forEach((i) => { i.checked = i.value === v; }),
    focus: () => (inputs.find((i) => i.checked) || inputs[0]).focus(),
  };
}

/** 多选组。get() 返回选中值的数组。选项可带 disabled 和 why（不能改的原因，鼠标悬停和读屏都能看到）。 */
export function checkboxGroup({ options, values = [] } = {}) {
  const inputs = [];
  const el = h('div', { role: 'group', class: 'choices' },
    options.map((o) => {
      const id = uid('c');
      const whyId = o.why ? uid('why') : null;
      const input = h('input', { type: 'checkbox', id, value: o.value, checked: values.includes(o.value), disabled: o.disabled, 'aria-describedby': whyId });
      inputs.push(input);
      return h('label', { class: ['choice', o.disabled ? 'is-disabled' : null], for: id, title: o.why || null },
        input, h('span', null, o.label), o.why ? h('span', { id: whyId, class: 'sr-only' }, o.why) : null);
    }));
  return {
    el,
    isGroup: true,
    get: () => inputs.filter((i) => i.checked).map((i) => i.value),
    set: (vs) => inputs.forEach((i) => { i.checked = (vs || []).includes(i.value); }),
    focus: () => (inputs.find((i) => !i.disabled) || inputs[0]).focus(),
  };
}

/** 单个勾选框，自带文字。 */
export function checkbox({ label, checked = false, disabled = false } = {}) {
  const id = uid('cb');
  const input = h('input', { type: 'checkbox', id, checked, disabled });
  const el = h('label', { class: 'choice', for: id }, input, h('span', null, label));
  return {
    el,
    input,
    id,
    selfLabelled: true,
    get: () => input.checked,
    set: (v) => { input.checked = Boolean(v); },
    focus: () => input.focus(),
  };
}

/** 本地日期时间。get() 返回 null 或 'YYYY-MM-DDTHH:mm'。 */
export function dateTimeInput({ value = '' } = {}) {
  const c = textInput({ value, type: 'datetime-local' });
  return { ...c, get: () => c.input.value || null };
}

/* ---------------- 字段外壳 ---------------- */

/**
 * 字段：标签（可带“?”）在上，控件，一行提示，错误。hint 可以随填写变化（见 Form.add 的 hintIf）。
 * labelPrefix：表格式布局里这一行的名字（例如“今天 Trino CPU”），读屏时和 label 连着读，窄屏上不重复显示。
 */
export function field({ label, labelPrefix, hint, tip: tipKey, control, required, name, labelClass, className }) {
  const errId = uid('err');
  const hintId = uid('hint');
  const req = required ? h('span', { class: 'req', 'aria-hidden': 'true' }, '*') : null;
  const tipEl = tipKey ? tip(tipKey, { label: `${label || ''}说明` }) : null;
  const fullLabel = labelPrefix ? `${labelPrefix} · ${label}` : label;
  const labelContent = labelPrefix ? [h('span', { class: 'gf-prefix' }, `${labelPrefix} · `), label] : label;
  let labelEl = null;
  if (label && control.isGroup) {
    const lid = uid('lbl');
    labelEl = h('div', { class: ['field-label', labelClass] }, h('span', { id: lid }, labelContent), req, tipEl);
    control.el.setAttribute('aria-labelledby', lid);
  } else if (label && !control.selfLabelled) {
    labelEl = h('div', { class: ['field-label', labelClass] }, h('label', { for: control.id }, labelContent), req, tipEl);
  }
  const hintEl = h('p', { id: hintId, class: 'field-hint', hidden: !hint }, hint || '');
  const errEl = h('p', { id: errId, class: 'field-error', hidden: true });
  const target = control.input || control.el;
  target.setAttribute('aria-describedby', `${hintId} ${errId}`);
  if (control.unit && label) control.unit.setAttribute('aria-label', `${fullLabel}的单位`);
  if (required && target.tagName !== 'DIV') target.setAttribute('aria-required', 'true');
  const el = h('div', { class: ['field', className], 'data-field': name }, labelEl, control.el, hintEl, errEl);
  return {
    el,
    name,
    control,
    staticHint: hint || '',
    setError(msg) {
      errEl.textContent = msg || '';
      errEl.hidden = !msg;
      el.classList.toggle('has-error', Boolean(msg));
      if (msg) target.setAttribute('aria-invalid', 'true');
      else target.removeAttribute('aria-invalid');
    },
    setHint(text) {
      hintEl.textContent = text || '';
      hintEl.hidden = !text;
    },
  };
}

/* ---------------- 表单 ---------------- */

function revealField(f) {
  const d = f.el.closest('details');
  if (d && !d.open) d.open = true;
}

export class Form {
  constructor() {
    this.id = uid('form');
    this.el = h('form', { id: this.id, class: 'form', novalidate: true });
    this.errorBox = h('div', { class: 'form-error', role: 'alert', hidden: true });
    this.el.append(this.errorBox);
    this.fields = [];
    this.root = this.el;
    this.container = this.el;
    this.onSubmit = null;
    this.checks = [];
    this.el.addEventListener('submit', (e) => {
      e.preventDefault();
      if (this.onSubmit) this.onSubmit();
    });
    const refresh = () => this.refresh();
    this.el.addEventListener('input', refresh);
    this.el.addEventListener('change', refresh);
  }

  /** 开一个只有标题的分组（可带“?”），之后 add 的字段放进去。title 为空时只是一条分隔线。 */
  section(title, { tip: tipKey } = {}) {
    if (!title) {
      const plain = h('div', { class: 'form-section' });
      this.root.append(plain);
      this.container = plain;
      return plain;
    }
    const titleId = uid('fs');
    const s = h('div', { class: 'form-section', role: 'group', 'aria-labelledby': titleId },
      h('div', { class: 'form-section-title' }, h('span', { id: titleId }, title), tipKey ? tip(tipKey, { label: `${title}说明` }) : null));
    this.root.append(s);
    this.container = s;
    return s;
  }

  /** 收起的“更多设置”：可选、少用的字段放进去；之后的 section 也在里面。hint 是展开后的一行说明。 */
  more(title = '更多设置', { open = false, hint } = {}) {
    const d = h('details', { class: 'more', open }, h('summary', null, title), hint ? h('p', { class: 'more-hint' }, hint) : null);
    this.el.append(d);
    this.root = d;
    this.container = d;
    return d;
  }

  /**
   * 加一个字段。opts: label, hint, hintIf(values) → 条件提示, tip, required, validate(v, values), showIf(values), into, labelClass, className
   */
  add(name, control, opts = {}) {
    const f = field({ ...opts, control, name });
    f.required = Boolean(opts.required);
    f.check = opts.validate || null;
    f.showIf = opts.showIf || null;
    f.hintIf = opts.hintIf || null;
    if (control.bindError) control.bindError((m) => f.setError(m));
    this.fields.push(f);
    (opts.into || this.container).append(f.el);
    if (f.hintIf) f.setHint(f.hintIf(this.rawValues()) || f.staticHint);
    return f;
  }

  append(...nodes) {
    this.container.append(...nodes.flat().filter(Boolean));
  }

  /** 整个表单的额外校验，返回错误文字或 null。 */
  check(fn) {
    this.checks.push(fn);
  }

  field(name) {
    return this.fields.find((f) => f.name === name) || null;
  }

  visible(f) {
    return !f.el.hidden;
  }

  /** 按 showIf 显示或隐藏字段，按 hintIf 更新提示。 */
  refresh() {
    const vals = this.rawValues();
    for (const f of this.fields) {
      if (f.showIf) f.el.hidden = !f.showIf(vals);
      if (f.hintIf) f.setHint(f.hintIf(vals) || f.staticHint);
    }
  }

  rawValues() {
    const o = {};
    for (const f of this.fields) if (f.name) o[f.name] = f.control.get();
    return o;
  }

  /** 只取当前显示着的字段（收起的“更多设置”里的也算）。 */
  values() {
    const o = {};
    for (const f of this.fields) {
      if (f.name && this.visible(f)) o[f.name] = f.control.get();
    }
    return o;
  }

  validate() {
    this.refresh();
    this.clearErrors();
    let first = null;
    for (const f of this.fields) {
      if (!this.visible(f) || !f.name) continue;
      let msg = f.control.validate ? f.control.validate() : null;
      const v = f.control.get();
      if (!msg && f.required && (v === null || v === undefined || v === '' || (Array.isArray(v) && v.length === 0))) {
        msg = f.control.isGroup || f.control.input?.tagName === 'SELECT' ? '请选择。' : '请填写。';
      }
      if (!msg && f.check) msg = f.check(v, this.values()) || null;
      if (msg) {
        f.setError(msg);
        if (!first) first = f;
      }
    }
    if (first) {
      revealField(first);
      first.control.focus();
      return false;
    }
    for (const fn of this.checks) {
      const msg = fn(this.values());
      if (msg) {
        this.showError(msg);
        return false;
      }
    }
    return true;
  }

  clearErrors() {
    for (const f of this.fields) f.setError(null);
    this.showError(null);
  }

  showError(msg) {
    this.errorBox.textContent = msg || '';
    this.errorBox.hidden = !msg;
    if (msg) this.errorBox.scrollIntoView({ block: 'nearest' });
  }

  /** 把接口错误放到对应字段下；对不上字段就放在表单顶部。 */
  applyApiError(err, fieldName) {
    const f = fieldName && this.field(fieldName);
    if (f && this.visible(f)) {
      revealField(f);
      f.setError(err.message);
      f.control.focus();
    } else {
      this.showError(err.message);
    }
  }
}
