import type { ColumnType, QueryResult } from '../WorkspaceBackend';
import { WorkspaceHttpError } from '../httpBackend';

export const enc = encodeURIComponent;

export async function lhRequest<T>(
  method: 'GET' | 'POST' | 'PUT' | 'DELETE',
  path: string,
  body?: unknown,
): Promise<T> {
  const headers: Record<string, string> = { Accept: 'application/json' };
  const init: RequestInit = { method, headers, credentials: 'same-origin', cache: 'no-store' };
  if (body !== undefined) {
    headers['Content-Type'] = 'application/json';
    init.body = JSON.stringify(body);
  }
  const resp = await fetch(path, init);
  const text = await resp.text();
  let parsed: Record<string, unknown> | null = null;
  if (text) {
    try {
      parsed = JSON.parse(text) as Record<string, unknown>;
    } catch {
      parsed = null;
    }
  }
  if (!resp.ok) {
    const code = typeof parsed?.code === 'string' ? parsed.code : `HTTP_${resp.status}`;
    const msg = typeof parsed?.message === 'string' ? parsed.message : `请求失败（HTTP ${resp.status}）`;
    throw new WorkspaceHttpError(resp.status, code, msg, parsed);
  }
  return (parsed ?? {}) as T;
}

export interface CompactQueryResult {
  columns: Array<{ name: string; type: ColumnType | string }>;
  rows: unknown[][];
  rowCount: number;
  truncated?: boolean;
  durationMs?: number;
}

export function toQueryResult(r: CompactQueryResult | null | undefined, statementText = ''): QueryResult | null {
  if (!r || !Array.isArray(r.columns)) return null;
  return {
    columns: r.columns.map((c) => ({ name: c.name, type: (c.type as ColumnType) || 'string' })),
    rows: Array.isArray(r.rows) ? r.rows : [],
    rowCount: Number(r.rowCount ?? r.rows?.length ?? 0),
    truncated: Boolean(r.truncated),
    durationMs: Number(r.durationMs ?? 0),
    statementIndex: 0,
    statementText,
  };
}
