import { api, ApiError } from '../api/client';
import { tenantName } from '../store/appStore';

export interface Catalog {
  name: string;
  permissionName?: string;
}

export interface Datasource {
  cid: string;
  name: string;
  engine: string;
  status?: string;
  catalogs?: Catalog[];
  authorizedTenants?: string[];
  updatedAt?: string;
}

interface Draft {
  cid: string;
  name: string;
  status: string;
  catalogs: Catalog[];
}

const path = '/api/v1/datasources';

export async function getSources(): Promise<Datasource[]> {
  const data = await api.get(path);
  if (!Array.isArray(data.datasources)) throw new ApiError(502, 'INVALID_DATASOURCES', '未读取到数据源目录，请刷新。');
  return data.datasources;
}

export function sourceStatus(d: Datasource): 'on' | 'off' | 'unknown' {
  if (d.status === 'ACTIVE') return 'on';
  if (d.status === 'INACTIVE' || d.status === 'DISABLED') return 'off';
  return 'unknown';
}

export function visibleTenants(d: Datasource): string {
  if (!Array.isArray(d.authorizedTenants)) return '';
  if (!d.authorizedTenants.length) return '全部租户';
  return d.authorizedTenants
    .map((id) => {
      const name = tenantName(id);
      return name === id ? id : `${name}（${id}）`;
    })
    .join('、');
}

export function matchesSource(d: Datasource, keyword: string, platformAdmin: boolean): boolean {
  const term = keyword.trim().toLowerCase();
  if (!term) return true;
  return [
    d.name,
    d.cid,
    ...(d.catalogs || []).map((c) => `${c.name} ${c.permissionName || ''}`),
    platformAdmin ? visibleTenants(d) : '',
  ].some((text) => text.toLowerCase().includes(term));
}

function validStatus(status?: string): boolean {
  return status === 'ACTIVE' || status === 'INACTIVE';
}

export function editableSource(d: Datasource): boolean {
  return d.engine === 'TRINO' && validStatus(d.status);
}

export async function saveTrinoSource(original: Datasource | null, draft: Draft): Promise<void> {
  if ((original && !editableSource(original)) || !validStatus(draft.status)) {
    throw new ApiError(409, 'DATASOURCE_READ_ONLY', '历史登记仅供核对，请刷新数据源列表。');
  }
  // POST 与 PUT 都按 CID 更新现有记录。提交前重新查验，避免旧列表覆盖已变更的登记。
  const cid = original ? original.cid : draft.cid.trim();
  const current = (await getSources()).find((d) => d.cid === cid);
  if (!original && current) throw new ApiError(409, 'CID_EXISTS', '该编号已登记，请刷新列表。', 'cid');
  if (
    original &&
    (!current ||
      !editableSource(current) ||
      current.status !== original.status ||
      current.updatedAt !== original.updatedAt)
  ) {
    throw new ApiError(409, 'DATASOURCE_CHANGED', '数据源已变更，请刷新后重新编辑。');
  }
  // 旧接口对省略字段做合并。仅提交当前表单可编辑的值，保留历史连接、授权租户和凭据。
  const body = {
    cid,
    name: draft.name.trim(),
    status: draft.status,
    catalogs: draft.catalogs
      .map((c) => ({ name: c.name.trim(), permissionName: c.permissionName?.trim() || c.name.trim() }))
      .filter((c) => c.name),
  };
  if (original) await api.put(path, body);
  else await api.post(path, { ...body, engine: 'TRINO' });
}
