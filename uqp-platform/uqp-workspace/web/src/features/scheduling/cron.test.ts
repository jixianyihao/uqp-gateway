import { createElement } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { describe, expect, it } from 'vitest';
import { ScheduleFields } from './ScheduleFields';
import { scheduleError, simpleCron, simpleSchedule, upcomingRuns } from './cron';

describe('Airflow DAG schedule contract', () => {
  it('allows manual only when requested and validates the zone even for manual jobs', () => {
    expect(scheduleError('', 'Asia/Shanghai')).toBeNull();
    expect(scheduleError('  ', 'UTC', false)).toBeTruthy();
    expect(scheduleError('', 'Invalid/Zone')).toBeTruthy();
    for (const zone of ['UTC', 'Etc/GMT+8', 'US/Eastern', 'Asia/Shanghai', 'Asia/Kolkata']) {
      expect(scheduleError('@daily', zone)).toBeNull();
    }
    for (const zone of ['', '+08:00', 'PST', 'EST', 'SystemV/PST8', 'asia/Shanghai', 'Asia/shanghai', 'Invalid/Zone']) {
      expect(scheduleError('@daily', zone)).toBeTruthy();
    }
  });

  it.each([
    '@once',
    '@continuous',
    '@hourly',
    '@daily',
    '@weekly',
    '@monthly',
    '@quarterly',
    '@yearly',
    '0 2 29 FEB *',
    '*/15 8-18 * JAN,JUN MON-FRI',
    '0 2 * * 1-5',
    '5/15\t0 * * 7',
    ' 00 00 1,31 mar-dec/3 sun,tue ',
    '0 2 30 FEB MON',
  ])('accepts %s', (cron) => {
    expect(scheduleError(cron, 'UTC', false)).toBeNull();
  });

  it.each([
    'not a cron',
    Array.from({ length: 30 }, (_, i) => i).join(',') + ' * * * *',
    '@unsupported',
    '@DAILY',
    '0 0 * * * *',
    '60 0 * * *',
    '0 24 * * *',
    '0 2 30 FEB *',
    '0 0 31 JUN,SEP *',
    '0 2 * 13 *',
    '0 2 * * AAA',
    '*/0 * * * *',
    '0 0 * * 1,,2',
    '0 0 * * 7-1',
    '0 0 *-5 * *',
    '0 0 * * *\nfoo',
    '0 0 1 * ?',
  ])('rejects %s', (cron) => {
    expect(scheduleError(cron, 'UTC')).toBeTruthy();
    expect(upcomingRuns(cron, 'UTC')).toEqual([]);
  });
});

describe('simple schedule round trips', () => {
  it.each([
    ['00 * * * *', '0 * * * *'],
    ['0 0 * * *', '0 0 * * *'],
    ['5 0 * * MON,WED,FRI', '5 0 * * 1,3,5'],
    ['30 16 * * 7', '30 16 * * 0'],
    ['0 0 31 * *', '0 0 31 * *'],
  ])('preserves %s', (cron, expected) => {
    expect(simpleCron(simpleSchedule(cron)!)).toBe(expected);
  });

  it('keeps more complex expressions in the text editor', () => {
    for (const cron of ['*/30 * * * *', '0 12 1 JAN *', '0 0 1 * MON', '@once', '@quarterly', '']) {
      expect(simpleSchedule(cron)).toBeNull();
    }
  });
});

describe('estimated trigger times in the selected IANA zone', () => {
  const runs = (cron: string, from: string, timezone = 'Asia/Shanghai') =>
    upcomingRuns(cron, timezone, new Date(from)).map((d) => d.toISOString().slice(0, 16));

  it('honors midnight across a year boundary and excludes the current minute', () => {
    expect(runs('0 0 * * *', '2026-12-31T15:59:59Z')).toEqual([
      '2026-12-31T16:00',
      '2027-01-01T16:00',
      '2027-01-02T16:00',
    ]);
    expect(runs('@daily', '2026-12-31T16:00:00Z')[0]).toBe('2027-01-01T16:00');
    expect(runs('0 * * * *', '2026-12-31T16:00:30Z', 'Asia/Kathmandu')[0]).toBe('2026-12-31T16:15');
  });

  it('applies named weekdays, lists, steps and month filters', () => {
    expect(runs('0 0 * * MON,WED,FRI', '2026-12-13T15:59:00Z')).toEqual([
      '2026-12-13T16:00',
      '2026-12-15T16:00',
      '2026-12-17T16:00',
    ]);
    expect(runs('*/15 8-18 * JAN,JUN MON-FRI', '2026-12-31T15:00:00Z')).toEqual([
      '2027-01-01T00:00',
      '2027-01-01T00:15',
      '2027-01-01T00:30',
    ]);
  });

  it('skips missing dates instead of rolling through month end', () => {
    expect(runs('0 0 31 * *', '2027-01-31T00:00:00Z', 'UTC')).toEqual([
      '2027-03-31T00:00',
      '2027-05-31T00:00',
      '2027-07-31T00:00',
    ]);
    expect(runs('0 0 29 FEB *', '2096-03-01T00:00:00Z', 'UTC')).toEqual([
      '2104-02-29T00:00',
      '2108-02-29T00:00',
      '2112-02-29T00:00',
    ]);
  });

  it('adjusts normal wall times across DST, stopping at skipped or repeated wall times', () => {
    expect(runs('0 8 * * *', '2026-03-07T11:00:00Z', 'America/New_York')).toEqual([
      '2026-03-07T13:00',
      '2026-03-08T12:00',
      '2026-03-09T12:00',
    ]);
    expect(runs('30 2 * * *', '2026-03-07T00:00:00Z', 'America/New_York')).toEqual(['2026-03-07T07:30']);
    expect(runs('30 1 * * *', '2026-11-01T04:00:00Z', 'America/New_York')).toEqual([]);
  });

  it('does not guess runtime-only schedules or conflicting date and weekday rules', () => {
    for (const cron of ['', '@once', '@continuous', '0 0 1 * MON']) {
      expect(upcomingRuns(cron, 'UTC')).toEqual([]);
    }
    expect(upcomingRuns('@daily', 'Invalid/Zone')).toEqual([]);
  });
});

describe('schedule controls', () => {
  const render = (cron: string, allowManual = true, disabled = false) =>
    renderToStaticMarkup(
      createElement(ScheduleFields, {
        cron,
        timezone: 'Asia/Shanghai',
        allowManual,
        disabled,
        onChange: () => {},
      }),
    );

  it('shows selected weekdays, upcoming local times and an estimate disclaimer', () => {
    const html = render('0 0 * * 1,3,5');
    expect(html.match(/aria-pressed="true"/g)).toHaveLength(3);
    expect(html.match(/<time /g)).toHaveLength(3);
    expect(html).toContain('预计触发时间（Asia/Shanghai）');
    expect(html).toContain('00:00');
  });

  it('keeps manual out of required schedules and displays invalid or special expressions', () => {
    expect(render('')).toContain('仅手动触发');
    expect(render('', false)).not.toContain('手动触发');
    expect(render('invalid')).toContain('五段 Cron');
    expect(render('@continuous')).toContain('没有固定触发时间');
    expect(render('0 0 31 * *')).toContain('没有该日期的月份将跳过');
  });

  it('disables all interactive controls when read-only', () => {
    for (const cron of ['0 0 * * 1,3', '@once', '0 0 31 * *']) {
      const elements = render(cron, true, true).match(/<(?:input|button|select)\b[^>]*>/g) ?? [];
      expect(elements.length).toBeGreaterThan(1);
      for (const control of elements) expect(control).toContain('disabled');
    }
  });
});
