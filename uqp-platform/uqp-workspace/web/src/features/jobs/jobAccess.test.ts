import { afterEach, describe, expect, it, vi } from 'vitest';
import type { JobGrant } from '../../api/lakehouse/engineering';
import {
  editGrant,
  jobAccessLost,
  jobEditConflict,
  prepareJobAcl,
  projectMemberChange,
  readRunDetail,
  saveProjectMembers,
} from './jobAccess';

const editor: JobGrant = { granteeKind: 'USER', granteeId: 'alice', permission: 'EDITOR', actions: ['RUN', 'LOG'] };

afterEach(() => {
  vi.unstubAllGlobals();
});

describe('job project members', () => {
  const loaded = { projectId: 'retail', members: ['alice', 'bob'] };

  it('requires a matching, loaded and valid project before any replacement', () => {
    expect(projectMemberChange('retail', null, 'bob')).toBeNull();
    expect(projectMemberChange('other', loaded, 'bob')).toBeNull();
    for (const projectId of ['', '_abc', 'a/b', 'a'.repeat(65)]) {
      expect(projectMemberChange(projectId, { projectId, members: [] }, 'bob')).toBeNull();
    }
    const projectId = 'A_1.b-' + 'c'.repeat(58);
    expect(projectMemberChange(projectId, { projectId, members: [] }, 'bob')?.members).toEqual(['bob']);
  });

  it('requires explicit confirmation for removals and all empty submissions', () => {
    expect(projectMemberChange('retail', loaded, ' bob \r\nbob\nalice\ncarol')).toEqual({
      members: ['bob', 'alice', 'carol'], removed: [], needsConfirmation: false,
    });
    expect(projectMemberChange('retail', loaded, 'bob')).toEqual({
      members: ['bob'], removed: ['alice'], needsConfirmation: true,
    });
    expect(projectMemberChange('retail', loaded, '  ')?.needsConfirmation).toBe(true);
    expect(projectMemberChange('retail', { projectId: 'retail', members: [] }, '')?.needsConfirmation).toBe(true);
  });

  it('does not overwrite another administrator’s membership changes', async () => {
    const latest = { ...loaded, members: ['alice', 'carol'] };
    const fetch = vi.fn().mockResolvedValueOnce(Response.json(latest));
    vi.stubGlobal('fetch', fetch);
    expect(await saveProjectMembers(loaded, ['bob'])).toEqual({ saved: false, data: latest });
    expect(fetch).toHaveBeenCalledTimes(1);
    expect(fetch).toHaveBeenCalledWith('/ws/api/v1/job-projects/retail/members', expect.objectContaining({ method: 'GET' }));
  });

  it.each(['0', '9223372036854775807'])('submits the originally loaded revision %s without rebasing on a later read', async (revision) => {
    const fetch = vi.fn().mockResolvedValueOnce(Response.json({ code: 'CONFLICT' }, { status: 409 }));
    vi.stubGlobal('fetch', fetch);
    const error = await saveProjectMembers({ ...loaded, revision }, ['bob']).catch((err: unknown) => err);
    expect(jobEditConflict(error)).toBe(true);
    expect(jobAccessLost(error)).toBe(false);
    expect(fetch).toHaveBeenCalledExactlyOnceWith('/ws/api/v1/job-projects/retail/members', expect.objectContaining({ method: 'PUT' }));
    expect(JSON.parse(fetch.mock.calls[0][1].body)).toEqual({ projectId: loaded.projectId, members: ['bob'], revision });
  });

  it('never adopts a revision received in a legacy preflight to authorize the pending write', async () => {
    const latest = { ...loaded, revision: '10' };
    const fetch = vi.fn().mockResolvedValueOnce(Response.json(latest));
    vi.stubGlobal('fetch', fetch);
    expect(await saveProjectMembers(loaded, ['bob'])).toEqual({ saved: false, data: latest });
    expect(fetch).toHaveBeenCalledTimes(1);
  });

  it('accepts a reordered list and replaces only the loaded project', async () => {
    const updated = { ...loaded, members: ['alice'] };
    const fetch = vi.fn().mockResolvedValueOnce(Response.json({ ...loaded, members: ['bob', 'alice'] }))
      .mockResolvedValueOnce(Response.json(updated));
    vi.stubGlobal('fetch', fetch);
    expect(await saveProjectMembers(loaded, updated.members)).toEqual({ saved: true, data: updated });
    expect(fetch).toHaveBeenLastCalledWith('/ws/api/v1/job-projects/retail/members', expect.objectContaining({ method: 'PUT' }));
  });
});

describe('job sharing rules', () => {
  it('preserves the initially loaded revision when removing all grants and the project binding', () => {
    const result = prepareJobAcl({ projectId: ' ', entries: [], revision: 'original' }, 'acme');
    expect(result).toEqual({ projectId: null, entries: [], revision: 'original' });
  });

  it('does not transfer personal rights to the tenant or grant tenant ownership', () => {
    const tenant = editGrant(editor, { granteeKind: 'TENANT' }, 'acme');
    expect(tenant).toEqual({ granteeKind: 'TENANT', granteeId: 'acme', permission: 'VIEWER', actions: [] });
    expect(editGrant(tenant, { granteeKind: 'USER' }, 'acme').granteeId).toBe('');
    expect(() => prepareJobAcl({ projectId: null, entries: [{ ...tenant, permission: 'OWNER' }] }, 'acme')).toThrow('个人');
    expect(prepareJobAcl({ projectId: null, entries: [{ ...tenant, granteeId: 'other' }] }, 'acme').entries[0].granteeId)
      .toBe('acme');
  });

  it('keeps LOG independent and removes RUN when downgrading to viewer', () => {
    const viewer = editGrant(editor, { permission: 'VIEWER' }, 'acme');
    expect(viewer.actions).toEqual(['LOG']);
    expect(editGrant(viewer, { permission: 'EDITOR' }, 'acme').actions).toEqual(['LOG']);
    expect(editGrant(editor, { actions: ['RUN'] }, 'acme').actions).toEqual(['RUN']);
    expect(editGrant(editor, { permission: 'OWNER' }, 'acme').actions).toEqual([]);
  });

  it('trims member and project IDs, and rejects missing or duplicate principals', () => {
    const padded = { ...editor, granteeId: ' alice ' };
    expect(prepareJobAcl({ projectId: ' core ', entries: [padded] }, 'acme')).toEqual({ projectId: 'core', entries: [editor] });
    expect(() => prepareJobAcl({ projectId: null, entries: [editor, padded] }, 'acme')).toThrow('重复');
    expect(() => prepareJobAcl({ projectId: null, entries: [{ ...editor, granteeId: ' ' }] }, 'acme')).toThrow('账号');
    expect(prepareJobAcl({ projectId: ' ', entries: [] }, 'acme')).toEqual({ projectId: null, entries: [] });
  });
});

describe('authorized run details', () => {
  const run = { id: 'r1', canViewLogs: true, hasAirflowLogs: true, taskResults: [] };
  const logs = { runId: 'r1', cachedLog: 'masked', taskInstances: [] };

  it.each([{ canViewLogs: false }, { hasAirflowLogs: false }])('does not request logs for %o', async (flags) => {
    const fetch = vi.fn().mockResolvedValue(Response.json({ ...run, ...flags, taskResults: [{ airflowRunId: 'legacy' }] }));
    vi.stubGlobal('fetch', fetch);
    const show = vi.fn();
    expect(await readRunDetail(run.id, () => true, show)).toBeNull();
    expect(show).toHaveBeenCalledWith(expect.objectContaining(flags));
    expect(fetch).toHaveBeenCalledTimes(1);
  });

  it('requests logs only after a fresh detail check, even with no embedded DAG identifiers', async () => {
    const fetch = vi.fn().mockResolvedValueOnce(Response.json(run)).mockResolvedValueOnce(Response.json(logs));
    vi.stubGlobal('fetch', fetch);
    const show = vi.fn();
    expect(await readRunDetail(run.id, () => true, show)).toEqual(logs);
    expect(show).toHaveBeenCalledWith(run);
    expect(fetch.mock.calls.map(([path]) => path)).toEqual(['/ws/api/v1/runs/r1', '/ws/api/v1/runs/r1/airflow-logs']);
  });

  it('drops stale responses when switching rows before details or logs resolve', async () => {
    const fetch = vi.fn()
      .mockResolvedValueOnce(Response.json(run))
      .mockResolvedValueOnce(Response.json(run))
      .mockResolvedValueOnce(Response.json(logs));
    vi.stubGlobal('fetch', fetch);
    const show = vi.fn();
    expect(await readRunDetail(run.id, () => false, show)).toBeNull();
    expect(show).not.toHaveBeenCalled();
    expect(fetch).toHaveBeenCalledTimes(1);
    const current = vi.fn().mockReturnValueOnce(true).mockReturnValue(false);
    expect(await readRunDetail(run.id, current, show)).toBeNull();
    expect(show).toHaveBeenCalledTimes(1);
    expect(fetch).toHaveBeenCalledTimes(3);
  });

  it('rejects a response for a different run, even when the user can see logs', async () => {
    const fetch = vi.fn().mockResolvedValueOnce(Response.json(run)).mockResolvedValueOnce(Response.json({ ...logs, runId: 'r2' }));
    vi.stubGlobal('fetch', fetch);
    await expect(readRunDetail(run.id, () => true, vi.fn())).rejects.toThrow('日志与运行记录不符');
  });

  const unavailable = { code: 'HOSTED_LOG_BINDING_UNAVAILABLE' };

  it('retains the authorized run when historical logs cannot be verified, without looking up a different log', async () => {
    const fetch = vi.fn().mockResolvedValueOnce(Response.json(run)).mockResolvedValueOnce(Response.json(unavailable, { status: 404 }));
    vi.stubGlobal('fetch', fetch);
    const show = vi.fn();
    expect(await readRunDetail(run.id, () => true, show)).toBe('unverified');
    expect(show).toHaveBeenCalledWith(run);
    expect(fetch.mock.calls.map(([path]) => path)).toEqual(['/ws/api/v1/runs/r1', '/ws/api/v1/runs/r1/airflow-logs']);
  });

  it('drops a stale unavailable response after switching rows', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValueOnce(Response.json(run)).mockResolvedValueOnce(Response.json(unavailable, { status: 404 })));
    const current = vi.fn().mockReturnValueOnce(true).mockReturnValue(false);
    expect(await readRunDetail(run.id, current, vi.fn())).toBeNull();
  });

  it('does not special-case a 404 from the run details endpoint', async () => {
    const fetch = vi.fn().mockResolvedValueOnce(Response.json(unavailable, { status: 404 }));
    vi.stubGlobal('fetch', fetch);
    const show = vi.fn();
    await expect(readRunDetail(run.id, () => true, show)).rejects.toMatchObject({ status: 404 });
    expect(show).not.toHaveBeenCalled();
    expect(fetch).toHaveBeenCalledTimes(1);
  });

  it.each([
    { status: 401, code: 'UNAUTHORIZED' },
    { status: 403, code: 'JOB_LOG_FORBIDDEN' },
    { status: 403, code: unavailable.code },
    { status: 404, code: 'NOT_FOUND' },
  ])('signals lost access between detail and log requests for %o', async ({ status, code }) => {
    const fetch = vi.fn().mockResolvedValueOnce(Response.json(run)).mockResolvedValueOnce(Response.json({ code }, { status }));
    vi.stubGlobal('fetch', fetch);
    const error = await readRunDetail(run.id, () => true, vi.fn()).catch((err: unknown) => err);
    expect(jobAccessLost(error)).toBe(true);
    expect(fetch).toHaveBeenCalledTimes(2);
  });
});
