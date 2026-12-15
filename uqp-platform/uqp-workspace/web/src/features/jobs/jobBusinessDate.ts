import type { JobTaskDef } from '../../api/lakehouse/engineering';

type DateTask = Pick<JobTaskDef, 'businessDateOffsetDays' | 'sql' | 'queryId'>;
export const dateLiteral = "DATE '${business_date}'";
export const defaultDateOffset = -1;

export function setBusinessDate(tasks: JobTaskDef[], offset: number | undefined): JobTaskDef[] {
  return tasks.map(({ businessDateOffsetDays: _previous, ...task }) =>
    offset === undefined ? task : { ...task, businessDateOffsetDays: offset },
  );
}

export function dateEnabled(tasks: DateTask[]) {
  return tasks.some((task) => 'businessDateOffsetDays' in task);
}

// This check gives feedback as the user types. Only the server validates and binds a date for execution.
function dateUsages(sql: string) {
  if (/\{[{%#]/.test(sql)) return -1;
  let marker = sql.indexOf('${');
  const literal = /(?<![\p{L}\p{N}_$.])[Dd][Aa][Tt][Ee][ \t\r\n]+'\$\{business_date\}'(?!['\p{L}\p{N}_$])/uy;
  let count = 0;
  // Only an entire date literal in SQL code can consume a marker.
  for (let i = 0; marker >= 0;) {
    if (i >= marker) return -1;
    const c = sql[i];
    if (sql.startsWith('--', i)) {
      while (i < sql.length && sql[i] !== '\r' && sql[i] !== '\n') i++;
    } else if (sql.startsWith('/*', i)) {
      const end = sql.indexOf('*/', i + 2);
      if (end < 0 || sql.slice(i + 2, end).includes('/*')) return -1;
      i = end + 2;
    } else if (c === "'" || c === '"' || c === '`') {
      const end = sql.indexOf(c, i + 1);
      if (end < 0 || sql[end - 1] === '\\') return -1;
      i = end + 1;
    } else if (sql.startsWith('$$', i)) {
      return -1;
    } else {
      literal.lastIndex = i;
      if ((c === 'd' || c === 'D') && literal.test(sql)) {
        count++;
        i = literal.lastIndex;
        marker = sql.indexOf('${', i);
      } else i++;
    }
  }
  return count;
}

export function businessDateError(tasks: DateTask[]) {
  if (!dateEnabled(tasks)) return null;
  const offset = tasks[0].businessDateOffsetDays;
  if (typeof offset !== 'number' || !Number.isInteger(offset) || offset < -31 || offset > 0
      || tasks.some((task) => task.businessDateOffsetDays !== offset)) {
    return '所有节点须使用相同的业务日期偏移，请选择 -31 至 0 之间的整数';
  }
  if (tasks.some(({ queryId }) => queryId != null && (typeof queryId !== 'string' || queryId.trim()))) {
    return '绑定已保存查询的作业暂不支持业务日期';
  }
  let used = false;
  for (const [index, task] of tasks.entries()) {
    const count = typeof task.sql === 'string' ? dateUsages(task.sql) : -1;
    if (count < 0) return `第 ${index + 1} 个节点的参数无效。只支持 ${dateLiteral}，请勿在注释或标识符中使用`;
    if (count) used = true;
  }
  return used ? null : `至少在一个节点的 SQL 中使用 ${dateLiteral}`;
}

export function describeBusinessDate(timezone: string, offset: number) {
  const day = offset === 0 ? '当天' : `前 ${-offset} 天`;
  return `按 ${timezone} 取调度数据区间结束日的${day}（偏移 ${offset} 天）。手动指定日期时直接使用指定值。`;
}

// UTC is only used to add calendar days to a local date, including across DST and leap days.
export function shiftBusinessDate(localEnd: string, offset: number) {
  if (!/^\d{4}-\d{2}-\d{2}$/.test(localEnd) || !Number.isInteger(offset) || offset < -31 || offset > 0) return '';
  const day = new Date(localEnd + 'T00:00:00Z');
  if (Number.isNaN(day.valueOf()) || day.toISOString().slice(0, 10) !== localEnd) return '';
  day.setUTCDate(day.getUTCDate() + offset);
  if (day.getUTCFullYear() < 1900) return '';
  return day.toISOString().slice(0, 10);
}

export function previewBusinessDate(timezone: string, offset: number, now = new Date()): string {
  if (!timezone) return '';
  try {
    const formatter = new Intl.DateTimeFormat('en-CA', {
      timeZone: timezone, year: 'numeric', month: '2-digit', day: '2-digit',
    });
    const parts = Object.fromEntries(formatter.formatToParts(now).map(({ type, value }) => [type, value]));
    return shiftBusinessDate(`${parts.year}-${parts.month}-${parts.day}`, offset);
  } catch {
    return '';
  }
}
