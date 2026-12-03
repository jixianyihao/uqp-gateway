// 字节输入：数字 + 单位（KiB / MiB / GiB / TiB），值以字节计。留空表示不限（返回 null）。

import { h, uid } from '../lib/dom.js';
import { fmtBytes } from '../lib/format.js';

const UNITS = [
  ['KiB', 1024],
  ['MiB', 1024 ** 2],
  ['GiB', 1024 ** 3],
  ['TiB', 1024 ** 4],
];
const SIZE = Object.fromEntries(UNITS);

export function byteInput({ value = null, defaultUnit = 'MiB', placeholder = '不限', min = 0, max } = {}) {
  const id = uid('bytes');
  const num = h('input', {
    id,
    type: 'text',
    class: 'input input-num',
    inputmode: 'decimal',
    placeholder,
    autocomplete: 'off',
  });
  const sel = h('select', { class: 'input input-unit', 'aria-label': '单位' },
    UNITS.map(([name]) => h('option', { value: name }, name)));
  let original = value;
  let touched = false;

  function set(v) {
    original = v ?? null;
    touched = false;
    if (v === null || v === undefined) {
      num.value = '';
      sel.value = defaultUnit;
      return;
    }
    const b = Number(v);
    // 取能整除的最大单位；都除不尽就用 MiB 显示近似值（不改就原样保存）。
    let unit = null;
    for (const [name, size] of UNITS) if (b !== 0 && b % size === 0) unit = name;
    if (!unit) unit = b === 0 ? defaultUnit : 'MiB';
    num.value = String(Math.round((b / SIZE[unit]) * 1000) / 1000);
    sel.value = unit;
  }

  function get() {
    if (!touched) return original;
    const s = num.value.trim();
    if (!s) return null;
    if (!/^\d+(\.\d+)?$/.test(s)) return NaN;
    return Math.round(Number(s) * SIZE[sel.value]);
  }

  function validate() {
    const v = get();
    if (Number.isNaN(v)) return '请填数字，比如 512 或 1.5。';
    if (v !== null && min !== null && min !== undefined && v < min) return `不能小于 ${fmtBytes(min)}。`;
    if (v !== null && max !== null && max !== undefined && v > max) return `不能超过 ${fmtBytes(max)}。`;
    return null;
  }

  const markTouched = () => { touched = true; };
  num.addEventListener('input', markTouched);
  sel.addEventListener('change', markTouched);
  set(value);
  return {
    el: h('span', { class: 'compound' }, num, sel),
    input: num,
    unit: sel,
    id,
    get,
    set,
    validate,
    focus: () => num.focus(),
  };
}
