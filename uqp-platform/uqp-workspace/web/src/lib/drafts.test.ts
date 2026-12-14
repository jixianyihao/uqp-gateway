import { describe, expect, it } from 'vitest';
import {
  clearTabsDraft,
  draftStorageKey,
  hasUnsavedTabChanges,
  loadTabsDraft,
  saveTabsDraft,
} from './drafts';
import type { EditorTab } from '../store/types';

function createMemoryStorage(): Storage {
  const data = new Map<string, string>();
  return {
    get length() {
      return data.size;
    },
    clear: () => data.clear(),
    getItem: (k: string) => data.get(k) ?? null,
    key: (i: number) => [...data.keys()][i] ?? null,
    removeItem: (k: string) => {
      data.delete(k);
    },
    setItem: (k: string, v: string) => {
      data.set(k, v);
    },
  };
}

function makeFakeTab(overrides: Partial<EditorTab> = {}): EditorTab {
  return {
    id: 'tab-1',
    title: '草稿查询',
    queryId: null,
    sql: 'SELECT 1',
    savedSql: 'SELECT 1',
    catalog: 'samples',
    schema: 'tpch',
    warehouseId: 'wh-trino-prod',
    readOnly: true,
    limit: 1000,
    parameters: [],
    run: {
      phase: 'idle',
      startedAt: null,
      durationMs: null,
      results: [],
      activeResult: 0,
      error: null,
      view: 'grid',
      chart: { type: 'bar', x: null, y: [], group: null },
      selectedRow: null,
      sort: null,
      executedSql: '',
    },
    versions: [],
    pinned: false,
    createdAt: '2026-04-15T00:00:00.000Z',
    ...overrides,
  };
}

describe('tenant + account isolated draft persistence', () => {
  it('isolates saved drafts by tenantId and account', () => {
    const prevWindow = globalThis.window;
    const storage = createMemoryStorage();
    (globalThis as unknown as { window: { localStorage: Storage } }).window = { localStorage: storage };
    try {
      expect(draftStorageKey('flagship', 'alice')).toBe('uqp_drafts:flagship:alice');

      const t1 = makeFakeTab({ id: 'tab-pub', sql: 'SELECT * FROM pub_tbl', savedSql: '' });
      const t2 = makeFakeTab({ id: 'tab-vip', sql: 'SELECT * FROM vip_tbl', savedSql: '' });

      saveTabsDraft('public', 'alice', [t1], 'tab-pub');
      saveTabsDraft('flagship', 'alice', [t2], 'tab-vip');

      const restoredPub = loadTabsDraft('public', 'alice');
      const restoredVip = loadTabsDraft('flagship', 'alice');
      expect(restoredPub?.tabs[0].sql).toBe('SELECT * FROM pub_tbl');
      expect(restoredVip?.tabs[0].sql).toBe('SELECT * FROM vip_tbl');
      expect(loadTabsDraft('iot', 'alice')).toBeNull();

      clearTabsDraft('public', 'alice');
      expect(loadTabsDraft('public', 'alice')).toBeNull();
      expect(loadTabsDraft('flagship', 'alice')?.tabs[0].sql).toBe('SELECT * FROM vip_tbl');
    } finally {
      (globalThis as unknown as { window: typeof prevWindow }).window = prevWindow;
    }
  });

  it('detects unsaved SQL modifications across tabs', () => {
    expect(hasUnsavedTabChanges([makeFakeTab({ sql: 'SELECT 1', savedSql: 'SELECT 1' })])).toBe(false);
    expect(hasUnsavedTabChanges([makeFakeTab({ sql: 'SELECT 2', savedSql: 'SELECT 1' })])).toBe(true);
  });
});
