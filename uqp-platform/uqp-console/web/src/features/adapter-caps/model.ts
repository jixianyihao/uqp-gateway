import { api, ApiError } from '../../api/client';

export type AdapterKind = 'DB' | 'SPARK';

export interface AdapterCap {
  adapterGroup: string;
  dataSource: string;
  maxConcurrencyPerInstance: number;
}

interface AdapterGroup {
  name: string;
  kind?: string;
  entry?: string;
}

interface DataSource {
  cid: string | number;
  name: string;
  engine: string;
  adapterGroupAnalytic?: string | null;
  adapterGroupServing?: string | null;
}

export interface CapData {
  caps: AdapterCap[];
  groups: AdapterGroup[];
  datasources: DataSource[];
}

/** 在线 Spark 仅可选择显式绑定的数据源，分析 Spark 也允许未限定分析组的数据源。 */
export function capTargets(group: AdapterGroup | undefined, datasources: DataSource[]): DataSource[] {
  if (!group) return [];
  if (String(group.kind).toUpperCase() === 'SPARK') {
    const sparkDs = datasources.filter((d) => String(d.engine).toUpperCase() === 'SPARK');
    if (String(group.entry || '').toLowerCase() === 'serving') {
      return sparkDs.filter((d) => d.adapterGroupServing === group.name);
    }
    return sparkDs.filter((d) => !d.adapterGroupAnalytic || d.adapterGroupAnalytic === group.name);
  }
  return datasources.filter((d) => d.adapterGroupAnalytic === group.name || d.adapterGroupServing === group.name);
}

export async function loadAdapterCaps(kind: AdapterKind): Promise<CapData> {
  const [limits, adapters, sources] = await Promise.all([
    api.get<{ adapterCaps: AdapterCap[] }>('/api/v1/adapter-caps'),
    api.get<{ adapterGroups: AdapterGroup[] }>('/api/v1/adapter-groups'),
    api.get<{ datasources: DataSource[] }>('/api/v1/datasources').catch((error) => {
      // 数据源名称不可用时仍显示编号。会话失效由请求层处理，不能继续展示结果。
      if (error instanceof ApiError && error.handled) throw error;
      return null;
    }),
  ]);
  const allGroups = adapters.adapterGroups || [];
  const groups = allGroups.filter((group) => (group.kind || 'DB').toUpperCase() === kind);
  const names = new Set(groups.map((group) => group.name));
  const allNames = new Set(allGroups.map((group) => group.name));

  // 兼容旧配置。已删除 Proxy 组的上限只在 DB 页列出，管理员仍可清理。
  const caps = (limits.adapterCaps || []).filter(
    (cap) => names.has(cap.adapterGroup) || (kind === 'DB' && !allNames.has(cap.adapterGroup)),
  );
  return { caps, groups, datasources: sources?.datasources || [] };
}
