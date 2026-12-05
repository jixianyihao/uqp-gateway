// Trino 路由中心：展示 4 阶段原生路由链、管理 uqp_trino_routing_policy（OFF/SHADOW/CANARY/ACTIVE）、
// 发起静态 vs 外部选择器双轨试算（含护栏拦截反馈），并内嵌 Trino 子队列分组规则。

import { api, state, pageHeader, formPanel, effect } from '../app.js';
import { h, btn, status } from '../lib/dom.js';
import { loadingBlock, errorBlock, section, facts, kv } from '../components/table.js';
import { Form, textInput, selectInput, numberInput, textArea, withSuffix } from '../components/form.js';
import { fmtDateTime, fmtNum, fmtOperator, joinList } from '../lib/format.js';
import { render as renderRules } from './rules.js';

const MODE_OPTIONS = [
  { value: 'OFF', label: 'OFF · 仅静态分组映射（默认）' },
  { value: 'SHADOW', label: 'SHADOW · 异步影子旁路对比（不影响实际路由）' },
  { value: 'CANARY', label: 'CANARY · 按百分比灰度生效外部/规则选择器' },
  { value: 'ACTIVE', label: 'ACTIVE · 全量启用原生 RoutingGroupSelector' },
];

const GUARDRAIL_META = {
  APPLIED: ['ok', '护栏通过 · 已改写转发组'],
  NO_CHANGE: ['ok', '与静态转发组一致'],
  SKIPPED: ['off', '未配置外部路由地址'],
  REJECTED_NOT_ALLOWED: ['warn', '护栏拦截 · 超出租户允许清单，已回退静态组'],
  REJECTED_FORBIDDEN_TAG: ['error', '护栏拦截 · 禁止篡改 uqp.* 标签，已回退静态组'],
  FALLBACK_ERROR: ['warn', '调用异常/超时 · 已安全回退静态组'],
};

const WORKLOAD_CHOICES = [
  { value: '', label: '自动按账号推导' },
  { value: 'ADHOC', label: 'ADHOC（人工分析）' },
  { value: 'ETL', label: 'ETL（批处理）' },
  { value: 'AGENT', label: 'AGENT（智能体）' },
];

export async function render(root, ctx) {
  let policy = null;
  const editBtn = btn('配置路由策略', () => policy && openPolicyPanel(policy, loadPolicy), { kind: 'primary', disabled: true });
  const page = pageHeader(root, {
    title: 'Trino 路由',
    desc: '复用 trino-gateway 原生 RoutingGroupSelector（FILE/EXTERNAL）与 QueryCountBasedRouter，叠加 UQP 租户允许清单护栏。',
    actions: [editBtn],
  });

  const chain = h('div', { class: 'route-chain' },
    chainStep('阶段 1', '租户与 VIP 识别', '认证后解析租户、VIP 等级（uqp.vip=P0/P1/P2）及允许转发组白名单'),
    chainStep('阶段 2', '静态子队列映射', '按租户分组规则（优先匹配）或默认资源组得出静态 Trino 转发组'),
    chainStep('阶段 3', '原生 RoutingGroupSelector', '按策略模式（OFF/SHADOW/CANARY/ACTIVE）复用 trino-gateway 文件/外部选择器'),
    chainStep('阶段 4', '护栏与负载选集群', '校验目标组∈允许清单、只紧不松会话属性、剥离敏感头，再由 QueryCountBasedRouter 选集群'));

  const policySec = section({ title: '当前路由策略（热更新生效）' });
  policySec.body.append(loadingBlock());

  const dryRunSec = section({ title: '双轨试算（静态路由 vs 外部选择器 + 护栏校验）' });
  const dryRunResult = h('div');
  dryRunSec.body.append(buildDryRunForm(dryRunResult), dryRunResult);

  const rulesWrap = h('div', { class: 'embedded-page', style: { marginTop: '20px' } });
  page.body.append(chain, policySec.el, dryRunSec.el, rulesWrap);

  async function loadPolicy() {
    try {
      policy = await api.get('/api/v1/trino-routing');
      editBtn.hidden = !policy.canEdit;
      editBtn.disabled = false;
      policySec.body.replaceChildren(facts([
        ['生效模式', h('span', { class: 'badge-mode' }, policy.mode || 'OFF')],
        ['灰度比例', `${fmtNum(policy.canaryPercent ?? 0)}%`],
        ['外部路由服务地址', policy.externalUrl ? h('span', { class: 'mono break' }, policy.externalUrl) : h('span', { class: 'muted' }, '未配置（仅静态映射或网关本地 MVEL 规则）')],
        ['外部超时阈值', `${fmtNum(policy.timeoutMs ?? 150)} ms`],
        ['平台可用转发组', joinList(policy.availableGroups, '暂无')],
        ['最后更新', policy.updatedAt ? `${fmtDateTime(policy.updatedAt)} · ${fmtOperator(policy.updatedBy)}` : '默认配置'],
      ]));
    } catch (e) {
      if (!e.handled) policySec.body.replaceChildren(errorBlock(e, loadPolicy, 'Trino 路由策略'));
    }
  }

  await Promise.all([loadPolicy(), renderRules(rulesWrap, ctx)]);
}

function chainStep(num, title, desc) {
  return h('div', { class: 'route-step' },
    h('div', { class: 'route-step-num' }, num),
    h('div', { class: 'route-step-title' }, title),
    h('div', { class: 'route-step-desc' }, desc));
}

function openPolicyPanel(current, reload) {
  const form = new Form();
  form.add('mode', selectInput({ options: MODE_OPTIONS, value: current.mode || 'OFF' }), {
    label: '策略模式',
    required: true,
    hint: '保存后分析网关在下一个重载周期自动热更新，无需重启 Pod',
  });
  form.add('canaryPercent', withSuffix(numberInput({ value: current.canaryPercent ?? 0, min: 0, max: 100 }), '%'), {
    label: 'CANARY 灰度比例',
    required: true,
    hint: '仅 CANARY 模式生效；按租户/账号稳定哈希切流',
  });
  form.add('externalUrl', textInput({ value: current.externalUrl || '', maxLength: 512, placeholder: 'http://uqp-router.uqp.svc.cluster.local:8080/route', size: 'wide' }), {
    label: '外部路由服务地址（可选）',
    hint: '对接 trino-gateway 原生 ExternalRoutingGroupSelector JSON 协议；留空时仅使用本地静态/MVEL 规则',
  });
  form.add('timeoutMs', withSuffix(numberInput({ value: current.timeoutMs ?? 150, min: 10, max: 10000 }), 'ms'), {
    label: '超时时间',
    required: true,
    hint: '超时后自动 Fail-Safe 回退到静态转发组',
  });
  formPanel({
    title: '配置 Trino 路由策略',
    form,
    doneText: effect('路由策略已保存'),
    onSubmit: async (v) => {
      await api.put('/api/v1/trino-routing', {
        mode: v.mode,
        canaryPercent: v.canaryPercent,
        externalUrl: v.externalUrl || '',
        timeoutMs: v.timeoutMs,
      });
      reload();
    },
  });
}

function buildDryRunForm(resultSlot) {
  const form = new Form();
  const row = h('div', { class: 'form-row' });
  form.append(row);
  form.add('account', textInput({ placeholder: '例如 zhang 或 svc_etl_orders', maxLength: 128 }), {
    label: '测试账号',
    required: true,
    into: row,
  });
  form.add('workload', selectInput({ options: WORKLOAD_CHOICES, value: '' }), {
    label: '负载类型',
    into: row,
  });
  form.add('sql', textArea({ rows: 2, maxLength: 4096, placeholder: 'SELECT count(*) FROM hive.ods.orders WHERE dt = current_date' }), {
    label: '测试 SQL（可选）',
  });
  if (state.platformAdmin) {
    form.add('externalUrlOverride', textInput({ placeholder: '留空使用当前已保存的外部路由地址', maxLength: 512, size: 'wide' }), {
      label: '临时覆盖外部路由地址（平台管理员）',
    });
  }
  const runBtn = h('button', { type: 'submit', class: 'btn btn-primary' }, '运行双轨试算');
  form.append(h('div', { style: { marginTop: '8px' } }, runBtn));
  form.onSubmit = async (v) => {
    runBtn.disabled = true;
    runBtn.textContent = '试算中…';
    resultSlot.replaceChildren(loadingBlock('正在执行静态匹配与外部选择器对比…'));
    try {
      const payload = { account: v.account, sql: v.sql || '' };
      if (v.workload) payload.workload = v.workload;
      if (v.externalUrlOverride) payload.externalUrlOverride = v.externalUrlOverride;
      const r = await api.post('/api/v1/trino-routing/dry-run', payload);
      resultSlot.replaceChildren(renderDryRunResult(r));
    } catch (e) {
      if (!e.handled) resultSlot.replaceChildren(errorBlock(e));
    } finally {
      runBtn.disabled = false;
      runBtn.textContent = '运行双轨试算';
    }
  };
  return form.el;
}

function renderDryRunResult(r) {
  const st = r.staticResult || {};
  const ext = r.externalResult || {};
  const [gKind, gText] = GUARDRAIL_META[ext.guardrailStatus] || ['off', ext.guardrailStatus || '—'];
  return h('div', { class: 'compare-grid' },
    h('div', { class: 'compare-card' },
      h('h3', null, '静态路由基线（UQP 分组规则）'),
      kv([
        ['账号 / 租户', `${r.account} · ${r.tenant}`],
        ['VIP 标签', r.vipTier && r.vipTier !== 'NONE' ? h('span', { class: 'badge-vip' }, `uqp.vip=${r.vipTier}`) : 'NONE'],
        ['允许转发组白名单', joinList(r.allowedTrinoGroups, '无')],
        ['命中资源组', st.resourceGroup || '—'],
        ['静态转发组', st.trinoGroup ? h('span', { class: 'strong' }, st.trinoGroup) : status('error', '未匹配')],
        ['匹配原因', st.reason || '—'],
      ], { compact: true })),
    h('div', { class: 'compare-card' },
      h('h3', null, '外部选择器模拟 + 护栏校验'),
      kv([
        ['护栏结论', status(gKind, gText)],
        ['目标地址', ext.url ? h('span', { class: 'mono break' }, ext.url) : '未配置'],
        ['外部候选组', ext.rawRoutingGroup || '—'],
        ['最终生效转发组', ext.effectiveRoutingGroup ? h('span', { class: 'strong' }, ext.effectiveRoutingGroup) : '—'],
        ['调用耗时', ext.latencyMs !== undefined ? `${fmtNum(ext.latencyMs)} ms` : '—'],
        ['护栏说明', ext.guardrailReason || '—'],
      ], { compact: true })));
}
