import { renderToStaticMarkup } from 'react-dom/server';
import { describe, expect, it } from 'vitest';
import type { ApprovalItem, GitReleasePhase } from '../api/lakehouse/governance';
import { approvalAction, approvalStatus, GitReleaseDetails, gitSyncAction } from './ApprovalsPage';

const local: ApprovalItem = {
  id: 'a1',
  tenantId: 'acme',
  kind: 'ETL_RELEASE',
  title: 'Daily sales',
  reason: 'Daily reporting',
  riskLevel: 'HIGH',
  status: 'PENDING',
  requesterAccount: 'alice',
  decisionComment: '',
  targetSummary: 'sales_etl',
  payload: { jobId: 'j1', servicePrincipalId: 'sp1' },
  payloadSha256: 'sha256',
  createdAt: '',
  updatedAt: '',
};

const git: ApprovalItem = {
  ...local,
  payload: { ...local.payload, repositoryId: 'reports', branch: 'main', bundle: 'daily', directory: 'sales' },
};

function release(phase: GitReleasePhase): ApprovalItem {
  return { ...git, result: { phase, path: 'dags/sales/job.py', dagId: 'job', commitSha: 'abc' } };
}

describe('ETL approval controls', () => {
  it('keeps all workspace decisions and execution actions unavailable for Git releases', () => {
    for (const status of ['PENDING', 'APPROVED'] as const) {
      for (const mode of ['mine', 'pending'] as const) {
        expect(approvalAction({ ...git, status }, mode)).toBe('git');
      }
    }
    expect(approvalAction(local, 'pending')).toBe('decide');
    expect(approvalAction(local, 'mine')).toBe('withdraw');
    expect(approvalAction({ ...local, status: 'APPROVED' }, 'mine')).toBe('execute');
    expect(approvalAction({ ...local, kind: 'DATA_EXPORT', status: 'APPROVED' }, 'mine')).toBe('download');
    expect(gitSyncAction(local, 'alice', true)).toBeNull();
  });

  it('uses the Git phase even if the local ticket status says executed', () => {
    const waiting = { ...release('WAITING_AIRFLOW'), status: 'EXECUTED' as const };
    expect(approvalStatus(waiting).label).toContain('待 Airflow 加载');
    expect(approvalStatus(git).label).toContain('待同步');
    for (const phase of ['SUBMITTING', 'SUBMIT_FAILED', 'REVIEWING', 'WAITING_AIRFLOW', 'CLOSED'] as const) {
      expect(approvalStatus(release(phase)).label).not.toContain('已发布');
      expect(approvalStatus(release(phase)).tone).not.toBe('success');
    }
    expect(approvalStatus(release('PUBLISHED')).label).toContain('已发布');
  });

  it('allows status sync for admins and applicants, and retries only for the applicant', () => {
    expect(gitSyncAction(release('REVIEWING'), 'admin', true)).toBe('sync');
    expect(gitSyncAction(release('WAITING_AIRFLOW'), 'alice', false)).toBe('sync');
    expect(gitSyncAction(release('REVIEWING'), 'other', false)).toBeNull();
    expect(gitSyncAction(release('SUBMIT_FAILED'), 'alice', false)).toBe('retry');
    expect(gitSyncAction(release('SUBMIT_FAILED'), 'admin', true)).toBeNull();
    expect(gitSyncAction(release('PUBLISHED'), 'alice', true)).toBeNull();
    expect(gitSyncAction(release('CLOSED'), 'alice', true)).toBeNull();
  });

  it('renders repository details and an isolated review link', () => {
    const item = release('REVIEWING');
    const markup = (reviewUrl: string) =>
      renderToStaticMarkup(<GitReleaseDetails item={{ ...item, result: { ...item.result, reviewUrl } }} />);
    const html = markup('https://git.example.com/review/42');
    expect(html).toContain('dags/sales/job.py');
    expect(html).toContain('reports');
    expect(html).toContain('daily');
    expect(html).toContain('href="https://git.example.com/review/42"');
    expect(html).toContain('rel="noopener noreferrer"');
    expect(markup('javascript:alert(1)')).not.toContain('href=');
    expect(markup('http://git.example.com/review/42')).not.toContain('href=');
  });
});
