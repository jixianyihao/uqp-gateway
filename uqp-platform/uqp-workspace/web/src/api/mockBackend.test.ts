import { describe, expect, it } from 'vitest';
import { MockWorkspaceBackend } from './mockBackend';

describe('MockWorkspaceBackend async contract and UQP guardrails', () => {
  const backend = new MockWorkspaceBackend();

  it('blocks write statements when readOnly mode is enabled', async () => {
    const out = await backend.executeQuery({
      sql: 'CREATE TABLE tmp_test AS SELECT 1 AS id',
      tenantId: 'public',
      engine: 'TRINO',
      readOnly: true,
      delayMs: 0,
    });
    expect(out.results).toHaveLength(0);
    expect(out.error?.code).toBe('READ_ONLY_MODE');
  });

  it('rejects multi-statement scripts on non-Trino engines', async () => {
    const out = await backend.executeQuery({
      sql: 'SELECT 1 AS a; SELECT 2 AS b;',
      tenantId: 'public',
      engine: 'MYSQL',
      delayMs: 0,
    });
    expect(out.results).toHaveLength(0);
    expect(out.error?.code).toBe('MULTI_STATEMENT');
  });

  it('preserves earlier successful results when a later statement in a multi-statement Trino script fails', async () => {
    const out = await backend.executeQuery({
      sql: 'SELECT 1 AS ok_col; SELECT * FROM samples.tpch.table_does_not_exist;',
      tenantId: 'public',
      engine: 'TRINO',
      delayMs: 0,
    });
    expect(out.results).toHaveLength(1);
    expect(out.results[0].rows).toEqual([[1]]);
    expect(out.error).toBeDefined();
    expect(out.error?.statementIndex).toBe(1);
  });

  it('serves catalogs, table preview, search, completion, and quota summary asynchronously', async () => {
    const catalogs = await backend.getCatalogs('flagship');
    expect(catalogs.length).toBeGreaterThan(0);

    const table = await backend.findTable('flagship', 'samples', 'tpch', 'orders');
    expect(table?.name).toBe('orders');

    const preview = await backend.previewTable('flagship', 'samples', 'tpch', 'orders', 5);
    expect(preview?.rows.length).toBe(5);

    const hits = await backend.searchCatalog('flagship', 'orders', 10);
    expect(hits.some((h) => h.name === 'orders')).toBe(true);

    const quota = await backend.getQuotaSummary('flagship');
    expect(quota.tenantId).toBe('flagship');
    expect(quota.dedicatedGateway).toBe(true);
  });
});
