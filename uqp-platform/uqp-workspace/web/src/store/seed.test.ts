import { describe, expect, it } from 'vitest';
import { runQuery } from '../mock';
import { DEFAULT_SQL, SEED_HISTORY, SEED_QUERIES } from './seed';

/**
 * 界面里预置的每一条查询都必须能被 mock 引擎真实执行，
 * 否则「运行」按钮在这些示例上会直接报错。
 */
describe('seed queries', () => {
  it('the default editor content runs', async () => {
    const outcome = await runQuery(DEFAULT_SQL, { delayMs: 0 });
    expect(outcome.error).toBeUndefined();
    expect(outcome.results[0]?.rowCount).toBeGreaterThan(0);
  });

  it.each(SEED_QUERIES.map((query) => [query.name, query] as const))('%s runs', async (_name, query) => {
    const outcome = await runQuery(query.sql, {
      delayMs: 0,
      defaultCatalog: query.catalog,
      defaultSchema: query.schema,
    });
    expect(outcome.error).toBeUndefined();
    expect(outcome.results).toHaveLength(1);
    expect(outcome.results[0].columns.length).toBeGreaterThan(0);
    expect(outcome.results[0].rowCount).toBeGreaterThan(0);
  });

  it.each(SEED_HISTORY.map((entry) => [entry.id, entry] as const))(
    'history entry %s is valid SQL',
    async (_id, entry) => {
      const outcome = await runQuery(entry.sql, {
        delayMs: 0,
        defaultCatalog: entry.catalog,
        defaultSchema: entry.schema,
      });
      // 历史里有一条故意保留的失败记录；取消的记录 SQL 本身是合法的
      if (entry.status === 'success' || entry.status === 'cancelled') expect(outcome.error).toBeUndefined();
      else expect(outcome.error?.message).toBe(entry.errorMessage);
    },
  );
});
