import { splitStatements } from '../mock';

export interface StatementRange {
  text: string;
  start: number;
  end: number;
}

/** 找到每条语句在原始 SQL 里的位置（引擎的 splitStatements 只返回文本）。 */
export function locateStatements(sql: string): StatementRange[] {
  const ranges: StatementRange[] = [];
  let cursor = 0;
  for (const text of splitStatements(sql)) {
    const start = sql.indexOf(text, cursor);
    if (start < 0) continue;
    ranges.push({ text, start, end: start + text.length });
    cursor = start + text.length;
  }
  return ranges;
}

/** 光标所在的语句；光标在语句之间时取下一条，末尾取最后一条。 */
export function statementAt(sql: string, offset: number): string {
  const ranges = locateStatements(sql);
  if (!ranges.length) return sql.trim();
  for (const range of ranges) {
    if (offset <= range.end) return range.text;
  }
  return ranges[ranges.length - 1].text;
}

/** 语句数量，用于工具栏与输出面板。 */
export function countStatements(sql: string): number {
  return splitStatements(sql).length;
}

const WORDS = new Set([
  'SELECT', 'FROM', 'WHERE', 'GROUP', 'BY', 'HAVING', 'ORDER', 'LIMIT', 'OFFSET', 'JOIN', 'INNER', 'LEFT', 'RIGHT',
  'FULL', 'OUTER', 'CROSS', 'ON', 'USING', 'AS', 'AND', 'OR', 'NOT', 'IN', 'IS', 'NULL', 'LIKE', 'BETWEEN', 'CASE',
  'WHEN', 'THEN', 'ELSE', 'END', 'DISTINCT', 'ALL', 'UNION', 'VALUES', 'WITH', 'ASC', 'DESC', 'NULLS', 'FIRST',
  'LAST', 'CAST', 'INTERVAL', 'CREATE', 'TABLE', 'VIEW', 'DROP', 'IF', 'EXISTS', 'USE', 'SHOW', 'TABLES', 'SCHEMAS',
  'CATALOGS', 'DESCRIBE', 'EXPLAIN', 'TRUE', 'FALSE', 'INTO', 'SET', 'OVER', 'PARTITION',
]);

const CLAUSES = ['SELECT', 'FROM', 'WHERE', 'GROUP BY', 'HAVING', 'ORDER BY', 'LIMIT', 'OFFSET', 'UNION', 'UNION ALL', 'VALUES', 'WITH'];
const JOINS = [
  'JOIN', 'INNER JOIN', 'LEFT JOIN', 'LEFT OUTER JOIN', 'RIGHT JOIN', 'RIGHT OUTER JOIN', 'FULL JOIN',
  'FULL OUTER JOIN', 'CROSS JOIN',
];
const PAIRS = [
  'GROUP BY', 'ORDER BY', 'UNION ALL', 'LEFT JOIN', 'RIGHT JOIN', 'FULL JOIN', 'INNER JOIN', 'CROSS JOIN',
  'NULLS FIRST', 'NULLS LAST',
];
const TRIPLES = ['LEFT OUTER JOIN', 'RIGHT OUTER JOIN', 'FULL OUTER JOIN'];
const PAIR_STARTERS = ['GROUP', 'ORDER', 'UNION', 'LEFT', 'RIGHT', 'FULL', 'INNER', 'CROSS', 'NULLS'];

const TOKEN_RE =
  /(--[^\n]*|\/\*[\s\S]*?\*\/|'(?:''|[^'])*'|"(?:[^"]|"")*"|`[^`]*`|\d+(?:\.\d+)?|[A-Za-z_][A-Za-z0-9_$]*|\s+|[^\sA-Za-z0-9_])/g;

/**
 * 轻量 SQL 格式化：关键字大写、主要子句换行、SELECT 列表逐项换行。
 * 不改变语义，只整理排版。
 */
export function formatSql(sql: string): string {
  const tokens = sql.match(TOKEN_RE) ?? [];
  const lines: string[] = [];
  let current = '';
  let depth = 0;
  let clause = '';

  const push = (indent: number) => {
    const text = current.trim();
    if (text) lines.push(`${' '.repeat(indent)}${text}`);
    current = '';
  };

  for (let index = 0; index < tokens.length; index += 1) {
    const token = tokens[index];
    if (/^\s+$/.test(token)) {
      if (current && !current.endsWith(' ')) current += ' ';
      continue;
    }
    if (token.startsWith('--') || token.startsWith('/*')) {
      push(depth * 2);
      lines.push(`${' '.repeat(depth * 2)}${token.trim()}`);
      continue;
    }
    if (token === '(') {
      depth += 1;
      if (/[A-Za-z0-9_]$/.test(current.trimEnd())) current = current.trimEnd();
      current += '(';
      continue;
    }
    if (token === ')') {
      depth = Math.max(0, depth - 1);
      current = `${current.trimEnd()})`;
      continue;
    }
    if (token === ',') {
      current = `${current.trimEnd()},`;
      if (depth === 0 && clause === 'SELECT') push(depth * 2 + 2);
      else current += ' ';
      continue;
    }
    if (token === ';') {
      current = `${current.trimEnd()};`;
      push(depth * 2);
      clause = '';
      continue;
    }
    if (token === '.') {
      current = `${current.trimEnd()}.`;
      continue;
    }

    const upper = token.toUpperCase();
    if (/^[A-Za-z_]/.test(token) && WORDS.has(upper)) {
      let phrase = upper;
      if (PAIR_STARTERS.includes(upper)) {
        const next = (tokens[index + 1] ?? '').toUpperCase();
        const afterNext = (tokens[index + 2] ?? '').toUpperCase();
        const triple = `${upper} ${next} ${afterNext}`;
        const pair = `${upper} ${next}`;
        if (TRIPLES.includes(triple)) {
          phrase = triple;
          index += 2;
        } else if (PAIRS.includes(pair)) {
          phrase = pair;
          index += 1;
        }
      }
      if (depth === 0 && (CLAUSES.includes(phrase) || JOINS.includes(phrase))) {
        push(depth * 2);
        if (CLAUSES.includes(phrase)) clause = phrase;
        current = `${phrase} `;
        continue;
      }
      const prev = current[current.length - 1] ?? '';
      current += `${prev === '' || prev === ' ' || prev === '(' || prev === '.' ? '' : ' '}${phrase} `;
      continue;
    }

    const prev = current[current.length - 1] ?? '';
    const needsSpace = prev !== '' && prev !== ' ' && prev !== '(' && prev !== '.';
    current += `${needsSpace ? ' ' : ''}${token} `;
  }
  push(depth * 2);
  return lines.join('\n').replace(/[ \t]+$/gm, '');
}
