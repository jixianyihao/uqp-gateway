// 我的资源（租户管理员工作台）：只读展示租户配额/VIP/6维隔离态势与默认资源组上限，
// 提供“发起配额/扩容/独占申请”闭环入口与我的申请进度、租户内临时调额，以及可折叠的“高级设置：可选 Trino 子队列”。

import { api, state, pageHeader, formPanel, replaceParams, tenantQuery, tenantChoices, defaultTenant } from '../app.js';
import { h, btn, tag, query } from '../lib/dom.js';
import { loadingBlock, errorBlock, emptyState, section, kv, tabs } from '../components/table.js';
import { Form, selectInput, numberInput, textInput, textArea, withSuffix } from '../components/form.js';
import { fmtQuota, fmtConcLimit, joinList } from '../lib/format.js';
import { approvalsTable } from './changes.js';
import { render as renderOverrides } from './overrides.js';
import { render as renderResourceGroups } from './resource-groups.js';

const KIND_OPTIONS = [
  { value: 'TENANT_QUOTA', label: '租户常驻配额 / 默认资源组上限调整' },
  { value: 'TENANT_EXTRA_CONCURRENCY', label: '突发临时额外并发（突破租户配额）' },
  { value: 'RESOURCE_ISOLATION', label: '资源隔离等级升级（共享 → VIP 弹性 / 独占）' },
  { value: 'RESOURCE_SCALE', label: '集群 / 资源池扩容申请' },
];

const ISO_DIM_OPTIONS = [
  { value: 'trino', label: 'Trino 集群' },
  { value: 'spark', label: 'Spark 资源池' },
  { value: 'dbAnalytic', label: '分析 DB Adapter' },
  { value: 'dbServing', label: '网站 DB Adapter' },
  { value: 'gatewayAnalytic', label: '分析网关' },
  { value: 'gatewayServing', label: '网站网关' },
];

const ISO_MODE_OPTIONS = [
  { value: 'VIP_ELASTIC', label: 'VIP 弹性优先（VIP_ELASTIC）' },
  { value: 'DEDICATED', label: '独立独占（DEDICATED）' },
  { value: 'SHARED', label: '退回共享（SHARED）' },
];

export async function render(root, ctx) {
  let reloadQuota = () => {};
  const applyBtn = btn('发起配额 / 扩容 / 独占申请', () => openApprovalPanel(() => reloadQuota()), { kind: 'primary' });
  const page = pageHeader(root, {
    title: '我的资源',
    desc: '查看本租户配额与隔离态势、提交平台审批申请、管理租户内临时调额与可选子队列。',
    actions: [applyBtn],
  });

  const initial = ctx.params.get('tab') === 'overrides' ? 'overrides' : 'quota';
  const quotaPanel = h('div', { class: 'tab-panel', role: 'tabpanel', hidden: initial !== 'quota' });
  const overridesPanel = h('div', { class: 'tab-panel embedded-page', role: 'tabpanel', hidden: initial !== 'overrides' });
  let overridesMounted = false;

  const tabBar = tabs([
    { id: 'quota', label: '配额与审批申请' },
    { id: 'overrides', label: '租户内临时调额' },
  ], {
    selected: initial,
    label: '我的资源分类',
    onSelect: (id, user) => {
      quotaPanel.hidden = id !== 'quota';
      overridesPanel.hidden = id !== 'overrides';
      if (user) replaceParams({ tab: id === 'overrides' ? 'overrides' : null });
      if (id === 'overrides' && !overridesMounted) {
        overridesMounted = true;
        renderOverrides(overridesPanel, ctx);
      }
    },
  });
  quotaPanel.setAttribute('aria-labelledby', tabBar.tabId('quota'));
  overridesPanel.setAttribute('aria-labelledby', tabBar.tabId('overrides'));

  const summarySlot = h('div', null, loadingBlock());
  const approvalsSec = section({ title: '我的申请记录', actions: [btn('刷新', () => loadData())] });
  approvalsSec.body.append(loadingBlock());

  let subQueuesMounted = false;
  const subQueuesBody = h('div', { class: 'adv-body embedded-page' });
  const advDetails = h('details', { class: 'adv-details' },
    h('summary', null, '高级设置：可选 Trino 子队列（非默认资源组）'),
    h('p', { class: 'field-hint', style: { marginTop: '6px' } }, '默认资源组配额为只读；如需为特定任务细分 Trino 子队列，可在此管理非默认资源组。'),
    subQueuesBody);
  advDetails.addEventListener('toggle', () => {
    if (advDetails.open && !subQueuesMounted) {
      subQueuesMounted = true;
      renderResourceGroups(subQueuesBody, ctx);
    }
  });

  quotaPanel.append(summarySlot, approvalsSec.el, advDetails);
  page.body.append(tabBar.el, quotaPanel, overridesPanel);
  tabBar.select(initial);
  if (initial === 'overrides') {
    overridesMounted = true;
    await renderOverrides(overridesPanel, ctx);
  }

  async function loadData() {
    try {
      const [ts, rgs, ap] = await Promise.all([
        api.get('/api/v1/tenants'),
        api.get(`/api/v1/resource-groups${query(tenantQuery())}`),
        api.get(`/api/v1/approvals${query(tenantQuery())}`),
      ]);
      const tenants = (ts.tenants || []).filter((t) => !state.tenant || t.id === state.tenant);
      const rgList = rgs.resourceGroups || [];
      if (!tenants.length) {
        summarySlot.replaceChildren(emptyState('当前没有可见的租户资源。'));
      } else {
        summarySlot.replaceChildren(h('div', { class: 'card-grid' }, tenants.map((t) => tenantQuotaCard(t, rgList))));
      }
      approvalsSec.body.replaceChildren(approvalsTable(ap.approvals || [], loadData));
    } catch (e) {
      if (!e.handled) summarySlot.replaceChildren(errorBlock(e, loadData, '我的资源'));
    }
  }
  reloadQuota = loadData;
  await loadData();
}

function tenantQuotaCard(t, rgList) {
  const defRg = rgList.find((g) => g.tenant === t.id && g.isDefault);
  const iso = t.isolation || {};
  const special = Object.entries(iso).filter(([, m]) => m && m !== 'SHARED').map(([k, m]) => `${k}:${m}`);
  return h('div', { class: 'info-card' },
    h('div', { class: 'info-card-head' },
      h('span', { class: 'info-card-title' }, `${t.name}（${t.id}）`),
      h('span', null,
        t.vipTier && t.vipTier !== 'NONE' ? h('span', { class: 'badge-vip' }, `VIP ${t.vipTier}`) : tag('标准'))),
    kv([
      ['租户并发配额', `Trino ${fmtQuota(t.trinoQuota)} · Spark ${fmtQuota(t.sparkQuota)}`],
      ['默认资源组（只读）', defRg ? `${defRg.name} · 全组 ${fmtConcLimit(defRg.maxConcurrency)} / 单账号 ${fmtConcLimit(defRg.maxConcurrencyPerAccount)}` : '未设置'],
      ['允许转发组 / Spark 池', `${joinList(t.trinoGroups, '无')} / ${joinList(t.sparkPools, '无')}`],
      ['隔离态势', special.length ? special.join(' · ') : '6 维共享池'],
    ], { compact: true }));
}

function openApprovalPanel(onSubmitted) {
  const form = new Form();
  const choices = tenantChoices();
  form.add('tenant', selectInput({ options: choices, value: defaultTenant() }), {
    label: '申请租户',
    required: true,
  });
  form.add('kind', selectInput({ options: KIND_OPTIONS, value: 'TENANT_QUOTA' }), {
    label: '申请类型',
    required: true,
  });

  // TENANT_QUOTA fields
  form.add('trinoQuota', withSuffix(numberInput({ min: 0, max: 100000, placeholder: '留空不改' }), '个'), {
    label: '目标 Trino 配额',
    showIf: (v) => v.kind === 'TENANT_QUOTA',
  });
  form.add('sparkQuota', withSuffix(numberInput({ min: 0, max: 100000, placeholder: '留空不改' }), '个'), {
    label: '目标 Spark 配额',
    showIf: (v) => v.kind === 'TENANT_QUOTA',
  });
  form.add('defaultMaxConcurrency', withSuffix(numberInput({ min: 0, max: 100000, placeholder: '留空不改' }), '个'), {
    label: '默认资源组并发上限',
    showIf: (v) => v.kind === 'TENANT_QUOTA',
  });

  // TENANT_EXTRA_CONCURRENCY fields
  form.add('extraEngine', selectInput({ options: [{ value: 'trino', label: 'Trino' }, { value: 'spark', label: 'Spark' }], value: 'trino' }), {
    label: '引擎',
    showIf: (v) => v.kind === 'TENANT_EXTRA_CONCURRENCY',
  });
  form.add('extraConcurrency', withSuffix(numberInput({ value: 5, min: 1, max: 10000 }), '个'), {
    label: '申请额外并发数',
    showIf: (v) => v.kind === 'TENANT_EXTRA_CONCURRENCY',
  });
  form.add('extraTtlSeconds', withSuffix(numberInput({ value: 3600, min: 60, max: 30 * 86400 }), '秒'), {
    label: '有效时长',
    showIf: (v) => v.kind === 'TENANT_EXTRA_CONCURRENCY',
  });
  form.add('extraAccount', textInput({ placeholder: '留空表示全租户共享', maxLength: 128 }), {
    label: '指定账号（可选）',
    showIf: (v) => v.kind === 'TENANT_EXTRA_CONCURRENCY',
  });

  // RESOURCE_ISOLATION fields
  form.add('dimension', selectInput({ options: ISO_DIM_OPTIONS, value: 'trino' }), {
    label: '隔离维度',
    showIf: (v) => v.kind === 'RESOURCE_ISOLATION',
  });
  form.add('targetMode', selectInput({ options: ISO_MODE_OPTIONS, value: 'VIP_ELASTIC' }), {
    label: '目标隔离模式',
    showIf: (v) => v.kind === 'RESOURCE_ISOLATION',
  });

  // RESOURCE_SCALE fields
  form.add('scaleEngine', selectInput({ options: [{ value: 'TRINO', label: 'Trino 集群' }, { value: 'SPARK', label: 'Spark 池' }, { value: 'DB_ADAPTER', label: 'DB Adapter 池' }], value: 'TRINO' }), {
    label: '扩容对象类型',
    showIf: (v) => v.kind === 'RESOURCE_SCALE',
  });
  form.add('targetName', textInput({ placeholder: '例如 adhoc 或 pool-a', maxLength: 64 }), {
    label: '目标池 / 集群名称',
    showIf: (v) => v.kind === 'RESOURCE_SCALE',
  });
  form.add('desiredSpec', textInput({ placeholder: '例如 replicas=4 或 worker 内存翻倍', maxLength: 128 }), {
    label: '期望规格说明',
    showIf: (v) => v.kind === 'RESOURCE_SCALE',
  });

  form.add('reason', textArea({ rows: 3, maxLength: 255, placeholder: '请说明业务背景、预期峰值与持续时间' }), {
    label: '申请原因',
    required: true,
  });

  formPanel({
    title: '发起配额 / 扩容 / 独占申请',
    form,
    submitText: '提交审批',
    doneText: '申请已提交，等待平台管理员审批',
    onSubmit: async (v) => {
      let payload = {};
      if (v.kind === 'TENANT_QUOTA') {
        if (v.trinoQuota !== null && v.trinoQuota !== undefined) payload.trinoQuota = v.trinoQuota;
        if (v.sparkQuota !== null && v.sparkQuota !== undefined) payload.sparkQuota = v.sparkQuota;
        if (v.defaultMaxConcurrency !== null && v.defaultMaxConcurrency !== undefined) payload.defaultMaxConcurrency = v.defaultMaxConcurrency;
      } else if (v.kind === 'TENANT_EXTRA_CONCURRENCY') {
        payload = {
          engine: v.extraEngine || 'trino',
          extraConcurrency: v.extraConcurrency,
          ttlSeconds: v.extraTtlSeconds || 3600,
        };
        if (v.extraAccount) payload.account = v.extraAccount;
      } else if (v.kind === 'RESOURCE_ISOLATION') {
        payload = { dimension: v.dimension, targetMode: v.targetMode };
      } else {
        payload = { engine: v.scaleEngine, targetName: v.targetName, desiredSpec: v.desiredSpec };
      }
      await api.post('/api/v1/approvals', { tenant: v.tenant, kind: v.kind, payload, reason: v.reason });
      if (onSubmitted) onSubmitted();
    },
  });
}
