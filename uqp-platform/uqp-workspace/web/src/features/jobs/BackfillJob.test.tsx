import { renderToStaticMarkup } from 'react-dom/server';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { engineeringApi, type BackfillBatch, type BackfillRange } from '../../api/lakehouse/engineering';
import type { ModalProps } from '../../components';
import { BackfillDetails } from './BackfillDetails';
import { BackfillDialog, BackfillJob } from './BackfillJob';
import {
  canRetryFailed, dateCount, failedDates, matchesReceipt, prepareBackfill, rangeError, validBackfillBatch, type BackfillTarget,
} from './BackfillPolicy';

vi.mock('../../components', async (importOriginal) => ({
  ...await importOriginal<typeof import('../../components')>(),
  Modal: ({ children, footer }: ModalProps) => <>{children}{footer}</>,
}));

const job: BackfillTarget = {
  id: 'fingerprint/daily', name: '指纹解锁日报', canRun: true,
  runTimezone: 'Asia/Shanghai', runBusinessDateOffsetDays: 0,
  approvedApprovalId: 'approval', approvedPayloadSha256: 'c'.repeat(64),
};
const range: BackfillRange = { from: '2024-02-28', to: '2024-03-01', failedOnly: true };
const preview: BackfillBatch = {
  ...range, jobId: job.id, parallelism: 1, timezone: job.runTimezone!, approvalId: job.approvedApprovalId!,
  payloadSha256: job.approvedPayloadSha256!,
  days: [
    { businessDate: '2024-02-28', status: 'READY' },
    { businessDate: '2024-02-29', status: 'IN_PROGRESS' },
    { businessDate: '2024-03-01', status: 'NOT_FAILED' },
  ],
};
const history = {
  ...preview, batchId: 'bf1', days: [{ ...preview.days[0], status: 'FAILED', runId: 'run1' }, ...preview.days.slice(1)],
};

afterEach(() => {
  vi.unstubAllGlobals();
});

describe('已发布作业区间补数', () => {
  it('只有带业务日期的 Git 版本显示入口，无运行权限只能看记录', () => {
    const render = (target: BackfillTarget) => renderToStaticMarkup(<BackfillJob job={target} onDenied={vi.fn()} />);
    expect(render(job)).toContain('区间补数');
    expect(render({ ...job, canRun: false })).toContain('补数记录');
    expect(render({ ...job, runTimezone: undefined })).toBe('');
    expect(render({ ...job, runBusinessDateOffsetDays: undefined })).toBe('');
    const readOnly = renderToStaticMarkup(<BackfillDialog job={{ ...job, canRun: false }} onClose={vi.fn()} onDenied={vi.fn()} />);
    expect(readOnly).not.toContain('新建补数');
    expect(readOnly).not.toContain('补数开始日期');
    expect(readOnly).toContain('刷新批次');
  });

  it('按自然日包含首尾，最多 31 天，拦截无效日期和倒序', () => {
    expect(dateCount(range)).toBe(3);
    expect(dateCount({ ...range, to: range.from })).toBe(1);
    expect(rangeError({ ...range, from: '2024-01-31', to: '2024-03-01' })).toBeNull();
    expect(rangeError({ ...range, from: '2024-01-30', to: '2024-03-01' })).toContain('31');
    expect(rangeError({ ...range, from: '2024-02-30' })).toBeTruthy();
    expect(rangeError({ ...range, to: '2024-01-01' })).toBeTruthy();
  });

  it('只提交预览中已确认的 READY 日，响应丢失后重试复用同一请求键', async () => {
    const fetch = vi.fn().mockResolvedValueOnce(Response.json(preview))
      .mockRejectedValueOnce(new Error('timeout'))
      .mockResolvedValueOnce(Response.json(history))
      .mockResolvedValueOnce(Response.json({ batches: [history] }));
    vi.stubGlobal('fetch', fetch);
    const batch = await engineeringApi.previewBackfill(job.id, range);
    const plan = prepareBackfill(job, range, batch);
    expect(fetch.mock.calls[0][0]).toEqual('/ws/api/v1/jobs/fingerprint%2Fdaily/backfills/preview');
    expect(JSON.parse(fetch.mock.calls[0][1].body)).toEqual(range);
    expect(plan.submission).toEqual({
      ...range, approvalId: preview.approvalId, payloadSha256: preview.payloadSha256,
      requestKey: expect.stringMatching(/^[a-f0-9-]{36}$/), previewReadyDates: ['2024-02-28'],
    });
    await expect(engineeringApi.submitBackfill(job.id, plan.submission)).rejects.toThrow('timeout');
    const pending = renderToStaticMarkup(
      <BackfillDialog job={job} onDenied={vi.fn()} onClose={vi.fn()} uncertain={plan} />,
    );
    for (const text of ['可能重复写入', '用原请求键重试', '跳过 2 天', '并发 1', plan.submission.requestKey]) {
      expect(pending).toContain(text);
    }
    const receipt = await engineeringApi.submitBackfill(job.id, plan.submission);
    expect(fetch.mock.calls[1][1].body).toEqual(fetch.mock.calls[2][1].body);
    expect(matchesReceipt(job, plan, receipt)).toBe(true);
    expect(matchesReceipt(job, plan, { ...receipt, days: receipt.days.map((day) => ({ ...day, status: 'RUNNING' })) })).toBe(false);
    expect(matchesReceipt(job, plan, { ...receipt, approvalId: 'stale' })).toBe(false);
    expect(await engineeringApi.listBackfills(job.id)).toEqual([history]);
    expect(fetch.mock.calls[3][0]).toEqual('/ws/api/v1/jobs/fingerprint%2Fdaily/backfills');
    expect(fetch.mock.calls[3][1].method).toBe('GET');
  });

  it.each([
    { jobId: 'other' }, { approvalId: 'stale' }, { payloadSha256: 'b'.repeat(64) }, { timezone: 'UTC' },
    { failedOnly: false }, { parallelism: 2 }, { days: preview.days.slice(1) }, { days: [...preview.days].reverse() },
    { days: [preview.days[0], preview.days[0], preview.days[2]] },
    { days: preview.days.map((day) => ({ ...day, status: 'UNKNOWN' })) },
  ])('版本、区间或日清单无法确认时不构造提交请求 %j', (patch) => {
    expect(() => prepareBackfill(job, range, { ...preview, ...patch })).toThrow();
  });

  it('仅允许当前版本明确失败的日期进入重试预览，取消和状态未明不会列入', () => {
    const batch = {
      ...history, days: [history.days[0], { ...history.days[1], status: 'CANCELLED' }, { ...history.days[2], status: 'UNKNOWN' }],
    };
    expect(validBackfillBatch(job.id, batch)).toBe(true);
    expect(failedDates(batch)).toEqual(['2024-02-28']);
    expect(canRetryFailed(job, batch)).toBe(true);
    for (const failureReason of ['dispatch_rejected', 'release_changed'] as const) {
      expect(canRetryFailed(job, { ...batch, days: batch.days.map(day => ({ ...day, failureReason })) })).toBe(false);
    }
    expect(canRetryFailed({ ...job, canRun: false }, batch)).toBe(false);
    expect(canRetryFailed({ ...job, approvedApprovalId: 'new' }, batch)).toBe(false);
    expect(canRetryFailed(job, { ...batch, days: batch.days.slice(1) })).toBe(false);
    const draw = (canRun: boolean) => renderToStaticMarkup(<BackfillDetails job={{ ...job, canRun }} batch={batch} retry={vi.fn()} />);
    for (const text of ['失败日期', '预览仅失败重试', '已取消', '待核查', 'run1']) expect(draw(true)).toContain(text);
    expect(draw(false)).not.toContain('预览仅失败重试');
  });
});
