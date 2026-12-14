import { afterEach, describe, expect, it, vi } from 'vitest';
import { createSchedule, listSchedules, scheduledQueryIds, updateSchedule } from './querySchedules';

const plan = { name: '指纹日报', scheduleCron: '15 0 * * *', timezone: 'Asia/Shanghai', enabled: true };
const job = { ...plan, id: 'job/a', updatedAt: '2026-12-14T08:00:00Z' };
const query = { id: 'q/一', updatedAt: '2026-12-14T07:00:00Z' };
const path = '/ws/api/v1/queries/q%2F%E4%B8%80/schedules';
function server(body: unknown, status = 200) {
  const fetch = vi.fn(async (_url: string, _init: RequestInit) => new Response(JSON.stringify(body), { status }));
  vi.stubGlobal('fetch', fetch);
  return fetch;
}

afterEach(() => vi.unstubAllGlobals());

describe('saved query schedule HTTP contract', () => {
  it('lists multiple plans without matching on a display name', async () => {
    const jobs = [job, { ...job, id: 'unrelated-name' }];
    const fetch = server({ jobs });
    expect(await listSchedules(query.id)).toEqual(jobs);
    expect(fetch).toHaveBeenCalledWith(path, expect.objectContaining({ method: 'GET' }));
  });
  it.each([403, 503, 200])('does not turn a failed or malformed listing into a creation (%i)', async (status) => {
    const fetch = server({}, status);
    await expect(listSchedules(query.id)).rejects.toThrow();
    expect(fetch).toHaveBeenCalledOnce();
  });
  it('creates from the saved version, never from unsaved SQL or the matching name', async () => {
    const fetch = server(job, 201);
    const unsaved = { ...plan, sql: 'SELECT 0', tasks: [{}], id: 'job/b' };
    await createSchedule(query, unsaved);
    const [url, init] = fetch.mock.calls[0];
    expect(url).toBe(path);
    expect(init.method).toBe('POST');
    expect(JSON.parse(String(init.body))).toEqual({ ...plan, expectedQueryUpdatedAt: query.updatedAt });
  });
  it('removes a schedule by disabling only the selected job, without deleting history', async () => {
    const remove = { ...plan, scheduleCron: '', enabled: false };
    const fetch = server({ ...job, ...remove });
    await updateSchedule(query.id, job, remove);
    const [url, init] = fetch.mock.calls[0];
    expect(url).toBe(path + '/job%2Fa');
    expect(init.method).toBe('PUT');
    expect(JSON.parse(String(init.body))).toEqual({ ...remove, expectedUpdatedAt: job.updatedAt });
  });
  it('never retries a conflict, and refuses a response for another job', async () => {
    const fetch = server({ message: '计划版本已变化' }, 409);
    await expect(updateSchedule(query.id, job, plan)).rejects.toThrow('计划版本已变化');
    expect(fetch).toHaveBeenCalledOnce();
    server({ ...job, id: 'wrong' });
    await expect(updateSchedule(query.id, job, plan)).rejects.toThrow();
  });
  it('reads the bulk index without fetching all job definitions', async () => {
    const fetch = server({ queryIds: ['q1', 'q1', 'q2'] });
    expect(await scheduledQueryIds()).toEqual(new Set(['q1', 'q2']));
    expect(fetch.mock.calls[0][0]).toBe('/ws/api/v1/query-schedules');
  });
});
