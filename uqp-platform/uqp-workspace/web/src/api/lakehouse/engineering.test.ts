import { afterEach, describe, expect, it, vi } from 'vitest';
import { engineeringApi } from './engineering';

const id = 'a/b ?#';
const encodedId = 'a%2Fb%20%3F%23';

afterEach(() => {
  vi.unstubAllGlobals();
});

describe('workspace job permissions', () => {
  it.each([
    ['getJob', `jobs/${encodedId}`],
    ['getJobAcl', `acl/job/${encodedId}`],
    ['getRun', `runs/${encodedId}`],
    ['getRunAirflowLogs', `runs/${encodedId}/airflow-logs`],
  ] as const)('%s encodes the ID and propagates permission denial without a fallback', async (method, path) => {
    const fetch = vi.fn().mockResolvedValue(Response.json({ code: 'RESOURCE_FORBIDDEN' }, { status: 403 }));
    vi.stubGlobal('fetch', fetch);

    await expect(engineeringApi[method](id)).rejects.toMatchObject({ status: 403, code: 'RESOURCE_FORBIDDEN' });
    expect(fetch).toHaveBeenCalledTimes(1);
    expect(fetch).toHaveBeenCalledWith(`/ws/api/v1/${path}`, expect.objectContaining({ method: 'GET', cache: 'no-store' }));
  });

  it('sends only the project binding and grants, never the client-supplied owner', async () => {
    const grants: Parameters<typeof engineeringApi.replaceJobAcl>[1] = {
      projectId: 'finance',
      entries: [
        { granteeKind: 'USER', granteeId: 'alice', permission: 'EDITOR', actions: ['RUN', 'LOG'] },
        { granteeKind: 'TENANT', granteeId: 'tenant-1', permission: 'VIEWER', actions: ['LOG'] },
      ],
    };
    const fetch = vi.fn().mockResolvedValue(Response.json(grants));
    vi.stubGlobal('fetch', fetch);

    const draft = { ...grants, owner: 'untrusted' };
    await engineeringApi.replaceJobAcl(id, draft);
    expect(fetch).toHaveBeenCalledTimes(1);
    const [path, init] = fetch.mock.calls[0];
    expect(path).toBe(`/ws/api/v1/acl/job/${encodedId}`);
    expect(init.method).toBe('PUT');
    expect(JSON.parse(init.body)).toEqual(grants);
  });

  it('keeps an explicit project unbind and empty grants when clearing access', async () => {
    const cleared = { projectId: null, entries: [] };
    const fetch = vi.fn().mockResolvedValue(Response.json(cleared));
    vi.stubGlobal('fetch', fetch);

    await engineeringApi.replaceJobAcl(id, cleared);
    expect(JSON.parse(fetch.mock.calls[0][1].body)).toEqual(cleared);
  });
});

describe('job project members', () => {
  const projectId = 'retail.1';
  const path = '/ws/api/v1/job-projects/retail.1/members';
  const cleared = { projectId, members: [] };

  it('loads the project and sends only its ID and an explicit empty list to revoke all memberships', async () => {
    const current = { projectId, members: ['alice', 'bob'] };
    const fetch = vi.fn().mockResolvedValueOnce(Response.json(current)).mockResolvedValueOnce(Response.json(cleared));
    vi.stubGlobal('fetch', fetch);

    await expect(engineeringApi.getProjectMembers(projectId)).resolves.toEqual(current);
    const draft = { ...cleared, owner: 'untrusted' };
    await expect(engineeringApi.replaceProjectMembers(draft)).resolves.toEqual(cleared);
    expect(fetch).toHaveBeenCalledTimes(2);
    expect(fetch).toHaveBeenNthCalledWith(1, path, expect.objectContaining({ method: 'GET', cache: 'no-store' }));
    expect(fetch).toHaveBeenNthCalledWith(2, path, expect.objectContaining({ method: 'PUT' }));
    expect(JSON.parse(fetch.mock.calls[1][1].body)).toEqual(cleared);
  });

  it.each([
    { projectId: 'retail.2', members: ['alice'] },
    { projectId, members: ['alice', 123] },
    { projectId, members: 'alice' },
  ])('rejects an invalid membership response on both read and write: %j', async (invalid) => {
    const fetch = vi.fn().mockImplementation(async () => Response.json(invalid));
    vi.stubGlobal('fetch', fetch);

    await expect(engineeringApi.getProjectMembers(projectId)).rejects.toThrow();
    await expect(engineeringApi.replaceProjectMembers(cleared)).rejects.toThrow();
  });

  it('propagates denied membership reads and writes without falling back', async () => {
    const fetch = vi.fn().mockImplementation(async () => Response.json({ code: 'RESOURCE_FORBIDDEN' }, { status: 403 }));
    vi.stubGlobal('fetch', fetch);

    await expect(engineeringApi.getProjectMembers(projectId)).rejects.toMatchObject({ status: 403 });
    await expect(engineeringApi.replaceProjectMembers(cleared)).rejects.toMatchObject({ status: 403 });
    expect(fetch).toHaveBeenCalledTimes(2);
  });
});

describe('job access revisions', () => {
  const acl = { projectId: 'retail.1', entries: [], revision: '11' };
  const project = { projectId: 'retail.1', members: [], revision: '0' };

  it('submits the loaded ACL revision and returns the updated revision', async () => {
    const updated = { ...acl, revision: '12' };
    const fetch = vi.fn().mockResolvedValueOnce(Response.json(acl)).mockResolvedValueOnce(Response.json(updated));
    vi.stubGlobal('fetch', fetch);

    const current = await engineeringApi.getJobAcl(id);
    await expect(engineeringApi.replaceJobAcl(id, current)).resolves.toEqual(updated);
    expect(JSON.parse(fetch.mock.calls[1][1].body)).toEqual(acl);
  });

  it('preserves the initial project revision "0" when adding the first member', async () => {
    const updated = { ...project, members: ['alice'], revision: '1' };
    const fetch = vi.fn().mockResolvedValueOnce(Response.json(project)).mockResolvedValueOnce(Response.json(updated));
    vi.stubGlobal('fetch', fetch);

    const current = await engineeringApi.getProjectMembers(project.projectId);
    await expect(engineeringApi.replaceProjectMembers({ ...current, members: ['alice'] })).resolves.toEqual(updated);
    expect(JSON.parse(fetch.mock.calls[1][1].body)).toEqual({ ...project, members: ['alice'] });
  });

  it('surfaces conflicts without retrying either write', async () => {
    const fetch = vi.fn().mockImplementation(async () => Response.json({}, { status: 409 }));
    vi.stubGlobal('fetch', fetch);

    await expect(engineeringApi.replaceJobAcl(id, acl)).rejects.toMatchObject({ status: 409 });
    await expect(engineeringApi.replaceProjectMembers(project)).rejects.toMatchObject({ status: 409 });
    expect(fetch).toHaveBeenCalledTimes(2);
  });
});
