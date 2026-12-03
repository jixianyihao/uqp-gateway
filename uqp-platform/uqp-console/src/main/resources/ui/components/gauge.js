// 水位条：一条横轨，填充表示已用，竖线表示上限并标出数值。
// 颜色按水位：正常（水色）、接近上限 ≥80%（琥珀）、到达或超过上限（砖红），并总配文字。
// 没有上限显示虚线轨、不画线；临时提额时原上限淡显、提额后的上限实线；读不到用量时轨道空着、数值写“—”。

import { h } from '../lib/dom.js';
import { fmtClock } from '../lib/format.js';

/**
 * used / limit / base 同一单位（并发是个数，用量是毫秒）。
 * limit: 生效上限，null 表示不限；base: 原上限（有临时提额时与 limit 不同）。
 * mark: 竖线旁的词，资源组用“上限”，租户用“配额”。
 * zeroText: 上限为 0 时竖线旁的说明，例如“0（拒绝新查询）”。
 * raise: { until, original } 临时提额信息；note: 额外一行小字。
 */
export function gauge({ title, used, limit, base, fmt, raise, note, mark = '上限', zeroText = '0（拒绝新查询）', animate = false }) {
  const unlimited = limit === null || limit === undefined;
  const zero = !unlimited && Number(limit) === 0;
  const hasUsed = used !== null && used !== undefined && Number.isFinite(Number(used));
  const u = hasUsed ? Number(used) : 0;
  let level = 'ok';
  let pct = '';
  if (!unlimited && !zero && hasUsed) {
    if (u >= limit) level = 'over';
    else if (u / limit >= 0.8) level = 'warn';
    pct = `${Math.floor((u / limit) * 100)}%`;
  }
  const levelText = level === 'over' ? `已到${mark}` : level === 'warn' ? `接近${mark}` : '';

  const value = h('span', { class: 'gauge-value' },
    hasUsed ? fmt(u) : '—',
    pct ? h('span', { class: 'gauge-pct' }, ` · ${pct}`) : null,
    levelText ? h('span', { class: 'gauge-level' }, levelText) : null,
    h('span', { class: 'sr-only' }, hasUsed ? '' : '，读不到', unlimited ? '，不限' : `，${mark} ${zero ? zeroText : fmt(limit)}`));
  const head = h('div', { class: 'gauge-head' }, h('span', { class: 'gauge-title' }, title), value);

  const rail = h('div', { class: 'gauge-rail', 'aria-hidden': 'true' });
  const marks = h('div', { class: 'gauge-marks', 'aria-hidden': 'true' });

  if (unlimited) {
    rail.classList.add('is-unlimited');
    marks.append(h('span', { class: 'gauge-mark-label at-start' }, '不限'));
  } else if (zero) {
    marks.append(h('span', { class: 'gauge-mark-label at-start' }, `${mark} ${zeroText}`));
  } else {
    const baseNum = base === null || base === undefined ? 0 : Number(base);
    const top = Math.max(limit, baseNum, u);
    const scale = top > 0 ? top / 0.8 : 1;
    const pos = (v) => Math.min(100, Math.max(0, (v / scale) * 100));
    if (hasUsed) {
      const fill = h('div', { class: 'gauge-fill' });
      const target = `${pos(u)}%`;
      if (animate) {
        fill.classList.add('animate');
        fill.style.width = '0%';
        requestAnimationFrame(() => requestAnimationFrame(() => { fill.style.width = target; }));
      } else {
        fill.style.width = target;
      }
      rail.append(fill);
    }
    const raised = raise && base !== null && base !== undefined && Number(base) !== Number(limit);
    if (raised) rail.append(h('div', { class: 'gauge-line is-base', style: { left: `${pos(baseNum)}%` } }));
    const lp = pos(limit);
    rail.append(h('div', { class: 'gauge-line', style: { left: `${lp}%` } }));
    marks.append(h('span', {
      class: ['gauge-mark-label', lp < 35 ? 'at-start' : null],
      style: { left: `${lp}%` },
    }, `${mark} ${fmt(limit)}`));
  }

  const notes = [];
  if (raise) {
    const until = raise.until ? `临时提额，到 ${fmtClock(raise.until)}` : '临时提额生效中';
    const orig = raise.original === null || raise.original === undefined ? '原来不限' : `原${mark} ${fmt(raise.original)}`;
    notes.push(h('p', { class: 'gauge-note is-raise' }, `${until}（${orig}）`));
  }
  if (note) notes.push(h('p', { class: 'gauge-note' }, note));

  return h('div', { class: ['gauge', `lvl-${level}`, unlimited ? 'is-unlimited' : null, zero ? 'is-zero' : null] }, head, rail, marks, notes);
}

/** 这条水位是不是到了上限或接近上限（给“需要处理”用）。 */
export function gaugeLevel(used, limit) {
  if (limit === null || limit === undefined || Number(limit) === 0) return 'ok';
  if (used === null || used === undefined || !Number.isFinite(Number(used))) return 'ok';
  if (Number(used) >= Number(limit)) return 'over';
  return Number(used) / Number(limit) >= 0.8 ? 'warn' : 'ok';
}
