import { engineeringApi, type JobRunItem, type JobTaskRunResult } from '../../api/lakehouse/engineering';
import { Alert, Button, Spinner, Tag } from '../../components';
import { formatDuration, formatNumber } from '../../lib/format';
import { RunStatusTag } from '../../pages/lakehouse/shared';
import { jobAccessLost } from './jobAccess';
import { repairScope } from './jobRepair';
import './jobRunTimeline.css';

export type TimelineSnapshot = { runId: string; tenantId: string } & (
  | { status: 'ready'; tasks: JobTaskRunResult[] }
  | { status: 'error' | 'denied' }
);

const airflow3 = (run: JobRunItem) => run.taskResults.find((task) => task.scheduler === 'AIRFLOW3');
const dagStates = new Map([
  ['dispatch_rejected', '未投递'], ['release_changed', '版本已变更'], ['unknown', '回执待确认'], ['unverified', '缺少回执'],
  ['queued', '排队中'], ['running', '运行中'], ['success', '成功'], ['failed', '失败'],
]);
const dispatchNotes = new Map([
  ['dispatch_rejected', '提交前检查未通过，任务未投递。请核对调度器配置、DAG 装载和暂停状态。'],
  ['release_changed', '调度器加载的版本已变更，本次未投递。请先核对已审核的发布版本。'],
  ['unknown', '提交结果待确认。系统只按原运行 ID 核对，请勿重复提交。'],
  ['unverified', '历史记录缺少调度回执，无法确认是否实际执行。请先核查调度器。'],
]);
const nodeStates = new Set(['SUCCEEDED', 'FAILED', 'SKIPPED', 'RUNNING', 'QUEUED', 'UNKNOWN']);

// Only a selected Airflow 3 run has a separate, permission-checked node endpoint.
// The local summary represents the whole DAG and must never masquerade as an individual node.
export async function readJobTimeline(run: JobRunItem, current: () => boolean): Promise<TimelineSnapshot | undefined> {
  if (!current() || !airflow3(run) || run.status === 'QUEUED' || dispatchNotes.has(airflow3(run)?.airflowState ?? '')) return;
  const identity = { runId: run.id, tenantId: run.tenantId };
  const scope = repairScope(run);
  if (run.triggerType === 'REPAIR' && !scope) return { ...identity, status: 'error' };
  try {
    const data = await engineeringApi.getRunTimeline(run.id);
    if (!current()) return;
    if ((data.runId !== undefined && data.runId !== run.id) || !Array.isArray(data.tasks)
        || data.tasks.some((task) => !task || !nodeStates.has(task.status)
          || typeof task.taskKey !== 'string' || !/^[a-zA-Z][a-zA-Z0-9_]{0,63}$/.test(task.taskKey))
        || new Set(data.tasks.map((task) => task.taskKey)).size !== data.tasks.length) {
      return { ...identity, status: 'error' };
    }
    // Airflow may mark a bypassed operator successful. It did not execute the original task.
    const rows = scope ? data.tasks.filter((row) => scope.effectiveKeys.includes(row.taskKey!)) : data.tasks;
    const tasks = rows.map(({ taskKey, status, attempts, offsetMs, queueMs, durationMs }) =>
      ({ taskKey, status, attempts, offsetMs, queueMs, durationMs }));
    return { ...identity, status: 'ready', tasks };
  } catch (err) {
    if (current()) return { ...identity, status: jobAccessLost(err) ? 'denied' : 'error' };
  }
}

const measured = (n?: number): n is number => typeof n === 'number' && Number.isSafeInteger(n) && n >= 0;

function axisEnd(tasks: JobTaskRunResult[], duration: number) {
  let end = 0;
  let positioned = false;
  for (const { status, offsetMs, durationMs } of tasks) {
    if (!measured(offsetMs) || status === 'SKIPPED') continue;
    positioned = true;
    end = Math.max(end, measured(durationMs) ? offsetMs + durationMs : offsetMs);
  }
  return positioned && measured(duration) ? Math.max(duration, end) : end;
}

const axisValue = (value: number, span: number) => `${100 * value / span}%`;

function TaskInterval({ task, span }: { task: JobTaskRunResult; span: number }) {
  const { offsetMs, durationMs, queueMs, status } = task;
  if (!span || !measured(offsetMs) || status === 'SKIPPED') return null;
  // Waiting can start before this run's origin. Clip its bar, but retain the full duration in the row.
  const queue = measured(queueMs) ? Math.min(offsetMs, queueMs) : 0;
  return (
    <div className="run-time-track" aria-hidden="true">
      {queue > 0 && (
        <span className="run-time-queue"
          style={{ left: axisValue(offsetMs - queue, span), width: axisValue(queue, span) }} />
      )}
      {measured(durationMs) && durationMs > 0 ? (
        <span className="run-time-execution" data-state={status}
          style={{ left: axisValue(offsetMs, span), width: axisValue(durationMs, span) }} />
      ) : (
        <span className="run-time-start" style={{ left: axisValue(offsetMs, span) }} />
      )}
    </div>
  );
}

function TaskRows({ run, tasks }: { run: JobRunItem; tasks: JobTaskRunResult[] }) {
  const span = axisEnd(tasks, run.durationMs);
  const queued = tasks.some((task) => measured(task.queueMs) && task.queueMs > 0);
  if (!tasks.length) {
    return <div className="db-field__hint">暂无可核对的节点记录。历史整单运行可能没有逐节点信息。</div>;
  }
  return (
    <>
      {span > 0 ? (
        <>
          <div className="run-time-key">
            <span>各行从作业开始时刻计时</span>
            {queued && <span><i className="run-time-queue" />排队</span>}
            <span><i className="run-time-execution" />执行</span>
            <span><i className="run-time-start" />仅标记开始</span>
          </div>
          <div className="run-time-axis" aria-hidden="true">
            <span>0</span>
            {span > 1 && <span>{formatDuration(span / 2)}</span>}
            <span>{formatDuration(span)}</span>
          </div>
        </>
      ) : (
        <div className="db-field__hint">没有可定位的节点执行区间，仅展示实际记录。</div>
      )}
      <ol className="run-time-list">
        {tasks.map((task, i) => {
          const { taskKey, taskName, engine, scheduler, status, attempts, offsetMs, durationMs, queueMs, rowCount } = task;
          return (
            <li key={taskKey || i}>
              <div className="run-time-title">
                <strong>{taskName || taskKey || `任务 ${i + 1}`}</strong>
                {taskKey && taskName && taskName !== taskKey && <code>{taskKey}</code>}
                {engine && <Tag>{engine === 'SPARK' ? 'Spark ETL' : engine === 'TRINO' ? 'Trino 分析' : engine}</Tag>}
                {scheduler === 'AIRFLOW' && <Tag>Apache Airflow</Tag>}
                {scheduler === 'DIRECT' && <Tag>直连执行</Tag>}
                {status && status !== 'UNKNOWN' ? <RunStatusTag status={status} /> : <Tag>状态未知</Tag>}
              </div>
              <TaskInterval task={task} span={span} />
              <div className="run-time-meta">
                {status !== 'SKIPPED' && (
                  <>
                    <span>{measured(offsetMs) ? `开始 +${formatDuration(offsetMs)}` : '开始时刻未记录'}</span>
                    {measured(queueMs) && <span>排队 {formatDuration(queueMs)}</span>}
                    <span>执行耗时 {measured(durationMs) ? formatDuration(durationMs) : '—'}</span>
                  </>
                )}
                <span>尝试 {measured(attempts) ? `${attempts} 次` : '—'}</span>
                {measured(rowCount) && status !== 'SKIPPED' && <span>返回 {formatNumber(rowCount)} 行</span>}
              </div>
            </li>
          );
        })}
      </ol>
    </>
  );
}

export function JobRunTimeline({ run, snapshot, onRefresh }: {
  run: JobRunItem;
  snapshot?: TimelineSnapshot;
  onRefresh: () => void;
}) {
  const remote = airflow3(run);
  const label = run.triggerType === 'REPAIR' ? '局部重跑' : '整单';
  const valid = snapshot?.runId === run.id && snapshot.tenantId === run.tenantId ? snapshot : undefined;
  const note = dispatchNotes.get(remote?.airflowState ?? '');
  const loading = !!remote && !note && run.status !== 'QUEUED' && !valid;
  return (
    <section className="db-drawersection run-time" aria-label="节点时间线">
      <div className="run-time-title">
        <strong>节点时间线</strong>
        {remote && <Tag tone="accent">Airflow 3 · {label}{run.status === 'QUEUED' ? '待投递' :
          dagStates.get(remote.airflowState ?? '') ?? '状态待核实'}</Tag>}
        {(remote || run.status === 'RUNNING') && (
          <Button size="small" variant="ghost" icon="refresh" disabled={loading} onClick={onRefresh}>刷新详情</Button>
        )}
      </div>
      {!remote ? <TaskRows run={run} tasks={run.taskResults} /> :
        run.status === 'QUEUED' ? <div className="db-field__hint">{label}正在排队，投递到 Airflow 后可刷新节点记录。</div> :
        note ? <Alert tone="warning">{note}</Alert> :
        !valid ? <Spinner label="正在获取 Airflow 节点记录…" /> :
        valid.status === 'ready' ? <TaskRows run={run} tasks={valid.tasks} /> :
          <Alert tone="warning">暂时无法核对节点时间线，请刷新详情。{label}状态以运行记录为准。</Alert>}
    </section>
  );
}
