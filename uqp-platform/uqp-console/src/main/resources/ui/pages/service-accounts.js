// 服务账号：列表、新建、迁到别的租户；编辑面板分页签：基本信息（一次保存）、Token（签发、吊销）、
// 网站数据源（网站类账号，平台管理员）。账号属于一个租户；租户管理员只签普通 token。

import {
  api, state, pageHeader, openPanel, openModal, bindForm, formPanel, formDialog, confirmAction, toast, reportError, effect,
  tenantQuery, tenantName, tenantChoices, defaultTenant, showTenantColumn,
} from '../app.js';
import { h, btn, tag, status, sub, lines, enc, query, rowActions } from '../lib/dom.js';
import { dataTable, loadingBlock, errorBlock, emptyContent, facts, nameCell, tabs, toolbar } from '../components/table.js';
import { moreMenu } from '../components/tip.js';
import { Form, textInput, selectInput, radioGroup } from '../components/form.js';
import { tagInput } from '../components/tag-input.js';
import { durationInput } from '../components/duration-input.js';
import {
  label, fmtDateTime, fmtFull, fmtNum, WORKLOAD_LABEL, SERVICE_WORKLOAD_OPTIONS, OWNER_TYPE_LABEL, LEVEL_LABEL,
} from '../lib/format.js';

const NAME_RE = /^svc_[a-z0-9_]{3,40}$/;
/** 控制台自用的账号：不能停用，也不能改负载类型，不对外签发 token。 */
const PROTECTED = 'svc_uqp_console';
const DAY = 86400;
const YEAR = 365 * DAY;
/** 受信 token 不查网段，最长 7 天（服务端同样限制）。 */
const TRUSTED_MAX = 7 * DAY;

export async function render(root) {
  let loaded = false;
  const addBtn = btn('新建服务账号', () => openCreatePanel(load), { kind: 'primary', disabled: true });
  const page = pageHeader(root, { title: '服务账号', desc: '给程序用的账号和 token。', actions: [addBtn] });

  async function load() {
    if (!loaded) page.body.replaceChildren(loadingBlock());
    try {
      const d = await api.get(`/api/v1/service-accounts${query(tenantQuery())}`);
      loaded = true;
      addBtn.disabled = false;
      page.body.replaceChildren(accountsTable(d.serviceAccounts || [], load));
    } catch (e) {
      if (!e.handled) page.body.replaceChildren(errorBlock(e, load, '服务账号列表'));
    }
  }
  await load();
}

const accountStatus = (a) => (a.status === 'DISABLED' ? status('off', '停用') : status('ok', '启用'));

function accountsTable(list, reload) {
  const open = (a) => openManagePanel(a, reload);
  return dataTable({
    caption: '服务账号',
    rows: list,
    empty: emptyContent('还没有服务账号。'),
    columns: [
      {
        label: '账号',
        render: (a) => nameCell(a.account, {
          onOpen: () => open(a),
          ariaLabel: `编辑服务账号 ${a.account}`,
          tags: a.account === PROTECTED ? [tag('控制台自用')] : null,
        }),
      },
      showTenantColumn() ? { label: '租户', priority: 3, render: (a) => tenantName(a.tenant) } : null,
      { label: '负载类型', render: (a) => h('span', { class: 'nowrap' }, label(WORKLOAD_LABEL, a.workload)) },
      { label: '责任主体', priority: 2, render: (a) => lines([h('span', { class: 'nowrap' }, label(OWNER_TYPE_LABEL, a.ownerType)), a.ownerId ? sub(a.ownerId) : null]) },
      { label: '状态', render: accountStatus },
      { label: '有效 token', num: true, render: (a) => (a.activeTokens === null || a.activeTokens === undefined ? '—' : `${fmtNum(a.activeTokens)} 个`) },
      { label: '创建时间', priority: 3, render: (a) => h('span', { class: 'nowrap', title: fmtFull(a.createdAt) }, fmtDateTime(a.createdAt)) },
    ],
    actions: (a) => rowActions(
      btn('编辑', () => open(a), { kind: 'text', ariaLabel: `编辑服务账号 ${a.account}` }),
      state.platformAdmin
        ? moreMenu([{ label: '迁到别的租户', onClick: () => moveAccount(a, reload), disabled: moveBlocked(a) }],
          { ariaLabel: `服务账号 ${a.account} 的更多操作` })
        : null),
  });
}

const otherTenants = (current) => tenantChoices().filter((t) => t.value !== current);

/** 不能迁的原因；能迁时返回 null。 */
function moveBlocked(a) {
  if (a.account === PROTECTED) return '控制台自用，不能迁';
  return otherTenants(a.tenant).length ? null : '没有别的租户';
}

function moveAccount(a, reload) {
  const form = new Form();
  form.add('tenant', selectInput({ options: [{ value: '', label: '请选择' }, ...otherTenants(a.tenant)], value: '' }), {
    label: '迁到哪个租户',
    required: true,
    hint: '之后它的查询按新租户的配额和规则走；已签的 token 不变',
  });
  formDialog({
    title: `迁移服务账号 ${a.account}`,
    subtitle: `现在属于 ${tenantName(a.tenant)}`,
    form,
    submitText: '迁移',
    doneText: effect('已迁移'),
    fieldForCode: { NO_DEFAULT_GROUP: 'tenant' },
    onSubmit: async (v) => {
      await api.post(`/api/v1/service-accounts/${enc(a.account)}/move`, { tenant: v.tenant });
      reload();
    },
  });
}

/* ---------------- 基本信息表单 ---------------- */

function accountForm(acc) {
  const isNew = !acc;
  const prot = Boolean(acc && acc.account === PROTECTED);
  const v = acc || { workload: 'ETL', status: 'ACTIVE', ownerType: 'TEAM', ownerId: '', deptId: '', deptPath: [] };
  const form = new Form();
  if (isNew) {
    form.add('account', textInput({ placeholder: 'svc_', maxLength: 44 }), {
      label: '账号名',
      required: true,
      hint: 'svc_ 开头，后面 3–40 位；建好后不能改',
      validate: (s) => (NAME_RE.test(s) ? null : '要以 svc_ 开头，后面是 3–40 个小写字母、数字或下划线。'),
    });
    form.add('tenant', selectInput({ options: [{ value: '', label: '请选择' }, ...tenantChoices()], value: defaultTenant() }), {
      label: '租户',
      required: true,
      hint: '查询按这个租户的配额和规则走',
    });
  }
  if (!prot) {
    const original = v.workload || 'ETL';
    form.add('workload', selectInput({ options: [...SERVICE_WORKLOAD_OPTIONS], value: original }), {
      label: '负载类型',
      tip: 'workload',
      required: true,
      hintIf: isNew ? null : (vals) => (vals.workload && vals.workload !== original ? '改后需要重新签发 token' : null),
    });
  }
  if (!prot && !isNew) {
    form.add('status', radioGroup({
      options: [{ value: 'ACTIVE', label: '启用' }, { value: 'DISABLED', label: '停用' }],
      value: v.status || 'ACTIVE',
    }), { label: '状态' });
  }
  const owner = h('div', { class: 'form-row' });
  form.append(owner);
  form.add('ownerType', selectInput({
    options: Object.entries(OWNER_TYPE_LABEL).map(([value, text]) => ({ value, label: text })),
    value: v.ownerType || 'TEAM',
    size: 'short',
  }), { label: '责任主体类型', into: owner });
  form.add('ownerId', textInput({ value: v.ownerId || '', maxLength: 64, placeholder: '团队编号或工号', size: 'short' }), {
    label: '责任主体',
    required: true,
    into: owner,
    hint: '出问题找谁（人或团队的编号）',
  });
  form.add('deptId', textInput({ value: v.deptId || '', maxLength: 64, placeholder: '比如 D_DATA', size: 'short' }), {
    label: '所属部门',
    required: true,
  });
  form.add('deptPath', tagInput({ value: v.deptPath || [], placeholder: '部门编号，回车添加' }), {
    label: '部门路径',
    hint: '从上到下，如 D0、D_DATA',
  });
  if (isNew) {
    form.more();
    form.add('status', radioGroup({
      options: [{ value: 'ACTIVE', label: '启用' }, { value: 'DISABLED', label: '停用' }],
      value: 'ACTIVE',
    }), { label: '状态' });
  }
  return form;
}

function accountBody(v, acc) {
  const body = {
    account: acc ? acc.account : v.account,
    ownerType: v.ownerType,
    ownerId: v.ownerId,
    deptId: v.deptId,
    deptPath: v.deptPath,
  };
  // 受保护账号不发这两项（不带 = 保持不变），免得被拒。
  if (!(acc && acc.account === PROTECTED)) {
    body.workload = v.workload;
    body.status = v.status;
  }
  return body;
}

function openCreatePanel(reload) {
  const form = accountForm(null);
  formPanel({
    title: '新建服务账号',
    form,
    fieldForCode: { NAME_TAKEN: 'account', NO_DEFAULT_GROUP: 'tenant', NOT_YOUR_TENANT: 'tenant' },
    doneText: effect('已新建'),
    onSubmit: async (v) => {
      await api.post('/api/v1/service-accounts', { ...accountBody(v, null), tenant: v.tenant });
      reload();
      const created = { ...accountBody(v, null), tenant: v.tenant, activeTokens: 0 };
      // 建好后直接打开它的 Token 页签，接着签发。
      setTimeout(() => openManagePanel(created, reload, 'tokens'), 0);
    },
  });
}

/* ---------------- 编辑面板 ---------------- */

function openManagePanel(acc, reload, firstTab = 'basic') {
  const prot = acc.account === PROTECTED;
  const sheet = openPanel({ title: `编辑服务账号 ${acc.account}` });
  const subtitle = () => [tenantName(acc.tenant), label(WORKLOAD_LABEL, acc.workload), acc.status === 'DISABLED' ? '已停用' : '启用'].join(' · ');
  sheet.setTitle(`编辑服务账号 ${acc.account}`, subtitle());

  const basicPanel = h('div', { class: 'tab-panel', role: 'tabpanel' });
  const tokenPanel = h('div', { class: 'tab-panel', role: 'tabpanel', hidden: true });
  const grantPanel = h('div', { class: 'tab-panel', role: 'tabpanel', hidden: true });
  const panels = { basic: basicPanel, tokens: tokenPanel, grants: grantPanel };
  const closeBtn = btn('关闭', () => sheet.requestClose());
  let current = firstTab;

  // 基本信息：一次保存。
  const form = accountForm(acc);
  if (prot) basicPanel.append(facts([['负载类型', label(WORKLOAD_LABEL, acc.workload)], ['状态', '启用（控制台自用，不能停用）']]));
  basicPanel.append(form.el);
  const basicFooter = bindForm(sheet, form, {
    confirm: (v) => (!prot && v.status === 'DISABLED' && acc.status !== 'DISABLED'
      ? confirmAction({
        title: `停用服务账号 ${acc.account}？`,
        message: '它的新查询会被拒绝，正在跑的查询不受影响；重新启用后它的 token 又能用。',
        confirmText: '停用',
      })
      : true),
    fieldForCode: { PROTECTED: 'status' },
    onSubmit: async (v) => {
      const body = accountBody(v, acc);
      await api.put('/api/v1/service-accounts', body);
      Object.assign(acc, body);
      reload();
    },
  });

  const tokens = tokenSection(acc, reload);
  tokenPanel.append(tokens.el);
  const grants = state.platformAdmin ? grantSection(acc) : null;
  if (grants) grantPanel.append(grants.el);

  const tabItems = () => [
    { id: 'basic', label: '基本信息' },
    { id: 'tokens', label: 'Token' },
    grants && grants.visible() ? { id: 'grants', label: '网站数据源' } : null,
  ];
  let tabBar = null;
  function buildTabs() {
    tabBar = tabs(tabItems(), {
      selected: current,
      label: '服务账号内容',
      onSelect: (id) => {
        current = id;
        for (const [k, p] of Object.entries(panels)) p.hidden = k !== id;
        if (id === 'basic') {
          sheet.setFooter(basicFooter.cancel, basicFooter.submit);
        } else {
          sheet.setFooter(closeBtn);
        }
        sheet.setFooterStart(null);
      },
    });
    for (const [k, p] of Object.entries(panels)) if (tabBar.tabId(k)) p.setAttribute('aria-labelledby', tabBar.tabId(k));
    sheet.setTabs(tabBar.el);
    tabBar.select(tabBar.current());
  }

  sheet.setContent(basicPanel, tokenPanel, grantPanel);
  buildTabs();
  tokens.load();
  // 网站数据源页签只给网站类账号（或者已经有授权的账号）：读到授权后再决定显不显示。
  if (grants) grants.load().then(() => { if (sheet.isOpen) buildTabs(); });
}

/* ---------------- token ---------------- */

const STATE_VIEW = {
  ACTIVE: () => status('ok', '有效'),
  EXPIRED: () => status('off', '已过期'),
  REVOKED: () => status('error', '已吊销'),
};

function tokenSection(acc, onChange) {
  const prot = acc.account === PROTECTED;
  const listEl = h('div', null, loadingBlock());
  const disabled = acc.status === 'DISABLED';
  const issueBtn = btn('签发 token', () => openIssueDialog(acc, () => { load(); onChange(); }), { kind: 'primary' });
  let bar;
  if (prot) {
    bar = h('p', { class: 'muted' }, '控制台自用，不能签发 token。');
  } else if (disabled) {
    issueBtn.disabled = true;
    bar = toolbar([h('span', { class: 'muted' }, '账号已停用，启用后才能签发 token。')], [issueBtn]);
  } else {
    bar = toolbar([], [issueBtn]);
  }
  const el = h('div', null, bar, h('div', { style: { marginTop: '12px' } }, listEl));

  async function load() {
    try {
      const d = await api.get(`/api/v1/service-accounts/${enc(acc.account)}/tokens`);
      listEl.replaceChildren(tokenTable(d.tokens || []));
    } catch (e) {
      if (!e.handled) listEl.replaceChildren(errorBlock(e, load, 'token 列表'));
    }
  }

  const tokenName = (t) => t.note || `${String(t.jti).slice(0, 8)}…`;

  function tokenTable(list) {
    return dataTable({
      caption: 'token 列表',
      rows: list,
      rowClass: (t) => (t.state === 'ACTIVE' ? null : 'is-ended'),
      empty: emptyContent(prot ? '没有对外签发的 token。' : '还没有签发过 token。'),
      columns: [
        { label: '备注', render: (t) => [h('span', { class: t.note ? 'strong' : 'muted' }, t.note || '没有备注'), h('span', { class: 'sub mono', title: t.jti }, `${String(t.jti).slice(0, 8)}…`)] },
        { label: '级别', render: (t) => label(LEVEL_LABEL, t.level) },
        {
          label: '到期',
          render: (t) => [
            h('span', { class: 'nowrap', title: fmtFull(t.expiresAt) }, fmtDateTime(t.expiresAt)),
            h('span', { class: 'sub nowrap', title: fmtFull(t.issuedAt) }, `${fmtDateTime(t.issuedAt)} 签发`),
          ],
        },
        {
          label: '状态',
          render: (t) => [(STATE_VIEW[t.state] || (() => t.state))(),
            t.state === 'REVOKED' && t.revokedAt ? h('span', { class: 'sub nowrap' }, `${fmtDateTime(t.revokedAt)} 吊销`) : null],
        },
      ],
      actions: (t) => (t.state === 'ACTIVE'
        ? btn('吊销', () => revoke(t), { kind: 'text-danger', ariaLabel: `吊销 token ${tokenName(t)}` })
        : null),
    });
  }

  async function revoke(t) {
    const ok = await confirmAction({
      title: `吊销 token「${tokenName(t)}」？`,
      message: '用它提交的新查询会被拒绝，正在跑的查询不受影响。不能撤销。',
      confirmText: '吊销',
    });
    if (!ok) return;
    try {
      await api.post(`/api/v1/tokens/${enc(t.jti)}/revoke`);
      toast(effect('已吊销'));
      load();
      onChange();
    } catch (e) {
      reportError(e);
    }
  }

  return { el, load };
}

/** 签发 token 的对话框；签好后在同一个框里显示一次 token。 */
function openIssueDialog(acc, onIssued) {
  let uncopied = false;
  const sheet = openModal({
    title: '签发 token',
    subtitle: `服务账号 ${acc.account}`,
    onBeforeClose: async () => {
      if (!uncopied) return true;
      return confirmAction({
        title: 'token 还没复制，仍然关闭？',
        message: '关闭后这个 token 再也看不到，只能重新签发。',
        confirmText: '仍然关闭',
        cancelText: '回去复制',
      });
    },
  });
  const form = new Form();
  const level = radioGroup({
    options: [
      { value: 'standard', label: '普通' },
      { value: 'trusted', label: '受信', disabled: !state.platformAdmin, title: state.platformAdmin ? null : '只有平台管理员能签受信 token' },
    ],
    value: 'standard',
  });
  form.add('level', level, { label: '级别', tip: 'trusted' });
  const ttl = durationInput({
    value: YEAR,
    units: ['h', 'd'],
    defaultUnit: 'd',
    placeholder: '',
    min: 60,
    max: YEAR,
    presets: [
      { label: '1 天', value: DAY },
      { label: '7 天', value: TRUSTED_MAX },
      { label: '90 天', value: 90 * DAY },
      { label: '1 年', value: YEAR },
    ],
  });
  form.add('ttlSeconds', ttl, {
    label: '有效期',
    required: true,
    hint: '普通最长 1 年，受信最长 7 天',
    hintIf: (vals) => (vals.level === 'trusted' ? '受信最长 7 天' : null),
    validate: (v, all) => (all.level === 'trusted' && v > TRUSTED_MAX ? '受信 token 最长 7 天，请改短一些。' : null),
  });
  // 换成受信时，把还是默认 1 年的有效期改成 7 天。
  level.inputs.forEach((i) => i.addEventListener('change', () => {
    if (level.get() === 'trusted' && ttl.get() > TRUSTED_MAX) {
      ttl.set(TRUSTED_MAX);
      ttl.input.dispatchEvent(new Event('input', { bubbles: true }));
    }
  }));
  form.add('note', textInput({ maxLength: 255, placeholder: '给谁、用在哪，比如：订单 ETL 生产环境' }), { label: '备注' });
  sheet.setContent(form.el);
  bindForm(sheet, form, {
    submitText: '签发',
    closeOnDone: false,
    doneText: '已签发',
    onSubmit: async (v) => {
      const r = await api.post(`/api/v1/service-accounts/${enc(acc.account)}/tokens`, {
        level: v.level,
        ttlSeconds: v.ttlSeconds,
        note: v.note || null,
      });
      showToken(r);
      onIssued();
      return r;
    },
  });

  function showToken(r) {
    uncopied = true;
    const value = h('textarea', {
      class: 'input token-value',
      readOnly: true,
      rows: 4,
      value: r.token,
      'aria-label': '新签发的 token',
      spellcheck: 'false',
    });
    const copyBtn = btn('复制', async () => {
      if (await copyText(value)) {
        uncopied = false;
        toast('已复制');
      } else {
        toast('没能自动复制，请选中上面的文字手动复制。', { kind: 'error' });
      }
    }, { kind: 'primary' });
    const doneBtn = btn('完成', () => sheet.requestClose());
    sheet.setTitle('token 已签发', `${label(LEVEL_LABEL, r.level)} · ${fmtDateTime(r.expiresAt)} 过期`);
    sheet.setContent(h('div', { class: 'token-box', role: 'region', 'aria-label': '新签发的 token' },
      h('p', { class: 'token-warn' }, '这个 token 只显示这一次，请现在复制，交给账号负责人保存。'),
      value,
      h('p', { class: 'token-meta' }, `编号 ${r.jti}`)));
    sheet.markClean();
    sheet.setFooter(doneBtn, copyBtn);
    value.focus();
    value.select();
  }
}

async function copyText(textarea) {
  try {
    if (navigator.clipboard && window.isSecureContext) {
      await navigator.clipboard.writeText(textarea.value);
      return true;
    }
  } catch {
    // 回退到选中复制
  }
  try {
    textarea.focus();
    textarea.select();
    return document.execCommand('copy');
  } catch {
    return false;
  }
}

/* ---------------- 网站数据源 ---------------- */

function grantSection(acc) {
  const listEl = h('div', { class: 'stack' }, loadingBlock());
  let hasGrants = false;
  const isServing = () => acc.workload === 'SERVING';

  async function load() {
    try {
      const [g, ds] = await Promise.all([
        api.get('/api/v1/serving-grants'),
        api.get('/api/v1/datasources').catch((e) => { if (e.handled) throw e; return null; }),
      ]);
      const datasources = (ds && ds.datasources) || [];
      const mine = (g.grants || []).filter((x) => x.account === acc.account);
      hasGrants = mine.length > 0;
      listEl.replaceChildren(...grantView(mine, datasources));
    } catch (e) {
      if (!e.handled) listEl.replaceChildren(errorBlock(e, load, '网站数据源'));
    }
  }

  function grantView(mine, datasources) {
    const names = Object.fromEntries(datasources.map((d) => [String(d.cid), d.name]));
    const granted = new Set(mine.map((x) => String(x.cid)));
    const table = dataTable({
      caption: '网站可用的数据源',
      rows: mine,
      empty: emptyContent('还没有网站可用的数据源。'),
      columns: [
        { label: '数据源', render: (x) => (names[x.cid] ? [h('span', { class: 'strong' }, names[x.cid]), sub(`cid ${x.cid}`)] : `cid ${x.cid}`) },
        { label: '添加时间', render: (x) => h('span', { class: 'nowrap', title: fmtFull(x.createdAt) }, fmtDateTime(x.createdAt)) },
      ],
      actions: (x) => btn('移除', () => removeGrant(x, names), { kind: 'text-danger', ariaLabel: `移除数据源 ${x.cid}` }),
    });
    // 添加在上，列表在下。
    if (!isServing()) return [h('p', { class: 'field-hint' }, '负载类型不是“网站”的账号不能新增'), table];
    const options = datasources.filter((d) => !granted.has(String(d.cid)))
      .map((d) => ({ value: String(d.cid), label: `${d.name}（${d.cid}）${d.status === 'INACTIVE' ? '，已停用' : ''}` }));
    if (!options.length) return [h('p', { class: 'field-hint' }, datasources.length ? '所有数据源都已添加' : '读不到数据源列表，暂时不能添加'), table];
    const sel = selectInput({ options: [{ value: '', label: '选一个数据源' }, ...options], value: '' });
    sel.input.setAttribute('aria-label', '要添加的数据源');
    const addBtn = btn('添加', async () => {
      const cid = sel.get();
      if (!cid) { sel.focus(); return; }
      addBtn.disabled = true;
      try {
        await api.post('/api/v1/serving-grants', { account: acc.account, cid });
        toast(effect('已添加'));
        load();
      } catch (e) {
        reportError(e);
      } finally {
        addBtn.disabled = false;
      }
    });
    const row = h('div', { class: 'inline-add' }, sel.el, addBtn);
    // 授权是立即保存的，在这里选不算“没保存的修改”。
    row.addEventListener('change', (e) => e.stopPropagation());
    return [row, table];
  }

  async function removeGrant(x, names) {
    const name = names[x.cid] ? `${names[x.cid]}（${x.cid}）` : `cid ${x.cid}`;
    const ok = await confirmAction({
      title: `移除数据源 ${name}？`,
      message: `${acc.account} 经网站入口不能再查它。`,
      confirmText: '移除',
    });
    if (!ok) return;
    try {
      await api.del(`/api/v1/serving-grants${query({ account: acc.account, cid: x.cid })}`);
      toast(effect('已移除'));
      load();
    } catch (e) {
      reportError(e);
    }
  }

  return {
    el: listEl,
    load,
    visible: () => isServing() || hasGrants,
  };
}

