// 安全地构建 DOM：所有文字都走 textContent / 文本节点，从不使用 innerHTML。

let seq = 0;

/** 生成页面内唯一的 id。 */
export function uid(prefix = 'id') {
  seq += 1;
  return `${prefix}-${seq}`;
}

const BOOL_PROPS = new Set(['checked', 'disabled', 'selected', 'readOnly', 'required', 'hidden', 'open', 'multiple', 'indeterminate']);

/**
 * h('div', { class: 'x', onClick: fn }, '文字', child, [more])
 * - class 可以是字符串或数组（假值会被忽略）
 * - style 是对象；dataset 是对象；on* 是事件
 * - value 在子节点之后设置（select 需要先有 option）
 * - 值为 null / undefined / false 的属性不设置
 */
export function h(tag, props, ...children) {
  const el = document.createElement(tag);
  let value;
  let hasValue = false;
  if (props) {
    for (const key of Object.keys(props)) {
      const v = props[key];
      if (v === undefined || v === null || v === false) continue;
      if (key === 'class') {
        el.className = Array.isArray(v) ? v.filter(Boolean).join(' ') : String(v);
      } else if (key === 'text') {
        el.textContent = String(v);
      } else if (key === 'style') {
        for (const [p, sv] of Object.entries(v)) {
          if (sv === null || sv === undefined) continue;
          if (p.includes('-')) el.style.setProperty(p, String(sv));
          else el.style[p] = String(sv);
        }
      } else if (key === 'dataset') {
        for (const [dk, dv] of Object.entries(v)) {
          if (dv !== null && dv !== undefined) el.dataset[dk] = String(dv);
        }
      } else if (key === 'for') {
        el.htmlFor = String(v);
      } else if (key === 'value') {
        value = v;
        hasValue = true;
      } else if (BOOL_PROPS.has(key)) {
        el[key] = Boolean(v);
      } else if (key.startsWith('on') && typeof v === 'function') {
        el.addEventListener(key.slice(2).toLowerCase(), v);
      } else {
        el.setAttribute(key, v === true ? '' : String(v));
      }
    }
  }
  append(el, children);
  if (hasValue) el.value = String(value);
  return el;
}

/** 追加子节点：字符串和数字变成文本节点，数组会展开，空值跳过。 */
export function append(parent, children) {
  for (const c of children) {
    if (c === null || c === undefined || c === false || c === true) continue;
    if (Array.isArray(c)) append(parent, c);
    else if (c instanceof Node) parent.append(c);
    else parent.append(document.createTextNode(String(c)));
  }
  return parent;
}

/** 清空后放入新内容；和 append 一样跳过空值、展开数组。 */
export function fill(parent, ...children) {
  parent.replaceChildren();
  return append(parent, children);
}

/** 按钮。kind: primary | secondary | danger | text | text-danger | link | ghost */
export function btn(label, onClick, { kind = 'secondary', type = 'button', disabled, title, ariaLabel, cls } = {}) {
  return h('button', {
    type,
    class: ['btn', `btn-${kind}`, cls],
    onClick,
    disabled,
    title,
    'aria-label': ariaLabel,
  }, label);
}

/** 中性的小标签，例如“默认”“平台自带”。 */
export function tag(text) {
  return h('span', { class: 'tag' }, text);
}

/**
 * 状态：一个圆点加文字，颜色有含义。
 * ok 水色（正常、启用、有效、生效中）· warn 琥珀（接近上限、不一致、不限来源、提交中）·
 * error 砖红（已到上限、未设置、读不到、已吊销）· off 灰（停用、已过期、已结束）
 */
export function status(kind, text) {
  return h('span', { class: ['status', kind === 'ok' ? null : `status-${kind}`] }, text);
}

/** 次要文字（标识符、补充信息）。 */
export function sub(text) {
  return h('span', { class: 'sub' }, text);
}

/** 多行文字。 */
export function lines(items) {
  return h('div', { class: 'lines' }, items.filter((x) => x !== null && x !== undefined && x !== false && x !== '')
    .map((x) => h('div', null, x)));
}

/** 表格行里的一组操作按钮。 */
export function rowActions(...buttons) {
  return h('div', { class: 'row-actions' }, buttons);
}

export const enc = encodeURIComponent;

/** 构建查询字符串，跳过空值。 */
export function query(params) {
  const q = new URLSearchParams();
  for (const [k, v] of Object.entries(params || {})) {
    if (v === null || v === undefined || v === '') continue;
    q.set(k, String(v));
  }
  const s = q.toString();
  return s ? `?${s}` : '';
}
