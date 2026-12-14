import type { ColumnType, QueryResultColumn } from '../types';
import {
  dropSessionObject,
  findTable,
  getCatalogs,
  getCurrentNamespace,
  getSessionTable,
  getSessionView,
  getTableRows,
  putSessionTable,
  putSessionView,
  setCurrentNamespace,
  hasSessionObject,
} from '../store';
import type {
  CreateStatement,
  Expr,
  JoinClause,
  SelectItem,
  SelectStatement,
  Statement,
  TableSource,
} from './ast';
import {
  AGGREGATE_FUNCTIONS,
  callScalarFunction,
  compareValues,
  likeMatches,
  parseTemporal,
  scalarReturnType,
  toNumber,
  toText,
} from './functions';
import { parseStatement, SqlError, type ParameterValues } from './parser';
import { inferExprType, renderExpr } from './typing';

export interface ExecutionContext {
  defaultCatalog: string;
  defaultSchema: string;
  parameters: ParameterValues;
  currentCatalog: string;
  currentSchema: string;
  /** The full SQL script the statement belongs to. */
  sourceSql: string;
}

export interface ExecutedStatement {
  columns: QueryResultColumn[];
  rows: unknown[][];
  truncated: boolean;
}

interface PlanColumn {
  /** Source column name. */
  name: string;
  type: ColumnType;
  /** Alias of the table inside the query. */
  tableKey: string;
  /** Fully qualified source path. */
  tablePath: string;
}

interface Relation {
  columns: PlanColumn[];
  rows: unknown[][];
}

interface OutputColumn {
  name: string;
  type: ColumnType;
  /** `null` for columns expanded from `*`. */
  expr: Expr | null;
  /** Index inside the base row, used when `expr` is `null`. */
  baseIndex: number;
}

interface AggregateCall {
  id: number;
  name: string;
  arg: Expr | null;
  distinct: boolean;
  star: boolean;
}

interface SortKey {
  kind: 'ordinal' | 'output' | 'base';
  index: number;
  expr: Expr | null;
  asc: boolean;
  nullsFirst: boolean;
}

interface SelectOutput {
  columns: OutputColumn[];
  rows: unknown[][];
  baseRows: unknown[][];
  rowAggregates?: Map<number, unknown>[];
  sortKeys: SortKey[];
}

interface EvalScope {
  row: unknown[];
  aggregates: Map<number, unknown>;
}

const EMPTY_AGGREGATES: Map<number, unknown> = new Map();

function scope(row: unknown[], aggregates: Map<number, unknown> = EMPTY_AGGREGATES): EvalScope {
  return { row, aggregates };
}

function isTrue(value: unknown): boolean {
  if (value === true) return true;
  if (typeof value === 'number') return value !== 0;
  return false;
}

function serializeKey(values: unknown[]): string {
  return values
    .map((value) => {
      if (value === null || value === undefined) return ' null';
      if (typeof value === 'object') return `obj:${JSON.stringify(value)}`;
      return `${typeof value}:${String(value)}`;
    })
    .join('');
}

// ---------------------------------------------------------------- resolution

function findColumnIndex(columns: PlanColumn[], parts: string[]): number {
  const name = (parts[parts.length - 1] ?? '').toLowerCase();
  const qualifier = parts.slice(0, -1).map((part) => part.toLowerCase());

  const matchesName = columns.filter((column) => column.name.toLowerCase() === name);
  if (!matchesName.length) return -1;

  if (qualifier.length === 0) return columns.indexOf(matchesName[0]);

  if (qualifier.length === 1) {
    const table = qualifier[0];
    const filtered = matchesName.filter(
      (column) =>
        column.tableKey.toLowerCase() === table ||
        column.tablePath.toLowerCase().split('.').pop() === table,
    );
    return filtered.length ? columns.indexOf(filtered[0]) : -1;
  }

  const prefix = qualifier.join('.');
  const filtered = matchesName.filter((column) => {
    const path = column.tablePath.toLowerCase();
    if (qualifier.length === 2) return path.startsWith(`${prefix}.`);
    return path === prefix;
  });
  return filtered.length ? columns.indexOf(filtered[0]) : -1;
}

function resolveColumn(columns: PlanColumn[], expr: Expr): void {
  switch (expr.kind) {
    case 'column': {
      const index = findColumnIndex(columns, expr.parts);
      if (index < 0) {
        throw new SqlError(
          'UNRESOLVED_COLUMN',
          `A column or function parameter with name \`${expr.parts[expr.parts.length - 1]}\` cannot be resolved.`,
          expr.pos,
        );
      }
      expr.resolvedIndex = index;
      expr.resolvedType = columns[index].type;
      return;
    }
    case 'binary':
      resolveColumn(columns, expr.left);
      resolveColumn(columns, expr.right);
      return;
    case 'unary':
      resolveColumn(columns, expr.operand);
      return;
    case 'function':
      expr.args.forEach((arg) => resolveColumn(columns, arg));
      return;
    case 'case':
      if (expr.operand) resolveColumn(columns, expr.operand);
      expr.whens.forEach((branch) => {
        resolveColumn(columns, branch.when);
        resolveColumn(columns, branch.then);
      });
      if (expr.else) resolveColumn(columns, expr.else);
      return;
    case 'cast':
      resolveColumn(columns, expr.expr);
      return;
    case 'isnull':
      resolveColumn(columns, expr.expr);
      return;
    case 'in':
      resolveColumn(columns, expr.expr);
      expr.list.forEach((item) => resolveColumn(columns, item));
      return;
    case 'between':
      resolveColumn(columns, expr.expr);
      resolveColumn(columns, expr.low);
      resolveColumn(columns, expr.high);
      return;
    default:
      return;
  }
}

// ---------------------------------------------------------------- evaluation

function castValue(value: unknown, toType: ColumnType): unknown {
  if (value === null || value === undefined) return null;
  switch (toType) {
    case 'string': {
      if (typeof value === 'string') return value;
      if (typeof value === 'number' || typeof value === 'boolean') return String(value);
      return JSON.stringify(value);
    }
    case 'int':
    case 'bigint': {
      const numeric = toNumber(value);
      return numeric === null ? null : Math.trunc(numeric);
    }
    case 'double':
    case 'decimal': {
      const numeric = toNumber(value);
      return numeric === null ? null : numeric;
    }
    case 'boolean': {
      if (typeof value === 'boolean') return value;
      if (typeof value === 'number') return value !== 0;
      const text = toText(value);
      if (text === null) return null;
      if (text.toLowerCase() === 'true') return true;
      if (text.toLowerCase() === 'false') return false;
      return null;
    }
    case 'date': {
      const date = parseTemporal(value);
      if (!date) return null;
      const pad = (part: number): string => `${part}`.padStart(2, '0');
      return `${date.getUTCFullYear()}-${pad(date.getUTCMonth() + 1)}-${pad(date.getUTCDate())}`;
    }
    case 'timestamp': {
      const date = parseTemporal(value);
      if (!date) return null;
      const pad = (part: number): string => `${part}`.padStart(2, '0');
      return `${date.getUTCFullYear()}-${pad(date.getUTCMonth() + 1)}-${pad(date.getUTCDate())} ${pad(date.getUTCHours())}:${pad(date.getUTCMinutes())}:${pad(date.getUTCSeconds())}`;
    }
    default:
      return value;
  }
}

function evalExpr(expr: Expr, current: EvalScope): unknown {
  switch (expr.kind) {
    case 'literal':
      return expr.value;
    case 'column':
      return current.row[expr.resolvedIndex ?? -1];
    case 'star':
      return null;
    case 'unary': {
      if (expr.op === 'NOT') {
        const value = evalExpr(expr.operand, current);
        if (value === null || value === undefined) return null;
        return !value;
      }
      const value = evalExpr(expr.operand, current);
      if (value === null || value === undefined) return null;
      const numeric = toNumber(value);
      if (numeric === null) return null;
      return expr.op === '-' ? -numeric : numeric;
    }
    case 'function': {
      if (expr.aggId !== undefined) {
        const value = current.aggregates.get(expr.aggId);
        return value === undefined ? null : value;
      }
      const args = expr.args.map((arg) => evalExpr(arg, current));
      const argTypes = expr.args.map((arg) => inferExprType(arg, scalarReturnType));
      return callScalarFunction(expr.name, args, argTypes, expr.pos);
    }
    case 'case': {
      if (expr.operand) {
        const operand = evalExpr(expr.operand, current);
        for (const branch of expr.whens) {
          const whenValue = evalExpr(branch.when, current);
          if (operand !== null && operand !== undefined && compareValues(operand, whenValue) === 0) {
            return evalExpr(branch.then, current);
          }
        }
      } else {
        for (const branch of expr.whens) {
          const whenValue = evalExpr(branch.when, current);
          if (whenValue !== null && whenValue !== undefined && whenValue !== false) {
            return evalExpr(branch.then, current);
          }
        }
      }
      return expr.else ? evalExpr(expr.else, current) : null;
    }
    case 'cast':
      return castValue(evalExpr(expr.expr, current), expr.toType);
    case 'isnull': {
      const value = evalExpr(expr.expr, current);
      const isNull = value === null || value === undefined;
      return expr.negated ? !isNull : isNull;
    }
    case 'in': {
      const value = evalExpr(expr.expr, current);
      if (value === null || value === undefined) return null;
      const found = expr.list.some((item) => compareValues(value, evalExpr(item, current)) === 0);
      return expr.negated ? !found : found;
    }
    case 'between': {
      const value = evalExpr(expr.expr, current);
      const low = evalExpr(expr.low, current);
      const high = evalExpr(expr.high, current);
      if (value === null || value === undefined || low === null || high === null) return null;
      const inside = compareValues(value, low) >= 0 && compareValues(value, high) <= 0;
      return expr.negated ? !inside : inside;
    }
    case 'binary':
      return evalBinary(expr, current);
    default:
      return null;
  }
}

function evalBinary(expr: Extract<Expr, { kind: 'binary' }>, current: EvalScope): unknown {
  const op = expr.op;

  if (op === 'AND') {
    const left = evalExpr(expr.left, current);
    if (left === false) return false;
    const right = evalExpr(expr.right, current);
    if (right === false) return false;
    if (left === null || left === undefined || right === null || right === undefined) return null;
    return Boolean(left) && Boolean(right);
  }
  if (op === 'OR') {
    const left = evalExpr(expr.left, current);
    if (left === true) return true;
    const right = evalExpr(expr.right, current);
    if (right === true) return true;
    if (left === null || left === undefined || right === null || right === undefined) return null;
    return Boolean(left) || Boolean(right);
  }
  if (op === 'LIKE') {
    const left = evalExpr(expr.left, current);
    const right = evalExpr(expr.right, current);
    if (left === null || left === undefined || right === null || right === undefined) return null;
    return likeMatches(String(left), String(right));
  }

  const left = evalExpr(expr.left, current);
  const right = evalExpr(expr.right, current);

  if (op === '+' || op === '-' || op === '*' || op === '/' || op === '%') {
    if (left === null || left === undefined || right === null || right === undefined) return null;
    const leftNumber = toNumber(left);
    const rightNumber = toNumber(right);
    if (leftNumber === null || rightNumber === null) return null;
    switch (op) {
      case '+':
        return leftNumber + rightNumber;
      case '-':
        return leftNumber - rightNumber;
      case '*':
        return leftNumber * rightNumber;
      case '/':
        if (rightNumber === 0) {
          throw new SqlError('DIVISION_BY_ZERO', 'Division by zero.', expr.pos);
        }
        return leftNumber / rightNumber;
      default:
        if (rightNumber === 0) {
          throw new SqlError('DIVISION_BY_ZERO', 'Division by zero.', expr.pos);
        }
        return leftNumber % rightNumber;
    }
  }

  if (left === null || left === undefined || right === null || right === undefined) return null;
  const comparison = compareValues(left, right);
  switch (op) {
    case '=':
      return comparison === 0;
    case '!=':
      return comparison !== 0;
    case '<':
      return comparison < 0;
    case '<=':
      return comparison <= 0;
    case '>':
      return comparison > 0;
    default:
      return comparison >= 0;
  }
}

// ------------------------------------------------------------ table sources

interface ResolvedTable {
  catalog: string;
  schema: string;
  name: string;
  columns: { name: string; type: ColumnType }[];
  rows: unknown[][];
  format: string;
}

function tableNotFound(name: string, pos: number): SqlError {
  return new SqlError(
    'TABLE_OR_VIEW_NOT_FOUND',
    `The table or view \`${name}\` cannot be found.`,
    pos,
  );
}

function resolveTable(parts: string[], ctx: ExecutionContext, pos: number): ResolvedTable {
  const name = parts[parts.length - 1];
  const candidates: string[] = [];

  if (parts.length >= 3) {
    candidates.push(parts.slice(-3).join('.'));
  } else if (parts.length === 2) {
    candidates.push(`${ctx.currentCatalog}.${parts[0]}.${parts[1]}`);
    for (const catalog of getCatalogs()) {
      candidates.push(`${catalog.name}.${parts[0]}.${parts[1]}`);
    }
  } else {
    candidates.push(`${ctx.currentCatalog}.${ctx.currentSchema}.${name}`);
    candidates.push(`${ctx.defaultCatalog}.${ctx.defaultSchema}.${name}`);
  }

  const seen = new Set<string>();
  for (const candidate of candidates) {
    const normalized = candidate.toLowerCase();
    if (seen.has(normalized)) continue;
    seen.add(normalized);
    const [catalog, schema, table] = candidate.split('.');
    const resolved = loadTable(catalog, schema, table, ctx);
    if (resolved) return resolved;
  }

  // Fall back to a unique match across every catalog and schema.
  const matches: { catalog: string; schema: string; table: string }[] = [];
  for (const catalog of getCatalogs()) {
    for (const candidateSchema of catalog.schemas) {
      for (const candidateTable of candidateSchema.tables) {
        if (candidateTable.name.toLowerCase() === name.toLowerCase()) {
          matches.push({
            catalog: candidateTable.catalog,
            schema: candidateTable.schema,
            table: candidateTable.name,
          });
        }
      }
    }
  }

  if (matches.length === 1) {
    const match = matches[0];
    const resolved = loadTable(match.catalog, match.schema, match.table, ctx);
    if (resolved) return resolved;
  }
  if (matches.length > 1) {
    throw new SqlError(
      'TABLE_OR_VIEW_NOT_FOUND',
      `The table or view \`${name}\` is ambiguous, it exists in ${matches.length} schemas.`,
      pos,
    );
  }

  throw tableNotFound(name, pos);
}

function loadTable(
  catalog: string,
  schema: string,
  table: string,
  ctx: ExecutionContext,
): ResolvedTable | null {
  const sessionTable = getSessionTable(catalog, schema, table);
  if (sessionTable) {
    return {
      catalog: sessionTable.catalog,
      schema: sessionTable.schema,
      name: sessionTable.name,
      columns: sessionTable.columns.map((column) => ({ name: column.name, type: column.type })),
      rows: sessionTable.rows,
      format: 'delta',
    };
  }

  const sessionView = getSessionView(catalog, schema, table);
  if (sessionView) {
    const executed = executeSelectSql(sessionView.sql, ctx);
    return {
      catalog: sessionView.catalog,
      schema: sessionView.schema,
      name: sessionView.name,
      columns: executed.columns,
      rows: executed.rows,
      format: 'view',
    };
  }

  const meta = findTable(catalog, schema, table);
  if (!meta) return null;
  const rows = getTableRows(meta.catalog, meta.schema, meta.name);
  if (!rows) return null;
  return {
    catalog: meta.catalog,
    schema: meta.schema,
    name: meta.name,
    columns: meta.columns.map((column) => ({ name: column.name, type: column.type })),
    rows,
    format: meta.format,
  };
}

function inferTypeOfValue(value: unknown): ColumnType {
  if (value === null || value === undefined) return 'null';
  if (typeof value === 'boolean') return 'boolean';
  if (typeof value === 'number') return Number.isInteger(value) ? 'int' : 'double';
  if (Array.isArray(value)) return 'array';
  return 'string';
}

function resolveSource(source: TableSource, ctx: ExecutionContext): Relation {
  if (source.kind === 'table') {
    const parts = source.nameParts ?? [];
    const table = resolveTable(parts, ctx, source.pos);
    const tableKey = source.alias ?? table.name;
    const tablePath = `${table.catalog}.${table.schema}.${table.name}`;
    return {
      columns: table.columns.map((column) => ({
        name: column.name,
        type: column.type,
        tableKey,
        tablePath,
      })),
      rows: table.rows,
    };
  }

  if (source.kind === 'range') {
    const MAX_RANGE_ROWS = 100_000;
    const args = (source.args ?? []).map((arg) => evalExpr(arg, scope([])));
    const numbers = args.map((value) => toNumber(value) ?? 0);
    let start = 0;
    let end = 0;
    let step = 1;
    if (numbers.length === 1) {
      end = numbers[0];
    } else if (numbers.length >= 2) {
      start = numbers[0];
      end = numbers[1];
      step = numbers[2] ?? 1;
    }
    if (step === 0) {
      throw new SqlError('INVALID_ARGUMENT', 'range() 步长不能为 0。', source.pos);
    }
    const estimated =
      step > 0 && end > start
        ? Math.ceil((end - start) / step)
        : step < 0 && start > end
          ? Math.ceil((start - end) / -step)
          : 0;
    if (estimated > MAX_RANGE_ROWS) {
      throw new SqlError(
        'RANGE_TOO_LARGE',
        `range() 最多允许生成 ${MAX_RANGE_ROWS} 行，当前请求约 ${estimated} 行。`,
        source.pos,
      );
    }
    const rows: unknown[][] = [];
    if (step > 0) {
      for (let value = start; value < end; value += step) rows.push([value]);
    } else if (step < 0) {
      for (let value = start; value > end; value += step) rows.push([value]);
    }
    const tableKey = source.alias ?? 'range';
    return {
      columns: [{ name: 'id', type: 'bigint', tableKey, tablePath: tableKey }],
      rows,
    };
  }

  const rows = (source.rows ?? []).map((row) => row.map((item) => evalExpr(item, scope([]))));
  const width = rows.reduce((max, row) => Math.max(max, row.length), 0);
  const names = source.columnAliases ?? Array.from({ length: width }, (_, index) => `col${index + 1}`);
  const tableKey = source.alias ?? 'values';
  return {
    columns: names.map((name, index) => ({
      name,
      type: inferTypeOfValue(rows.find((row) => row.length > index)?.[index]),
      tableKey,
      tablePath: tableKey,
    })),
    rows,
  };
}

// -------------------------------------------------------------------- joins

function conjuncts(expr: Expr | null): Expr[] {
  if (!expr) return [];
  if (expr.kind === 'binary' && expr.op === 'AND') {
    return [...conjuncts(expr.left), ...conjuncts(expr.right)];
  }
  return [expr];
}

function resolvedIndexOf(expr: Expr): number {
  if (expr.kind === 'column' && expr.resolvedIndex !== undefined) return expr.resolvedIndex;
  return -1;
}

function joinRelations(left: Relation, right: Relation, join: JoinClause): Relation {
  const combined: PlanColumn[] = [...left.columns, ...right.columns];
  const on = join.on;
  if (on) resolveColumn(combined, on);

  const leftLength = left.columns.length;
  const nullsRight = new Array<unknown>(right.columns.length).fill(null);
  const nullsLeft = new Array<unknown>(left.columns.length).fill(null);
  const rows: unknown[][] = [];

  if (join.joinType === 'cross' || !on) {
    for (const leftRow of left.rows) {
      for (const rightRow of right.rows) {
        rows.push([...leftRow, ...rightRow]);
      }
    }
    return { columns: combined, rows };
  }

  // Equality conditions that can be answered with a hash join.
  const keys: { left: number; right: number }[] = [];
  for (const part of conjuncts(on)) {
    if (part.kind !== 'binary' || part.op !== '=') continue;
    const leftIndex = resolvedIndexOf(part.left);
    const rightIndex = resolvedIndexOf(part.right);
    if (leftIndex < 0 || rightIndex < 0) continue;
    const leftIsLeft = leftIndex < leftLength;
    const rightIsLeft = rightIndex < leftLength;
    if (leftIsLeft === rightIsLeft) continue;
    keys.push(
      leftIsLeft
        ? { left: leftIndex, right: rightIndex - leftLength }
        : { left: rightIndex, right: leftIndex - leftLength },
    );
  }

  if (!keys.length) {
    const matchedRight = new Set<number>();
    left.rows.forEach((leftRow) => {
      let matched = false;
      right.rows.forEach((rightRow, rightIndex) => {
        const combinedRow = [...leftRow, ...rightRow];
        if (!isTrue(evalExpr(on, scope(combinedRow)))) return;
        matched = true;
        matchedRight.add(rightIndex);
        rows.push(combinedRow);
      });
      if (!matched && (join.joinType === 'left' || join.joinType === 'full')) {
        rows.push([...leftRow, ...nullsRight]);
      }
    });
    if (join.joinType === 'right' || join.joinType === 'full') {
      right.rows.forEach((rightRow, index) => {
        if (!matchedRight.has(index)) rows.push([...nullsLeft, ...rightRow]);
      });
    }
    return { columns: combined, rows };
  }

  const hash = new Map<string, number[]>();
  right.rows.forEach((rightRow, index) => {
    const values = keys.map((key) => rightRow[key.right]);
    if (values.some((value) => value === null || value === undefined)) return;
    const hashKey = serializeKey(values);
    const bucket = hash.get(hashKey);
    if (bucket) bucket.push(index);
    else hash.set(hashKey, [index]);
  });

  const matchedRight = new Set<number>();
  for (const leftRow of left.rows) {
    const values = keys.map((key) => leftRow[key.left]);
    const hasNull = values.some((value) => value === null || value === undefined);
    const bucket = hasNull ? undefined : hash.get(serializeKey(values));
    if (!bucket || !bucket.length) {
      if (join.joinType === 'left' || join.joinType === 'full') {
        rows.push([...leftRow, ...nullsRight]);
      }
      continue;
    }
    for (const rightIndex of bucket) {
      const combinedRow = [...leftRow, ...right.rows[rightIndex]];
      if (!isTrue(evalExpr(on, scope(combinedRow)))) continue;
      matchedRight.add(rightIndex);
      rows.push(combinedRow);
    }
  }

  if (join.joinType === 'right' || join.joinType === 'full') {
    right.rows.forEach((rightRow, index) => {
      if (!matchedRight.has(index)) rows.push([...nullsLeft, ...rightRow]);
    });
  }

  return { columns: combined, rows };
}

// ------------------------------------------------------------------- select

function collectAggregates(expr: Expr, calls: AggregateCall[], counter: { value: number }): void {
  switch (expr.kind) {
    case 'function': {
      if (AGGREGATE_FUNCTIONS.has(expr.name.toLowerCase())) {
        if (expr.aggId === undefined) {
          expr.aggId = counter.value;
          counter.value += 1;
          calls.push({
            id: expr.aggId,
            name: expr.name.toLowerCase(),
            arg: expr.args[0] ?? null,
            distinct: expr.distinct,
            star: expr.star,
          });
        }
        return;
      }
      expr.args.forEach((arg) => collectAggregates(arg, calls, counter));
      return;
    }
    case 'binary':
      collectAggregates(expr.left, calls, counter);
      collectAggregates(expr.right, calls, counter);
      return;
    case 'unary':
      collectAggregates(expr.operand, calls, counter);
      return;
    case 'case':
      if (expr.operand) collectAggregates(expr.operand, calls, counter);
      expr.whens.forEach((branch) => {
        collectAggregates(branch.when, calls, counter);
        collectAggregates(branch.then, calls, counter);
      });
      if (expr.else) collectAggregates(expr.else, calls, counter);
      return;
    case 'cast':
      collectAggregates(expr.expr, calls, counter);
      return;
    case 'isnull':
      collectAggregates(expr.expr, calls, counter);
      return;
    case 'in':
      collectAggregates(expr.expr, calls, counter);
      expr.list.forEach((item) => collectAggregates(item, calls, counter));
      return;
    case 'between':
      collectAggregates(expr.expr, calls, counter);
      collectAggregates(expr.low, calls, counter);
      collectAggregates(expr.high, calls, counter);
      return;
    default:
      return;
  }
}

function computeAggregates(calls: AggregateCall[], rows: unknown[][]): Map<number, unknown> {
  const result = new Map<number, unknown>();
  for (const call of calls) {
    if (call.star) {
      result.set(call.id, rows.length);
      continue;
    }
    const argument = call.arg;
    if (!argument) {
      result.set(call.id, call.name === 'count' ? rows.length : null);
      continue;
    }
    const values = rows.map((row) => evalExpr(argument, scope(row)));
    const nonNull = values.filter((value) => value !== null && value !== undefined);
    switch (call.name) {
      case 'count': {
        if (!call.distinct) {
          result.set(call.id, nonNull.length);
          break;
        }
        const distinct = new Set(nonNull.map((value) => `${typeof value}:${String(value)}`));
        result.set(call.id, distinct.size);
        break;
      }
      case 'sum': {
        if (!nonNull.length) {
          result.set(call.id, null);
          break;
        }
        let sum = 0;
        for (const value of nonNull) sum += toNumber(value) ?? 0;
        // Decimal columns keep their scale so that the sum stays readable.
        const argumentType = inferExprType(argument, scalarReturnType);
        result.set(call.id, argumentType === 'decimal' ? Math.round(sum * 100) / 100 : sum);
        break;
      }
      case 'avg': {
        if (!nonNull.length) {
          result.set(call.id, null);
          break;
        }
        let sum = 0;
        for (const value of nonNull) sum += toNumber(value) ?? 0;
        result.set(call.id, sum / nonNull.length);
        break;
      }
      case 'min':
      case 'max': {
        if (!nonNull.length) {
          result.set(call.id, null);
          break;
        }
        const best = nonNull.reduce((current, value) => {
          const comparison = compareValues(value, current);
          if (call.name === 'min') return comparison < 0 ? value : current;
          return comparison > 0 ? value : current;
        });
        result.set(call.id, best);
        break;
      }
      case 'stddev': {
        if (nonNull.length < 2) {
          result.set(call.id, null);
          break;
        }
        const numbers = nonNull.map((value) => toNumber(value) ?? 0);
        const mean = numbers.reduce((total, value) => total + value, 0) / numbers.length;
        const variance =
          numbers.reduce((total, value) => total + (value - mean) ** 2, 0) / (numbers.length - 1);
        result.set(call.id, Math.sqrt(variance));
        break;
      }
      default:
        result.set(call.id, null);
    }
  }
  return result;
}

function matchesQualifier(column: PlanColumn, qualifier: string): boolean {
  const wanted = qualifier.toLowerCase();
  return (
    column.tableKey.toLowerCase() === wanted ||
    column.tablePath.toLowerCase().split('.').pop() === wanted
  );
}

function expandOutputColumns(items: SelectItem[], relation: Relation): OutputColumn[] {
  const columns: OutputColumn[] = [];
  for (const item of items) {
    if (item.star) {
      relation.columns.forEach((column, index) => {
        if (item.qualifier && !matchesQualifier(column, item.qualifier)) return;
        columns.push({ name: column.name, type: column.type, expr: null, baseIndex: index });
      });
      continue;
    }
    resolveColumn(relation.columns, item.expr);
    const name =
      item.alias ??
      (item.expr.kind === 'column'
        ? item.expr.parts[item.expr.parts.length - 1]
        : renderExpr(item.expr));
    columns.push({
      name,
      type: inferExprType(item.expr, scalarReturnType),
      expr: item.expr,
      baseIndex: -1,
    });
  }
  return columns;
}

function resolveGroupBy(
  groupBy: Expr[],
  items: SelectItem[],
  outputColumns: OutputColumn[],
  relation: Relation,
): Expr[] {
  const expressions: Expr[] = [];
  for (const item of groupBy) {
    if (item.kind === 'literal' && typeof item.value === 'number') {
      const ordinal = Math.trunc(item.value);
      const source = items[ordinal - 1];
      if (!source || source.star) {
        throw new SqlError(
          'PARSE_SYNTAX_ERROR',
          `GROUP BY position ${ordinal} is not in the select list.`,
          item.pos,
        );
      }
      expressions.push(source.expr);
      continue;
    }
    if (item.kind === 'column' && item.parts.length === 1) {
      const alias = item.parts[0].toLowerCase();
      const match = outputColumns.find((column) => column.name.toLowerCase() === alias);
      if (match && match.expr) {
        expressions.push(match.expr);
        continue;
      }
    }
    resolveColumn(relation.columns, item);
    expressions.push(item);
  }
  return expressions;
}

function resolveSortKeys(
  orderBy: SelectStatement['orderBy'],
  outputColumns: OutputColumn[],
  relation: Relation,
  allowBase: boolean,
): SortKey[] {
  const keys: SortKey[] = [];
  for (const item of orderBy) {
    const base = { asc: item.asc, nullsFirst: item.nullsFirst };
    if (item.expr.kind === 'literal' && typeof item.expr.value === 'number') {
      keys.push({ kind: 'ordinal', index: Math.trunc(item.expr.value) - 1, expr: null, ...base });
      continue;
    }
    if (item.expr.kind === 'column' && item.expr.parts.length === 1) {
      const alias = item.expr.parts[0].toLowerCase();
      const index = outputColumns.findIndex((column) => column.name.toLowerCase() === alias);
      if (index >= 0) {
        keys.push({ kind: 'output', index, expr: null, ...base });
        continue;
      }
    }
    if (allowBase) {
      resolveColumn(relation.columns, item.expr);
      keys.push({ kind: 'base', index: -1, expr: item.expr, ...base });
      continue;
    }
    const index = outputColumns.findIndex(
      (column) => column.name.toLowerCase() === renderExpr(item.expr).toLowerCase(),
    );
    if (index < 0) {
      throw new SqlError(
        'UNRESOLVED_COLUMN',
        `A column or function parameter with name \`${renderExpr(item.expr)}\` cannot be resolved.`,
        item.expr.pos,
      );
    }
    keys.push({ kind: 'output', index, expr: null, ...base });
  }
  return keys;
}

function buildRelation(from: SelectStatement['from'], ctx: ExecutionContext): Relation {
  if (!from) return { columns: [], rows: [[]] };
  let relation = resolveSource(from.source, ctx);
  for (const join of from.joins) {
    const right = resolveSource(join.source, ctx);
    relation = joinRelations(relation, right, join);
  }
  return relation;
}

function executeSelectBody(
  statement: SelectStatement,
  ctx: ExecutionContext,
  allowBaseOrder: boolean,
): SelectOutput {
  const relation = buildRelation(statement.from, ctx);
  let baseRows = relation.rows;

  if (statement.where) {
    resolveColumn(relation.columns, statement.where);
    baseRows = baseRows.filter((row) => isTrue(evalExpr(statement.where as Expr, scope(row))));
  }

  const outputColumns = expandOutputColumns(statement.items, relation);

  const sortKeys = resolveSortKeys(statement.orderBy, outputColumns, relation, allowBaseOrder);

  const calls: AggregateCall[] = [];
  const counter = { value: 0 };
  outputColumns.forEach((column) => {
    if (column.expr) collectAggregates(column.expr, calls, counter);
  });
  if (statement.having) {
    collectAggregates(statement.having, calls, counter);
    resolveColumn(relation.columns, statement.having);
  }
  for (const key of sortKeys) {
    if (key.kind === 'base' && key.expr) {
      collectAggregates(key.expr, calls, counter);
    }
  }

  const groupExpressions = resolveGroupBy(
    statement.groupBy,
    statement.items,
    outputColumns,
    relation,
  );

  const rows: unknown[][] = [];
  const resultBaseRows: unknown[][] = [];
  const resultAggregates: Map<number, unknown>[] = [];
  const isGrouped = calls.length > 0 || groupExpressions.length > 0 || Boolean(statement.having);

  if (isGrouped) {
    const groups = new Map<string, unknown[][]>();
    for (const row of baseRows) {
      const key = serializeKey(groupExpressions.map((expr) => evalExpr(expr, scope(row))));
      const bucket = groups.get(key);
      if (bucket) bucket.push(row);
      else groups.set(key, [row]);
    }
    // 无 GROUP BY 的全局聚合在 0 行输入时仍需返回 1 行（如 SELECT count(*) WHERE 1=0 -> 0）
    if (groups.size === 0 && groupExpressions.length === 0 && calls.length > 0) {
      groups.set('__global__', []);
    }
    for (const group of groups.values()) {
      const aggregates = computeAggregates(calls, group);
      const first = group[0] ?? [];
      if (statement.having && !isTrue(evalExpr(statement.having, scope(first, aggregates)))) {
        continue;
      }
      rows.push(
        outputColumns.map((column) =>
          column.expr ? evalExpr(column.expr, scope(first, aggregates)) : first[column.baseIndex],
        ),
      );
      resultBaseRows.push(first);
      resultAggregates.push(aggregates);
    }
  } else {
    for (const row of baseRows) {
      rows.push(
        outputColumns.map((column) =>
          column.expr ? evalExpr(column.expr, scope(row)) : row[column.baseIndex],
        ),
      );
      resultBaseRows.push(row);
      resultAggregates.push(EMPTY_AGGREGATES);
    }
  }

  let finalRows = rows;
  let finalBaseRows = resultBaseRows;
  let finalAggregates = resultAggregates;
  if (statement.distinct) {
    const seen = new Set<string>();
    finalRows = [];
    finalBaseRows = [];
    finalAggregates = [];
    rows.forEach((row, index) => {
      const key = serializeKey(row);
      if (seen.has(key)) return;
      seen.add(key);
      finalRows.push(row);
      finalBaseRows.push(resultBaseRows[index]);
      finalAggregates.push(resultAggregates[index]);
    });
  }

  return {
    columns: outputColumns,
    rows: finalRows,
    baseRows: finalBaseRows,
    rowAggregates: finalAggregates,
    sortKeys,
  };
}

function sortValue(output: SelectOutput, rowIndex: number, key: SortKey): unknown {
  if (key.kind === 'ordinal' || key.kind === 'output') return output.rows[rowIndex][key.index];
  const baseRow = output.baseRows[rowIndex] ?? [];
  const aggregates = output.rowAggregates?.[rowIndex] ?? EMPTY_AGGREGATES;
  return key.expr ? evalExpr(key.expr, scope(baseRow, aggregates)) : null;
}

function compareForSort(left: unknown, right: unknown, asc: boolean, nullsFirst: boolean): number {
  const leftNull = left === null || left === undefined;
  const rightNull = right === null || right === undefined;
  if (leftNull && rightNull) return 0;
  if (leftNull) return nullsFirst ? -1 : 1;
  if (rightNull) return nullsFirst ? 1 : -1;
  const comparison = compareValues(left, right);
  return asc ? comparison : -comparison;
}

function sortRows(output: SelectOutput, keys: SortKey[]): unknown[][] {
  if (!keys.length) return output.rows;
  const indexed = output.rows.map((row, index) => ({ row, index }));
  indexed.sort((a, b) => {
    for (const key of keys) {
      const comparison = compareForSort(
        sortValue(output, a.index, key),
        sortValue(output, b.index, key),
        key.asc,
        key.nullsFirst,
      );
      if (comparison !== 0) return comparison;
    }
    return a.index - b.index;
  });
  return indexed.map((entry) => entry.row);
}

function evaluateCountExpression(expr: Expr | null): number {
  if (!expr) return 0;
  const value = evalExpr(expr, scope([]));
  const numeric = toNumber(value);
  if (numeric === null) return 0;
  return Math.max(0, Math.trunc(numeric));
}

export interface SelectResult {
  columns: QueryResultColumn[];
  rows: unknown[][];
}

/** Runs a standalone SELECT, used to resolve session views. */
export function executeSelectSql(sql: string, ctx: ExecutionContext): SelectResult {
  const statement = parseStatement(sql, 0, ctx.parameters);
  if (statement.kind !== 'select') {
    throw new SqlError('UNSUPPORTED_STATEMENT', 'Only SELECT statements are supported here.', 0);
  }
  const executed = executeSelectStatement(statement, ctx, undefined);
  return { columns: executed.columns, rows: executed.rows };
}

/** Flattens `A UNION B UNION C` into the list of its selects and their operators. */
function flattenUnion(statement: SelectStatement): {
  selects: SelectStatement[];
  allFlags: boolean[];
} {
  const selects: SelectStatement[] = [statement];
  const allFlags: boolean[] = [];
  let current = statement;
  while (current.union) {
    allFlags.push(current.union.all);
    current = current.union.next;
    selects.push(current);
  }
  return { selects, allFlags };
}

function executeSelectStatement(
  statement: SelectStatement,
  ctx: ExecutionContext,
  injectedLimit: number | undefined,
): ExecutedStatement {
  const chain = flattenUnion(statement);

  if (chain.selects.length === 1) {
    const output = executeSelectBody(statement, ctx, true);
    const rows = sortRows(output, output.sortKeys);
    const limitExpr = statement.limit;
    const offsetExpr = statement.offset;
    return finishSelect(output.columns, rows, limitExpr, offsetExpr, injectedLimit, Boolean(statement.limit));
  }

  const first = executeSelectBody(chain.selects[0], ctx, false);
  const columns = first.columns;
  let rows = first.rows;
  let sortKeys = first.sortKeys;
  let limitExpr = chain.selects[0].limit;
  let offsetExpr = chain.selects[0].offset;
  let hasOwnLimit = Boolean(chain.selects[0].limit);

  for (let index = 1; index < chain.selects.length; index += 1) {
    const body = executeSelectBody(chain.selects[index], ctx, false);
    if (body.columns.length !== columns.length) {
      throw new SqlError(
        'UNION_COLUMN_MISMATCH',
        `UNION queries must have the same number of columns. The first query has ${columns.length} columns, query ${index + 1} has ${body.columns.length}.`,
        chain.selects[index].pos,
      );
    }
    rows = [...rows, ...body.rows];
    if (!chain.allFlags[index - 1]) {
      const seen = new Set<string>();
      rows = rows.filter((row) => {
        const key = serializeKey(row);
        if (seen.has(key)) return false;
        seen.add(key);
        return true;
      });
    }
    // A trailing ORDER BY / LIMIT belongs to the whole union.
    if (body.sortKeys.length) sortKeys = body.sortKeys;
    if (chain.selects[index].limit) {
      limitExpr = chain.selects[index].limit;
      hasOwnLimit = true;
    }
    if (chain.selects[index].offset) offsetExpr = chain.selects[index].offset;
  }

  rows = sortRows({ columns, rows, baseRows: [], sortKeys }, sortKeys);
  return finishSelect(columns, rows, limitExpr, offsetExpr, injectedLimit, hasOwnLimit);
}

function finishSelect(
  columns: OutputColumn[],
  rows: unknown[][],
  limitExpr: Expr | null,
  offsetExpr: Expr | null,
  injectedLimit: number | undefined,
  hasOwnLimit: boolean,
): ExecutedStatement {
  let truncated = false;
  const offset = offsetExpr ? evaluateCountExpression(offsetExpr) : 0;
  const effectiveLimit = limitExpr ? evaluateCountExpression(limitExpr) : injectedLimit;

  let limited = rows;
  if (offset > 0) limited = limited.slice(offset);
  if (effectiveLimit !== undefined && effectiveLimit >= 0 && limited.length > effectiveLimit) {
    limited = limited.slice(0, effectiveLimit);
    truncated = hasOwnLimit ? false : true;
  }

  return {
    columns: columns.map((column) => ({ name: column.name, type: column.type })),
    rows: limited,
    truncated,
  };
}

// ---------------------------------------------------------------- statements

function showCatalogs(): ExecutedStatement {
  return {
    columns: [
      { name: 'catalog', type: 'string' },
      { name: 'comment', type: 'string' },
    ],
    rows: getCatalogs().map((catalog) => [catalog.name, catalog.comment ?? null]),
    truncated: false,
  };
}

function showSchemas(catalog: string | null): ExecutedStatement {
  const rows: unknown[][] = [];
  for (const candidate of getCatalogs()) {
    if (catalog && candidate.name.toLowerCase() !== catalog.toLowerCase()) continue;
    for (const schema of candidate.schemas) {
      rows.push([candidate.name, schema.name, schema.comment ?? null]);
    }
  }
  return {
    columns: [
      { name: 'catalog', type: 'string' },
      { name: 'schema', type: 'string' },
      { name: 'comment', type: 'string' },
    ],
    rows,
    truncated: false,
  };
}

function showTables(catalog: string | null, schema: string | null): ExecutedStatement {
  const rows: unknown[][] = [];
  for (const candidate of getCatalogs()) {
    if (catalog && candidate.name.toLowerCase() !== catalog.toLowerCase()) continue;
    for (const candidateSchema of candidate.schemas) {
      if (schema && candidateSchema.name.toLowerCase() !== schema.toLowerCase()) continue;
      for (const table of candidateSchema.tables) {
        rows.push([
          table.catalog,
          table.schema,
          table.name,
          table.kind,
          table.comment ?? null,
        ]);
      }
    }
  }
  return {
    columns: [
      { name: 'catalog', type: 'string' },
      { name: 'schema', type: 'string' },
      { name: 'tableName', type: 'string' },
      { name: 'kind', type: 'string' },
      { name: 'comment', type: 'string' },
    ],
    rows,
    truncated: false,
  };
}

function describeTable(parts: string[], ctx: ExecutionContext, pos: number): ExecutedStatement {
  const table = resolveTable(parts, ctx, pos);
  const meta = findTable(table.catalog, table.schema, table.name);
  return {
    columns: [
      { name: 'col_name', type: 'string' },
      { name: 'data_type', type: 'string' },
      { name: 'comment', type: 'string' },
    ],
    rows: table.columns.map((column) => [
      column.name,
      column.type.toUpperCase(),
      meta?.columns.find((candidate) => candidate.name === column.name)?.comment ?? null,
    ]),
    truncated: false,
  };
}

function resolveTargetName(
  parts: string[],
  ctx: ExecutionContext,
): { catalog: string; schema: string; name: string } {
  if (parts.length >= 3) {
    return { catalog: parts[0], schema: parts[1], name: parts[2] };
  }
  if (parts.length === 2) {
    return { catalog: ctx.currentCatalog, schema: parts[0], name: parts[1] };
  }
  return { catalog: ctx.currentCatalog, schema: ctx.currentSchema, name: parts[0] };
}

function createTable(statement: CreateStatement, ctx: ExecutionContext): ExecutedStatement {
  const target = resolveTargetName(statement.nameParts, ctx);
  const exists = hasSessionObject(target.catalog, target.schema, target.name);
  if (exists && !statement.replace) {
    if (statement.ifNotExists) return { columns: [], rows: [], truncated: false };
    throw new SqlError(
      'TABLE_ALREADY_EXISTS',
      `The table \`${target.catalog}.${target.schema}.${target.name}\` already exists.`,
      statement.pos,
    );
  }
  const executed = executeSelectStatement(statement.select, ctx, undefined);
  putSessionTable({
    catalog: target.catalog,
    schema: target.schema,
    name: target.name,
    columns: executed.columns.map((column) => ({ name: column.name, type: column.type, nullable: true })),
    rows: executed.rows,
    comment: 'Table created in this session',
    owner: 'you@example.com',
  });
  return { columns: [], rows: [], truncated: false };
}

function createView(statement: CreateStatement, ctx: ExecutionContext): ExecutedStatement {
  const target = resolveTargetName(statement.nameParts, ctx);
  const exists = hasSessionObject(target.catalog, target.schema, target.name);
  if (exists && !statement.replace) {
    if (statement.ifNotExists) return { columns: [], rows: [], truncated: false };
    throw new SqlError(
      'TABLE_ALREADY_EXISTS',
      `The view \`${target.catalog}.${target.schema}.${target.name}\` already exists.`,
      statement.pos,
    );
  }
  const executed = executeSelectStatement(statement.select, ctx, undefined);
  putSessionView({
    catalog: target.catalog,
    schema: target.schema,
    name: target.name,
    sql: ctx.sourceSql.slice(statement.selectStart, statement.selectEnd),
    columns: executed.columns.map((column) => ({ name: column.name, type: column.type, nullable: true })),
    owner: 'you@example.com',
    comment: 'View created in this session',
  });
  return { columns: [], rows: [], truncated: false };
}

function dropTable(
  statement: Extract<Statement, { kind: 'dropTable' }>,
  ctx: ExecutionContext,
): ExecutedStatement {  const target = resolveTargetName(statement.nameParts, ctx);
  const removed = dropSessionObject(target.catalog, target.schema, target.name);
  if (!removed && !statement.ifExists) {
    throw tableNotFound(target.name, statement.pos);
  }
  return { columns: [], rows: [], truncated: false };
}

/** Executes a parsed statement. */
export function executeStatement(
  statement: Statement,
  ctx: ExecutionContext,
  injectedLimit?: number,
): ExecutedStatement {
  switch (statement.kind) {
    case 'select':
      return executeSelectStatement(statement, ctx, injectedLimit);
    case 'showCatalogs':
      return showCatalogs();
    case 'showSchemas':
      return showSchemas(statement.catalog);
    case 'showTables':
      return showTables(statement.catalog, statement.schema);
    case 'describe':
      return describeTable(statement.nameParts, ctx, statement.pos);
    case 'explain':
      return {
        columns: [{ name: 'plan', type: 'string' }],
        rows: [[buildPlan(statement.statement, ctx)]],
        truncated: false,
      };
    case 'use': {
      const parts = statement.nameParts;
      if (parts.length >= 2) {
        setCurrentNamespace(parts[0], parts[1]);
        ctx.currentCatalog = parts[0];
        ctx.currentSchema = parts[1];
      } else {
        ctx.currentSchema = parts[0] ?? ctx.defaultSchema;
      }
      return { columns: [], rows: [], truncated: false };
    }
    case 'createTable':
      return createTable(statement, ctx);
    case 'createView':
      return createView(statement, ctx);
    case 'dropTable':
      return dropTable(statement, ctx);
    default:
      throw new SqlError('UNSUPPORTED_STATEMENT', 'Unsupported statement.', 0);
  }
}

/** Builds a short, readable physical plan for a statement. */
export function buildPlan(statement: Statement, ctx: ExecutionContext): string {
  if (statement.kind !== 'select') {
    return ['== Physical Plan ==', `* ${statement.kind}`].join('\n');
  }

  const select = statement;
  const scans: string[] = [];
  const joins: string[] = [];

  const describeSource = (source: TableSource): void => {
    if (source.kind === 'table') {
      const parts = source.nameParts ?? [];
      let format = 'parquet';
      let path = parts.join('.');
      try {
        const resolved = resolveTable(parts, ctx, 0);
        format = resolved.format;
        path = `${resolved.catalog}.${resolved.schema}.${resolved.name}`;
      } catch {
        // The plan still shows the requested path when the table is unknown.
      }
      scans.push(`* Scan ${format} ${path}`);
      return;
    }
    if (source.kind === 'range') {
      scans.push('* Scan Range');
      return;
    }
    scans.push('* Scan InlineTable');
  };

  if (select.from) {
    describeSource(select.from.source);
    for (const join of select.from.joins) {
      describeSource(join.source);
      const joinType =
        join.joinType === 'left'
          ? 'LeftOuter'
          : join.joinType === 'right'
            ? 'RightOuter'
            : join.joinType === 'full'
              ? 'FullOuter'
              : join.joinType === 'cross'
                ? 'Cartesian'
                : 'Inner';
      joins.push(`* HashJoin: ${joinType}`);
    }
  }

  const lines: string[] = ['== Physical Plan =='];
  if (select.orderBy.length) {
    lines.push(
      `* Sort: ${select.orderBy
        .map((item) => `${renderExpr(item.expr)} ${item.asc ? 'ASC' : 'DESC'}`)
        .join(', ')}`,
    );
  }
  if (select.where) lines.push(`* Filter: ${renderExpr(select.where)}`);
  if (select.groupBy.length) {
    lines.push(`* Aggregate: group by ${select.groupBy.map(renderExpr).join(', ')}`);
  }
  if (select.having) lines.push(`* Filter: ${renderExpr(select.having)}`);
  if (select.limit) lines.push(`* Limit: ${renderExpr(select.limit)}`);
  lines.push(...joins);
  lines.push('* ColumnarToRow');
  lines.push(...scans);

  return lines.join('\n');
}

/** Creates the execution context used by the public API. */
export function createExecutionContext(options: {
  defaultCatalog?: string;
  defaultSchema?: string;
  parameters?: ParameterValues;
  sourceSql?: string;
}): ExecutionContext {
  const namespace = getCurrentNamespace();
  return {
    defaultCatalog: options.defaultCatalog ?? 'workspace',
    defaultSchema: options.defaultSchema ?? 'default',
    parameters: options.parameters ?? {},
    currentCatalog: namespace.catalog ?? options.defaultCatalog ?? 'workspace',
    currentSchema: namespace.schema ?? options.defaultSchema ?? 'default',
    sourceSql: options.sourceSql ?? '',
  };
}
