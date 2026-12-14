import { describe, expect, it } from 'vitest';
import { formatDate, formatDateTime, formatDuration, toCsv } from './format';

describe('format utilities (zh-CN / Asia/Shanghai / Excel BOM)', () => {
  it('prepends UTF-8 BOM to CSV output by default for Windows Excel', () => {
    const csv = toCsv(['地区', '金额'], [['华东,区', 1200], ['华南', null]]);
    expect(csv.startsWith('\uFEFF')).toBe(true);
    expect(csv).toBe('\uFEFF地区,金额\r\n"华东,区",1200\r\n华南,');
  });

  it('allows disabling BOM explicitly', () => {
    const csv = toCsv(['a'], [['1']], false);
    expect(csv.startsWith('\uFEFF')).toBe(false);
    expect(csv).toBe('a\r\n1');
  });

  it('formats timestamps strictly in Asia/Shanghai (+08:00)', () => {
    // 2026-04-15T16:30:05Z -> 2026-04-16 00:30:05 in UTC+8
    expect(formatDate('2026-04-15T16:30:05Z')).toBe('2026-04-16');
    expect(formatDateTime('2026-04-15T16:30:05Z')).toBe('2026-04-16 00:30:05');
  });

  it('formats durations in Chinese units', () => {
    expect(formatDuration(420)).toBe('420 毫秒');
    expect(formatDuration(3250)).toBe('3.25 秒');
    expect(formatDuration(125_000)).toBe('2 分 5 秒');
  });
});
