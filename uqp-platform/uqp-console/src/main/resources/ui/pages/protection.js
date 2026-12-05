// 保护上限（平台管理员），分四个页签：Spark 池（总并发）、单查询上限（平台）、护库规则（扩展库，数据源 × 负载类型）、
// Adapter（Adapter 组的分配方式，和每台 Adapter 的并发上限）。

import { api, pageHeader, formPanel, formDialog, openModal, confirmAction, toast, reportError, effect, replaceParams, tenantName, state } from '../app.js';
import { h, btn, sub, status, enc, query, rowActions } from '../lib/dom.js';
import { dataTable, loadingBlock, errorBlock, emptyContent, section, facts, nameCell, tabs } from '../components/table.js';
import { tip, moreMenu } from '../components/tip.js';
import { Form, numberInput, selectInput, textInput, radioGroup, withSuffix } from '../components/form.js';
import { durationInput } from '../components/duration-input.js';
import { byteInput } from '../components/byte-input.js';
import {
  fmtSec, fmtBytes, fmtNum, label, joinList,
  WORKLOAD_LABEL, WORKLOAD_OPTIONS, ENTRY_LABEL, KIND_LABEL, STRATEGY_LABEL, ADAPTER_STRATEGY_OPTIONS, ENGINE_LABEL, DB_ENGINES,
} from '../lib/format.js';

const POOL_RE = /^[a-z0-9][a-z0-9_-]{1,63}$/;
/** 网关在 Spark 的 Adapter 组没有设每台上限时按 20 个算。 */
const SPARK_INSTANCE_DEFAULT = 20;
const TABS = [
  { id: 'pools', label: 'Spark 池' },
  { id: 'ceiling', label: '单查询上限' },
  { id: 'guards', label: '护库规则' },
  { id: 'adapters', label: 'Adapter' },
];

export async function render(root, ctx) {
  const page = pageHeader(root, { title: '保护上限', desc: '全平台共用的上限，不分租户。' });
  const panels = Object.fromEntries(TABS.map((t) => [t.id, h('div', { class: 'tab-panel', role: 'tabpanel', hidden: true })]));
  const actionSlot = h('div', { class: 'tab-actions' });

  let ceilingValue = null;
  let guardData = { rules: [], datasources: [] };
  let capData = { caps: [], groups: [], datasources: [] };
  const actions = {
    pools: () => [
      btn('连通探测', () => openProbeDialog(), { kind: 'secondary' }),
      btn('新建 Spark 池', () => openPoolDialog(null, loadPools), { kind: 'primary' }),
    ],
    ceiling: () => [btn('编辑', () => ceilingValue && openCeilingDialog(ceilingValue, loadCeiling), { kind: 'primary' })],
    guards: () => [btn('新建护库规则', () => openGuardPanel(null, guardData, loadGuards), { kind: 'primary' })],
    // Adapter 组是部署时登记的，不能新建；“新建并发上限”放在它所属的那一节上。
    adapters: () => [],
  };

  const t = tabs(TABS, {
    selected: ctx.params.get('tab') || 'pools',
    label: '保护上限分类',
    onSelect: (id, user) => {
      for (const [k, p] of Object.entries(panels)) p.hidden = k !== id;
      actionSlot.replaceChildren(...actions[id]());
      if (user) replaceParams({ tab: id === 'pools' ? null : id });
    },
  });
  for (const [k, p] of Object.entries(panels)) p.setAttribute('aria-labelledby', t.tabId(k));

  // 每个页签里的内容
  const poolsBody = h('div', null, loadingBlock());
  panels.pools.append(poolsBody);
  const ceilingBody = h('div', null, loadingBlock());
  panels.ceiling.append(ceilingBody);
  const guardsBody = h('div', null, loadingBlock());
  panels.guards.append(h('p', { class: 'tab-intro' }, 'MySQL、ClickHouse、Doris 这类扩展库，单个查询的上限。'), guardsBody);
  const groupsSec = section({ title: 'Adapter 组' });
  const capsSec = section({
    title: '每台 Adapter 的并发上限',
    tip: 'adapterCap',
    actions: [btn('新建并发上限', () => openCapDialog(null, capData, loadCaps), { kind: 'primary' })],
  });
  groupsSec.body.append(loadingBlock());
  capsSec.body.append(loadingBlock());
  panels.adapters.append(groupsSec.el, capsSec.el);

  page.body.append(h('div', { class: 'tab-bar' }, t.el, actionSlot), ...Object.values(panels));
  t.select(t.current());

  async function loadCeiling() {
    try {
      ceilingValue = await api.get('/api/v1/query-ceiling');
      ceilingBody.replaceChildren(h('div', { style: { maxWidth: '560px' } }, facts([
        [h('span', null, '单个 Trino 查询最长运行', tip('queryCeiling', { label: '单查询上限说明' })), fmtSec(ceilingValue.trinoMaxRunTimeSec)],
        ['单个 Spark 查询最长运行', fmtSec(ceilingValue.sparkMaxRunTimeSec)],
      ])));
    } catch (e) {
      if (!e.handled) ceilingBody.replaceChildren(errorBlock(e, loadCeiling, '单查询上限'));
    }
  }

  async function loadPools() {
    try {
      const d = await api.get('/api/v1/spark-pools');
      poolsBody.replaceChildren(poolsTable(d.sparkPools || [], loadPools));
    } catch (e) {
      if (!e.handled) poolsBody.replaceChildren(errorBlock(e, loadPools, 'Spark 池'));
    }
  }

  async function loadGuards() {
    try {
      const [g, ds] = await Promise.all([
        api.get('/api/v1/guard-rules'),
        api.get('/api/v1/datasources').catch((e) => { if (e.handled) throw e; return null; }),
      ]);
      guardData = { rules: g.guardRules || [], datasources: (ds && ds.datasources) || [] };
      guardsBody.replaceChildren(guardsTable(guardData, loadGuards));
    } catch (e) {
      if (!e.handled) guardsBody.replaceChildren(errorBlock(e, loadGuards, '护库规则'));
    }
  }

  async function loadCaps() {
    try {
      const [c, ag, ds] = await Promise.all([
        api.get('/api/v1/adapter-caps'),
        api.get('/api/v1/adapter-groups'),
        api.get('/api/v1/datasources').catch((e) => { if (e.handled) throw e; return null; }),
      ]);
      capData = { caps: c.adapterCaps || [], groups: ag.adapterGroups || [], datasources: (ds && ds.datasources) || [] };
      capsSec.body.replaceChildren(capsTable(capData, loadCaps));
    } catch (e) {
      if (!e.handled) capsSec.body.replaceChildren(errorBlock(e, loadCaps, '并发上限'));
    }
  }

  async function loadAdapters() {
    try {
      const d = await api.get('/api/v1/adapter-groups');
      groupsSec.body.replaceChildren(adaptersTable(d.adapterGroups || [], loadAdapters));
    } catch (e) {
      if (!e.handled) groupsSec.body.replaceChildren(errorBlock(e, loadAdapters, 'Adapter 组'));
    }
  }

  await Promise.all([loadPools(), loadCeiling(), loadGuards(), loadCaps(), loadAdapters()]);
}

function openCeilingDialog(c, reload) {
  const form = new Form();
  form.add('trinoMaxRunTimeSec', durationInput({ value: c.trinoMaxRunTimeSec, units: ['m', 'h', 'd'], defaultUnit: 'h', min: 1, placeholder: '' }), {
    label: '单个 Trino 查询最长运行',
    required: true,
  });
  form.add('sparkMaxRunTimeSec', durationInput({ value: c.sparkMaxRunTimeSec, units: ['m', 'h', 'd'], defaultUnit: 'h', min: 1, placeholder: '' }), {
    label: '单个 Spark 查询最长运行',
    required: true,
  });
  formDialog({
    title: '编辑单查询上限',
    form,
    onSubmit: async (v) => {
      await api.put('/api/v1/query-ceiling', v);
      reload();
    },
  });
}

/* ---------------- Spark 池 ---------------- */

const poolLimitText = (v) => (Number(v) > 0 ? `${fmtNum(v)} 个` : h('span', { class: 'muted' }, '不限'));

function poolsTable(list, reload) {
  const open = (p) => openPoolDialog(p, reload);
  return dataTable({
    caption: 'Spark 池',
    rows: list,
    empty: emptyContent('还没有 Spark 池，Spark 查询会被拒绝。'),
    columns: [
      { label: 'Spark 池', render: (p) => nameCell(p.name, { onOpen: () => open(p), ariaLabel: `编辑 Spark 池 ${p.name}` }) },
      { label: '并发上限', tip: 'sparkPool', num: true, render: (p) => poolLimitText(p.maxConcurrency) },
      { label: '用它的 Adapter 组', render: (p) => joinList(p.adapterGroups, '—') },
    ],
    actions: (p) => rowActions(
      btn('编辑', () => open(p), { kind: 'text', ariaLabel: `编辑 Spark 池 ${p.name}` }),
      moreMenu([{ label: '删除', danger: true, onClick: () => removePool(p, reload) }], { ariaLabel: `Spark 池 ${p.name} 的更多操作` })),
  });
}

function openPoolDialog(pool, reload) {
  const form = new Form();
  if (!pool) {
    form.add('name', textInput({ placeholder: '比如 pool-b', maxLength: 64 }), {
      label: '名称',
      required: true,
      hint: '2–64 位小写字母、数字、短横线、下划线；建好后不能改',
      validate: (s) => (POOL_RE.test(s) ? null : '要用 2–64 位小写字母、数字、短横线或下划线，以字母或数字开头。'),
    });
  }
  // 不限的池在接口里是 null，这里显示成 0，原样保存时不会被“必填”拦住。
  form.add('maxConcurrency', withSuffix(numberInput({ value: pool ? (pool.maxConcurrency ?? 0) : 8, placeholder: '' }), '个'), {
    label: '并发上限',
    tip: 'sparkPool',
    required: true,
    hint: '0 = 不限',
  });
  formDialog({
    title: pool ? `编辑 Spark 池 ${pool.name}` : '新建 Spark 池',
    form,
    onSubmit: async (v) => {
      await api.put('/api/v1/spark-pools', { name: pool ? pool.name : v.name, maxConcurrency: v.maxConcurrency });
      reload();
    },
  });
}

async function removePool(p, reload) {
  const ok = await confirmAction({
    title: `删除 Spark 池 ${p.name}？`,
    message: '删除后不能恢复。',
    confirmText: '删除',
  });
  if (!ok) return;
  try {
    await api.del(`/api/v1/spark-pools/${enc(p.name)}`);
    toast(effect('已删除'));
    reload();
  } catch (e) {
    reportError(e, { IN_USE: '先在资源组里换掉它；Adapter 组用到它时要先改部署配置。' });
  }
}

function openProbeDialog() {
  const sheet = openModal({ title: 'Spark Connect 连通探测' });
  const endpoint = textInput({ placeholder: 'sc://spark-pool-a.uqp.svc.cluster.local:15002', maxLength: 256, size: 'wide' });
  const resultSlot = h('div', { style: { marginTop: '12px' } });
  const form = new Form();
  form.add('endpoint', endpoint, {
    label: 'Spark Connect 地址',
    required: true,
    hint: '仅发起 2 秒 TCP 连通探测，不调用 Kubernetes API',
    validate: (s) => (s.startsWith('sc://') ? null : '地址必须以 sc:// 开头'),
  });
  const probeBtn = btn('开始探测', async () => {
    if (!form.validate()) return;
    probeBtn.disabled = true;
    probeBtn.textContent = '探测中…';
    resultSlot.replaceChildren(loadingBlock('正在测试 TCP 连通性…'));
    try {
      const r = await api.post('/api/v1/spark-pools/probe', { endpoint: endpoint.get() });
      resultSlot.replaceChildren(facts([
        ['连通结果', r.reachable ? status('ok', '可达') : status('error', '不可达')],
        ['目标地址', `${r.host}:${r.port}`],
        ['耗时', `${fmtNum(r.latencyMs)} ms`],
        ['说明', r.message || '—'],
      ]));
    } catch (e) {
      if (!e.handled) resultSlot.replaceChildren(errorBlock(e));
    } finally {
      probeBtn.disabled = false;
      probeBtn.textContent = '开始探测';
    }
  }, { kind: 'primary' });
  sheet.setContent(h('div', null, form.el, resultSlot));
  sheet.setFooter(btn('关闭', () => sheet.close()), probeBtn);
}

/* ---------------- 护库规则 ---------------- */

function dsText(cid, names) {
  if (cid === '*') return h('span', { class: 'muted' }, '其余数据源');
  return names[cid] ? [names[cid], sub(`cid ${cid}`)] : `cid ${cid}`;
}

const workloadText = (w) => (w === '*' ? h('span', { class: 'muted' }, '其余负载类型') : label(WORKLOAD_LABEL, w));
const workloadPlain = (w) => (w === '*' ? '其余负载类型' : label(WORKLOAD_LABEL, w));

function guardsTable(data, reload) {
  const names = Object.fromEntries(data.datasources.map((d) => [String(d.cid), d.name]));
  // 具体的排在前面，“其余”排在后面。
  const rows = [...data.rules].sort((a, b) => {
    const k = (r) => `${r.dataSource === '*' ? '1' : '0'}${r.dataSource}|${r.workload === '*' ? '1' : '0'}${r.workload}`;
    return k(a).localeCompare(k(b));
  });
  const open = (r) => openGuardPanel(r, data, reload);
  return dataTable({
    caption: '护库规则',
    rows,
    empty: emptyContent('还没有护库规则，扩展库按默认值保护。'),
    columns: [
      {
        label: '数据源',
        tip: 'other',
        render: (r) => {
          const ds = String(r.dataSource);
          const name = ds === '*' ? '其余数据源' : (names[ds] || `cid ${ds}`);
          return nameCell(name, {
            onOpen: () => open(r),
            ariaLabel: `编辑护库规则 ${name} ${workloadPlain(r.workload)}`,
            sub: ds !== '*' && names[ds] ? `cid ${ds}` : null,
          });
        },
      },
      { label: '负载类型', render: (r) => h('span', { class: 'nowrap' }, workloadText(r.workload)) },
      { label: '最长运行', num: true, render: (r) => fmtSec(r.maxRunTimeSec) },
      { label: '最多返回行数', num: true, priority: 2, render: (r) => `${fmtNum(r.maxRows)} 行` },
      { label: '最多返回数据量', num: true, priority: 2, render: (r) => fmtBytes(r.maxBytes) },
      { label: '每台 Adapter 并发', tip: 'guardCap', num: true, priority: 3, render: (r) => `${fmtNum(r.maxConcurrencyPerInstance)} 个` },
    ],
    actions: (r) => rowActions(
      btn('编辑', () => open(r), { kind: 'text', ariaLabel: `编辑护库规则 ${r.dataSource} ${workloadPlain(r.workload)}` }),
      moreMenu([{ label: '删除', danger: true, onClick: () => removeGuard(r, names, reload) }], { ariaLabel: '这条护库规则的更多操作' })),
  });
}

function openGuardPanel(rule, data, reload) {
  const isNew = !rule;
  const names = Object.fromEntries(data.datasources.map((d) => [String(d.cid), d.name]));
  const dbSources = data.datasources.filter((d) => DB_ENGINES.includes(String(d.engine).toUpperCase()));
  const dsOptions = [
    { value: '', label: '请选择' },
    { value: '*', label: '其余数据源' },
    ...dbSources.map((d) => ({ value: String(d.cid), label: `${d.name}（${d.cid}，${label(ENGINE_LABEL, d.engine)}）` })),
  ];
  const wlOptions = [{ value: '', label: '请选择' }, ...WORKLOAD_OPTIONS, { value: '*', label: '其余负载类型' }];
  const exists = new Set(data.rules.map((r) => `${r.dataSource}|${r.workload}`));
  const v = rule || { maxRunTimeSec: 60, maxRows: 50000, maxBytes: 50 * 1024 * 1024, maxConcurrencyPerInstance: 16 };

  const form = new Form();
  if (isNew) {
    form.add('dataSource', selectInput({ options: dsOptions, value: '' }), {
      label: '数据源',
      tip: 'other',
      required: true,
      hint: '只列出扩展库',
    });
    form.add('workload', selectInput({ options: wlOptions, value: '' }), {
      label: '负载类型',
      required: true,
      validate: (w, all) => (exists.has(`${all.dataSource}|${w}`) ? '这个数据源和负载类型已经有规则了，请直接编辑那一条。' : null),
    });
  }
  form.section('上限');
  form.add('maxRunTimeSec', durationInput({ value: v.maxRunTimeSec, units: ['s', 'm', 'h'], defaultUnit: 's', placeholder: '', min: 1 }), {
    label: '单个查询最长运行',
    required: true,
  });
  form.add('maxRows', withSuffix(numberInput({ value: v.maxRows, placeholder: '', min: 1 }), '行'), { label: '最多返回行数', required: true });
  form.add('maxBytes', byteInput({ value: v.maxBytes, placeholder: '', min: 1 }), { label: '最多返回数据量', required: true });
  form.add('maxConcurrencyPerInstance', withSuffix(numberInput({ value: v.maxConcurrencyPerInstance, placeholder: '', min: 1 }), '个'), {
    label: '每台 Adapter 并发',
    tip: 'guardCap',
    required: true,
  });

  const dsName = rule ? (rule.dataSource === '*' ? '其余数据源' : (names[rule.dataSource] || `cid ${rule.dataSource}`)) : '';
  const sheet = formPanel({
    title: isNew ? '新建护库规则' : '编辑护库规则',
    subtitle: rule ? `${dsName} · ${workloadPlain(rule.workload)}` : null,
    form,
    remove: rule ? { label: '删除规则', onClick: () => removeGuard(rule, names, reload, sheet) } : null,
    onSubmit: async (val) => {
      await api.put('/api/v1/guard-rules', {
        dataSource: isNew ? val.dataSource : String(rule.dataSource),
        workload: isNew ? val.workload : rule.workload,
        maxRunTimeSec: val.maxRunTimeSec,
        maxRows: val.maxRows,
        maxBytes: val.maxBytes,
        maxConcurrencyPerInstance: val.maxConcurrencyPerInstance,
      });
      reload();
    },
  });
}

async function removeGuard(r, names, reload, sheet) {
  const ds = r.dataSource === '*' ? '其余数据源' : (names[r.dataSource] ? `${names[r.dataSource]}（${r.dataSource}）` : `cid ${r.dataSource}`);
  const ok = await confirmAction({
    title: '删除这条护库规则？',
    message: `${ds} · ${workloadPlain(r.workload)}：以后按“其余”规则或默认值保护。不能恢复。`,
    confirmText: '删除',
  });
  if (!ok) return;
  try {
    await api.del(`/api/v1/guard-rules${query({ dataSource: r.dataSource, workload: r.workload })}`);
    if (sheet) { sheet.markClean(); sheet.close(); }
    toast(effect('已删除'));
    reload();
  } catch (e) {
    reportError(e);
  }
}

/* ---------------- 每台 Adapter 的并发上限 ---------------- */

/** 能经过这个 Adapter 组的数据源：Spark 组接 Spark 数据源，扩展库组接指向它的扩展库。 */
export function capTargets(group, datasources) {
  if (!group) return [];
  if (String(group.kind).toUpperCase() === 'SPARK') {
    return datasources.filter((d) => String(d.engine).toUpperCase() === 'SPARK');
  }
  return datasources.filter((d) => d.adapterGroupAnalytic === group.name || d.adapterGroupServing === group.name);
}

function capsTable(data, reload) {
  const names = Object.fromEntries(data.datasources.map((d) => [String(d.cid), d.name]));
  const groups = Object.fromEntries(data.groups.map((g) => [g.name, g]));
  const open = (c) => openCapDialog(c, data, reload);
  return dataTable({
    caption: '每台 Adapter 的并发上限',
    rows: data.caps,
    empty: emptyContent('还没有单独设的上限。'),
    columns: [
      {
        label: 'Adapter 组',
        render: (c) => [h('span', { class: 'strong nowrap' }, c.adapterGroup),
          groups[c.adapterGroup] ? sub(`${label(KIND_LABEL, groups[c.adapterGroup].kind)} · ${label(ENTRY_LABEL, groups[c.adapterGroup].entry)}`) : status('error', '这个 Adapter 组已不存在')],
      },
      { label: '数据源', render: (c) => (c.dataSource === '*' ? h('span', { class: 'muted' }, '这个组的其余数据源') : dsText(String(c.dataSource), names)) },
      { label: '每台并发', num: true, render: (c) => `${fmtNum(c.maxConcurrencyPerInstance)} 个` },
    ],
    actions: (c) => rowActions(
      btn('编辑', () => open(c), { kind: 'text', ariaLabel: `编辑 ${c.adapterGroup} 的并发上限` }),
      moreMenu([{ label: '删除', danger: true, onClick: () => removeCap(c, names, reload) }], { ariaLabel: '这条并发上限的更多操作' })),
  });
}

function openCapDialog(cap, data, reload) {
  const isNew = !cap;
  const byName = Object.fromEntries(data.groups.map((g) => [g.name, g]));
  const exists = new Set(data.caps.map((c) => `${c.adapterGroup}|${c.dataSource}`));
  const form = new Form();
  if (isNew) {
    const groupSel = selectInput({
      options: [{ value: '', label: '请选择' }, ...data.groups.map((g) => ({
        value: g.name,
        label: `${g.name}（${label(KIND_LABEL, g.kind)}，${label(ENTRY_LABEL, g.entry)}）`,
      }))],
      value: '',
    });
    form.add('adapterGroup', groupSel, { label: 'Adapter 组', required: true });
    const dsOptions = (groupName) => [
      { value: '', label: '请选择' },
      { value: '*', label: '这个组的其余数据源' },
      ...capTargets(byName[groupName], data.datasources).map((d) => ({ value: String(d.cid), label: `${d.name}（${d.cid}）` })),
    ];
    const dsSel = selectInput({ options: dsOptions(''), value: '' });
    form.add('dataSource', dsSel, {
      label: '数据源',
      required: true,
      hint: '只列出会经过这个组的数据源',
      validate: (d, all) => (exists.has(`${all.adapterGroup}|${d}`) ? '这个组和数据源已经设过了，请直接编辑那一条。' : null),
    });
    groupSel.input.addEventListener('change', () => dsSel.setOptions(dsOptions(groupSel.get()), false));
  }
  form.add('maxConcurrencyPerInstance', withSuffix(numberInput({ value: cap ? cap.maxConcurrencyPerInstance : 10, placeholder: '', min: 1 }), '个'), {
    label: '每台 Adapter 并发',
    tip: 'adapterCap',
    required: true,
  });
  const names = Object.fromEntries(data.datasources.map((d) => [String(d.cid), d.name]));
  formDialog({
    title: isNew ? '新建并发上限' : `编辑 ${cap.adapterGroup} 的并发上限`,
    subtitle: cap ? (cap.dataSource === '*' ? '这个组的其余数据源' : (names[cap.dataSource] || `cid ${cap.dataSource}`)) : null,
    form,
    onSubmit: async (v) => {
      await api.put('/api/v1/adapter-caps', {
        adapterGroup: isNew ? v.adapterGroup : cap.adapterGroup,
        dataSource: isNew ? v.dataSource : String(cap.dataSource),
        maxConcurrencyPerInstance: v.maxConcurrencyPerInstance,
      });
      reload();
    },
  });
}

async function removeCap(c, names, reload) {
  const ds = c.dataSource === '*' ? '其余数据源' : (names[c.dataSource] ? `${names[c.dataSource]}（${c.dataSource}）` : `cid ${c.dataSource}`);
  const ok = await confirmAction({
    title: '删除这条并发上限？',
    message: `${c.adapterGroup} · ${ds}：以后按这个组的“其余”上限、护库规则或默认值（Spark ${SPARK_INSTANCE_DEFAULT} 个）。`,
    confirmText: '删除',
  });
  if (!ok) return;
  try {
    await api.del(`/api/v1/adapter-caps${query({ adapterGroup: c.adapterGroup, dataSource: c.dataSource })}`);
    toast(effect('已删除'));
    reload();
  } catch (e) {
    reportError(e);
  }
}

/* ---------------- Adapter 组（只能改分配方式） ---------------- */

function strategyCell(a) {
  const s = String(a.strategy || 'ROUND_ROBIN').toUpperCase();
  if (STRATEGY_LABEL[s]) return h('span', { class: 'nowrap' }, STRATEGY_LABEL[s]);
  return status('error', `不支持的分配方式 ${s}，请改成轮流或随机`);
}

function adaptersTable(list, reload) {
  return dataTable({
    caption: 'Adapter 组',
    rows: list,
    empty: emptyContent('还没有 Adapter 组，部署好后会出现在这里。'),
    columns: [
      { label: 'Adapter 组', render: (a) => h('span', { class: 'strong nowrap' }, a.name) },
      { label: '类型', render: (a) => h('span', { class: 'nowrap' }, label(KIND_LABEL, a.kind)) },
      { label: '入口', render: (a) => h('span', { class: 'nowrap' }, label(ENTRY_LABEL, a.entry)) },
      { label: 'Spark 池', priority: 2, render: (a) => h('span', { class: 'nowrap' }, a.sparkPool || '—') },
      {
        label: '池归属',
        priority: 2,
        render: (a) => (a.ownerTenant ? status('warn', `独占 · ${tenantName(a.ownerTenant)}`) : h('span', { class: 'muted' }, '共享')),
      },
      { label: '分配方式', tip: 'strategy', render: strategyCell },
    ],
    actions: (a) => btn('配置', () => openStrategyDialog(a, reload), { kind: 'text', ariaLabel: `配置 Adapter 组 ${a.name}` }),
  });
}

function openStrategyDialog(a, reload) {
  const form = new Form();
  const current = String(a.strategy || 'ROUND_ROBIN').toUpperCase();
  form.add('strategy', radioGroup({
    options: ADAPTER_STRATEGY_OPTIONS,
    value: STRATEGY_LABEL[current] ? current : 'ROUND_ROBIN',
  }), {
    label: '分配方式',
    tip: 'strategy',
    hint: '轮流分配：按顺序一台一台分；随机分配：每次随机挑一台健康的',
  });
  const tenantOpts = [{ value: '', label: '共享池（不绑定单一租户）' },
    ...(state.tenants || []).filter((t) => t.id !== 'public').map((t) => ({ value: t.id, label: `独占 · ${t.name}（${t.id}）` }))];
  form.add('ownerTenant', selectInput({ options: tenantOpts, value: a.ownerTenant || '' }), {
    label: '独占归属租户',
    hint: '绑定后，配合池级凭证 adapter-<池名>，仅允许读取授权给该租户的数据源',
  });
  form.el.append(h('div', { style: { marginTop: '4px' } }, facts([
    ['部署', a.statefulSet || '—'],
    ['地址', a.headlessService ? `${a.headlessService}:${a.port || 8080}` : '—'],
    ['编号', a.groupSlug || '—'],
  ])));
  formDialog({
    title: `配置 ${a.name}`,
    subtitle: `${label(KIND_LABEL, a.kind)} · ${label(ENTRY_LABEL, a.entry)}`,
    form,
    onSubmit: async (v) => {
      await api.put('/api/v1/adapter-groups', { name: a.name, strategy: v.strategy, ownerTenant: v.ownerTenant || null });
      reload();
    },
  });
}
