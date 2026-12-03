// 水位板：概览和用量共用。每行一个对象（资源组、账号、租户、Spark 池），
// 第一列是名字和操作，后面几列放水位条；窄屏时每行竖排，列名显示在水位条上方。

import { h, uid } from '../lib/dom.js';
import { tip } from './tip.js';

/** columns: [{ label, tip }]，不含第一列（第一列的名字由 firstLabel 给）。 */
export function board({ firstLabel, columns, rows, caption }) {
  const head = h('div', { class: 'board-row board-head', 'aria-hidden': 'true' },
    h('div', null, firstLabel || ''),
    columns.map((c) => h('div', null, c.label, c.tip ? tip(c.tip, { label: `${c.label}说明` }) : null)));
  // 表头只给看的人；读屏软件从每行的小标题读到列名。
  return h('div', { class: 'board', role: 'group', 'aria-label': caption || null }, head, rows);
}

/**
 * 一行。name: 节点（标题、灰字、操作）；cells: 每列一组节点（通常是水位条）；labels: 列名（窄屏和读屏用）。
 */
export function boardRow({ title, titleExtra, sub, actions, note, cells, labels }) {
  const id = uid('row');
  const nameCell = h('div', { class: 'board-name' },
    h('h3', { id, class: 'board-group' }, title, titleExtra || null),
    sub ? h('span', { class: 'sub' }, sub) : null,
    actions && actions.length ? h('div', { class: 'board-actions' }, actions) : null,
    note || null);
  return h('section', { class: 'board-row', 'aria-labelledby': id },
    nameCell,
    cells.map((c, i) => h('div', { class: 'board-cell' },
      labels && labels[i] ? h('div', { class: 'cell-label' }, labels[i]) : null,
      c)));
}
