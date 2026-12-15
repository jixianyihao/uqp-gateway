import { useLayoutEffect, useRef, useState } from 'react';
import type { JobRunItem, JobTaskRunResult } from '../../api/lakehouse/engineering';
import { Button, Select } from '../../components';
import { formatDateTime } from '../../lib/format';
import { useAppStore } from '../../store/appStore';
import { JobRunMatrix } from './JobRunMatrix';
import { readJobTimeline, type TimelineSnapshot } from './JobRunTimeline';

type Props = {
  selected: JobRunItem;
  runs: JobRunItem[];
  snapshot?: TimelineSnapshot;
  onSelect: (run: JobRunItem) => void;
  onAccessLost: () => void;
};

const airflow3 = (run: JobRunItem) => run.taskResults.some((task) => task.scheduler === 'AIRFLOW3');

export function JobRunComparison({ selected, runs, snapshot, onSelect, onAccessLost }: Props) {
  if (!airflow3(selected)) {
    return <JobRunMatrix selected={selected} runs={runs.filter((run) => !airflow3(run))} onSelect={onSelect} />;
  }
  if (!selected.id || !selected.jobId || !selected.tenantId || selected.status === 'QUEUED'
      || snapshot?.status !== 'ready' || snapshot.runId !== selected.id
      || snapshot.tenantId !== selected.tenantId || !snapshot.tasks.length) return null;

  const seen = new Set([selected.id]);
  const candidates = runs.filter((run) => run.id && run.jobId === selected.jobId && run.tenantId === selected.tenantId
    && run.status !== 'QUEUED' && airflow3(run) && Number.isFinite(Date.parse(run.startedAt)))
    .sort((a, b) => Date.parse(b.startedAt) - Date.parse(a.startedAt) || b.id.localeCompare(a.id))
    .filter((run) => {
      if (seen.has(run.id)) return false;
      seen.add(run.id);
      return true;
    }).slice(0, 9);
  if (!candidates.length) return null;

  return <AirflowComparison selected={{ ...selected, taskResults: snapshot.tasks }} runs={candidates}
    onSelect={onSelect} onAccessLost={onAccessLost} />;
}

function AirflowComparison({ selected, runs, onSelect, onAccessLost }: Omit<Props, 'snapshot'>) {
  const account = useAppStore((s) => s.userAccount);
  const [history, setHistory] = useState(new Map<string, JobTaskRunResult[]>());
  const [choice, setChoice] = useState('');
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');
  const pending = useRef<string | undefined>(undefined);
  useLayoutEffect(() => () => { pending.current = undefined; }, []);

  const available = runs.filter((run) => !history.has(run.id));
  const target = available.find((run) => run.id === choice) ?? available[0];
  const compared = runs.flatMap((run) => {
    const tasks = history.get(run.id);
    return tasks ? [{ ...run, taskResults: tasks }] : [];
  });

  async function add() {
    if (!target || pending.current || history.has(target.id)) return;
    const current = () => {
      const identity = useAppStore.getState();
      return pending.current === target.id && identity.tenantId === selected.tenantId && identity.userAccount === account;
    };
    pending.current = target.id;
    setLoading(true);
    setError('');
    const result = await readJobTimeline(target, current);
    if (!current()) return;
    pending.current = undefined;
    setLoading(false);
    if (result?.status === 'denied') {
      setHistory(new Map());
      onAccessLost();
    } else if (result?.status !== 'ready') {
      setError('暂时无法读取这次运行的节点，请稍后重试。');
    } else if (!result.tasks.some((task) => selected.taskResults.some((node) => node.taskKey === task.taskKey))) {
      setError('这次运行没有与当前节点标识一致的记录，请选择其他运行。');
    } else {
      setHistory((prev) => new Map(prev).set(target.id, result.tasks));
      setChoice('');
    }
  }

  return (
    <section className="col gap-2" aria-label="Airflow 3 历史运行对比">
      <div className="db-drawersection__title">对比 Airflow 3 历史运行</div>
      <div className="row gap-2" style={{ flexWrap: 'wrap' }}>
        {target && <>
          <div style={{ flex: '1 1 260px', minWidth: 0 }}>
            <Select size="small" aria-label="历史运行（上海时间及运行 ID）" value={target.id} disabled={loading}
              options={available.map((run) => ({ value: run.id, label: formatDateTime(run.startedAt) + ' · ' + run.id }))}
              onChange={(id) => { setChoice(id); setError(''); }} />
          </div>
          <Button size="small" onClick={add} loading={loading} disabled={loading}>加入对比</Button>
        </>}
        {!!compared.length && <Button size="small" variant="ghost" disabled={loading}
          onClick={() => { setHistory(new Map()); setError(''); setChoice(''); }}>清空对比</Button>}
      </div>
      {target && <div className="db-field__hint">从最近 9 条同作业记录中选择，时间为上海时间。每次只读取所选运行的节点。</div>}
      {error && <div role="alert" className="db-field__hint">{error}</div>}
      <JobRunMatrix selected={selected} runs={compared} onSelect={(row) => {
        // Open the original DAG summary so the detail drawer rechecks access and reloads its own timeline.
        const original = runs.find((run) => run.id === row.id);
        if (original) onSelect(original);
      }} />
    </section>
  );
}
