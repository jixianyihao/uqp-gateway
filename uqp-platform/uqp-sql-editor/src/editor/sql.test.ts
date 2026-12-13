import { describe, expect, it } from 'vitest';
import { formatSql, locateStatements, statementAt } from './sql';

describe('sql utilities', () => {
  it('formats clauses, joins, and select lists without breaking multi-char operators or params', () => {
    const raw =
      "select a, b from t left join u on t.id = u.id where x <= 10 and y != 2 and z <> 3 and p = {{region}} and q = :limit and cast_v::int > 0 group by a order by b desc";
    const formatted = formatSql(raw);
    expect(formatted).toContain('LEFT JOIN u');
    expect(formatted).toContain('\nGROUP BY a');
    expect(formatted).toContain('\nORDER BY b DESC');
    expect(formatted).toContain('x <= 10');
    expect(formatted).toContain('y != 2');
    expect(formatted).toContain('z <> 3');
    expect(formatted).toContain('{{region}}');
    expect(formatted).toContain(':limit');
    expect(formatted).toContain('cast_v::int');
    expect(formatted).not.toContain('< =');
    expect(formatted).not.toContain('! =');
    expect(formatted).not.toContain('< >');
    expect(formatted).not.toContain('{ {');
    // 幂等性校验
    expect(formatSql(formatted)).toBe(formatted);
  });

  it('locates statements and picks statement at cursor offset', () => {
    const sql = 'SELECT 1;\nSELECT 2;\nSELECT 3;';
    const ranges = locateStatements(sql);
    expect(ranges).toHaveLength(3);
    expect(statementAt(sql, 2)).toBe('SELECT 1');
    expect(statementAt(sql, 12)).toBe('SELECT 2');
    expect(statementAt(sql, sql.length)).toBe('SELECT 3');
  });
});
