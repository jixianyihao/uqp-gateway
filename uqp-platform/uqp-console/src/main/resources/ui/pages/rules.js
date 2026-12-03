// 分组规则：按优先级排列、读得懂的条件、增删改，以及“试算”。
// 规则属于它的资源组所在的租户：网关先定租户，再只看这个租户的规则和默认资源组；优先级在租户内不重复。

import {
  api, ApiError, state, pageHeader, openPanel, formPanel, confirmAction, toast, reportError, effect, zoneLabel, sentence,
  tenantQuery, tenantName, showTenantColumn,
} from '../app.js';
import { h, fill, btn, status, enc, uid, query, rowActions } from '../lib/dom.js';
import { dataTable, loadingBlock, errorBlock, emptyContent, kv, notice } from '../components/table.js';
import { moreMenu } from '../components/tip.js';
import { Form, numberInput, selectInput, checkboxGroup, textInput, dateTimeInput } from '../components/form.js';
import { tagInput } from '../components/tag-input.js';
import { WORKLOAD_LABEL, WORKLOAD_OPTIONS, fmtDateTime, joinList, label } from '../lib/format.js';
import { limitsView } from './resource-groups.js';

const WINDOW_RE = /^(\d{2}):(\d{2})-(\d{2}):(\d{2})$/;

/** “9:00~18:00” → “09:00-18:00”。 */
function normalizeWindow(s) {
  return s.replace(/[~～–—至]/g, '-')
    .replace(/\s+/g, '')
    .replace(/(^|-)(\d):/g, (_, lead, digit) => `${lead}0${digit}:`);
}

function checkWindow(s) {
  const m = WINDOW_RE.exec(s);
  if (!m) return '时间段写成 09:00-18:00 这样。';
  const [h1, m1, h2, m2] = m.slice(1).map(Number);
  if (h1 > 23 || h2 > 23 || m1 > 59 || m2 > 59) return '小时是 00–23，分钟是 00–59。';
  return null;
}

/** 把一条规则的条件说成一句话，例如“账号是 alice 或 bob，且负载类型是人工查询”。 */
export function rulePhrase(r, dsNames = {}) {
  const or = (arr, f = (x) => x) => arr.map(f).join(' 或 ');
  const parts = [];
  if (r.accounts && r.accounts.length) parts.push(`账号是 ${or(r.accounts)}`);
  if (r.dataRoles && r.dataRoles.length) parts.push(`有数据角色 ${or(r.dataRoles)}`);
  if (r.depts && r.depts.length) parts.push(`属于部门 ${or(r.depts)}（含下级）`);
  if (r.workloads && r.workloads.length) parts.push(`负载类型是${or(r.workloads, (w) => WORKLOAD_LABEL[w] || w)}`);
  if (r.dataSources && r.dataSources.length) {
    parts.push(`数据源是 ${or(r.dataSources, (c) => (dsNames[c] ? `${dsNames[c]}（${c}）` : c))}`);
  }
  if (r.timeWindows && r.timeWindows.length) parts.push(`时间在 ${or(r.timeWindows)} 内`);
  return parts.length ? parts.join('，且') : '所有查询';
}

function suggestPriority(rules) {
  if (!rules.length) return 10;
  const max = Math.max(...rules.map((r) => Number(r.priority) || 0));
  return (Math.floor(max / 10) + 1) * 10;
}

export async function render(root) {
  let data = null;
  const previewBtn = btn('试算', () => data && openPreview(data), { disabled: true });
  const addBtn = btn('新建分组规则', () => data && openRulePanel(null, data, load), { kind: 'primary', disabled: true });
  const page = pageHeader(root, {
    title: '分组规则',
    tip: 'rules',
    desc: '决定查询进哪个资源组。',
    actions: [previewBtn, addBtn],
  });
  page.body.append(loadingBlock());

  async function load() {
    try {
      const [rules, rgs, ds, sa] = await Promise.all([
        api.get(`/api/v1/rules${query(tenantQuery())}`),
        api.get(`/api/v1/resource-groups${query(tenantQuery())}`),
        api.get('/api/v1/datasources').catch((e) => { if (e.handled) throw e; return null; }),
        api.get('/api/v1/service-accounts').catch((e) => { if (e.handled) throw e; return null; }),
      ]);
      data = {
        rules: rules.rules || [],
        groups: rgs.resourceGroups || [],
        datasources: (ds && ds.datasources) || [],
        accounts: ((sa && sa.serviceAccounts) || []).map((a) => a.account),
      };
      previewBtn.disabled = false;
      addBtn.disabled = false;
      page.body.replaceChildren(rulesTable(data, load));
    } catch (e) {
      if (!e.handled) page.body.replaceChildren(errorBlock(e, load, '分组规则'));
    }
  }
  await load();
}

function dsNameMap(datasources) {
  return Object.fromEntries(datasources.map((d) => [String(d.cid), d.name]));
}

function rulesTable(data, reload) {
  const groupNames = new Set(data.groups.map((g) => g.name));
  const dsNames = dsNameMap(data.datasources);
  const defaults = data.groups.filter((g) => g.isDefault);
  const def = state.tenant ? defaults[0] : null;
  const withTenant = showTenantColumn();
  const open = (r) => openRulePanel(r, data, reload);
  const fallback = def ? `默认资源组 ${def.name}` : '各租户的默认资源组';
  return dataTable({
    caption: '分组规则，按优先级排列',
    rows: data.rules,
    empty: emptyContent(`还没有分组规则，查询都进${fallback}。`),
    columns: [
      { label: '优先级', num: true, width: '80px', render: (r) => h('button', { type: 'button', class: 'name-link', onClick: () => open(r), 'aria-label': `编辑优先级 ${r.priority} 的规则` }, String(r.priority)) },
      withTenant ? { label: '租户', priority: 3, render: (r) => tenantName(r.tenant) } : null,
      { label: '条件', render: (r) => rulePhrase(r, dsNames) },
      {
        label: '进入资源组',
        render: (r) => (groupNames.has(r.resourceGroup)
          ? r.resourceGroup
          : [h('div', null, r.resourceGroup), status('error', '资源组不存在，这条不起作用')]),
      },
    ],
    actions: (r) => rowActions(
      btn('编辑', () => open(r), { kind: 'text', ariaLabel: `编辑优先级 ${r.priority} 的规则` }),
      moreMenu([{ label: '删除', danger: true, onClick: () => removeRule(r, data, reload) }], { ariaLabel: `优先级 ${r.priority} 的规则的更多操作` })),
    // 规则都不满足时去哪：放在表格最后一行，灰字。
    summary: ['', withTenant ? '' : null, '其余查询', fallback, ''].filter((x) => x !== null),
  });
}

function openRulePanel(rule, data, reload) {
  const isNew = !rule;
  const dsNames = dsNameMap(data.datasources);
  const tenantOf = Object.fromEntries(data.groups.map((g) => [g.name, g.tenant]));
  // 优先级只在同一个租户里不能重复。
  const takenIn = (tenant) => new Set(data.rules.filter((r) => (!rule || r.id !== rule.id) && r.tenant === tenant).map((r) => Number(r.priority)));
  const form = new Form();
  const top = h('div', { class: 'form-row' });
  form.append(top);
  form.add('priority', numberInput({ value: rule ? rule.priority : suggestPriority(data.rules), placeholder: '' }), {
    label: '优先级',
    required: true,
    into: top,
    hint: '越小越先匹配',
    validate: (v, values) => (takenIn(tenantOf[values.resourceGroup]).has(Number(v)) ? `这个租户里优先级 ${v} 已被另一条规则使用，请换一个数字。` : null),
  });
  const several = new Set(data.groups.map((g) => g.tenant)).size > 1;
  form.add('resourceGroup', selectInput({
    options: [{ value: '', label: '请选择' }, ...data.groups.map((g) => ({
      value: g.name,
      label: `${g.name}${g.isDefault ? '（默认）' : ''}${several ? ` · ${tenantName(g.tenant)}` : ''}`,
    }))],
    value: rule ? rule.resourceGroup : '',
  }), { label: '进入资源组', required: true, into: top });

  form.section('条件', { tip: 'ruleConditions' });
  form.add('accounts', tagInput({
    value: rule && rule.accounts,
    suggestions: data.accounts.map((a) => ({ value: a })),
    placeholder: '账号名，回车添加',
  }), { label: '账号', hint: '区分大小写' });
  form.add('dataRoles', tagInput({ value: rule && rule.dataRoles, placeholder: '数据角色，回车添加' }), { label: '数据角色' });
  form.add('depts', tagInput({ value: rule && rule.depts, placeholder: '部门编号，回车添加' }), { label: '部门', hint: '含下级部门' });
  form.add('workloads', checkboxGroup({ options: WORKLOAD_OPTIONS, values: (rule && rule.workloads) || [] }), {
    label: '负载类型',
    tip: 'ruleWorkload',
  });
  const current = (rule && rule.dataSources) || [];
  if (data.datasources.length) {
    // 从列表里勾选数据源（显示名字，存 cid）；规则里有、列表里已经没有的也列出来。
    const known = new Set(data.datasources.map((d) => String(d.cid)));
    const options = [
      ...data.datasources.map((d) => ({ value: String(d.cid), label: `${d.name}（${d.cid}）` })),
      ...current.filter((c) => !known.has(String(c))).map((c) => ({ value: String(c), label: `${c}（已不存在）` })),
    ];
    form.add('dataSources', checkboxGroup({ options, values: current.map(String) }), { label: '数据源' });
  } else {
    form.add('dataSources', tagInput({ value: current, placeholder: '数据源 cid，回车添加' }), { label: '数据源' });
  }
  form.add('timeWindows', tagInput({
    value: rule && rule.timeWindows,
    validate: checkWindow,
    normalize: normalizeWindow,
    placeholder: '09:00-18:00',
  }), { label: '时间段', hint: `${zoneLabel()}；可跨午夜，如 22:00-06:00` });

  const summary = h('p', { class: 'preview preview-pinned', 'aria-live': 'polite' });
  const update = () => {
    const v = form.values();
    const phrase = rulePhrase(v, dsNames);
    const who = phrase === '所有查询' ? '所有查询' : `满足“${phrase}”的查询`;
    summary.textContent = v.resourceGroup ? `${who}进资源组 ${v.resourceGroup}。` : `${who}进哪个资源组：还没选。`;
  };
  form.el.addEventListener('input', update);
  form.el.addEventListener('change', update);
  update();

  const sheet = formPanel({
    title: isNew ? '新建分组规则' : `编辑分组规则（优先级 ${rule.priority}）`,
    subtitle: rule && showTenantColumn() ? tenantName(rule.tenant) : null,
    form,
    fieldForCode: { PRIORITY_TAKEN: 'priority' },
    remove: rule ? { label: '删除规则', onClick: () => removeRule(rule, data, reload, sheet) } : null,
    onSubmit: async (v) => {
      const body = {
        priority: v.priority,
        resourceGroup: v.resourceGroup,
        accounts: v.accounts,
        dataRoles: v.dataRoles,
        depts: v.depts,
        workloads: v.workloads,
        dataSources: v.dataSources,
        timeWindows: v.timeWindows,
      };
      if (isNew) await api.post('/api/v1/rules', body);
      else await api.put(`/api/v1/rules/${enc(rule.id)}`, body);
      reload();
    },
  });
  sheet.footer.before(summary);
}

async function removeRule(r, data, reload, sheet) {
  const ok = await confirmAction({
    title: `删除优先级 ${r.priority} 的规则？`,
    message: [
      `“${rulePhrase(r, dsNameMap(data.datasources))}”的查询以后改按后面的规则或默认资源组分组。`,
      '删错了可以在“变更记录”里恢复。',
    ],
    confirmText: '删除',
  });
  if (!ok) return;
  try {
    await api.del(`/api/v1/rules/${enc(r.id)}`);
    if (sheet) { sheet.markClean(); sheet.close(); }
    toast(effect('已删除'));
    reload();
  } catch (e) {
    reportError(e);
  }
}

/* ---------------- 试算 ---------------- */

function openPreview(data) {
  const dsNames = dsNameMap(data.datasources);
  const listId = uid('preview-accounts');
  const form = new Form();
  form.add('account', textInput({ list: listId, placeholder: '比如 alice 或 svc_etl_orders', maxLength: 128 }), {
    label: '账号',
    required: true,
  });
  form.add('workload', selectInput({ options: [{ value: '', label: '按账号自动判断' }, ...WORKLOAD_OPTIONS], value: '' }), {
    label: '负载类型',
    tip: 'ruleWorkload',
  });
  form.add('dataSource', selectInput({
    options: [{ value: '', label: '不指定' }, ...data.datasources.map((d) => ({ value: String(d.cid), label: `${d.name}（${d.cid}）` }))],
    value: '',
  }), { label: '数据源' });
  form.add('at', dateTimeInput(), { label: '时间', hint: `${zoneLabel()}；留空表示现在` });

  const result = h('div', { class: 'preview-result', 'aria-live': 'polite' });
  const sheet = openPanel({ title: '试算', subtitle: '只试算，不改设置。', trackDirty: false });
  sheet.setContent(h('datalist', { id: listId }, data.accounts.map((a) => h('option', { value: a }))), form.el, result);
  const runBtn = h('button', { type: 'submit', class: 'btn btn-primary', form: form.id }, '试算');
  sheet.setFooter(btn('关闭', () => sheet.close()), runBtn);
  form.onSubmit = async () => {
    if (runBtn.disabled || !form.validate()) return;
    const v = form.values();
    const body = { account: v.account };
    if (v.workload) body.workload = v.workload;
    if (v.dataSource) body.dataSource = v.dataSource;
    // 不带时区发出去：服务端按网关判断时间段的时区来读，和规则里写的时间段对得上。
    if (v.at) body.at = v.at;
    runBtn.disabled = true;
    runBtn.textContent = '试算中…';
    try {
      const r = await api.post('/api/v1/rules/preview', body);
      fill(result, previewResult(r, data, dsNames, v.at));
      result.scrollIntoView({ block: 'nearest' });
    } catch (e) {
      if (e instanceof ApiError && !e.handled) form.applyApiError(e, e.field);
      else reportError(e);
    } finally {
      runBtn.disabled = false;
      runBtn.textContent = '试算';
    }
  };
}

function previewResult(r, data, dsNames, enteredAt) {
  let verdict;
  const tenant = tenantName(r.tenant);
  if (r.reason === 'RULE' && r.matchedRule) verdict = `属于租户 ${tenant}，命中优先级 ${r.matchedRule.priority} 的规则，进资源组 ${r.resourceGroup}。`;
  else if (r.reason === 'DEFAULT') verdict = `属于租户 ${tenant}，没有命中规则，进默认资源组 ${r.resourceGroup}。`;
  else verdict = `属于租户 ${tenant}，没有命中规则，这个租户也没有默认资源组：查询会被拒绝。`;
  const matched = r.matchedRule ? data.rules.find((x) => String(x.id) === String(r.matchedRule.id)) : null;
  const ds = r.dataSource ? (dsNames[r.dataSource] ? `${dsNames[r.dataSource]}（${r.dataSource}）` : r.dataSource) : '不指定';
  const overrides = r.overridesApplied || [];
  const warnings = r.warnings || [];
  return [
    h('h3', { class: 'sub-title' }, '结果'),
    h('p', { class: 'verdict' }, verdict),
    matched ? h('p', { class: 'muted' }, `规则条件：${rulePhrase(matched, dsNames)}`) : null,
    warnings.map((w) => notice(sentence(w))),
    h('div', { style: { marginTop: '12px' } }, kv([
      ['账号', `${r.account}（${r.accountType === 'SERVICE' ? '服务账号' : '人'}）`],
      ['负载类型', label(WORKLOAD_LABEL, r.workload)],
      ['数据角色', joinList(r.dataRoles, '没有')],
      ['部门', r.deptPath && r.deptPath.length ? r.deptPath.join(' / ') : '读不到'],
      ['数据源', ds],
      ['时间', enteredAt ? `${enteredAt.replace('T', ' ')}（${zoneLabel()}）` : `现在（${fmtDateTime(r.at)}）`],
      ['临时提额', overrides.length ? `${overrides.length} 条生效中，下面的上限已算上` : '没有'],
    ], { compact: true })),
    h('h3', { class: 'sub-title', style: { marginTop: '16px' } }, '生效上限'),
    r.effective ? limitsView(r.effective) : h('p', { class: 'muted' }, '没有资源组，查询会被拒绝。'),
  ];
}
