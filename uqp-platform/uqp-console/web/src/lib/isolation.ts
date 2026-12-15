// 查询网关和两类计算资源分别配置。Spark 由 Workspace 独立提交。
export type IsoDimKey = 'gatewayAnalytic' | 'trino' | 'spark';
export type IsoDimKind = 'gateway' | 'engine';

export interface IsoDimDef {
  readonly key: IsoDimKey;
  readonly label: string;
  readonly shortLabel: string;
  readonly kind: IsoDimKind;
  readonly entry?: 'analytic';
}

export const CORE_ISO_DIMS: ReadonlyArray<IsoDimDef> = [
  { key: 'gatewayAnalytic', label: '查询网关', shortLabel: '网关', kind: 'gateway', entry: 'analytic' },
  { key: 'trino', label: 'Trino Engine', shortLabel: 'Trino', kind: 'engine' },
  { key: 'spark', label: 'Spark Engine', shortLabel: 'Spark', kind: 'engine' },
] as const;

export const ISO_MODE_OPTIONS = [
  { value: 'SHARED', label: '共享' },
  { value: 'DEDICATED', label: '独占' },
] as const;

export type SelectableIsoMode = (typeof ISO_MODE_OPTIONS)[number]['value'];

export function normalizeSelectableIsoMode(mode?: string | null): SelectableIsoMode {
  return String(mode || '').toUpperCase() === 'DEDICATED' ? 'DEDICATED' : 'SHARED';
}

// 后端合并变更的维度。编辑时保留不可见的配置及没有主动修改的历史模式。
export function isolationPatch(
  values: Record<string, string>,
  previous?: Record<string, string>,
): Partial<Record<IsoDimKey, SelectableIsoMode>> {
  const patch: Partial<Record<IsoDimKey, SelectableIsoMode>> = {};
  for (const { key } of CORE_ISO_DIMS) {
    const mode = normalizeSelectableIsoMode(values[key]);
    if (!previous || mode !== normalizeSelectableIsoMode(previous[key])) patch[key] = mode;
  }
  return patch;
}

export interface DedicatedGatewayInfo {
  mode: 'analytic';
  gatewayName?: string | null;
  endpointUrl: string;
  deliveryRef?: string | null;
  updatedBy?: string | null;
  updatedAt?: string | null;
}

export interface TenantLike {
  id: string;
  isolation?: Record<string, string> | null;
  trinoGroups?: string[] | null;
  sparkPools?: string[] | null;
  dedicatedGateways?: { analytic?: DedicatedGatewayInfo } | null;
}

export type IsolationStatus = 'shared' | 'dedicated_live' | 'dedicated_pending' | 'dedicated_unverified';
export type IsolationPillKind = 'muted' | 'ded' | 'warn';

export interface IsolationRow {
  key: IsoDimKey;
  label: string;
  shortLabel: string;
  kind: IsoDimKind;
  entry?: 'analytic';
  rawMode: string;
  status: IsolationStatus;
  statusLabel: '共享' | '独占 · 已交付' | '独占 · 待交付' | '独占 · 待核实';
  pillKind: IsolationPillKind;
  targetText: string;
  gateway?: DedicatedGatewayInfo | null;
  legacyElastic?: boolean;
}

export interface ComputeIsolationOptions {
  allTenants?: TenantLike[];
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

export function computeIsolationRows(tenant: TenantLike, opts?: ComputeIsolationOptions): IsolationRow[] {
  const isoMap = tenant.isolation || {};
  const allTenants = opts?.allTenants ?? [];

  return CORE_ISO_DIMS.map((dim): IsolationRow => {
    const rawMode = String(isoMap[dim.key] || 'SHARED').toUpperCase();
    const legacyElastic = rawMode === 'VIP_ELASTIC';

    if (dim.key === 'gatewayAnalytic') {
      const gw = tenant.dedicatedGateways?.analytic;
      if (gw?.endpointUrl) {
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
          targetText: '待交付独占查询网关',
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

    // 只核对资源分配关系，不能由池名或其他历史绑定推断物理集群已隔离。
    const field = dim.key === 'trino' ? 'trinoGroups' : 'sparkPools';
    const label = dim.key === 'trino' ? 'Trino 路由组' : 'Spark 资源池';
    const targets = (tenant[field] || []).filter(Boolean);
    const assigned = targets.length ? `${label} ${targets.join('、')}` : '未配置';
    if (rawMode !== 'DEDICATED') {
      return {
        ...dim,
        rawMode,
        status: 'shared',
        statusLabel: '共享',
        pillKind: 'muted',
        targetText: assigned,
        legacyElastic,
      };
    }

    const canCompare = allTenants.some((t) => t.id === tenant.id);
    if (canCompare) {
      const shared = new Set(allTenants.filter((t) => t.id !== tenant.id).flatMap((t) => t[field] || []));
      const exclusive = targets.filter((target) => !shared.has(target));
      if (exclusive.length) {
        return {
          ...dim,
          rawMode,
          status: 'dedicated_live',
          statusLabel: '独占 · 已交付',
          pillKind: 'ded',
          targetText: `独占${label} ${exclusive.join('、')}`,
          legacyElastic,
        };
      }
    }
    const unverified = targets.length > 0 && !canCompare;
    return {
      ...dim,
      rawMode,
      status: unverified ? 'dedicated_unverified' : 'dedicated_pending',
      statusLabel: unverified ? '独占 · 待核实' : '独占 · 待交付',
      pillKind: 'warn',
      targetText: !targets.length
        ? `待分配独立${label}`
        : `${assigned}（${canCompare ? '仍与其他租户共享' : '待核实独占分配'}）`,
      legacyElastic,
    };
  });
}

export function summarizeIsolationPills(
  tenant: TenantLike,
  opts?: ComputeIsolationOptions & { max?: number },
): IsolationPillSummary {
  const rows = computeIsolationRows(tenant, opts);
  const all: IsolationPillItem[] = rows
    .filter((r) => r.status !== 'shared')
    .map((r) => ({
      key: r.key,
      text: `${r.shortLabel} · ${r.status === 'dedicated_live' ? '独占' : r.status === 'dedicated_unverified' ? '待核实' : '待交付'}`,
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
