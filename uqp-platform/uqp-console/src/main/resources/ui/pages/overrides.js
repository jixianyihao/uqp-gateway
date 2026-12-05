// 临时提额：生效中的列表（剩余时间）、新建、提前结束、看最近 7 天已结束的。

import { api, pageHeader, formPanel, confirmAction, toast, reportError, effect, state, tenantQuery, tenantName, tenantChoices, showTenantColumn } from '../app.js';
import { h, btn, status, sub, enc, query } from '../lib/dom.js';
import { dataTable, loadingBlock, errorBlock, emptyContent, toolbar } from '../components/table.js';
import { tip } from '../components/tip.js';
import { Form, numberInput, selectInput, radioGroup, segmented, textInput, textArea, withSuffix } from '../components/form.js';
import { durationInput } from '../components/duration-input.js';
import { fmtLeft, fmtClock, fmtDateTime, fmtFull, fmtLimitSec, fmtConcLimit, fmtNum, isTenantConcurrency, overrideAudience, label, ENGINE_LABEL } from '../lib/format.js';

const MAX_TTL = 30 * 86400;

/** 临时提额能改的六项。base: 全组提额对应的资源组字段；accountBase: 按账号提额对应的字段。 */
const FIELDS = [
  { key: 'maxConcurrency', kind: 'conc', group: '全组并发', account: '全组并发', base: 'maxConcurrency', accountBase: 'maxConcurrency', accountTip: true },
  { key: 'maxConcurrencyPerAccount', kind: 'conc', group: '每账号并发', account: '这个账号并发', base: 'maxConcurrencyPerAccount', accountBase: 'maxConcurrencyPerAccount' },
  { key: 'cpu1dSec', kind: 'sec', group: '今天 Trino CPU', account: '今天 Trino CPU', base: 'cpu1dSec', accountBase: 'accountCpu1dSec' },
  { key: 'cpu7dSec', kind: 'sec', group: '近 7 天 Trino CPU', account: '近 7 天 Trino CPU', base: 'cpu7dSec', accountBase: 'accountCpu7dSec' },
  { key: 'spark1dSec', kind: 'sec', group: '今天 Spark', account: '今天 Spark', base: 'spark1dSec', accountBase: 'accountSpark1dSec' },
  { key: 'spark7dSec', kind: 'sec', group: '近 7 天 Spark', account: '近 7 天 Spark', base: 'spark7dSec', accountBase: 'accountSpark7dSec' },
];

const isNil = (v) => v === null || v === undefined;
const fmtValue = (kind, v) => (kind === 'conc' ? fmtConcLimit(v) : fmtLimitSec(v));
const isActive = (o) => (isNil(o.active) ? new Date(o.expiresAt).getTime() > Date.now() : Boolean(o.active));

export async function render(root) {
  let groups = [];
  let showExpired = false;
  let loaded = false;
  const addBtn = btn('新建临时提额', () => openCreatePanel(groups, load), { kind: 'primary', disabled: true });
  const page = pageHeader(root, {
    title: '临时提额',
    desc: '临时调整资源组上限，或为租户增加指定引擎的并发数，到期自动恢复。',
    actions: [!state.platformAdmin ? h('a', { class: 'btn btn-text', href: '#/changes' }, '变更记录') : null, addBtn],
  });
  const view = segmented({
    label: '显示哪些',
    options: [{ value: 'active', label: '生效中' }, { value: 'recent', label: '含最近 7 天已结束' }],
    value: 'active',
  });
  view.el.addEventListener('change', () => {
    showExpired = view.get() === 'recent';
    load();
  });
  const listEl = h('div');
  page.body.append(toolbar([view.el]), listEl);

  async function load() {
    if (!loaded) listEl.replaceChildren(loadingBlock());
    try {
      const [ov, rg] = await Promise.all([
        api.get(`/api/v1/quota-overrides${query({ ...tenantQuery(), includeExpired: showExpired ? 'true' : 'false' })}`),
        api.get(`/api/v1/resource-groups${query(tenantQuery())}`),
      ]);
      groups = rg.resourceGroups || [];
      addBtn.disabled = false;
      loaded = true;
      listEl.replaceChildren(overridesTable(ov.overrides || [], groups, load, showExpired));
    } catch (e) {
      if (!e.handled) listEl.replaceChildren(errorBlock(e, load, '临时提额'));
    }
  }
  await load();
}

/** “全组并发：10 个 改为 15 个” */
function changes(o, groupsByName) {
  if (isTenantConcurrency(o)) return `增加 ${fmtNum(o.extraConcurrency)} 个${o.account ? '专属' : '共享'}并发`;
  const g = isActive(o) ? groupsByName[o.resourceGroup] : null;
  const parts = [];
  for (const f of FIELDS) {
    if (isNil(o[f.key])) continue;
    const name = o.account ? f.account : f.group;
    const baseField = o.account ? f.accountBase : f.base;
    const now = fmtValue(f.kind, o[f.key]);
    parts.push(g ? `${name}：${fmtValue(f.kind, g[baseField])} 改为 ${now}` : `${name}：改为 ${now}`);
  }
  return parts.length ? h('div', { class: 'lines' }, parts.map((p) => h('div', null, p))) : '—';
}

function overridesTable(list, groups, reload, showExpired) {
  const byName = Object.fromEntries(groups.map((g) => [g.name, g]));
  return dataTable({
    caption: '临时提额',
    rows: list,
    rowClass: (o) => (isActive(o) ? null : 'is-ended'),
    empty: emptyContent(showExpired ? '最近 7 天没有临时提额。' : '现在没有生效中的临时提额。'),
    columns: [
      { label: '适用范围', render: (o) => isTenantConcurrency(o)
        ? [h('span', { class: 'strong' }, tenantName(o.tenant)), sub(`${label(ENGINE_LABEL, o.engine)} · 租户并发`)]
        : [h('span', { class: 'strong' }, o.resourceGroup), showTenantColumn() ? sub(tenantName(o.tenant)) : null] },
      { label: '对谁', render: overrideAudience },
      { label: '调整', render: (o) => changes(o, byName) },
      {
        label: '时间',
        render: (o) => (isActive(o)
          ? [status('ok', fmtLeft(o.expiresAt)), h('span', { class: 'sub', title: fmtFull(o.expiresAt) }, `到 ${fmtDateTime(o.expiresAt)}`)]
          : [status('off', '已结束'), h('span', { class: 'sub', title: fmtFull(o.expiresAt) }, `${fmtDateTime(o.expiresAt)} 结束`)]),
      },
      { label: '原因', priority: 2, render: (o) => [o.reason || '—', o.createdAt ? sub(`${fmtDateTime(o.createdAt)} 创建`) : null] },
    ],
    actions: (o) => (isActive(o) && (!isTenantConcurrency(o) || state.platformAdmin)
      ? btn('提前结束', () => endEarly(o, reload), { kind: 'text', ariaLabel: `提前结束${overrideTarget(o)}的临时提额` })
      : null),
  });
}

function overrideTarget(o) {
  if (isTenantConcurrency(o)) return `${tenantName(o.tenant)} · ${label(ENGINE_LABEL, o.engine)} · ${overrideAudience(o)}`;
  return o.account ? `${o.resourceGroup} 的账号 ${o.account}` : `${o.resourceGroup} 全组`;
}

async function endEarly(o, reload) {
  const who = overrideTarget(o);
  const ok = await confirmAction({
    title: '提前结束这条临时提额？',
    message: isTenantConcurrency(o)
      ? `${who} 的额外并发将减少 ${fmtNum(o.extraConcurrency)} 个。已运行的查询继续执行。`
      : `${who}的上限回到原来的值；用量已经超过原上限时，新查询会马上被拒绝。`,
    confirmText: '提前结束',
  });
  if (!ok) return;
  try {
    await api.del(`/api/v1/quota-overrides/${enc(o.id)}`);
    toast(effect('已结束'));
    reload();
  } catch (e) {
    reportError(e);
  }
}

function openCreatePanel(groups, reload) {
  const byName = Object.fromEntries(groups.map((g) => [g.name, g]));
  const def = groups.find((g) => g.isDefault);
  const form = new Form();
  const scopes = [{ value: 'group', label: '全组' }, { value: 'account', label: '一个账号' }];
  if (state.platformAdmin) scopes.push({ value: 'tenant', label: '租户并发' });
  form.add('scope', radioGroup({ options: scopes, value: 'group' }), { label: '对谁提额' });
  form.add('resourceGroup', selectInput({
    options: [{ value: '', label: '请选择' }, ...groups.map((g) => ({ value: g.name, label: g.isDefault ? `${g.name}（默认）` : g.name }))],
    value: def ? def.name : '',
  }), { label: '资源组', required: true, showIf: (v) => v.scope !== 'tenant' });
  if (state.platformAdmin) {
    const tenantOnly = (v) => v.scope === 'tenant';
    const tenants = tenantChoices();
    form.add('tenant', selectInput({
      options: [{ value: '', label: '请选择' }, ...tenants],
      value: state.tenant || (tenants.length === 1 ? tenants[0].value : ''),
    }), { label: '租户', required: true, showIf: tenantOnly });
    form.add('engine', selectInput({
      options: [{ value: '', label: '请选择' }, { value: 'trino', label: 'Trino' }, { value: 'spark', label: 'Spark' }],
    }), { label: '引擎', required: true, showIf: tenantOnly });
  }
  const account = form.add('account', textInput({ placeholder: '账号名', maxLength: 128 }), {
    label: '账号',
    required: true,
    showIf: (v) => v.scope !== 'group',
    hintIf: (v) => v.scope === 'tenant' ? '选填。留空时全租户共享新增并发，填写后仅该账号能使用。' : '',
  });
  if (state.platformAdmin) {
    form.add('extraConcurrency', withSuffix(numberInput({ min: 1, max: 2147483647, placeholder: '正整数' }), '个'), {
      label: '增加的并发数', required: true, showIf: (v) => v.scope === 'tenant',
    });
  }

  // 新的上限：行是项目，列是“现在”和“改为”。
  const caps = form.section('新的上限', { tip: 'raiseValues' });
  const grid = h('div', { class: 'grid-form', style: { '--cols': 2 } },
    h('span', { class: 'gf-head', 'aria-hidden': 'true' }),
    h('span', { class: 'gf-head', 'aria-hidden': 'true' }, '现在'),
    h('span', { class: 'gf-head', 'aria-hidden': 'true' }, '改为'));
  form.append(grid);
  const rows = {};
  for (const f of FIELDS) {
    const labelEl = h('span', { class: 'gf-label' }, f.group);
    const tipSlot = h('span');
    const nowEl = h('span', { class: 'gf-value' }, '—');
    grid.append(h('span', { class: 'gf-label-wrap', style: { display: 'flex', alignItems: 'center' } }, labelEl, tipSlot), nowEl);
    const control = f.kind === 'conc'
      ? withSuffix(numberInput({ placeholder: '不改' }), '个')
      : durationInput({ units: ['m', 'h'], defaultUnit: 'h', placeholder: '不改' });
    const fld = form.add(f.key, control, { label: '改为', labelPrefix: f.group, labelClass: 'gf-cell-label', into: grid, showIf: (v) => v.scope !== 'tenant' });
    rows[f.key] = { f, fld, labelEl, tipSlot, nowEl };
  }
  const zeroHint = h('p', { class: 'field-hint', hidden: true, 'aria-live': 'polite' }, '并发填 0 表示不限；用量填 0 会拒绝新查询');
  form.append(zeroHint);

  form.section(null);
  form.add('ttlSeconds', durationInput({
    value: 3600,
    units: ['m', 'h', 'd'],
    defaultUnit: 'h',
    placeholder: '',
    min: 60,
    max: MAX_TTL,
    presets: [
      { label: '1 小时', value: 3600 },
      { label: '4 小时', value: 4 * 3600 },
      { label: '1 天', value: 86400 },
      { label: '7 天', value: 7 * 86400 },
    ],
  }), { label: '持续多久', required: true, hint: '1 分钟到 30 天' });
  form.add('reason', textArea({ rows: 2, maxLength: 255, placeholder: '比如：大促期间报表加量，负责人已同意' }), {
    label: '原因',
    required: true,
  });

  // 名字和“现在是多少”随资源组、对谁提额变化。
  let lastScope = null;
  const accountRequired = account.el.querySelector('.req');
  const refreshRows = () => {
    const v = form.rawValues();
    account.required = v.scope === 'account';
    accountRequired.hidden = !account.required;
    account.control.input.setAttribute('aria-required', String(account.required));
    caps.hidden = v.scope === 'tenant';
    const g = byName[v.resourceGroup];
    const perAccount = v.scope === 'account';
    for (const r of Object.values(rows)) {
      const name = perAccount ? r.f.account : r.f.group;
      r.labelEl.textContent = name;
      const prefix = r.fld.el.querySelector('.gf-prefix');
      if (prefix) prefix.textContent = `${name} · `;
      r.nowEl.textContent = g ? fmtValue(r.f.kind, g[perAccount ? r.f.accountBase : r.f.base]) : '—';
      if (lastScope !== v.scope) {
        r.tipSlot.replaceChildren(...(perAccount && r.f.accountTip ? [tip({ text: '这个账号提交查询时，全组的并发按这个值判断。' }, { label: '全组并发说明' })] : []));
      }
    }
    lastScope = v.scope;
    zeroHint.hidden = !FIELDS.some((f) => v[f.key] === 0);
  };
  form.el.addEventListener('change', refreshRows);
  form.el.addEventListener('input', refreshRows);
  refreshRows();

  form.check((v) => (v.scope === 'tenant' || FIELDS.some((f) => !isNil(v[f.key])) ? null : '至少填一项新的上限。'));

  formPanel({
    title: '新建临时提额',
    form,
    onSubmit: async (v) => {
      const body = { ttlSeconds: v.ttlSeconds, reason: v.reason };
      if (v.scope === 'tenant') {
        Object.assign(body, { tenant: v.tenant, engine: v.engine, account: v.account || null, extraConcurrency: v.extraConcurrency });
      } else {
        Object.assign(body, { resourceGroup: v.resourceGroup, account: v.scope === 'account' ? v.account : null });
        for (const f of FIELDS) body[f.key] = isNil(v[f.key]) ? null : v[f.key];
      }
      await api.post('/api/v1/quota-overrides', body);
      reload();
      return { until: new Date(Date.now() + v.ttlSeconds * 1000) };
    },
    doneText: (r) => `${effect('已保存')}，${fmtClock(r.until)} 自动恢复`,
  });
}

