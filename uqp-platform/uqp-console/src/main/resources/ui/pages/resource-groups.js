// 资源组：列表、编辑面板（概览的“编辑”也用它）、迁到别的租户、删除。
// 每个资源组属于一个租户；Trino 转发组和 Spark 池只能选这个租户允许清单里的。

import {
  api, ApiError, state, pageHeader, openPanel, bindForm, formDialog, confirmAction, toast, reportError, effect,
  tenantQuery, tenantName, tenantChoices, defaultTenant, showTenantColumn,
} from '../app.js';
import { h, btn, tag, status, lines, enc, query, rowActions } from '../lib/dom.js';
import { dataTable, loadingBlock, errorBlock, emptyContent, kv, nameCell } from '../components/table.js';
import { moreMenu } from '../components/tip.js';
import { Form, numberInput, textInput, selectInput, checkbox, withSuffix } from '../components/form.js';
import { durationInput } from '../components/duration-input.js';
import { byteInput } from '../components/byte-input.js';
import { fmtSec, fmtBytes, fmtLimitSec, fmtConcLimit } from '../lib/format.js';
import { helpText } from '../lib/help.js';

/** 用量上限的四行：全组字段和每个账号字段。 */
export const USAGE_LIMITS = [
  { label: '今天 Trino CPU', group: 'cpu1dSec', account: 'accountCpu1dSec' },
  { label: '近 7 天 Trino CPU', group: 'cpu7dSec', account: 'accountCpu7dSec' },
  { label: '今天 Spark', group: 'spark1dSec', account: 'accountSpark1dSec' },
  { label: '近 7 天 Spark', group: 'spark7dSec', account: 'accountSpark7dSec' },
];

const NAME_RE = /^[a-z0-9_]{2,64}$/;
const isNil = (v) => v === null || v === undefined;
const muted = (text) => h('span', { class: 'muted' }, text);

export async function render(root) {
  let loaded = false;
  const addBtn = btn('新建资源组', () => openResourceGroupPanel(null, { onSaved: load }), { kind: 'primary', disabled: true });
  const page = pageHeader(root, { title: '资源组', desc: '并发、用量上限和查询去哪跑。', actions: [addBtn] });

  async function load() {
    if (!loaded) page.body.replaceChildren(loadingBlock());
    try {
      const data = await api.get(`/api/v1/resource-groups${query(tenantQuery())}`);
      loaded = true;
      addBtn.disabled = false;
      page.body.replaceChildren(groupsTable(data.resourceGroups || [], load));
    } catch (e) {
      if (!e.handled) page.body.replaceChildren(errorBlock(e, load, '资源组列表'));
    }
  }
  await load();
}

/** 一种用量的全组上限：两行“今天 / 近 7 天”。每个账号的上限在编辑面板里看。 */
function meterCell(g, d1, d7) {
  if (isNil(g[d1]) && isNil(g[d7])) return muted('不限');
  const line = (name, v) => h('div', { class: 'nowrap' }, `${name} `, isNil(v) ? muted('不限') : fmtLimitSec(v));
  return [line('今天', g[d1]), line('近 7 天', g[d7])];
}

function concCell(g) {
  const v = (x) => (isNil(x) || Number(x) === 0 ? muted('不限') : `${Number(x).toLocaleString('zh-CN')} 个`);
  return [h('div', { class: 'nowrap' }, '全组 ', v(g.maxConcurrency)), h('div', { class: 'nowrap' }, '每账号 ', v(g.maxConcurrencyPerAccount))];
}

function routeCell(g) {
  return [
    g.trinoGroup ? h('div', { class: 'nowrap' }, `Trino 转发组 ${g.trinoGroup}`) : h('div', null, status('error', '未选 Trino 转发组')),
    g.sparkPool ? h('div', { class: 'nowrap' }, `Spark 池 ${g.sparkPool}`) : h('div', { class: 'muted' }, '不能跑 Spark'),
  ];
}

function groupsTable(groups, reload) {
  const open = (g) => openResourceGroupPanel(g, { onSaved: reload });
  return dataTable({
    caption: '资源组列表',
    rows: groups,
    empty: emptyContent('还没有资源组。'),
    columns: [
      { label: '资源组', render: (g) => nameCell(g.name, { onOpen: () => open(g), ariaLabel: `编辑资源组 ${g.name}`, tags: g.isDefault ? [tag('默认')] : null }) },
      showTenantColumn() ? { label: '租户', priority: 3, render: (g) => tenantName(g.tenant) } : null,
      { label: '并发', tip: 'concurrency', render: concCell },
      { label: 'Trino CPU 上限', priority: 2, render: (g) => meterCell(g, 'cpu1dSec', 'cpu7dSec') },
      { label: 'Spark 上限', priority: 2, render: (g) => meterCell(g, 'spark1dSec', 'spark7dSec') },
      { label: '去哪跑', priority: 3, render: routeCell },
    ],
    actions: (g) => rowActions(
      btn('编辑', () => open(g), { kind: 'text', ariaLabel: `编辑资源组 ${g.name}` }),
      moreMenu([
        state.platformAdmin
          ? { label: '迁到别的租户', onClick: () => moveGroup(g, reload), disabled: g.isDefault ? '默认资源组不能迁走' : (otherTenants(g.tenant).length ? null : '没有别的租户') }
          : null,
        { label: '删除', danger: true, onClick: () => removeGroup(g, reload), disabled: g.isDefault ? '默认资源组不能删' : null },
      ], { ariaLabel: `资源组 ${g.name} 的更多操作` })),
  });
}

/** 能迁去的租户：除了现在这个以外的。 */
const otherTenants = (current) => tenantChoices().filter((t) => t.value !== current);

function moveGroup(g, reload) {
  const others = otherTenants(g.tenant);
  const form = new Form();
  form.add('tenant', selectInput({ options: [{ value: '', label: '请选择' }, ...others], value: '' }), {
    label: '迁到哪个租户',
    required: true,
    hint: '分组规则随资源组一起迁走',
  });
  formDialog({
    title: `迁移资源组 ${g.name}`,
    subtitle: `现在属于 ${tenantName(g.tenant)}`,
    form,
    submitText: '迁移',
    doneText: effect('已迁移'),
    onSubmit: async (v) => {
      await api.post(`/api/v1/resource-groups/${enc(g.name)}/move`, { tenant: v.tenant });
      reload();
    },
  });
}

async function removeGroup(g, reload, sheet) {
  const ok = await confirmAction({
    title: `删除资源组 ${g.name}？`,
    message: '删除后不能恢复。',
    confirmText: '删除',
  });
  if (!ok) return;
  try {
    await api.del(`/api/v1/resource-groups/${enc(g.name)}`);
    if (sheet) { sheet.markClean(); sheet.close(); }
    toast(effect('已删除'));
    reload();
  } catch (e) {
    reportError(e, { IN_USE: '先改掉用到它的分组规则，或提前结束相关的临时提额，再删除。' });
  }
}

/**
 * 资源组编辑面板。input 可以是资源组对象、资源组名，或 null（新建）。
 */
export async function openResourceGroupPanel(input, { onSaved } = {}) {
  const isNew = input === null || input === undefined;
  const name = isNew ? null : (typeof input === 'string' ? input : input.name);
  const sheet = openPanel({ title: isNew ? '新建资源组' : `编辑资源组 ${name}` });
  sheet.setContent(loadingBlock());
  let rg = !isNew && typeof input === 'object' ? input : null;
  let tenants = {};
  try {
    const [list, ts] = await Promise.all([
      !rg && !isNew ? api.get('/api/v1/resource-groups') : null,
      api.get('/api/v1/tenants'),
    ]);
    if (list) {
      rg = (list.resourceGroups || []).find((g) => g.name === name) || null;
      if (!rg) throw new ApiError(404, 'NOT_FOUND', `资源组 ${name} 已经不存在，可能刚被删了。`);
    }
    tenants = Object.fromEntries((ts.tenants || []).map((t) => [t.id, t]));
  } catch (e) {
    if (e.handled) { sheet.close(); return; }
    if (!sheet.isOpen) return;
    sheet.setContent(errorBlock(e));
    sheet.setFooter(btn('关闭', () => sheet.close()));
    return;
  }
  if (!sheet.isOpen) return;
  if (rg) sheet.setTitle(`编辑资源组 ${rg.name}`, [tenantName(rg.tenant), rg.isDefault ? '默认资源组' : null].filter(Boolean).join(' · '));
  const form = groupForm(rg, tenants);
  sheet.setContent(form.el);
  bindForm(sheet, form, {
    fieldForCode: { NOT_YOUR_TENANT: 'tenant', NAME_TAKEN: 'name' },
    remove: rg
      ? {
        label: '删除资源组',
        disabled: rg.isDefault ? '默认资源组不能删' : null,
        onClick: () => removeGroup(rg, () => { if (onSaved) onSaved(); }, sheet),
      }
      : null,
    onSubmit: async (v) => {
      if (rg) await api.put('/api/v1/resource-groups', groupBody(v, rg));
      else await api.post('/api/v1/resource-groups', groupBody(v, null));
      if (onSaved) onSaved();
    },
  });
}

/** 转发组和池的选项：只能选租户允许清单里的。 */
function targetOptions(tenant, kind) {
  const list = (tenant && (kind === 'trino' ? tenant.trinoGroups : tenant.sparkPools)) || [];
  return list.map((x) => ({ value: x, label: x }));
}

function groupForm(rg, tenants) {
  const isNew = !rg;
  const tenantId = isNew ? defaultTenant() : rg.tenant;
  const first = (t, kind) => { const o = targetOptions(tenants[t], kind); return o.length ? o[0].value : null; };
  const v = rg || { maxConcurrency: 10, maxConcurrencyPerAccount: 3, trinoGroup: first(tenantId, 'trino'), sparkPool: first(tenantId, 'spark') };
  const form = new Form();

  if (isNew) {
    form.add('name', textInput({ maxLength: 64, placeholder: '比如 rg_bi' }), {
      label: '名称',
      required: true,
      hint: '2–64 位小写字母、数字、下划线；建好后不能改',
      validate: (s) => (NAME_RE.test(s) ? null : '要用 2–64 位小写字母、数字、下划线。'),
    });
    form.add('tenant', selectInput({ options: [{ value: '', label: '请选择' }, ...tenantChoices()], value: tenantId }), {
      label: '租户',
      required: true,
    });
  }

  form.section('并发', { tip: 'concurrency' });
  const conc = h('div', { class: 'form-row' });
  form.append(conc);
  form.add('maxConcurrency', withSuffix(numberInput({ value: v.maxConcurrency, blankZero: true }), '个'), { label: '全组', into: conc });
  form.add('maxConcurrencyPerAccount', withSuffix(numberInput({ value: v.maxConcurrencyPerAccount, blankZero: true }), '个'), { label: '每个账号', into: conc });

  form.section('用量上限', { tip: 'usageLimits' });
  const grid = h('div', { class: 'grid-form', style: { '--cols': 2 } },
    h('span', { class: 'gf-head', 'aria-hidden': 'true' }),
    h('span', { class: 'gf-head', 'aria-hidden': 'true' }, '全组'),
    h('span', { class: 'gf-head', 'aria-hidden': 'true' }, '每个账号'));
  form.append(grid);
  for (const row of USAGE_LIMITS) {
    grid.append(h('span', { class: 'gf-label', 'aria-hidden': 'true' }, row.label));
    form.add(row.group, durationInput({ value: v[row.group], units: ['s', 'm', 'h'], defaultUnit: 'h' }), {
      label: '全组', labelPrefix: row.label, labelClass: 'gf-cell-label', into: grid,
    });
    form.add(row.account, durationInput({ value: v[row.account], units: ['s', 'm', 'h'], defaultUnit: 'h' }), {
      label: '每个账号', labelPrefix: row.label, labelClass: 'gf-cell-label', into: grid,
    });
  }
  // 只有填了 0 时才提醒后果。
  const zeroHint = h('p', { class: 'field-hint', hidden: true, 'aria-live': 'polite' }, '填 0 的项会拒绝新查询');
  form.append(zeroHint);
  const syncZero = () => {
    const vals = form.rawValues();
    zeroHint.hidden = !USAGE_LIMITS.some((r) => vals[r.group] === 0 || vals[r.account] === 0);
  };
  form.el.addEventListener('input', syncZero);
  form.el.addEventListener('change', syncZero);

  form.section('去哪跑');
  const trino = selectInput({ options: [{ value: '', label: '请选择' }, ...targetOptions(tenants[tenantId], 'trino')], value: v.trinoGroup || '' });
  form.add('trinoGroup', trino, { label: 'Trino 转发组', required: true, hint: '只列出租户允许的' });
  const spark = selectInput({ options: [{ value: '', label: '不指定（不能跑 Spark）' }, ...targetOptions(tenants[tenantId], 'spark')], value: v.sparkPool || '' });
  form.add('sparkPool', spark, { label: 'Spark 池' });
  if (isNew) {
    form.field('tenant').control.input.addEventListener('change', () => {
      const t = tenants[form.field('tenant').control.get()];
      trino.setOptions([{ value: '', label: '请选择' }, ...targetOptions(t, 'trino')], false);
      spark.setOptions([{ value: '', label: '不指定（不能跑 Spark）' }, ...targetOptions(t, 'spark')], false);
      const o = targetOptions(t, 'trino');
      if (o.length) trino.set(o[0].value);
    });
  }

  if (!(rg && rg.isDefault)) {
    form.add('isDefault', checkbox({ label: '设为本租户的默认资源组', checked: false }), {
      tip: 'defaultGroup',
      hint: '原来的默认资源组会自动取消',
    });
  }

  form.more('单个查询的上限', { hint: helpText('queryLimits') });
  const r1 = h('div', { class: 'form-row' });
  const r2 = h('div', { class: 'form-row' });
  form.append(r1, r2);
  form.add('trinoMaxRunTimeSec', durationInput({ value: v.trinoMaxRunTimeSec, units: ['s', 'm', 'h'], defaultUnit: 'm', min: 1, placeholder: '按平台上限' }), { label: 'Trino 最长运行', into: r1 });
  form.add('trinoMaxCpuTimeSec', durationInput({ value: v.trinoMaxCpuTimeSec, units: ['s', 'm', 'h'], defaultUnit: 'm', min: 1 }), { label: 'Trino 最多用 CPU', into: r1 });
  form.add('trinoMaxScanBytes', byteInput({ value: v.trinoMaxScanBytes, defaultUnit: 'GiB', min: 1 }), { label: 'Trino 最多扫描', into: r2 });
  form.add('trinoMaxMemoryBytes', byteInput({ value: v.trinoMaxMemoryBytes, defaultUnit: 'MiB', min: 1 }), { label: 'Trino 最多用内存', into: r2 });
  form.add('sparkMaxRunTimeSec', durationInput({ value: v.sparkMaxRunTimeSec, units: ['s', 'm', 'h'], defaultUnit: 'h', placeholder: '按平台上限', min: 1 }), {
    label: 'Spark 最长运行',
  });
  return form;
}

function groupBody(v, rg) {
  // 并发留空表示不限：网关只在大于 0 时检查，所以发 0。原来就是空的保持不动。
  const conc = (x, orig) => {
    if (x !== null && x !== undefined) return x;
    if (rg && (orig === null || orig === undefined)) return null;
    return 0;
  };
  const body = {
    name: rg ? rg.name : v.name,
    // 默认资源组不显示这个勾选框，照旧发 true。
    isDefault: rg && rg.isDefault ? true : Boolean(v.isDefault),
    ...(rg ? {} : { tenant: v.tenant }),
    maxConcurrency: conc(v.maxConcurrency, rg && rg.maxConcurrency),
    maxConcurrencyPerAccount: conc(v.maxConcurrencyPerAccount, rg && rg.maxConcurrencyPerAccount),
    trinoMaxRunTimeSec: v.trinoMaxRunTimeSec,
    trinoMaxCpuTimeSec: v.trinoMaxCpuTimeSec,
    trinoMaxScanBytes: v.trinoMaxScanBytes,
    trinoMaxMemoryBytes: v.trinoMaxMemoryBytes,
    sparkMaxRunTimeSec: v.sparkMaxRunTimeSec,
    trinoGroup: v.trinoGroup || null,
    sparkPool: v.sparkPool || null,
  };
  for (const row of USAGE_LIMITS) {
    body[row.group] = v[row.group];
    body[row.account] = v[row.account];
  }
  return body;
}

/** 一个资源组的全部上限，给试算用。 */
export function limitsView(rg) {
  const nul = (x) => x === null || x === undefined;
  const rows = [
    { name: '并发', group: fmtConcLimit(rg.maxConcurrency), account: fmtConcLimit(rg.maxConcurrencyPerAccount) },
    ...USAGE_LIMITS.map((r) => ({ name: r.label, group: fmtLimitSec(rg[r.group]), account: fmtLimitSec(rg[r.account]) })),
  ];
  return h('div', null,
    dataTable({
      caption: '生效上限',
      rows,
      columns: [
        { label: '上限', key: 'name' },
        { label: '全组', key: 'group' },
        { label: '每个账号', key: 'account' },
      ],
    }),
    h('div', { style: { marginTop: '12px' } }, kv([
      ['单个 Trino 查询', lines([
        `最长运行 ${nul(rg.trinoMaxRunTimeSec) ? '按平台上限' : fmtSec(rg.trinoMaxRunTimeSec)}`,
        `CPU ${nul(rg.trinoMaxCpuTimeSec) ? '不限' : fmtSec(rg.trinoMaxCpuTimeSec)} · 扫描 ${nul(rg.trinoMaxScanBytes) ? '不限' : fmtBytes(rg.trinoMaxScanBytes)} · 内存 ${nul(rg.trinoMaxMemoryBytes) ? '不限' : fmtBytes(rg.trinoMaxMemoryBytes)}`,
      ])],
      ['单个 Spark 查询', `最长运行 ${nul(rg.sparkMaxRunTimeSec) ? '按平台上限' : fmtSec(rg.sparkMaxRunTimeSec)}`],
      ['Trino 转发组', rg.trinoGroup || status('error', '未选，Trino 查询会被拒绝')],
      ['Spark 池', rg.sparkPool || '不指定（不能跑 Spark）'],
    ], { compact: true })));
}
