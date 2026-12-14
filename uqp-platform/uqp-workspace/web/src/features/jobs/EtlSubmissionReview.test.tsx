import { renderToStaticMarkup } from 'react-dom/server';
import { describe, expect, it, vi } from 'vitest';
import type { ApprovalItem, EtlReview } from '../../api/lakehouse/governance';
import { EtlSubmissionReview, reviewMatches, type useEtlReview } from './EtlSubmissionReview';

const item: ApprovalItem = {
  id: 'review-1',
  kind: 'ETL_RELEASE',
  tenantId: 'terminal',
  title: '指纹解锁日报',
  requesterAccount: 'ops',
  riskLevel: 'HIGH',
  status: 'PENDING',
  reason: '调整机型和版本分组',
  decisionComment: '',
  targetSummary: '日报',
  createdAt: '2026-12-01T12:35:10Z',
  updatedAt: '2026-12-01T12:35:10Z',
  payload: { jobId: 'job-1', taskCount: 1, servicePrincipalId: 'tenant-reader' },
  payloadSha256: 'f'.repeat(64),
};
const data: EtlReview = {
  approvalId: item.id,
  jobId: 'job-1',
  version: 'uqp.etl.v1',
  definitionSha256: 'd'.repeat(64),
  createdAt: item.createdAt,
  payloadSha256: item.payloadSha256,
  scheduleCron: '15 8 * * *',
  timezone: 'Asia/Shanghai',
  maxRetries: 2,
  timeoutSec: 300,
  servicePrincipalId: 'tenant-reader',
  dagId: 'ops-day',
  definitionMatches: true,
  tasks: [
    {
      index: 1,
      name: '按版本汇总',
      queryId: 'q1',
      engine: 'TRINO',
      cid: 'lake',
      catalog: 'datalake',
      schema: 'terminal_ops',
      readOnly: true,
      status: 'MATCHED',
      sql: 'SELECT model FROM datalake.terminal_ops.fold_fingerprint',
    },
  ],
};
const draw = (state: ReturnType<typeof useEtlReview>['state']) =>
  renderToStaticMarkup(<EtlSubmissionReview item={item} review={{ state, retry: vi.fn(), pending: false }} />);
describe('ETL 送审核对', () => {
  it('核对编号和 SHA 后展示完整内容及执行边界', () => {
    const html = draw({ status: 'reviewed', data });
    for (const label of [
      '按版本汇总',
      '只读',
      '15 8 * * *',
      'Asia/Shanghai',
      'tenant-reader',
      'ops-day',
      '300',
      'SELECT model',
      'datalake.terminal_ops',
      item.payloadSha256,
      data.definitionSha256,
      item.reason,
    ])
      expect(html).toContain(label);
  });
  it.each([
    { approvalId: 'else' },
    { payloadSha256: '0'.repeat(64) },
    { jobId: 'other' },
    { tasks: [] },
    { tasks: [{ ...data.tasks[0], index: 2 }] },
    { tasks: [{ ...data.tasks[0], sql: '' }] },
  ])('拒绝回执错配 %o', (patch) => {
    const changed = { ...data, ...patch };
    expect(reviewMatches(item, changed)).toBe(false);
    const html = draw({ status: 'reviewed', data: changed });
    expect(html).toContain('核对未通过');
    expect(html).not.toContain('SELECT model');
  });
  it.each(['CHANGED', 'UNAVAILABLE'] as const)('隐藏无法核对的旧内容 %s', (status) => {
    const html = draw({
      status: 'reviewed',
      data: { ...data, definitionMatches: false, tasks: [{ index: 1, status, sql: 'STALE_SECRET' }] },
    });
    expect(html).not.toContain('STALE_SECRET');
    expect(html).not.toContain('允许写入');
    expect(html).toContain('已隐藏 SQL');
  });
  it('无额外授权只保留原审批摘要，隐藏载荷内容', () => {
    const html = draw({ status: 'restricted' });
    expect(html).toContain('仅显示送审摘要');
    expect(html).toContain(item.payloadSha256);
    expect(html).not.toContain('SELECT');
    expect(html).not.toContain('按版本汇总');
  });
});
