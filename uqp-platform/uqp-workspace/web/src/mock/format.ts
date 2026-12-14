import type { ColumnType } from './types';

/** `YYYY-MM-DD` */
export function formatDateValue(value: Date): string {
  const y = value.getFullYear();
  const m = `${value.getMonth() + 1}`.padStart(2, '0');
  const d = `${value.getDate()}`.padStart(2, '0');
  return `${y}-${m}-${d}`;
}

/** `YYYY-MM-DD HH:mm:ss` */
export function formatTimestampValue(value: Date): string {
  const hh = `${value.getHours()}`.padStart(2, '0');
  const mi = `${value.getMinutes()}`.padStart(2, '0');
  const ss = `${value.getSeconds()}`.padStart(2, '0');
  return `${formatDateValue(value)} ${hh}:${mi}:${ss}`;
}

const DATE_RE = /^\d{4}-\d{2}-\d{2}$/;
const TIMESTAMP_RE = /^\d{4}-\d{2}-\d{2}[ T]\d{2}:\d{2}:\d{2}/;

function asDate(value: unknown): Date | null {
  if (value instanceof Date) return Number.isNaN(value.getTime()) ? null : value;
  if (typeof value === 'number') {
    const d = new Date(value);
    return Number.isNaN(d.getTime()) ? null : d;
  }
  if (typeof value === 'string') {
    if (DATE_RE.test(value)) {
      const d = new Date(`${value}T00:00:00`);
      return Number.isNaN(d.getTime()) ? null : d;
    }
    if (TIMESTAMP_RE.test(value)) {
      const d = new Date(value.replace(' ', 'T'));
      return Number.isNaN(d.getTime()) ? null : d;
    }
    const d = new Date(value);
    return Number.isNaN(d.getTime()) ? null : d;
  }
  return null;
}

function formatNumber(value: number): string {
  if (!Number.isFinite(value)) return String(value);
  // Doubles are shown with at most 6 decimals and without trailing zeros.
  const rounded = Number(value.toFixed(6));
  return Object.is(rounded, -0) ? '0' : String(rounded);
}

/**
 * Renders a cell the way the results grid displays it.
 * `null` / `undefined` always render as the literal text `null`.
 */
export function formatCell(value: unknown, type: ColumnType): string {
  if (value === null || value === undefined) return 'null';

  switch (type) {
    case 'boolean':
      return value ? 'true' : 'false';
    case 'date': {
      if (typeof value === 'string' && DATE_RE.test(value)) return value;
      const d = asDate(value);
      return d ? formatDateValue(d) : String(value);
    }
    case 'timestamp': {
      if (typeof value === 'string' && TIMESTAMP_RE.test(value)) return value.replace('T', ' ').slice(0, 19);
      const d = asDate(value);
      return d ? formatTimestampValue(d) : String(value);
    }
    case 'int':
    case 'bigint':
      return typeof value === 'number' ? String(Math.trunc(value)) : String(value);
    case 'double':
    case 'decimal':
      return typeof value === 'number' ? formatNumber(value) : String(value);
    case 'array':
    case 'map':
    case 'struct':
      return JSON.stringify(value);
    case 'binary':
      return typeof value === 'string' ? value : String(value);
    case 'null':
      return 'null';
    case 'interval':
    case 'string':
    default:
      return typeof value === 'string' ? value : String(value);
  }
}
