import type { EditorTab, QueryParameter } from '../store/types';

export interface PersistedTabDraft {
  id: string;
  title: string;
  queryId: string | null;
  sql: string;
  savedSql: string;
  catalog: string;
  schema: string;
  warehouseId: string | null;
  source?: EditorTab['source'];
  readOnly: boolean;
  limit: number;
  parameters: QueryParameter[];
  pinned: boolean;
  createdAt: string;
}

export interface PersistedDraftEnvelope {
  version: 1;
  savedAt: string;
  activeTabId: string | null;
  tabs: PersistedTabDraft[];
}

export function draftStorageKey(tenantId: string, account: string): string {
  return `uqp_drafts:${tenantId}:${account}`;
}

export function serializeTabsDraft(tabs: EditorTab[], activeTabId: string | null): PersistedDraftEnvelope {
  return {
    version: 1,
    savedAt: new Date().toISOString(),
    activeTabId,
    tabs: tabs.map((tab) => ({
      id: tab.id,
      title: tab.title,
      queryId: tab.queryId,
      sql: tab.sql,
      savedSql: tab.savedSql,
      catalog: tab.catalog,
      schema: tab.schema,
      warehouseId: tab.warehouseId,
      source: tab.source,
      readOnly: tab.readOnly,
      limit: tab.limit,
      parameters: tab.parameters,
      pinned: tab.pinned,
      createdAt: tab.createdAt,
    })),
  };
}

export function saveTabsDraft(tenantId: string, account: string, tabs: EditorTab[], activeTabId: string | null): void {
  if (typeof window === 'undefined' || !window.localStorage) return;
  try {
    const key = draftStorageKey(tenantId, account);
    window.localStorage.setItem(key, JSON.stringify(serializeTabsDraft(tabs, activeTabId)));
  } catch {
    /* 存储配额满或隐私模式下静默降级 */
  }
}

export function loadTabsDraft(tenantId: string, account: string): PersistedDraftEnvelope | null {
  if (typeof window === 'undefined' || !window.localStorage) return null;
  try {
    const raw = window.localStorage.getItem(draftStorageKey(tenantId, account));
    if (!raw) return null;
    const parsed: unknown = JSON.parse(raw);
    if (!parsed || typeof parsed !== 'object') return null;
    const env = parsed as Partial<PersistedDraftEnvelope>;
    if (env.version !== 1 || !Array.isArray(env.tabs) || env.tabs.length === 0) return null;
    return env as PersistedDraftEnvelope;
  } catch {
    return null;
  }
}

export function clearTabsDraft(tenantId: string, account: string): void {
  if (typeof window === 'undefined' || !window.localStorage) return;
  try {
    window.localStorage.removeItem(draftStorageKey(tenantId, account));
  } catch {
    /* ignore */
  }
}

export function hasUnsavedTabChanges(tabs: ReadonlyArray<Pick<EditorTab, 'sql' | 'savedSql'>>): boolean {
  return tabs.some((tab) => tab.sql !== tab.savedSql);
}
