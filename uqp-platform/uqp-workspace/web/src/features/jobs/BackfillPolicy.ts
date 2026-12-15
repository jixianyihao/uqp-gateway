import type { BackfillBatch, BackfillRange, BackfillSubmission, JobItem } from '../../api/lakehouse/engineering';
import { requestKey } from '../../lib/requestKey';
import { validBusinessDate } from './ManualJobRun';

export type BackfillTarget = Pick<JobItem,
  'id' | 'name' | 'canRun' | 'runTimezone' | 'runBusinessDateOffsetDays' | 'approvedApprovalId' | 'approvedPayloadSha256'>;

export function dateCount({ from, to }: BackfillRange) {
  if (!validBusinessDate(from) || !validBusinessDate(to) || from > to) return 0;
  return (Date.parse(to) - Date.parse(from)) / 86_400_000 + 1;
}

export function rangeError(range: BackfillRange) {
  const count = dateCount(range);
  if (!count) return '请选择有效的起止日期，结束日期不能早于开始日期';
  return count > 31 ? '含首尾日期，单次最多可补 31 天' : null;
}

export function matchesRelease(job: BackfillTarget, batch: BackfillBatch) {
  return job.id === batch.jobId && job.runTimezone === batch.timezone
    && job.approvedApprovalId === batch.approvalId && job.approvedPayloadSha256 === batch.payloadSha256;
}

export function validBackfillBatch(jobId: string, batch: BackfillBatch) {
  if (!batch || batch.jobId !== jobId || typeof batch.approvalId !== 'string' || !batch.approvalId
      || typeof batch.timezone !== 'string' || !batch.timezone || batch.parallelism !== 1
      || !/^[a-fA-F0-9]{64}$/.test(batch.payloadSha256) || typeof batch.failedOnly !== 'boolean'
      || rangeError(batch) || !Array.isArray(batch.days) || batch.days.length !== dateCount(batch)) return false;
  const start = Date.parse(batch.from);
  return batch.days.every((day, i) => day && typeof day.status === 'string' && (!day.runId || typeof day.runId === 'string')
    && day.businessDate === new Date(start + i * 86_400_000).toISOString().slice(0, 10));
}

export interface BackfillPlan {
  preview: BackfillBatch;
  submission: BackfillSubmission;
}

export function prepareBackfill(job: BackfillTarget, range: BackfillRange, preview: BackfillBatch): BackfillPlan {
  if (!job.canRun || job.runBusinessDateOffsetDays === undefined || !validBackfillBatch(job.id, preview)
      || !matchesRelease(job, preview) || preview.from !== range.from || preview.to !== range.to
      || preview.failedOnly !== range.failedOnly || preview.batchId
      || preview.days.some(({ status }) => status !== 'READY' && status !== 'IN_PROGRESS'
        && !(range.failedOnly && status === 'NOT_FAILED'))) {
    throw new Error('无法核对已发布版本或补数日期，请刷新作业列表后重新预览');
  }
  const { from, to, failedOnly, approvalId, payloadSha256 } = preview;
  const previewReadyDates = preview.days.filter(({ status }) => status === 'READY').map(({ businessDate }) => businessDate);
  return { preview, submission: { from, to, failedOnly, approvalId, payloadSha256, previewReadyDates, requestKey: requestKey() } };
}

export function matchesReceipt(job: BackfillTarget, plan: BackfillPlan, batch: BackfillBatch) {
  const { preview } = plan;
  return validBackfillBatch(job.id, batch) && matchesRelease(job, batch)
    && batch.from === preview.from && batch.to === preview.to && batch.failedOnly === preview.failedOnly
    && batch.days.every(({ status, businessDate }) => {
      const skip = status === 'IN_PROGRESS' || status === 'NOT_FAILED';
      if (!batch.batchId) return skip;
      return status !== 'READY' && plan.submission.previewReadyDates.includes(businessDate) === !skip;
    });
}

export function failedDates(batch: BackfillBatch) {
  return batch.days.filter(({ status }) => status === 'FAILED').map(({ businessDate }) => businessDate);
}

export function canRetryFailed(job: BackfillTarget, batch: BackfillBatch) {
  return job.canRun && job.runBusinessDateOffsetDays !== undefined && !!batch.batchId && matchesRelease(job, batch)
    && batch.days.some((day) => day.status === 'FAILED' && !day.failureReason);
}
