import React, { useCallback, useEffect, useRef, useState } from 'react';
import { api, ApiError } from '../api/client';
import { Board, BoardRow } from '../components/Board';
import { DataTable, type Column } from '../components/DataTable';
import { Gauge, gaugeLevel } from '../components/Gauge';
import {
  Attention,
  Btn,
  Card,
  EmptyContent,
  EmptyState,
  ErrorBlock,
  KpiRow,
  Legend,
  LoadingBlock,
  MiniBar,
  Notice,
  PageLayout,
  Pill,
  RowActions,
  Sub,
  Tag,
  VipPill,
  type AttentionItem,
  type KpiItem,
} from '../components/Primitives';
import {
  ACTION_LABEL,
  fmtCount,
  fmtDateTime,
  fmtMs,
  fmtNum,
  fmtOperator,
  fmtQuota,
  fmtTimeOfDay,
  label,
  ROUTING_MODE_LABEL,
  TARGET_LABEL,
  VIP_LABEL,
} from '../lib/format';
import { summarizeIsolationPills, type AdapterLike, type DedicatedGatewayInfo } from '../lib/isolation';
import { crumbsFor } from '../lib/nav';
import { hashFor, query } from '../lib/url';
import { go, showTenantColumn, tenantName, tenantQuery, useAppStore } from '../store/appStore';
import { openResourceGroupPanel } from './ResourceGroupsPage';
import { openResetDialog } from './UsagePage';

const REFRESH_MS = 15000;

const METERS = [
  { key: 'cpu', label: 'Trino CPU', d1: 'cpu1dSec', d7: 'cpu7dSec', u1: 'cpu1dMs', u7: 'cpu7dMs' },
  { key: 'spark', label: 'Spark', d1: 'spark1dSec', d7: 'spark7dSec', u1: 'spark1dMs', u7: 'spark7dMs' },
] as const;

interface OverviewGroupUsage {
  concurrency?: number | null;
  trinoConcurrency?: number | null;
  sparkConcurrency?: number | null;
  dbConcurrency?: number | null;
  cpu1dMs?: number | null;
  cpu7dMs?: number | null;
  spark1dMs?: number | null;
  spark7dMs?: number | null;
  [key: string]: number | null | undefined;
}

interface OverviewGroup {
  name: string;
  tenant: string;
  isDefault?: boolean;
  sparkPool?: string | null;
  limits?: Record<string, number | null | undefined>;
  effectiveLimits?: Record<string, number | null | undefined>;
  usage?: OverviewGroupUsage | null;
  usageError?: string | null;
}

interface OverviewTenant {
  id: string;
  name: string;
  vipTier?: string;
  isolation?: Record<string, string>;
  trinoConcurrency?: number | null;
  trinoQuota?: number | null;
  sparkConcurrency?: number | null;
  sparkQuota?: number | null;
  usageError?: string | null;
}

interface OverviewPool {
  name: string;
  concurrency?: number | null;
  maxConcurrency?: number | null;
}

interface OverviewCounts {
  pendingApprovals?: number;
  deliveryPendingApprovals?: number;
  dataSources?: number;
  activeOverrides?: number;
  serviceAccounts?: number;
  activeTokens?: number;
}

interface OverviewRes {
  at?: string;
  reloadSeconds?: number;
  pendingApprovals?: number;
  deliveryPendingApprovals?: number;
  trinoRoutingMode?: string;
  groups?: OverviewGroup[];
  tenants?: OverviewTenant[];
  sparkPools?: OverviewPool[];
  counts?: OverviewCounts;
}

interface OverrideRecord {
  id?: string | number;
  tenant?: string;
  resourceGroup?: string | null;
  account?: string | null;
  active?: boolean;
  expiresAt?: string;
  [key: string]: unknown;
}

interface FullTenant {
  id: string;
  name: string;
  builtIn?: boolean;
  defaultResourceGroup?: string | null;
  isolation?: Record<string, string>;
  trinoGroups?: string[];
  sparkPools?: string[];
  dedicatedAdapters?: AdapterLike[];
  dedicatedGateways?: Partial<Record<'analytic' | 'serving', DedicatedGatewayInfo>>;
}

interface ChangeEntry {
  id?: string | number;
  createdAt?: string;
  operator?: string;
  action?: string;
  targetType?: string;
  targetId?: string;
}

interface LoadedData {
  ov: OverviewRes;
  overrides: OverrideRecord[];
  fullTenants: FullTenant[];
  recentChanges: ChangeEntry[];
}

const isNil = (v: unknown): v is null | undefined => v === null || v === undefined;
const concLimit = (v: unknown): number | null => (isNil(v) || Number(v) === 0 ? null : Number(v));
const secToMs = (v: unknown): number | null => (isNil(v) ? null : Number(v) * 1000);
const isHandled = (e: unknown): boolean => Boolean(e && typeof e === 'object' && 'handled' in e && (e as ApiError).handled);

function renderIsoPills(
  t: OverviewTenant,
  full?: FullTenant,
  allTenants?: FullTenant[],
): React.ReactNode {
  const tenantObj = full
    ? { ...full, isolation: full.isolation || t.isolation }
    : { id: t.id, isolation: t.isolation };
  const summary = summarizeIsolationPills(tenantObj, {
    allTenants: allTenants && allTenants.length ? allTenants : undefined,
  });
  if (!summary.items.length) return <span className="muted">全部共享</span>;
  return (
    <div className="pill-row" title={summary.title}>
      {summary.items.map((it) => (
        <Pill key={it.key} kind={it.kind}>
          {it.text}
        </Pill>
      ))}
      {summary.restCount > 0 ? <Pill kind="muted">{`+${summary.restCount}`}</Pill> : null}
    </div>
  );
}

function renderTenantWater(t: OverviewTenant, defRg?: OverviewGroup): React.ReactNode {
  const trRun = isNil(t.trinoConcurrency) ? null : Number(t.trinoConcurrency);
  const trLim = Number(t.trinoQuota || 0);
  const trPct = trRun !== null && trLim > 0 ? Math.round((trRun / trLim) * 100) : 0;
  const trLvl: 'primary' | 'warn' | 'err' =
    trRun !== null && trLim > 0 && trRun >= trLim ? 'err' : trPct >= 80 ? 'warn' : 'primary';

  const spRun = isNil(t.sparkConcurrency) ? null : Number(t.sparkConcurrency);
  const spLim = Number(t.sparkQuota || 0);
  const spPct = spRun !== null && spLim > 0 ? Math.round((spRun / spLim) * 100) : 0;
  const spLvl: 'ok' | 'warn' | 'err' =
    spRun !== null && spLim > 0 && spRun >= spLim ? 'err' : spPct >= 80 ? 'warn' : 'ok';

  let cpuBar: React.ReactNode = null;
  if (defRg && defRg.usage) {
    const E = defRg.effectiveLimits || defRg.limits || {};
    const usedMs = Number(defRg.usage.cpu1dMs || 0);
    const limMs = secToMs(E.cpu1dSec);
    const pct = limMs && limMs > 0 ? Math.round((usedMs / limMs) * 100) : 0;
    const lvl: 'ok' | 'warn' | 'err' = limMs && usedMs >= limMs ? 'err' : pct >= 80 ? 'warn' : 'ok';
    cpuBar = (
      <MiniBar
        label="今日 Trino CPU"
        valueText={`${fmtMs(usedMs)} / ${limMs ? fmtMs(limMs) : '不限'}`}
        pct={pct}
        level={lvl}
      />
    );
  }

  return (
    <div className="mini-bar-group ov-tenant-conc">
      <MiniBar
        label="Trino 并发"
        valueText={`${trRun === null ? '—' : fmtNum(trRun)} / ${fmtQuota(t.trinoQuota)}`}
        pct={trPct}
        level={trLvl}
      />
      <MiniBar
        label="Spark 并发"
        valueText={`${spRun === null ? '—' : fmtNum(spRun)} / ${fmtQuota(t.sparkQuota)}`}
        pct={spPct}
        level={spLvl}
      />
      {cpuBar}
    </div>
  );
}

function buildAttentionItems(
  groups: OverviewGroup[],
  tenants: OverviewTenant[],
  pools: OverviewPool[],
  scopedFullTenants: FullTenant[],
  platformAdmin: boolean,
  reload: () => void,
): AttentionItem[] {
  const items: AttentionItem[] = [];
  for (const t of scopedFullTenants) {
    if ((platformAdmin || !t.builtIn) && !t.defaultResourceGroup) {
      items.push(
        platformAdmin
          ? {
              level: 'error',
              text: `${t.name} 缺少默认资源组，查询会被拒绝`,
              action: { label: '去配置', onClick: () => go('tenants', { id: t.id }) },
            }
          : {
              level: 'error',
              text: `${t.name} 缺少默认资源组，请联系平台管理员配置`,
            },
      );
    }
  }
  for (const g of groups) {
    const E = g.effectiveLimits || g.limits || {};
    const U = g.usage;
    if (!U) continue;
    if (gaugeLevel(U.trinoConcurrency ?? U.concurrency, concLimit(E.trinoMaxConcurrency ?? E.maxConcurrency)) === 'over') {
      items.push({
        level: 'error',
        text: `${g.name} Trino 并发已到上限`,
        action: { label: '查看用量', onClick: () => go('usage', { rg: g.name }) },
      });
    }
    if (g.sparkPool && gaugeLevel(U.sparkConcurrency, concLimit(E.sparkMaxConcurrency ?? E.maxConcurrency)) === 'over') {
      items.push({
        level: 'error',
        text: `${g.name} Spark 并发已到上限`,
        action: { label: '查看用量', onClick: () => go('usage', { rg: g.name }) },
      });
    }
    if (gaugeLevel(U.dbConcurrency, concLimit(E.dbMaxConcurrency ?? E.maxConcurrency)) === 'over') {
      items.push({
        level: 'error',
        text: `${g.name} DB 并发已到上限`,
        action: { label: '查看用量', onClick: () => go('usage', { rg: g.name }) },
      });
    }
    for (const m of METERS) {
      const checks: Array<[string, string, string]> = [
        [m.d1, m.u1, '今天'],
        [m.d7, m.u7, '近 7 天'],
      ];
      for (const [lf, uf, when] of checks) {
        if (gaugeLevel(U[uf], secToMs(E[lf])) === 'over') {
          items.push({
            level: 'error',
            text: `${g.name} ${when} ${m.label} 已到上限`,
            action: {
              label: '用量清零',
              onClick: () => openResetDialog({ resourceGroup: g.name, tenant: g.tenant, onDone: reload }),
            },
          });
        }
      }
    }
  }
  for (const t of tenants) {
    if (gaugeLevel(t.trinoConcurrency, Number(t.trinoQuota)) === 'over') {
      items.push({ level: 'error', text: `${t.name} Trino 并发已到配额` });
    }
    if (gaugeLevel(t.sparkConcurrency, Number(t.sparkQuota)) === 'over') {
      items.push({ level: 'error', text: `${t.name} Spark 并发已到配额` });
    }
  }
  for (const p of pools) {
    if (gaugeLevel(p.concurrency, concLimit(p.maxConcurrency)) === 'over') {
      items.push({ level: 'error', text: `Spark Engine ${p.name} 已满` });
    }
  }
  return items;
}

function renderGroupRow(
  g: OverviewGroup,
  overrides: OverrideRecord[],
  platformAdmin: boolean,
  reload: () => void,
): React.ReactNode {
  const L = g.limits || {};
  const E = g.effectiveLimits || L;
  const U = g.usage || null;
  const mine = overrides.filter((o) => o.resourceGroup === g.name && o.active !== false);
  const wide = mine.filter((o) => !o.account).sort((a, b) => Number(b.id || 0) - Number(a.id || 0));
  const perAccount = mine.filter((o) => Boolean(o.account));
  const untilFor = (...fields: string[]): string | null => {
    for (const field of fields) {
      const o = wide.find((x) => !isNil(x[field]));
      if (o && o.expiresAt) return o.expiresAt;
    }
    return null;
  };

  const trLimit = concLimit(E.trinoMaxConcurrency ?? E.maxConcurrency);
  const trBase = concLimit(L.trinoMaxConcurrency ?? L.maxConcurrency);
  const trPerAcct = concLimit(E.trinoMaxConcurrencyPerAccount ?? E.maxConcurrencyPerAccount);

  const spLimit = concLimit(E.sparkMaxConcurrency ?? E.maxConcurrency);
  const spBase = concLimit(L.sparkMaxConcurrency ?? L.maxConcurrency);
  const spPerAcct = concLimit(E.sparkMaxConcurrencyPerAccount ?? E.maxConcurrencyPerAccount);

  const dbLimit = concLimit(E.dbMaxConcurrency ?? E.maxConcurrency);
  const dbBase = concLimit(L.dbMaxConcurrency ?? L.maxConcurrency);
  const dbPerAcct = concLimit(E.dbMaxConcurrencyPerAccount ?? E.maxConcurrencyPerAccount);

  const concGauge = (
    <div className="ov-conc-stack">
      <Gauge
        key="trino"
        title="Trino"
        used={U ? (U.trinoConcurrency ?? U.concurrency ?? null) : null}
        limit={trLimit}
        base={trBase}
        fmt={fmtCount}
        raise={trLimit !== trBase ? { until: untilFor('trinoMaxConcurrency', 'maxConcurrency'), original: trBase } : null}
        note={trPerAcct === null ? '每账号不限' : `每账号最多 ${fmtNum(trPerAcct)} 个`}
      />
      {g.sparkPool ? (
        <Gauge
          key="spark"
          title="Spark"
          used={U ? (U.sparkConcurrency ?? null) : null}
          limit={spLimit}
          base={spBase}
          fmt={fmtCount}
          raise={spLimit !== spBase ? { until: untilFor('sparkMaxConcurrency', 'maxConcurrency'), original: spBase } : null}
          note={spPerAcct === null ? '每账号不限' : `每账号最多 ${fmtNum(spPerAcct)} 个`}
        />
      ) : (
        <div key="spark-disabled" className="ov-engine-disabled">
          <span className="conc-dot is-muted" aria-hidden="true" />
          <span>Spark 已禁用</span>
        </div>
      )}
      <Gauge
        key="db"
        title="DB"
        used={U ? (U.dbConcurrency ?? null) : null}
        limit={dbLimit}
        base={dbBase}
        fmt={fmtCount}
        raise={dbLimit !== dbBase ? { until: untilFor('dbMaxConcurrency', 'maxConcurrency'), original: dbBase } : null}
        note={dbPerAcct === null ? '每账号不限' : `每账号最多 ${fmtNum(dbPerAcct)} 个`}
      />
    </div>
  );

  const showSparkUsage = Boolean(
    g.sparkPool ||
      !isNil(E.spark1dSec) ||
      !isNil(E.spark7dSec) ||
      (U && (Number(U.spark1dMs) > 0 || Number(U.spark7dMs) > 0)),
  );
  const shown = showSparkUsage ? [...METERS] : [METERS[0]];

  const usageGauge = (m: (typeof METERS)[number], limitField: string, usedField: string) => {
    const limit = secToMs(E[limitField]);
    const base = secToMs(L[limitField]);
    return (
      <Gauge
        key={`${m.key}-${limitField}`}
        title={m.label}
        used={U ? U[usedField] : null}
        limit={limit}
        base={base}
        fmt={fmtMs}
        raise={limit !== base ? { until: untilFor(limitField), original: base } : null}
      />
    );
  };

  return (
    <BoardRow
      key={g.name}
      title={g.name}
      titleExtra={g.isDefault ? <> <Tag>默认</Tag></> : null}
      sub={showTenantColumn() ? tenantName(g.tenant) : null}
      actions={
        <>
          {platformAdmin || !g.isDefault ? (
            <Btn
              kind="text"
              ariaLabel={`编辑资源组 ${g.name}`}
              onClick={() => openResourceGroupPanel(g.name, { onSaved: reload })}
            >
              编辑
            </Btn>
          ) : (
            <Btn
              kind="text"
              ariaLabel={`为默认资源组 ${g.name} 发起配额申请`}
              onClick={() => go('my-resources')}
            >
              申请调额
            </Btn>
          )}
          <Btn
            kind="text"
            ariaLabel={`清零 ${g.name} 的用量`}
            onClick={() => openResetDialog({ resourceGroup: g.name, tenant: g.tenant, onDone: reload })}
          >
            用量清零
          </Btn>
          <Btn
            kind="text"
            ariaLabel={`查看 ${g.name} 的账号用量`}
            onClick={() => go('usage', { rg: g.name, focus: 'account' })}
          >
            账号用量
          </Btn>
        </>
      }
      note={
        perAccount.length ? (
          <p className="board-note">
            <a href={platformAdmin ? hashFor('tenants', { id: g.tenant }) : '#/my-resources'}>
              {`另有 ${perAccount.length} 条账号临时提额`}
            </a>
          </p>
        ) : null
      }
      labels={['并发', '今天用量', '近 7 天用量']}
      cells={[
        concGauge,
        <>{shown.map((m) => usageGauge(m, m.d1, m.u1))}</>,
        <>{shown.map((m) => usageGauge(m, m.d7, m.u7))}</>,
      ]}
    />
  );
}

const OverviewPage: React.FC = () => {
  const platformAdmin = useAppStore((s) => s.platformAdmin);
  const tenant = useAppStore((s) => s.tenant);
  const [data, setData] = useState<LoadedData | null>(null);
  const [updatedText, setUpdatedText] = useState('');
  const [busy, setBusy] = useState(false);
  const [initialError, setInitialError] = useState<unknown>(null);
  const [refreshError, setRefreshError] = useState<Error | null>(null);

  const aliveRef = useRef(true);
  const busyRef = useRef(false);
  const loadedRef = useRef(false);
  const timerRef = useRef<number>(0);

  const loadRef = useRef<() => Promise<void>>(async () => {});

  const schedule = useCallback(() => {
    window.clearTimeout(timerRef.current);
    if (!aliveRef.current) return;
    timerRef.current = window.setTimeout(() => {
      if (!aliveRef.current) return;
      if (document.visibilityState === 'visible') {
        void loadRef.current();
      } else {
        schedule();
      }
    }, REFRESH_MS);
  }, []);

  const load = useCallback(async () => {
    if (busyRef.current || !aliveRef.current) return;
    busyRef.current = true;
    setBusy(true);
    try {
      const [ovRes, ovrRes, tsRes, chRes] = await Promise.all([
        api.get(`/api/v1/overview${query(tenantQuery())}`),
        api.get('/api/v1/quota-overrides').catch((e: unknown) => {
          if (isHandled(e)) throw e;
          return null;
        }),
        api.get('/api/v1/tenants').catch((e: unknown) => {
          if (isHandled(e)) throw e;
          return null;
        }),
        api.get(`/api/v1/changes${query({ ...tenantQuery(), limit: 5 })}`).catch((e: unknown) => {
          if (isHandled(e)) throw e;
          return null;
        }),
      ]);
      if (!aliveRef.current) return;
      const ov = (ovRes || {}) as OverviewRes;
      if (Number(ov.reloadSeconds) > 0) {
        useAppStore.getState().setReloadSeconds(Number(ov.reloadSeconds));
      }
      const pending = Number(ov.pendingApprovals ?? ov.counts?.pendingApprovals ?? 0);
      const deliveryPending = Number(ov.deliveryPendingApprovals ?? ov.counts?.deliveryPendingApprovals ?? 0);
      useAppStore.getState().setPendingBadge(pending + deliveryPending);
      setRefreshError(null);
      setInitialError(null);
      setData({
        ov,
        overrides: ((ovrRes && ovrRes.overrides) || []) as OverrideRecord[],
        fullTenants: ((tsRes && tsRes.tenants) || []) as FullTenant[],
        recentChanges: ((chRes && chRes.entries) || []) as ChangeEntry[],
      });
      setUpdatedText(`更新于 ${fmtTimeOfDay(ov.at)}`);
      loadedRef.current = true;
    } catch (e: unknown) {
      if (!aliveRef.current || isHandled(e)) return;
      if (!loadedRef.current) {
        setInitialError(e);
      } else {
        setRefreshError(e instanceof Error ? e : new Error('刷新失败'));
      }
    } finally {
      busyRef.current = false;
      if (aliveRef.current) setBusy(false);
      schedule();
    }
  }, [schedule]);

  loadRef.current = load;

  useEffect(() => {
    aliveRef.current = true;
    void load();
    return () => {
      aliveRef.current = false;
      window.clearTimeout(timerRef.current);
    };
  }, [load]);

  const reload = useCallback(() => {
    void load();
  }, [load]);

  const headerActions = (
    <>
      <span className="updated">{updatedText}</span>
      <Btn onClick={reload} disabled={busy}>
        刷新
      </Btn>
      {platformAdmin ? (
        <>
          <Btn onClick={() => go('resources')}>资源池管理</Btn>
          <Btn kind="primary" onClick={() => go('changes', { tab: 'approvals' })}>
            审批与变更
          </Btn>
        </>
      ) : (
        <Btn kind="primary" onClick={() => go('my-resources')}>
          发起配额 / 扩容申请
        </Btn>
      )}
    </>
  );

  let body: React.ReactNode;
  if (!data && initialError) {
    body = <ErrorBlock err={initialError} retry={reload} what="概览" />;
  } else if (!data) {
    body = <LoadingBlock />;
  } else {
    const { ov, overrides, fullTenants, recentChanges } = data;
    const groups = ov.groups || [];
    const tenantsRaw = ov.tenants || [];
    const tenants = platformAdmin ? tenantsRaw : tenantsRaw.filter((t) => t.id !== 'public');
    const fullMap: Record<string, FullTenant> = Object.fromEntries(fullTenants.map((t) => [t.id, t]));
    const scopedFullTenants = tenant ? fullTenants.filter((t) => t.id === tenant) : fullTenants;
    const activeTenant = (tenant ? tenants.find((t) => t.id === tenant) : null) || tenants[0] || null;
    const pools = platformAdmin ? ov.sparkPools || [] : [];
    const c = ov.counts || {};
    const pending = Number(ov.pendingApprovals ?? c.pendingApprovals ?? 0);
    const deliveryPending = Number(ov.deliveryPendingApprovals ?? c.deliveryPendingApprovals ?? 0);
    const actionable = pending + deliveryPending;
    const routingMode = ov.trinoRoutingMode || 'OFF';

    const bizTenants = tenants.filter((t) => t.id !== 'public' && !(fullMap[t.id] && fullMap[t.id].builtIn));
    const vipCount = bizTenants.filter((t) => t.vipTier && t.vipTier !== 'NONE').length;
    const trinoRunning = tenants.reduce((s, t) => s + Number(t.trinoConcurrency || 0), 0);
    const trinoQuotaSum = tenants.reduce((s, t) => s + Number(t.trinoQuota || 0), 0);
    const sparkRunning = tenants.reduce((s, t) => s + Number(t.sparkConcurrency || 0), 0);
    const sparkQuotaSum = tenants.reduce((s, t) => s + Number(t.sparkQuota || 0), 0);

    const kpis: KpiItem[] = platformAdmin
      ? [
          {
            label: '业务租户',
            value: `${fmtNum(bizTenants.length)} 个`,
            sub: `VIP ${fmtNum(vipCount)} 个`,
            accent: '#2563EB',
            onClick: () => go('tenants'),
          },
          {
            label: '全平台实时并发',
            value: `Trino ${fmtNum(trinoRunning)}/${fmtNum(trinoQuotaSum)}`,
            sub: `Spark ${fmtNum(sparkRunning)}/${fmtNum(sparkQuotaSum)} · 资源组 ${fmtNum(groups.length)} 个`,
            accent: '#059669',
            onClick: () => go('usage'),
          },
          {
            label: '路由与资源',
            value: label(ROUTING_MODE_LABEL, routingMode),
            sub: `Spark Engine ${fmtNum(pools.length)} 个 · 数据源 ${fmtNum(c.dataSources ?? 0)} 个`,
            accent: '#7C3AED',
            onClick: () => go('trino-routing'),
          },
          {
            label: '待办审批与交付',
            value: `${fmtNum(actionable)} 条待办`,
            sub: `${pending > 0 || deliveryPending > 0 ? `待审 ${fmtNum(pending)} · 待交付 ${fmtNum(deliveryPending)} · ` : ''}生效中提额 ${fmtNum(
              c.activeOverrides ?? 0,
            )} 条 · 服务账号 ${fmtNum(c.serviceAccounts ?? 0)} 个`,
            accent: actionable > 0 ? '#D97706' : '#64748B',
            onClick: () => go('changes', { tab: 'approvals' }),
          },
        ]
      : [
          !tenant && tenants.length > 1
            ? {
                label: '我的租户',
                value: `${fmtNum(tenants.length)} 个租户`,
                sub: tenants.map((t) => t.name).join('、'),
                accent: '#2563EB',
                onClick: () => go('my-resources'),
              }
            : {
                label: '我的租户',
                value: activeTenant ? activeTenant.name : '—',
                sub: activeTenant
                  ? `保障等级：${label(VIP_LABEL, activeTenant.vipTier || 'NONE')}`
                  : '未关联租户',
                accent: '#2563EB',
                onClick: () => go('my-resources'),
              },
          {
            label: 'Trino 并发 / 配额',
            value: `${fmtNum(trinoRunning)} / ${fmtNum(trinoQuotaSum)}`,
            sub: `资源组 ${fmtNum(groups.length)} 个`,
            accent: '#059669',
            onClick: () => go('usage'),
          },
          {
            label: 'Spark 并发 / 配额',
            value: `${fmtNum(sparkRunning)} / ${fmtNum(sparkQuotaSum)}`,
            sub: `生效中提额 ${fmtNum(c.activeOverrides ?? 0)} 条`,
            accent: '#7C3AED',
            onClick: () => go('my-resources'),
          },
          {
            label: '待办审批与交付',
            value:
              deliveryPending > 0 && pending === 0
                ? `${fmtNum(deliveryPending)} 条待交付`
                : deliveryPending > 0
                  ? `${fmtNum(pending)} 条待审 · ${fmtNum(deliveryPending)} 条待交付`
                  : `${fmtNum(pending)} 条待审`,
            sub:
              actionable > 0
                ? `共 ${fmtNum(actionable)} 条待处理，前往我的资源查看进度`
                : '前往我的资源查看进度',
            accent: actionable > 0 ? '#D97706' : '#64748B',
            onClick: () => go('my-resources'),
          },
        ];

    const missing = groups.some((g) => !g.usage) || tenants.some((t) => isNil(t.trinoConcurrency));
    const reasons = [
      ...new Set(
        [...groups.map((g) => g.usageError), ...tenants.map((t) => t.usageError)].filter((x): x is string => Boolean(x)),
      ),
    ];

    const notices = buildAttentionItems(groups, tenants, pools, scopedFullTenants, platformAdmin, reload);
    if (pending > 0 || deliveryPending > 0) {
      const msg =
        pending > 0 && deliveryPending > 0
          ? `有 ${fmtNum(pending)} 条申请待审批，另有 ${fmtNum(deliveryPending)} 条待运维交付`
          : pending > 0
            ? `有 ${fmtNum(pending)} 条资源与配额申请待审批`
            : `有 ${fmtNum(deliveryPending)} 条已批准独占/扩容申请待运维交付`;
      notices.unshift({
        level: 'warn',
        text: msg,
        action: {
          label: platformAdmin ? '去处理' : '查看申请',
          onClick: () => (platformAdmin ? go('changes', { tab: 'approvals' }) : go('my-resources')),
        },
      });
    }

    const sortedTenants = [...tenants].sort((a, b) => {
      const aPub = a.id === 'public' ? 1 : 0;
      const bPub = b.id === 'public' ? 1 : 0;
      if (aPub !== bPub) return aPub - bPub;
      return String(a.name).localeCompare(String(b.name), 'zh-CN');
    });
    const ovByTenant = new Map<string, number>();
    for (const o of overrides) {
      if (o.active === false || !o.tenant) continue;
      ovByTenant.set(o.tenant, (ovByTenant.get(o.tenant) || 0) + 1);
    }
    const defRgByTenant = new Map<string, OverviewGroup>();
    for (const g of groups) {
      if (g.isDefault) defRgByTenant.set(g.tenant, g);
    }

    const tenantColumns: Column<OverviewTenant>[] = [
      {
        label: '租户 / 编号',
        render: (t) => (
          <div>
            <div className="pill-row">
              {platformAdmin ? (
                <button type="button" className="name-link" onClick={() => go('tenants', { id: t.id })}>
                  {t.name}
                </button>
              ) : (
                <span className="strong">{t.name}</span>
              )}
              {t.id === 'public' ? <Tag>内置</Tag> : null}
            </div>
            {t.id === 'public' ? null : <Sub>{t.id}</Sub>}
          </div>
        ),
      },
      { label: 'VIP 等级', render: (t) => <VipPill tier={t.vipTier} /> },
      {
        label: '隔离状态',
        priority: 2,
        render: (t) => renderIsoPills(t, fullMap[t.id], platformAdmin ? fullTenants : undefined),
      },
      {
        label: '并发与今日用量',
        render: (t) => renderTenantWater(t, defRgByTenant.get(t.id)),
      },
      {
        label: '生效中提额',
        num: true,
        priority: 2,
        render: (t) => {
          const cnt = ovByTenant.get(t.id) || 0;
          return cnt > 0 ? <Pill kind="info">{`${cnt} 条`}</Pill> : <span className="muted">0</span>;
        },
      },
    ];

    const changeColumns: Column<ChangeEntry>[] = [
      { label: '时间', render: (e) => <span className="nowrap">{fmtDateTime(e.createdAt)}</span> },
      { label: '操作人', render: (e) => fmtOperator(e.operator) },
      {
        label: '操作',
        render: (e) => <Pill kind="muted">{`${label(ACTION_LABEL, e.action)} · ${label(TARGET_LABEL, e.targetType)}`}</Pill>,
      },
      {
        label: '对象',
        render: (e) =>
          e.targetId ? (
            <span className="code-ellipsis" title={e.targetId}>
              {e.targetId}
            </span>
          ) : (
            <span className="muted">—</span>
          ),
      },
    ];

    body = (
      <>
        <div className="refresh-slot">
          {refreshError ? (
            <Notice kind="error" detail={refreshError.message}>
              刷新没有成功，15 秒后自动重试。
            </Notice>
          ) : null}
        </div>
        {missing ? (
          <Notice detail={platformAdmin && reasons.length ? reasons.join('；') : undefined}>
            用量数据暂不可用，请确认查询网关已就绪。
          </Notice>
        ) : null}
        <KpiRow items={kpis} />
        <Card
          title="告警与待办"
          actions={
            platformAdmin ? (
              <Btn kind="text" onClick={() => go('changes', { tab: 'approvals' })}>
                审批与变更
              </Btn>
            ) : undefined
          }
        >
          {notices.length ? (
            <Attention items={notices} />
          ) : (
            <div className="pill-row">
              <Pill kind="ok">运行正常，暂无告警与待办</Pill>
            </div>
          )}
        </Card>
        {sortedTenants.length ? (
          <Card
            title={platformAdmin ? '租户一览' : '我的租户概览'}
            flush
            actions={
              platformAdmin ? (
                <Btn kind="text" onClick={() => go('tenants')}>
                  全部租户
                </Btn>
              ) : undefined
            }
          >
            <DataTable
              caption="租户一览"
              rows={sortedTenants}
              rowKey={(t) => t.id}
              columns={tenantColumns}
              actions={(t) => {
                const defRg = defRgByTenant.get(t.id);
                return (
                  <RowActions>
                    {platformAdmin ? (
                      <Btn kind="text" onClick={() => go('tenants', { id: t.id })}>
                        管理
                      </Btn>
                    ) : (
                      <Btn kind="text" onClick={() => go('my-resources')}>
                        资源与申请
                      </Btn>
                    )}
                    {defRg ? (
                      <Btn kind="text" onClick={() => go('usage', { rg: defRg.name })}>
                        用量
                      </Btn>
                    ) : null}
                  </RowActions>
                );
              }}
            />
          </Card>
        ) : null}
        <Card title="资源组实时水位" tipKey="concurrency" actions={<Legend />}>
          {groups.length ? (
            <Board
              caption="资源组水位"
              firstLabel="资源组"
              columns={[
                { label: '并发', tip: 'concurrency' },
                { label: '今天用量', tip: 'usageLimits' },
                { label: '近 7 天用量' },
              ]}
            >
              {groups.map((g) => renderGroupRow(g, overrides, platformAdmin, reload))}
            </Board>
          ) : (
            <EmptyState
              message="还没有资源组。"
              action={
                platformAdmin ? (
                  <Btn kind="primary" onClick={() => go('tenants')}>
                    前往租户管理
                  </Btn>
                ) : (
                  <Btn kind="primary" onClick={() => go('my-resources')}>
                    前往我的资源
                  </Btn>
                )
              }
            />
          )}
        </Card>
        {pools.length ? (
          <Card
            title="Spark Engine 实时并发"
            tipKey="sparkPool"
            actions={
              <Btn kind="text" onClick={() => go('resources', { tab: 'spark' })}>
                资源池管理
              </Btn>
            }
          >
            <Board
              caption="Spark Engine"
              firstLabel="Spark Engine"
              columns={[{ label: '实时并发' }, { label: '' }, { label: '' }]}
            >
              {pools.map((p) => (
                <BoardRow
                  key={p.name}
                  title={p.name}
                  labels={['并发']}
                  cells={[
                    <Gauge
                      key="pool"
                      title="全池"
                      used={p.concurrency}
                      limit={concLimit(p.maxConcurrency)}
                      fmt={fmtCount}
                    />,
                    null,
                    null,
                  ]}
                />
              ))}
            </Board>
          </Card>
        ) : null}
        {recentChanges.length ? (
          <Card
            title="最近变更"
            flush
            actions={
              <Btn kind="text" onClick={() => go('changes', { tab: 'changes' })}>
                查看全部
              </Btn>
            }
          >
            <DataTable
              caption="最近变更"
              rows={recentChanges.slice(0, 5)}
              rowKey={(e, idx) => e.id ?? idx}
              empty={<EmptyContent message="暂无变更记录。" />}
              columns={changeColumns}
            />
          </Card>
        ) : null}
        <p className="board-foot">
          <a href="#/accounts">{`${isNil(c.serviceAccounts) ? '—' : fmtNum(c.serviceAccounts)} 个服务账号`}</a>
          <a href="#/accounts">{`${isNil(c.activeTokens) ? '—' : fmtNum(c.activeTokens)} 个有效 Token`}</a>
          {platformAdmin ? (
            <a href="#/datasources">{`${isNil(c.dataSources) ? '—' : fmtNum(c.dataSources)} 个数据源`}</a>
          ) : null}
          <a href={platformAdmin ? (tenant ? hashFor('tenants', { id: tenant }) : '#/tenants') : '#/my-resources'}>
            {`${isNil(c.activeOverrides) ? '—' : fmtNum(c.activeOverrides)} 条生效中提额`}
          </a>
          <a href={`#/${platformAdmin ? 'changes?tab=approvals' : 'my-resources'}`}>
            {deliveryPending > 0
              ? `${fmtNum(pending)} 条待审 · ${fmtNum(deliveryPending)} 条待交付`
              : `${fmtNum(pending)} 条待审批申请`}
          </a>
          <a href="#/trino-routing">{`路由与分组：${label(ROUTING_MODE_LABEL, routingMode)}`}</a>
        </p>
      </>
    );
  }

  return (
    <PageLayout title="概览" crumbs={crumbsFor('overview')} actions={headerActions}>
      {body}
    </PageLayout>
  );
};

export default OverviewPage;
