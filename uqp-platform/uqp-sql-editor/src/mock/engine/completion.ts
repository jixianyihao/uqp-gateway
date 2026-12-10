import type { CompletionItem, TableMeta } from '../types';
import { findTableByReference, getCatalogs } from '../store';
import { AGGREGATE_FUNCTIONS, SCALAR_FUNCTIONS } from './functions';
import { RESERVED_KEYWORDS } from './parser';

const MAX_ITEMS = 200;

const COMPLETION_KEYWORDS = [
  'SELECT', 'FROM', 'WHERE', 'GROUP BY', 'HAVING', 'ORDER BY', 'LIMIT', 'OFFSET',
  'JOIN', 'LEFT JOIN', 'RIGHT JOIN', 'FULL OUTER JOIN', 'INNER JOIN', 'CROSS JOIN',
  'ON', 'USING', 'AS', 'AND', 'OR', 'NOT', 'IS NULL', 'IS NOT NULL', 'DISTINCT',
  'UNION', 'UNION ALL', 'CASE', 'WHEN', 'THEN', 'ELSE', 'END', 'CAST', 'DATE',
  'TIMESTAMP', 'NULL', 'TRUE', 'FALSE', 'LIKE', 'IN', 'BETWEEN', 'ASC', 'DESC',
  'NULLS FIRST', 'NULLS LAST', 'CREATE TABLE', 'CREATE VIEW', 'DROP TABLE', 'USE',
  'SHOW TABLES', 'SHOW SCHEMAS', 'SHOW CATALOGS', 'DESCRIBE', 'EXPLAIN', 'WITH',
  'VALUES', 'INTERVAL',
];

const CONTEXT_KEYWORDS = [
  'SELECT', 'FROM', 'JOIN', 'WHERE', 'GROUP BY', 'HAVING', 'ORDER BY', 'ON',
  'INTO', 'VALUES', 'USING',
];

function lastKeyword(text: string): string {
  const upper = text.toUpperCase();
  let best = '';
  let bestIndex = -1;
  for (const keyword of CONTEXT_KEYWORDS) {
    const index = upper.lastIndexOf(keyword);
    if (index > bestIndex) {
      bestIndex = index;
      best = keyword;
    }
  }
  return best;
}

interface ReferencedTable {
  /** Alias used in the query, or the table name. */
  key: string;
  table: TableMeta;
}

function referencedTables(text: string): ReferencedTable[] {
  const refs: ReferencedTable[] = [];
  const pattern =
    /\b(?:from|join)\s+([A-Za-z_][A-Za-z0-9_]*(?:\.[A-Za-z_][A-Za-z0-9_]*)*)\s*(?:as\s+)?([A-Za-z_][A-Za-z0-9_]*)?/gi;
  let match: RegExpExecArray | null = pattern.exec(text);
  while (match !== null) {
    const parts = match[1].split('.');
    const table = findTableByReference(parts);
    if (table) {
      let alias: string | undefined = match[2];
      if (alias && RESERVED_KEYWORDS.has(alias.toUpperCase())) alias = undefined;
      refs.push({ key: alias ?? table.name, table });
    }
    match = pattern.exec(text);
  }
  return refs;
}

function tableItem(table: TableMeta): CompletionItem {
  const path = `${table.catalog}.${table.schema}.${table.name}`;
  return {
    label: table.name,
    kind: table.kind === 'view' ? 'view' : 'table',
    detail: path,
    insertText: table.name,
    sortText: `1${table.name.toLowerCase()}`,
  };
}

/**
 * Context aware completion for the SQL editor.
 *
 * After `FROM` / `JOIN` the engine suggests schemas and tables, in a select or
 * where clause it suggests the columns of the tables referenced so far.
 */
export function completeSql(
  sql: string,
  position: number,
  _options: { defaultCatalog?: string; defaultSchema?: string } = {},
): CompletionItem[] {
  const items: CompletionItem[] = [];
  const before = sql.slice(0, Math.max(0, position));
  const wordMatch = /([A-Za-z_][A-Za-z0-9_]*(?:\.[A-Za-z_][A-Za-z0-9_]*)*\.?)$/.exec(before);
  const word = wordMatch ? wordMatch[1] : '';
  const contextText = before.slice(0, before.length - word.length);

  let qualifier: string | null = null;
  let partial = word;
  if (word.endsWith('.')) {
    qualifier = word.slice(0, -1);
    partial = '';
  } else if (word.includes('.')) {
    const index = word.lastIndexOf('.');
    qualifier = word.slice(0, index);
    partial = word.slice(index + 1);
  }

  const keyword = lastKeyword(contextText);
  const lowerPartial = partial.toLowerCase();
  const matches = (label: string): boolean => label.toLowerCase().startsWith(lowerPartial);
  const catalogs = getCatalogs();
  // Tables referenced before the cursor; the whole statement is used as a
  // fallback so that columns are suggested while the FROM clause is typed.
  const referencedBefore = referencedTables(contextText);
  const referenced = referencedBefore.length ? referencedBefore : referencedTables(sql);

  const pushColumns = (table: TableMeta): void => {
    table.columns.forEach((column) => {
      if (!matches(column.name)) return;
      items.push({
        label: column.name,
        kind: 'column',
        detail: column.type.toUpperCase(),
        insertText: column.name,
        sortText: `0${column.name.toLowerCase()}`,
      });
    });
  };

  if (keyword === 'FROM' || keyword === 'JOIN' || keyword === 'INTO') {
    if (qualifier) {
      const parts = qualifier.split('.');
      if (parts.length >= 3) {
        const table = findTableByReference(parts);
        if (table) pushColumns(table);
        return finish(items);
      }
      if (parts.length === 2) {
        for (const catalog of catalogs) {
          if (catalog.name.toLowerCase() !== parts[0].toLowerCase()) continue;
          for (const schema of catalog.schemas) {
            if (schema.name.toLowerCase() !== parts[1].toLowerCase()) continue;
            schema.tables.forEach((table) => {
              if (matches(table.name)) items.push(tableItem(table));
            });
          }
        }
        return finish(items);
      }
      const catalog = catalogs.find(
        (candidate) => candidate.name.toLowerCase() === parts[0].toLowerCase(),
      );
      if (catalog) {
        catalog.schemas.forEach((schema) => {
          if (!matches(schema.name)) return;
          items.push({
            label: schema.name,
            kind: 'schema',
            detail: `${catalog.name}.${schema.name}`,
            insertText: schema.name,
            sortText: `2${schema.name.toLowerCase()}`,
          });
        });
        catalog.schemas.forEach((schema) => {
          schema.tables.forEach((table) => {
            if (matches(table.name)) items.push(tableItem(table));
          });
        });
        return finish(items);
      }
      // The qualifier may be a schema name without its catalog.
      for (const candidate of catalogs) {
        candidate.schemas.forEach((schema) => {
          if (schema.name.toLowerCase() !== parts[0].toLowerCase()) return;
          schema.tables.forEach((table) => {
            if (matches(table.name)) items.push(tableItem(table));
          });
        });
      }
      return finish(items);
    }

    catalogs.forEach((catalog) => {
      catalog.schemas.forEach((schema) => {
        schema.tables.forEach((table) => {
          if (matches(table.name)) items.push(tableItem(table));
        });
      });
    });
    catalogs.forEach((catalog) => {
      catalog.schemas.forEach((schema) => {
        if (!matches(schema.name)) return;
        items.push({
          label: schema.name,
          kind: 'schema',
          detail: `${catalog.name}.${schema.name}`,
          insertText: schema.name,
          sortText: `2${schema.name.toLowerCase()}`,
        });
      });
    });
    catalogs.forEach((catalog) => {
      if (!matches(catalog.name)) return;
      items.push({
        label: catalog.name,
        kind: 'catalog',
        detail: catalog.name,
        insertText: catalog.name,
        sortText: `3${catalog.name.toLowerCase()}`,
      });
    });
    return finish(items);
  }

  // Column context: select list, where clause, group by, order by, join condition.
  if (qualifier) {
    const parts = qualifier.split('.');
    const byAlias = referenced.find(
      (ref) => ref.key.toLowerCase() === parts[parts.length - 1].toLowerCase(),
    );
    if (byAlias) {
      pushColumns(byAlias.table);
    } else if (parts.length >= 2) {
      const table = findTableByReference(parts);
      if (table) pushColumns(table);
    } else {
      referenced.forEach((ref) => pushColumns(ref.table));
    }
  } else {
    referenced.forEach((ref) => pushColumns(ref.table));
  }

  if (!qualifier) {
    COMPLETION_KEYWORDS.forEach((word) => {
      if (!matches(word)) return;
      items.push({
        label: word,
        kind: 'keyword',
        detail: 'keyword',
        insertText: word,
        sortText: `5${word.toLowerCase()}`,
      });
    });
    [...SCALAR_FUNCTIONS, ...AGGREGATE_FUNCTIONS].forEach((name) => {
      if (!matches(name)) return;
      items.push({
        label: name,
        kind: 'function',
        detail: 'function',
        insertText: `${name}(`,
        sortText: `4${name.toLowerCase()}`,
      });
    });
  }

  return finish(items);
}

function finish(items: CompletionItem[]): CompletionItem[] {
  items.sort((left, right) => left.sortText.localeCompare(right.sortText));
  return items.slice(0, MAX_ITEMS);
}
