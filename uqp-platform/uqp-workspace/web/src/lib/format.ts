/** 展示用的中文格式化函数。所有时间统一按东八区（Asia/Shanghai，+08:00）显示。 */

import type { ColumnType } from '../api/WorkspaceBackend';

const MINUTE = 60_000;
const HOUR = 60 * MINUTE;
const DAY = 24 * HOUR;
const CN_TIMEZONE = 'Asia/Shanghai';

export function formatRelativeTime(iso: string | null | undefined): string {
  if (!iso) return '—';
  const time = new Date(iso).getTime();
  if (Number.isNaN(time)) return '—';
  const diff = Date.now() - time;
  if (diff < 0) {
    const ahead = -diff;
    if (ahead < HOUR) return `${Math.max(1, Math.round(ahead / MINUTE))} 分钟后`;
    if (ahead < DAY) return `${Math.round(ahead / HOUR)} 小时后`;
    return `${Math.round(ahead / DAY)} 天后`;
  }
  if (diff < MINUTE) return '刚刚';
  if (diff < HOUR) return `${Math.round(diff / MINUTE)} 分钟前`;
  if (diff < DAY) return `${Math.round(diff / HOUR)} 小时前`;
  if (diff < 7 * DAY) return `${Math.round(diff / DAY)} 天前`;
  return formatDate(iso);
}

const dateFormatter = new Intl.DateTimeFormat('zh-CN', {
  timeZone: CN_TIMEZONE,
  year: 'numeric',
  month: '2-digit',
  day: '2-digit',
});
const dateTimeFormatter = new Intl.DateTimeFormat('zh-CN', {
  timeZone: CN_TIMEZONE,
  year: 'numeric',
  month: '2-digit',
  day: '2-digit',
  hour: '2-digit',
  minute: '2-digit',
  second: '2-digit',
  hour12: false,
});
const timeFormatter = new Intl.DateTimeFormat('zh-CN', {
  timeZone: CN_TIMEZONE,
  hour: '2-digit',
  minute: '2-digit',
  hour12: false,
});

export function formatDate(iso: string | null | undefined): string {
  if (!iso) return '—';
  const date = new Date(iso);
  return Number.isNaN(date.getTime()) ? '—' : dateFormatter.format(date).replace(/\//g, '-');
}

export function formatDateTime(iso: string | null | undefined): string {
  if (!iso) return '—';
  const date = new Date(iso);
  return Number.isNaN(date.getTime()) ? '—' : dateTimeFormatter.format(date).replace(/\//g, '-');
}

export function formatTime(iso: string | null | undefined): string {
  if (!iso) return '—';
  const date = new Date(iso);
  return Number.isNaN(date.getTime()) ? '—' : timeFormatter.format(date);
}

export function formatDuration(ms: number | null | undefined): string {
  if (ms === null || ms === undefined) return '—';
  if (ms < 1000) return `${Math.round(ms)} 毫秒`;
  if (ms < 60_000) return `${(ms / 1000).toFixed(2)} 秒`;
  const minutes = Math.floor(ms / 60_000);
  const seconds = Math.round((ms % 60_000) / 1000);
  return `${minutes} 分 ${seconds} 秒`;
}

export function formatBytes(bytes: number | null | undefined): string {
  if (bytes === null || bytes === undefined) return '—';
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  if (bytes < 1024 * 1024 * 1024) return `${(bytes / 1024 / 1024).toFixed(1)} MB`;
  return `${(bytes / 1024 / 1024 / 1024).toFixed(2)} GB`;
}

const numberFormatter = new Intl.NumberFormat('zh-CN');

export function formatNumber(value: number): string {
  return numberFormatter.format(value);
}

export function formatCount(value: number): string {
  if (value < 10_000) return numberFormatter.format(value);
  return `${(value / 10_000).toFixed(1)} 万`;
}

/**
 * 把结果集导出为 CSV 文本，默认带 UTF-8 BOM（\uFEFF），
 * 确保企业内部 Windows Excel 直接打开中文不乱码。
 */
export function toCsv(columns: string[], rows: unknown[][], withBom = true): string {
  const escape = (value: unknown): string => {
    if (value === null || value === undefined) return '';
    const text = typeof value === 'object' ? JSON.stringify(value) : String(value);
    return /[",\n\r]/.test(text) ? `"${text.replace(/"/g, '""')}"` : text;
  };
  const lines = [columns.map(escape).join(',')];
  for (const row of rows) lines.push(row.map(escape).join(','));
  const content = lines.join('\r\n');
  return withBom ? `\uFEFF${content}` : content;
}

export function toJson(columns: string[], rows: unknown[][]): string {
  return JSON.stringify(
    rows.map((row) => Object.fromEntries(columns.map((name, i) => [name, row[i] ?? null]))),
    null,
    2,
  );
}

export function toTsv(columns: string[], rows: unknown[][]): string {
  const cell = (value: unknown): string =>
    value === null || value === undefined ? '' : String(value).replace(/[\t\n\r]/g, ' ');
  const lines = [columns.join('\t')];
  for (const row of rows) lines.push(row.map(cell).join('\t'));
  return lines.join('\n');
}

/** 触发浏览器下载。 */
export function downloadText(filename: string, text: string, mime = 'text/plain;charset=utf-8'): void {
  const blob = new Blob([text], { type: mime });
  const url = URL.createObjectURL(blob);
  const link = document.createElement('a');
  link.href = url;
  link.download = filename;
  document.body.appendChild(link);
  link.click();
  link.remove();
  window.setTimeout(() => URL.revokeObjectURL(url), 1000);
}

export async function copyText(text: string): Promise<boolean> {
  try {
    await navigator.clipboard.writeText(text);
    return true;
  } catch {
    const area = document.createElement('textarea');
    area.value = text;
    area.style.position = 'fixed';
    area.style.opacity = '0';
    document.body.appendChild(area);
    area.select();
    const ok = document.execCommand('copy');
    area.remove();
    return ok;
  }
}

const CELL_DATE_RE = /^\d{4}-\d{2}-\d{2}$/;
const CELL_TIMESTAMP_RE = /^\d{4}-\d{2}-\d{2}[ T]\d{2}:\d{2}:\d{2}/;

function formatCellDate(value: Date): string {
  const y = value.getFullYear();
  const m = `${value.getMonth() + 1}`.padStart(2, '0');
  const d = `${value.getDate()}`.padStart(2, '0');
  return `${y}-${m}-${d}`;
}

function formatCellTimestamp(value: Date): string {
  const hh = `${value.getHours()}`.padStart(2, '0');
  const mi = `${value.getMinutes()}`.padStart(2, '0');
  const ss = `${value.getSeconds()}`.padStart(2, '0');
  return `${formatCellDate(value)} ${hh}:${mi}:${ss}`;
}

function asCellDate(value: unknown): Date | null {
  if (value instanceof Date) return Number.isNaN(value.getTime()) ? null : value;
  if (typeof value === 'number') {
    const d = new Date(value);
    return Number.isNaN(d.getTime()) ? null : d;
  }
  if (typeof value === 'string') {
    if (CELL_DATE_RE.test(value)) {
      const d = new Date(`${value}T00:00:00`);
      return Number.isNaN(d.getTime()) ? null : d;
    }
    if (CELL_TIMESTAMP_RE.test(value)) {
      const d = new Date(value.replace(' ', 'T'));
      return Number.isNaN(d.getTime()) ? null : d;
    }
    const d = new Date(value);
    return Number.isNaN(d.getTime()) ? null : d;
  }
  return null;
}

/** 按列类型格式化结果表格单元格；null/undefined 统一显示为字面量 null。 */
export function formatCell(value: unknown, type: ColumnType): string {
  if (value === null || value === undefined) return 'null';
  switch (type) {
    case 'boolean':
      return value ? 'true' : 'false';
    case 'date': {
      if (typeof value === 'string' && CELL_DATE_RE.test(value)) return value;
      const d = asCellDate(value);
      return d ? formatCellDate(d) : String(value);
    }
    case 'timestamp': {
      if (typeof value === 'string' && CELL_TIMESTAMP_RE.test(value)) return value.replace('T', ' ').slice(0, 19);
      const d = asCellDate(value);
      return d ? formatCellTimestamp(d) : String(value);
    }
    case 'int':
    case 'bigint':
      return typeof value === 'number' ? String(Math.trunc(value)) : String(value);
    case 'double':
    case 'decimal': {
      if (typeof value !== 'number') return String(value);
      if (!Number.isFinite(value)) return String(value);
      const rounded = Number(value.toFixed(6));
      return Object.is(rounded, -0) ? '0' : String(rounded);
    }
    case 'array':
    case 'map':
    case 'struct':
      return JSON.stringify(value);
    case 'null':
      return 'null';
    case 'binary':
    case 'interval':
    case 'string':
    default:
      return typeof value === 'string' ? value : String(value);
  }
}
