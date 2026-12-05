// 概览：资源组水位（并发、今天和近 7 天用量），租户配额，Spark 池（平台管理员）；
// 到上限的列在“需要处理”里。每 15 秒自动刷新。

import { api, state, pageHeader, go, tenantQuery, tenantName, showTenantColumn } from '../app.js';
import { h, btn, tag, query, fill } from '../lib/dom.js';
import { gauge, gaugeLevel } from '../components/gauge.js';
import { board, boardRow } from '../components/board.js';
import { loadingBlock, errorBlock, emptyState, section, notice, attention, legend } from '../components/table.js';
import { fmtCount, fmtMs, fmtNum, fmtTimeOfDay } from '../lib/format.js';
import { openResourceGroupPanel } from './resource-groups.js';
import { openResetDialog } from './usage.js';

const REFRESH_MS = 15000;

const METERS = [
  { key: 'cpu', label: 'Trino CPU', d1: 'cpu1dSec', d7: 'cpu7dSec', u1: 'cpu1dMs', u7: 'cpu7dMs' },
  { key: 'spark', label: 'Spark', d1: 'spark1dSec', d7: 'spark7dSec', u1: 'spark1dMs', u7: 'spark7dMs' },
];

const isNil = (v) => v === null || v === undefined;
/** 并发上限：空或 0 都是不限。 */
const concLimit = (v) => (isNil(v) || Number(v) === 0 ? null : Number(v));
/** 用量上限按秒存，用量按毫秒记。 */
const secToMs = (v) => (isNil(v) ? null : Number(v) * 1000);

export async function render(root, ctx) {
  const updated = h('span', { class: 'updated' });
  const refreshBtn = btn('刷新', () => load());
  const page = pageHeader(root, { title: '概览', actions: [updated, refreshBtn] });
  page.body.append(loadingBlock());

  let timer = 0;
  let alive = true;
  let loaded = false;
  let busy = false;
  let animated = false;
  let refreshError = null;
  ctx.onCleanup(() => { alive = false; clearTimeout(timer); });

  function schedule() {
    clearTimeout(timer);
    if (alive) timer = setTimeout(tick, REFRESH_MS);
  }
  function tick() {
    if (!alive) return;
    if (document.visibilityState === 'visible') load();
    else schedule();
  }

  async function load() {
    if (busy || !alive) return;
    busy = true;
    refreshBtn.disabled = true;
    try {
      const [ov, ovr] = await Promise.all([
        api.get(`/api/v1/overview${query(tenantQuery())}`),
        api.get('/api/v1/quota-overrides').catch((e) => { if (e.handled) throw e; return null; }),
      ]);
      if (!alive) return;
      if (Number(ov.reloadSeconds) > 0) state.reloadSeconds = Number(ov.reloadSeconds);
      refreshError = null;
      draw(ov, (ovr && ovr.overrides) || []);
      updated.textContent = `更新于 ${fmtTimeOfDay(ov.at)} · 每 15 秒刷新`;
      loaded = true;
    } catch (e) {
      if (!alive || e.handled) return;
      if (!loaded) {
        page.body.replaceChildren(errorBlock(e, load, '概览'));
      } else {
        // 已经有数据：留着上次的，顶上说一句。
        refreshError = e;
        const slot = page.body.querySelector('.refresh-slot');
        if (slot) fill(slot, notice('刷新没有成功，15 秒后自动重试。', { kind: 'error', detail: e.message }));
      }
    } finally {
      busy = false;
      refreshBtn.disabled = false;
      schedule();
    }
  }

  function draw(ov, overrides) {
    const animate = !animated;
    animated = true;
    const groups = ov.groups || [];
    const tenants = ov.tenants || [];
    const pools = state.platformAdmin ? (ov.sparkPools || []) : [];

    if (!groups.length) {
      fill(page.body, emptyState('还没有资源组。', btn('新建资源组', () => go('resource-groups'), { kind: 'primary' })));
      return;
    }

    // 读不到用量时只在顶上说一次，水位条里写“—”。
    const missing = groups.some((g) => !g.usage) || tenants.some((t) => isNil(t.trinoConcurrency));
    const reasons = [...new Set([...groups.map((g) => g.usageError), ...tenants.map((t) => t.usageError)].filter(Boolean))];
    const reload = () => load();

    const groupsSec = section({ title: '资源组', actions: [legend()] });
    groupsSec.body.append(board({
      caption: '资源组水位',
      firstLabel: '资源组',
      columns: [{ label: '并发', tip: 'concurrency' }, { label: '今天用量', tip: 'usageLimits' }, { label: '近 7 天用量' }],
      rows: groups.map((g) => groupRow(g, overrides, animate, reload)),
    }));

    const tenantSec = tenants.length ? section({ title: '租户配额', tip: 'quota' }) : null;
    if (tenantSec) {
      tenantSec.body.append(board({
        caption: '租户配额',
        firstLabel: '租户',
        columns: [{ label: 'Trino' }, { label: 'Spark' }, { label: '' }],
        rows: tenants.map((t) => tenantRow(t, animate)),
      }));
    }

    const poolSec = pools.length ? section({ title: 'Spark 池', tip: 'sparkPool' }) : null;
    if (poolSec) {
      poolSec.body.append(board({
        caption: 'Spark 池',
        firstLabel: 'Spark 池',
        columns: [{ label: '并发' }, { label: '' }, { label: '' }],
        rows: pools.map((p) => boardRow({
          title: p.name,
          labels: ['并发'],
          cells: [[gauge({ title: '全池', used: p.concurrency, limit: concLimit(p.maxConcurrency), fmt: fmtCount, animate })], [], []],
        })),
      }));
    }

    const c = ov.counts || {};
    const pending = Number(ov.pendingApprovals ?? c.pendingApprovals ?? 0);
    const routingMode = ov.trinoRoutingMode || 'OFF';
    const foot = h('p', { class: 'board-foot' },
      countLink(c.serviceAccounts, '个服务账号', 'accounts'),
      countLink(c.activeTokens, '个有效 token', 'accounts'),
      state.platformAdmin ? countLink(c.dataSources, '个数据源', 'datasources') : null,
      countLink(c.activeOverrides, '条生效中的临时提额', 'overrides'),
      countLink(pending, '条待审批申请', state.platformAdmin ? 'changes?tab=approvals' : 'my-resources'),
      h('a', { href: '#/trino-routing' }, `Trino 路由策略：${routingMode}`));

    const notices = attentionItems(groups, tenants, pools, reload);
    if (pending > 0) {
      notices.unshift({
        level: 'warn',
        text: `有 ${fmtNum(pending)} 条资源与配额申请待审批`,
        action: {
          label: state.platformAdmin ? '去审批' : '查看申请',
          onClick: () => (state.platformAdmin ? go('changes', { tab: 'approvals' }) : go('my-resources')),
        },
      });
    }

    fill(page.body,
      h('div', { class: 'refresh-slot' }, refreshError ? notice('刷新没有成功，15 秒后自动重试。', { kind: 'error', detail: refreshError.message }) : null),
      missing ? notice('用量暂时读不到，稍后自动重试。', { detail: state.platformAdmin && reasons.length ? reasons.join('；') : null }) : null,
      attention(notices),
      groupsSec.el,
      tenantSec ? tenantSec.el : null,
      poolSec ? poolSec.el : null,
      foot);
  }

  await load();
}

function countLink(n, text, route) {
  return h('a', { href: `#/${route}` }, `${isNil(n) ? '—' : fmtNum(n)} ${text}`);
}

/** 已经到上限的：资源组的并发和用量、租户配额、Spark 池。 */
function attentionItems(groups, tenants, pools, reload) {
  const items = [];
  for (const g of groups) {
    const E = g.effectiveLimits || g.limits || {};
    const U = g.usage;
    if (!U) continue;
    if (gaugeLevel(U.concurrency, concLimit(E.maxConcurrency)) === 'over') {
      items.push({ level: 'error', text: `${g.name} 并发已到上限`, action: { label: '看用量', onClick: () => go('usage', { rg: g.name }) } });
    }
    for (const m of METERS) {
      for (const [scope, lf, uf, when] of [['1d', m.d1, m.u1, '今天'], ['7d', m.d7, m.u7, '近 7 天']]) {
        if (gaugeLevel(U[uf], secToMs(E[lf])) === 'over') {
          items.push({
            level: 'error',
            text: `${g.name} ${when} ${m.label} 已到上限`,
            action: { label: '清零', onClick: () => openResetDialog({ rg: g.name, meter: m.key, scope, onDone: reload }) },
          });
        }
      }
    }
  }
  for (const t of tenants) {
    if (gaugeLevel(t.trinoConcurrency, Number(t.trinoQuota)) === 'over') items.push({ level: 'error', text: `${t.name} Trino 在跑已到配额` });
    if (gaugeLevel(t.sparkConcurrency, Number(t.sparkQuota)) === 'over') items.push({ level: 'error', text: `${t.name} Spark 在跑已到配额` });
  }
  for (const p of pools) {
    if (gaugeLevel(p.concurrency, concLimit(p.maxConcurrency)) === 'over') items.push({ level: 'error', text: `Spark 池 ${p.name} 已满` });
  }
  return items;
}

function groupRow(g, overrides, animate, reload) {
  const L = g.limits || {};
  const E = g.effectiveLimits || L;
  const U = g.usage || null;
  const mine = overrides.filter((o) => o.resourceGroup === g.name && o.active !== false);
  // 全组的临时提额按编号从新到旧，取最后生效的那条的到期时间。
  const wide = mine.filter((o) => !o.account).sort((a, b) => Number(b.id || 0) - Number(a.id || 0));
  const perAccount = mine.filter((o) => o.account);
  const untilFor = (field) => {
    const o = wide.find((x) => !isNil(x[field]));
    return o ? o.expiresAt : null;
  };

  const cLimit = concLimit(E.maxConcurrency);
  const cBase = concLimit(L.maxConcurrency);
  const perAcct = concLimit(E.maxConcurrencyPerAccount);
  const concGauge = gauge({
    title: '全组',
    used: U ? U.concurrency : null,
    limit: cLimit,
    base: cBase,
    fmt: fmtCount,
    raise: cLimit !== cBase ? { until: untilFor('maxConcurrency'), original: cBase } : null,
    note: perAcct === null ? '每账号不限' : `每账号最多 ${fmtNum(perAcct)} 个`,
    animate,
  });

  let shown = METERS.filter((m) => !isNil(E[m.d1]) || !isNil(E[m.d7]));
  if (!shown.length && U) shown = METERS.filter((m) => Number(U[m.u1]) > 0 || Number(U[m.u7]) > 0);
  if (!shown.length) shown = [METERS[0]];

  const usageGauge = (m, limitField, usedField) => {
    const limit = secToMs(E[limitField]);
    const base = secToMs(L[limitField]);
    return gauge({
      title: m.label,
      used: U ? U[usedField] : null,
      limit,
      base,
      fmt: fmtMs,
      raise: limit !== base ? { until: untilFor(limitField), original: base } : null,
      animate,
    });
  };

  return boardRow({
    title: g.name,
    titleExtra: g.isDefault ? [' ', tag('默认')] : null,
    sub: showTenantColumn() ? tenantName(g.tenant) : null,
    actions: [
      state.platformAdmin || !g.isDefault
        ? btn('编辑', () => openResourceGroupPanel(g.name, { onSaved: reload }), { kind: 'text', ariaLabel: `编辑资源组 ${g.name}` })
        : btn('申请调额', () => go('my-resources'), { kind: 'text', ariaLabel: `为默认资源组 ${g.name} 发起配额申请` }),
      btn('清零', () => openResetDialog({ rg: g.name, onDone: reload }), { kind: 'text', ariaLabel: `清零 ${g.name} 的用量` }),
      btn('看账号用量', () => go('usage', { rg: g.name, focus: 'account' }), { kind: 'text', ariaLabel: `看 ${g.name} 里某个账号的用量` }),
    ],
    note: perAccount.length
      ? h('p', { class: 'board-note' }, h('a', { href: '#/overrides' }, `另有 ${perAccount.length} 条账号临时提额`))
      : null,
    labels: ['并发', '今天用量', '近 7 天用量'],
    cells: [
      [concGauge],
      shown.map((m) => usageGauge(m, m.d1, m.u1)),
      shown.map((m) => usageGauge(m, m.d7, m.u7)),
    ],
  });
}

function tenantRow(t, animate) {
  const quotaGauge = (title, used, quota) => gauge({
    title,
    used,
    // 配额 0 表示这种引擎不能用（和资源组里 0 表示不限不一样）。
    limit: Number(quota),
    fmt: fmtCount,
    mark: '配额',
    zeroText: '0（不能用）',
    animate,
  });
  return boardRow({
    title: t.name,
    titleExtra: t.vipTier && t.vipTier !== 'NONE' ? [' ', h('span', { class: 'badge-vip' }, `VIP ${t.vipTier}`)] : null,
    labels: ['Trino', 'Spark'],
    cells: [
      [quotaGauge('Trino 在跑', t.trinoConcurrency, t.trinoQuota)],
      [quotaGauge('Spark 在跑', t.sparkConcurrency, t.sparkQuota)],
      [],
    ],
  });
}

