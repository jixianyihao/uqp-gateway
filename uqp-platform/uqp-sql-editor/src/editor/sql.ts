export interface StatementRange {
  text: string;
  start: number;
  end: number;
}

/** 按分号切分 SQL 脚本为多条语句（正确跳过单双反引号字符串与行/块注释）。 */
export function splitStatements(sql: string): string[] {
  const result: string[] = [];
  let start = 0;
  let i = 0;
  const len = sql.length;

  while (i < len) {
    const ch = sql[i];
    const next = sql[i + 1];

    // 行注释 -- ...
    if (ch === '-' && next === '-') {
      i += 2;
      while (i < len && sql[i] !== '\n') i += 1;
      continue;
    }
    // 块注释 /* ... */
    if (ch === '/' && next === '*') {
      i += 2;
      while (i + 1 < len && !(sql[i] === '*' && sql[i + 1] === '/')) i += 1;
      i = Math.min(len, i + 2);
      continue;
    }
    // 字符串 / 引用标识符
    if (ch === "'" || ch === '"' || ch === '`') {
      const quote = ch;
      i += 1;
      while (i < len) {
        if (sql[i] === quote) {
          if (sql[i + 1] === quote) {
            i += 2;
            continue;
          }
          i += 1;
          break;
        }
        i += 1;
      }
      continue;
    }
    if (ch === ';') {
      const part = sql.slice(start, i).trim();
      if (part) result.push(part);
      start = i + 1;
    }
    i += 1;
  }
  const tail = sql.slice(start).trim();
  if (tail) result.push(tail);
  return result;
}

/** 找到每条语句在原始 SQL 里的位置。 */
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
  /(--[^\n]*|\/\*[\s\S]*?\*\/|'(?:''|[^'])*'|"(?:[^"]|"")*"|`[^`]*`|\{\{[^}]*\}\}|:[A-Za-z_][A-Za-z0-9_]*|<>|!=|<=|>=|\|\||::|\d+(?:\.\d+)?|[A-Za-z_][A-Za-z0-9_$]*|\s+|[^\sA-Za-z0-9_])/g;

/**
 * 轻量 SQL 格式化：关键字大写、主要子句换行、SELECT 列表逐项换行。
 * 保留复合运算符（<=、!=、<>、||、::）及参数占位符（{{p}}、:p）语义不变。
 */
export function formatSql(sql: string): string {
  const rawTokens = sql.match(TOKEN_RE) ?? [];
  const tokens = rawTokens.filter((token) => !/^\s+$/.test(token));
  const lines: string[] = [];
  let current = '';
  let depth = 0;
  let clause = '';

  const push = (indent: number) => {
    const text = current.trim();
    if (text) lines.push(`${' '.repeat(indent)}${text}`);
    current = '';
  };

  const appendAtom = (text: string) => {
    const prev = current[current.length - 1] ?? '';
    const needsSpace = prev !== '' && prev !== ' ' && prev !== '(' && prev !== '.' && !current.endsWith('::');
    current += `${needsSpace ? ' ' : ''}${text}`;
  };

  for (let index = 0; index < tokens.length; index += 1) {
    const token = tokens[index];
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
      if (depth === 0 && clause === 'SELECT') {
        const isFirstLine = lines.length === 0 || lines[lines.length - 1].trimStart() === 'SELECT';
        push(isFirstLine ? 2 : 2);
      } else {
        current += ' ';
      }
      continue;
    }
    if (token === ';') {
      current = `${current.trimEnd()};`;
      push(depth * 2);
      clause = '';
      continue;
    }
    if (token === '.' || token === '::') {
      current = `${current.trimEnd()}${token}`;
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
        push(clause === 'SELECT' && current.trim() ? 2 : depth * 2);
        if (CLAUSES.includes(phrase)) clause = phrase;
        if (phrase === 'SELECT') {
          lines.push('SELECT');
          current = '';
        } else {
          current = phrase;
        }
        continue;
      }
      appendAtom(phrase);
      continue;
    }

    appendAtom(token);
  }
  push(clause === 'SELECT' && current.trim() ? 2 : depth * 2);
  return lines.join('\n').replace(/[ \t]+$/gm, '');
}
