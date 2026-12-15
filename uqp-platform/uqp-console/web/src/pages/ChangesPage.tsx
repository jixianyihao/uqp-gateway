// 变更记录：谁在什么时候改了什么（改前、改后的值用页面上同样的名字和写法），可按类型筛选；
// 能改这个对象的人可以把它恢复到某次改动前的值。平台管理员看全部；租户管理员看自己租户的记录。

import React, { useCallback, useEffect, useId, useMemo, useState } from 'react';
import { api, ApiError, refreshPendingBadge, reportError } from '../api/client';
import { DataTable, type Column } from '../components/DataTable';
import { Field, FormSheet } from '../components/FormFields';
import {
  Btn,
  Card,
  DiffTable,
  EmptyContent,
  ErrorBlock,
  LoadingBlock,
  PageLayout,
  RowActions,
  Status,
  Sub,
  Tabs,
  type StatusKind,
} from '../components/Primitives';
import {
  ACTION_LABEL,
  ENGINE_LABEL,
  ENTRY_LABEL,
  fmtBytes,
  fmtConcLimit,
  fmtDateTime,
  fmtFull,
  fmtLimitSec,
  fmtMs,
  fmtNum,
  fmtOperator,
  fmtQueryCancellation,
  fmtQuota,
  fmtSec,
  ISO_DIM_LABEL,
  ISOLATION_LABEL,
  isTenantConcurrency,
  KIND_LABEL,
  label,
  LEVEL_LABEL,
  METER_LABEL,
  overrideAudience,
  OWNER_TYPE_LABEL,
  ROUTING_MODE_LABEL,
  SCALE_ENGINE_LABEL,
  STATUS_LABEL,
  STRATEGY_LABEL,
  TARGET_LABEL,
  VIP_LABEL,
  WORKLOAD_LABEL,
} from '../lib/format';
import { SPARK_OVERRIDE_NOTE } from '../lib/help';
import { crumbsFor } from '../lib/nav';
import { enc, query } from '../lib/url';
import {
  confirmAction,
  effect,
  openModal,
  replaceParams,
  showTenantColumn,
  tenantName,
  tenantQuery,
  toast,
  useAppStore,
  type SheetContext,
} from '../store/appStore';

const LIMIT = 200;
const PAGE = 50;

const APPROVAL_KIND_LABEL: Record<string, string> = {
  TENANT_QUOTA: '租户配额调整',
  TENANT_EXTRA_CONCURRENCY: '临时额外并发',
  RESOURCE_ISOLATION: '隔离等级调整',
  RESOURCE_SCALE: '资源池扩容',
};

const APPROVAL_STATUS_META: Record<string, [StatusKind | 'info', string]> = {
  PENDING: ['warn', '待审批'],
  DELIVERY_PENDING: ['info', '已批准·待交付'],
  APPROVED: ['ok', '已生效'],
  REJECTED: ['error', '已驳回'],
  CANCELED: ['off', '已撤回'],
};

const targetLabel = (t?: string | null): string => (t && TARGET_LABEL[t]) || t || '—';
const actionLabel = (a?: string | null): string => (a && ACTION_LABEL[a]) || a || '—';

/* ---------------- 字段名和值：和各页面用一样的说法 ---------------- */

const FIELD_LABEL: Record<string, string> = {
  id: '编号',
  name: '名称',
  tenant: '租户',
  isDefault: '默认资源组',
  maxConcurrency: '全组并发',
  maxConcurrencyPerAccount: '每账号并发',
  trinoMaxConcurrency: 'Trino 全组并发',
  trinoMaxConcurrencyPerAccount: 'Trino 每账号并发',
  sparkMaxConcurrency: 'Spark 全组并发',
  sparkMaxConcurrencyPerAccount: 'Spark 每账号并发',
  dbMaxConcurrency: '历史数据库代理全组并发',
  dbMaxConcurrencyPerAccount: '历史数据库代理每账号并发',
  extraConcurrency: '增加的并发数',
  cpu1dSec: '今天 Trino CPU',
  cpu7dSec: '近 7 天 Trino CPU',
  accountCpu1dSec: '每账号今天 Trino CPU',
  accountCpu7dSec: '每账号近 7 天 Trino CPU',
  spark1dSec: '今天 Spark',
  spark7dSec: '近 7 天 Spark',
  accountSpark1dSec: '每账号今天 Spark',
  accountSpark7dSec: '每账号近 7 天 Spark',
  trinoMaxRunTimeSec: 'Trino 最长运行',
  trinoMaxCpuTimeSec: 'Trino 最多用 CPU',
  trinoMaxScanBytes: 'Trino 最多扫描',
  trinoMaxMemoryBytes: 'Trino 最多用内存',
  sparkMaxRunTimeSec: 'Spark 最长运行',
  trinoGroup: 'Trino 路由组',
  sparkPool: 'Spark Engine',
  priority: '优先级',
  resourceGroup: '资源组',
  rg: '资源组',
  accounts: '账号',
  dataRoles: '数据角色',
  depts: '部门',
  workloads: '负载类型',
  dataSources: '数据源',
  timeWindows: '时间段',
  account: '账号',
  expiresAt: '到期',
  reason: '原因',
  createdAt: '创建时间',
  updatedAt: '修改时间',
  active: '状态',
  ttlSeconds: '有效时长',
  trinoQuota: 'Trino 配额',
  sparkQuota: 'Spark 配额',
  trinoGroups: 'Trino 路由组',
  sparkPools: 'Spark Engine',
  admins: '管理员',
  vipTier: 'VIP 等级',
  isolation: '隔离策略',
  ownerTenant: '独占归属租户',
  authorizedTenants: '授权租户',
  mode: '路由模式',
  canaryPercent: '灰度比例',
  timeoutMs: '超时时间',
  requester: '申请人',
  reviewer: '审批人',
  reviewNote: '审批意见',
  payload: '申请参数',
  defaultGroup: '默认资源组',
  members: '归属',
  builtIn: '平台自带',
  kind: '类型',
  value: '部门或账号',
  dataSource: '数据源',
  workload: '负载类型',
  maxRunTimeSec: '最长运行',
  maxRows: '最多返回行数',
  maxBytes: '最多返回数据量',
  maxConcurrencyPerInstance: '单实例并发上限',
  adapterGroup: '历史代理组',
  adapterGroups: '历史代理组',
  strategy: '分配方式',
  meter: '计量项',
  scope: '统计周期',
  clearedMs: '清零时长',
  queryId: '查询 ID',
  released: '已释放',
  ownerType: '责任主体类型',
  ownerId: '责任主体',
  deptId: '所属部门',
  deptPath: '部门路径',
  status: '状态',
  jti: 'Token 编号',
  level: '级别',
  note: '备注',
  issuedAt: '签发时间',
  revokedAt: '吊销时间',
  cid: '数据源编号',
  revokedBefore: '吊销时间点',
  entry: '入口',
  cidr: '网段',
  engine: '引擎',
  catalogs: 'catalog',
  adapterGroupAnalytic: '历史分析入口代理',
  adapterGroupServing: '历史在线入口代理',
  trinoClusterServing: '在线入口 Trino Engine',
  secrets: '连接凭据',
  analyticSecret: '分析连接凭据',
  servingSecret: '在线服务连接凭据',
  deliveryRef: '交付单号 / 变更链接',
  deliveredBy: '交付确认人',
  deliveredAt: '交付时间',
  endpointUrl: '独占网关入口地址',
  gatewayName: 'K8s 工作负载名',
  proxyTo: '内部接入地址',
  externalUrl: '外部访问地址',
  routingGroup: 'Trino 路由组',
  memoryMb: '可用内存',
  cluster: 'Trino Engine',
  environment: '环境标识',
  dimension: '隔离维度',
  targetMode: '目标隔离模式',
  targetName: '目标名称',
  desiredSpec: '期望规格',
  defaultMaxConcurrency: '默认资源组并发上限',
  defaultMaxConcurrencyPerAccount: '默认资源组每账号并发上限',
  targetPool: '目标资源池',
  parts: '分层上限配置',
  written: '写入结果',
  usage: '入口用途',
  fields: '更新字段',
  secretVersion: '凭据版本',
  result: '结果',
  request: '请求',
  resetLogId: '操作记录号',
};

/** 连接凭据里各项的名字（设置凭据的记录只记更新字段，不记密文值）。 */
const SECRET_FIELD_LABEL: Record<string, string> = {
  engine: '引擎',
  username: '用户名',
  password: '密码',
  jdbcUrl: 'JDBC 地址',
  endpoint: '服务地址',
};
const USAGE_LABEL: Record<string, string> = { analytic: '分析入口', serving: '在线入口' };

const CONC_LIMIT_KEYS = new Set([
  'maxConcurrency',
  'maxConcurrencyPerAccount',
  'trinoMaxConcurrency',
  'trinoMaxConcurrencyPerAccount',
  'sparkMaxConcurrency',
  'sparkMaxConcurrencyPerAccount',
  'dbMaxConcurrency',
  'dbMaxConcurrencyPerAccount',
]);
const USAGE_LIMIT_KEYS = new Set([
  'cpu1dSec',
  'cpu7dSec',
  'accountCpu1dSec',
  'accountCpu7dSec',
  'spark1dSec',
  'spark7dSec',
  'accountSpark1dSec',
  'accountSpark7dSec',
]);
const RUN_KEYS = new Set([
  'trinoMaxRunTimeSec',
  'sparkMaxRunTimeSec',
  'trinoMaxCpuTimeSec',
  'maxRunTimeSec',
  'ttlSeconds',
]);
const TIME_KEYS = new Set([
  'expiresAt',
  'createdAt',
  'updatedAt',
  'revokedBefore',
  'issuedAt',
  'revokedAt',
  'deliveredAt',
]);
const MEMBER_LABEL: Record<string, string> = { DEPT: '部门', PERSON: '个人' };
const SCOPE_LABEL: Record<string, string> = { '1d': '今天', '7d': '近 7 天' };
const PART_LABEL: Record<string, string> = {
  global: '整个 Trino Engine',
  analytic: '分析',
  serving: '在线服务',
  other: '其他',
};
const ENTRY_PREFIX: Record<string, string> = { analytic: '分析入口', serving: '在线入口' };

const isObj = (x: unknown): x is Record<string, unknown> =>
  x !== null && typeof x === 'object' && !Array.isArray(x);

/** 保护上限各层配置：“整个 Trino Engine 并发 16 · 排队 100 · 内存 560 MB；分析 …” */
function partsText(v: Record<string, unknown>): string {
  return Object.entries(v)
    .map(([part, n]) => {
      if (!isObj(n)) return `${PART_LABEL[part] || part} ${String(n)}`;
      const bits: string[] = [];
      if (n.maxConcurrency !== undefined) bits.push(`并发 ${fmtNum(n.maxConcurrency)}`);
      if (n.maxQueued !== undefined) bits.push(`排队 ${fmtNum(n.maxQueued)}`);
      if (n.memoryMb !== undefined) bits.push(`内存 ${fmtNum(n.memoryMb)} MB`);
      if (n.weight !== undefined) bits.push(`权重 ${fmtNum(n.weight)}`);
      return `${PART_LABEL[part] || part} ${bits.join(' · ')}`;
    })
    .join('；');
}

const same = (a: unknown, b: unknown): boolean => JSON.stringify(a ?? null) === JSON.stringify(b ?? null);

/** 字段名。type 是对象类型：Token 的时长叫“有效期”，动态路由的 externalUrl 叫“动态路由地址”。 */
const fieldName = (k: string, type?: string | null): string => {
  if (type === 'token' && k === 'ttlSeconds') return '有效期';
  if (type === 'trino-routing-policy' && k === 'externalUrl') return '动态路由地址';
  return FIELD_LABEL[k] || k;
};

const wl = (w: unknown): string => (w === '*' ? '其余' : label(WORKLOAD_LABEL, w));

/** 用量清零、强制释放并发和终止查询的结果。 */
function resultText(r: unknown): string {
  if (!isObj(r)) return r === null || r === undefined || r === '' ? '—' : String(r);
  const body = isObj(r.body) ? r.body : r;
  const cancellation = fmtQueryCancellation(body);
  if (cancellation) return cancellation;
  if (r.state === 'UNCONFIRMED' || ((r.status === null || r.status === undefined) && r.error)) {
    return '结果未确认';
  }
  if (body.clearedMs !== null && body.clearedMs !== undefined) return `清零 ${fmtMs(body.clearedMs)}`;
  if (body.released === true) return '已释放';
  if (body.released === false) return '无并发记录（可能已释放）';
  if (body.code || Number(r.status || 0) >= 400) {
    return `执行失败${body.code ? `（${String(body.code)}）` : ''}`;
  }
  return '完成';
}

/** 按字段把值写成页面上的样子。type 是对象类型（同名字段在不同对象里意思略有不同）。 */
function showValue(k: string, v: unknown, type?: string | null): string {
  if (k === 'result') return resultText(v);
  if (k === 'usage' && typeof v === 'string') return USAGE_LABEL[v] || v;
  if (k === 'fields' && Array.isArray(v)) {
    return (
      v
        .filter((x) => x !== 'usage')
        .map((x) => SECRET_FIELD_LABEL[String(x)] || String(x))
        .join('、') || '—'
    );
  }
  if (k === 'secretVersion' && v !== null && v !== undefined) return `第 ${String(v)} 版`;
  if (USAGE_LIMIT_KEYS.has(k)) return fmtLimitSec(v);
  if (CONC_LIMIT_KEYS.has(k)) return fmtConcLimit(v);
  if (k === 'trinoQuota' || k === 'sparkQuota') return fmtQuota(v);
  if (v === null || v === undefined || v === '') {
    return RUN_KEYS.has(k) || /Bytes$/.test(k) ? '不限' : '空';
  }
  if (RUN_KEYS.has(k)) return fmtSec(v);
  if (/Bytes$/.test(k) || k === 'maxBytes') return fmtBytes(v);
  if (TIME_KEYS.has(k)) return fmtDateTime(v);
  if (k === 'clearedMs') return fmtMs(v);
  if (k === 'maxRows') return `${fmtNum(v)} 行`;
  if (k === 'maxConcurrencyPerInstance' || k === 'extraConcurrency') return `${fmtNum(v)} 个`;
  if (k === 'memoryMb') return `${fmtNum(v)} MB`;
  if (k === 'timeoutMs') return `${fmtNum(v)} ms`;
  if (k === 'canaryPercent') return `${fmtNum(v)}%`;
  if (k === 'active') return type === 'quota-override' ? (v ? '生效中' : '已结束') : v ? '启用' : '停用';
  if (k === 'tenant') return tenantName(String(v));
  if (k === 'workload') return wl(v);
  if (k === 'workloads') return Array.isArray(v) && v.length ? v.map(wl).join('、') : '不限';
  if (k === 'status') return label(STATUS_LABEL, v);
  if (k === 'level') return label(LEVEL_LABEL, v);
  if (k === 'entry') return label(ENTRY_LABEL, v);
  if (k === 'engine') {
    const upper = String(v).toUpperCase();
    if (SCALE_ENGINE_LABEL[upper]) return SCALE_ENGINE_LABEL[upper];
    return label(ENGINE_LABEL, v);
  }
  if (k === 'strategy') return label(STRATEGY_LABEL, v);
  if (k === 'ownerType') return label(OWNER_TYPE_LABEL, v);
  if (k === 'vipTier') return label(VIP_LABEL, v);
  if (k === 'dimension') return ISO_DIM_LABEL[String(v)] || String(v);
  if (k === 'targetMode') return label(ISOLATION_LABEL, v);
  if (k === 'mode' && type === 'trino-routing-policy') return label(ROUTING_MODE_LABEL, v);
  if (k === 'mode' && type === 'tenant-gateway') return label(ENTRY_LABEL, v);
  if (k === 'isolation' && isObj(v)) {
    return Object.entries(v)
      .map(([d, m]) => `${ISO_DIM_LABEL[d] || d}：${label(ISOLATION_LABEL, m)}`)
      .join('；');
  }
  if (k === 'meter') return label(METER_LABEL, String(v).toLowerCase());
  if (k === 'scope') return SCOPE_LABEL[String(v)] || String(v);
  if (k === 'kind') {
    const s = String(v);
    if (type === 'approval-request' || type === 'approval') return APPROVAL_KIND_LABEL[s] || s;
    if (type === 'adapter-group') return KIND_LABEL[s] || KIND_LABEL[s.toUpperCase()] || s;
    if (type === 'tenant-member') return MEMBER_LABEL[s] || MEMBER_LABEL[s.toUpperCase()] || s;
    return (
      APPROVAL_KIND_LABEL[s] ||
      KIND_LABEL[s] ||
      KIND_LABEL[s.toUpperCase()] ||
      MEMBER_LABEL[s] ||
      MEMBER_LABEL[s.toUpperCase()] ||
      s
    );
  }
  if (k === 'payload' && isObj(v)) {
    const pairs = Object.entries(v)
      .filter(([, pv]) => pv !== null && pv !== undefined && pv !== '')
      .map(([pk, pv]) => `${fieldName(pk, type)}：${showValue(pk, pv, type)}`);
    return pairs.length ? pairs.join('；') : '空';
  }
  if (k === 'dataSource' && v === '*') return '其余';
  if (k === 'catalogs' && Array.isArray(v)) {
    return v.length
      ? v.map((c) => (isObj(c) ? String(c.name ?? '') : String(c))).join('、')
      : '空';
  }
  if (/Secret$/.test(k) || k === 'secrets') return '已更换（不显示）';
  if (k === 'parts' && isObj(v)) return partsText(v);
  if (typeof v === 'boolean') return v ? '是' : '否';
  if (Array.isArray(v)) {
    return v.length ? v.map((x) => (isObj(x) ? JSON.stringify(x) : String(x))).join('、') : '空';
  }
  if (isObj(v)) return JSON.stringify(v);
  return String(v);
}

interface ChangeEntry {
  id: string | number;
  createdAt?: string | null;
  operator?: string | null;
  action?: string | null;
  targetType?: string | null;
  targetId?: string | null;
  tenant?: string | null;
  detail?: unknown;
  restorable?: boolean;
}

function DetailBlock({
  summary,
  rows,
}: {
  summary: string;
  rows: ReadonlyArray<[string, string]>;
}): React.ReactElement {
  return (
    <details className="detail">
      <summary>{summary}</summary>
      <dl className="kv kv-compact">
        {rows.map(([k, v], i) => (
          <React.Fragment key={i}>
            <dt>{k}</dt>
            <dd>{v}</dd>
          </React.Fragment>
        ))}
      </dl>
    </details>
  );
}

/**
 * 记录的内容。修改（{before, after}）只列出变了的字段，写成对比表（DiffTable）；
 * 新建列出新内容，删除列出删除前的内容；其余字段（例如设置了哪些凭据）跟在后面。
 */
function renderDetailView(detail: unknown, type?: string | null): React.ReactNode {
  if (detail === null || detail === undefined || detail === '') return '—';
  let obj: unknown = detail;
  if (typeof detail === 'string') {
    try {
      obj = JSON.parse(detail);
    } catch {
      return detail;
    }
  }
  if (!isObj(obj)) return showValue('', obj, type);

  let working: Record<string, unknown> = obj;
  let reqObj: unknown = working.request;
  if (typeof reqObj === 'string') {
    try {
      reqObj = JSON.parse(reqObj);
    } catch {
      // 原样显示
    }
  }
  if (isObj(reqObj)) {
    const rest = Object.fromEntries(Object.entries(working).filter(([k]) => k !== 'request'));
    working = { ...reqObj, ...rest };
  }

  const others: Array<[string, string]> = Object.entries(working)
    .filter(([k]) => k !== 'before' && k !== 'after')
    .map(([k, v]) => [fieldName(k, type), showValue(k, v, type)]);

  const before = isObj(working.before) ? working.before : null;
  const after = isObj(working.after) ? working.after : null;

  if (!before && !after) {
    return others.length ? <DetailBlock summary={`查看内容（${others.length} 项）`} rows={others} /> : '—';
  }

  if (before && after) {
    const keys = [...new Set([...Object.keys(before), ...Object.keys(after)])];
    const diffRows: Array<[string, string, string]> = keys
      .filter((k) => !same(before[k], after[k]))
      .map((k) => [fieldName(k, type), showValue(k, before[k], type), showValue(k, after[k], type)]);
    if (!diffRows.length && !others.length) return <span className="muted">内容没变</span>;
    return (
      <details className="detail change-diff">
        <summary>{diffRows.length ? `对比变更（${diffRows.length} 项）` : '查看内容'}</summary>
        {diffRows.length ? <DiffTable rows={diffRows} /> : null}
        {others.length ? (
          <dl className="kv kv-compact" style={{ marginTop: '8px' }}>
            {others.map(([k, v], i) => (
              <React.Fragment key={i}>
                <dt>{k}</dt>
                <dd>{v}</dd>
              </React.Fragment>
            ))}
          </dl>
        ) : null}
      </details>
    );
  }

  const record = (after || before)!;
  const shown: Array<[string, string]> = Object.entries(record)
    .filter(([, v]) => v !== null && v !== undefined && !(Array.isArray(v) && !v.length))
    .map(([k, v]) => [fieldName(k, type), showValue(k, v, type)]);
  if (type === 'quota-override' && isTenantConcurrency(record) && !record.account) {
    shown.unshift(['适用账号', overrideAudience(record)]);
  }
  return <DetailBlock summary={after ? '新建的内容' : '删除前的内容'} rows={[...shown, ...others]} />;
}

function parseDetailObject(detail: unknown): Record<string, unknown> | null {
  let d = detail;
  if (typeof d === 'string') {
    try {
      d = JSON.parse(d);
    } catch {
      return null;
    }
  }
  return isObj(d) ? d : null;
}

function changeObject(e: ChangeEntry): Record<string, unknown> | null {
  const d = parseDetailObject(e.detail);
  if (!d) return null;
  if (isObj(d.after)) return d.after;
  if (isObj(d.before)) return d.before;
  return d;
}

function objectName(e: ChangeEntry): string {
  const x = changeObject(e);
  const id = e.targetId ? String(e.targetId) : '';
  const cut = id.indexOf('/');
  const head = cut < 0 ? id : id.slice(0, cut);
  const tail = cut < 0 ? '' : id.slice(cut + 1);
  const ds = (cid: string) => (cid === '*' ? '其余数据源' : `数据源 ${cid}`);
  switch (e.targetType) {
    case 'quota-override':
      if (isTenantConcurrency(x)) {
        return `${tenantName(String(x?.tenant || e.tenant || ''))} · ${label(ENGINE_LABEL, x?.engine)} · ${overrideAudience(x || {})}`;
      }
      if (isObj(x) && x.resourceGroup) {
        return `${String(x.resourceGroup)}${x.account ? ` · 账号 ${String(x.account)}` : ' · 全组'}`;
      }
      return id;
    case 'rule':
      if (isObj(x) && x.resourceGroup) {
        return `优先级 ${x.priority ?? '—'}，进 ${String(x.resourceGroup)}`;
      }
      return id;
    case 'token': {
      const short = id ? `${id.slice(0, 8)}…` : '';
      const name = isObj(x) && x.note ? `${String(x.note)}（${short}）` : short;
      return isObj(x) && x.account ? `${name} · ${String(x.account)}` : name;
    }
    case 'usage':
      return tail ? `${head} · 账号 ${tail}` : head ? `${head} · 全组` : '';
    case 'adapter-cap':
      return tail ? `${head} · ${ds(tail)}` : id;
    case 'serving-grant':
      return tail ? `${head} · ${ds(tail)}` : id;
    case 'guard-rule': {
      const parts = id.split('/');
      if (parts.length === 3) {
        const scope = parts[0] === '*' ? '全局' : tenantName(parts[0]);
        return `${scope} · ${ds(parts[1])} · ${wl(parts[2])}`;
      }
      return tail ? `${ds(head)} · ${wl(tail)}` : id;
    }
    case 'tenant-query-ceiling':
      return tenantName(id);
    case 'datasource':
      if (!id) return '';
      return isObj(x) && x.name ? `${String(x.name)}（编号 ${id}）` : `编号 ${id}`;
    case 'tenant-member':
      return id.replace(/^DEPT\//, '部门 ').replace(/^PERSON\//, '个人 ');
    case 'tenant-gateway':
      return tail ? `${tenantName(head)} · ${ENTRY_PREFIX[tail] || tail}` : id;
    case 'allowed-network':
      return id.replace(/^(analytic|serving)\//, (_, entry: string) => `${ENTRY_PREFIX[entry]} `);
    default:
      return id;
  }
}

/* ---------------- 审批申请（可被 MyResourcesPage 复用） ---------------- */

interface ApprovalItem {
  id: string | number;
  tenant: string;
  kind: string;
  status: string;
  payload?: Record<string, unknown> | null;
  reason?: string | null;
  requester?: string | null;
  createdAt?: string | null;
  reviewer?: string | null;
  reviewNote?: string | null;
  deliveryRef?: string | null;
  deliveredBy?: string | null;
}

function isSparkOverride(a: ApprovalItem): boolean {
  return a.kind === 'TENANT_EXTRA_CONCURRENCY' && a.payload?.engine === 'spark';
}

function summarizeApprovalPayload(kind: string, payload: unknown): string {
  const p = isObj(payload) ? payload : {};
  switch (kind) {
    case 'TENANT_QUOTA': {
      const bits: string[] = [];
      if (p.trinoQuota !== undefined) bits.push(`Trino 配额 → ${fmtNum(p.trinoQuota)}`);
      if (p.sparkQuota !== undefined) bits.push(`Spark 配额 → ${fmtNum(p.sparkQuota)}`);
      if (p.defaultMaxConcurrency !== undefined) {
        bits.push(`默认资源组并发 → ${fmtNum(p.defaultMaxConcurrency)}`);
      }
      if (p.vipTier) bits.push(`保障等级 → ${label(VIP_LABEL, p.vipTier)}`);
      return bits.join(' · ') || '—';
    }
    case 'TENANT_EXTRA_CONCURRENCY':
      return `${label(ENGINE_LABEL, p.engine)} +${fmtNum(p.extraConcurrency ?? 0)} 并发（${p.account ? `账号 ${String(p.account)}` : '全租户共享'}，${fmtSec(p.ttlSeconds || 3600)}）`;
    case 'RESOURCE_ISOLATION':
      return `${ISO_DIM_LABEL[String(p.dimension || '')] || String(p.dimension || '') || '—'} → ${label(ISOLATION_LABEL, p.targetMode)}${p.targetPool ? `（${String(p.targetPool)}）` : ''}`;
    case 'RESOURCE_SCALE':
      return `${label(SCALE_ENGINE_LABEL, p.engine)} / ${String(p.targetName || '—')}：${String(p.desiredSpec || '—')}${p.maxConcurrency !== undefined ? `（并发上限 ${fmtNum(p.maxConcurrency)}）` : ''}`;
    default:
      return JSON.stringify(p);
  }
}

const DeliverApprovalModal: React.FC<{
  sheet: SheetContext;
  approval: ApprovalItem;
  reload: () => void;
}> = ({ sheet, approval, reload }) => {
  const refId = useId();
  const urlId = useId();
  const nameId = useId();
  const noteId = useId();

  const payload = (approval.payload || {}) as Record<string, unknown>;
  const isoDim = String(payload.dimension || '');
  const isDedicatedGateway =
    approval.kind === 'RESOURCE_ISOLATION' &&
    String(payload.targetMode || '').toUpperCase() === 'DEDICATED' &&
    (isoDim === 'gatewayAnalytic' || isoDim === 'gatewayServing');
  const gwModeLabel = isoDim === 'gatewayServing' ? '在线网关' : '查询网关';

  const [deliveryRef, setDeliveryRef] = useState('');
  const [endpointUrl, setEndpointUrl] = useState('');
  const [gatewayName, setGatewayName] = useState('');
  const [note, setNote] = useState('');
  const [errors, setErrors] = useState<Record<string, string | null>>({});

  return (
    <FormSheet
      sheet={sheet}
      kind="modal"
      submitText="确认已交付"
      doneText="已标记为交付完成"
      onValidate={() => {
        const next: Record<string, string | null> = {};
        if (!deliveryRef.trim()) next.deliveryRef = '请填写这一项。';
        if (isDedicatedGateway) {
          const url = endpointUrl.trim();
          if (!url) {
            next.endpointUrl = '请填写这一项。';
          } else if (!/^https?:\/\/\S+$/i.test(url)) {
            next.endpointUrl = '请填写以 https:// 或 http:// 开头的完整入口地址。';
          }
        }
        setErrors(next);
        return { fieldErrors: next };
      }}
      onApiFieldError={(field, msg) => {
        const allowed = isDedicatedGateway
          ? ['deliveryRef', 'note', 'endpointUrl', 'gatewayName']
          : ['deliveryRef', 'note'];
        if (!allowed.includes(field)) return false;
        setErrors((prev) => ({ ...prev, [field]: msg }));
        return true;
      }}
      onSubmit={async () => {
        const body: Record<string, unknown> = {
          deliveryRef: deliveryRef.trim(),
          note: note.trim(),
        };
        if (isDedicatedGateway) {
          body.endpointUrl = endpointUrl.trim();
          if (gatewayName.trim()) {
            body.gatewayName = gatewayName.trim();
          }
        }
        const r = await api.post(`/api/v1/approvals/${enc(String(approval.id))}/deliver`, body);
        void refreshPendingBadge();
        reload();
        return r;
      }}
    >
      <Field name="deliveryRef" label="交付单号 / 变更链接" htmlFor={refId} required error={errors.deliveryRef}>
        <input
          id={refId}
          type="text"
          className="input input-wide"
          placeholder="例如：CHG-20261201 或变更链接"
          maxLength={128}
          autoComplete="off"
          spellCheck={false}
          aria-required="true"
          aria-invalid={errors.deliveryRef ? 'true' : undefined}
          value={deliveryRef}
          onChange={(e) => {
            setDeliveryRef(e.target.value);
            if (errors.deliveryRef) setErrors((p) => ({ ...p, deliveryRef: null }));
          }}
        />
      </Field>
      {isDedicatedGateway ? (
        <>
          <Field
            name="endpointUrl"
            label={`独占${gwModeLabel}入口地址`}
            htmlFor={urlId}
            required
            hint="运维部署完成后填写实际访问地址；确认后共享网关将拒绝该租户并提示此地址"
            error={errors.endpointUrl}
          >
            <input
              id={urlId}
              type="url"
              className="input input-wide"
              placeholder="https://flagship-uqp.internal:8443"
              maxLength={256}
              autoComplete="off"
              spellCheck={false}
              aria-required="true"
              aria-invalid={errors.endpointUrl ? 'true' : undefined}
              value={endpointUrl}
              onChange={(e) => {
                setEndpointUrl(e.target.value);
                if (errors.endpointUrl) setErrors((p) => ({ ...p, endpointUrl: null }));
              }}
            />
          </Field>
          <Field
            name="gatewayName"
            label="K8s 工作负载名（可选）"
            htmlFor={nameId}
            hint="例如 uqp-gateway-flagship，对应 Helm dedicatedGateways 中的实例名"
            error={errors.gatewayName}
          >
            <input
              id={nameId}
              type="text"
              className="input input-wide"
              placeholder="uqp-gateway-flagship"
              maxLength={128}
              autoComplete="off"
              spellCheck={false}
              aria-invalid={errors.gatewayName ? 'true' : undefined}
              value={gatewayName}
              onChange={(e) => {
                setGatewayName(e.target.value);
                if (errors.gatewayName) setErrors((p) => ({ ...p, gatewayName: null }));
              }}
            />
          </Field>
        </>
      ) : null}
      <Field name="note" label="交付说明" htmlFor={noteId} error={errors.note}>
        <textarea
          id={noteId}
          className="input"
          rows={2}
          maxLength={255}
          placeholder="可选交付确认说明，例如：已完成独占资源交付并绑定"
          value={note}
          onChange={(e) => {
            setNote(e.target.value);
            if (errors.note) setErrors((p) => ({ ...p, note: null }));
          }}
        />
      </Field>
    </FormSheet>
  );
};

function openDeliverDialog(a: ApprovalItem, reload: () => void): void {
  openModal({
    title: `标记申请 #${a.id} 已交付？`,
    subtitle: `${tenantName(a.tenant)} · ${APPROVAL_KIND_LABEL[a.kind] || a.kind} · ${summarizeApprovalPayload(a.kind, a.payload)}`,
    render: (sheet) => <DeliverApprovalModal sheet={sheet} approval={a} reload={reload} />,
  });
}

const ReviewApprovalModal: React.FC<{
  sheet: SheetContext;
  approval: ApprovalItem;
  mode: 'approve' | 'reject';
  reload: () => void;
}> = ({ sheet, approval, mode, reload }) => {
  const noteId = useId();
  const isApprove = mode === 'approve';
  const targetMode = approval.payload?.targetMode;
  const needsDelivery =
    approval.kind === 'RESOURCE_SCALE' ||
    (approval.kind === 'RESOURCE_ISOLATION' &&
      (!targetMode || String(targetMode).toUpperCase() === 'DEDICATED'));
  const approveText = isSparkOverride(approval) ? '批准并登记' : needsDelivery ? '批准（转待交付）' : '批准并生效';

  const [note, setNote] = useState('');
  const [error, setError] = useState<string | null>(null);

  return (
    <FormSheet
      sheet={sheet}
      kind="modal"
      submitText={isApprove ? approveText : '驳回'}
      danger={!isApprove}
      doneText={(r) => {
        if (!isApprove) return '已驳回';
        if (isSparkOverride(approval)) return `已批准。${SPARK_OVERRIDE_NOTE}`;
        const execNote = isObj(r) && typeof r.executionNote === 'string' ? r.executionNote : '';
        return execNote || (needsDelivery ? '已批准，转为待交付' : '已批准并生效');
      }}
      onValidate={() => {
        if (!isApprove && !note.trim()) {
          setError('请填写这一项。');
          return false;
        }
        setError(null);
        return true;
      }}
      onApiFieldError={(field, msg) => {
        if (field === 'note') {
          setError(msg);
          return true;
        }
        return false;
      }}
      onSubmit={async () => {
        const r = isApprove
          ? await api.post(`/api/v1/approvals/${enc(String(approval.id))}/approve`, {
              note: note.trim(),
            })
          : await api.post(`/api/v1/approvals/${enc(String(approval.id))}/reject`, {
              note: note.trim(),
            });
        void refreshPendingBadge();
        reload();
        return r;
      }}
    >
      {isApprove && isSparkOverride(approval) ? <p className="field-hint">{SPARK_OVERRIDE_NOTE}</p> : null}
      <Field
        name="note"
        label={isApprove ? '审批意见' : '驳回原因'}
        htmlFor={noteId}
        required={!isApprove}
        error={error}
      >
        <textarea
          id={noteId}
          className="input"
          rows={2}
          maxLength={255}
          placeholder={isApprove ? '可选审批备注' : '请填写驳回原因'}
          aria-required={!isApprove ? 'true' : undefined}
          aria-invalid={error ? 'true' : undefined}
          value={note}
          onChange={(e) => {
            setNote(e.target.value);
            if (error) setError(null);
          }}
        />
      </Field>
    </FormSheet>
  );
};

function openReviewDialog(a: ApprovalItem, mode: 'approve' | 'reject', reload: () => void): void {
  const isApprove = mode === 'approve';
  openModal({
    title: isApprove ? `批准申请 #${a.id}？` : `驳回申请 #${a.id}？`,
    subtitle: `${tenantName(a.tenant)} · ${APPROVAL_KIND_LABEL[a.kind] || a.kind} · ${summarizeApprovalPayload(a.kind, a.payload)}`,
    render: (sheet) => <ReviewApprovalModal sheet={sheet} approval={a} mode={mode} reload={reload} />,
  });
}

async function cancelApproval(a: ApprovalItem, reload: () => void): Promise<void> {
  const ok = await confirmAction({
    title: `撤回申请 #${a.id}？`,
    message: `${APPROVAL_KIND_LABEL[a.kind] || a.kind}：撤回后平台管理员将不再处理。`,
    confirmText: '撤回',
  });
  if (!ok) return;
  try {
    await api.post(`/api/v1/approvals/${enc(String(a.id))}/cancel`);
    toast('已撤回申请');
    void refreshPendingBadge();
    reload();
  } catch (e) {
    reportError(e);
  }
}

function renderApprovalStatus(statusVal: string): React.ReactElement {
  const [kind, text] = APPROVAL_STATUS_META[statusVal] || (['off', statusVal] as const);
  if (kind === 'info') {
    return <span className="status status-info">{text}</span>;
  }
  return <Status kind={kind}>{text}</Status>;
}

export function ApprovalsTable(props: {
  list: any[];
  reload: () => void;
  canReview?: boolean;
  showTenant?: boolean;
}): React.ReactElement {
  const { list, reload, canReview, showTenant = true } = props;
  const platformAdmin = useAppStore((s) => s.platformAdmin);
  const isReviewer = canReview ?? platformAdmin;

  const columns: ReadonlyArray<Column<ApprovalItem> | null> = [
    { label: '单号', render: (a) => <span className="mono">{`#${a.id}`}</span> },
    showTenant
      ? {
          label: '租户',
          render: (a) => (
            <>
              <span className="strong">{tenantName(a.tenant)}</span>
              {a.tenant === 'public' ? null : <Sub>{a.tenant}</Sub>}
            </>
          ),
        }
      : null,
    { label: '申请类型', render: (a) => APPROVAL_KIND_LABEL[a.kind] || a.kind },
    {
      label: '申请内容',
      render: (a) => (
        <>
          {summarizeApprovalPayload(a.kind, a.payload)}
          {isSparkOverride(a) ? <Sub>{SPARK_OVERRIDE_NOTE}</Sub> : null}
          {a.reason ? <Sub>{`原因：${a.reason}`}</Sub> : null}
        </>
      ),
    },
    {
      label: '申请人 / 时间',
      priority: 2,
      render: (a) => (
        <>
          {fmtOperator(a.requester)}
          <Sub>{fmtDateTime(a.createdAt)}</Sub>
        </>
      ),
    },
    {
      label: '状态',
      render: (a) => (
        <>
          {a.status === 'APPROVED' && isSparkOverride(a)
            ? <Status kind="ok">已登记</Status>
            : renderApprovalStatus(a.status)}
          {a.reviewNote ? (
            <Sub>{`${a.reviewer ? `${a.reviewer}：` : ''}${a.reviewNote}`}</Sub>
          ) : null}
          {a.deliveryRef ? (
            <Sub>{`交付单号：${a.deliveryRef}${a.deliveredBy ? ` · ${a.deliveredBy}` : ''}`}</Sub>
          ) : null}
        </>
      ),
    },
  ];

  return (
    <DataTable
      caption="审批申请"
      rows={list as ApprovalItem[]}
      rowKey={(a) => a.id}
      empty={<EmptyContent message="当前没有符合条件的审批申请。" />}
      columns={columns}
      actions={(a) => {
        if (a.status === 'DELIVERY_PENDING' && isReviewer) {
          return (
            <Btn kind="text" onClick={() => openDeliverDialog(a, reload)}>
              标记已交付
            </Btn>
          );
        }
        if (a.status !== 'PENDING') return null;
        if (isReviewer) {
          return (
            <RowActions>
              <Btn kind="text" onClick={() => openReviewDialog(a, 'approve', reload)}>
                批准
              </Btn>
              <Btn kind="text-danger" onClick={() => openReviewDialog(a, 'reject', reload)}>
                驳回
              </Btn>
            </RowActions>
          );
        }
        return (
          <Btn kind="text-danger" onClick={() => void cancelApproval(a, reload)}>
            撤回
          </Btn>
        );
      }}
    />
  );
}

/* ---------------- 回滚变更 ---------------- */

async function restoreChange(e: ChangeEntry, reload: () => void): Promise<void> {
  const d = parseDetailObject(e.detail) || {};
  const before = d.before;
  const what = [targetLabel(e.targetType), objectName(e)].filter(Boolean).join(' ');
  const ok = await confirmAction({
    title: `回滚${what}的此次变更？`,
    message:
      before === null || before === undefined
        ? '本次变更为新建操作，回滚后将删除该记录。'
        : e.action === 'DELETE'
          ? '本次变更为删除操作，回滚后将按删除前的配置重新创建。'
          : '将恢复为此次变更前的配置，之后的修改会被覆盖。',
    confirmText: '确认回滚',
    danger: false,
  });
  if (!ok) return;
  try {
    await api.post(`/api/v1/changes/${enc(String(e.id))}/restore`);
    toast(effect('已回滚'));
    reload();
  } catch (err) {
    reportError(err);
  }
}

/* ---------------- 主页面 ---------------- */

export default function ChangesPage(): React.ReactElement {
  const platformAdmin = useAppStore((s) => s.platformAdmin);
  const tenant = useAppStore((s) => s.tenant);
  const params = useAppStore((s) => s.params);

  const initialTab = params.get('tab') === 'changes' ? 'changes' : 'approvals';
  const [activeTab, setActiveTab] = useState<string>(initialTab);

  // 变更记录状态
  const [knownTypes, setKnownTypes] = useState<string[]>(() => Object.keys(TARGET_LABEL));
  const [targetType, setTargetType] = useState<string>('');
  const [changes, setChanges] = useState<ChangeEntry[] | null>(null);
  const [changesErr, setChangesErr] = useState<unknown>(null);
  const [shownCount, setShownCount] = useState<number>(PAGE);

  // 审批管理状态
  const [statusFilter, setStatusFilter] = useState<string>(platformAdmin ? 'ACTIONABLE' : '');
  const [approvals, setApprovals] = useState<ApprovalItem[] | null>(null);
  const [approvalsErr, setApprovalsErr] = useState<unknown>(null);
  const [approvalsNotFound, setApprovalsNotFound] = useState<boolean>(false);

  useEffect(() => {
    setActiveTab(params.get('tab') === 'changes' ? 'changes' : 'approvals');
  }, [params]);

  const loadChanges = useCallback(async () => {
    try {
      const d = (await api.get(
        `/api/v1/changes${query({ ...tenantQuery(tenant), limit: LIMIT, targetType })}`,
      )) as { entries?: ChangeEntry[] };
      const entries = d.entries || [];
      setKnownTypes((prev) => {
        const unknown = [...new Set(entries.map((e) => e.targetType))].filter(
          (t): t is string => typeof t === 'string' && t.length > 0 && !prev.includes(t),
        );
        return unknown.length ? [...prev, ...unknown] : prev;
      });
      setChanges(entries);
      setShownCount(Math.min(PAGE, entries.length));
      setChangesErr(null);
    } catch (e) {
      if (e instanceof ApiError && e.handled) return;
      setChangesErr(e);
    }
  }, [targetType, tenant]);

  const loadApprovals = useCallback(async () => {
    try {
      const d = (await api.get(
        `/api/v1/approvals${query({ ...tenantQuery(tenant), status: statusFilter })}`,
      )) as { approvals?: ApprovalItem[] };
      setApprovals(d.approvals || []);
      setApprovalsErr(null);
      setApprovalsNotFound(false);
    } catch (e) {
      if (e instanceof ApiError && e.handled) return;
      if (e instanceof ApiError && e.status === 404) {
        setApprovals([]);
        setApprovalsNotFound(true);
        setApprovalsErr(null);
      } else {
        setApprovalsNotFound(false);
        setApprovalsErr(e);
      }
    }
  }, [statusFilter, tenant]);

  useEffect(() => {
    void loadChanges();
  }, [loadChanges]);

  useEffect(() => {
    void loadApprovals();
  }, [loadApprovals]);

  const reloadBoth = useCallback(() => {
    void loadApprovals();
    void loadChanges();
  }, [loadApprovals, loadChanges]);

  const handleSelectTab = (id: string) => {
    setActiveTab(id);
    replaceParams({ tab: id === 'changes' ? 'changes' : null });
  };

  const changeColumns: Column<ChangeEntry>[] = useMemo(
    () => [
      {
        label: '时间',
        render: (e) => (
          <span className="nowrap" title={fmtFull(e.createdAt)}>
            {fmtDateTime(e.createdAt)}
          </span>
        ),
      },
      { label: '操作人', render: (e) => fmtOperator(e.operator) },
      { label: '动作', render: (e) => <span className="nowrap">{actionLabel(e.action)}</span> },
      {
        label: '对象',
        render: (e) => {
          const obj = objectName(e);
          return (
            <>
              <div>
                <span className="strong">{targetLabel(e.targetType)}</span>
                {obj ? (
                  obj.length > 36 ? (
                    <span className="code-ellipsis" title={obj}>
                      {obj}
                    </span>
                  ) : (
                    ` ${obj}`
                  )
                ) : null}
              </div>
              {e.tenant && showTenantColumn(tenant) ? <Sub>{tenantName(e.tenant)}</Sub> : null}
            </>
          );
        },
      },
      // 窄窗口先隐藏“内容”列，保证“回滚变更”不被挤出表格；卡片模式下会完整显示。
      { label: '内容', priority: 3, render: (e) => renderDetailView(e.detail, e.targetType) },
    ],
    [tenant],
  );

  const visibleChanges = useMemo(
    () => (changes ? changes.slice(0, shownCount) : []),
    [changes, shownCount],
  );

  const changesFooter = useMemo(() => {
    if (!changes) return undefined;
    if (changes.length <= PAGE && changes.length < LIMIT) return undefined;
    const more = changes.length - shownCount;
    return (
      <span>
        {`显示 ${shownCount} / ${changes.length} 条${changes.length >= LIMIT ? `（只列最近 ${LIMIT} 条）` : ''}`}
        {more > 0 ? (
          <>
            {' '}
            <Btn
              kind="text"
              onClick={() => setShownCount((cur) => Math.min(changes.length, cur + PAGE))}
            >
              {`再显示 ${Math.min(PAGE, more)} 条`}
            </Btn>
          </>
        ) : null}
      </span>
    );
  }, [changes, shownCount]);

  return (
    <PageLayout title="审批与变更" tipKey="changeLog" crumbs={crumbsFor('changes')}>
      <Tabs
        items={[
          { id: 'approvals', label: '审批管理' },
          { id: 'changes', label: '变更记录' },
        ]}
        active={activeTab}
        onSelect={handleSelectTab}
        label="审批与变更分类"
      />

      <div className="tab-panel" role="tabpanel" hidden={activeTab !== 'approvals'}>
        <Card
          title="审批管理"
          actions={<Btn onClick={() => void loadApprovals()}>刷新</Btn>}
          flush
        >
          <div className="pool-toolbar">
            <div className="pool-toolbar-group">
              <span className="pool-toolbar-label">审批状态</span>
              <select
                className="input"
                aria-label="按审批状态筛选"
                value={statusFilter}
                onChange={(e) => setStatusFilter(e.target.value)}
              >
                <option value="ACTIONABLE">待处理（待审批 + 待交付）</option>
                <option value="">全部状态</option>
                <option value="PENDING">待审批</option>
                <option value="DELIVERY_PENDING">已批准·待交付</option>
                <option value="APPROVED">已批准（含已登记）</option>
                <option value="REJECTED">已驳回</option>
                <option value="CANCELED">已撤回</option>
              </select>
            </div>
          </div>
          {approvalsErr ? (
            <ErrorBlock err={approvalsErr} retry={() => void loadApprovals()} what="审批申请" />
          ) : approvals === null ? (
            <LoadingBlock />
          ) : approvalsNotFound ? (
            <div className="table-wrap">
              <div className="table-empty" role="status">
                <EmptyContent message="暂无审批数据。" />
              </div>
            </div>
          ) : (
            <ApprovalsTable list={approvals} reload={reloadBoth} showTenant={showTenantColumn()} />
          )}
        </Card>
      </div>

      <div className="tab-panel" role="tabpanel" hidden={activeTab !== 'changes'}>
        <Card
          title="变更记录"
          actions={<Btn onClick={() => void loadChanges()}>刷新</Btn>}
          flush
        >
          <div className="pool-toolbar">
            <div className="pool-toolbar-group">
              <span className="pool-toolbar-label">对象类型</span>
              <select
                className="input"
                aria-label="按类型筛选"
                value={targetType}
                onChange={(e) => setTargetType(e.target.value)}
              >
                <option value="">全部类型</option>
                {knownTypes.map((t) => (
                  <option key={t} value={t}>
                    {targetLabel(t)}
                  </option>
                ))}
              </select>
            </div>
          </div>
          {changesErr ? (
            <ErrorBlock err={changesErr} retry={() => void loadChanges()} what="变更记录" />
          ) : changes === null ? (
            <LoadingBlock />
          ) : (
            <DataTable
              caption="变更记录"
              rows={visibleChanges}
              rowKey={(e) => e.id}
              empty={
                <EmptyContent
                  message={targetType ? `“${targetLabel(targetType)}”还没有变更记录。` : '还没有变更记录。'}
                />
              }
              footer={changesFooter}
              columns={changeColumns}
              actions={(e) =>
                e.restorable &&
                !['adapter-cap', 'adapter-group', 'guard-rule'].includes(e.targetType || '') &&
                (platformAdmin ||
                  e.targetType !== 'quota-override' ||
                  !isTenantConcurrency(changeObject(e))) ? (
                  <Btn
                    kind="text"
                    ariaLabel={`回滚${targetLabel(e.targetType)} ${objectName(e)} 的此次变更`}
                    onClick={() => void restoreChange(e, () => void loadChanges())}
                  >
                    回滚变更
                  </Btn>
                ) : null
              }
            />
          )}
        </Card>
      </div>
    </PageLayout>
  );
}
