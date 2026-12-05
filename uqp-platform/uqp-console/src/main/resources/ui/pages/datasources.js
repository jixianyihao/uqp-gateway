// 数据源：列表；编辑面板（cid、名称、引擎、状态、catalog 与权限名、入口、连接凭据），只显示和这个引擎有关的项。
// 凭据只显示“有没有、第几版”，可以填写或更换，值从不显示。

import { api, pageHeader, openPanel, bindForm, effect, tenantName } from '../app.js';
import { h, btn, status, lines } from '../lib/dom.js';
import { dataTable, loadingBlock, errorBlock, emptyContent, nameCell } from '../components/table.js';
import { tip } from '../components/tip.js';
import { Form, textInput, selectInput, radioGroup, checkboxGroup } from '../components/form.js';
import { fmtDateTime, label, joinList, ENGINE_LABEL, ENGINE_OPTIONS, KIND_LABEL, DB_ENGINES } from '../lib/format.js';

const CID_RE = /^[A-Za-z0-9_-]{1,64}$/;
const CATALOG_RE = /^[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}$/;
const USAGES = [
  { key: 'analytic', label: '分析用' },
  { key: 'serving', label: '网站用' },
];
const isDb = (engine) => DB_ENGINES.includes(String(engine || '').toUpperCase());
const muted = (text) => h('span', { class: 'muted nowrap' }, text);

export async function render(root) {
  let data = null;
  const addBtn = btn('新建数据源', () => data && openDataSourcePanel(null, data, load), { kind: 'primary', disabled: true });
  const page = pageHeader(root, { title: '数据源', desc: '登记数据源和连接凭据。', actions: [addBtn] });
  page.body.append(loadingBlock());

  async function load() {
    try {
      const [ds, ag, tb, ts] = await Promise.all([
        api.get('/api/v1/datasources'),
        api.get('/api/v1/adapter-groups'),
        api.get('/api/v1/trino-backends').catch((e) => { if (e.handled) throw e; return null; }),
        api.get('/api/v1/tenants').catch((e) => { if (e.handled) throw e; return null; }),
      ]);
      data = {
        list: ds.datasources || [],
        adapterGroups: ag.adapterGroups,
        backends: ((tb && tb.backends) || []).map((b) => b.name),
        tenants: (ts && ts.tenants) || [],
      };
      addBtn.disabled = false;
      page.body.replaceChildren(listView(data, load));
    } catch (e) {
      if (!e.handled) page.body.replaceChildren(errorBlock(e, load, '数据源列表'));
    }
  }
  await load();
}

function catalogText(d) {
  const cats = d.catalogs || [];
  if (!cats.length) return muted('—');
  return lines(cats.map((c) => (c.permissionName && c.permissionName !== c.name ? `${c.name}（权限名 ${c.permissionName}）` : c.name)));
}

function secretText(d) {
  if (d.engine === 'TRINO') return muted('不需要');
  const byUsage = Object.fromEntries((d.secrets || []).map((s) => [s.usage, s]));
  return lines(USAGES.map((u) => {
    const s = byUsage[u.key];
    return s ? h('span', { class: 'nowrap' }, `${u.label} 第 ${s.secretVersion} 版`) : h('span', { class: 'muted nowrap' }, `${u.label} 没有`);
  }));
}

function analyticText(d) {
  if (!isDb(d.engine)) return muted('按资源组');
  return d.adapterGroupAnalytic ? h('span', { class: 'nowrap' }, d.adapterGroupAnalytic) : status('error', '未设置');
}

function servingText(d) {
  if (d.adapterGroupServing) return h('span', { class: 'nowrap' }, d.adapterGroupServing);
  if (d.trinoClusterServing) return h('span', { class: 'nowrap' }, `Trino ${d.trinoClusterServing}`);
  return muted('不能查');
}

function listView(data, reload) {
  const open = (d) => openDataSourcePanel(d, data, reload);
  return dataTable({
    caption: '数据源',
    rows: data.list,
    empty: emptyContent('还没有数据源。'),
    columns: [
      { label: '数据源', render: (d) => nameCell(d.name, { onOpen: () => open(d), ariaLabel: `编辑数据源 ${d.name}`, sub: `cid ${d.cid} · ${label(ENGINE_LABEL, d.engine)}` }) },
      { label: 'catalog', tip: 'catalog', priority: 2, render: catalogText },
      { label: '分析入口', priority: 3, render: analyticText },
      { label: '网站入口', priority: 2, render: servingText },
      {
        label: '授权租户',
        priority: 3,
        render: (d) => ((d.authorizedTenants || []).length
          ? joinList(d.authorizedTenants.map((id) => tenantName(id)))
          : muted('全平台共享')),
      },
      { label: '凭据', tip: 'secret', priority: 3, render: secretText },
      { label: '状态', render: (d) => (d.status === 'INACTIVE' ? status('off', '停用') : status('ok', '启用')) },
    ],
    actions: (d) => btn('编辑', () => open(d), { kind: 'text', ariaLabel: `编辑数据源 ${d.name}` }),
  });
}

/* ---------------- catalog 编辑 ---------------- */

function catalogEditor(value) {
  const rowsEl = h('div', { class: 'catalog-rows' });
  const head = h('div', { class: 'catalog-row catalog-head' },
    h('span', null, 'catalog 名'), h('span', { style: { display: 'flex', alignItems: 'center' } }, '权限名', tip('permissionName', { label: '权限名说明' })), h('span'));
  const emit = () => rowsEl.dispatchEvent(new Event('input', { bubbles: true }));
  const updateHead = () => { head.hidden = rowsEl.childElementCount === 0; };

  function addRow(c = {}) {
    const name = h('input', {
      type: 'text', class: 'input', value: c.name || '', 'aria-label': 'catalog 名', autocomplete: 'off', spellcheck: 'false', maxlength: 128,
    });
    const perm = h('input', {
      type: 'text', class: 'input', value: c.permissionName || '', 'aria-label': '权限名', placeholder: '同 catalog 名', autocomplete: 'off', spellcheck: 'false', maxlength: 128,
    });
    const row = h('div', { class: 'catalog-row' }, name, perm);
    row.append(btn('移除', () => {
      row.remove();
      updateHead();
      emit();
      addBtn.focus();
    }, { kind: 'text-danger', ariaLabel: '移除这一行 catalog' }));
    rowsEl.append(row);
    updateHead();
    return name;
  }

  const addBtn = btn('添加 catalog', () => addRow().focus());
  (value || []).forEach((c) => addRow(c));
  updateHead();

  const rows = () => [...rowsEl.children].map((r) => {
    const [n, p] = r.querySelectorAll('input');
    return { name: n.value.trim(), permissionName: p.value.trim() };
  });

  return {
    el: h('div', { class: 'catalogs', role: 'group', 'aria-label': 'catalog 与权限名' }, head, rowsEl, addBtn),
    isGroup: true,
    get: () => rows().filter((c) => c.name).map((c) => ({ name: c.name, permissionName: c.permissionName || c.name })),
    set: () => {},
    focus: () => { const first = rowsEl.querySelector('input'); (first || addBtn).focus(); },
    validate: () => {
      const seen = new Set();
      for (const c of rows()) {
        if (!c.name && c.permissionName) return '有一行只填了权限名，请补上 catalog 名或移除这一行。';
        if (!c.name) continue;
        if (!CATALOG_RE.test(c.name)) return `catalog 名“${c.name}”只能用字母、数字、下划线、点和短横线。`;
        if (c.permissionName && !CATALOG_RE.test(c.permissionName)) return `权限名“${c.permissionName}”只能用字母、数字、下划线、点和短横线。`;
        const key = c.name.toLowerCase();
        if (seen.has(key)) return `catalog 名“${c.name}”重复了（不分大小写）。`;
        seen.add(key);
      }
      return null;
    },
  };
}

/* ---------------- 凭据 ---------------- */

function secretControl({ meta, engineOf }) {
  let open = false;
  const statusEl = h('span', null,
    meta ? status('ok', `已设置 · 第 ${meta.secretVersion} 版 · ${fmtDateTime(meta.updatedAt)}`) : status('off', '还没有设置'));
  const mk = (text, control) => h('div', null, h('label', { class: 'mini-label', for: control.id }, text), control.el);
  const jdbc = textInput({ placeholder: 'jdbc:mysql://主机:3306/库名', maxLength: 512, size: 'wide' });
  const endpoint = textInput({ placeholder: 'http://主机:端口', maxLength: 512, size: 'wide' });
  const user = textInput({ maxLength: 128 });
  const pass = textInput({ type: 'password', maxLength: 256, autocomplete: 'new-password' });
  const endpointRow = mk('服务地址', endpoint);
  const fields = h('div', { class: 'secret-fields', hidden: true },
    mk('JDBC 地址', jdbc),
    endpointRow,
    mk('用户名', user),
    mk('密码', pass),
    h('p', { class: 'field-hint' }, '地址、用户名、密码都要重填'));
  const closedText = meta ? '更换' : '填写';
  // 展开后按钮变成“不更换 / 不填写”，不和面板底部的“取消”混在一起。
  const openText = meta ? '不更换' : '不填写';
  const toggle = btn(closedText, () => {
    open = !open;
    fields.hidden = !open;
    toggle.textContent = open ? openText : closedText;
    toggle.setAttribute('aria-expanded', String(open));
    if (open) jdbc.focus();
    toggle.dispatchEvent(new Event('change', { bubbles: true }));
  }, { kind: 'secondary' });
  toggle.setAttribute('aria-expanded', 'false');
  const el = h('div', { class: 'secret-block', role: 'group' }, h('div', { class: 'secret-head' }, statusEl, toggle), fields);
  // 服务地址只有 Spark 用。
  const sync = () => { endpointRow.hidden = engineOf() !== 'SPARK'; };
  sync();
  return {
    el,
    isGroup: true,
    sync,
    get: () => (open
      ? { jdbcUrl: jdbc.get(), endpoint: endpointRow.hidden ? '' : endpoint.get(), username: user.get(), password: pass.input.value }
      : null),
    set: () => {},
    focus: () => (open ? jdbc.focus() : toggle.focus()),
    validate: () => {
      if (!open) return null;
      const engine = engineOf();
      const v = { jdbcUrl: jdbc.get(), endpoint: endpoint.get(), username: user.get() };
      if (engine === 'SPARK') {
        if (!v.jdbcUrl && !v.endpoint) return '请至少填服务地址或 JDBC 地址。';
      } else {
        if (!v.jdbcUrl) return '请填 JDBC 地址。';
        if (!v.username) return '请填用户名。';
      }
      return null;
    },
  };
}

/* ---------------- 编辑面板 ---------------- */

function openDataSourcePanel(ds, data, reload) {
  const isNew = !ds;
  const v = ds || { engine: 'MYSQL', status: 'ACTIVE', catalogs: [] };
  const cids = new Set(data.list.map((d) => String(d.cid)));
  const groupOptions = (entry, engine, none) => [{ value: '', label: none }, ...data.adapterGroups
    .filter((g) => engine !== 'TRINO' && String(g.entry).toLowerCase() === entry
      && String(g.kind).toUpperCase() === (engine === 'SPARK' ? 'SPARK' : 'DB'))
    .map((g) => ({ value: g.name, label: `${g.name}（${label(KIND_LABEL, g.kind)}）` }))];

  const form = new Form();
  if (isNew) {
    form.add('cid', textInput({ maxLength: 64, placeholder: '比如 48', size: 'short' }), {
      label: 'cid',
      required: true,
      hint: '调用方用它选数据源；建好后不能改',
      validate: (s) => {
        if (!CID_RE.test(s)) return '只能用字母、数字、下划线和短横线。';
        return cids.has(s) ? '这个 cid 已经有了，请直接编辑它。' : null;
      },
    });
  }
  form.add('name', textInput({ value: v.name || '', maxLength: 128, placeholder: '比如 mysql_biz_sales' }), { label: '名称', required: true });
  const row = h('div', { class: 'form-row' });
  form.append(row);
  form.add('engine', selectInput({ options: ENGINE_OPTIONS, value: v.engine || 'MYSQL', size: 'short' }), { label: '引擎', required: true, into: row });
  form.add('status', radioGroup({
    options: [{ value: 'ACTIVE', label: '启用' }, { value: 'INACTIVE', label: '停用' }],
    value: v.status || 'ACTIVE',
  }), { label: '状态', into: row });

  form.section('catalog', { tip: 'catalog' });
  form.add('catalogs', catalogEditor(v.catalogs || []), {});

  form.section('入口');
  const analyticGroup = selectInput({ options: [], value: v.adapterGroupAnalytic || '' });
  const servingGroup = selectInput({ options: [], value: v.adapterGroupServing || '' });
  form.add('adapterGroupAnalytic', analyticGroup, {
    label: '分析用的 Adapter 组',
    showIf: (vals) => isDb(vals.engine),
  });
  form.add('adapterGroupServing', servingGroup, {
    label: '网站用的 Adapter 组',
    showIf: (vals) => vals.engine !== 'TRINO',
  });
  form.add('trinoClusterServing', selectInput({
    options: [{ value: '', label: '不用（网站不能查）' }, ...data.backends.map((n) => ({ value: n, label: n }))],
    value: v.trinoClusterServing || '',
  }), {
    label: '网站用的 Trino 集群',
    showIf: (vals) => vals.engine === 'TRINO',
  });

  if ((data.tenants || []).length) {
    form.section('租户凭据隔离授权');
    form.add('authorizedTenants', checkboxGroup({
      options: data.tenants.map((t) => ({ value: t.id, label: `${t.name}（${t.id}）` })),
      values: v.authorizedTenants || [],
    }), {
      label: '允许访问的租户',
      hint: '全不勾选表示全平台共享；勾选后，独占 DB Adapter 池仅在所属租户位于此列表时才允许拉取本数据源凭据',
    });
  }

  const credSection = form.section('连接凭据', { tip: 'secret' });
  const metaByUsage = Object.fromEntries(((ds && ds.secrets) || []).map((s) => [s.usage, s]));
  const engineOf = () => form.field('engine').control.get();
  const updateGroupOptions = () => {
    analyticGroup.setOptions(groupOptions('analytic', engineOf(), '不指定（分析入口不能查）'));
    servingGroup.setOptions(groupOptions('serving', engineOf(), '不用（网站不能查）'));
  };
  form.field('engine').control.input.addEventListener('change', updateGroupOptions);
  updateGroupOptions();
  const secrets = [];
  for (const u of USAGES) {
    // 字段名和接口一致（analyticSecret / servingSecret），服务端指出的错误能落在对应的凭据下面。
    const control = secretControl({ meta: metaByUsage[u.key], engineOf });
    secrets.push(control);
    form.add(`${u.key}Secret`, control, {
      label: u.label,
      showIf: (vals) => vals.engine !== 'TRINO',
    });
  }
  const syncEngine = () => {
    credSection.hidden = engineOf() === 'TRINO';
    secrets.forEach((s) => s.sync());
  };
  form.el.addEventListener('change', syncEngine);
  syncEngine();
  form.refresh();

  const sheet = openPanel({
    title: isNew ? '新建数据源' : `编辑数据源 ${ds.name}`,
    subtitle: isNew ? null : `cid ${ds.cid} · ${label(ENGINE_LABEL, ds.engine)} · 最后修改 ${fmtDateTime(ds.updatedAt)}`,
  });
  sheet.setContent(form.el);
  let secretChanged = false;
  bindForm(sheet, form, {
    doneText: () => (secretChanged ? '已保存，约 1 分钟内用上新凭据' : effect('已保存')),
    onSubmit: async (val) => {
      const body = {
        cid: isNew ? val.cid : String(ds.cid),
        name: val.name,
        engine: val.engine,
        catalogs: val.catalogs,
        // 旧 Spark 数据源可保留与引擎兼容的登记值；分析请求实际按资源池选组。
        adapterGroupAnalytic: analyticGroup.get(),
        adapterGroupServing: val.adapterGroupServing || null,
        trinoClusterServing: val.trinoClusterServing || null,
        status: val.status,
      };
      if (val.authorizedTenants !== undefined) {
        body.authorizedTenants = val.authorizedTenants || [];
      }
      // 凭据和目录一起提交，服务端在同一个事务里保存：要么都存上，要么都不存。
      secretChanged = false;
      for (const u of USAGES) {
        const s = val[`${u.key}Secret`];
        if (s) {
          body[`${u.key}Secret`] = secretBody(val.engine, s);
          secretChanged = true;
        }
      }
      if (isNew) await api.post('/api/v1/datasources', body);
      else await api.put('/api/v1/datasources', body);
      reload();
    },
  });
}

/** 加密保存的连接信息：Adapter 读 engine、jdbcUrl、endpoint、username、password。 */
function secretBody(engine, s) {
  const out = { engine };
  if (s.jdbcUrl) out.jdbcUrl = s.jdbcUrl;
  if (s.endpoint) out.endpoint = s.endpoint;
  out.username = s.username;
  out.password = s.password;
  return out;
}

