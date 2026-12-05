// 租户：列表；面板分两页签：基本信息（名称、配额、允许清单、管理员，一次保存）和归属（部门和人，增删立即保存）。
// 新建时一次保存建好租户和它的默认资源组。平台管理员能改；租户管理员只看得到自己管的租户。

import {
  api, ApiError, pageHeader, openPanel, formPanel, bindForm, confirmAction, toast, reportError, effect, refreshSession, go, setTenantFilter,
} from '../app.js';
import { h, btn, tag, status, lines, enc, query, rowActions } from '../lib/dom.js';
import { dataTable, loadingBlock, errorBlock, emptyContent, attention, facts, nameCell, tabs } from '../components/table.js';
import { tip, moreMenu } from '../components/tip.js';
import { Form, textInput, selectInput, numberInput, checkboxGroup, withSuffix } from '../components/form.js';
import { tagInput } from '../components/tag-input.js';
import { fmtNum, fmtQuota, joinList, fmtDateTime, fmtOperator } from '../lib/format.js';
import { helpText } from '../lib/help.js';

const ID_RE = /^[a-z][a-z0-9_]{1,31}$/;
const NO_SPACE_RE = /^\S{1,128}$/;
const MEMBER_LABEL = { DEPT: '部门', PERSON: '人' };
const MAX_QUOTA = 100000;
const muted = (text) => h('span', { class: 'muted' }, text);

const VIP_OPTIONS = [
  { value: 'NONE', label: '普通（NONE）' },
  { value: 'P0', label: '核心保障（P0）' },
  { value: 'P1', label: '重点业务（P1）' },
  { value: 'P2', label: '高优业务（P2）' },
];
const ISO_DIMS = [
  ['gatewayAnalytic', '分析网关'],
  ['gatewayServing', '网站网关'],
  ['dbAnalytic', '分析 DB Adapter'],
  ['dbServing', '网站 DB Adapter'],
  ['spark', 'Spark 资源池'],
  ['trino', 'Trino 集群'],
];
const ISO_MODES = [
  { value: 'SHARED', label: '共享池' },
  { value: 'VIP_ELASTIC', label: 'VIP 弹性优先' },
  { value: 'DEDICATED', label: '独立独占' },
];
const ISO_MODE_LABEL = { SHARED: '共享', VIP_ELASTIC: 'VIP弹性', DEDICATED: '独占' };

const DOMAIN_PRESETS = [
  { id: 'power_thermal', name: '功耗热领域', vipTier: 'P1', trinoQuota: 30, sparkQuota: 10, isolation: { trino: 'VIP_ELASTIC' } },
  { id: 'flagship', name: '旗舰', vipTier: 'P0', trinoQuota: 60, sparkQuota: 20, isolation: { trino: 'VIP_ELASTIC', dbAnalytic: 'DEDICATED', spark: 'VIP_ELASTIC' } },
  { id: 'iot', name: 'IOT', vipTier: 'P1', trinoQuota: 40, sparkQuota: 15, isolation: { trino: 'VIP_ELASTIC' } },
  { id: 'nova', name: 'Nova', vipTier: 'P1', trinoQuota: 35, sparkQuota: 10, isolation: {} },
  { id: 'wearable', name: '穿戴', vipTier: 'P2', trinoQuota: 25, sparkQuota: 8, isolation: {} },
  { id: 'audio', name: '音频', vipTier: 'P2', trinoQuota: 20, sparkQuota: 5, isolation: {} },
  { id: 'tablet_pc', name: '平板PC', vipTier: 'P1', trinoQuota: 30, sparkQuota: 10, isolation: {} },
];

function summarizeIsolation(iso) {
  const map = iso || {};
  const special = ISO_DIMS.filter(([k]) => map[k] && map[k] !== 'SHARED')
    .map(([k, lbl]) => `${lbl}:${ISO_MODE_LABEL[map[k]] || map[k]}`);
  return special.length ? special.join(' · ') : '6 维默认共享';
}

export async function render(root) {
  let data = null;
  const addBtn = btn('新建租户', () => data && openCreatePanel(data, load), { kind: 'primary', disabled: true });
  const page = pageHeader(root, {
    title: '租户',
    desc: '业务线的配额、可用集群和管理员。',
    actions: [addBtn],
  });
  page.body.append(loadingBlock());

  async function load() {
    try {
      data = await api.get('/api/v1/tenants');
      addBtn.hidden = !data.canEdit;
      addBtn.disabled = false;
      page.body.replaceChildren(...tenantsView(data, load));
    } catch (e) {
      if (!e.handled) page.body.replaceChildren(errorBlock(e, load, '租户列表'));
    }
  }
  await load();
}

/* ---------------- 列表 ---------------- */

const countOf = (list, kind) => (list || []).filter((m) => m.kind === kind).length;

/** 删不了的原因；能删时返回 null。 */
function cannotDelete(t) {
  if (t.builtIn) return '公共租户不能删';
  if ((t.members || []).length) return '先移除它的归属';
  if (Number(t.serviceAccounts) > 0) return '先把它的服务账号迁走';
  return null;
}

function tenantsView(data, reload) {
  const tenants = data.tenants || [];
  const canEdit = Boolean(data.canEdit);
  const open = (t) => openTenantPanel(t.id, data, reload);
  const missing = tenants.filter((t) => !t.defaultResourceGroup);
  return [
    attention(missing.map((t) => ({
      level: 'error',
      text: `${t.name}没有默认资源组，它的查询会被拒绝`,
      action: { label: '去设置', onClick: () => { setTenantFilter(t.id); go('resource-groups'); } },
    }))),
    dataTable({
      caption: '租户列表',
      rows: tenants,
      empty: emptyContent(canEdit ? '还没有租户。' : '你还不是任何租户的管理员。'),
      columns: [
        {
          label: '租户',
          render: (t) => nameCell(t.name, {
            onOpen: () => open(t),
            ariaLabel: `${canEdit ? '编辑' : '查看'}租户 ${t.name}`,
            sub: t.id,
            tags: [
              t.builtIn ? tag('平台自带') : null,
              t.builtIn ? tip('builtInTenant', { label: '公共租户说明' }) : null,
              t.vipTier && t.vipTier !== 'NONE' ? h('span', { class: 'badge-vip' }, `VIP ${t.vipTier}`) : null,
            ].filter(Boolean),
          }),
        },
        { label: '配额', tip: 'quota', className: 'nowrap', render: (t) => lines([`Trino ${fmtQuota(t.trinoQuota)}`, `Spark ${fmtQuota(t.sparkQuota)}`]) },
        { label: '隔离态势', priority: 2, render: (t) => h('span', { class: 'sub' }, summarizeIsolation(t.isolation)) },
        {
          label: '允许清单',
          tip: 'allowList',
          priority: 2,
          render: (t) => lines([
            (t.trinoGroups || []).length ? `Trino 转发组 ${joinList(t.trinoGroups)}` : status('error', '没有 Trino 转发组'),
            (t.sparkPools || []).length ? `Spark 池 ${joinList(t.sparkPools)}` : muted('没有 Spark 池'),
          ]),
        },
        { label: '管理员', priority: 3, render: (t) => ((t.admins || []).length ? joinList(t.admins) : muted('—')) },
        {
          label: '归属',
          tip: 'members',
          priority: 3,
          render: (t) => (t.builtIn && !(t.members || []).length
            ? muted('没归租户的人')
            : `${countOf(t.members, 'DEPT')} 个部门 · ${countOf(t.members, 'PERSON')} 个人`),
        },
        {
          label: '资源组',
          render: (t) => lines([
            `${fmtNum((t.resourceGroups || []).length)} 个`,
            t.defaultResourceGroup ? h('span', { class: 'sub nowrap' }, `默认 ${t.defaultResourceGroup}`) : status('error', '没有默认'),
          ]),
        },
        { label: '服务账号', num: true, priority: 3, render: (t) => `${fmtNum(t.serviceAccounts)} 个` },
      ],
      actions: (t) => rowActions(
        btn(canEdit ? '编辑' : '查看', () => open(t), { kind: 'text', ariaLabel: `${canEdit ? '编辑' : '查看'}租户 ${t.name}` }),
        canEdit ? moreMenu([
          { label: '删除', danger: true, onClick: () => removeTenant(t, reload), disabled: cannotDelete(t) },
        ], { ariaLabel: `租户 ${t.name} 的更多操作` }) : null),
    }),
  ].filter(Boolean);
}

async function removeTenant(t, reload, sheet) {
  const groups = joinList(t.resourceGroups, '');
  const ok = await confirmAction({
    title: `删除租户 ${t.name}？`,
    message: `会一并删掉它的资源组${groups ? `（${groups}）` : ''}、分组规则、临时提额、允许清单和管理员，不能恢复。`,
    confirmText: '删除',
  });
  if (!ok) return;
  try {
    await api.del(`/api/v1/tenants/${enc(t.id)}`);
    if (sheet) { sheet.markClean(); sheet.close(); }
    toast(effect('已删除'));
    await refreshSession();
    reload();
  } catch (e) {
    reportError(e, { IN_USE: '先移除它的归属，把服务账号迁到别的租户，再删除。' });
  }
}

/* ---------------- 基本信息、配额、允许清单、管理员（新建和修改共用） ---------------- */

/** 选项：平台上已有的转发组或池，再加上当前清单里有、平台上已经没有的（保留可见）。 */
function targetOptions(all, current) {
  return [...new Set([...(all || []), ...(current || [])])].sort().map((x) => ({ value: x, label: x }));
}

function addTenantFields(form, t, targets) {
  form.add('name', textInput({ value: t ? t.name : '', maxLength: 128, placeholder: '比如 商业智能' }), { label: '名称', required: true });
  form.add('vipTier', selectInput({ options: VIP_OPTIONS, value: (t && t.vipTier) || 'NONE', size: 'short' }), {
    label: 'VIP 保障等级',
    hint: '写入查询标签 uqp.vip，供 Trino 资源组和路由策略识别',
  });
  form.section('配额', { tip: 'quota' });
  const row = h('div', { class: 'form-row' });
  form.append(row);
  form.add('trinoQuota', withSuffix(numberInput({ value: t ? t.trinoQuota : 10, min: 0, max: MAX_QUOTA, placeholder: '' }), '个'), {
    label: 'Trino', required: true, into: row, hint: '0 = 不能用 Trino',
  });
  form.add('sparkQuota', withSuffix(numberInput({ value: t ? t.sparkQuota : 0, min: 0, max: MAX_QUOTA, placeholder: '' }), '个'), {
    label: 'Spark', required: true, into: row, hint: '0 = 不能用 Spark',
  });
  form.section('6 维资源隔离策略');
  const isoGrid = h('div', { class: 'iso-grid' });
  form.append(isoGrid);
  const currentIso = (t && t.isolation) || {};
  for (const [dim, lbl] of ISO_DIMS) {
    const item = h('div', { class: 'iso-item' });
    isoGrid.append(item);
    form.add(`iso_${dim}`, selectInput({ options: ISO_MODES, value: currentIso[dim] || 'SHARED' }), {
      label: lbl,
      into: item,
    });
  }
  form.section('允许清单', { tip: 'allowList' });
  const trino = targetOptions(targets.trinoGroups, t && t.trinoGroups);
  form.add('trinoGroups', trino.length ? checkboxGroup({ options: trino, values: (t && t.trinoGroups) || [] }) : tagInput({ value: [], placeholder: '转发组名，回车添加' }), {
    label: 'Trino 转发组',
    required: true,
    hint: trino.length ? '至少选一个' : '还没有 Trino 集群，先到“资源池管理”添加',
  });
  const spark = targetOptions(targets.sparkPools, t && t.sparkPools);
  form.add('sparkPools', spark.length ? checkboxGroup({ options: spark, values: (t && t.sparkPools) || [] }) : tagInput({ value: [], placeholder: '池名，回车添加' }), {
    label: 'Spark 池',
    hint: spark.length ? null : '还没有 Spark 池，要用时先到“资源池管理”新建',
  });
  form.section('管理员', { tip: 'tenantAdmins' });
  if (t && t.builtIn) {
    form.append(h('p', { class: 'field-hint' }, '公共租户仅平台管理员可见与管理，不指派租户管理员。'));
  } else {
    const admins = tagInput({ value: (t && t.admins) || [], placeholder: '人的账号，回车添加', validate: (s) => (NO_SPACE_RE.test(s) && !s.toLowerCase().startsWith('svc_') ? null : '要填人的账号（不带空格，不能是服务账号）。') });
    admins.input.setAttribute('aria-label', '管理员账号');
    form.add('admins', admins, {});
  }
}

function tenantBody(v, builtIn = false) {
  const isolation = {};
  for (const [dim] of ISO_DIMS) {
    isolation[dim] = v[`iso_${dim}`] || 'SHARED';
  }
  return {
    name: v.name,
    vipTier: v.vipTier || 'NONE',
    isolation,
    trinoQuota: v.trinoQuota,
    sparkQuota: v.sparkQuota,
    trinoGroups: v.trinoGroups || [],
    sparkPools: v.sparkPools || [],
    admins: builtIn ? [] : (v.admins || []),
  };
}

function openCreatePanel(data, reload) {
  const targets = data.targets || {};
  const form = new Form();
  const presetBar = h('div', { class: 'preset-bar' },
    h('span', { class: 'preset-bar-label' }, '快速套用业务域模板（可继续微调）：'),
    ...DOMAIN_PRESETS.map((p) => h('button', {
      type: 'button',
      class: 'preset-chip',
      onClick: () => {
        form.field('id').control.set(p.id);
        form.field('name').control.set(p.name);
        form.field('vipTier').control.set(p.vipTier);
        form.field('trinoQuota').control.set(p.trinoQuota);
        form.field('sparkQuota').control.set(p.sparkQuota);
        for (const [dim] of ISO_DIMS) {
          form.field(`iso_${dim}`).control.set((p.isolation && p.isolation[dim]) || 'SHARED');
        }
        if ((targets.trinoGroups || []).length) {
          form.field('trinoGroups').control.set([targets.trinoGroups[0]]);
        }
      },
    }, `${p.name} (${p.vipTier})`)));
  form.append(presetBar);
  form.add('id', textInput({ placeholder: '比如 flagship', maxLength: 32, size: 'short' }), {
    label: '租户编号',
    required: true,
    hint: '小写字母开头，2–32 位；建好后不能改',
    validate: (s) => (ID_RE.test(s) ? null : '要以小写字母开头，2–32 位小写字母、数字或下划线。'),
  });
  addTenantFields(form, null, targets);
  // 默认资源组按下面的值一起建好；一般不用改，所以收起来。
  form.more('默认资源组', { hint: helpText('defaultGroup') });
  form.add('defaultGroupName', textInput({ maxLength: 64, placeholder: '留空时叫 rg_<租户编号>' }), {
    label: '名称',
    validate: (s) => (!s || /^[a-z0-9_]{2,64}$/.test(s) ? null : '要用 2–64 位小写字母、数字、下划线。'),
  });
  const row = h('div', { class: 'form-row' });
  form.append(row);
  form.add('defaultGroupConcurrency', withSuffix(numberInput({ value: 10, blankZero: true }), '个'), { label: '全组并发', into: row });
  form.add('defaultGroupPerAccount', withSuffix(numberInput({ value: 3, blankZero: true }), '个'), { label: '每个账号', into: row });
  formPanel({
    title: '新建租户',
    form,
    fieldForCode: { NAME_TAKEN: 'id' },
    doneText: effect('已新建'),
    onSubmit: async (v) => {
      const defaultGroup = { maxConcurrency: v.defaultGroupConcurrency ?? 0, maxConcurrencyPerAccount: v.defaultGroupPerAccount ?? 0 };
      if (v.defaultGroupName) defaultGroup.name = v.defaultGroupName;
      try {
        await api.post('/api/v1/tenants', { id: v.id, ...tenantBody(v), defaultGroup });
      } catch (e) {
        // 默认资源组的字段在这张表单里叫别的名字。
        if (e instanceof ApiError && e.field && e.field.startsWith('defaultGroup.')) e.field = e.field === 'defaultGroup.name' ? 'defaultGroupName' : null;
        throw e;
      }
      await refreshSession();
      reload();
    },
  });
}

/* ---------------- 编辑面板 ---------------- */

function openTenantPanel(id, data, reload) {
  const canEdit = Boolean(data.canEdit);
  const sheet = openPanel({ title: `${canEdit ? '编辑' : '查看'}租户 ${id}` });
  sheet.setContent(loadingBlock());
  let t = null;
  let current = 'basic';
  const basicPanel = h('div', { class: 'tab-panel', role: 'tabpanel' });
  const membersPanel = h('div', { class: 'tab-panel', role: 'tabpanel', hidden: true });
  let basicFooter = null;
  const closeBtn = btn('关闭', () => sheet.requestClose());

  const tabBar = tabs([{ id: 'basic', label: '基本信息' }, { id: 'members', label: '归属' }], {
    label: '租户内容',
    onSelect: (tabId) => {
      current = tabId;
      basicPanel.hidden = tabId !== 'basic';
      membersPanel.hidden = tabId !== 'members';
      syncFooter();
    },
  });
  basicPanel.setAttribute('aria-labelledby', tabBar.tabId('basic'));
  membersPanel.setAttribute('aria-labelledby', tabBar.tabId('members'));

  // 基本信息页签的底部是 [删除租户] [取消] [保存]；归属是立即保存的列表，底部只有 [关闭]。
  function syncFooter() {
    if (current === 'basic' && basicFooter) {
      sheet.setFooter(basicFooter.cancel, basicFooter.submit);
      sheet.setFooterStart(basicFooter.remove);
    } else {
      sheet.setFooter(closeBtn);
      sheet.setFooterStart(null);
    }
  }

  function subtitle(x) {
    const by = x.updatedBy ? fmtOperator(x.updatedBy) : '';
    const modified = x.updatedAt ? `最后修改 ${fmtDateTime(x.updatedAt)} ${by === '—' ? '' : by}`.trim() : null;
    return [x.id, x.defaultResourceGroup ? `默认资源组 ${x.defaultResourceGroup}` : '没有默认资源组', modified].filter(Boolean).join(' · ');
  }

  async function loadTenant() {
    try {
      t = await api.get(`/api/v1/tenants/${enc(id)}`);
      if (!sheet.isOpen) return false;
      sheet.setTitle(`${canEdit ? '编辑' : '查看'}租户 ${t.name}`, subtitle(t));
      return true;
    } catch (e) {
      if (e.handled) { sheet.close(); return false; }
      if (sheet.isOpen) {
        sheet.setTabs(null);
        sheet.setContent(errorBlock(e, start));
        sheet.setFooter(closeBtn);
      }
      return false;
    }
  }

  async function start() {
    if (!(await loadTenant())) return;
    sheet.setTabs(tabBar.el);
    fillBasic();
    fillMembers();
    sheet.setContent(basicPanel, membersPanel);
    tabBar.select(current);
  }

  const changed = async () => {
    reload();
    if (await loadTenant()) {
      fillMembers();
      // 归属变了，删除租户能不能点也跟着变。
      if (basicFooter && !t.builtIn) basicFooter.setRemoveDisabled(cannotDelete(t));
    }
  };

  function fillBasic() {
    if (!canEdit) {
      basicPanel.replaceChildren(facts([
        ['名称', t.name],
        ['VIP 等级', t.vipTier || 'NONE'],
        ['Trino 配额', fmtQuota(t.trinoQuota)],
        ['Spark 配额', fmtQuota(t.sparkQuota)],
        ['6 维隔离态势', summarizeIsolation(t.isolation)],
        ['Trino 转发组', joinList(t.trinoGroups, '没有')],
        ['Spark 池', joinList(t.sparkPools, '没有')],
        ['管理员', joinList(t.admins, '没有')],
      ]));
      return;
    }
    const form = new Form();
    addTenantFields(form, t, data.targets || {});
    basicPanel.replaceChildren(form.el);
    basicFooter = bindForm(sheet, form, {
      remove: t.builtIn ? null : {
        label: '删除租户',
        disabled: cannotDelete(t),
        onClick: () => removeTenant(t, reload, sheet),
      },
      onSubmit: async (v) => {
        await api.put(`/api/v1/tenants/${enc(t.id)}`, tenantBody(v, t.builtIn));
        await refreshSession();
        reload();
      },
    });
  }

  function fillMembers() {
    const members = t.members || [];
    const table = dataTable({
      caption: '归属',
      rows: members,
      empty: emptyContent(t.builtIn ? '没有单独指定的部门或人；没归任何租户的人都算这里。' : '还没有部门或人归这个租户。'),
      columns: [
        { label: '类型', render: (m) => MEMBER_LABEL[m.kind] || m.kind },
        { label: '部门编号或账号', render: (m) => h('span', { class: 'strong' }, m.value) },
      ],
      actions: canEdit
        ? (m) => btn('移除', () => removeMember(m), { kind: 'text-danger', ariaLabel: `移除${MEMBER_LABEL[m.kind]} ${m.value}` })
        : null,
    });
    // 添加在上，列表在下（和 Token 页签一样，操作放在列表上方）。
    const parts = [];
    if (canEdit) {
      const kind = selectInput({ options: [{ value: 'DEPT', label: '部门' }, { value: 'PERSON', label: '人' }], value: 'DEPT' });
      kind.input.setAttribute('aria-label', '归属类型');
      kind.input.style.maxWidth = '96px';
      const value = textInput({ placeholder: '部门编号（如 D12）或人的账号', maxLength: 128 });
      value.input.setAttribute('aria-label', '部门编号或账号');
      const add = btn('添加', async () => {
        const body = { kind: kind.get(), value: value.get() };
        if (!NO_SPACE_RE.test(body.value)) { toast('请填不带空格的部门编号或账号。', { kind: 'error' }); value.focus(); return; }
        add.disabled = true;
        try {
          await api.post(`/api/v1/tenants/${enc(t.id)}/members`, body);
          toast(effect('已添加'));
          await changed();
        } catch (e) {
          if (e instanceof ApiError && e.code === 'MEMBER_TAKEN') await offerMove(body, e);
          else reportError(e);
        } finally {
          add.disabled = false;
        }
      });
      const addRow = h('div', { class: 'inline-add' }, kind.el, value.el, add);
      // 归属是立即保存的，在这里输入不算“没保存的修改”。
      addRow.addEventListener('input', (e) => e.stopPropagation());
      addRow.addEventListener('change', (e) => e.stopPropagation());
      value.input.addEventListener('keydown', (e) => { if (e.key === 'Enter') { e.preventDefault(); add.click(); } });
      parts.push(h('div', null, addRow, h('p', { class: 'field-hint' }, '部门含下级部门')));
    }
    parts.push(table);
    membersPanel.replaceChildren(...parts);
  }

  async function offerMove(body, err) {
    const ok = await confirmAction({
      title: `把${MEMBER_LABEL[body.kind]} ${body.value} 移到 ${t.name}？`,
      message: err.message,
      confirmText: '移过来',
      danger: false,
    });
    if (!ok) return;
    try {
      await api.put(`/api/v1/tenants/${enc(t.id)}/members`, body);
      toast(effect('已移过来'));
      await changed();
    } catch (e) {
      reportError(e);
    }
  }

  async function removeMember(m) {
    const ok = await confirmAction({
      title: `移除${MEMBER_LABEL[m.kind]} ${m.value}？`,
      message: m.kind === 'DEPT'
        ? '这个部门的人改按上级部门找租户，都找不到就算公共租户。'
        : '这个人改按自己的部门找租户，找不到就算公共租户。',
      confirmText: '移除',
    });
    if (!ok) return;
    try {
      await api.del(`/api/v1/tenants/${enc(t.id)}/members${query({ kind: m.kind, value: m.value })}`);
      toast(effect('已移除'));
      await changed();
    } catch (e) {
      reportError(e);
    }
  }

  start();
}
