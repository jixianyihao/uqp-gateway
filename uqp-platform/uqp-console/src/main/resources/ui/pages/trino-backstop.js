// Trino 集群兜底：每个 Trino 集群整体最多跑、排多少查询（不分租户）。一张表列出所有集群和状态，
// 面板里改数值。只有平台管理员能看和改。

import { api, ApiError, pageHeader, openPanel, bindForm, confirmAction, toast, reportError } from '../app.js';
import { h, btn, status, enc, query, rowActions } from '../lib/dom.js';
import { dataTable, loadingBlock, errorBlock, emptyState, attention, nameCell } from '../components/table.js';
import { tip, moreMenu } from '../components/tip.js';
import { Form, textInput, numberInput, withSuffix } from '../components/form.js';
import { fmtNum, fmtDateTime, fmtFull, fmtOperator } from '../lib/format.js';

const ENV_RE = /^[a-z0-9][_a-z0-9]*$/;
const NUMBER_FIELDS = [
  { key: 'maxConcurrency', head: '同时最多', unit: '个', tip: 'bsConcurrency' },
  { key: 'maxQueued', head: '排队最多', unit: '个', tip: 'bsQueued' },
  { key: 'memoryMb', head: '内存（MB）', unit: 'MB', tip: 'bsMemory' },
  { key: 'weight', head: '权重', unit: '', tip: 'bsWeight' },
];
const SYNC_VIEW = {
  IN_SYNC: () => status('ok', '已生效'),
  OUT_OF_SYNC: () => status('warn', '不一致'),
  NOT_WRITTEN: () => status('error', '未写入'),
  UNKNOWN: () => status('error', '读不到'),
};

export async function render(root) {
  const page = pageHeader(root, {
    title: 'Trino 集群兜底',
    tip: 'backstop',
    desc: '每个 Trino 集群整体最多跑多少查询。',
  });
  page.body.append(loadingBlock());

  async function load() {
    try {
      const data = await api.get('/api/v1/trino-backstop');
      page.body.replaceChildren(...backstopView(data, load));
    } catch (e) {
      if (!e.handled) page.body.replaceChildren(errorBlock(e, load, '兜底数值'));
    }
  }
  await load();
}

function backstopView(data, reload) {
  const parts = data.parts || [];
  const unset = data.unset || [];
  const clusters = data.clusters || [];
  if (!clusters.length && !unset.length) {
    return [emptyState('还没有 Trino 集群。', h('a', { class: 'btn btn-primary', href: '#/trino-backends' }, '去添加 Trino 集群'))];
  }
  const rows = [
    ...unset.map((u) => ({ ...u, unset: true, registered: true })),
    ...clusters,
  ];
  const open = (c) => openBackstopPanel(c.cluster, c.unset ? null : c, parts, reload, c);
  return [
    attention(unset.map((u) => ({
      level: 'error',
      text: `Trino 集群 ${u.cluster} 还没有兜底数值，会拒绝所有查询`,
      action: { label: '设置', onClick: () => openBackstopPanel(u.cluster, null, parts, reload, u) },
    }))),
    dataTable({
      caption: 'Trino 集群兜底',
      rows,
      columns: [
        { label: 'Trino 集群', render: (c) => nameCell(c.cluster, { onOpen: () => open(c), ariaLabel: `${c.unset ? '设置' : '编辑'} ${c.cluster} 的兜底` }) },
        {
          label: '转发组',
          render: (c) => (c.registered === false
            ? h('span', { class: 'muted' }, '已不在转发组')
            : [c.routingGroup || '—', c.active === false ? h('span', { class: 'sub' }, '集群已停用') : null]),
        },
        { label: '集群标识', priority: 2, render: (c) => (c.environment ? h('span', { class: 'mono' }, c.environment) : h('span', { class: 'muted' }, '—')) },
        {
          label: '整个集群',
          priority: 2,
          render: (c) => {
            const g = (c.parts || {}).global;
            return g ? h('span', { class: 'nowrap' }, `并发 ${fmtNum(g.maxConcurrency)} 个 · 排队 ${fmtNum(g.maxQueued)} 个`) : h('span', { class: 'muted' }, '—');
          },
        },
        { label: '状态', render: (c) => (c.unset ? status('error', '未设置') : (SYNC_VIEW[c.sync] || (() => c.sync || '—'))()) },
        {
          label: '最后修改',
          priority: 3,
          render: (c) => (c.updatedAt ? h('span', { class: 'nowrap', title: fmtFull(c.updatedAt) }, `${fmtDateTime(c.updatedAt)} ${c.updatedBy ? fmtOperator(c.updatedBy) : ''}`.trim()) : h('span', { class: 'muted' }, '—')),
        },
      ],
      actions: (c) => (c.unset
        ? btn('设置', () => open(c), { kind: 'text', ariaLabel: `设置 ${c.cluster} 的兜底` })
        : rowActions(
          btn('编辑', () => open(c), { kind: 'text', ariaLabel: `编辑 ${c.cluster} 的兜底` }),
          moreMenu([
            { label: '重新写入', onClick: () => applyAgain(c, reload) },
            { label: '删除数值', danger: true, onClick: () => removeNumbers(c, reload) },
          ], { ariaLabel: `${c.cluster} 兜底的更多操作` }))),
    }),
  ].filter(Boolean);
}

async function applyAgain(c, reload) {
  try {
    const r = await api.post(`/api/v1/trino-backstop/${enc(c.cluster)}/apply`);
    const w = r.written || {};
    toast(w.inserted || w.updated || w.deleted ? '已重新写入，约 1 秒后生效' : '集群里已经是这些数值，不用改');
    reload();
  } catch (e) {
    reportError(e);
    reload();
  }
}

async function removeNumbers(c, reload, sheet) {
  const ok = await confirmAction({
    title: `删除 ${c.cluster} 的兜底数值？`,
    message: '只删控制台里的数值，集群照常运行。',
    confirmText: '删除',
  });
  if (!ok) return;
  try {
    await api.del(`/api/v1/trino-backstop/${enc(c.cluster)}`);
    if (sheet) { sheet.markClean(); sheet.close(); }
    toast('已删除');
    reload();
  } catch (e) {
    reportError(e);
  }
}

/* ---------------- 编辑面板 ---------------- */

function openBackstopPanel(cluster, current, parts, reload, row) {
  const sheet = openPanel({
    title: `${current ? '编辑' : '设置'} ${cluster} 的兜底`,
    subtitle: row && row.routingGroup ? `转发组 ${row.routingGroup}` : null,
  });
  const form = new Form();

  // 集群标识，旁边可以直接从集群读取。
  const env = textInput({ value: current ? current.environment : '', maxLength: 128, placeholder: '比如 trino_bi_1', size: 'short' });
  let envField = null;
  const readEnv = btn('从集群读取', async () => {
    readEnv.disabled = true;
    try {
      const r = await api.get(`/api/v1/trino-backstop/${enc(cluster)}/environment`);
      env.set(r.environment);
      // 集群里已经有这个标识的兜底（比如部署时写的）：把它的数值填进来，照着保存就是接管它。
      if (r.existing && !current) fillNumbers(r.existing);
      sheet.markDirty();
      envField.setError(null);
    } catch (e) {
      if (!e.handled) envField.setError(e.message);
    } finally {
      readEnv.disabled = false;
    }
  });
  envField = form.add('environment', { ...env, el: h('div', { class: 'inline-add' }, env.input, readEnv) }, {
    label: '集群标识（environment）',
    required: true,
    hint: '和集群配置一致；可从集群读取',
    validate: (s) => (ENV_RE.test(s) ? null : '只能用小写字母、数字和下划线，以字母或数字开头。'),
  });

  // 按内存填建议值
  form.section('按内存填建议值', { tip: 'suggested' });
  const memory = withSuffix(numberInput({ value: null, min: 1, placeholder: '比如 409600' }), 'MB');
  memory.input.setAttribute('aria-label', '集群可用内存（MB）');
  const suggest = btn('填建议值', async () => {
    const v = memory.get();
    if (!v || memory.validate()) { toast('请先填集群可用内存（MB）。', { kind: 'error' }); memory.focus(); return; }
    suggest.disabled = true;
    try {
      const r = await api.get(`/api/v1/trino-backstop/suggested${query({ memoryMb: v })}`);
      fillNumbers(r.parts || {});
      sheet.markDirty();
    } catch (e) {
      reportError(e);
    } finally {
      suggest.disabled = false;
    }
  });
  form.append(h('div', { class: 'inline-add' }, memory.el, suggest));

  // 数值：行是各层，列是四个数
  form.section('数值');
  const grid = h('div', { class: 'grid-form is-wide', style: { '--cols': 4 } },
    h('span', { class: 'gf-head', 'aria-hidden': 'true' }),
    NUMBER_FIELDS.map((f) => h('span', { class: 'gf-head' }, f.head, tip(f.tip, { label: `${f.head}说明` }))));
  form.append(grid);
  const controls = {};
  for (const p of parts) {
    const n = (current && current.parts && current.parts[p.part]) || {};
    // “分析（调度作业、智能体、人工查询）”太长会折行：行名只写“分析”，括号里的放进“?”。
    const m = /^(.+?)（(.+)）$/.exec(p.label || '');
    grid.append(m
      ? h('span', { class: 'gf-label has-tip' }, m[1], tip({ text: `包括${m[2]}` }, { label: `${m[1]}包括哪些` }))
      : h('span', { class: 'gf-label', 'aria-hidden': 'true' }, p.label));
    for (const f of NUMBER_FIELDS) {
      const name = `parts.${p.part}.${f.key}`;
      if (f.key === 'weight' && p.root) {
        grid.append(h('span', { class: 'muted', 'aria-hidden': 'true' }, '—'));
        continue;
      }
      const min = (f.key === 'maxConcurrency' && p.root) || f.key === 'memoryMb' || f.key === 'weight' ? 1 : 0;
      const control = numberInput({ value: n[f.key] ?? null, min, placeholder: '' });
      controls[name] = control;
      form.add(name, control, { label: f.head, labelPrefix: p.label, labelClass: 'gf-cell-label', into: grid, required: true });
    }
  }

  function fillNumbers(suggested) {
    for (const [name, control] of Object.entries(controls)) {
      const [, part, key] = name.split('.');
      const v = suggested[part] && suggested[part][key];
      if (v !== undefined && v !== null) {
        control.set(v);
        control.input.dispatchEvent(new Event('input', { bubbles: true }));
      }
    }
  }

  sheet.setContent(form.el);
  bindForm(sheet, form, {
    doneText: false,
    remove: current ? { label: '删除数值', onClick: () => removeNumbers(row || { cluster }, reload, sheet) } : null,
    onSubmit: async (v) => {
      const body = { environment: v.environment, parts: {} };
      for (const p of parts) {
        const one = {};
        for (const f of NUMBER_FIELDS) {
          const name = `parts.${p.part}.${f.key}`;
          if (name in v) one[f.key] = v[name];
        }
        body.parts[p.part] = one;
      }
      try {
        const r = await api.put(`/api/v1/trino-backstop/${enc(cluster)}`, body);
        const w = r.written || {};
        toast(w.inserted || w.updated || w.deleted ? '已保存，约 1 秒后生效' : '已保存；集群里已经是这些数值');
      } catch (e) {
        if (!(e instanceof ApiError) || e.code !== 'BACKSTOP_NOT_APPLIED') throw e;
        // 数值已经存下了，只是没在集群上生效：关掉面板，表格里的状态会显示出来，可以“重新写入”。
        toast(e.message, { kind: 'error' });
      }
      reload();
    },
  });
}
