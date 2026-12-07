// 资源隔离的单一真相源（概览 / 租户管理 / 我的资源共用）。
// 默认聚焦 4 个核心维度（查询网关 / Trino Engine / Spark Engine / DB Proxy）；
// 独立在线入口维度（gatewayServing / dbServing）仅在高级选项中按需展开。
// 仅支持「共享（SHARED）」与「独占（DEDICATED）」两种运行态模式；
// 对已声明独占但尚未交付独立物理资源的维度诚实展示为「独占 · 待交付」。

export type IsoDimKey =
  | 'gatewayAnalytic'
  | 'gatewayServing'
  | 'trino'
  | 'spark'
  | 'dbAnalytic'
  | 'dbServing';

export type IsoDimKind = 'gateway' | 'engine' | 'db';

export interface IsoDimDef {
  readonly key: IsoDimKey;
  readonly label: string;
  readonly shortLabel: string;
  readonly kind: IsoDimKind;
  readonly entry?: 'analytic' | 'serving';
}

export const CORE_ISO_DIMS: ReadonlyArray<IsoDimDef> = [
  { key: 'gatewayAnalytic', label: '查询网关', shortLabel: '网关', kind: 'gateway', entry: 'analytic' },
  { key: 'trino', label: 'Trino Engine', shortLabel: 'Trino', kind: 'engine' },
  { key: 'spark', label: 'Spark Engine', shortLabel: 'Spark', kind: 'engine' },
  { key: 'dbAnalytic', label: 'DB Proxy', shortLabel: 'DB', kind: 'db', entry: 'analytic' },
] as const;

export const SERVING_ISO_DIMS: ReadonlyArray<IsoDimDef> = [
  { key: 'gatewayServing', label: '在线网关', shortLabel: '在线网关', kind: 'gateway', entry: 'serving' },
  { key: 'dbServing', label: '在线 DB Proxy', shortLabel: '在线 DB', kind: 'db', entry: 'serving' },
] as const;

export const ISO_DIMS: ReadonlyArray<IsoDimDef> = [...CORE_ISO_DIMS, ...SERVING_ISO_DIMS] as const;

export const ISO_MODE_OPTIONS = [
  { value: 'SHARED', label: '共享' },
  { value: 'DEDICATED', label: '独占' },
] as const;

export type SelectableIsoMode = (typeof ISO_MODE_OPTIONS)[number]['value'];

export function normalizeSelectableIsoMode(mode?: string | null): SelectableIsoMode {
  return String(mode || '').toUpperCase() === 'DEDICATED' ? 'DEDICATED' : 'SHARED';
}

export interface DedicatedGatewayInfo {
  mode: 'analytic' | 'serving';
  gatewayName?: string | null;
  endpointUrl: string;
  deliveryRef?: string | null;
  updatedBy?: string | null;
  updatedAt?: string | null;
}

export interface AdapterLike {
  name: string;
  kind?: string | null;
  entry?: string | null;
  ownerTenant?: string | null;
  sparkPool?: string | null;
}

export interface TenantLike {
  id: string;
  isolation?: Record<string, string> | null;
  trinoGroups?: string[] | null;
  sparkPools?: string[] | null;
  dedicatedAdapters?: AdapterLike[] | null;
  dedicatedGateways?: Partial<Record<'analytic' | 'serving', DedicatedGatewayInfo>> | null;
}

export type IsolationStatus = 'shared' | 'dedicated_live' | 'dedicated_pending';
export type IsolationPillKind = 'muted' | 'ded' | 'warn';

export interface IsolationRow {
  key: IsoDimKey;
  label: string;
  shortLabel: string;
  kind: IsoDimKind;
  entry?: 'analytic' | 'serving';
  rawMode: string;
  status: IsolationStatus;
  statusLabel: '共享' | '独占 · 已交付' | '独占 · 待交付';
  pillKind: IsolationPillKind;
  targetText: string;
  gateway?: DedicatedGatewayInfo | null;
  legacyElastic?: boolean;
}

export interface ComputeIsolationOptions {
  adapters?: AdapterLike[];
  allTenants?: TenantLike[];
  includeServing?: boolean;
}

export interface IsolationPillItem {
  key: IsoDimKey;
  text: string;
  fullText: string;
  kind: 'ded' | 'warn';
}

export interface IsolationPillSummary {
  items: IsolationPillItem[];
  restCount: number;
  title: string;
}

function resolveOwnedAdapters(tenant: TenantLike, adapters?: AdapterLike[]): AdapterLike[] {
  if (adapters && adapters.length > 0) {
    return adapters.filter((a) => (a.ownerTenant !== undefined ? a.ownerTenant === tenant.id : true));
  }
  return tenant.dedicatedAdapters || [];
}

function computeRowsForDims(
  dims: ReadonlyArray<IsoDimDef>,
  tenant: TenantLike,
  opts?: ComputeIsolationOptions,
): IsolationRow[] {
  const isoMap = tenant.isolation || {};
  const ownedAdapters = resolveOwnedAdapters(tenant, opts?.adapters);
  const allTenants = opts?.allTenants;

  return dims.map((dim): IsolationRow => {
    const rawMode = String(isoMap[dim.key] || 'SHARED').toUpperCase();
    const legacyElastic = rawMode === 'VIP_ELASTIC';

    if (dim.key === 'gatewayAnalytic' || dim.key === 'gatewayServing') {
      const entry = dim.entry!;
      const gw = tenant.dedicatedGateways?.[entry] || null;
      if (gw) {
        return {
          ...dim,
          rawMode,
          status: 'dedicated_live',
          statusLabel: '独占 · 已交付',
          pillKind: 'ded',
          targetText: `已交付：${gw.endpointUrl}${gw.gatewayName ? `（${gw.gatewayName}）` : ''}`,
          gateway: gw,
          legacyElastic,
        };
      }
      if (rawMode === 'DEDICATED') {
        return {
          ...dim,
          rawMode,
          status: 'dedicated_pending',
          statusLabel: '独占 · 待交付',
          pillKind: 'warn',
          targetText: entry === 'analytic' ? '待交付独占查询网关' : '待交付独占在线网关',
          gateway: null,
          legacyElastic,
        };
      }
      return {
        ...dim,
        rawMode,
        status: 'shared',
        statusLabel: '共享',
        pillKind: 'muted',
        targetText: '共享',
        gateway: null,
        legacyElastic,
      };
    }

    if (dim.key === 'trino') {
      const groups = (tenant.trinoGroups || []).filter(Boolean);
      if (rawMode === 'DEDICATED') {
        if (allTenants !== undefined) {
          const otherGroups = new Set<string>();
          for (const other of allTenants) {
            if (other.id === tenant.id) continue;
            for (const g of other.trinoGroups || []) {
              if (g) otherGroups.add(g);
            }
          }
          const exclusiveGroups = groups.filter((g) => !otherGroups.has(g));
          if (exclusiveGroups.length > 0) {
            return {
              ...dim,
              rawMode,
              status: 'dedicated_live',
              statusLabel: '独占 · 已交付',
              pillKind: 'ded',
              targetText: `独占 Trino 路由组 ${exclusiveGroups.join('、')}`,
              legacyElastic,
            };
          }
          return {
            ...dim,
            rawMode,
            status: 'dedicated_pending',
            statusLabel: '独占 · 待交付',
            pillKind: 'warn',
            targetText: groups.length
              ? `当前 Trino 路由组 ${groups.join('、')} 仍为共享（待分配独立路由组）`
              : '待分配独立 Trino 路由组',
            legacyElastic,
          };
        }
        if (groups.length && groups.every((g) => g === 'adhoc')) {
          return {
            ...dim,
            rawMode,
            status: 'dedicated_pending',
            statusLabel: '独占 · 待交付',
            pillKind: 'warn',
            targetText: '当前 Trino 路由组 adhoc 为共享（待分配独立路由组）',
            legacyElastic,
          };
        }
        if (groups.length) {
          return {
            ...dim,
            rawMode,
            status: 'dedicated_live',
            statusLabel: '独占 · 已交付',
            pillKind: 'ded',
            targetText: `Trino 路由组 ${groups.join('、')}`,
            legacyElastic,
          };
        }
        return {
          ...dim,
          rawMode,
          status: 'dedicated_pending',
          statusLabel: '独占 · 待交付',
          pillKind: 'warn',
          targetText: '待分配独立 Trino 路由组',
          legacyElastic,
        };
      }
      return {
        ...dim,
        rawMode,
        status: 'shared',
        statusLabel: '共享',
        pillKind: 'muted',
        targetText: groups.length ? `Trino 路由组 ${groups.join('、')}` : '未配置',
        legacyElastic,
      };
    }

    if (dim.key === 'spark') {
      const pools = (tenant.sparkPools || []).filter(Boolean);
      const sparkProxies = ownedAdapters.filter((a) => String(a.kind || '').toUpperCase() === 'SPARK');
      if (sparkProxies.length > 0) {
        return {
          ...dim,
          rawMode,
          status: 'dedicated_live',
          statusLabel: '独占 · 已交付',
          pillKind: 'ded',
          targetText: `${pools.length ? `Spark Engine ${pools.join('、')} · ` : ''}独占 Spark Proxy：${sparkProxies
            .map((a) => a.name)
            .join('、')}`,
          legacyElastic,
        };
      }
      if (rawMode === 'DEDICATED') {
        return {
          ...dim,
          rawMode,
          status: 'dedicated_pending',
          statusLabel: '独占 · 待交付',
          pillKind: 'warn',
          targetText: pools.length
            ? `Spark Engine ${pools.join('、')}（待交付独占 Spark Proxy）`
            : '待交付独占 Spark Engine',
          legacyElastic,
        };
      }
      return {
        ...dim,
        rawMode,
        status: 'shared',
        statusLabel: '共享',
        pillKind: 'muted',
        targetText: pools.length ? `Spark Engine ${pools.join('、')}` : '未配置',
        legacyElastic,
      };
    }

    const entry = dim.entry!;
    const match = ownedAdapters.filter(
      (a) =>
        String(a.kind || 'DB').toUpperCase() === 'DB' &&
        String(a.entry || 'analytic').toLowerCase() === entry,
    );
    if (match.length > 0) {
      return {
        ...dim,
        rawMode,
        status: 'dedicated_live',
        statusLabel: '独占 · 已交付',
        pillKind: 'ded',
        targetText: `独占 DB Proxy：${match.map((a) => a.name).join('、')}`,
        legacyElastic,
      };
    }
    if (rawMode === 'DEDICATED') {
      return {
        ...dim,
        rawMode,
        status: 'dedicated_pending',
        statusLabel: '独占 · 待交付',
        pillKind: 'warn',
        targetText: '待交付独占 DB Proxy',
        legacyElastic,
      };
    }
    return {
      ...dim,
      rawMode,
      status: 'shared',
      statusLabel: '共享',
      pillKind: 'muted',
      targetText: '共享',
      legacyElastic,
    };
  });
}

export function computeIsolationRows(tenant: TenantLike, opts?: ComputeIsolationOptions): IsolationRow[] {
  return computeRowsForDims(opts?.includeServing ? ISO_DIMS : CORE_ISO_DIMS, tenant, opts);
}

export function computeServingIsolationRows(tenant: TenantLike, opts?: ComputeIsolationOptions): IsolationRow[] {
  return computeRowsForDims(SERVING_ISO_DIMS, tenant, opts);
}

export function summarizeIsolationPills(
  tenant: TenantLike,
  opts?: ComputeIsolationOptions & { max?: number },
): IsolationPillSummary {
  const rows = computeIsolationRows(tenant, opts);
  const all: IsolationPillItem[] = rows
    .filter((r) => r.status === 'dedicated_live' || r.status === 'dedicated_pending')
    .map((r) => ({
      key: r.key,
      text: r.status === 'dedicated_live' ? `${r.shortLabel} · 独占` : `${r.shortLabel} · 待交付`,
      fullText: `${r.label} · ${r.statusLabel}`,
      kind: r.status === 'dedicated_live' ? 'ded' : 'warn',
    }));
  const limit = opts?.max ?? 3;
  const items = all.slice(0, limit);
  return {
    items,
    restCount: Math.max(0, all.length - items.length),
    title: all.map((it) => it.fullText).join('、'),
  };
}
