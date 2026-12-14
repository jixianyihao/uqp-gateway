import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  etlReleasePayload,
  gitReviewUrl,
  governanceApi,
  isGitRelease,
  validEtlDirectory,
  type EtlRepositories,
} from './governance';

const job = { id: 'sales/job', canEdit: true, canRun: true, enabled: true, scheduleCron: '0 8 * * *' };
const target = { repositoryId: 'sales', directory: 'reporting/day' };
const git: EtlRepositories = {
  enabled: true,
  repositories: ['sales', 'finance'].map((id) => ({
    id,
    label: id,
    project: 'team/' + id,
    root: 'dags',
    branch: 'main',
    bundle: id,
    reviewers: ['alice'],
  })),
};

afterEach(() => vi.unstubAllGlobals());

describe('ETL release destinations', () => {
  it('拒绝把暂停的定时作业提交到 Git，保留本地草稿审核与手动作业', () => {
    const stopped = { ...job, enabled: false };
    expect(etlReleasePayload(stopped, 'sp', git, target)).toBeNull();
    expect(etlReleasePayload(stopped, 'sp', { enabled: false, repositories: [] }, target)).toMatchObject({ jobId: job.id });
    expect(etlReleasePayload({ ...stopped, scheduleCron: '' }, 'sp', git, target)).toMatchObject(target);
  });

  it('loads the job-specific destination and never treats a broken configuration response as local mode', async () => {
    const fetch = vi
      .fn()
      .mockResolvedValueOnce(Response.json({ ...git, selected: target }))
      .mockResolvedValueOnce(Response.json({}));
    vi.stubGlobal('fetch', fetch);
    expect(await governanceApi.listEtlRepositories(job.id, 'bob')).toEqual({ ...git, selected: target });
    expect(fetch).toHaveBeenCalledWith(
      '/ws/api/v1/etl/repositories?jobId=sales%2Fjob',
      expect.objectContaining({ method: 'GET' }),
    );
    await expect(governanceApi.listEtlRepositories(job.id, 'bob')).rejects.toThrow('ETL');
    expect(etlReleasePayload(job, 'sp', null, target)).toBeNull();
  });

  it('unlocks a first release with selected={} and excludes the applicant from the review list', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockImplementation(() => Response.json({ ...git, selected: {} })),
    );
    const first = await governanceApi.listEtlRepositories(job.id, 'bob');
    expect(first.selected).toBeNull();
    expect(etlReleasePayload(job, 'sp', first, target)).toMatchObject(target);
    const selfOnly = await governanceApi.listEtlRepositories(job.id, 'ALICE');
    expect(selfOnly.repositories[0].reviewers).toEqual([]);
    expect(etlReleasePayload(job, 'sp', selfOnly, target)).toBeNull();
    expect(etlReleasePayload(job, 'sp', { ...first, connected: false }, target)).toBeNull();
  });

  it('preserves the local payload only when Git publishing is disabled', () => {
    expect(etlReleasePayload(job, 'sp', { enabled: false, repositories: [] }, target)).toEqual({
      jobId: job.id,
      servicePrincipalId: 'sp',
    });
  });

  it('requires both edit and run access, an active service principal and a configured tenant repository', () => {
    expect(etlReleasePayload({ ...job, canEdit: false }, 'sp', git, target)).toBeNull();
    expect(etlReleasePayload({ ...job, canRun: false }, 'sp', git, target)).toBeNull();
    expect(etlReleasePayload(job, '', git, target)).toBeNull();
    expect(etlReleasePayload(job, 'sp', { enabled: true, repositories: [] }, target)).toBeNull();
    for (const repositoryId of ['', 'other']) {
      expect(etlReleasePayload(job, 'sp', git, { ...target, repositoryId })).toBeNull();
    }
  });

  it('permits the repository prefix itself, and locks both fields on subsequent releases', () => {
    const fixed = { ...git, selected: target };
    expect(etlReleasePayload(job, 'sp', git, { ...target, directory: '' })).toEqual({
      jobId: job.id,
      servicePrincipalId: 'sp',
      repositoryId: target.repositoryId,
      directory: '',
    });
    expect(etlReleasePayload(job, 'sp', fixed, target)).toEqual({ jobId: job.id, servicePrincipalId: 'sp', ...target });
    expect(etlReleasePayload(job, 'sp', fixed, { ...target, repositoryId: 'finance' })).toBeNull();
    expect(etlReleasePayload(job, 'sp', fixed, { ...target, directory: 'other' })).toBeNull();
  });

  it('checks both segment and total directory lengths', () => {
    const maxDirectory = 'a/'.repeat(119) + 'ok';
    expect(validEtlDirectory(maxDirectory)).toBe(true);
    expect(validEtlDirectory(maxDirectory + 'x')).toBe(false);
    expect(validEtlDirectory('_day/2026-12/v1.0/' + 'a'.repeat(63))).toBe(true);
    expect(validEtlDirectory('a'.repeat(64))).toBe(false);
  });

  it.each([
    '..',
    '../a',
    'a/../b',
    './a',
    '/a',
    'a//b',
    'a/',
    '.git',
    'a./b',
    'a..b',
    'C:\\a',
    'a\\b',
    '%2e%2e',
    'a b',
  ])('blocks invalid relative directory %s', (directory) =>
    expect(etlReleasePayload(job, 'sp', git, { ...target, directory })).toBeNull(),
  );
});

describe('Git approval tracking', () => {
  it('recognizes a Git release before its first result is available and leaves legacy approvals alone', () => {
    const item = { kind: 'ETL_RELEASE', status: 'PENDING', payload: { ...target } } as const;
    expect(isGitRelease(item)).toBe(true);
    expect(isGitRelease({ ...item, status: 'GIT_PENDING', payload: {} })).toBe(true);
    expect(isGitRelease({ ...item, payload: { jobId: job.id } })).toBe(false);
    expect(isGitRelease({ ...item, kind: 'TABLE_DDL' })).toBe(false);
  });

  it('syncs the original request without posting another approval', async () => {
    const updated = { id: 'a/1', result: { phase: 'REVIEWING' } };
    const fetch = vi.fn().mockResolvedValueOnce(Response.json(updated));
    vi.stubGlobal('fetch', fetch);
    expect(await governanceApi.syncApproval(updated.id)).toEqual(updated);
    expect(fetch).toHaveBeenCalledExactlyOnceWith(
      '/ws/api/v1/approvals/a%2F1/sync',
      expect.objectContaining({ method: 'POST', body: '{}' }),
    );
  });

  it('links only to absolute HTTPS review URLs without embedded credentials', () => {
    const url = 'https://git.example.com/team/project/reviews/42';
    expect(gitReviewUrl(url)).toBe(url);
    for (const bad of [
      undefined,
      'javascript:alert(1)',
      '//git.example.com',
      'http://git.example.com',
      'https://',
      'https://git:pw@foo.bar',
    ]) {
      expect(gitReviewUrl(bad)).toBeUndefined();
    }
  });
});
