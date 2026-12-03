// “?”说明和“更多”菜单。用浏览器自带的 popover（显示在最上层，不会被滚动区域裁掉，
// 点外面或按 Esc 自动收起）；这里只负责摆位置、键盘和读屏属性。

import { h, uid } from '../lib/dom.js';
import { helpText } from '../lib/help.js';

const SUPPORTED = typeof HTMLElement !== 'undefined' && 'popover' in HTMLElement.prototype;

function isOpen(pop) {
  try { return pop.matches(':popover-open'); } catch { return false; }
}

/** 有没有打开着的说明或菜单（外壳按 Esc 时先让它们收起）。 */
export function anyPopoverOpen() {
  if (!SUPPORTED) return false;
  try { return Boolean(document.querySelector('.pop:popover-open')); } catch { return false; }
}

/** 把浮层摆在按钮下方（放不下就放上方），左右不出窗口。 */
function place(pop, anchor, align = 'start') {
  const r = anchor.getBoundingClientRect();
  const w = pop.offsetWidth;
  const ht = pop.offsetHeight;
  let left = align === 'end' ? r.right - w : r.left - 8;
  left = Math.max(8, Math.min(left, window.innerWidth - w - 8));
  let top = r.bottom + 6;
  if (top + ht > window.innerHeight - 8 && r.top - ht - 6 > 8) top = r.top - ht - 6;
  pop.style.left = `${Math.round(left)}px`;
  pop.style.top = `${Math.round(top)}px`;
}

/** 打开期间页面滚动或窗口变化就收起，免得浮层和按钮错位。 */
function closeOnMove(pop) {
  const close = () => { if (isOpen(pop)) pop.hidePopover(); };
  pop.addEventListener('toggle', (e) => {
    if (e.newState === 'open') {
      window.addEventListener('scroll', close, { capture: true, passive: true });
      window.addEventListener('resize', close, { passive: true });
    } else {
      window.removeEventListener('scroll', close, { capture: true });
      window.removeEventListener('resize', close);
    }
  });
}

/**
 * “?”按钮。key 是 lib/help.js 里的概念，或者 { text } 直接给文字。
 * 点击、回车或用键盘移到它上面时显示，按 Esc、移开焦点或点外面收起；只靠鼠标悬停不会显示。
 */
export function tip(key, { label = '说明' } = {}) {
  const text = typeof key === 'string' ? helpText(key) : (key && key.text) || '';
  if (!text) return null;
  const id = uid('tip');
  if (!SUPPORTED) {
    return h('span', { class: 'tip', title: text, role: 'img', 'aria-label': `${label}：${text}` }, '?');
  }
  const pop = h('div', { id, class: 'pop', popover: 'auto', role: 'tooltip' }, text);
  const button = h('button', {
    type: 'button',
    class: 'tip',
    'aria-label': label,
    'aria-describedby': id,
    'aria-expanded': 'false',
    popovertarget: id,
  }, '?');
  pop.addEventListener('beforetoggle', (e) => {
    if (e.newState === 'open') place(pop, button);
  });
  pop.addEventListener('toggle', (e) => {
    button.setAttribute('aria-expanded', String(e.newState === 'open'));
    if (e.newState === 'open') place(pop, button);
  });
  closeOnMove(pop);
  button.addEventListener('focus', () => {
    // 只有键盘移过来时自动显示；鼠标点击交给 popovertarget 切换。
    if (button.matches(':focus-visible') && !isOpen(pop)) pop.showPopover();
  });
  button.addEventListener('blur', () => { if (isOpen(pop)) pop.hidePopover(); });
  return h('span', { class: 'tip-wrap' }, button, pop);
}

/**
 * “更多”菜单。items: [{ label, onClick, danger, disabled: '为什么不能点' }]，空值会被跳过。
 * 不能用的项照样列出，灰显并写明原因，而不是点了再拒绝。
 */
export function moreMenu(items, { label = '更多', ariaLabel } = {}) {
  const list = items.filter(Boolean);
  if (!list.length) return null;
  const id = uid('menu');
  const trigger = h('button', {
    type: 'button',
    class: 'btn btn-text caret',
    'aria-label': ariaLabel || label,
    'aria-haspopup': 'true',
    'aria-expanded': 'false',
  }, label);
  if (!SUPPORTED) {
    // 老浏览器：直接把各项排成文字按钮。
    return h('span', { class: 'row-actions' }, list.map((it) => h('button', {
      type: 'button',
      class: ['btn', it.danger ? 'btn-text-danger' : 'btn-text'],
      disabled: Boolean(it.disabled),
      title: it.disabled || null,
      onClick: it.onClick,
    }, it.label)));
  }
  const pop = h('div', { id, class: 'pop menu', popover: 'auto' });
  trigger.setAttribute('popovertarget', id);
  trigger.setAttribute('aria-controls', id);
  for (const it of list) {
    const reasonId = it.disabled ? uid('why') : null;
    const item = h('button', {
      type: 'button',
      class: ['menu-item', it.danger ? 'is-danger' : null],
      'aria-disabled': it.disabled ? 'true' : null,
      'aria-describedby': reasonId,
    }, it.label, it.disabled ? h('span', { id: reasonId, class: 'menu-reason' }, it.disabled) : null);
    item.addEventListener('click', () => {
      if (it.disabled) return;
      pop.hidePopover();
      it.onClick();
    });
    pop.append(item);
  }
  pop.addEventListener('beforetoggle', (e) => {
    if (e.newState === 'open') place(pop, trigger, 'end');
  });
  pop.addEventListener('toggle', (e) => {
    const open = e.newState === 'open';
    trigger.setAttribute('aria-expanded', String(open));
    if (open) {
      place(pop, trigger, 'end');
      const first = pop.querySelector('.menu-item:not([aria-disabled="true"])') || pop.querySelector('.menu-item');
      if (first) first.focus();
    }
  });
  pop.addEventListener('keydown', (e) => {
    if (e.key !== 'ArrowDown' && e.key !== 'ArrowUp') return;
    e.preventDefault();
    const all = [...pop.querySelectorAll('.menu-item')];
    const i = all.indexOf(document.activeElement);
    const next = e.key === 'ArrowDown' ? (i + 1) % all.length : (i - 1 + all.length) % all.length;
    all[next].focus();
  });
  closeOnMove(pop);
  return h('span', { class: 'menu-wrap' }, trigger, pop);
}
