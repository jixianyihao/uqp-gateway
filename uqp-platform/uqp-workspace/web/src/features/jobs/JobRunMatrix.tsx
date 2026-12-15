import type { JobRunItem, JobTaskRunResult } from '../../api/lakehouse/engineering';
import { formatDate, formatDateTime, formatDuration, formatTime } from '../../lib/format';
import './jobRunMatrix.css';

type Props = {
  selected: JobRunItem;
  runs: JobRunItem[];
  onSelect: (run: JobRunItem) => void;
};

const states = new Map([
  ['SUCCEEDED', '成功'], ['FAILED', '失败'], ['RUNNING', '运行中'],
  ['QUEUED', '排队中'], ['SKIPPED', '跳过'], ['CANCELLED', '已取消'],
]);

function indexedTasks(run: JobRunItem) {
  const tasks = new Map<string, JobTaskRunResult>();
  const seen = new Set<string>();
  for (const task of run.taskResults ?? []) {
    const key = task.taskKey;
    if (typeof key !== 'string' || !/^[a-zA-Z][a-zA-Z0-9_]{0,63}$/.test(key)) continue;
    // A repeated key is ambiguous. Do not pick one of the reported outcomes.
    if (seen.has(key)) tasks.delete(key);
    else tasks.set(key, task);
    seen.add(key);
  }
  return tasks;
}

function OutcomeCell({ task }: { task?: JobTaskRunResult }) {
  if (!task) return <td aria-label="无节点记录">—</td>;
  const state = states.get(task.status) ?? '未知';
  const detail = [state];
  if (task.durationMs != null && Number.isFinite(task.durationMs) && task.durationMs >= 0) {
    detail.push(formatDuration(task.durationMs));
  }
  if (task.attempts != null && Number.isSafeInteger(task.attempts) && task.attempts >= 0) {
    detail.push(`尝试 ${task.attempts} 次`);
  }
  const label = detail.join(' · ');
  return (
    <td title={label} aria-label={label}>
      <span data-state={states.has(task.status) ? task.status : undefined}>{state}</span>
    </td>
  );
}

export function JobRunMatrix({ selected, runs, onSelect }: Props) {
  if (!selected.tenantId || !selected.jobId || !selected.id) return null;
  const current = indexedTasks(selected);
  if (!current.size) return null;

  // Keep the freshly opened detail even if its cached list row is stale or outside the recent window.
  const columns = [{ run: selected, tasks: current }];
  const seen = new Set([selected.id]);
  const candidates = runs.filter((r) => r.jobId === selected.jobId && r.tenantId === selected.tenantId &&
    r.id && r.id !== selected.id && Number.isFinite(Date.parse(r.startedAt)));
  candidates.sort((a, b) => Date.parse(b.startedAt) - Date.parse(a.startedAt) || b.id.localeCompare(a.id));
  for (const run of candidates) {
    if (seen.has(run.id)) continue;
    const tasks = indexedTasks(run);
    if (![...tasks.keys()].some((key) => current.has(key))) continue;
    seen.add(run.id);
    columns.push({ run, tasks });
    if (columns.length === 10) break;
  }
  if (columns.length < 2) return null;

  return (
    <section className="job-run-matrix" aria-label="跨运行节点对比">
      <div className="db-drawersection__title">节点对比 · {columns.length} 次运行</div>
      <p>仅比较已加载的同作业记录，按当前节点标识对齐。选择时间查看该次运行。横杠表示没有对应记录。</p>
      <div className="job-run-matrix__scroll" role="region" aria-label="节点状态对比表，可横向滚动" tabIndex={0}>
        <table aria-label="最近运行的节点状态">
          <thead>
            <tr>
              <th scope="col">节点标识<small>上海时间</small></th>
              {columns.map(({ run }) => {
                const active = run === selected;
                const label = `${active ? '当前' : '查看'}运行 ${run.id} · ${formatDateTime(run.startedAt)}`;
                return (
                  <th key={run.id} scope="col" aria-current={active ? 'true' : undefined}>
                    <button type="button" aria-label={label} title={label} disabled={active} onClick={() => onSelect(run)}>
                      {active ? '当前' : formatDate(run.startedAt).slice(5)}
                      <small>{formatTime(run.startedAt)}</small>
                    </button>
                  </th>
                );
              })}
            </tr>
          </thead>
          <tbody>
            {[...current.entries()].map(([key, task]) => (
              <tr key={key}>
                <th scope="row">
                  {task.taskName && task.taskName !== key && <strong>{task.taskName}</strong>}
                  <code>{key}</code>
                </th>
                {columns.map(({ run, tasks }) => <OutcomeCell key={run.id} task={tasks.get(key)} />)}
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </section>
  );
}
