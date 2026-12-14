import { beforeEach, describe, expect, it } from 'vitest';
import { detectParameters, useAppStore } from './appStore';

describe('appStore regressions', () => {
  beforeEach(() => {
    useAppStore.setState({
      history: [],
    });
  });

  it('detectParameters ignores comments, string literals, and :: casts', () => {
    const sql = `
      -- :ignored_comment {{also_ignored}}
      SELECT ':not_a_param', c_custkey::int, '{{str_ignored}}'
      FROM samples.tpch.customer
      WHERE c_mktsegment = :segment AND c_custkey = {{cust_id}}
    `;
    expect(detectParameters(sql)).toEqual(['segment', 'cust_id']);
  });

  it('records the actual executed SQL in query history rather than stale tab state', async () => {
    const store = useAppStore.getState();
    const tab = store.tabs[0];
    const selectedSql = 'SELECT 1 AS ping';
    store.updateTab(tab.id, { sql: 'SELECT 999 AS full_buffer' });

    await useAppStore.getState().runTab(tab.id, { sql: selectedSql });

    const latest = useAppStore.getState();
    expect(latest.history[0]?.sql).toBe(selectedSql);
    expect(latest.history[0]?.status).toBe('success');
  });

  it('recovers tab phase on regex error without sticking in running', async () => {
    const tab = useAppStore.getState().tabs[0];
    await useAppStore.getState().runTab(tab.id, { sql: "SELECT regexp_extract('abc', '[bad')" });
    const updated = useAppStore.getState().tabs.find((t) => t.id === tab.id);
    expect(updated?.run.phase).toBe('error');
    expect(updated?.run.error?.code).toBe('INVALID_REGEX');
  });

  it('deleteFile detaches open tabs and clears recents; duplicateQuery creates matching file', () => {
    const store = useAppStore.getState();
    const original = store.queries[0];
    const copy = store.duplicateQuery(original.id);
    expect(copy).not.toBeNull();
    if (!copy) return;

    const copyFile = useAppStore.getState().files.find((f) => f.queryId === copy.id);
    expect(copyFile).toBeDefined();

    store.openQueryInTab(copy.id);
    const openTab = useAppStore.getState().tabs.find((t) => t.queryId === copy.id);
    expect(openTab).toBeDefined();

    useAppStore.getState().deleteFile(copyFile!.id);
    const after = useAppStore.getState();
    expect(after.queries.some((q) => q.id === copy.id)).toBe(false);
    expect(after.tabs.some((t) => t.queryId === copy.id)).toBe(false);
    expect(after.recents.some((r) => r.kind === 'query' && r.refId === copy.id)).toBe(false);
  });
});
