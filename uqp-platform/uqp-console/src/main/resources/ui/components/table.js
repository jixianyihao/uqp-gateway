// 页面里常用的块：表格、分节、工具条、空状态、加载中、读取失败、提醒、需要处理的事、键值列表。

import { h, btn, uid, status } from '../lib/dom.js';
import { tip } from './tip.js';
import { toast } from '../app.js';

function labelText(label) {
  return typeof label === 'string' ? label : '';
}

/**
 * 表格。
 * columns: [{ label, tip, render(row, i), key, num, priority: 2|3（窄时先藏）, className, width }]
 * actions(row): 每行最后的操作（最常用的动词 + “更多”）
 * empty: 没有行时在表格框里居中显示的内容（文字或节点，可带一个按钮）
 * summary: 表格最后一行的灰字说明，例如“其余查询 → 默认资源组”（[[第一列文字, 第二列…]] 或节点数组）
 * footer: 表格底部的一行小字，例如“最近 100 条”
 */
export function dataTable({ columns, rows, caption, rowClass, actions, empty, summary, footer }) {
  const cols = columns.filter(Boolean);
  const all = actions ? [...cols, { label: '操作', srLabel: true, actionsCol: true }] : cols;
  const cls = (c, i) => [
    c.num ? 'num' : null,
    c.priority === 2 ? 'col-p2' : null,
    c.priority === 3 ? 'col-p3' : null,
    i === 0 ? 'cell-first' : null,
    c.actionsCol ? 'cell-actions' : null,
    c.className,
  ];
  const frame = h('div', { class: 'table-wrap' });
  if (!rows.length && empty !== undefined) {
    frame.append(h('div', { class: 'table-empty', role: 'status' }, empty));
    return frame;
  }
  const thead = h('thead', null, h('tr', null, all.map((c, i) => h('th', {
    scope: 'col',
    class: cls(c, i),
    style: c.width ? { width: c.width } : null,
  }, c.srLabel ? h('span', { class: 'sr-only' }, c.label) : (c.tip ? h('span', { class: 'th-tip' }, c.label, tip(c.tip, { label: `${labelText(c.label)}说明` })) : c.label)))));
  const tbody = h('tbody', null, rows.map((row, ri) => h('tr', { class: rowClass ? rowClass(row) : null },
    all.map((c, i) => {
      const content = c.actionsCol ? actions(row, ri) : cellContent(c, row, ri);
      return h('td', { class: cls(c, i), 'data-label': labelText(c.label) || null }, h('div', { class: 'cell' }, content));
    }))));
  if (summary) {
    const cells = Array.isArray(summary) ? summary : [summary];
    tbody.append(h('tr', { class: 'is-summary' },
      all.map((c, i) => {
        const v = cells[i];
        return h('td', { class: [...cls(c, i), v === undefined || v === null || v === '' ? 'is-empty-cell' : null], 'data-label': labelText(c.label) || null }, v ?? '');
      })));
  }
  frame.append(h('table', { class: 'table' }, caption ? h('caption', { class: 'sr-only' }, caption) : null, thead, tbody));
  if (footer) frame.append(h('p', { class: 'table-foot' }, footer));
  return frame;
}

function cellContent(c, row, i) {
  if (c.render) return c.render(row, i);
  const v = row[c.key];
  return v === null || v === undefined || v === '' ? '—' : String(v);
}

/** 表格第一列：对象名（点开编辑），下面一行灰字（编号、租户），后面跟标签。 */
export function nameCell(name, { onOpen, ariaLabel, sub, tags } = {}) {
  const main = onOpen
    ? h('button', { type: 'button', class: 'name-link', onClick: onOpen, 'aria-label': ariaLabel || null }, name)
    : h('span', { class: 'name-text' }, name);
  return h('div', null,
    h('div', null, main, tags && tags.length ? [' ', tags] : null),
    sub ? h('span', { class: 'sub' }, sub) : null);
}

/**
 * 行里的操作按钮。disabled 给出不能点的原因：按钮灰显，鼠标悬停和读屏都能看到原因，点了也只提示原因。
 */
export function actionButton(label, onClick, { kind = 'text', disabled, ariaLabel } = {}) {
  const b = btn(label, () => (disabled ? toast(disabled) : onClick()), { kind, ariaLabel, title: disabled || null });
  if (disabled) {
    b.setAttribute('aria-disabled', 'true');
    b.setAttribute('aria-description', disabled);
  }
  return b;
}

/** 页面里的一节：标题（可带“?”）、右侧操作、内容。 */
export function section({ title, tip: tipKey, note, actions }) {
  const titleId = uid('sec');
  const body = h('div', { class: 'section-body' });
  const noteEl = h('span', { class: 'section-note', hidden: !note }, note || '');
  const el = h('section', { class: 'section', 'aria-labelledby': titleId },
    h('div', { class: 'section-head' },
      h('div', { class: 'section-title-row' },
        h('h2', { id: titleId, class: 'section-title' }, title),
        tipKey ? tip(tipKey, { label: `${title}说明` }) : null,
        noteEl),
      actions && actions.length ? h('div', { class: 'section-actions' }, actions) : null),
    body);
  return {
    el,
    body,
    setNote(text) { noteEl.textContent = text || ''; noteEl.hidden = !text; },
  };
}

/** 工具条：左边筛选，右边“更新于 · 刷新”之类。 */
export function toolbar(start, end) {
  return h('div', { class: 'toolbar' },
    h('div', { class: 'toolbar-start' }, start || []),
    end && end.length ? h('div', { class: 'toolbar-end' }, end) : null);
}

/** 空状态：一句话说缺什么，加上下一步的按钮。 */
export function emptyState(message, action) {
  return h('div', { class: 'empty', role: 'status' }, h('p', null, message), action || null);
}

/** 表格框里的空状态内容（交给 dataTable 的 empty）。 */
export function emptyContent(message, action) {
  return [h('p', null, message), action || null];
}

export function loadingBlock(text = '正在读取…') {
  return h('p', { class: 'loading', role: 'status' }, text);
}

/** 读取失败：说明发生了什么，并可以重试。 */
export function errorBlock(err, retry, what) {
  const msg = (err && err.message) || '读取失败，请重试。';
  return h('div', { class: 'error-block', role: 'alert' },
    h('p', null, what ? `读不到${what}。${msg}` : msg),
    retry ? btn('重试', retry) : null);
}

/** 一行提醒。kind: warn | error | info；detail 是只给需要的人看的原因，放在“?”里。 */
export function notice(text, { kind = 'warn', detail } = {}) {
  return h('div', { class: ['notice', kind === 'warn' ? null : `notice-${kind}`], role: kind === 'error' ? 'alert' : 'status' },
    h('span', { class: 'notice-text' }, text),
    detail ? tip({ text: detail }, { label: '原因' }) : null);
}

/**
 * 需要处理的事，没有就不显示。
 * items: [{ level: 'warn' | 'error', text, action: { label, onClick } | { label, href } }]
 */
export function attention(items) {
  const list = (items || []).filter(Boolean);
  if (!list.length) return null;
  return h('ul', { class: 'attention', 'aria-label': '需要处理' }, list.map((it) => h('li', null,
    status(it.level === 'error' ? 'error' : 'warn', ''),
    h('span', { class: 'attention-text' }, it.text),
    it.action
      ? (it.action.href
        ? h('a', { href: it.action.href }, it.action.label)
        : btn(it.action.label, it.action.onClick, { kind: 'text' }))
      : null)));
}

/** 水位颜色的图例。 */
export function legend() {
  return h('div', { class: 'legend', 'aria-label': '颜色说明' },
    status('ok', '正常'), status('warn', '接近上限（≥80%）'), status('error', '已到上限'));
}

/** 键值列表。pairs: [[名称, 值], …]，值可以是节点。 */
export function kv(pairs, { compact = false } = {}) {
  return h('dl', { class: ['kv', compact ? 'kv-compact' : null] }, pairs.filter(Boolean).flatMap(([k, v]) => [
    h('dt', null, k),
    h('dd', null, v === null || v === undefined || v === '' ? '—' : v),
  ]));
}

/** 带边框的键值块（只读信息）。 */
export function facts(pairs) {
  return h('dl', { class: 'facts' }, pairs.filter(Boolean).flatMap(([k, v]) => [
    h('dt', null, k),
    h('dd', null, v === null || v === undefined || v === '' ? '—' : v),
  ]));
}

/**
 * 页签。items: [{ id, label }]；onSelect(id) 在切换时调用。返回 { el, select(id), current() }。
 * 左右方向键在页签间移动（WAI-ARIA tabs）。
 */
export function tabs(items, { selected, onSelect, label } = {}) {
  const list = items.filter(Boolean);
  let current = list.some((t) => t.id === selected) ? selected : list[0].id;
  const buttons = new Map();
  const el = h('div', { class: 'tabs', role: 'tablist', 'aria-label': label || null });
  for (const t of list) {
    const b = h('button', {
      type: 'button',
      role: 'tab',
      class: 'tab',
      id: `tab-${t.id}-${uid('t')}`,
      'aria-selected': String(t.id === current),
      tabindex: t.id === current ? '0' : '-1',
    }, t.label);
    b.addEventListener('click', () => select(t.id, true));
    b.addEventListener('keydown', (e) => {
      if (e.key !== 'ArrowRight' && e.key !== 'ArrowLeft') return;
      e.preventDefault();
      const ids = list.map((x) => x.id);
      const i = ids.indexOf(current);
      const next = ids[(i + (e.key === 'ArrowRight' ? 1 : ids.length - 1)) % ids.length];
      select(next, true);
      buttons.get(next).focus();
    });
    buttons.set(t.id, b);
    el.append(b);
  }
  function select(id, user) {
    if (!buttons.has(id)) return;
    current = id;
    for (const [k, b] of buttons) {
      b.setAttribute('aria-selected', String(k === id));
      b.tabIndex = k === id ? 0 : -1;
    }
    if (onSelect) onSelect(id, user);
  }
  return {
    el,
    select: (id) => select(id, false),
    current: () => current,
    tabId: (id) => (buttons.get(id) ? buttons.get(id).id : null),
  };
}
