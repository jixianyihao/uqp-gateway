// 入口允许网段：分析入口和网站入口各一张表；添加网段（对话框）、移除网段。

import { api, pageHeader, formDialog, confirmAction, toast, reportError, effect } from '../app.js';
import { h, btn, status, query } from '../lib/dom.js';
import { dataTable, loadingBlock, errorBlock, emptyContent, section, notice, actionButton } from '../components/table.js';
import { Form, textInput, radioGroup } from '../components/form.js';

const ENTRIES = [
  { entry: 'analytic', title: '分析入口', tip: 'analyticEntry' },
  { entry: 'serving', title: '网站入口', tip: 'servingEntry' },
];

const OPEN_ALL = new Set(['0.0.0.0/0', '::/0']);

function isIPv4(s) {
  const parts = s.split('.');
  return parts.length === 4 && parts.every((p) => /^\d{1,3}$/.test(p) && Number(p) <= 255);
}

function isIPv6(s) {
  if (!/^[0-9a-fA-F:.]+$/.test(s) || !s.includes(':')) return false;
  const doubles = s.split('::').length - 1;
  if (doubles > 1) return false;
  const groups = s.split(':').filter((g) => g !== '');
  if (groups.some((g) => !/^[0-9a-fA-F]{1,4}$/.test(g) && !isIPv4(g))) return false;
  return doubles === 1 ? groups.length < 8 : groups.length === 8 || (groups.length === 7 && isIPv4(groups[6]));
}

/** 只查格式；规范化交给服务端。 */
export function checkCidr(s) {
  const m = /^([^/\s]+)\/(\d{1,3})$/.exec(s);
  if (!m) return '请写成“地址/前缀长度”，比如 10.20.0.0/16；单个地址写 /32。';
  const [, ip, lenText] = m;
  const len = Number(lenText);
  if (ip.includes(':')) {
    if (!isIPv6(ip)) return 'IPv6 地址格式不对，比如 fd00::/8。';
    if (len > 128) return 'IPv6 的前缀长度最大是 128。';
  } else {
    if (!isIPv4(ip)) return 'IPv4 地址格式不对：四段数字，每段 0–255。';
    if (len > 32) return 'IPv4 的前缀长度最大是 32。';
  }
  return null;
}

export async function render(root) {
  let lists = null;
  const addBtn = btn('添加网段', () => lists && openAddDialog(lists, load), { kind: 'primary', disabled: true });
  const page = pageHeader(root, {
    title: '入口允许网段',
    desc: '普通 token 只能从这些网段连入口。',
    actions: [addBtn],
  });
  const sections = ENTRIES.map((e) => ({ ...e, sec: section({ title: e.title, tip: e.tip }) }));
  const grid = h('div', { class: 'two-col' }, sections.map((s) => s.sec.el));
  page.body.append(loadingBlock());

  async function load() {
    try {
      const d = await api.get('/api/v1/allowed-networks');
      const all = d.allowedNetworks || [];
      lists = Object.fromEntries(ENTRIES.map((e) => [e.entry, all.filter((n) => n.entry === e.entry).map((n) => n.cidr)]));
      for (const s of sections) s.sec.body.replaceChildren(...entryView(s, lists[s.entry], load));
      addBtn.disabled = false;
      page.body.replaceChildren(grid);
    } catch (e) {
      if (!e.handled) page.body.replaceChildren(errorBlock(e, load, '入口允许网段'));
    }
  }
  await load();
}

function entryView(s, list, reload) {
  const openAll = list.some((c) => OPEN_ALL.has(c));
  return [
    openAll && list.length > 1 ? notice('列表里有不限来源的网段，其他网段暂时不起作用。') : null,
    dataTable({
      caption: `${s.title}允许的网段`,
      rows: list.map((cidr) => ({ cidr })),
      empty: emptyContent(`列表是空的：${s.title}不放行任何普通 token。`),
      columns: [
        { label: '网段', render: (r) => [h('span', { class: 'mono' }, r.cidr), OPEN_ALL.has(r.cidr) ? h('span', { style: { marginLeft: '12px' } }, status('warn', '不限来源')) : null] },
      ],
      actions: (r) => actionButton('移除', () => removeCidr(s, r.cidr, list, reload), {
        kind: 'text-danger',
        ariaLabel: `从${s.title}移除 ${r.cidr}`,
        disabled: list.length <= 1 ? '最后一个网段不能移除，先添加新的再移除' : null,
      }),
    }),
  ].filter(Boolean);
}

function openAddDialog(lists, reload) {
  const form = new Form();
  form.add('entry', radioGroup({ options: ENTRIES.map((e) => ({ value: e.entry, label: e.title })), value: 'analytic' }), { label: '入口' });
  form.add('cidr', textInput({ placeholder: '10.20.0.0/16', maxLength: 64 }), {
    label: '网段',
    required: true,
    hint: '单个地址写 /32',
    validate: (v, all) => {
      const err = checkCidr(v);
      if (err) return err;
      return (lists[all.entry] || []).includes(v) ? '这个网段已经在列表里了。' : null;
    },
  });
  formDialog({
    title: '添加网段',
    form,
    submitText: '添加',
    doneText: effect('已添加'),
    fieldForCode: { BAD_REQUEST: 'cidr', VALIDATION_FAILED: 'cidr', ALREADY_EXISTS: 'cidr' },
    onSubmit: async (v) => {
      await api.post('/api/v1/allowed-networks', { entry: v.entry, cidr: v.cidr });
      reload();
    },
  });
}

async function removeCidr(s, cidr, list, reload) {
  const rest = list.filter((c) => c !== cidr);
  let message;
  if (rest.some((c) => OPEN_ALL.has(c))) message = `列表里还有不限来源的网段，移除后${s.title}照样不限制来源。`;
  else if (OPEN_ALL.has(cidr)) message = `移除后，只有 ${rest.join('、')} 里的地址能用普通 token 连${s.title}。`;
  else message = `来自 ${cidr} 的普通 token 不能再连${s.title}。`;
  const ok = await confirmAction({ title: `从${s.title}移除 ${cidr}？`, message, confirmText: '移除' });
  if (!ok) return;
  try {
    await api.del(`/api/v1/allowed-networks${query({ entry: s.entry, cidr })}`);
    toast(effect('已移除'));
    reload();
  } catch (e) {
    reportError(e);
  }
}
