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
const draw = (state: ReturnType<typeof useEtlReview>['state'], approval = item) =>
  renderToStaticMarkup(<EtlSubmissionReview item={approval} review={{ state, retry: vi.fn(), pending: false }} />);
describe('ETL 送审核对', () => {
  it('核对编号和 SHA 后展示完整内容及执行边界', () => {
    const html = draw({ status: 'reviewed', data });
    for (const label of [
      '按版本汇总',
      '任务顺序',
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
  it('核对整份依赖图，保留提交位置并在折叠的任务标题中标明上游', () => {
    const tasks = [
      { ...data.tasks[0], index: 1, taskKey: 'daily', dependsOn: ['check', 'source'] },
      { ...data.tasks[0], index: 2, taskKey: 'source', dependsOn: [] },
      { ...data.tasks[0], index: 3, taskKey: 'check', dependsOn: [] },
      { ...data.tasks[0], index: 4, taskKey: 'archive', dependsOn: ['daily'] },
    ];
    const approval = { ...item, payload: { ...item.payload, taskCount: tasks.length } };
    const html = draw({ status: 'reviewed', data: { ...data, tasks } }, approval);
    expect(html).toContain('任务依赖');
    expect(html).not.toContain('任务顺序');
    expect(html).toContain('起点');
    expect(html).toContain('上游全部成功后执行');
    expect(html).toContain('check、source');
    const lastSummary = html.slice(html.lastIndexOf('<summary>'), html.lastIndexOf('</summary>'));
    expect(lastSummary).toContain('archive');
    expect(lastSummary).toContain('<code>daily</code>');
  });
  it.each([
    { taskKey: 'daily' },
    { taskKey: 'daily', dependsOn: ['missing'] },
    { taskKey: 'daily', dependsOn: ['daily'] },
  ])('拒绝无法核对的依赖图 %o', (patch) => {
    const html = draw({ status: 'reviewed', data: { ...data, tasks: [{ ...data.tasks[0], ...patch }] } });
    expect(html).toContain('核对未通过');
    expect(html).not.toContain('daily');
  });
  it('作业版本已经变化时拒绝返回旧的依赖图', () => {
    const tasks = [{ ...data.tasks[0], taskKey: 'private_rollup', dependsOn: [] }];
    const html = draw({ status: 'reviewed', data: { ...data, tasks, definitionMatches: false } });
    expect(html).toContain('核对未通过');
    expect(html).not.toContain('private_rollup');
  });
  it('只有整单一致才能确认业务日期偏移，手动排期仍保留时区', () => {
    const tasks = [{ ...data.tasks[0], queryId: '', sql: "SELECT DATE '${business_date}'", businessDateOffsetDays: -1 }];
    const current = { ...data, tasks, scheduleCron: '' };
    const html = draw({ status: 'reviewed', data: current });
    for (const text of ['手动触发', 'Asia/Shanghai', '偏移 -1 天', '手动指定日期', '${business_date}']) {
      expect(html).toContain(text);
    }
    for (const patch of [{ definitionMatches: false }, { tasks: [{ ...tasks[0], businessDateOffsetDays: 1 }] }]) {
      const invalid = draw({ status: 'reviewed', data: { ...current, ...patch } });
      expect(invalid).toContain('核对未通过');
      expect(invalid).not.toContain('${business_date}');
    }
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
