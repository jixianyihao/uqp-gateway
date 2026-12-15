import { useEffect, useState } from 'react';
import { engineeringApi, type BackfillBatch, type BackfillRange } from '../../api/lakehouse/engineering';
import { Alert, Button, Select, Spinner, Tag } from '../../components';
import { safeErrMsg } from '../../pages/lakehouse/shared';
import { canRetryFailed, failedDates, matchesRelease, validBackfillBatch, type BackfillTarget } from './BackfillPolicy';
import { jobAccessLost } from './jobAccess';

const statusLabels = new Map([
  ['READY', '待提交'], ['IN_PROGRESS', '跳过 · 处理中'], ['NOT_FAILED', '跳过 · 无明确失败'],
  ['QUEUED', '排队中'], ['RUNNING', '运行中'], ['SUCCEEDED', '成功'], ['FAILED', '失败'], ['CANCELLED', '已取消'],
]);

export function BackfillDetails({ job, batch, retry }: {
  job: BackfillTarget;
  batch: BackfillBatch;
  retry?: (range: BackfillRange) => void;
}) {
  const failures = failedDates(batch);
  const skipped = batch.days.filter(({ status }) => status === 'IN_PROGRESS' || status === 'NOT_FAILED').length;
  const ready = batch.days.filter(({ status }) => status === 'READY').length;
  const historical = !matchesRelease(job, batch);
  return (
    <section className="backfill-summary" aria-label="逐日补数详情">
      <div className="backfill-title">
        <strong>{batch.from} 至 {batch.to}</strong>
        <span>{batch.days.length} 天 · {ready ? `待提交 ${ready} 天 · ` : ''}跳过 {skipped} 天 · 失败 {failures.length} 天</span>
        <Tag tone={historical ? 'warning' : 'neutral'}>{historical ? '历史版本' : '生效版本'}</Tag>
      </div>
      <div className="db-field__hint">
        {batch.failedOnly ? '仅重试失败日期' : '整个区间'} · {batch.timezone} · 按日期依次投递，并发 {batch.parallelism}
        {batch.batchId && <div>批次 <code>{batch.batchId}</code></div>}
        <details>
          <summary>审批单 {batch.approvalId}</summary>
          SHA-256 <code>{batch.payloadSha256}</code>
        </details>
      </div>
      {failures.length > 0 && (
        <Alert tone="error" title="失败日期">
          <div className="backfill-failures">{failures.join('、')}</div>
          {retry && canRetryFailed(job, batch) && (
            <Button size="small" onClick={() => retry({ from: batch.from, to: batch.to, failedOnly: true })}>
              预览仅失败重试
            </Button>
          )}
        </Alert>
      )}
      <div className="backfill-days">
        {batch.days.map(({ businessDate, status, runId, failureReason }) => (
          <div key={businessDate}>
            <time dateTime={businessDate}>{businessDate}</time>
            <Tag tone={status === 'SUCCEEDED' ? 'success' : status === 'FAILED' ? 'danger'
              : ['READY', 'QUEUED', 'RUNNING'].includes(status) ? 'accent' : 'neutral'}>
              {failureReason === 'release_changed' ? '版本变化 · 未投递'
                : failureReason === 'dispatch_rejected' ? '投递前检查失败'
                : statusLabels.get(status) ?? '待核查'}
            </Tag>
            {runId && <code title={runId}>运行 {runId}</code>}
          </div>
        ))}
      </div>
    </section>
  );
}

export function BackfillHistory({ job, onDenied, retry }: {
  job: BackfillTarget;
  onDenied: () => void;
  retry?: (range: BackfillRange) => void;
}) {
  const [revision, setRevision] = useState(0);
  const [batches, setBatches] = useState<BackfillBatch[]>();
  const [selected, setSelected] = useState('');
  const [error, setError] = useState('');
  useEffect(() => {
    let active = true;
    setBatches(undefined);
    setError('');
    void engineeringApi.listBackfills(job.id).then((list) => {
      if (!active) return;
      if (!Array.isArray(list) || list.some((batch) => !validBackfillBatch(job.id, batch) || !batch.batchId)) {
        throw new Error('无法核对补数记录，请刷新后重试');
      }
      setBatches(list);
    }).catch((err) => {
      if (!active) return;
      if (jobAccessLost(err)) onDenied();
      else setError(safeErrMsg(err));
    });
    return () => { active = false; };
  }, [job.id, revision, onDenied]);
  const chosen = batches?.find((batch) => batch.batchId === selected) ?? batches?.[0];
  return (
    <>
      <div className="backfill-title">
        {chosen && batches && (
          <div style={{ flex: '1 1 300px', minWidth: 0 }}>
            <Select aria-label="选择补数批次" value={chosen.batchId} onChange={setSelected}
              options={batches.map((batch) => ({
                value: batch.batchId!,
                label: `${batch.from} 至 ${batch.to} · 失败 ${failedDates(batch).length} 天 · ${batch.batchId}`,
              }))} />
          </div>
        )}
        <Button size="small" icon="refresh" disabled={!batches && !error} onClick={() => setRevision((n) => n + 1)}>刷新批次</Button>
      </div>
      {error ? <Alert tone="error">{error}</Alert> : !batches ? <Spinner label="正在读取补数批次…" /> :
        chosen ? <BackfillDetails job={job} batch={chosen} retry={retry} /> : <span className="db-muted">暂无补数记录</span>}
    </>
  );
}
