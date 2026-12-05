// 用量：一个资源组（可选一个账号）的用量对照生效上限；清零（和概览共用一个对话框）；清零记录；
// 释放占位（只有平台管理员）。

import {
  api, pageHeader, openModal, bindForm, formDialog, go, replaceParams, state, tenantQuery, tenantName, showTenantColumn,
} from '../app.js';
import { h, fill, btn, uid, enc, query, status } from '../lib/dom.js';
import { gauge } from '../components/gauge.js';
import { board, boardRow } from '../components/board.js';
import {
  dataTable, loadingBlock, errorBlock, emptyState, emptyContent, notice, kv, toolbar, tabs,
} from '../components/table.js';
import { tip } from '../components/tip.js';
import { Form, textInput, selectInput, radioGroup, textArea } from '../components/form.js';
import { fmtCount, fmtMs, fmtNum, fmtDateTime, fmtFull, fmtTimeOfDay, fmtClock, fmtOperator, METER_LABEL } from '../lib/format.js';

const isNil = (v) => v === null || v === undefined;
const concLimit = (v) => (isNil(v) || Number(v) === 0 ? null : Number(v));
const secToMs = (v) => (isNil(v) ? null : Number(v) * 1000);
/** 网关在单个 Spark 池没有登记上限时按 20 算。 */
const POOL_DEFAULT = 20;

/* ---------------- 清零（用量页和概览共用） ---------------- */

export function resetConsequence(v) {
  const when = v.scope === '7d' ? '近 7 天' : '今天';
  const meter = METER_LABEL[v.meter] || v.meter;
  const rg = v.resourceGroup || '这个资源组';
  if (v.target === 'account') {
    return `只清掉账号 ${v.account || '（未填）'} 在 ${rg} ${when}的 ${meter} 用量，全组总用量不变。立即生效，不能撤销。`;
  }
  return `清掉 ${rg} 全组${when}的 ${meter} 用量，组里每个账号的也一起清掉。立即生效，不能撤销。`;
}

function buildResetForm({ groups, rg, account, meter, scope, listId }) {
  const form = new Form();
  form.add('resourceGroup', selectInput({ options: groups.map((n) => ({ value: n, label: n })), value: rg || groups[0] || '' }), {
    label: '资源组',
    required: true,
  });
  form.add('target', radioGroup({
    options: [{ value: 'group', label: '整个组' }, { value: 'account', label: '一个账号' }],
    value: account ? 'account' : 'group',
  }), { label: '清哪部分' });
  form.add('account', textInput({ value: account || '', list: listId, placeholder: '账号名', maxLength: 128 }), {
    label: '账号',
    required: true,
    showIf: (v) => v.target === 'account',
  });
  form.add('meter', radioGroup({
    options: [{ value: 'cpu', label: 'Trino CPU' }, { value: 'spark', label: 'Spark' }],
    value: meter === 'spark' ? 'spark' : 'cpu',
  }), { label: '哪种用量' });
  form.add('scope', radioGroup({
    options: [{ value: '1d', label: '今天' }, { value: '7d', label: '近 7 天（含今天）' }],
    value: scope === '7d' ? '7d' : '1d',
  }), { label: '哪段时间' });
  form.add('reason', textArea({ rows: 2, maxLength: 255, placeholder: '比如：月底报表补跑，负责人已同意' }), {
    label: '原因',
    required: true,
  });
  return form;
}

function doReset(v) {
  const body = { resourceGroup: v.resourceGroup, meter: v.meter, scope: v.scope, reason: v.reason };
  if (v.target === 'account') body.account = v.account;
  return api.post('/api/v1/usage/reset', body);
}

function resetDoneText(r) {
  return r && !isNil(r.clearedMs) ? `已清零 ${fmtMs(r.clearedMs)}，立即生效` : '已清零，立即生效';
}

/** 清零对话框（概览、用量页共用）。groups 不给时自己读资源组列表。 */
export async function openResetDialog({ rg, account, meter, scope, groups: known, accounts, onDone } = {}) {
  const sheet = openModal({ title: '清零用量' });
  sheet.setContent(loadingBlock());
  let groups = known || (rg ? [rg] : []);
  if (!known) {
    try {
      const d = await api.get(`/api/v1/resource-groups${query(tenantQuery())}`);
      groups = (d.resourceGroups || []).map((g) => g.name);
    } catch (e) {
      if (e.handled) { sheet.close(); return; }
    }
  }
  if (!sheet.isOpen) return;
  const listId = accounts && accounts.length ? uid('reset-accounts') : null;
  const form = buildResetForm({ groups, rg, account, meter, scope, listId });
  if (listId) form.append(h('datalist', { id: listId }, accounts.map((a) => h('option', { value: a }))));
  // 后果写在按钮正上方，不用滚动也看得到；按钮就是确认。
  const consequence = h('p', { class: 'preview preview-pinned', 'aria-live': 'polite' });
  const update = () => { consequence.textContent = resetConsequence(form.values()); };
  form.el.addEventListener('input', update);
  form.el.addEventListener('change', update);
  sheet.setContent(form.el);
  sheet.footer.before(consequence);
  update();
  bindForm(sheet, form, {
    submitText: '清零',
    danger: true,
    doneText: resetDoneText,
    onSubmit: async (v) => {
      const r = await doReset(v);
      if (onDone) onDone();
      return r;
    },
  });
}

/** 释放占位对话框（平台管理员）。 */
function openReleaseDialog(onDone) {
  const form = new Form();
  form.add('queryId', textInput({ placeholder: '比如 20261201_083012_00042_abcde', maxLength: 200, size: 'wide' }), {
    label: '查询 ID',
    tip: 'releaseSlot',
    required: true,
    validate: (s) => (s.startsWith('p_') ? '“p_” 开头的是还在提交中的查询，60 秒内会自己释放，不用手动释放。' : null),
  });
  const sheet = formDialog({
    title: '释放占位',
    form,
    submitText: '释放',
    danger: true,
    fieldForCode: { BAD_REQUEST: 'queryId', VALIDATION_FAILED: 'queryId', NOT_FOUND: 'queryId' },
    // 网关在查询没有占位时回 released=false：多半已经自己释放了。
    doneText: (r) => (r && r.released === false ? '这个查询没有占位，可能已经释放了' : '已释放，立即生效'),
    onSubmit: async ({ queryId }) => {
      const r = await api.post('/api/v1/slots/release', { queryId });
      onDone();
      return r;
    },
  });
  sheet.footer.before(h('p', { class: 'preview preview-pinned' }, '释放后这个查询不再占并发名额；不会停掉查询。'));
}

/* ---------------- 页面 ---------------- */

export async function render(root, ctx) {
  const page = pageHeader(root, { title: '用量', desc: '看资源组和账号用了多少。' });
  page.body.append(loadingBlock());

  let groups = [];
  let pools = [];
  let accounts = [];
  try {
    const [rg, sp, sa] = await Promise.all([
      api.get(`/api/v1/resource-groups${query(tenantQuery())}`),
      // Spark 池的总并发是平台的事，租户管理员看不到。
      state.platformAdmin ? api.get('/api/v1/spark-pools').catch((e) => { if (e.handled) throw e; return null; }) : null,
      api.get(`/api/v1/service-accounts${query(tenantQuery())}`).catch((e) => { if (e.handled) throw e; return null; }),
    ]);
    groups = rg.resourceGroups || [];
    pools = (sp && sp.sparkPools) || [];
    accounts = ((sa && sa.serviceAccounts) || []).map((a) => a.account);
  } catch (e) {
    if (!e.handled && ctx.isCurrent()) page.body.replaceChildren(errorBlock(e, () => ctx.reload(), '资源组列表'));
    return;
  }
  if (!ctx.isCurrent()) return;
  if (!groups.length) {
    page.body.replaceChildren(emptyState('还没有资源组。', btn('新建资源组', () => go('resource-groups'), { kind: 'primary' })));
    return;
  }

  const wanted = ctx.params.get('rg');
  const group = groups.find((g) => g.name === wanted) || groups.find((g) => g.isDefault) || groups[0];
  const rgName = group.name;
  const account = (ctx.params.get('account') || '').trim();
  const listId = uid('accounts');

  const refresh = () => { loadView(); loadLog(); };
  let latestSnapshot = null;
  const exportBtn = btn('导出 CSV', () => exportUsageCsv(latestSnapshot), { kind: 'secondary', disabled: true });
  page.setActions([
    exportBtn,
    btn('清零', () => openResetDialog({ rg: rgName, account, groups: groups.map((g) => g.name), accounts, onDone: refresh })),
    state.platformAdmin ? btn('释放占位', () => openReleaseDialog(refresh)) : null,
  ]);

  // 选资源组和账号
  const pick = new Form();
  const rgSel = selectInput({
    options: groups.map((g) => ({ value: g.name, label: `${g.name}${g.isDefault ? '（默认）' : ''}${showTenantColumn() ? ` · ${tenantName(g.tenant)}` : ''}` })),
    value: rgName,
  });
  rgSel.input.setAttribute('aria-label', '资源组');
  const acctIn = textInput({ value: account, list: listId, placeholder: '账号（不填看全组）', maxLength: 128, size: 'short' });
  acctIn.input.setAttribute('aria-label', '账号');
  pick.el.append(h('div', { class: 'pick' }, rgSel.el, acctIn.el, h('button', { type: 'submit', class: 'btn btn-secondary' }, '查看')));
  pick.onSubmit = () => go('usage', { rg: rgSel.get(), account: acctIn.get() });
  rgSel.input.addEventListener('change', () => go('usage', { rg: rgSel.get(), account: acctIn.get() }));

  const updated = h('span', { class: 'updated' });
  const view = h('div', { class: 'tab-panel' }, loadingBlock());
  const logView = h('div', { class: 'tab-panel', hidden: true }, loadingBlock());
  const t = tabs([{ id: 'usage', label: '用量' }, { id: 'log', label: '清零记录' }], {
    selected: ctx.params.get('tab') === 'log' ? 'log' : 'usage',
    label: '用量页内容',
    onSelect: (id, user) => {
      view.hidden = id !== 'usage';
      logView.hidden = id !== 'log';
      bar.hidden = id !== 'usage';
      if (user) replaceParams({ tab: id === 'log' ? 'log' : null });
    },
  });
  view.setAttribute('role', 'tabpanel');
  logView.setAttribute('role', 'tabpanel');
  view.setAttribute('aria-labelledby', t.tabId('usage'));
  logView.setAttribute('aria-labelledby', t.tabId('log'));
  const bar = toolbar([pick.el], [updated, btn('刷新', () => loadView())]);

  fill(page.body,
    h('datalist', { id: listId }, accounts.map((a) => h('option', { value: a }))),
    t.el,
    bar,
    view,
    logView);
  t.select(t.current());
  if (ctx.params.get('focus') === 'account') acctIn.focus();

  async function loadView() {
    const qs = query({ rg: rgName, account, sparkPool: state.platformAdmin ? group.sparkPool : null });
    const [u, eff, ovr, tu, tq] = await Promise.allSettled([
      api.get(`/api/v1/usage${qs}`),
      api.get(`/api/v1/resource-groups/${enc(rgName)}/effective${query({ account })}`),
      api.get('/api/v1/quota-overrides'),
      api.get(`/api/v1/usage${query({ tenant: group.tenant })}`),
      api.get(`/api/v1/tenants/${enc(group.tenant)}`),
    ]);
    if ([u, eff, ovr, tu, tq].some((r) => r.status === 'rejected' && r.reason && r.reason.handled)) return;
    if (!ctx.isCurrent()) return;
    updated.textContent = `更新于 ${fmtTimeOfDay()}`;
    latestSnapshot = {
      group,
      account,
      pools,
      tenantUsage: tu.status === 'fulfilled' ? tu.value : null,
      tenant: tq.status === 'fulfilled' ? tq.value : null,
      usage: u.status === 'fulfilled' ? u.value : null,
      usageError: u.status === 'rejected' ? u.reason : null,
      effective: eff.status === 'fulfilled' ? eff.value : null,
      effectiveError: eff.status === 'rejected' ? eff.reason : null,
      overrides: ovr.status === 'fulfilled' ? (ovr.value.overrides || []) : [],
    };
    exportBtn.disabled = false;
    fill(view, drawView(latestSnapshot));
  }

  async function loadLog() {
    try {
      const d = await api.get(`/api/v1/usage/reset-log${query({ ...tenantQuery(), limit: 100 })}`);
      if (ctx.isCurrent()) logView.replaceChildren(logTable(d.entries || []));
    } catch (e) {
      if (!e.handled && ctx.isCurrent()) logView.replaceChildren(errorBlock(e, loadLog, '清零记录'));
    }
  }

  await Promise.all([loadView(), loadLog()]);
}

/* ---------------- 用量视图 ---------------- */

// 资源组字段 → 临时提额里对应的字段（按账号的提额替换的是“每个账号”的上限）。
const OVERRIDE_FIELD = {
  maxConcurrency: 'maxConcurrency',
  maxConcurrencyPerAccount: 'maxConcurrencyPerAccount',
  cpu1dSec: 'cpu1dSec',
  cpu7dSec: 'cpu7dSec',
  spark1dSec: 'spark1dSec',
  spark7dSec: 'spark7dSec',
  accountCpu1dSec: 'cpu1dSec',
  accountCpu7dSec: 'cpu7dSec',
  accountSpark1dSec: 'spark1dSec',
  accountSpark7dSec: 'spark7dSec',
};

const serverDetail = (err) => (state.platformAdmin && err && err.data && typeof err.data.message === 'string' ? err.data.message : null);

function drawView({ group, account, pools, tenantUsage, tenant, usage, usageError, effective, effectiveError, overrides }) {
  const out = [];
  const limits = (effective && effective.limits) || group;
  const appliedIds = new Set(((effective && effective.overridesApplied) || []).map(String));
  const applied = overrides.filter((o) => appliedIds.has(String(o.id)));
  const U = usage;

  if (usageError) out.push(notice('用量暂时读不到，请稍后再试。', { detail: serverDetail(usageError) || usageError.message }));
  if (effectiveError) out.push(notice('读不到临时提额后的上限，先按资源组的上限显示。', { detail: effectiveError.message }));

  const raiseFor = (field, toUnit) => {
    const eff = limits[field];
    const base = group[field];
    const a = isNil(eff) ? null : toUnit(eff);
    const b = isNil(base) ? null : toUnit(base);
    if (a === b) return null;
    const of = OVERRIDE_FIELD[field];
    const o = applied.filter((x) => !isNil(x[of])).sort((x, y) => Number(y.id || 0) - Number(x.id || 0))[0];
    return { until: o ? o.expiresAt : null, original: b };
  };
  const ms = (v) => Number(v) * 1000;
  const usageGauge = (title, used, field) => gauge({
    title,
    used,
    limit: secToMs(limits[field]),
    base: secToMs(group[field]),
    fmt: fmtMs,
    raise: raiseFor(field, ms),
  });
  const concGauge = (title, used, field) => gauge({
    title,
    used,
    limit: concLimit(limits[field]),
    base: concLimit(group[field]),
    fmt: fmtCount,
    raise: raiseFor(field, concLimit),
  });
  const pick = (a, b) => (U ? (U[a] ?? U[b] ?? null) : null);
  const labels = ['并发', '今天用量', '近 7 天用量'];

  const rows = [boardRow({
    title: '全组',
    sub: group.name,
    labels,
    cells: [
      [concGauge('全组', U ? U.groupConcurrency : null, 'maxConcurrency')],
      [usageGauge('Trino CPU', pick('cpu1dMs'), 'cpu1dSec'), usageGauge('Spark', pick('spark1dMs'), 'spark1dSec')],
      [usageGauge('Trino CPU', pick('cpu7dMs'), 'cpu7dSec'), usageGauge('Spark', pick('spark7dMs'), 'spark7dSec')],
    ],
  })];
  if (account) {
    rows.push(boardRow({
      title: '账号',
      sub: account,
      labels,
      cells: [
        [concGauge('这个账号', U ? U.accountConcurrency : null, 'maxConcurrencyPerAccount')],
        [usageGauge('Trino CPU', pick('account_cpu1dMs', 'accountCpu1dMs'), 'accountCpu1dSec'), usageGauge('Spark', pick('account_spark1dMs', 'accountSpark1dMs'), 'accountSpark1dSec')],
        [usageGauge('Trino CPU', pick('account_cpu7dMs', 'accountCpu7dMs'), 'accountCpu7dSec'), usageGauge('Spark', pick('account_spark7dMs', 'accountSpark7dMs'), 'accountSpark7dSec')],
      ],
    }));
  }
  out.push(board({
    caption: '用量',
    firstLabel: '范围',
    columns: [{ label: '并发', tip: 'concurrency' }, { label: '今天用量', tip: 'usageLimits' }, { label: '近 7 天用量' }],
    rows,
  }));

  // 相关的上限：租户配额、Spark 池、生效中的临时提额，各一行。
  const known = tenantUsage && tenantUsage.trinoConcurrency !== undefined;
  const run = (v) => (known && !isNil(v) ? fmtNum(v) : '—');
  const quota = (v) => (!tenant ? '—' : (Number(v) === 0 ? '0（不能用）' : fmtNum(v)));
  const facts = [
    [h('span', { class: 'nowrap' }, '租户配额', tip('quota', { label: '配额说明' })),
      `${tenantName(group.tenant)} · Trino 在跑 ${run(tenantUsage && tenantUsage.trinoConcurrency)} / 配额 ${quota(tenant && tenant.trinoQuota)} · Spark 在跑 ${run(tenantUsage && tenantUsage.sparkConcurrency)} / 配额 ${quota(tenant && tenant.sparkQuota)}`],
  ];
  // Spark 池的总并发是平台的事，只给平台管理员看。
  if (group.sparkPool && state.platformAdmin) {
    const pool = pools.find((p) => p.name === group.sparkPool);
    const cap = pool ? concLimit(pool.maxConcurrency) : POOL_DEFAULT;
    facts.push([h('span', { class: 'nowrap' }, 'Spark 池', tip('sparkPool', { label: 'Spark 池说明' })),
      `${group.sparkPool} · 在跑 ${U && !isNil(U.sparkPoolConcurrency) ? fmtNum(U.sparkPoolConcurrency) : '—'} / 上限 ${cap === null ? '不限' : fmtNum(cap)}${pool ? '' : '（未登记，按 20 个算）'}`]);
  }
  if (applied.length) {
    facts.push(['临时提额', h('span', null,
      applied.map((o) => `${o.account ? `账号 ${o.account}` : '全组'}，到 ${fmtClock(o.expiresAt)}`).join('；'),
      ' ', h('a', { href: '#/overrides' }, '查看'))]);
  }
  out.push(kv(facts));

  if (U) {
    const ids = U.activeQueryIds || [];
    const count = ids.length >= 101 ? '100 个以上，只列前 100 个' : `${ids.length} 个`;
    out.push(h('details', { class: 'block' },
      h('summary', null, `全组在跑的查询（${count}）`),
      ids.length
        ? h('ul', { class: 'query-list' }, ids.slice(0, 100).map((id) => h('li', null,
          h('span', { class: 'query-id' }, id),
          String(id).startsWith('p_') ? [' ', status('warn', '提交中'), tip('submitting', { label: '提交中说明' })] : null)))
        : h('p', { class: 'muted' }, '现在没有在跑的查询。')));
  }
  return out;
}

/* ---------------- 清零记录 ---------------- */

function asObject(x) {
  if (x && typeof x === 'object') return x;
  if (typeof x === 'string' && x.trim().startsWith('{')) {
    try { return JSON.parse(x); } catch { return null; }
  }
  return null;
}

function describeAction(e) {
  const t = asObject(e.target);
  const action = String(e.action || '').toUpperCase();
  if (action === 'SLOT_RELEASE' || (t && t.queryId)) return `释放占位 ${(t && t.queryId) || ''}`.trim();
  if (!t) return isNil(e.target) ? '—' : String(e.target);
  const rg = t.resourceGroup || t.rg || '';
  const when = t.scope === '7d' || Number(t.days) > 1 ? '近 7 天' : '今天';
  const meter = METER_LABEL[String(t.meter || 'cpu').toLowerCase()] || t.meter;
  const who = t.account ? `账号 ${t.account} ` : '全组';
  return `清零 ${rg} ${who}${when}的 ${meter} 用量`;
}

/** 旧的 I/O 错误和新记录的 UNCONFIRMED 均没有可核实的网关响应。 */
function describeResult(e) {
  let r = asObject(e.result);
  if (!r) return isNil(e.result) || e.result === '' ? '—' : String(e.result);
  if (r.state === 'UNCONFIRMED' || (isNil(r.status) && r.error)) return status('warn', '结果未确认');
  const inner = asObject(r.body);
  if (inner) r = { ...inner, status: r.status };
  if (!isNil(r.clearedMs)) return `清掉 ${fmtMs(r.clearedMs)}`;
  if (r.released === true) return '已释放';
  if (r.released === false) return '没有占位（可能已经释放了）';
  const code = Number(r.status || 0);
  if (r.code || code >= 400) return status('error', `没有成功${r.code ? `（${r.code}）` : ''}`);
  return '完成';
}

function logTable(entries) {
  return dataTable({
    caption: '清零记录',
    rows: entries,
    empty: emptyContent('还没有清零或释放占位的记录。'),
    footer: entries.length >= 100 ? '只列最近 100 条' : null,
    columns: [
      { label: '记录号', priority: 3, render: (e) => e.id },
      { label: '时间', render: (e) => h('span', { class: 'nowrap', title: fmtFull(e.createdAt) }, fmtDateTime(e.createdAt)) },
      { label: '操作人', render: (e) => fmtOperator(e.operator) },
      showTenantColumn() ? { label: '租户', priority: 3, render: (e) => (e.tenant ? tenantName(e.tenant) : '—') } : null,
      { label: '做了什么', render: (e) => describeAction(e) },
      { label: '原因', priority: 2, render: (e) => e.reason || (asObject(e.target) || {}).reason || '—' },
      { label: '结果', render: (e) => describeResult(e) },
    ],
  });
}

function csvCell(v) {
  const s = v === null || v === undefined ? '' : String(v);
  return /[",\r\n]/.test(s) ? `"${s.replace(/"/g, '""')}"` : s;
}

function exportUsageCsv(snap) {
  if (!snap || !snap.group) return;
  const U = snap.usage || {};
  const L = (snap.effective && snap.effective.limits) || snap.group;
  const rows = [
    ['导出时间', '租户', '资源组', '维度', '当前并发', '并发上限', '今日TrinoCPU(ms)', '近7天TrinoCPU(ms)', '今日Spark(ms)', '近7天Spark(ms)'],
    [
      new Date().toISOString(),
      snap.group.tenant,
      snap.group.name,
      '全组',
      U.groupConcurrency ?? '',
      L.maxConcurrency ?? '',
      U.cpu1dMs ?? '',
      U.cpu7dMs ?? '',
      U.spark1dMs ?? '',
      U.spark7dMs ?? '',
    ],
  ];
  if (snap.account) {
    rows.push([
      new Date().toISOString(),
      snap.group.tenant,
      snap.group.name,
      `账号:${snap.account}`,
      U.accountConcurrency ?? '',
      L.maxConcurrencyPerAccount ?? '',
      U.account_cpu1dMs ?? U.accountCpu1dMs ?? '',
      U.account_cpu7dMs ?? U.accountCpu7dMs ?? '',
      U.account_spark1dMs ?? U.accountSpark1dMs ?? '',
      U.account_spark7dMs ?? U.accountSpark7dMs ?? '',
    ]);
  }
  const csv = `\uFEFF${rows.map((r) => r.map(csvCell).join(',')).join('\r\n')}\r\n`;
  const blob = new Blob([csv], { type: 'text/csv;charset=utf-8' });
  const url = URL.createObjectURL(blob);
  const a = h('a', { href: url, download: `uqp-usage-${snap.group.name}.csv` });
  document.body.append(a);
  a.click();
  a.remove();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}

