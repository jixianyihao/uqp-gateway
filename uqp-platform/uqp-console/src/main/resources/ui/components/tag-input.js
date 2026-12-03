// 标签列表输入：一次填多个值（账号、部门、时间段……）。
// 回车、逗号、分号、空格都能分隔；粘贴一串也会自动拆开。值会去掉首尾空白、去重、丢掉空值。

import { h, uid } from '../lib/dom.js';

const SEP = /[\s,，;；、]+/;

/**
 * validate(tag) 返回错误文字或 null；normalize(tag) 统一写法（例如转大写）。
 * suggestions: [{ value, label }] 输入时的候选。
 */
export function tagInput({ value = [], placeholder = '输入后按回车', validate, normalize = (s) => s, suggestions } = {}) {
  const id = uid('tags');
  let tags = [];
  let reportError = () => {};

  const list = h('ul', { class: 'tag-list' });
  const input = h('input', {
    id,
    type: 'text',
    class: 'tag-entry',
    placeholder,
    autocomplete: 'off',
    spellcheck: 'false',
  });
  let datalist = null;
  if (suggestions && suggestions.length) {
    datalist = h('datalist', { id: `${id}-list` },
      suggestions.map((s) => h('option', { value: s.value ?? s }, s.label ?? null)));
    input.setAttribute('list', datalist.id);
  }
  const box = h('div', { class: 'tags' }, list, input, datalist);
  box.addEventListener('click', (e) => {
    if (e.target === box || e.target === list) input.focus();
  });

  const clean = (s) => normalize(String(s).trim());

  function emit() {
    box.dispatchEvent(new Event('input', { bubbles: true }));
  }

  function redraw() {
    list.replaceChildren(...tags.map((t) => h('li', { class: 'chip' },
      h('span', null, t),
      h('button', {
        type: 'button',
        class: 'chip-x',
        'aria-label': `移除 ${t}`,
        onClick: () => {
          tags = tags.filter((x) => x !== t);
          redraw();
          emit();
          input.focus();
        },
      }, '×'))));
  }

  /** 把输入框里的文字拆成标签；不合格的留在输入框里并返回错误。 */
  function commit() {
    const text = input.value;
    if (!text.trim()) return null;
    const bad = [];
    let error = null;
    for (const part of text.split(SEP)) {
      const t = clean(part);
      if (!t) continue;
      const e = validate ? validate(t) : null;
      if (e) {
        bad.push(part.trim());
        error = error || e;
      } else if (!tags.includes(t)) {
        tags.push(t);
      }
    }
    input.value = bad.join(' ');
    redraw();
    emit();
    return error;
  }

  input.addEventListener('keydown', (e) => {
    if (e.isComposing) return;
    if (e.key === 'Enter' || e.key === ',' || e.key === '，' || e.key === ';') {
      e.preventDefault();
      reportError(commit());
    } else if (e.key === 'Backspace' && !input.value && tags.length) {
      tags = tags.slice(0, -1);
      redraw();
      emit();
    }
  });
  input.addEventListener('input', (e) => {
    // 粘贴或输入中带了分隔符时直接拆开（选候选项时浏览器也会触发 input）。
    if (e.isComposing) return;
    if (/[,，;；\n]/.test(input.value)) reportError(commit());
  });
  input.addEventListener('blur', () => {
    if (input.value.trim()) reportError(commit());
  });

  function set(v) {
    tags = [];
    for (const raw of v || []) {
      const t = clean(raw);
      if (t && !tags.includes(t)) tags.push(t);
    }
    input.value = '';
    redraw();
  }

  /** 取值时把输入框里还没回车的合格文字也算进去（不改动界面）。 */
  function get() {
    const extra = [];
    for (const part of input.value.split(SEP)) {
      const t = clean(part);
      if (t && !(validate && validate(t)) && !tags.includes(t) && !extra.includes(t)) extra.push(t);
    }
    return [...tags, ...extra];
  }

  set(value);
  return {
    el: box,
    input,
    id,
    get,
    set,
    focus: () => input.focus(),
    validate: () => commit(),
    bindError(fn) { reportError = (m) => fn(m || null); },
  };
}
