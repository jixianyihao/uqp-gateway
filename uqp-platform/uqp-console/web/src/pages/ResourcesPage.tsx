import React, { useCallback, useEffect, useMemo, useState } from 'react';
import { api } from '../api/client';
import { DataTable, type Column } from '../components/DataTable';
import {
  Btn,
  Card,
  EmptyContent,
  ErrorBlock,
  KpiRow,
  LoadingBlock,
  MiniBar,
  NameCell,
  PageLayout,
  Pill,
  RowActions,
  Status,
  Sub,
  Tabs,
  Tag,
  VipPill,
  type KpiItem,
} from '../components/Primitives';
import { MoreMenu } from '../components/Tip';
import { fmtConcLimit, fmtNum, KIND_LABEL, label, STRATEGY_LABEL } from '../lib/format';
import { crumbsFor } from '../lib/nav';
import { go, replaceParams, tenantName, useAppStore } from '../store/appStore';
import {
  AdapterPoolsPanel,
  openPoolDialog,
  openProbeDialog,
  openStrategyDialog,
  SparkPoolsPanel,
} from './ProtectionPage';
import ResourceGroupsPage, { openResourceGroupPanel } from './ResourceGroupsPage';
import TrinoBackendsPage from './TrinoBackendsPage';
import TrinoBackstopPage from './TrinoBackstopPage';

const TABS = [
  { id: 'overview', label: '资源池总览' },
  { id: 'trino', label: 'Trino Engine' },
  { id: 'spark', label: 'Spark Engine' },
  { id: 'adapters', label: 'DB Proxy' },
  { id: 'groups', label: '全平台资源组' },
];

const LEGACY_TAB: Record<string, string> = { pools: 'overview', backstop: 'trino' };

function resolveTab(raw: string | null): string {
  const key = raw || 'overview';
  const mapped = LEGACY_TAB[key] || key;
  return TABS.some((t) => t.id === mapped) ? mapped : 'overview';
}

interface BackendItem {
  name: string;
  routingGroup?: string;
  proxyTo?: string;
  externalUrl?: string | null;
  active?: boolean;
}

interface BackstopItem {
  cluster?: string;
  environment?: string;
  routingGroup?: string;
  sync?: string;
  syncStatus?: string;
  parts?: {
    global?: {
      maxConcurrency?: number;
      maxQueued?: number;
      memoryMb?: number;
    };
  };
}

interface SparkPoolItem {
  name: string;
  maxConcurrency?: number | null;
}

interface AdapterGroupItem {
  name: string;
  kind?: string;
  entry?: string;
  ownerTenant?: string | null;
  sparkPool?: string | null;
  statefulSet?: string | null;
  headlessService?: string | null;
  port?: number | string | null;
  strategy?: string | null;
  groupSlug?: string | null;
}

interface ResourceGroupItem {
  name: string;
  tenant?: string;
  isDefault?: boolean;
  trinoGroup?: string | null;
  sparkPool?: string | null;
}

interface RunningPoolItem {
  name: string;
  concurrency?: number | null;
}

interface TenantItem {
  id: string;
  name: string;
  vipTier?: string;
  trinoGroups?: string[];
  sparkPools?: string[];
}

interface DatasourceItem {
  cid: string;
  name: string;
  engine?: string;
  adapterGroupAnalytic?: string | null;
  adapterGroupServing?: string | null;
}

interface PoolsData {
  backends: BackendItem[];
  backstopClusters: BackstopItem[];
  backstopUnset: BackstopItem[];
  sparkPools: SparkPoolItem[];
  adapterGroups: AdapterGroupItem[];
  resourceGroups: ResourceGroupItem[];
  runningGroups: unknown[];
  runningPools: RunningPoolItem[];
  tenants: TenantItem[];
  datasources: DatasourceItem[];
}

interface LedgerRow {
  key: string;
  type: 'trino' | 'spark' | 'spark-proxy' | 'adapter';
  name: string;
  owner: 'shared' | 'ded';
  search: string;
  colName: React.ReactNode;
  colOwner: React.ReactNode;
  colMeta: React.ReactNode;
  colState: React.ReactNode;
  colBind: React.ReactNode;
  actions: () => React.ReactNode;
}

async function loadPools(): Promise<PoolsData> {
  const [tb, bs, sp, ag, rg, ov, tn, ds] = await Promise.all([
    api.get('/api/v1/trino-backends'),
    api.get('/api/v1/trino-backstop').catch(() => ({ clusters: [], unset: [] })),
    api.get('/api/v1/spark-pools'),
    api.get('/api/v1/adapter-groups'),
    api.get('/api/v1/resource-groups'),
    api.get('/api/v1/overview').catch(() => ({ groups: [], sparkPools: [] })),
    api.get('/api/v1/tenants'),
    api.get('/api/v1/datasources').catch(() => ({ datasources: [] })),
  ]);
  return {
    backends: ((tb && tb.backends) || []) as BackendItem[],
    backstopClusters: ((bs && bs.clusters) || []) as BackstopItem[],
    backstopUnset: ((bs && bs.unset) || []) as BackstopItem[],
    sparkPools: ((sp && sp.sparkPools) || []) as SparkPoolItem[],
    adapterGroups: ((ag && ag.adapterGroups) || []) as AdapterGroupItem[],
    resourceGroups: ((rg && rg.resourceGroups) || []) as ResourceGroupItem[],
    runningGroups: (ov && ov.groups) || [],
    runningPools: ((ov && ov.sparkPools) || []) as RunningPoolItem[],
    tenants: ((tn && tn.tenants) || []) as TenantItem[],
    datasources: ((ds && ds.datasources) || []) as DatasourceItem[],
  };
}

const uniq = (list: Array<string | null | undefined>): string[] =>
  [...new Set(list.filter((x): x is string => Boolean(x)))];

function renderBar(used: number | null | undefined, limit: number | null | undefined, text = '并发'): React.ReactNode {
  const u = Number(used) || 0;
  const l = Number(limit) || 0;
  const pct = l > 0 ? Math.round((u / l) * 100) : 0;
  return (
    <MiniBar
      label={text}
      valueText={`${fmtNum(u)} / ${fmtConcLimit(limit)}`}
      pct={pct}
      level={pct >= 100 ? 'err' : pct >= 80 ? 'warn' : 'ok'}
    />
  );
}

function renderTypeBadge(kind?: string): React.ReactNode {
  if (kind === 'trino') return <span className="pool-type pool-type-trino">Trino Engine</span>;
  if (kind === 'spark') return <span className="pool-type pool-type-spark">Spark Engine</span>;
  return String(kind || '').toUpperCase() === 'SPARK' ? (
    <span className="pool-type pool-type-sadapter">Spark Proxy</span>
  ) : (
    <span className="pool-type pool-type-db">DB Proxy</span>
  );
}

function renderBindSummary(tenantNames: string[], groupNames: string[]): React.ReactNode {
  const t = tenantNames.filter(Boolean);
  const g = groupNames.filter(Boolean);
  if (!t.length && !g.length) return <Sub>无租户绑定</Sub>;
  const all = [...t.map((n) => `租户 ${n}`), ...g.map((n) => `资源组 ${n}`)];
  const shown = [...t.slice(0, g.length ? 1 : 2), ...g.slice(0, t.length ? 1 : 2)].slice(0, 2);
  const rest = all.length - shown.length;
  const summaryText = [
    t.length ? `${t.length} 个租户` : null,
    g.length ? `${g.length} 个资源组` : null,
  ]
    .filter(Boolean)
    .join(' · ');
  return (
    <div className="pool-cell-stack" title={all.join('、')}>
      <div className="pool-bind-summary">{summaryText}</div>
      <div className="pool-bind-tags">
        {shown.map((n, i) => (
          <Tag key={`${n}-${i}`}>{n}</Tag>
        ))}
        {rest > 0 ? <span className="pool-bind-more">{`+${rest}`}</span> : null}
      </div>
    </div>
  );
}

function renderDbProxyBind(matched: DatasourceItem[], ownerTenant?: string | null): React.ReactNode {
  if (!matched.length && !ownerTenant) {
    return <span className="muted">暂未绑定数据源</span>;
  }
  const shown = matched.slice(0, 2);
  const rest = matched.length - shown.length;
  const titleParts = [
    ...matched.map((ds) => ds.name || ds.cid),
    ownerTenant ? `独占租户：${tenantName(ownerTenant)}` : null,
  ].filter(Boolean);
  return (
    <div className="pool-cell-stack" title={titleParts.join('、')}>
      {matched.length ? (
        <>
          <div className="pool-bind-summary">{`${matched.length} 个数据源`}</div>
          <div className="pool-bind-tags">
            {shown.map((ds) => (
              <Tag key={ds.cid}>{ds.name || ds.cid}</Tag>
            ))}
            {rest > 0 ? <span className="pool-bind-more">{`+${rest}`}</span> : null}
          </div>
        </>
      ) : null}
      {ownerTenant ? (
        matched.length ? (
          <Sub>{`独占租户：${tenantName(ownerTenant)}`}</Sub>
        ) : (
          <span>{`独占租户：${tenantName(ownerTenant)}`}</span>
        )
      ) : null}
    </div>
  );
}

function findBackstop(d: PoolsData, backend: BackendItem): BackstopItem | null {
  return (
    d.backstopClusters.find((c) => c.cluster === backend.name || c.environment === backend.name) ||
    null
  );
}

function isBackstopUnset(d: PoolsData, backend: BackendItem): boolean {
  return d.backstopUnset.some((c) => c.cluster === backend.name || c.environment === backend.name);
}

function renderSyncStatusNode(bs: BackstopItem): React.ReactNode {
  const s = String(bs.sync || bs.syncStatus || '').toUpperCase();
  if (s === 'IN_SYNC' || s === 'APPLIED' || s === 'OK' || s === 'SYNCED') {
    return <Status kind="ok">保护上限已生效</Status>;
  }
  if (s === 'OUT_OF_SYNC') return <Status kind="warn">保护上限不一致</Status>;
  if (s === 'NOT_WRITTEN') return <Status kind="error">保护上限未写入</Status>;
  if (s === 'UNKNOWN') return <Status kind="error">保护状态不可达</Status>;
  return <Status kind="warn">保护状态未知</Status>;
}

function buildLedgerRows(d: PoolsData, selectTab: (id: string) => void, refreshAll: () => void): LedgerRow[] {
  const rows: LedgerRow[] = [];

  for (const b of d.backends) {
    const bs = findBackstop(d, b);
    const unset = isBackstopUnset(d, b);
    const tenants = d.tenants.filter((t) => (t.trinoGroups || []).includes(b.routingGroup || ''));
    const groups = d.resourceGroups.filter((g) => g.trinoGroup === b.routingGroup);
    const ded = tenants.length === 1;
    const url = b.proxyTo || b.externalUrl || '—';
    rows.push({
      key: `trino:${b.name}`,
      type: 'trino',
      name: b.name,
      owner: ded ? 'ded' : 'shared',
      search: [b.name, b.routingGroup, b.proxyTo, b.externalUrl, ...tenants.map((t) => t.name)].filter(Boolean).join(' '),
      colName: (
        <NameCell
          name={b.name}
          onOpen={() => selectTab('trino')}
          ariaLabel={`查看 Trino Engine ${b.name}`}
          tags={[renderTypeBadge('trino')]}
          sub={`路由组 ${b.routingGroup || '—'}`}
        />
      ),
      colOwner: ded ? <Pill kind="ded">{`独占 · ${tenants[0].name}`}</Pill> : <Pill kind="muted">共享</Pill>,
      colMeta: (
        <div className="pool-cell-stack">
          <span className="code-ellipsis" title={url}>
            {url}
          </span>
          {b.externalUrl && b.externalUrl !== b.proxyTo ? <Sub>{`外部访问 ${b.externalUrl}`}</Sub> : null}
        </div>
      ),
      colState: (
        <div className="pool-cell-stack">
          <div className="pool-cell-row">
            <Status kind={b.active ? 'ok' : 'off'}>{b.active ? '启用' : '停用'}</Status>
            {bs ? (
              renderSyncStatusNode(bs)
            ) : unset ? (
              <Status kind="error">未配置保护上限</Status>
            ) : (
              <Status kind="warn">尚未同步保护状态</Status>
            )}
          </div>
          {bs ? (
            <Sub>
              {`并发 ${fmtConcLimit(bs.parts?.global?.maxConcurrency)} · 排队 ${fmtNum(bs.parts?.global?.maxQueued)} · 内存 ${fmtNum(bs.parts?.global?.memoryMb)} MB`}
            </Sub>
          ) : null}
        </div>
      ),
      colBind: (
        <div className="pool-bind-tags">
          {renderBindSummary(
            tenants.map((t) => t.name),
            groups.map((g) => g.name),
          )}
        </div>
      ),
      actions: () => (
        <RowActions>
          <Btn kind="text" ariaLabel={`编辑 Trino Engine ${b.name}`} onClick={() => selectTab('trino')}>
            去编辑
          </Btn>
          <MoreMenu
            ariaLabel={`Trino Engine ${b.name} 更多操作`}
            items={[{ label: '路由与分组', onClick: () => go('trino-routing') }]}
          />
        </RowActions>
      ),
    });
  }

  for (const p of d.sparkPools) {
    const run = d.runningPools.find((x) => x.name === p.name);
    const tenants = d.tenants.filter((t) => (t.sparkPools || []).includes(p.name));
    const groups = d.resourceGroups.filter((g) => g.sparkPool === p.name);
    const adapters = d.adapterGroups.filter((a) => a.sparkPool === p.name);
    const ded = tenants.length === 1;
    rows.push({
      key: `spark:${p.name}`,
      type: 'spark',
      name: p.name,
      owner: ded ? 'ded' : 'shared',
      search: [p.name, ...adapters.map((a) => a.name), ...tenants.map((t) => t.name)].filter(Boolean).join(' '),
      colName: (
        <NameCell
          name={p.name}
          onOpen={() => openPoolDialog(p, refreshAll)}
          ariaLabel={`编辑 Spark Engine ${p.name}`}
          tags={[renderTypeBadge('spark')]}
          sub={`并发上限 ${fmtConcLimit(p.maxConcurrency)}`}
        />
      ),
      colOwner: ded ? <Pill kind="ded">{`独占 · ${tenants[0].name}`}</Pill> : <Pill kind="muted">共享</Pill>,
      colMeta: (
        <div className="pool-cell-row">
          {adapters.length ? (
            adapters.map((a) => <Tag key={a.name}>{a.name}</Tag>)
          ) : (
            <span className="muted">—</span>
          )}
        </div>
      ),
      colState: renderBar(run ? run.concurrency : 0, p.maxConcurrency, '运行中'),
      colBind: (
        <div className="pool-bind-tags">
          {renderBindSummary(
            tenants.map((t) => t.name),
            groups.map((g) => g.name),
          )}
        </div>
      ),
      actions: () => (
        <RowActions>
          <Btn kind="text" ariaLabel={`编辑 Spark Engine ${p.name}`} onClick={() => openPoolDialog(p, refreshAll)}>
            编辑
          </Btn>
          <MoreMenu
            ariaLabel={`Spark Engine ${p.name} 更多操作`}
            items={[
              { label: '连通探测', onClick: () => openProbeDialog() },
              { label: 'Spark Proxy 与单实例上限', onClick: () => selectTab('spark') },
            ]}
          />
        </RowActions>
      ),
    });
  }

  for (const a of d.adapterGroups) {
    if (String(a.entry || 'analytic').toLowerCase() === 'serving') continue;
    const isSparkProxy = String(a.kind || 'DB').toUpperCase() === 'SPARK';
    const ded = Boolean(a.ownerTenant);
    const matchedDs = isSparkProxy
      ? []
      : d.datasources.filter((ds) => ds.adapterGroupAnalytic === a.name || ds.adapterGroupServing === a.name);
    const ownerLabel = a.ownerTenant ? tenantName(a.ownerTenant) : null;
    const metaText = `${a.statefulSet || '—'} · ${a.headlessService || '—'}:${a.port ?? '—'}`;
    rows.push({
      key: `adapter:${a.name}`,
      type: isSparkProxy ? 'spark-proxy' : 'adapter',
      name: a.name,
      owner: ded ? 'ded' : 'shared',
      search: [
        a.name,
        a.sparkPool,
        a.statefulSet,
        a.headlessService,
        a.groupSlug,
        a.ownerTenant,
        ownerLabel,
        ...matchedDs.map((ds) => ds.name || ds.cid),
      ]
        .filter(Boolean)
        .join(' '),
      colName: (
        <NameCell
          name={a.name}
          onOpen={() => openStrategyDialog(a, refreshAll)}
          ariaLabel={`配置 Proxy ${a.name}`}
          tags={[renderTypeBadge(a.kind)]}
          sub={label(KIND_LABEL, a.kind)}
        />
      ),
      colOwner: ded ? (
        <Pill kind="ded">{`独占 · ${tenantName(a.ownerTenant)}`}</Pill>
      ) : (
        <Pill kind="muted">共享</Pill>
      ),
      colMeta: (
        <div className="pool-cell-stack">
          <span className="code-ellipsis" title={metaText}>
            {metaText}
          </span>
          <Sub>
            {`分配方式 ${label(STRATEGY_LABEL, a.strategy)}${a.sparkPool ? ` · Spark Engine ${a.sparkPool}` : ''}`}
          </Sub>
        </div>
      ),
      colState: (
        <div className="pool-cell-stack">
          <div className="pool-cell-row">
            <Status kind="ok">{ded ? '独占' : '共享'}</Status>
          </div>
          {a.groupSlug ? <Sub>{a.groupSlug}</Sub> : null}
        </div>
      ),
      colBind: isSparkProxy ? (
        <div className="pool-cell-stack">
          <span>{`关联 Spark Engine ${a.sparkPool || '—'}`}</span>
          {a.ownerTenant ? <Sub>{`独占归属：${tenantName(a.ownerTenant)}`}</Sub> : <Sub>全平台共享</Sub>}
        </div>
      ) : (
        renderDbProxyBind(matchedDs, a.ownerTenant)
      ),
      actions: () => (
        <RowActions>
          <Btn kind="text" ariaLabel={`配置 Proxy ${a.name}`} onClick={() => openStrategyDialog(a, refreshAll)}>
            配置
          </Btn>
        </RowActions>
      ),
    });
  }

  return rows;
}

const LEDGER_COLUMNS: Column<LedgerRow>[] = [
  { label: '资源池 / 类型', render: (r) => r.colName },
  { label: '归属与隔离', render: (r) => r.colOwner },
  { label: '连接信息', render: (r) => r.colMeta, priority: 3 },
  { label: '状态与实时负载', render: (r) => r.colState },
  { label: '关联对象', render: (r) => r.colBind, priority: 2 },
];

const LedgerCard: React.FC<{
  data: PoolsData;
  selectTab: (id: string) => void;
  refreshAll: () => void;
}> = ({ data, selectTab, refreshAll }) => {
  const [typeFilter, setTypeFilter] = useState<'all' | 'trino' | 'spark' | 'spark-proxy' | 'adapter'>('all');
  const [ownerFilter, setOwnerFilter] = useState<'all' | 'shared' | 'ded'>('all');
  const [kw, setKw] = useState('');

  const all = useMemo(() => buildLedgerRows(data, selectTab, refreshAll), [data, selectTab, refreshAll]);
  const filtered = useMemo(() => {
    const q = kw.trim().toLowerCase();
    return all.filter((r) => {
      if (typeFilter !== 'all' && r.type !== typeFilter) return false;
      if (ownerFilter !== 'all' && r.owner !== ownerFilter) return false;
      if (q && !r.search.toLowerCase().includes(q)) return false;
      return true;
    });
  }, [all, typeFilter, ownerFilter, kw]);

  const countType = (t: 'trino' | 'spark' | 'spark-proxy' | 'adapter') => all.filter((r) => r.type === t).length;
  const sharedCount = all.filter((r) => r.owner === 'shared').length;
  const dedCount = all.filter((r) => r.owner === 'ded').length;

  const clearFilters = () => {
    setTypeFilter('all');
    setOwnerFilter('all');
    setKw('');
  };

  return (
    <Card title="资源池列表">
      <div className="pool-toolbar">
        <div className="pool-toolbar-group">
          <span className="pool-toolbar-label">池类型</span>
          <div className="pool-filter-chips" role="group" aria-label="池类型筛选">
            {(
              [
                ['all', '全部', all.length],
                ['trino', 'Trino Engine', countType('trino')],
                ['spark', 'Spark Engine', countType('spark')],
                ['spark-proxy', 'Spark Proxy', countType('spark-proxy')],
                ['adapter', 'DB Proxy', countType('adapter')],
              ] as const
            ).map(([val, lbl, cnt]) => (
              <button
                key={val}
                type="button"
                className="chip-btn"
                aria-pressed={typeFilter === val}
                onClick={() => setTypeFilter(val)}
              >
                {lbl}
                <span className="chip-count">{String(cnt)}</span>
              </button>
            ))}
          </div>
        </div>
        <div className="pool-toolbar-group">
          <span className="pool-toolbar-label">归属</span>
          <div className="pool-filter-chips" role="group" aria-label="归属筛选">
            {(
              [
                ['all', '全部归属', undefined],
                ['shared', '共享', sharedCount],
                ['ded', '独占', dedCount],
              ] as const
            ).map(([val, lbl, cnt]) => (
              <button
                key={val}
                type="button"
                className="chip-btn"
                aria-pressed={ownerFilter === val}
                onClick={() => setOwnerFilter(val)}
              >
                {lbl}
                {cnt !== undefined ? <span className="chip-count">{String(cnt)}</span> : null}
              </button>
            ))}
          </div>
        </div>
        <div className="pool-toolbar-spacer" />
        <input
          type="search"
          className="pool-search"
          placeholder="搜索池名 / 路由组 / 租户 / 地址"
          aria-label="按关键字筛选资源池"
          value={kw}
          onChange={(e) => setKw(e.target.value)}
        />
        <span className="pool-toolbar-count" role="status">
          {`显示 ${filtered.length} / ${all.length} 个池`}
        </span>
      </div>
      <div>
        <DataTable
          caption="资源池列表"
          rows={filtered}
          rowKey={(r) => r.key}
          columns={LEDGER_COLUMNS}
          actions={(r) => r.actions()}
          empty={
            <EmptyContent
              message="没有匹配的资源池，换个筛选条件试试。"
              action={
                <Btn kind="text" onClick={clearFilters}>
                  清空筛选
                </Btn>
              }
            />
          }
        />
      </div>
    </Card>
  );
};

interface PoolMapCardData {
  key: string;
  title: string;
  badge: React.ReactNode;
  subText: string;
  tenants: TenantItem[];
  groups: ResourceGroupItem[];
  foot: string;
}

const PoolMapCardItem: React.FC<{ item: PoolMapCardData; refreshAll: () => void }> = ({ item, refreshAll }) => {
  const [openT, setOpenT] = useState(false);
  const [openG, setOpenG] = useState(false);
  const LIMIT = 4;

  const shownT = openT ? item.tenants : item.tenants.slice(0, LIMIT);
  const restT = item.tenants.length - shownT.length;
  const shownG = openG ? item.groups : item.groups.slice(0, LIMIT);
  const restG = item.groups.length - shownG.length;

  return (
    <article className="pool-map-card">
      <div className="pool-map-head">
        <span className="pool-map-title" title={item.title}>
          {item.title}
        </span>
        {item.badge}
      </div>
      <span className="pool-map-sub">{item.subText}</span>
      <div className="pool-map-block">
        <span className="pool-map-block-label">{`承载租户（${item.tenants.length}）`}</span>
        {item.tenants.length ? (
          <div className="pool-map-tags">
            {shownT.map((t) => {
              const hasVip = t.vipTier && String(t.vipTier).toUpperCase() !== 'NONE';
              return (
                <button
                  key={t.id}
                  type="button"
                  className="pool-tenant-link"
                  aria-label={`打开租户 ${t.name}`}
                  onClick={() => go('tenants', { id: t.id })}
                >
                  {t.name}
                  {hasVip ? <VipPill tier={t.vipTier} /> : null}
                </button>
              );
            })}
            {restT > 0 ? (
              <button
                type="button"
                className="pool-more-btn"
                aria-label={`展开其余 ${restT} 个租户`}
                onClick={() => setOpenT(true)}
              >
                {`+${restT} 展开`}
              </button>
            ) : null}
            {openT && item.tenants.length > LIMIT ? (
              <button type="button" className="pool-more-btn" onClick={() => setOpenT(false)}>
                收起
              </button>
            ) : null}
          </div>
        ) : (
          <span className="pool-map-empty">暂无租户绑定</span>
        )}
      </div>
      <div className="pool-map-block">
        <span className="pool-map-block-label">{`资源组（${item.groups.length}）`}</span>
        {item.groups.length ? (
          <div className="pool-map-tags">
            {shownG.map((g) => (
              <button
                key={g.name}
                type="button"
                className="pool-tenant-link"
                aria-label={`编辑资源组 ${g.name}`}
                onClick={() => openResourceGroupPanel(g, { onSaved: refreshAll })}
              >
                {g.name}
                {g.isDefault ? <Pill kind="muted">默认</Pill> : null}
              </button>
            ))}
            {restG > 0 ? (
              <button
                type="button"
                className="pool-more-btn"
                aria-label={`展开其余 ${restG} 个资源组`}
                onClick={() => setOpenG(true)}
              >
                {`+${restG} 展开`}
              </button>
            ) : null}
            {openG && item.groups.length > LIMIT ? (
              <button type="button" className="pool-more-btn" onClick={() => setOpenG(false)}>
                收起
              </button>
            ) : null}
          </div>
        ) : (
          <span className="pool-map-empty">暂无资源组</span>
        )}
      </div>
      <div className="pool-map-foot">{item.foot}</div>
    </article>
  );
};

const PoolMapCard: React.FC<{ data: PoolsData; refreshAll: () => void }> = ({ data, refreshAll }) => {
  const cards = useMemo<PoolMapCardData[]>(() => {
    const out: PoolMapCardData[] = [];
    for (const group of uniq(data.backends.map((b) => b.routingGroup))) {
      const backends = data.backends.filter((b) => b.routingGroup === group);
      const tenants = data.tenants.filter((t) => (t.trinoGroups || []).includes(group));
      const groups = data.resourceGroups.filter((g) => g.trinoGroup === group);
      out.push({
        key: `trino:${group}`,
        title: group,
        badge: renderTypeBadge('trino'),
        subText: `${backends.length} 个 Trino Engine · ${backends.filter((b) => b.active).length} 个启用`,
        tenants,
        groups,
        foot: `Trino Engine：${backends.map((b) => b.name).join(' · ') || '—'}`,
      });
    }
    for (const p of data.sparkPools) {
      const tenants = data.tenants.filter((t) => (t.sparkPools || []).includes(p.name));
      const groups = data.resourceGroups.filter((g) => g.sparkPool === p.name);
      const adapters = data.adapterGroups.filter((a) => a.sparkPool === p.name);
      out.push({
        key: `spark:${p.name}`,
        title: p.name,
        badge: renderTypeBadge('spark'),
        subText: `并发上限 ${fmtConcLimit(p.maxConcurrency)} · ${adapters.length} 个 Spark Proxy`,
        tenants,
        groups,
        foot: adapters.length ? `Spark Proxy：${adapters.map((a) => a.name).join(' · ')}` : '暂无 Spark Proxy 接入',
      });
    }
    for (const a of data.adapterGroups.filter(
      (x) => Boolean(x.ownerTenant) && String(x.entry || 'analytic').toLowerCase() !== 'serving',
    )) {
      const tenants = data.tenants.filter((t) => t.id === a.ownerTenant);
      const groups = a.sparkPool ? data.resourceGroups.filter((g) => g.sparkPool === a.sparkPool) : [];
      out.push({
        key: `adapter:${a.name}`,
        title: a.name,
        badge: renderTypeBadge(a.kind),
        subText: `${label(KIND_LABEL, a.kind)} · 独占`,
        tenants,
        groups,
        foot: `${a.statefulSet || '—'} · ${a.headlessService || '—'}:${a.port ?? '—'}`,
      });
    }
    return out;
  }, [data]);

  return (
    <Card title="资源池与租户对应关系">
      {cards.length ? (
        <div className="pool-map-grid">
          {cards.map((item) => (
            <PoolMapCardItem key={item.key} item={item} refreshAll={refreshAll} />
          ))}
        </div>
      ) : (
        <EmptyContent message="还没有登记任何资源池。" />
      )}
    </Card>
  );
};

const ResourcesPage: React.FC = () => {
  const platformAdmin = useAppStore((s) => s.platformAdmin);
  const params = useAppStore((s) => s.params);

  const resolvedTab = resolveTab(params.get('tab'));

  const [activeTab, setActiveTab] = useState(resolvedTab);
  const [mountedTabs, setMountedTabs] = useState<Record<string, boolean>>({ [resolvedTab]: true });
  const [backstopReloadKey, setBackstopReloadKey] = useState(0);
  const [data, setData] = useState<PoolsData | null>(null);
  const [kpiError, setKpiError] = useState<unknown>(null);

  useEffect(() => {
    setActiveTab(resolvedTab);
    setMountedTabs((prev) => (prev[resolvedTab] ? prev : { ...prev, [resolvedTab]: true }));
  }, [resolvedTab]);

  const loadInitial = useCallback(async () => {
    setKpiError(null);
    try {
      const d = await loadPools();
      setData(d);
    } catch (e) {
      setKpiError(e);
    }
  }, []);

  const refreshAll = useCallback(() => {
    void loadPools()
      .then((d) => {
        setData(d);
        setKpiError(null);
      })
      .catch(() => {
        // 子页刷新触发的旁路更新不破坏当前子页视图
      });
  }, []);

  const handleBackendsChanged = useCallback(() => {
    refreshAll();
    setBackstopReloadKey((k) => k + 1);
  }, [refreshAll]);

  useEffect(() => {
    void loadInitial();
  }, [loadInitial]);

  const selectTab = useCallback((id: string) => {
    setActiveTab(id);
    setMountedTabs((prev) => (prev[id] ? prev : { ...prev, [id]: true }));
    replaceParams({ tab: id === 'overview' ? null : id });
  }, []);

  const kpiItems = useMemo<KpiItem[]>(() => {
    if (!data) return [];
    const routingGroups = uniq(data.backends.map((b) => b.routingGroup));
    const activeBackends = data.backends.filter((b) => b.active).length;
    const dbProxies = data.adapterGroups.filter(
      (a) =>
        String(a.kind || 'DB').toUpperCase() === 'DB' &&
        String(a.entry || 'analytic').toLowerCase() !== 'serving',
    );
    const dedCount = dbProxies.filter((a) => Boolean(a.ownerTenant)).length;
    const defaults = data.resourceGroups.filter((g) => g.isDefault).length;
    const children = data.resourceGroups.length - defaults;

    return [
      {
        label: 'Trino Engine',
        value: `${activeBackends} / ${data.backends.length}`,
        sub: routingGroups.length ? `路由组：${routingGroups.join(' · ')}` : '暂无路由组',
        accent: 'var(--water)',
        onClick: () => selectTab('trino'),
      },
      {
        label: 'Spark Engine',
        value: `${data.sparkPools.length} 个`,
        sub: data.sparkPools.length ? data.sparkPools.map((p) => p.name).join(' · ') : '暂无 Spark Engine',
        accent: 'var(--amber)',
        onClick: () => selectTab('spark'),
      },
      {
        label: 'DB Proxy',
        value: `${dbProxies.length} 个`,
        sub: dedCount ? `独占 ${dedCount} 个` : '全部共享',
        accent: 'var(--ded)',
        onClick: () => selectTab('adapters'),
      },
      {
        label: '全平台资源组',
        value: `${defaults} / ${children}`,
        sub: '默认 / 自定义资源组',
        accent: 'var(--ok)',
        onClick: () => selectTab('groups'),
      },
    ];
  }, [data, selectTab]);

  return (
    <PageLayout title="资源池管理" crumbs={crumbsFor('resources')}>
      <div>
        {kpiError ? (
          <ErrorBlock err={kpiError} retry={() => void loadInitial()} what="资源池汇总" />
        ) : !data ? (
          <LoadingBlock text="正在读取资源池汇总…" />
        ) : (
          <KpiRow items={kpiItems} />
        )}
      </div>

      <div className={platformAdmin ? 'tabs-rail-mirrored' : undefined}>
        <Tabs items={TABS} active={activeTab} onSelect={selectTab} label="资源池分类" />
      </div>

      <div className="tab-panel embedded-page" role="tabpanel" hidden={activeTab !== 'overview'}>
        {mountedTabs.overview ? (
          kpiError && !data ? (
            <ErrorBlock err={kpiError} retry={() => void loadInitial()} what="资源池总览" />
          ) : !data ? (
            <LoadingBlock text="正在加载资源池总览…" />
          ) : (
            <div className="pool-overview-stack">
              <LedgerCard data={data} selectTab={selectTab} refreshAll={refreshAll} />
              <PoolMapCard data={data} refreshAll={refreshAll} />
            </div>
          )
        ) : null}
      </div>

      <div className="tab-panel embedded-page" role="tabpanel" hidden={activeTab !== 'trino'}>
        {mountedTabs.trino ? (
          <div className="pool-overview-stack">
            <TrinoBackendsPage embedded onChanged={handleBackendsChanged} />
            <TrinoBackstopPage embedded reloadKey={backstopReloadKey} onChanged={refreshAll} />
          </div>
        ) : null}
      </div>

      <div className="tab-panel embedded-page" role="tabpanel" hidden={activeTab !== 'spark'}>
        {mountedTabs.spark ? <SparkPoolsPanel onChanged={refreshAll} /> : null}
      </div>

      <div className="tab-panel embedded-page" role="tabpanel" hidden={activeTab !== 'adapters'}>
        {mountedTabs.adapters ? <AdapterPoolsPanel kind="DB" onChanged={refreshAll} /> : null}
      </div>

      <div className="tab-panel embedded-page" role="tabpanel" hidden={activeTab !== 'groups'}>
        {mountedTabs.groups ? <ResourceGroupsPage embedded hideHeader allTenants onChanged={refreshAll} /> : null}
      </div>
    </PageLayout>
  );
};

export default ResourcesPage;
