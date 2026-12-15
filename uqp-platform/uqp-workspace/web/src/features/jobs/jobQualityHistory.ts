import {
  engineeringApi,
  type JobQualityObservation,
  type JobQualityReport,
  type JobQualityRun,
  type JobRunItem,
} from '../../api/lakehouse/engineering';
import { jobAccessLost } from './jobAccess';

export type QualityLimit = 10 | 30 | 100;
export type QualityTarget = Pick<JobRunItem, 'id' | 'jobId' | 'tenantId' | 'canViewLogs'>;
type QualityResponse = { report: JobQualityReport } | { error: string } | { denied: true };
const unavailable = { error: '无法核对质量记录，请刷新后重试。' };
const timestamp = (value: string) => typeof value === 'string' && Number.isFinite(Date.parse(value));
const count = (value?: string) => value === undefined || (typeof value === 'string'
  && /^(0|[1-9]\d{0,18})$/.test(value) && BigInt(value) <= 9223372036854775807n);
const validKey = (key: string, max: number) => typeof key === 'string' && key.length <= max && /^[a-zA-Z][a-zA-Z0-9_]*$/.test(key);

function observation(row: JobQualityObservation, details: boolean): JobQualityObservation {
  const { taskKey, ruleKey, ruleSha256, attempt, recordedAt, blocked } = row;
  if (!validKey(taskKey, 64) || !validKey(ruleKey, 40) || typeof ruleSha256 !== 'string' || !/^[a-f0-9]{64}$/.test(ruleSha256)
    || !Number.isSafeInteger(attempt) || attempt < 1 || !timestamp(recordedAt) || typeof blocked !== 'boolean') {
    throw new Error('无效的质量记录');
  }
  const base = { taskKey, ruleKey, ruleSha256, attempt, recordedAt, blocked };
  // Keep only the public projection in memory, even if a server returned privileged fields by mistake.
  if (!details) return base;
  const { policy, outcome, inputCount, invalidCount } = row;
  if ((policy !== undefined && !['KEEP', 'DROP', 'FAIL'].includes(policy))
      || (outcome !== undefined && !['PASSED', 'VIOLATIONS', 'BLOCKED', 'UNAVAILABLE'].includes(outcome))
      || (outcome !== undefined && (outcome === 'BLOCKED' || outcome === 'UNAVAILABLE') !== blocked)
      || (outcome === 'UNAVAILABLE' && (inputCount !== undefined || invalidCount !== undefined))
      || !count(inputCount) || !count(invalidCount)
      || (inputCount !== undefined && invalidCount !== undefined && BigInt(invalidCount) > BigInt(inputCount))) {
    throw new Error('无效的质量计数');
  }
  return { ...base, policy, outcome, inputCount, invalidCount };
}

const versionId = (row: JobQualityObservation) => [row.taskKey, row.ruleKey, row.ruleSha256].join(':');

export async function readJobQuality(target: QualityTarget, limit: QualityLimit,
  current: () => boolean): Promise<QualityResponse | undefined> {
  if (!current()) return;
  try {
    const data = await engineeringApi.getJobQuality(target.jobId, limit);
    if (!current()) return;
    if (data.jobId !== target.jobId || data.tenantId !== target.tenantId
      || typeof data.canViewCounts !== 'boolean' || data.canViewCounts !== target.canViewLogs) return { denied: true };
    if (!Array.isArray(data.runs) || data.runs.length > limit) return unavailable;
    const seen = new Set<string>();
    const runs = data.runs.map(({ runId, startedAt, triggerType, status, businessDate, observations }) => {
      if (typeof runId !== 'string' || !runId || seen.has(runId) || !timestamp(startedAt) || typeof triggerType !== 'string'
        || !['FAILED', 'SUCCEEDED', 'QUEUED', 'RUNNING', 'CANCELLED'].includes(status)
        || (businessDate !== undefined && (typeof businessDate !== 'string' || !/^\d{4}-\d{2}-\d{2}$/.test(businessDate)))
        || !Array.isArray(observations)) throw new Error('无效的运行记录');
      seen.add(runId);
      const attempts = new Set<string>();
      return {
        runId, startedAt, triggerType, status, businessDate,
        observations: observations.map((item) => {
          const row = observation(item, data.canViewCounts);
          const key = versionId(row) + ':' + row.attempt;
          if (attempts.has(key)) throw new Error('重复的质量记录');
          attempts.add(key);
          return row;
        }),
      };
    });
    return { report: { jobId: target.jobId, tenantId: target.tenantId, canViewCounts: data.canViewCounts, runs } };
  } catch (error) {
    if (current()) return jobAccessLost(error) ? { denied: true } : unavailable;
  }
}

type Series = {
  id: string;
  title: string;
  sha: string;
  byRun: Map<string, JobQualityObservation[]>;
};

export function qualitySeries(runs: JobQualityRun[]) {
  const series = new Map<string, Series>();
  for (const run of runs) {
    for (const row of run.observations) {
      const id = versionId(row);
      let s = series.get(id);
      if (!s) {
        s = { id, title: row.taskKey + ' / ' + row.ruleKey, sha: row.ruleSha256, byRun: new Map() };
        series.set(id, s);
      }
      const attempts = s.byRun.get(run.runId) ?? [];
      attempts.push(row);
      s.byRun.set(run.runId, attempts);
    }
  }
  for (const s of series.values()) {
    for (const attempts of s.byRun.values()) attempts.sort((a, b) => b.attempt - a.attempt);
  }
  return [...series.values()];
}

export function qualityRate({ invalidCount, inputCount }: JobQualityObservation) {
  if (invalidCount === undefined || inputCount === undefined || inputCount === '0') return;
  const total = BigInt(inputCount);
  const bad = BigInt(invalidCount);
  // Round as integers. Counts can exceed Number.MAX_SAFE_INTEGER.
  const bps = Number((bad * 10000n + total / 2n) / total);
  const label = bad === 0n ? '0%' : bad === total ? '100%' : bps === 0 ? '<0.01%' :
    bps === 10000 ? '>99.99%' : (bps / 100).toFixed(2) + '%';
  return { label, bps, hasInvalid: bad > 0n };
}
