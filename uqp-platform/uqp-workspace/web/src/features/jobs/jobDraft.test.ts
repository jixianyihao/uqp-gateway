import { afterEach, describe, expect, it, vi } from 'vitest';
import { jobAccessLost } from './jobAccess';
import { editTask, isQueryReference, jobDraft, newTask, saveJobDraft, switchTaskEngine } from './jobDraft';

const ds = { cid: '42', catalog: 'datalake', engine: 'TRINO' };
const updatedAt = '2026-12-14T05:11:03.123456Z';

afterEach(() => {
  vi.unstubAllGlobals();
});

describe('job editor', () => {
  it('starts a new job with the current datasource and independent, read-only SQL steps', () => {
    const draft = jobDraft(null, ds);
    expect(draft).toMatchObject({
      scheduleCron: '0 8 * * *', timezone: 'Asia/Shanghai', enabled: true, maxRetries: '1', timeoutSec: '300',
    });
    expect(draft.tasks).toEqual([newTask(ds, 1)]);
    expect(newTask(ds, 2)).toMatchObject({ ...ds, name: '步骤 2', sql: 'SELECT 1 AS ok', readOnly: true });
  });

  it('changes only the selected engine, even for SQL matching the old template heuristic', () => {
    const task = { ...newTask(ds, 1), sql: "SELECT 'tpch.tiny.' AS label" };
    expect(switchTaskEngine(task, 'SPARK')).toEqual({ ...task, engine: 'SPARK' });
    expect(task.engine).toBe('TRINO');
  });

  it('keeps manual schedules, disabled jobs, retries and existing task bindings when editing', () => {
    const original = {
      name: '汇总',
      updatedAt,
      description: '维测',
      scheduleCron: '',
      timezone: 'America/Chicago',
      enabled: false,
      maxRetries: 0,
      timeoutSec: 3600,
      tags: ['monitoring', 'daily'],
      tasks: [{ ...newTask(ds, 1), schema: 'quality', sql: '', queryId: 'q1', readOnly: false }],
    };
    const draft = jobDraft(original, { ...ds, cid: 'other' });
    expect(draft).toMatchObject({
      enabled: false, scheduleCron: '', timezone: 'America/Chicago', maxRetries: '0', timeoutSec: '3600',
      tagsText: 'monitoring,daily', tasks: original.tasks,
    });
    expect(isQueryReference(draft.tasks[0])).toBe(true);
    expect(switchTaskEngine(draft.tasks[0], 'SPARK')).toEqual(original.tasks[0]);
    draft.tasks[0].name = '改名';
    expect(original.tasks[0].name).toBe('步骤 1');
  });

  it('only renames a query reference and never injects SQL, a datasource or a default engine when copying it', async () => {
    const fetch = vi.fn().mockResolvedValue(Response.json({ id: 'copy' }));
    vi.stubGlobal('fetch', fetch);
    const reference = { name: '激活量', queryId: 'q1', readOnly: true };
    const draft = jobDraft({
      name: '维测', updatedAt, description: '', scheduleCron: '', timezone: 'UTC', enabled: true,
      maxRetries: 0, timeoutSec: 300, tags: [], tasks: [reference],
    }, ds);
    expect(isQueryReference(draft.tasks[0])).toBe(true);
    draft.tasks[0] = editTask(draft.tasks[0], {
      name: '每日激活量', sql: 'SELECT 1', engine: 'TRINO', cid: '42', readOnly: false, queryId: 'another',
    });
    await saveJobDraft(undefined, draft);
    expect(JSON.parse(fetch.mock.calls[0][1].body)).not.toHaveProperty('expectedUpdatedAt');
    expect(JSON.parse(fetch.mock.calls[0][1].body).tasks).toEqual([{ ...reference, name: '每日激活量' }]);
    expect(reference.name).toBe('激活量');
  });

  it('keeps historical inline SQL editable after clearing the input without switching to the linked query', async () => {
    const fetch = vi.fn().mockResolvedValue(Response.json({ id: 'j' }));
    vi.stubGlobal('fetch', fetch);
    const inline = { ...newTask(ds, 1), queryId: 'q1', engine: 'SPARK', sql: 'SELECT 2' };
    const draft = jobDraft({
      name: '维测', updatedAt, description: '', scheduleCron: '', timezone: 'UTC', enabled: true,
      maxRetries: 0, timeoutSec: 300, tags: [], tasks: [inline],
    }, ds);
    draft.tasks[0] = editTask(draft.tasks[0], { sql: '' });
    expect(isQueryReference(draft.tasks[0])).toBe(false);
    await expect(saveJobDraft('j', draft)).rejects.toThrow('SQL');
    expect(fetch).not.toHaveBeenCalled();
    draft.tasks[0] = editTask(draft.tasks[0], { sql: 'SELECT 3' });
    await saveJobDraft('j', draft);
    expect(JSON.parse(fetch.mock.calls[0][1].body).expectedUpdatedAt).toBe(updatedAt);
    expect(JSON.parse(fetch.mock.calls[0][1].body).tasks).toEqual([{ ...inline, sql: 'SELECT 3' }]);
  });

  it.each([
    [undefined, 'POST', '/ws/api/v1/jobs'],
    ['quality/a', 'PUT', '/ws/api/v1/jobs/quality%2Fa'],
  ] as const)('sends just the editable fields for job %s via %s', async (id, method, path) => {
    const fetch = vi.fn().mockResolvedValue(Response.json({ id: 'quality/a' }));
    vi.stubGlobal('fetch', fetch);
    const tasks = [newTask(ds, 1), { ...newTask(ds, 2), sql: '', cid: '', queryId: 'q1' }];
    const draft = {
      ...jobDraft(null, ds),
      name: ' 汇总 ',
      description: ' 激活量 ',
      scheduleCron: '  ',
      timezone: 'America/Chicago',
      enabled: false,
      maxRetries: '5',
      timeoutSec: '10',
      tagsText: ' daily, ，维测，激活量 ',
      tasks,
      owner: 'ignored',
    };
    await saveJobDraft(id, draft);
    expect(fetch).toHaveBeenCalledExactlyOnceWith(path, expect.objectContaining({ method }));
    expect(JSON.parse(fetch.mock.calls[0][1].body)).toEqual({
      name: '汇总',
      description: '激活量',
      scheduleCron: '',
      timezone: 'America/Chicago',
      enabled: false,
      maxRetries: 5,
      timeoutSec: 10,
      tags: ['daily', '维测', '激活量'],
      tasks,
    });
  });

  it('saves a timed job without resetting the timezone, timeout or zero retries', async () => {
    const fetch = vi.fn().mockResolvedValue(Response.json({ id: 'j' }));
    vi.stubGlobal('fetch', fetch);
    await saveJobDraft('j', {
      ...jobDraft(null, ds), name: '维测', scheduleCron: ' 30 9 * * 1 ', timezone: 'UTC', timeoutSec: '3600', maxRetries: '0',
    });
    expect(JSON.parse(fetch.mock.calls[0][1].body)).toMatchObject({
      scheduleCron: '30 9 * * 1', timezone: 'UTC', timeoutSec: 3600, maxRetries: 0,
    });
  });

  it.each([
    { maxRetries: '-1' }, { maxRetries: '6' }, { maxRetries: '' }, { maxRetries: '1.5' },
    { timeoutSec: '9' }, { timeoutSec: '3601' }, { timeoutSec: '' }, { timeoutSec: '1e2' },
    { timezone: 'Invalid/Timezone' }, { scheduleCron: '60 9 * * *' },
    { tasks: [] }, { tasks: [{ ...newTask(ds, 1), sql: ' ', queryId: ' ' }] },
  ])('rejects invalid input before sending a request (%j)', async (patch) => {
    const fetch = vi.fn();
    vi.stubGlobal('fetch', fetch);
    await expect(saveJobDraft('j', { ...jobDraft(null, ds), name: '维测', ...patch })).rejects.toThrow();
    expect(fetch).not.toHaveBeenCalled();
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
