import { useLayoutEffect, useRef, useState } from 'react';
import { WorkspaceHttpError } from '../../api/httpBackend';
import { engineeringApi, type JobRunItem, type RepairImpact } from '../../api/lakehouse/engineering';
import { Button, Tag } from '../../components';
import { useAppStore } from '../../store/appStore';
import { jobAccessLost } from './jobAccess';
import type { TimelineSnapshot } from './JobRunTimeline';
import './jobRepairPreview.css';

interface Props {
  run: JobRunItem;
  snapshot?: TimelineSnapshot;
  onAccessLost: () => void;
}

const taskKey = /^[a-zA-Z][a-zA-Z0-9_]{0,63}$/;
const terminal = new Set(['SUCCEEDED', 'FAILED', 'SKIPPED']);
const refreshPrompt = '无法核对运行版本或节点状态，请刷新运行详情后重新选择。';

function matchesImpact(impact: RepairImpact, selected: string[], nodes: Map<string, string>) {
  if (!impact) return false;
  const { selectedKeys, effectiveKeys, blockers, outsideKeys } = impact;
  for (const keys of [selectedKeys, effectiveKeys, blockers, outsideKeys]) {
    if (!Array.isArray(keys) || keys.some((key) => !nodes.has(key)) || new Set(keys).size !== keys.length) return false;
  }
  const effective = new Set(effectiveKeys);
  const outside = new Set(outsideKeys);
  // The preview must partition this exact timeline. Never merge in a newer graph or infer missing nodes.
  return selected.length === selectedKeys.length && selected.every((key) => selectedKeys.includes(key) && effective.has(key))
    && effective.size + outside.size === nodes.size && !outsideKeys.some((key) => effective.has(key))
    && effectiveKeys.every((key) => nodes.get(key) !== 'SUCCEEDED')
    && blockers.every((key) => outside.has(key) && nodes.get(key) !== 'SUCCEEDED');
}

type Outcome = { impact: RepairImpact } | { error: string };

export async function readRepairImpact(runId: string, nodes: Map<string, string>, selected: string[],
  current: () => boolean, onAccessLost: () => void): Promise<Outcome | undefined> {
  if (!current() || !selected.length || new Set(selected).size !== selected.length
      || selected.some((key) => nodes.get(key) !== 'FAILED')) return;
  try {
    const impact = await engineeringApi.previewRunRepair(runId, selected);
    if (!current()) return;
    return matchesImpact(impact, selected, nodes) ? { impact } : { error: refreshPrompt };
  } catch (error) {
    if (!current()) return;
    if (jobAccessLost(error)) {
      onAccessLost();
      return;
    }
    return { error: error instanceof WorkspaceHttpError && [400, 409].includes(error.status)
      ? refreshPrompt : '暂时无法核对影响范围，请稍后重试。' };
  }
}

export function JobRepairPreview({ run, snapshot, onAccessLost }: Props) {
  const account = useAppStore((s) => s.userAccount);
  const tenant = useAppStore((s) => s.tenantId);
  const [dag] = run.taskResults;
  if (!account || !tenant || tenant !== run.tenantId || !run.id || !run.jobId || !run.canRun || run.status !== 'FAILED'
      || run.taskResults.length !== 1 || dag.scheduler !== 'AIRFLOW3' || dag.airflowState !== 'failed' || dag.status !== 'FAILED'
      || snapshot?.status !== 'ready' || snapshot.runId !== run.id || snapshot.tenantId !== tenant) return null;
  const nodes = new Map<string, string>();
  const failed: string[] = [];
  for (const { taskKey: key, status } of snapshot.tasks) {
    if (typeof key !== 'string' || !taskKey.test(key) || nodes.has(key) || !terminal.has(status)) return null;
    nodes.set(key, status);
    if (status === 'FAILED') failed.push(key);
  }
  if (!failed.length) return null;
  const scope = JSON.stringify([account, tenant, run.jobId, run.id, [...nodes]]);
  return <Preview key={scope} run={run} account={account} nodes={nodes} failed={failed} onAccessLost={onAccessLost} />;
}

function Preview({ run, account, nodes, failed, onAccessLost }: Omit<Props, 'snapshot'> & {
  account: string;
  nodes: Map<string, string>;
  failed: string[];
}) {
  const [selected, setSelected] = useState<string[]>([]);
  const [result, setResult] = useState<Outcome>();
  const [busy, setBusy] = useState(false);
  const pending = useRef<symbol | null>(null);
  useLayoutEffect(() => () => { pending.current = null; }, []);

  function toggle(key: string, checked: boolean) {
    pending.current = null;
    setBusy(false);
    setResult(undefined);
    setSelected((prev) => failed.filter((item) => item === key ? checked : prev.includes(item)));
  }

  async function check() {
    if (!selected.length || pending.current) return;
    const ticket = Symbol();
    const current = () => {
      const session = useAppStore.getState();
      return pending.current === ticket && account === session.userAccount && run.tenantId === session.tenantId;
    };
    pending.current = ticket;
    setResult(undefined);
    setBusy(true);
    const response = await readRepairImpact(run.id, nodes, selected, current, onAccessLost);
    if (!current()) return;
    pending.current = null;
    setBusy(false);
    setResult(response);
  }

  return (
    <section className="db-drawersection job-repair" aria-label="失败节点影响预览">
      <div className="job-repair__header">
        <strong>失败节点影响预览</strong>
        <Tag>只读</Tag>
        <Button size="small" onClick={check} disabled={!selected.length || busy} loading={busy}>查看影响范围</Button>
      </div>
      <div className="db-field__hint">勾选失败节点，查看受影响的下游。不提交任务，未验证历史产物。“重新运行该作业”仍会执行整单。</div>
      <div className="job-repair__choices" role="group" aria-label="选择失败节点">
        {failed.map((key) => (
          <label key={key}>
            <input type="checkbox" aria-label={`失败节点 ${key}`} checked={selected.includes(key)}
              onChange={(event) => toggle(key, event.target.checked)} />
            <code>{key}</code>
          </label>
        ))}
      </div>
      {result && ('error' in result
        ? <div role="alert" className="db-field__error">{result.error}</div>
        : <RepairSummary impact={result.impact} />)}
    </section>
  );
}

export function RepairSummary({ impact }: { impact: RepairImpact }) {
  return (
    <dl className="job-repair__impact" aria-live="polite">
      <dt>预计重跑范围 · {impact.effectiveKeys.length}</dt>
      <dd><code>{impact.effectiveKeys.join('、')}</code></dd>
      <dt>未成功的前置节点</dt>
      <dd>{impact.blockers.length
        ? <strong>阻塞 · <code>{impact.blockers.join('、')}</code></strong> : '无'}</dd>
      <dt>范围外节点 · {impact.outsideKeys.length}</dt>
      <dd><code>{impact.outsideKeys.join('、') || '无'}</code></dd>
    </dl>
  );
}
