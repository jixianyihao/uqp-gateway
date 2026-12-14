// Keep the grammar in sync with GitDagFile.validateSchedule. In particular, a blank
// schedule is manual and @once / @continuous have no wall-clock recurrence.
export const presets = [
  { value: '@hourly', label: '每小时', expression: '0 * * * *' },
  { value: '@daily', label: '每天', expression: '0 0 * * *' },
  { value: '@weekly', label: '每周日', expression: '0 0 * * 0' },
  { value: '@monthly', label: '每月首日', expression: '0 0 1 * *' },
  { value: '@quarterly', label: '每季度首日', expression: '0 0 1 1,4,7,10 *' },
  { value: '@yearly', label: '每年首日', expression: '0 0 1 1 *' },
  { value: '@once', label: '仅一次' },
  { value: '@continuous', label: '连续运行' },
];

const months = 'JAN FEB MAR APR MAY JUN JUL AUG SEP OCT NOV DEC'.split(' ');
const weekdays = 'SUN MON TUE WED THU FRI SAT'.split(' ');
const maxMonthDays = [31, 29, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31];

function values(field: string, min: number, max: number, names: string[] = []): number[] | null {
  const result = new Set<number>();
  const number = (s: string) => (/^\d+$/.test(s) ? Number(s) : min + names.indexOf(s));
  for (const token of field.split(',')) {
    const match = /^(\*|\d{1,2}|[A-Z]{3})(?:-(\d{1,2}|[A-Z]{3}))?(?:\/(\d{1,2}))?$/.exec(token);
    if (!match) return null;
    const [, first, last, stride] = match;
    if (first === '*' && last) return null;
    const start = first === '*' ? min : number(first);
    const end = last ? number(last) : first === '*' || stride ? max : start;
    const step = Number(stride ?? 1);
    if (start < min || end > max || end < start || !step) return null;
    for (let i = start; i <= end; i += step) result.add(i);
  }
  return Array.from(result).sort((a, b) => a - b);
}

function parse(cron: string) {
  const trimmed = cron.trim();
  if (trimmed.length > 64) return 'Cron 表达式不能超过 64 个字符';
  const preset = presets.find((p) => p.value === trimmed);
  if (!trimmed || (preset && !preset.expression)) return null;
  const fields = (preset?.expression ?? trimmed).toUpperCase().split(/[ \t]+/);
  if (fields.length !== 5) return '请填写五段 Cron 表达式或选择 Airflow 预设';
  const minute = values(fields[0], 0, 59);
  const hour = values(fields[1], 0, 23);
  const day = values(fields[2], 1, 31);
  const month = values(fields[3], 1, 12, months);
  const weekday = values(fields[4], 0, 7, weekdays);
  if (!minute) return '请检查分钟的范围（0–59）和步长';
  if (!hour) return '请检查小时的范围（0–23）和步长';
  if (!day) return '请检查日期的范围（1–31）和步长';
  if (!month) return '月份支持 1–12 或 JAN–DEC，请检查范围和步长';
  if (!weekday) return '星期支持 0–7 或 SUN–SAT，请检查范围和步长';
  if (fields[4] === '*' && !month.some((m) => maxMonthDays[m - 1] >= day[0])) return '所选月份没有该日期';
  return { fields, minute, hour, day, month, weekday: [...new Set(weekday.map((n) => n % 7))] };
}

function validZone(timeZone: string) {
  // Intl also accepts offsets and ambiguous short forms like PST that are
  // absent from ZoneId.getAvailableZoneIds(). Preserve registered aliases.
  if (!/^[A-Z]/.test(timeZone) || /^SystemV\//i.test(timeZone)) return false;
  if (
    /^[A-Za-z]{3}$/.test(timeZone) &&
    !['CET', 'EET', 'GMT', 'MET', 'PRC', 'ROK', 'UCT', 'UTC', 'WET'].includes(timeZone)
  )
    return false;
  try {
    const resolved = new Intl.DateTimeFormat('en', { timeZone }).resolvedOptions().timeZone;
    return resolved === timeZone || resolved.toLowerCase() !== timeZone.toLowerCase();
  } catch {
    return false;
  }
}

export function scheduleError(cron: string, timezone: string, allowManual = true): string | null {
  if (!allowManual && !cron.trim()) return '请选择执行频率或填写 Cron 表达式';
  const parsed = parse(cron);
  if (typeof parsed === 'string') return parsed;
  return validZone(timezone) ? null : '请选择有效的 IANA 时区，如 Asia/Shanghai';
}

export interface SimpleSchedule {
  frequency: 'hourly' | 'daily' | 'weekly' | 'monthly';
  hour: number;
  minute: number;
  weekdays: number[];
  monthDay: number;
}

export function simpleSchedule(cron: string): SimpleSchedule | null {
  const rule = parse(cron);
  if (!rule || typeof rule === 'string' || rule.minute.length !== 1 || rule.fields[3] !== '*') return null;
  const [, hours, days, , week] = rule.fields;
  const base = { hour: rule.hour[0], minute: rule.minute[0], weekdays: [1], monthDay: 1 };
  if (days === '*' && week === '*' && hours === '*') return { ...base, frequency: 'hourly' };
  if (rule.hour.length !== 1) return null;
  if (days === '*') {
    return week === '*' ? { ...base, frequency: 'daily' } : { ...base, frequency: 'weekly', weekdays: rule.weekday };
  }
  if (week === '*' && rule.day.length === 1) return { ...base, frequency: 'monthly', monthDay: rule.day[0] };
  return null;
}

export function simpleCron({ frequency, hour, minute, weekdays, monthDay }: SimpleSchedule): string {
  if (frequency === 'hourly') return `${minute} * * * *`;
  const date = frequency === 'monthly' ? monthDay : '*';
  const week = frequency === 'weekly' ? [...weekdays].sort().join(',') : '*';
  return `${minute} ${hour} ${date} * ${week}`;
}

const dayMs = 86_400_000;

// Work in the selected zone's calendar, using UTC methods only as calendar
// arithmetic. Reverse each local time with both surrounding offsets. Airflow
// owns DST gaps and folds, so stop before an ambiguous/nonexistent local time.
export function upcomingRuns(cron: string, timezone: string, from = new Date()): Date[] {
  const rule = parse(cron);
  if (!rule || typeof rule === 'string' || !validZone(timezone)) return [];
  if (rule.fields[2] !== '*' && rule.fields[4] !== '*') return [];
  const format = new Intl.DateTimeFormat('en-GB', {
    timeZone: timezone,
    year: 'numeric',
    month: 'numeric',
    day: 'numeric',
    hour: 'numeric',
    minute: 'numeric',
    hourCycle: 'h23',
  });
  const localTime = (ms: number) => {
    const parts = Object.fromEntries(format.formatToParts(ms).map((p) => [p.type, Number(p.value)]));
    return Date.UTC(parts.year, parts.month - 1, parts.day, parts.hour, parts.minute);
  };
  const instant = (wall: number) => {
    const before = wall - dayMs;
    const after = wall + dayMs;
    const offsets = new Set([localTime(before) - before, localTime(after) - after]);
    const matches = [...offsets].map((offset) => wall - offset).filter((ms) => localTime(ms) === wall);
    return matches.length === 1 ? new Date(matches[0]) : null;
  };
  const now = localTime(from.getTime());
  if (!instant(now)) return [];
  const result: Date[] = [];
  // Up to three leap days, including a non-leap century.
  const today = Math.floor(now / dayMs) * dayMs;
  for (let start = today; start <= today + 16 * 366 * dayMs; start += dayMs) {
    const date = new Date(start);
    if (!rule.month.includes(date.getUTCMonth() + 1) || !rule.day.includes(date.getUTCDate())) continue;
    if (!rule.weekday.includes(date.getUTCDay())) continue;
    for (const hour of rule.hour) {
      for (const minute of rule.minute) {
        const wall = start + (hour * 60 + minute) * 60_000;
        if (wall <= now) continue;
        const run = instant(wall);
        if (!run) return result;
        result.push(run);
        if (result.length === 3) return result;
      }
    }
  }
  return result;
}
