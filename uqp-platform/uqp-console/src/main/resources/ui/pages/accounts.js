// 账号管理：整合服务账号与 Token、个人账号 HR 归属实时查询，以及（平台管理员）按人吊销。

import { api, state, pageHeader, replaceParams, tenantName } from '../app.js';
import { h, status, query } from '../lib/dom.js';
import { loadingBlock, errorBlock, facts, tabs } from '../components/table.js';
import { Form, textInput } from '../components/form.js';
import { joinList } from '../lib/format.js';
import { render as renderServiceAccounts } from './service-accounts.js';
import { render as renderPersonRevocations } from './person-revocations.js';

export async function render(root, ctx) {
  const page = pageHeader(root, {
    title: '账号管理',
    desc: '管理服务账号与 JWT Token，实时查询个人账号的 HR 部门链、数据角色与归属租户。',
  });

  const tabDefs = [
    { id: 'service', label: '服务账号与 Token' },
    { id: 'hr', label: '个人账号 / HR 归属查询' },
    state.platformAdmin ? { id: 'revocations', label: '按人吊销' } : null,
  ].filter(Boolean);

  const initial = ctx.params.get('tab') || 'service';
  const panels = Object.fromEntries(tabDefs.map((t) => [t.id, h('div', { class: 'tab-panel embedded-page', role: 'tabpanel', hidden: true })]));
  const mounted = new Set();

  async function ensureMounted(id) {
    if (mounted.has(id)) return;
    mounted.add(id);
    const subCtx = { ...ctx, params: new URLSearchParams(ctx.params) };
    if (id === 'service') await renderServiceAccounts(panels.service, subCtx);
    else if (id === 'hr') renderHrLookup(panels.hr);
    else if (id === 'revocations' && panels.revocations) await renderPersonRevocations(panels.revocations, subCtx);
  }

  const tabBar = tabs(tabDefs, {
    selected: initial,
    label: '账号管理分类',
    onSelect: (id, user) => {
      for (const [k, p] of Object.entries(panels)) p.hidden = k !== id;
      if (user) replaceParams({ tab: id === 'service' ? null : id });
      ensureMounted(id);
    },
  });
  for (const [k, p] of Object.entries(panels)) p.setAttribute('aria-labelledby', tabBar.tabId(k));

  page.body.append(tabBar.el, ...Object.values(panels));
  tabBar.select(tabBar.current());
  await ensureMounted(tabBar.current());
}

function renderHrLookup(container) {
  const resultSlot = h('div', { style: { marginTop: '14px' } });
  const form = new Form();
  const acct = textInput({ placeholder: '输入个人账号或工号，例如 zhang', maxLength: 128, size: 'short' });
  const submitBtn = h('button', { type: 'submit', class: 'btn btn-primary' }, '查询 HR 归属');
  form.add('account', acct, {
    label: '个人账号',
    required: true,
    hint: '实时调用企业 HR 与权限中心，并按租户归属规则计算生效租户（租户管理员仅可查询本租户成员）',
  });
  form.append(h('div', { style: { marginTop: '6px' } }, submitBtn));
  form.onSubmit = async (v) => {
    submitBtn.disabled = true;
    submitBtn.textContent = '查询中…';
    resultSlot.replaceChildren(loadingBlock('正在查询 HR 部门与权限中心…'));
    try {
      const r = await api.get(`/api/v1/hr/lookup${query({ account: v.account })}`);
      resultSlot.replaceChildren(facts([
        ['账号', r.account],
        ['归属租户', `${tenantName(r.tenant)}（${r.tenant}）`],
        ['HR 记录状态', r.knownInHr ? status('ok', '已命中 HR') : status('warn', 'HR 未查到')],
        ['部门路径', (r.deptPath || []).length ? r.deptPath.join(' / ') : '—'],
        ['数据角色', joinList(r.dataRoles, '无')],
        (r.warnings || []).length ? ['提醒', r.warnings.join('；')] : null,
      ]));
    } catch (e) {
      if (!e.handled) resultSlot.replaceChildren(errorBlock(e));
    } finally {
      submitBtn.disabled = false;
      submitBtn.textContent = '查询 HR 归属';
    }
  };
  container.replaceChildren(
    h('div', { class: 'page-head' },
      h('div', { class: 'page-head-text' },
        h('h2', { class: 'page-title' }, '个人账号 / HR 归属查询'),
        h('p', { class: 'page-desc' }, '核对个人账号当前的部门链、数据角色与生效租户。'))),
    form.el,
    resultSlot);
}
