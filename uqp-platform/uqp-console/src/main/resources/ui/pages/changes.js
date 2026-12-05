// 变更记录：谁在什么时候改了什么（改前、改后的值用页面上同样的名字和写法），可按类型筛选；
// 能改这个对象的人可以把它恢复到某次改动前的值。平台管理员看全部；租户管理员看自己租户的记录。

import { api, pageHeader, confirmAction, formDialog, toast, reportError, effect, replaceParams, state, tenantQuery, tenantName, showTenantColumn } from '../app.js';
import { h, sub, status, query, btn, enc, rowActions } from '../lib/dom.js';
import { dataTable, loadingBlock, errorBlock, emptyContent, toolbar, tabs } from '../components/table.js';
import { Form, selectInput, textArea } from '../components/form.js';
import {
  fmtDateTime, fmtFull, fmtSec, fmtMs, fmtBytes, fmtNum, fmtLimitSec, fmtConcLimit, fmtQuota, fmtOperator, label, isTenantConcurrency, overrideAudience,
  WORKLOAD_LABEL, ENGINE_LABEL, ENTRY_LABEL, LEVEL_LABEL, STATUS_LABEL, STRATEGY_LABEL, OWNER_TYPE_LABEL, METER_LABEL,
} from '../lib/format.js';

const LIMIT = 200;

// 服务端记录的对象类型（targetType）和动作（action），顺序就是筛选框里的顺序。
const TARGET_LABEL = {
  tenant: '租户',
  'tenant-member': '租户归属',
  'resource-group': '资源组',
  rule: '分组规则',
  'quota-override': '临时提额',
  'spark-pool': 'Spark 池',
  'guard-rule': '护库规则',
  'adapter-cap': '每台 Adapter 的并发上限',
  'adapter-group': 'Adapter 组',
  usage: '用量',
  slot: '占位',
  'service-account': '服务账号',
  token: 'token',
  'serving-grant': '网站数据源',
  'person-revocation': '按人吊销',
  'allowed-network': '入口允许网段',
  datasource: '数据源',
  'trino-backend': 'Trino 集群',
  'trino-backstop': 'Trino 集群兜底',
  'trino-routing-policy': 'Trino 路由策略',
  'approval-request': '审批申请',
  'query-ceiling': '单查询上限',
};
const ACTION_LABEL = {
  CREATE: '新建',
  UPDATE: '修改',
  DELETE: '删除',
  ISSUE: '签发',
  REVOKE: '吊销',
  USAGE_RESET: '清零',
  SLOT_RELEASE: '释放',
  ACTIVATE: '启用',
  DEACTIVATE: '停用',
  SET_SECRET: '设置凭据',
  RESTORE: '恢复',
  APPLY: '写入集群',
  SUBMIT: '提交申请',
  APPROVE: '审批通过',
  REJECT: '审批驳回',
  CANCEL: '撤回申请',
};

const APPROVAL_KIND_LABEL = {
  TENANT_QUOTA: '租户配额调整',
  TENANT_EXTRA_CONCURRENCY: '临时额外并发',
  RESOURCE_ISOLATION: '隔离等级升级',
  RESOURCE_SCALE: '资源池扩容',
};

const APPROVAL_STATUS_META = {
  PENDING: ['warn', '待审批'],
  APPROVED: ['ok', '已批准'],
  REJECTED: ['error', '已驳回'],
  CANCELED: ['off', '已撤回'],
};

const targetLabel = (t) => TARGET_LABEL[t] || t || '—';
const actionLabel = (a) => ACTION_LABEL[a] || a || '—';

/* ---------------- 字段名和值：和各页面用一样的说法 ---------------- */

const FIELD_LABEL = {
  id: '编号', name: '名称', tenant: '租户', isDefault: '默认资源组',
  maxConcurrency: '全组并发', maxConcurrencyPerAccount: '每账号并发', extraConcurrency: '增加的并发数',
  cpu1dSec: '今天 Trino CPU', cpu7dSec: '近 7 天 Trino CPU', accountCpu1dSec: '每账号今天 Trino CPU', accountCpu7dSec: '每账号近 7 天 Trino CPU',
  spark1dSec: '今天 Spark', spark7dSec: '近 7 天 Spark', accountSpark1dSec: '每账号今天 Spark', accountSpark7dSec: '每账号近 7 天 Spark',
  trinoMaxRunTimeSec: 'Trino 最长运行', trinoMaxCpuTimeSec: 'Trino 最多用 CPU', trinoMaxScanBytes: 'Trino 最多扫描',
  trinoMaxMemoryBytes: 'Trino 最多用内存', sparkMaxRunTimeSec: 'Spark 最长运行',
  trinoGroup: 'Trino 转发组', sparkPool: 'Spark 池',
  priority: '优先级', resourceGroup: '资源组', rg: '资源组', accounts: '账号', dataRoles: '数据角色', depts: '部门',
  workloads: '负载类型', dataSources: '数据源', timeWindows: '时间段',
  account: '账号', expiresAt: '到期', reason: '原因', createdAt: '创建时间', updatedAt: '修改时间', active: '状态', ttlSeconds: '持续多久',
  trinoQuota: 'Trino 配额', sparkQuota: 'Spark 配额', trinoGroups: 'Trino 转发组', sparkPools: 'Spark 池', admins: '管理员',
  vipTier: 'VIP 等级', isolation: '隔离策略', ownerTenant: '独占归属租户', authorizedTenants: '授权租户',
  mode: '路由模式', canaryPercent: '灰度比例', timeoutMs: '超时（ms）',
  requester: '申请人', reviewer: '审批人', reviewNote: '审批意见', payload: '申请参数',
  defaultGroup: '默认资源组', members: '归属', builtIn: '平台自带',
  kind: '类型', value: '部门或账号',
  dataSource: '数据源', workload: '负载类型', maxRunTimeSec: '最长运行', maxRows: '最多返回行数', maxBytes: '最多返回数据量',
  maxConcurrencyPerInstance: '每台 Adapter 并发', adapterGroup: 'Adapter 组', adapterGroups: 'Adapter 组', strategy: '分配方式',
  meter: '用量', scope: '时间段', clearedMs: '清掉', queryId: '查询 ID', released: '已释放',
  ownerType: '责任主体类型', ownerId: '责任主体', deptId: '所属部门', deptPath: '部门路径', status: '状态',
  jti: 'token 编号', level: '级别', note: '备注', issuedAt: '签发时间', revokedAt: '吊销时间',
  cid: 'cid', revokedBefore: '吊销时间点', entry: '入口', cidr: '网段',
  engine: '引擎', catalogs: 'catalog', adapterGroupAnalytic: '分析用的 Adapter 组', adapterGroupServing: '网站用的 Adapter 组',
  trinoClusterServing: '网站用的 Trino 集群', secrets: '凭据', analyticSecret: '分析用凭据', servingSecret: '网站用凭据',
  proxyTo: 'Trino 地址', externalUrl: '对外地址', routingGroup: '转发组', memoryMb: '可用内存',
  cluster: 'Trino 集群', environment: '集群标识', parts: '数值', written: '写入',
  usage: '用途', fields: '填了哪些', secretVersion: '版本', result: '结果', request: '请求', resetLogId: '清零记录号',
};

/** 凭据里各项的名字（设置凭据的记录只记填了哪些项，不记值）。 */
const SECRET_FIELD_LABEL = { engine: '引擎', username: '用户名', password: '密码', jdbcUrl: 'JDBC 地址', endpoint: '服务地址' };
const USAGE_LABEL = { analytic: '分析用', serving: '网站用' };

const USAGE_LIMIT_KEYS = new Set(['cpu1dSec', 'cpu7dSec', 'accountCpu1dSec', 'accountCpu7dSec', 'spark1dSec', 'spark7dSec', 'accountSpark1dSec', 'accountSpark7dSec']);
const RUN_KEYS = new Set(['trinoMaxRunTimeSec', 'sparkMaxRunTimeSec', 'trinoMaxCpuTimeSec', 'maxRunTimeSec', 'ttlSeconds']);
const TIME_KEYS = new Set(['expiresAt', 'createdAt', 'updatedAt', 'revokedBefore', 'issuedAt', 'revokedAt']);
const MEMBER_LABEL = { DEPT: '部门', PERSON: '人' };
const SCOPE_LABEL = { '1d': '今天', '7d': '近 7 天' };

const PART_LABEL = { global: '整个集群', analytic: '分析', serving: '网站', other: '其他' };
const ENTRY_PREFIX = { analytic: '分析入口', serving: '网站入口' };

const isObj = (x) => x !== null && typeof x === 'object' && !Array.isArray(x);

/** 兜底的各层数值：“整个集群 并发 16 · 排队 100 · 内存 560 MB；分析 …” */
function partsText(v) {
  return Object.entries(v).map(([part, n]) => {
    if (!isObj(n)) return `${PART_LABEL[part] || part} ${String(n)}`;
    const bits = [];
    if (n.maxConcurrency !== undefined) bits.push(`并发 ${fmtNum(n.maxConcurrency)}`);
    if (n.maxQueued !== undefined) bits.push(`排队 ${fmtNum(n.maxQueued)}`);
    if (n.memoryMb !== undefined) bits.push(`内存 ${fmtNum(n.memoryMb)} MB`);
    if (n.weight !== undefined) bits.push(`权重 ${fmtNum(n.weight)}`);
    return `${PART_LABEL[part] || part} ${bits.join(' · ')}`;
  }).join('；');
}
const same = (a, b) => JSON.stringify(a ?? null) === JSON.stringify(b ?? null);
/** 字段名。type 是对象类型：token 的时长叫“有效期”。 */
const fieldName = (k, type) => (type === 'token' && k === 'ttlSeconds' ? '有效期' : FIELD_LABEL[k] || k);
const wl = (w) => (w === '*' ? '其余' : label(WORKLOAD_LABEL, w));

/** 清零和释放占位的结果；旧的 I/O 错误也可能发生在网关收到请求之后。 */
function resultText(r) {
  if (!isObj(r)) return r === null || r === undefined || r === '' ? '—' : String(r);
  if (r.state === 'UNCONFIRMED' || ((r.status === null || r.status === undefined) && r.error)) return '结果未确认';
  const body = isObj(r.body) ? r.body : r;
  if (body.clearedMs !== null && body.clearedMs !== undefined) return `清掉 ${fmtMs(body.clearedMs)}`;
  if (body.released === true) return '已释放';
  if (body.released === false) return '没有占位（可能已经释放了）';
  if (body.code || Number(r.status || 0) >= 400) return `没有成功${body.code ? `（${body.code}）` : ''}`;
  return '完成';
}

/** 按字段把值写成页面上的样子。type 是对象类型（同名字段在不同对象里意思略有不同）。 */
function showValue(k, v, type) {
  if (k === 'result') return resultText(v);
  if (k === 'usage' && typeof v === 'string') return USAGE_LABEL[v] || v;
  if (k === 'fields' && Array.isArray(v)) return v.filter((x) => x !== 'usage').map((x) => SECRET_FIELD_LABEL[x] || x).join('、') || '—';
  if (k === 'secretVersion' && v !== null && v !== undefined) return `第 ${v} 版`;
  if (USAGE_LIMIT_KEYS.has(k)) return fmtLimitSec(v);
  if (k === 'maxConcurrency' || k === 'maxConcurrencyPerAccount') return fmtConcLimit(v);
  if (k === 'trinoQuota' || k === 'sparkQuota') return fmtQuota(v);
  if (v === null || v === undefined || v === '') return RUN_KEYS.has(k) || /Bytes$/.test(k) ? '不限' : '空';
  if (RUN_KEYS.has(k)) return fmtSec(v);
  if (/Bytes$/.test(k) || k === 'maxBytes') return fmtBytes(v);
  if (TIME_KEYS.has(k)) return fmtDateTime(v);
  if (k === 'clearedMs') return fmtMs(v);
  if (k === 'maxRows') return `${fmtNum(v)} 行`;
  if (k === 'maxConcurrencyPerInstance' || k === 'extraConcurrency') return `${fmtNum(v)} 个`;
  if (k === 'memoryMb') return `${fmtNum(v)} MB`;
  if (k === 'active') return type === 'quota-override' ? (v ? '生效中' : '已结束') : (v ? '启用' : '停用');
  if (k === 'tenant') return tenantName(v);
  if (k === 'workload') return wl(v);
  if (k === 'workloads') return Array.isArray(v) && v.length ? v.map(wl).join('、') : '不限';
  if (k === 'status') return label(STATUS_LABEL, v);
  if (k === 'level') return label(LEVEL_LABEL, v);
  if (k === 'entry') return label(ENTRY_LABEL, v);
  if (k === 'engine') return label(ENGINE_LABEL, v);
  if (k === 'strategy') return label(STRATEGY_LABEL, v);
  if (k === 'ownerType') return label(OWNER_TYPE_LABEL, v);
  if (k === 'meter') return label(METER_LABEL, String(v).toLowerCase());
  if (k === 'scope') return SCOPE_LABEL[v] || String(v);
  if (k === 'kind') return MEMBER_LABEL[v] || String(v);
  if (k === 'dataSource' && v === '*') return '其余';
  if (k === 'catalogs' && Array.isArray(v)) return v.length ? v.map((c) => (isObj(c) ? c.name : String(c))).join('、') : '空';
  if (/Secret$/.test(k) || k === 'secrets') return '已更换（不显示）';
  if (k === 'parts' && isObj(v)) return partsText(v);
  if (typeof v === 'boolean') return v ? '是' : '否';
  if (Array.isArray(v)) return v.length ? v.map((x) => (isObj(x) ? JSON.stringify(x) : String(x))).join('、') : '空';
  if (isObj(v)) return JSON.stringify(v);
  return String(v);
}

/** 一组键值对，放进可展开的块里。 */
function detailBlock(summary, rows) {
  return h('details', { class: 'detail' },
    h('summary', null, summary),
    h('dl', { class: 'kv kv-compact' }, rows.flatMap(([k, v]) => [h('dt', null, k), h('dd', null, v)])));
}

/**
 * 记录的内容。修改（{before, after}）只列出变了的字段，写成“原值 改为 新值”；
 * 新建列出新内容，删除列出删除前的内容；其余字段（例如设置了哪些凭据）跟在后面。
 */
function detailView(detail, type) {
  if (detail === null || detail === undefined || detail === '') return '—';
  let obj = detail;
  if (typeof detail === 'string') {
    try { obj = JSON.parse(detail); } catch { return detail; }
  }
  if (!isObj(obj)) return showValue('', obj, type);
  // 清零、释放占位记的是请求和网关的回答：把请求里的各项摊开，和别的记录一样逐项写。
  let request = obj.request;
  if (typeof request === 'string') {
    try { request = JSON.parse(request); } catch { /* 原样显示 */ }
  }
  if (isObj(request)) {
    const rest = Object.fromEntries(Object.entries(obj).filter(([k]) => k !== 'request'));
    obj = { ...request, ...rest };
  }
  const others = Object.entries(obj).filter(([k]) => k !== 'before' && k !== 'after').map(([k, v]) => [fieldName(k, type), showValue(k, v, type)]);
  const before = isObj(obj.before) ? obj.before : null;
  const after = isObj(obj.after) ? obj.after : null;
  if (!before && !after) return others.length ? detailBlock(`查看内容（${others.length} 项）`, others) : '—';
  if (before && after) {
    const keys = [...new Set([...Object.keys(before), ...Object.keys(after)])];
    const changed = keys.filter((k) => !same(before[k], after[k]))
      .map((k) => [fieldName(k, type), `${showValue(k, before[k], type)} 改为 ${showValue(k, after[k], type)}`]);
    if (!changed.length && !others.length) return h('span', { class: 'muted' }, '内容没变');
    return detailBlock(changed.length ? `改了 ${changed.length} 项` : '查看内容', [...changed, ...others]);
  }
  const record = after || before;
  const shown = Object.entries(record)
    .filter(([, v]) => v !== null && v !== undefined && !(Array.isArray(v) && !v.length))
    .map(([k, v]) => [fieldName(k, type), showValue(k, v, type)]);
  if (type === 'quota-override' && isTenantConcurrency(record) && !record.account) {
    shown.unshift(['适用账号', overrideAudience(record)]);
  }
  return detailBlock(after ? '新建的内容' : '删除前的内容', [...shown, ...others]);
}

/**
 * 对象的名字：比编号好认的那个（资源组名、优先级、账号……），没有就用编号。
 * 由两部分组成的编号（资源组/账号、Adapter 组/数据源……）写成“前者 · 后者”，和页面上一样。
 */
function changeObject(e) {
  let d = e.detail;
  if (typeof d === 'string') {
    try { d = JSON.parse(d); } catch { return null; }
  }
  return isObj(d) ? (d.after || d.before || d) : null;
}

function objectName(e) {
  const x = changeObject(e);
  const id = e.targetId ? String(e.targetId) : '';
  const cut = id.indexOf('/');
  const head = cut < 0 ? id : id.slice(0, cut);
  const tail = cut < 0 ? '' : id.slice(cut + 1);
  const ds = (cid) => (cid === '*' ? '其余数据源' : `数据源 ${cid}`);
  switch (e.targetType) {
    case 'quota-override':
      if (isTenantConcurrency(x)) return `${tenantName(x.tenant || e.tenant)} · ${label(ENGINE_LABEL, x.engine)} · ${overrideAudience(x)}`;
      if (isObj(x) && x.resourceGroup) return `${x.resourceGroup}${x.account ? ` · 账号 ${x.account}` : ' · 全组'}`;
      return id;
    case 'rule':
      if (isObj(x) && x.resourceGroup) return `优先级 ${x.priority ?? '—'}，进 ${x.resourceGroup}`;
      return id;
    case 'token': {
      const short = id ? `${id.slice(0, 8)}…` : '';
      const name = isObj(x) && x.note ? `${x.note}（${short}）` : short;
      return isObj(x) && x.account ? `${name} · ${x.account}` : name;
    }
    case 'usage':
      return tail ? `${head} · 账号 ${tail}` : (head ? `${head} · 全组` : '');
    case 'adapter-cap':
      return tail ? `${head} · ${ds(tail)}` : id;
    case 'serving-grant':
      return tail ? `${head} · ${ds(tail)}` : id;
    case 'guard-rule':
      return tail ? `${ds(head)} · ${wl(tail)}` : id;
    case 'datasource':
      if (!id) return '';
      return isObj(x) && x.name ? `${x.name}（cid ${id}）` : `cid ${id}`;
    case 'tenant-member':
      return id.replace(/^DEPT\//, '部门 ').replace(/^PERSON\//, '人 ');
    case 'allowed-network':
      return id.replace(/^(analytic|serving)\//, (_, entry) => `${ENTRY_PREFIX[entry]} `);
    default:
      return id;
  }
}

export async function render(root, ctx) {
  const page = pageHeader(root, { title: '审批与变更记录', desc: '处理租户配额/资源申请，追踪并回退控制台配置变更。', tip: 'changeLog' });
  const initialTab = ctx && ctx.params && ctx.params.get('tab') === 'approvals' ? 'approvals' : 'changes';

  const changesPanel = h('div', { class: 'tab-panel', role: 'tabpanel', hidden: initialTab !== 'changes' });
  const approvalsPanel = h('div', { class: 'tab-panel', role: 'tabpanel', hidden: initialTab !== 'approvals' });
  const tabBar = tabs([
    { id: 'changes', label: '变更记录' },
    { id: 'approvals', label: '待审批申请' },
  ], {
    selected: initialTab,
    label: '审批与变更分类',
    onSelect: (id, user) => {
      changesPanel.hidden = id !== 'changes';
      approvalsPanel.hidden = id !== 'approvals';
      if (user) replaceParams({ tab: id === 'approvals' ? 'approvals' : null });
    },
  });
  changesPanel.setAttribute('aria-labelledby', tabBar.tabId('changes'));
  approvalsPanel.setAttribute('aria-labelledby', tabBar.tabId('approvals'));

  const types = Object.keys(TARGET_LABEL);
  let current = '';
  const options = () => [{ value: '', label: '全部类型' }, ...types.map((t) => ({ value: t, label: targetLabel(t) }))];
  const filter = selectInput({ options: options(), value: '' });
  filter.input.setAttribute('aria-label', '按类型筛选');
  filter.input.addEventListener('change', () => {
    current = filter.input.value;
    loadChanges();
  });
  const listEl = h('div', null, loadingBlock());
  changesPanel.append(toolbar([filter.el]), listEl);

  let statusFilter = state.platformAdmin ? 'PENDING' : '';
  const statusSel = selectInput({
    options: [
      { value: '', label: '全部状态' },
      { value: 'PENDING', label: '待审批' },
      { value: 'APPROVED', label: '已批准' },
      { value: 'REJECTED', label: '已驳回' },
      { value: 'CANCELED', label: '已撤回' },
    ],
    value: statusFilter,
  });
  statusSel.input.setAttribute('aria-label', '按审批状态筛选');
  statusSel.input.addEventListener('change', () => {
    statusFilter = statusSel.input.value;
    loadApprovals();
  });
  const approvalsList = h('div', null, loadingBlock());
  approvalsPanel.append(toolbar([statusSel.el], [btn('刷新', () => loadApprovals())]), approvalsList);

  page.body.append(tabBar.el, changesPanel, approvalsPanel);
  tabBar.select(initialTab);

  async function loadChanges() {
    try {
      const d = await api.get(`/api/v1/changes${query({ ...tenantQuery(), limit: LIMIT, targetType: current })}`);
      const entries = d.entries || [];
      const unknown = [...new Set(entries.map((e) => e.targetType))].filter((t) => t && !types.includes(t));
      if (unknown.length) {
        types.push(...unknown);
        filter.setOptions(options());
      }
      listEl.replaceChildren(tableView(entries, current, loadChanges));
    } catch (e) {
      if (!e.handled) listEl.replaceChildren(errorBlock(e, loadChanges, '变更记录'));
    }
  }

  async function loadApprovals() {
    try {
      const d = await api.get(`/api/v1/approvals${query({ ...tenantQuery(), status: statusFilter })}`);
      approvalsList.replaceChildren(approvalsTable(d.approvals || [], () => { loadApprovals(); loadChanges(); }));
    } catch (e) {
      if (e.handled) return;
      approvalsList.replaceChildren(e.status === 404
        ? emptyContent('暂无审批数据。')
        : errorBlock(e, loadApprovals, '审批申请'));
    }
  }

  await Promise.all([loadChanges(), loadApprovals()]);
}

function summarizeApprovalPayload(kind, payload) {
  const p = isObj(payload) ? payload : {};
  switch (kind) {
    case 'TENANT_QUOTA': {
      const bits = [];
      if (p.trinoQuota !== undefined) bits.push(`Trino 配额 → ${p.trinoQuota}`);
      if (p.sparkQuota !== undefined) bits.push(`Spark 配额 → ${p.sparkQuota}`);
      if (p.defaultMaxConcurrency !== undefined) bits.push(`默认组并发 → ${p.defaultMaxConcurrency}`);
      if (p.vipTier) bits.push(`VIP → ${p.vipTier}`);
      return bits.join(' · ') || JSON.stringify(p);
    }
    case 'TENANT_EXTRA_CONCURRENCY':
      return `${String(p.engine || '').toUpperCase()} +${p.extraConcurrency ?? 0} 并发（${p.account ? `账号 ${p.account}` : '全租户共享'}，${fmtSec(p.ttlSeconds || 3600)}）`;
    case 'RESOURCE_ISOLATION':
      return `${p.dimension || '—'} → ${p.targetMode || '—'}${p.targetPool ? `（${p.targetPool}）` : ''}`;
    case 'RESOURCE_SCALE':
      return `${p.engine || '—'} / ${p.targetName || '—'}：${p.desiredSpec || '—'}${p.maxConcurrency !== undefined ? `（并发上限 ${p.maxConcurrency}）` : ''}`;
    default:
      return JSON.stringify(p);
  }
}

export function approvalsTable(items, reload) {
  return dataTable({
    caption: '审批申请',
    rows: items,
    empty: emptyContent('当前没有符合条件的审批申请。'),
    columns: [
      { label: '单号', render: (a) => h('span', { class: 'mono' }, `#${a.id}`) },
      { label: '租户', render: (a) => [h('span', { class: 'strong' }, tenantName(a.tenant)), sub(a.tenant)] },
      { label: '申请类型', render: (a) => APPROVAL_KIND_LABEL[a.kind] || a.kind },
      { label: '申请内容', render: (a) => [summarizeApprovalPayload(a.kind, a.payload), a.reason ? sub(`原因：${a.reason}`) : null] },
      { label: '申请人 / 时间', priority: 2, render: (a) => [fmtOperator(a.requester), sub(fmtDateTime(a.createdAt))] },
      {
        label: '状态',
        render: (a) => {
          const [kind, text] = APPROVAL_STATUS_META[a.status] || ['off', a.status];
          return [status(kind, text), a.reviewNote ? sub(`${a.reviewer ? `${a.reviewer}：` : ''}${a.reviewNote}`) : null];
        },
      },
    ],
    actions: (a) => {
      if (a.status !== 'PENDING') return null;
      if (state.platformAdmin) {
        return rowActions(
          btn('批准执行', () => openReviewDialog(a, 'approve', reload), { kind: 'text' }),
          btn('驳回', () => openReviewDialog(a, 'reject', reload), { kind: 'text-danger' }));
      }
      return btn('撤回', () => cancelApproval(a, reload), { kind: 'text-danger' });
    },
  });
}

function openReviewDialog(a, mode, reload) {
  const isApprove = mode === 'approve';
  const form = new Form();
  form.add('note', textArea({ rows: 2, maxLength: 255, placeholder: isApprove ? '可选审批备注（留空自动写入执行说明）' : '请填写驳回原因' }), {
    label: isApprove ? '审批意见' : '驳回原因',
    required: !isApprove,
  });
  formDialog({
    title: isApprove ? `批准申请 #${a.id}？` : `驳回申请 #${a.id}？`,
    subtitle: `${tenantName(a.tenant)} · ${APPROVAL_KIND_LABEL[a.kind] || a.kind} · ${summarizeApprovalPayload(a.kind, a.payload)}`,
    form,
    submitText: isApprove ? '批准并执行' : '驳回',
    danger: !isApprove,
    doneText: (r) => (isApprove ? (r.executionNote || '已批准并执行') : '已驳回'),
    onSubmit: async (v) => {
      const r = isApprove
        ? await api.post(`/api/v1/approvals/${enc(a.id)}/approve`, { note: v.note || '' })
        : await api.post(`/api/v1/approvals/${enc(a.id)}/reject`, { note: v.note || '' });
      reload();
      return r;
    },
  });
}

async function cancelApproval(a, reload) {
  const ok = await confirmAction({
    title: `撤回申请 #${a.id}？`,
    message: `${APPROVAL_KIND_LABEL[a.kind] || a.kind}：撤回后平台管理员将不再处理。`,
    confirmText: '撤回',
  });
  if (!ok) return;
  try {
    await api.post(`/api/v1/approvals/${enc(a.id)}/cancel`);
    toast('已撤回申请');
    reload();
  } catch (e) {
    reportError(e);
  }
}

const PAGE = 50;

/** 一次列 50 条，底下可以再显示 50 条（接口一次给最近 200 条）。 */
function tableView(entries, type, reload) {
  const wrap = h('div');
  let shown = Math.min(PAGE, entries.length);
  const draw = () => {
    const more = entries.length - shown;
    const foot = entries.length > PAGE || entries.length >= LIMIT
      ? h('span', null,
        `显示 ${shown} / ${entries.length} 条${entries.length >= LIMIT ? `（只列最近 ${LIMIT} 条）` : ''}`,
        more > 0 ? [' ', btn(`再显示 ${Math.min(PAGE, more)} 条`, () => { shown = Math.min(entries.length, shown + PAGE); draw(); }, { kind: 'text' })] : null)
      : null;
    wrap.replaceChildren(table(entries.slice(0, shown), type, reload, foot));
  };
  draw();
  return wrap;
}

function table(entries, type, reload, footer) {
  return dataTable({
    caption: '变更记录',
    rows: entries,
    empty: emptyContent(type ? `“${targetLabel(type)}”还没有变更记录。` : '还没有变更记录。'),
    footer,
    columns: [
      { label: '时间', render: (e) => h('span', { class: 'nowrap', title: fmtFull(e.createdAt) }, fmtDateTime(e.createdAt)) },
      { label: '操作人', render: (e) => fmtOperator(e.operator) },
      { label: '动作', render: (e) => h('span', { class: 'nowrap' }, actionLabel(e.action)) },
      {
        label: '对象',
        render: (e) => [
          h('div', null, h('span', { class: 'strong' }, targetLabel(e.targetType)), objectName(e) ? ` ${objectName(e)}` : ''),
          e.tenant && showTenantColumn() ? sub(tenantName(e.tenant)) : null,
        ],
      },
      // 窄一些的窗口先藏“内容”，保证“恢复到改前”不被挤出表格；卡片模式下又会显示。
      { label: '内容', priority: 3, render: (e) => detailView(e.detail, e.targetType) },
    ],
    actions: (e) => (e.restorable && (state.platformAdmin || e.targetType !== 'quota-override' || !isTenantConcurrency(changeObject(e)))
      ? btn('恢复到改前', () => restore(e, reload), { kind: 'text', ariaLabel: `把${targetLabel(e.targetType)} ${objectName(e)} 恢复到这次改动前` })
      : null),
  });
}

async function restore(e, reload) {
  const d = isObj(e.detail) ? e.detail : {};
  const before = d.before;
  const what = [targetLabel(e.targetType), objectName(e)].filter(Boolean).join(' ');
  const ok = await confirmAction({
    title: `把${what} 恢复到这次改动前？`,
    message: before === null || before === undefined
      ? '这次改动是新建，恢复就是删除它。'
      : (e.action === 'DELETE' ? '这次改动是删除，恢复就是按删除前的内容重新建回来。' : '它会回到这次改动前的样子，之后的改动一并被覆盖。'),
    confirmText: '恢复',
    danger: false,
  });
  if (!ok) return;
  try {
    await api.post(`/api/v1/changes/${enc(e.id)}/restore`);
    toast(effect('已恢复'));
    reload();
  } catch (err) {
    reportError(err);
  }
}
