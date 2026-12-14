import { afterEach, describe, expect, it, vi } from 'vitest';
import { jobAccessLost } from './jobAccess';
import { jobDraft, newTask, saveJobDraft, switchTaskEngine } from './jobDraft';

const ds = { cid: '42', catalog: 'retail', engine: 'TRINO' };

afterEach(() => {
  vi.unstubAllGlobals();
});

describe('job editor', () => {
  it('starts a new job with the current datasource and independent, read-only SQL steps', () => {
    const draft = jobDraft(null, ds);
    expect(draft).toMatchObject({ scheduleCron: '0 8 * * *', enabled: true, maxRetries: '1' });
    expect(draft.tasks).toHaveLength(1);
    expect(draft.tasks[0]).toMatchObject({ ...ds, readOnly: true });
    expect(newTask(ds, 2)).toMatchObject({ ...ds, name: '步骤 2', sql: 'SELECT 1 AS ok', readOnly: true });
    const spark = switchTaskEngine(draft.tasks[0], 'SPARK');
    expect(spark.schema).toBe('default');
    expect(spark.sql).toContain('default.spark_sales');
    expect(draft.tasks[0].engine).toBe('TRINO');
  });

  it('keeps manual schedules, disabled jobs, retries and existing task bindings when editing', () => {
    const original = {
      name: '汇总',
      description: '零售',
      scheduleCron: '',
      enabled: false,
      maxRetries: 0,
      tags: ['retail', 'daily'],
      tasks: [{ ...newTask(ds, 1), schema: 'sales', sql: 'SELECT * FROM orders', queryId: 'q1', readOnly: false }],
    };
    const draft = jobDraft(original, { ...ds, cid: 'other' });
    expect(draft).toMatchObject({ enabled: false, scheduleCron: '', maxRetries: '0', tagsText: 'retail,daily' });
    expect(switchTaskEngine(draft.tasks[0], 'SPARK')).toEqual({ ...original.tasks[0], engine: 'SPARK' });
    draft.tasks[0].name = '改名';
    expect(original.tasks[0].name).toBe('步骤 1');
  });

  it.each([
    [undefined, 'POST', '/ws/api/v1/jobs'],
    ['retail/a', 'PUT', '/ws/api/v1/jobs/retail%2Fa'],
  ] as const)('sends just the editable fields for job %s via %s', async (id, method, path) => {
    const fetch = vi.fn().mockResolvedValue(Response.json({ id: 'retail/a' }));
    vi.stubGlobal('fetch', fetch);
    const tasks = [newTask(ds, 1), newTask(ds, 2)];
    const draft = {
      ...jobDraft(null, ds),
      name: ' 汇总 ',
      description: ' 订单 ',
      scheduleCron: '  ',
      enabled: false,
      maxRetries: '2',
      tagsText: ' daily, ，采购，订单 ',
      tasks,
      owner: 'ignored',
    };
    await saveJobDraft(id, draft);
    expect(fetch).toHaveBeenCalledExactlyOnceWith(path, expect.objectContaining({ method }));
    expect(JSON.parse(fetch.mock.calls[0][1].body)).toEqual({
      name: '汇总',
      description: '订单',
      scheduleCron: '',
      timezone: 'Asia/Shanghai',
      enabled: false,
      maxRetries: 2,
      tags: ['daily', '采购', '订单'],
      tasks,
    });
  });

  it('propagates revoked edit access so the list page can refresh permissions', async () => {
    const fetch = vi.fn().mockResolvedValue(Response.json({}, { status: 403 }));
    vi.stubGlobal('fetch', fetch);
    const draft = { ...jobDraft(null, ds), name: '汇总' };
    const result = await saveJobDraft('j1', draft).catch((error: unknown) => error);
    expect(jobAccessLost(result)).toBe(true);
    expect(fetch).toHaveBeenCalledTimes(1);
  });
});
