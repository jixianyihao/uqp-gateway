import type { ColumnType } from '../types';
import { SqlError } from './parser';

export const AGGREGATE_FUNCTIONS = new Set(['count', 'sum', 'avg', 'min', 'max', 'stddev']);

export const SCALAR_FUNCTIONS = [
  'abs', 'array_contains', 'ceil', 'coalesce', 'concat', 'concat_ws', 'current_date',
  'current_timestamp', 'date_add', 'date_sub', 'datediff', 'date_trunc', 'day',
  'dayofweek', 'element_at', 'floor', 'greatest', 'hour', 'if', 'iff', 'isnull',
  'isnotnull', 'json_extract', 'least', 'length', 'like', 'lower', 'ltrim', 'minute',
  'mod', 'month', 'nvl', 'nullif', 'pow', 'rand', 'regexp_extract', 'replace', 'round',
  'rtrim', 'second', 'size', 'sqrt', 'substr', 'substring', 'to_date', 'to_timestamp',
  'trim', 'upper', 'year',
];

const FUNCTION_SET = new Set<string>([...AGGREGATE_FUNCTIONS, ...SCALAR_FUNCTIONS]);

export function isKnownFunction(name: string): boolean {
  return FUNCTION_SET.has(name.toLowerCase());
}

function pad(value: number): string {
  return `${value}`.padStart(2, '0');
}

export function formatDateUtc(date: Date): string {
  return `${date.getUTCFullYear()}-${pad(date.getUTCMonth() + 1)}-${pad(date.getUTCDate())}`;
}

export function formatTimestampUtc(date: Date): string {
  return `${formatDateUtc(date)} ${pad(date.getUTCHours())}:${pad(date.getUTCMinutes())}:${pad(date.getUTCSeconds())}`;
}

/** Parses the internal date / timestamp representations into a UTC date. */
export function parseTemporal(value: unknown): Date | null {
  if (value instanceof Date) return Number.isNaN(value.getTime()) ? null : value;
  if (typeof value !== 'string') return null;
  const text = value.trim();
  const dateOnly = /^(\d{4})-(\d{2})-(\d{2})$/.exec(text);
  if (dateOnly) {
    return new Date(Date.UTC(Number(dateOnly[1]), Number(dateOnly[2]) - 1, Number(dateOnly[3])));
  }
  const stamp = /^(\d{4})-(\d{2})-(\d{2})[ T](\d{2}):(\d{2}):(\d{2})/.exec(text);
  if (stamp) {
    return new Date(
      Date.UTC(
        Number(stamp[1]),
        Number(stamp[2]) - 1,
        Number(stamp[3]),
        Number(stamp[4]),
        Number(stamp[5]),
        Number(stamp[6]),
      ),
    );
  }
  const parsed = new Date(text);
  return Number.isNaN(parsed.getTime()) ? null : parsed;
}

function toNumber(value: unknown): number | null {
  if (typeof value === 'number') return value;
  if (typeof value === 'string' && value.trim() !== '') {
    const parsed = Number(value);
    return Number.isNaN(parsed) ? null : parsed;
  }
  if (typeof value === 'boolean') return value ? 1 : 0;
  return null;
}

function toText(value: unknown): string | null {
  if (value === null || value === undefined) return null;
  if (typeof value === 'string') return value;
  if (typeof value === 'number' || typeof value === 'boolean') return String(value);
  return JSON.stringify(value);
}

function asArray(value: unknown): unknown[] | null {
  return Array.isArray(value) ? value : null;
}

function compareValues(left: unknown, right: unknown): number {
  if (left === null || left === undefined) return right === null || right === undefined ? 0 : -1;
  if (right === null || right === undefined) return 1;
  const leftNumber = typeof left === 'number' ? left : null;
  const rightNumber = typeof right === 'number' ? right : null;
  if (leftNumber !== null && rightNumber !== null) return leftNumber - rightNumber;
  const leftText = toText(left);
  const rightText = toText(right);
  if (leftText === null || rightText === null) return 0;
  return leftText < rightText ? -1 : leftText > rightText ? 1 : 0;
}

function likeMatches(value: string, pattern: string): boolean {
  const escaped = pattern.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  const regex = new RegExp(`^${escaped.replace(/%/g, '.*').replace(/_/g, '.')}$`, 's');
  return regex.test(value);
}

function jsonPath(json: string, path: string): string | null {
  const keys = path
    .replace(/^\$\.?/, '')
    .split('.')
    .filter((key) => key.length > 0);
  if (!keys.length) return json;
  let current: unknown;
  try {
    current = JSON.parse(json);
  } catch {
    return null;
  }
  for (const key of keys) {
    if (current === null || typeof current !== 'object') return null;
    current = (current as Record<string, unknown>)[key];
  }
  if (current === undefined || current === null) return null;
  return typeof current === 'string' ? current : JSON.stringify(current);
}

/** Result type of a scalar function. */
export function scalarReturnType(name: string, argTypes: ColumnType[]): ColumnType {
  const key = name.toLowerCase();
  switch (key) {
    case 'count':
      return 'bigint';
    case 'sum':
      return argTypes[0] === 'int' || argTypes[0] === 'bigint'
        ? 'bigint'
        : argTypes[0] === 'decimal'
          ? 'decimal'
          : 'double';
    case 'avg':
    case 'stddev':
      return 'double';
    case 'min':
    case 'max':
      return argTypes[0] ?? 'null';
    case 'upper':
    case 'lower':
    case 'trim':
    case 'ltrim':
    case 'rtrim':
    case 'length':
    case 'substr':
    case 'substring':
    case 'concat':
    case 'concat_ws':
    case 'replace':
    case 'json_extract':
    case 'regexp_extract':
      return 'string';
    case 'coalesce':
    case 'nullif':
    case 'nvl':
    case 'greatest':
    case 'least':
      return argTypes.find((type) => type !== 'null') ?? 'null';
    case 'abs':
      return argTypes[0] ?? 'null';
    case 'round':
    case 'floor':
    case 'ceil':
      return argTypes[0] === 'int' || argTypes[0] === 'bigint' ? 'int' : 'double';
    case 'sqrt':
    case 'pow':
    case 'mod':
    case 'rand':
      return 'double';
    case 'current_date':
      return 'date';
    case 'current_timestamp':
      return 'timestamp';
    case 'date_add':
    case 'date_sub':
    case 'date_trunc':
    case 'to_date':
      return 'date';
    case 'to_timestamp':
      return 'timestamp';
    case 'datediff':
    case 'year':
    case 'month':
    case 'day':
    case 'dayofweek':
    case 'hour':
    case 'minute':
    case 'second':
    case 'size':
      return 'int';
    case 'if':
    case 'iff':
      return argTypes[1] ?? 'null';
    case 'isnull':
    case 'isnotnull':
    case 'like':
    case 'array_contains':
      return 'boolean';
    case 'element_at':
      return 'string';
    default:
      return 'null';
  }
}

/** Executes a scalar function. Unknown functions raise `UNSUPPORTED_FUNCTION`. */
export function callScalarFunction(
  name: string,
  args: unknown[],
  _argTypes: ColumnType[],
  pos: number,
): unknown {
  const key = name.toLowerCase();
  if (!FUNCTION_SET.has(key)) {
    throw new SqlError(
      'UNSUPPORTED_FUNCTION',
      `Unsupported function \`${name}\`.`,
      pos,
    );
  }

  const arg = (index: number): unknown => args[index];
  const first = args[0];

  switch (key) {
    case 'upper': {
      const text = toText(first);
      return text === null ? null : text.toUpperCase();
    }
    case 'lower': {
      const text = toText(first);
      return text === null ? null : text.toLowerCase();
    }
    case 'trim': {
      const text = toText(first);
      return text === null ? null : text.trim();
    }
    case 'ltrim': {
      const text = toText(first);
      return text === null ? null : text.replace(/^\s+/, '');
    }
    case 'rtrim': {
      const text = toText(first);
      return text === null ? null : text.replace(/\s+$/, '');
    }
    case 'length': {
      const text = toText(first);
      return text === null ? null : text.length;
    }
    case 'substr':
    case 'substring': {
      const text = toText(first);
      const position = toNumber(arg(1));
      if (text === null || position === null) return null;
      const start = position < 0 ? Math.max(0, text.length + position) : position - 1;
      const length = args.length > 2 ? toNumber(arg(2)) : null;
      if (length === null) return text.slice(start);
      return text.slice(start, start + Math.max(0, length));
    }
    case 'concat': {
      if (args.some((value) => value === null || value === undefined)) return null;
      return args.map((value) => toText(value) ?? '').join('');
    }
    case 'concat_ws': {
      const separator = toText(arg(0));
      if (separator === null) return null;
      return args
        .slice(1)
        .filter((value) => value !== null && value !== undefined)
        .map((value) => toText(value) ?? '')
        .join(separator);
    }
    case 'replace': {
      const text = toText(first);
      const from = toText(arg(1));
      const to = toText(arg(2));
      if (text === null || from === null || to === null) return null;
      return text.split(from).join(to);
    }
    case 'coalesce':
    case 'nvl': {
      for (const value of args) {
        if (value !== null && value !== undefined) return value;
      }
      return null;
    }
    case 'nullif': {
      const left = first;
      const right = arg(1);
      if (left === null || left === undefined) return null;
      return compareValues(left, right) === 0 ? null : left;
    }
    case 'abs': {
      const value = toNumber(first);
      return value === null ? null : Math.abs(value);
    }
    case 'round': {
      const value = toNumber(first);
      if (value === null) return null;
      const digits = args.length > 1 ? (toNumber(arg(1)) ?? 0) : 0;
      const factor = 10 ** digits;
      return Math.round(value * factor) / factor;
    }
    case 'floor': {
      const value = toNumber(first);
      return value === null ? null : Math.floor(value);
    }
    case 'ceil': {
      const value = toNumber(first);
      return value === null ? null : Math.ceil(value);
    }
    case 'greatest':
    case 'least': {
      const values = args.filter((value) => value !== null && value !== undefined);
      if (!values.length) return null;
      return values.reduce((best, value) => {
        const comparison = compareValues(value, best);
        if (key === 'greatest') return comparison > 0 ? value : best;
        return comparison < 0 ? value : best;
      });
    }
    case 'sqrt': {
      const value = toNumber(first);
      return value === null ? null : Math.sqrt(value);
    }
    case 'pow': {
      const base = toNumber(first);
      const exponent = toNumber(arg(1));
      if (base === null || exponent === null) return null;
      return base ** exponent;
    }
    case 'mod': {
      const left = toNumber(first);
      const right = toNumber(arg(1));
      if (left === null || right === null) return null;
      if (right === 0) return null;
      return left % right;
    }
    case 'rand':
      return Math.random();
    case 'current_date':
      return formatDateUtc(new Date());
    case 'current_timestamp':
      return formatTimestampUtc(new Date());
    case 'date_add':
    case 'date_sub': {
      const date = parseTemporal(first);
      const amount = toNumber(arg(1));
      if (!date || amount === null) return null;
      const days = key === 'date_add' ? amount : -amount;
      return formatDateUtc(new Date(date.getTime() + days * 86400000));
    }
    case 'datediff': {
      const left = parseTemporal(first);
      const right = parseTemporal(arg(1));
      if (!left || !right) return null;
      return Math.round((left.getTime() - right.getTime()) / 86400000);
    }
    case 'date_trunc': {
      const unit = (toText(arg(0)) ?? 'day').toLowerCase();
      const date = parseTemporal(arg(1));
      if (!date) return null;
      const parts = {
        year: date.getUTCFullYear(),
        month: date.getUTCMonth() + 1,
        day: date.getUTCDate(),
        hour: date.getUTCHours(),
        minute: date.getUTCMinutes(),
        second: date.getUTCSeconds(),
      };
      switch (unit) {
        case 'year':
          return formatDateUtc(new Date(Date.UTC(parts.year, 0, 1)));
        case 'quarter':
          return formatDateUtc(new Date(Date.UTC(parts.year, Math.floor((parts.month - 1) / 3) * 3, 1)));
        case 'month':
          return formatDateUtc(new Date(Date.UTC(parts.year, parts.month - 1, 1)));
        case 'week': {
          const weekday = (date.getUTCDay() + 6) % 7;
          return formatDateUtc(new Date(date.getTime() - weekday * 86400000));
        }
        case 'day':
          return formatDateUtc(date);
        case 'hour':
          return `${formatDateUtc(date)} ${pad(parts.hour)}:00:00`;
        case 'minute':
          return `${formatDateUtc(date)} ${pad(parts.hour)}:${pad(parts.minute)}:00`;
        case 'second':
          return formatTimestampUtc(date);
        default:
          return formatDateUtc(date);
      }
    }
    case 'year':
    case 'month':
    case 'day':
    case 'dayofweek':
    case 'hour':
    case 'minute':
    case 'second': {
      const date = parseTemporal(first);
      if (!date) return null;
      switch (key) {
        case 'year':
          return date.getUTCFullYear();
        case 'month':
          return date.getUTCMonth() + 1;
        case 'day':
          return date.getUTCDate();
        case 'dayofweek':
          return date.getUTCDay() + 1;
        case 'hour':
          return date.getUTCHours();
        case 'minute':
          return date.getUTCMinutes();
        default:
          return date.getUTCSeconds();
      }
    }
    case 'to_date': {
      const date = parseTemporal(first);
      return date ? formatDateUtc(date) : null;
    }
    case 'to_timestamp': {
      const date = parseTemporal(first);
      return date ? formatTimestampUtc(date) : null;
    }
    case 'if':
    case 'iff': {
      const condition = first;
      if (condition === null || condition === undefined) return null;
      return condition ? arg(1) : arg(2);
    }
    case 'isnull':
      return first === null || first === undefined;
    case 'isnotnull':
      return first !== null && first !== undefined;
    case 'size': {
      if (first === null || first === undefined) return null;
      if (Array.isArray(first)) return first.length;
      const text = toText(first);
      return text === null ? null : text.length;
    }
    case 'array_contains': {
      const list = asArray(first);
      if (!list) return false;
      return list.some((value) => compareValues(value, arg(1)) === 0);
    }
    case 'element_at': {
      const list = asArray(first);
      const index = toNumber(arg(1));
      if (!list || index === null) return null;
      const position = index < 0 ? list.length + index : index - 1;
      const value = list[position];
      return value === undefined ? null : value;
    }
    case 'json_extract': {
      const text = toText(first);
      const path = toText(arg(1));
      if (text === null || path === null) return null;
      return jsonPath(text, path);
    }
    case 'regexp_extract': {
      const text = toText(first);
      const pattern = toText(arg(1));
      if (text === null || pattern === null) return null;
      const group = toNumber(arg(2)) ?? 0;
      let regex: RegExp;
      try {
        regex = new RegExp(pattern);
      } catch (err) {
        const reason = err instanceof Error ? err.message : String(err);
        throw new SqlError('INVALID_REGEX', `正则表达式无效：${reason}`, pos);
      }
      const match = regex.exec(text);
      if (!match) return null;
      return match[group] ?? '';
    }
    case 'like': {
      const text = toText(first);
      const pattern = toText(arg(1));
      if (text === null || pattern === null) return null;
      return likeMatches(text, pattern);
    }
    default:
      throw new SqlError('UNSUPPORTED_FUNCTION', `Unsupported function \`${name}\`.`, pos);
  }
}

export { compareValues, likeMatches, toNumber, toText };
export type { ColumnType };
