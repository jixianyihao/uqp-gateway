// Trino 转发组：按转发组列出登记的 Trino 集群；添加 / 编辑；启用 / 停用 / 删除（都要确认后果）。

import { api, pageHeader, formPanel, confirmAction, toast, reportError, effect } from '../app.js';
import { h, btn, status, uid, enc, rowActions } from '../lib/dom.js';
import { dataTable, loadingBlock, errorBlock, emptyState, section, attention, nameCell } from '../components/table.js';
import { moreMenu } from '../components/tip.js';
import { Form, textInput, checkbox, numberInput, withSuffix } from '../components/form.js';

// 集群名会成为网关管理地址里的一段路径，只能用不需要转义的字符（不能有点）。
const NAME_RE = /^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$/;
const GROUP_RE = /^[A-Za-z0-9_.-]{1,64}$/;
const URL_RE = /^https?:\/\/[^\s/?#]+(:\d+)?(\/\S*)?$/;

const groupOf = (b) => b.routingGroup || '';

export async function render(root) {
  let data = null;
  const addBtn = btn('添加 Trino 集群', () => data && openBackendPanel(null, data, load), { kind: 'primary', disabled: true });
  const page = pageHeader(root, { title: 'Trino 转发组', desc: '按转发组登记 Trino 集群。', actions: [addBtn] });
  page.body.append(loadingBlock());

  async function load() {
    try {
      const [tb, rg] = await Promise.all([
        api.get('/api/v1/trino-backends'),
        api.get('/api/v1/resource-groups').catch((e) => { if (e.handled) throw e; return null; }),
      ]);
      data = { backends: tb.backends || [], groups: (rg && rg.resourceGroups) || [] };
      addBtn.disabled = false;
      page.body.replaceChildren(...groupedView(data, load));
    } catch (e) {
      if (!e.handled) page.body.replaceChildren(errorBlock(e, load, 'Trino 集群列表'));
    }
  }
  await load();
}

/** 转发组 → 用它的资源组；没选转发组的资源组不在里面。 */
function usedByMap(groups) {
  const m = new Map();
  for (const rg of groups) {
    const g = rg.trinoGroup;
    if (!g) continue;
    if (!m.has(g)) m.set(g, []);
    m.get(g).push(rg.name);
  }
  return m;
}

function groupedView(data, reload) {
  const byGroup = new Map();
  for (const b of data.backends) {
    if (!byGroup.has(groupOf(b))) byGroup.set(groupOf(b), []);
    byGroup.get(groupOf(b)).push(b);
  }
  const usedBy = usedByMap(data.groups);
  const items = [];
  const unset = data.groups.filter((rg) => !rg.trinoGroup).map((rg) => rg.name);
  if (unset.length) {
    items.push({ level: 'error', text: `资源组 ${unset.join('、')} 没选 Trino 转发组，Trino 查询会被拒绝`, action: { label: '去资源组', href: '#/resource-groups' } });
  }
  // 一个集群都没有时，下面的空状态已经说了，不再逐个转发组重复。
  for (const [g, rgs] of data.backends.length ? usedBy : []) {
    const list = byGroup.get(g) || [];
    if (!list.some((b) => b.active)) {
      items.push({ level: 'error', text: `转发组 ${g} ${list.length ? '没有启用的集群' : '还没有集群'}，资源组 ${rgs.join('、')} 的 Trino 查询会失败` });
    }
  }
  const out = [attention(items)];
  if (!data.backends.length) {
    out.push(emptyState('还没有 Trino 集群，Trino 查询会失败。'));
    return out.filter(Boolean);
  }
  for (const g of [...byGroup.keys()].sort()) {
    const list = byGroup.get(g);
    const active = list.filter((b) => b.active).length;
    const rgs = usedBy.get(g) || [];
    const sec = section({
      title: `转发组 ${g}`,
      note: `${list.length} 个集群，${active} 个启用 · ${rgs.length ? `资源组 ${rgs.join('、')} 在用` : '还没有资源组在用'}`,
    });
    const open = (b) => openBackendPanel(b, data, reload);
    sec.body.append(dataTable({
      caption: `转发组 ${g} 的 Trino 集群`,
      rows: list,
      columns: [
        { label: 'Trino 集群', render: (b) => nameCell(b.name, { onOpen: () => open(b), ariaLabel: `编辑 Trino 集群 ${b.name}` }) },
        { label: 'Trino 地址', render: (b) => h('span', { class: 'break' }, b.proxyTo || '—') },
        {
          label: '对外地址',
          priority: 3,
          render: (b) => (!b.externalUrl || b.externalUrl === b.proxyTo ? h('span', { class: 'muted nowrap' }, '同 Trino 地址') : h('span', { class: 'break' }, b.externalUrl)),
        },
        { label: '状态', render: (b) => (b.active ? status('ok', '启用') : status('off', '停用')) },
      ],
      actions: (b) => rowActions(
        btn('编辑', () => open(b), { kind: 'text', ariaLabel: `编辑 Trino 集群 ${b.name}` }),
        moreMenu([
          b.active
            ? { label: '停用', onClick: () => setActive(b, false, data, reload) }
            : { label: '启用', onClick: () => setActive(b, true, data, reload) },
          { label: '删除', danger: true, onClick: () => removeBackend(b, data, reload) },
        ], { ariaLabel: `Trino 集群 ${b.name} 的更多操作` })),
    }));
    out.push(sec.el);
  }
  return out.filter(Boolean);
}

/** 这个集群是不是它所在转发组里最后一个启用的；是的话说清楚会影响哪些资源组。 */
function lastActiveWarning(b, data) {
  if (!b.active) return null;
  const g = groupOf(b);
  const others = data.backends.filter((x) => x.name !== b.name && groupOf(x) === g && x.active);
  if (others.length) return null;
  const rgs = usedByMap(data.groups).get(g) || [];
  return rgs.length
    ? `它是转发组 ${g} 里最后一个启用的集群，资源组 ${rgs.join('、')} 的 Trino 查询会失败。`
    : `它是转发组 ${g} 里最后一个启用的集群。`;
}

async function setActive(b, active, data, reload) {
  const ok = active
    ? await confirmAction({
      title: `启用 Trino 集群 ${b.name}？`,
      message: `转发组 ${groupOf(b)} 会开始往它发新查询。请先确认它能正常接查询。`,
      confirmText: '启用',
      danger: false,
    })
    : await confirmAction({
      title: `停用 Trino 集群 ${b.name}？`,
      message: [`转发组 ${groupOf(b)} 不再往它发新查询；正在跑的查询不受影响。`, lastActiveWarning(b, data)],
      confirmText: '停用',
    });
  if (!ok) return;
  try {
    await api.post(`/api/v1/trino-backends/${enc(b.name)}/${active ? 'activate' : 'deactivate'}`);
    toast(effect(active ? '已启用' : '已停用'));
    reload();
  } catch (e) {
    reportError(e);
  }
}

async function removeBackend(b, data, reload, sheet) {
  const ok = await confirmAction({
    title: `删除 Trino 集群 ${b.name}？`,
    message: [`不能恢复，转发组 ${groupOf(b)} 不再往它发新查询；正在跑的查询不受影响。`, lastActiveWarning(b, data)],
    confirmText: '删除',
  });
  if (!ok) return;
  try {
    await api.del(`/api/v1/trino-backends/${enc(b.name)}`);
    if (sheet) { sheet.markClean(); sheet.close(); }
    toast(effect('已删除'));
    reload();
  } catch (e) {
    reportError(e);
  }
}

function openBackendPanel(b, data, reload) {
  const isNew = !b;
  const names = new Set(data.backends.map((x) => x.name));
  const groups = [...new Set([...data.backends.map(groupOf), ...data.groups.map((g) => g.trinoGroup)].filter(Boolean))].sort();
  const listId = uid('routing-groups');
  const form = new Form();
  if (isNew) {
    form.add('name', textInput({ placeholder: '比如 trino-bi-1', maxLength: 64 }), {
      label: '名称',
      required: true,
      hint: '字母或数字开头，最多 64 位；建好后不能改',
      validate: (s) => {
        if (!NAME_RE.test(s)) return '以字母或数字开头，只能用字母、数字、下划线和短横线（不能有点），最多 64 个字符。';
        return names.has(s) ? '这个名称已经有了，请直接编辑它。' : null;
      },
    });
  }
  form.add('proxyTo', textInput({ value: b ? b.proxyTo : '', placeholder: 'http://trino-bi-1.trino.svc.cluster.local:8080', maxLength: 512, size: 'wide' }), {
    label: 'Trino 地址',
    required: true,
    validate: (s) => (URL_RE.test(s) ? null : '请填 http:// 或 https:// 开头的地址。'),
  });
  form.add('externalUrl', textInput({ value: b && b.externalUrl !== b.proxyTo ? b.externalUrl : '', placeholder: '留空同 Trino 地址', maxLength: 512, size: 'wide' }), {
    label: '对外地址',
    validate: (s) => (!s || URL_RE.test(s) ? null : '请填 http:// 或 https:// 开头的地址，或留空。'),
  });
  form.append(h('datalist', { id: listId }, groups.map((g) => h('option', { value: g }))));
  form.add('routingGroup', textInput({ value: b ? groupOf(b) : (groups[0] || ''), list: listId, maxLength: 64, placeholder: '选已有的或填新的' }), {
    label: '转发组',
    required: true,
    validate: (s) => (GROUP_RE.test(s) ? null : '只能用字母、数字、点、下划线和短横线。'),
  });
  form.add('active', checkbox({ label: '启用', checked: b ? Boolean(b.active) : true }), {});
  if (isNew) {
    form.add('memoryMb', withSuffix(numberInput({ value: null, min: 1, placeholder: '' }), 'MB'), {
      label: '可用内存',
      hint: '用来生成兜底建议值，可留空',
    });
  }

  const sheet = formPanel({
    title: isNew ? '添加 Trino 集群' : `编辑 Trino 集群 ${b.name}`,
    subtitle: isNew ? null : `转发组 ${groupOf(b)} · ${b.active ? '启用' : '停用'}`,
    form,
    fieldForCode: { ENVIRONMENT_TAKEN: 'proxyTo', ENVIRONMENT_CHANGED: 'proxyTo', TRINO_UNREACHABLE: 'proxyTo' },
    remove: isNew ? null : { label: '删除集群', onClick: () => removeBackend(b, data, reload, sheet) },
    onSubmit: async (v) => {
      await api.put('/api/v1/trino-backends', {
        name: isNew ? v.name : b.name,
        proxyTo: v.proxyTo,
        externalUrl: v.externalUrl || null,
        routingGroup: v.routingGroup,
        active: v.active,
        ...(isNew && v.memoryMb ? { memoryMb: v.memoryMb } : {}),
      });
      reload();
    },
  });
}
