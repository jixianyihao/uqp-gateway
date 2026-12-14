import { beforeEach, describe, expect, it } from 'vitest';
import {
  completeSql,
  explain,
  findTable,
  formatCell,
  getCatalogs,
  getCatalogTree,
  previewTable,
  resetSession,
  runQuery,
  searchCatalog,
  splitStatements,
  type CatalogTreeNode,
} from '../index';

const FAST = { delayMs: 0 };

function findNode(nodes: CatalogTreeNode[], id: string): CatalogTreeNode | undefined {
  for (const node of nodes) {
    if (node.id === id) return node;
    const child = node.children ? findNode(node.children, id) : undefined;
    if (child) return child;
  }
  return undefined;
}

describe('mock sql engine', () => {
  beforeEach(() => {
    resetSession();
  });

  it('runs a select with where, order by and limit', async () => {
    const outcome = await runQuery(
      `SELECT c_custkey, c_name, c_acctbal
       FROM samples.tpch.customer
       WHERE c_acctbal > 9000
       ORDER BY c_acctbal DESC
       LIMIT 3`,
      FAST,
    );

    expect(outcome.error).toBeUndefined();
    const result = outcome.results[0];
    expect(result.columns.map((column) => column.name)).toEqual([
      'c_custkey',
      'c_name',
      'c_acctbal',
    ]);
    expect(result.columns[0].type).toBe('bigint');
    expect(result.columns[2].type).toBe('decimal');
    expect(result.rows).toHaveLength(3);
    expect(result.rowCount).toBe(3);
    expect(result.truncated).toBe(false);
    expect(result.statementIndex).toBe(0);

    const balances = result.rows.map((row) => Number(row[2]));
    expect(balances[0]).toBeGreaterThanOrEqual(balances[1]);
    expect(balances[1]).toBeGreaterThanOrEqual(balances[2]);
    expect(balances[2]).toBeGreaterThan(9000);
  });

  it('expands select *', async () => {
    const outcome = await runQuery('SELECT * FROM samples.tpch.customer', FAST);
    expect(outcome.error).toBeUndefined();
    const result = outcome.results[0];
    expect(result.columns).toHaveLength(8);
    expect(result.columns[0]).toEqual({ name: 'c_custkey', type: 'bigint' });
    expect(result.rows).toHaveLength(1500);
    expect(result.rows[0]).toHaveLength(8);
  });

  it('aggregates with group by and having', async () => {
    const outcome = await runQuery(
      `SELECT c_mktsegment, count(*) AS cnt, round(avg(c_acctbal), 2) AS avg_bal
       FROM samples.tpch.customer
       GROUP BY c_mktsegment
       HAVING count(*) > 100
       ORDER BY cnt DESC`,
      FAST,
    );

    expect(outcome.error).toBeUndefined();
    const result = outcome.results[0];
    expect(result.columns.map((column) => column.name)).toEqual([
      'c_mktsegment',
      'cnt',
      'avg_bal',
    ]);
    expect(result.columns[1].type).toBe('bigint');
    expect(result.rows.length).toBeGreaterThan(0);
    const counts = result.rows.map((row) => Number(row[1]));
    expect(Math.min(...counts)).toBeGreaterThan(100);
    expect(counts[0]).toBeGreaterThanOrEqual(counts[counts.length - 1]);
    const total = counts.reduce((sum, value) => sum + value, 0);
    expect(total).toBeLessThanOrEqual(1500);
  });

  it('joins tables with inner and left joins', async () => {
    const inner = await runQuery(
      `SELECT o.o_orderkey, c.c_name
       FROM samples.tpch.orders o
       INNER JOIN samples.tpch.customer c ON o.o_custkey = c.c_custkey
       LIMIT 5`,
      FAST,
    );
    expect(inner.error).toBeUndefined();
    expect(inner.results[0].rows).toHaveLength(5);
    inner.results[0].rows.forEach((row) => {
      expect(row[1]).not.toBeNull();
    });

    const left = await runQuery(
      `SELECT n.n_name, c.c_name
       FROM samples.tpch.nation n
       LEFT JOIN samples.tpch.customer c ON c.c_custkey = -1
       LIMIT 3`,
      FAST,
    );
    expect(left.error).toBeUndefined();
    expect(left.results[0].rows).toHaveLength(3);
    left.results[0].rows.forEach((row) => {
      expect(row[0]).not.toBeNull();
      expect(row[1]).toBeNull();
    });
  });

  it('supports the range table valued function', async () => {
    const outcome = await runQuery('SELECT id FROM range(10)', FAST);
    expect(outcome.error).toBeUndefined();
    expect(outcome.results[0].rows).toEqual([
      [0],
      [1],
      [2],
      [3],
      [4],
      [5],
      [6],
      [7],
      [8],
      [9],
    ]);

    const stepped = await runQuery('SELECT id FROM range(1, 10, 3)', FAST);
    expect(stepped.results[0].rows).toEqual([[1], [4], [7]]);
  });

  it('lists tables and describes them', async () => {
    const tables = await runQuery('SHOW TABLES IN samples.tpch', FAST);
    expect(tables.error).toBeUndefined();
    expect(tables.results[0].rows).toHaveLength(8);
    expect(tables.results[0].rows.map((row) => row[2])).toContain('customer');

    const describe = await runQuery('DESCRIBE TABLE samples.tpch.customer', FAST);
    expect(describe.error).toBeUndefined();
    expect(describe.results[0].rows).toHaveLength(8);
    expect(describe.results[0].rows[0]).toEqual(['c_custkey', 'BIGINT', 'Customer surrogate key']);
  });

  it('stops at the first failing statement and keeps earlier results', async () => {
    const outcome = await runQuery(
      `SELECT 1 AS a;
       SELECT * FROM does_not_exist;
       SELECT 2 AS b;`,
      FAST,
    );

    expect(outcome.results).toHaveLength(1);
    expect(outcome.results[0].rows).toEqual([[1]]);
    expect(outcome.error).toBeDefined();
    expect(outcome.error?.code).toBe('TABLE_OR_VIEW_NOT_FOUND');
    expect(outcome.error?.message).toContain('cannot be found');
    expect(outcome.error?.statementIndex).toBe(1);
    expect(outcome.error?.line).toBe(2);
    expect(outcome.error?.column).toBeGreaterThan(0);
  });

  it('reports the position of a syntax error in the original script', async () => {
    const outcome = await runQuery('SELECT 1\nFROMM samples.tpch.customer', FAST);
    expect(outcome.error?.code).toBe('PARSE_SYNTAX_ERROR');
    expect(outcome.error?.message).toContain("near 'FROMM'");
    expect(outcome.error?.line).toBe(2);
    expect(outcome.error?.column).toBe(1);
  });

  it('injects a limit and marks the result as truncated', async () => {
    const injected = await runQuery('SELECT * FROM samples.tpch.customer', { ...FAST, limit: 5 });
    expect(injected.error).toBeUndefined();
    expect(injected.results[0].rows).toHaveLength(5);
    expect(injected.results[0].truncated).toBe(true);

    const explicitLimit = await runQuery(
      'SELECT * FROM samples.tpch.customer LIMIT 2',
      { ...FAST, limit: 5 },
    );
    expect(explicitLimit.results[0].rows).toHaveLength(2);
    expect(explicitLimit.results[0].truncated).toBe(false);
  });

  it('substitutes parameters', async () => {
    const named = await runQuery(
      'SELECT c_name FROM samples.tpch.customer WHERE c_custkey = :id',
      { ...FAST, parameters: { id: 42 } },
    );
    expect(named.error).toBeUndefined();
    expect(named.results[0].rows).toHaveLength(1);

    const braced = await runQuery(
      'SELECT c_name FROM samples.tpch.customer WHERE c_custkey = {{id}}',
      { ...FAST, parameters: { id: 42 } },
    );
    expect(braced.error).toBeUndefined();
    expect(braced.results[0].rows).toEqual(named.results[0].rows);

    const missing = await runQuery(
      'SELECT c_name FROM samples.tpch.customer WHERE c_custkey = :id',
      { ...FAST, parameters: {} },
    );
    expect(missing.error?.code).toBe('PARAMETER_NOT_FOUND');
  });

  it('can be cancelled with an abort signal', async () => {
    const controller = new AbortController();
    const pending = runQuery('SELECT * FROM samples.tpch.customer', {
      delayMs: 200,
      signal: controller.signal,
    });
    controller.abort();
    const outcome = await pending;
    expect(outcome.error?.code).toBe('CANCELLED');
    expect(outcome.results).toHaveLength(0);
  });

  it('creates a table for the session and drops it on reset', async () => {
    const created = await runQuery(
      'CREATE TABLE workspace.default.my_copy AS SELECT c_custkey FROM samples.tpch.customer WHERE c_custkey < 10',
      FAST,
    );
    expect(created.error).toBeUndefined();

    const table = findTable('workspace', 'default', 'my_copy');
    expect(table).toBeDefined();
    expect(table?.rowCount).toBe(9);
    expect(table?.kind).toBe('table');

    const queried = await runQuery('SELECT * FROM workspace.default.my_copy', FAST);
    expect(queried.error).toBeUndefined();
    expect(queried.results[0].rows).toHaveLength(9);

    resetSession();
    expect(findTable('workspace', 'default', 'my_copy')).toBeUndefined();
    const afterReset = await runQuery('SELECT * FROM workspace.default.my_copy', FAST);
    expect(afterReset.error?.code).toBe('TABLE_OR_VIEW_NOT_FOUND');
  });

  it('reports unknown tables and columns', async () => {
    const unknownTable = await runQuery('SELECT * FROM nope_table', FAST);
    expect(unknownTable.error?.code).toBe('TABLE_OR_VIEW_NOT_FOUND');

    const unknownColumn = await runQuery(
      'SELECT nope_column FROM samples.tpch.customer',
      FAST,
    );
    expect(unknownColumn.error?.code).toBe('UNRESOLVED_COLUMN');
    expect(unknownColumn.error?.message).toContain('nope_column');
  });

  it('completes tables after FROM and columns in a select list', async () => {
    const afterFrom = completeSql('SELECT * FROM ', 14);
    expect(afterFrom.some((item) => item.label === 'customer' && item.kind === 'table')).toBe(true);
    expect(afterFrom.length).toBeLessThanOrEqual(200);

    const inSelect = completeSql('SELECT  FROM samples.tpch.customer', 7);
    expect(inSelect.some((item) => item.kind === 'column' && item.label === 'c_custkey')).toBe(true);

    const keywords = completeSql('SELECT  FROM samples.tpch.customer', 7);
    expect(keywords.some((item) => item.kind === 'keyword')).toBe(true);
  });

  it('is deterministic', async () => {
    const sql = 'SELECT * FROM samples.tpch.lineitem ORDER BY l_orderkey, l_linenumber LIMIT 25';
    const first = await runQuery(sql, FAST);
    const second = await runQuery(sql, FAST);
    expect(first.error).toBeUndefined();
    expect(first.results[0].rows).toEqual(second.results[0].rows);
  });

  it('ignores line and block comments', async () => {
    const outcome = await runQuery(
      `-- pick a nation
       SELECT /* the key */ n_nationkey
       FROM samples.tpch.nation -- trailing comment
       LIMIT 2`,
      FAST,
    );
    expect(outcome.error).toBeUndefined();
    expect(outcome.results[0].rows).toHaveLength(2);
    expect(outcome.results[0].columns[0].name).toBe('n_nationkey');
  });

  it('combines selects with union', async () => {
    const all = await runQuery('SELECT 1 AS a UNION ALL SELECT 2 UNION ALL SELECT 1', FAST);
    expect(all.error).toBeUndefined();
    expect(all.results[0].rows).toEqual([[1], [2], [1]]);

    const distinct = await runQuery('SELECT 1 AS a UNION SELECT 1', FAST);
    expect(distinct.results[0].rows).toEqual([[1]]);
  });

  it('reads inline tables', async () => {
    const outcome = await runQuery("SELECT * FROM VALUES (1, 'a'), (2, 'b') AS t(id, name)", FAST);
    expect(outcome.error).toBeUndefined();
    expect(outcome.results[0].columns.map((column) => column.name)).toEqual(['id', 'name']);
    expect(outcome.results[0].rows).toEqual([
      [1, 'a'],
      [2, 'b'],
    ]);
  });

  it('queries the information schema views', async () => {
    const outcome = await runQuery(
      "SELECT table_name FROM system.information_schema.tables WHERE table_catalog = 'samples' AND table_schema = 'tpch'",
      FAST,
    );
    expect(outcome.error).toBeUndefined();
    expect(outcome.results[0].rows).toHaveLength(8);
    expect(outcome.results[0].rows.map((row) => row[0])).toContain('lineitem');
  });

  it('returns one row for global aggregates over zero rows', async () => {
    const outcome = await runQuery(
      'SELECT count(*) AS cnt, sum(c_acctbal) AS total FROM samples.tpch.customer WHERE 1 = 0',
      FAST,
    );
    expect(outcome.error).toBeUndefined();
    expect(outcome.results[0].rows).toEqual([[0, null]]);
  });

  it('groups rows when GROUP BY has no aggregate function', async () => {
    const grouped = await runQuery(
      'SELECT c_mktsegment FROM samples.tpch.customer GROUP BY c_mktsegment ORDER BY c_mktsegment',
      FAST,
    );
    const distinct = await runQuery(
      'SELECT DISTINCT c_mktsegment FROM samples.tpch.customer ORDER BY c_mktsegment',
      FAST,
    );
    expect(grouped.error).toBeUndefined();
    expect(grouped.results[0].rows).toEqual(distinct.results[0].rows);
    expect(grouped.results[0].rows.length).toBeLessThan(20);
  });

  it('supports ORDER BY on aggregate expressions', async () => {
    const outcome = await runQuery(
      'SELECT c_mktsegment FROM samples.tpch.customer GROUP BY c_mktsegment ORDER BY count(*) DESC LIMIT 2',
      FAST,
    );
    expect(outcome.error).toBeUndefined();
    expect(outcome.results[0].rows).toHaveLength(2);
  });

  it('turns invalid regex and oversized range into clean QueryError without throwing', async () => {
    const badRegex = await runQuery("SELECT regexp_extract('abc', '[unclosed')", FAST);
    expect(badRegex.error?.code).toBe('INVALID_REGEX');

    const hugeRange = await runQuery('SELECT * FROM range(0, 1000000000)', FAST);
    expect(hugeRange.error?.code).toBe('RANGE_TOO_LARGE');

    const zeroStep = await runQuery('SELECT * FROM range(0, 10, 0)', FAST);
    expect(zeroStep.error?.code).toBe('INVALID_ARGUMENT');
  });
});

describe('mock catalog', () => {
  beforeEach(() => {
    resetSession();
  });

  it('exposes the sample catalog', () => {
    const catalogs = getCatalogs();
    const names = catalogs.map((catalog) => catalog.name);
    expect(names).toContain('samples');
    expect(names).toContain('workspace');
    expect(names).toContain('system');

    const tpch = catalogs
      .find((catalog) => catalog.name === 'samples')
      ?.schemas.find((schema) => schema.name === 'tpch');
    expect(tpch?.tables).toHaveLength(8);
    const customer = tpch?.tables.find((table) => table.name === 'customer');
    expect(customer?.rowCount).toBe(1500);
    expect(customer?.owner).toBeTruthy();
    expect(customer?.comment).toBeTruthy();
    expect(customer?.tags).toBeTypeOf('object');
  });

  it('builds the schema browser tree', () => {
    const tree = getCatalogTree();
    const organization = tree.find((node) => node.label === '本组织目录');
    const shares = tree.find((node) => node.label === '共享数据目录');
    expect(organization).toBeDefined();
    expect(shares).toBeDefined();
    expect(organization?.children?.map((node) => node.label)).toEqual(['workspace', 'system']);
    expect(shares?.children?.map((node) => node.label)).toEqual(['samples']);

    const customer = findNode(tree, 'samples/tpch/customer');
    expect(customer?.kind).toBe('table');
    expect(customer?.path).toBe('samples.tpch.customer');
    expect(customer?.children?.[0].id).toBe('samples/tpch/customer/c_custkey');
    expect(customer?.children?.[0].kind).toBe('column');

    const group = findNode(tree, 'samples/tpch/tables');
    expect(group?.label).toBe('数据表 (8)');
    expect(group?.kind).toBe('tableGroup');

    const views = findNode(tree, 'system/information_schema/views');
    expect(views?.label).toBe('视图 (5)');

    const empty = findNode(tree, 'system/default/empty');
    expect(empty?.label).toBe('暂无数据');
    expect(empty?.kind).toBe('empty');
  });

  it('searches the catalog', () => {
    const hits = searchCatalog('customer');
    expect(hits.some((hit) => hit.kind === 'table' && hit.name === 'customer')).toBe(true);
    expect(hits.some((hit) => hit.kind === 'column')).toBe(true);
    expect(searchCatalog('')).toHaveLength(0);
  });

  it('previews table data', () => {
    const preview = previewTable('samples', 'tpch', 'customer', 10);
    expect(preview.columns).toHaveLength(8);
    expect(preview.rows).toHaveLength(10);
    expect(preview.truncated).toBe(true);
  });

  it('splits statements on top level semicolons only', () => {
    expect(splitStatements('SELECT 1; SELECT 2;')).toEqual(['SELECT 1', 'SELECT 2']);
    expect(splitStatements("SELECT ';' FROM t")).toEqual(["SELECT ';' FROM t"]);
    expect(splitStatements('-- comment\nSELECT 1;')).toEqual(['-- comment\nSELECT 1']);
  });

  it('explains a query', () => {
    const plan = explain('SELECT c_custkey FROM samples.tpch.customer WHERE c_acctbal > 10');
    expect(plan.error).toBeUndefined();
    expect(plan.plan).toContain('== Physical Plan ==');
    expect(plan.plan).toContain('Scan parquet samples.tpch.customer');
  });
});

describe('cell formatting', () => {
  it('formats values by type', () => {
    expect(formatCell(null, 'string')).toBe('null');
    expect(formatCell(undefined, 'int')).toBe('null');
    expect(formatCell(true, 'boolean')).toBe('true');
    expect(formatCell(false, 'boolean')).toBe('false');
    expect(formatCell('2024-01-15', 'date')).toBe('2024-01-15');
    expect(formatCell('2024-01-15 13:45:00', 'timestamp')).toBe('2024-01-15 13:45:00');
    expect(formatCell(12, 'int')).toBe('12');
    expect(formatCell(2.5, 'double')).toBe('2.5');
    expect(formatCell(3.14159265, 'double')).toBe('3.141593');
    expect(formatCell('hello', 'string')).toBe('hello');
  });
});
