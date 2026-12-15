import { renderToStaticMarkup } from 'react-dom/server';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { JobItem } from '../../api/lakehouse/engineering';
import { parseRouteHash } from '../../lib/router';
import { ReleaseJobSummary, loadReleaseJob, loadTaskReference } from './ReleaseJobSummary';

const job: JobItem = {
  id: 'job/1', tenantId: 'quality', name: '终端激活量日报', description: '', owner: 'owner',
  canEdit: true, canRun: true, canDelete: false, canManageAcl: false, canBindProject: false, canViewLogs: false,
  scheduleCron: '15 8 * * *', timezone: 'Asia/Shanghai', enabled: true, favorite: false,
  maxRetries: 0, timeoutSec: 600, tags: [], createdAt: '', updatedAt: '2026-12-01T12:00:00.123456Z',
  tasks: [
    { name: '核对源表', engine: 'TRINO', cid: '3', catalog: 'datalake', schema: 'ods', sql: 'SELECT 1\nFROM datalake.ods.activation' },
    { name: '写入结果', engine: 'SPARK', sql: 'INSERT INTO dws.daily SELECT 1', readOnly: false },
    { name: '复核日报', queryId: 'q/3 + 1', readOnly: true },
  ],
};
const query = {
  id: 'q/3 + 1', tenantId: 'quality', name: '录入检查', engine: 'SPARK', cid: '7',
  catalog: 'datalake', schema: 'dws', sql: 'SELECT COUNT(*) FROM dws.daily',
};
const render = (patch: Partial<JobItem> = {}) => renderToStaticMarkup(<ReleaseJobSummary job={{ ...job, ...patch }} />);

afterEach(() => { vi.unstubAllGlobals(); });

describe('ETL pre-submission review', () => {
  it('shows draft identity, schedule, policy and complete SQL in task order without executing anything', () => {
    const fetch = vi.fn();
    vi.stubGlobal('fetch', fetch);
    const html = render();
    for (const text of ['作业草稿', '送审回执', job.id, job.scheduleCron, job.timezone, '600 秒', '0 次',
      'TRINO', 'SPARK', '只读', '允许写入', 'datalake.ods', job.tasks[0].sql!, job.tasks[1].sql!]) {
      expect(html).toContain(text);
    }
    expect(html.indexOf('核对源表')).toBeLessThan(html.indexOf('写入结果'));
    expect(html.indexOf('写入结果')).toBeLessThan(html.indexOf('复核日报'));
    expect(html).toContain('查看引用 SQL');
    const href = html.match(/href="([^"]+)"/)?.[1];
    expect(parseRouteHash(href)).toEqual({ route: 'queries', params: { id: query.id } });
    expect(html).not.toContain('缺少 SQL');
    expect(fetch).not.toHaveBeenCalled();
  });

  it('preserves an inline override and shows its binding without substituting referenced SQL', () => {
    const html = render({ scheduleCron: '', tasks: [{ ...job.tasks[0], queryId: query.id }] });
    expect(html).toContain('手动触发');
    expect(html).toContain('节点 SQL');
    expect(html).toContain(query.id);
    expect(html).toContain(job.tasks[0].sql!);
    expect(html).not.toContain('查看引用 SQL');
  });

  it('shows a fan-in draft without implying that array order controls execution', () => {
    const tasks = [
      { ...job.tasks[1], taskKey: 'daily', dependsOn: ['activation', 'unlock'] },
      { ...job.tasks[0], taskKey: 'activation', dependsOn: [] },
      { ...job.tasks[2], taskKey: 'unlock', dependsOn: [] },
    ];
    const html = render({ tasks });
    expect(html).toContain('按依赖执行的任务');
    expect(html).not.toContain('按顺序执行');
    expect(html).toContain('daily');
    expect(html).toContain('上游全部成功后执行');
    expect(html).toContain('activation、unlock');
    expect(html).toContain('起点');
    expect(html).toContain('查看引用 SQL');
    expect(render({ canEdit: false, tasks })).toBe('');
  });

  it('blocks a broken dependency before offering the draft for release', async () => {
    const tasks = [{ ...job.tasks[0], taskKey: 'daily', dependsOn: ['missing'] }];
    vi.stubGlobal('fetch', vi.fn().mockResolvedValueOnce(Response.json({ ...job, tasks })));
    await expect(loadReleaseJob(job.id, job.tenantId)).rejects.toThrow();
    expect(render({ tasks })).not.toContain('节点 SQL');
  });

  it('checks the whole date policy before showing SQL and preserves the literal for review', async () => {
    const tasks = [{ ...job.tasks[0], sql: "SELECT DATE '${business_date}'", businessDateOffsetDays: 0 }];
    const html = render({ tasks, businessDateOffsetDays: 0 });
    expect(html).toContain('偏移 0 天');
    expect(html).toContain('手动指定日期');
    expect(html).toContain('${business_date}');
    const mismatch = { tasks, businessDateOffsetDays: -1 };
    vi.stubGlobal('fetch', vi.fn().mockResolvedValueOnce(Response.json({ ...job, ...mismatch })));
    await expect(loadReleaseJob(job.id, job.tenantId)).rejects.toThrow('业务日期');
    expect(render(mismatch)).not.toContain('节点 SQL');
    expect(render({ tasks: [...tasks, job.tasks[1]] })).not.toContain('节点 SQL');
  });

  it('does not expose SQL if either release permission is lost', () => {
    expect(render({ canEdit: false })).toBe('');
    expect(render({ canRun: false })).toBe('');
  });

  it('reloads the current job and checks both permissions and context before display', async () => {
    const fetch = vi.fn().mockResolvedValueOnce(Response.json(job));
    vi.stubGlobal('fetch', fetch);
    expect(await loadReleaseJob(job.id, job.tenantId)).toEqual(job);
    expect(fetch).toHaveBeenCalledExactlyOnceWith('/ws/api/v1/jobs/job%2F1', expect.objectContaining({ method: 'GET' }));
    for (const change of [{ id: 'wrong' }, { tenantId: 'other' }, { canRun: false }, { canEdit: false }]) {
      fetch.mockResolvedValueOnce(Response.json({ ...job, ...change }));
      await expect(loadReleaseJob(job.id, job.tenantId)).rejects.toThrow();
    }
    fetch.mockRejectedValueOnce(new Error('offline'));
    await expect(loadReleaseJob(job.id, job.tenantId)).rejects.toThrow('offline');
  });

  it('fetches only the authorized query definition and applies the server source precedence', async () => {
    const fetch = vi.fn().mockResolvedValueOnce(Response.json(query));
    vi.stubGlobal('fetch', fetch);
    const task = { ...job.tasks[2], cid: '92', engine: 'TRINO', schema: 'audit' };
    const resolved = await loadTaskReference(task, job.tenantId);
    expect(fetch).toHaveBeenCalledExactlyOnceWith('/ws/api/v1/queries/q%2F3%20%2B%201',
      expect.objectContaining({ method: 'GET', cache: 'no-store', credentials: 'same-origin' }));
    expect(resolved).toMatchObject({ sql: query.sql, cid: '92', engine: 'SPARK', schema: 'audit', catalog: 'datalake' });
    expect(task).not.toHaveProperty('sql');
  });

  it('discards inaccessible, mismatched, or empty query responses', async () => {
    const fetch = vi.fn();
    vi.stubGlobal('fetch', fetch);
    for (const response of [
      Response.json({}, { status: 403 }), Response.json({ ...query, id: 'wrong' }),
      Response.json({ ...query, tenantId: 'other' }), Response.json({ ...query, sql: ' ' }),
    ]) {
      fetch.mockResolvedValueOnce(response);
      await expect(loadTaskReference(job.tasks[2], job.tenantId)).rejects.toThrow();
    }
  });
});
