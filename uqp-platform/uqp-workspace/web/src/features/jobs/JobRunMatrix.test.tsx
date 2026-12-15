import { renderToStaticMarkup } from 'react-dom/server';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { JobRunItem, JobTaskRunResult } from '../../api/lakehouse/engineering';
import { JobRunMatrix } from './JobRunMatrix';

function task(taskKey: string | undefined, status = 'SUCCEEDED', taskName = '汇总'): JobTaskRunResult {
  return { taskKey, taskName, status, durationMs: 120, rowCount: 4 };
}

function run(id: string, date: number, ...taskResults: JobTaskRunResult[]): JobRunItem {
  return {
    id, tenantId: 'quality', jobId: 'daily', jobName: '维测日报', triggerType: 'MANUAL', triggeredBy: 'analyst',
    status: 'SUCCEEDED', startedAt: `2026-12-${String(date).padStart(2, '0')}T00:30:00Z`, durationMs: 240,
    taskResults, canRun: false, canViewLogs: false, hasAirflowLogs: false,
  };
}

const selected = run('chosen', 2, task('check', 'FAILED'), task('sum', 'SKIPPED'));
const render = (runs: JobRunItem[], current = selected, onSelect = vi.fn()) =>
  renderToStaticMarkup(<JobRunMatrix selected={current} runs={runs} onSelect={onSelect} />);

afterEach(() => vi.unstubAllGlobals());

describe('运行详情的节点对比', () => {
  it('按稳定标识对齐同名、改名和变序节点，不受旧的选中行影响', () => {
    const stale = run('chosen', 2, task('check'), task('sum'));
    const older = run('earlier', 1, task('sum', 'RUNNING'), task('check', 'SUCCEEDED', '原检查'));
    const html = render([stale, older]);
    expect(html).toContain('节点对比 · 2 次运行');
    expect(html).toContain('仅比较已加载');
    expect(html).toContain('08:30');
    const rows = html.split('<tbody>')[1].split('</tr>');
    expect(rows[0]).toMatch(/<code>check<\/code>.*失败.*成功/);
    expect(rows[1]).toMatch(/<code>sum<\/code>.*跳过.*运行中/);
    expect(html).not.toContain('原检查');
  });

  it('不以名称、数组顺序、整单结果或重复的键推断对应关系', () => {
    const old = run('legacy', 1, task(undefined));
    const other = run('changed', 3, task('other'));
    const ambiguous = run('duplicate', 3, task('sum'), task('sum'), task('sum'));
    expect(render([old, other, ambiguous, selected])).toBe('');
    expect(render([selected], old)).toBe('');
    expect(render([selected], ambiguous)).toBe('');
    expect(render([run('invalid', 1, task('!'))], run('bad', 2, task('!')))).toBe('');
    const partial = render([run('only-check', 1, task('check'))]);
    expect(partial).toContain('aria-label="无节点记录"');
    expect(partial).toMatch(/<code>sum<\/code>.*跳过.*—/);
  });

  it('固定当前运行，其他列取倒序最近九条，排除跨租户、跨作业及重复运行', () => {
    const records = Array.from({ length: 12 }, (_, i) => run('history-' + (i + 1), i + 1, task('check')));
    const html = render([
      ...records, records[11], { ...records[0], tenantId: 'elsewhere', id: 'private-tenant' },
      { ...records[0], jobId: 'different', id: 'private-job' },
    ]);
    expect(html).toContain('节点对比 · 10 次运行');
    expect(html.match(/aria-label="查看运行/g)).toHaveLength(9);
    expect(html.indexOf('当前运行 chosen')).toBeLessThan(html.indexOf('查看运行 history-12'));
    expect(html.indexOf('查看运行 history-12')).toBeLessThan(html.indexOf('查看运行 history-4'));
    expect(html).not.toMatch(/private-|查看运行 history-[123] ·/);
    expect(records[0].id).toBe('history-1');
  });

  it('按键盘可达的列头切换，不自动读取日志或补造耗时', () => {
    const fetch = vi.fn();
    vi.stubGlobal('fetch', fetch);
    const onSelect = vi.fn();
    const prior = run('earlier', 1, { ...task('check', 'FAILED'), attempts: 2 });
    const html = render([prior], run('latest', 5, { ...task('check'), durationMs: Number.NaN }), onSelect);
    expect(html).toContain('tabindex="0"');
    expect(html).toContain('scope="row"');
    expect(html).toContain('aria-current="true"');
    expect(html).toContain('<button type="button" aria-label="查看运行 earlier');
    expect(html).toContain('失败 · 120 毫秒 · 尝试 2 次');
    expect(html).toContain('aria-label="成功"');
    expect(html).not.toContain('NaN');
    expect(onSelect).not.toHaveBeenCalled();
    expect(fetch).not.toHaveBeenCalled();
  });
});
