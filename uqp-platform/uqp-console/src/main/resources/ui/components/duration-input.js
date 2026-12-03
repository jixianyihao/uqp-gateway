// 时长输入：数字 + 单位（秒 / 分钟 / 小时 / 天），值以秒计。留空表示不限（返回 null）。

import { h, uid } from '../lib/dom.js';
import { fmtSec } from '../lib/format.js';

const UNITS = {
  s: [1, '秒'],
  m: [60, '分钟'],
  h: [3600, '小时'],
  d: [86400, '天'],
};

/**
 * units: 可选单位，从小到大，例如 ['m', 'h', 'd']
 * defaultUnit: 空值时默认显示的单位
 * presets: [{ label: '1 小时', value: 3600 }] 快捷填写
 */
export function durationInput({
  value = null,
  units = ['s', 'm', 'h'],
  defaultUnit,
  placeholder = '不限',
  min,
  max,
  presets,
} = {}) {
  const id = uid('dur');
  const num = h('input', {
    id,
    type: 'text',
    class: 'input input-num',
    inputmode: 'decimal',
    placeholder,
    autocomplete: 'off',
  });
  const sel = h('select', { class: 'input input-unit', 'aria-label': '单位' },
    units.map((u) => h('option', { value: u }, UNITS[u][1])));
  const fallbackUnit = defaultUnit || units[units.length - 1];
  let original = value;
  let touched = false;

  function set(v) {
    original = v ?? null;
    touched = false;
    if (v === null || v === undefined) {
      num.value = '';
      sel.value = fallbackUnit;
      return;
    }
    const secs = Number(v);
    // 取能整除的最大单位，保证显示的值和存的值完全一致。
    // 除不尽时用最小单位显示（最多 3 位小数）；用户不改就原样保存。
    let unit = units[0];
    for (const u of units) {
      if (secs === 0 ? u === fallbackUnit : secs % UNITS[u][0] === 0) unit = u;
    }
    num.value = String(Math.round((secs / UNITS[unit][0]) * 1000) / 1000);
    sel.value = unit;
  }

  function get() {
    if (!touched) return original;
    const s = num.value.trim();
    if (!s) return null;
    if (!/^\d+(\.\d+)?$/.test(s)) return NaN;
    return Math.round(Number(s) * UNITS[sel.value][0]);
  }

  function validate() {
    const v = get();
    if (Number.isNaN(v)) return '请填数字，比如 1.5。';
    if (v !== null && min !== undefined && min !== null && v < min) return `不能少于 ${fmtSec(min)}。`;
    if (v !== null && max !== undefined && max !== null && v > max) return `不能超过 ${fmtSec(max)}。`;
    return null;
  }

  const markTouched = () => { touched = true; };
  num.addEventListener('input', markTouched);
  sel.addEventListener('change', markTouched);

  const parts = [num, sel];
  if (presets && presets.length) {
    parts.push(h('span', { class: 'presets' }, presets.map((p) => h('button', {
      type: 'button',
      class: 'btn btn-text preset',
      onClick: () => {
        set(p.value);
        touched = true;
        num.dispatchEvent(new Event('input', { bubbles: true }));
      },
    }, p.label))));
  }
  set(value);
  return {
    el: h('span', { class: 'compound' }, parts),
    input: num,
    unit: sel,
    id,
    get,
    set,
    validate,
    focus: () => num.focus(),
  };
}
