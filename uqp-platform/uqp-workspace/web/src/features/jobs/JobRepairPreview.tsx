import { useLayoutEffect, useRef, useState } from 'react';
import type { JobRunItem, RepairImpact, RepairReceipt } from '../../api/lakehouse/engineering';
import { Alert, Button, Modal, Tag } from '../../components';
import { useAppStore } from '../../store/appStore';
import type { TimelineSnapshot } from './JobRunTimeline';
import { recordedBusinessDate } from './ManualJobRun';
import {
  matchesImpact, prepareRepair, readRepairImpact, repairScope, submitRepair, type RepairOutcome, type RepairPlan,
} from './jobRepair';
import './jobRepairPreview.css';

interface Props {
  run: JobRunItem;
  snapshot?: TimelineSnapshot;
  unconfirmed?: RepairPlan;
  onUnconfirmed: (plan?: RepairPlan) => void;
  onComplete: (receipt: RepairReceipt) => void;
  onAccessLost: () => void;
}

const taskKey = /^[a-zA-Z][a-zA-Z0-9_]{0,63}$/;
const terminal = new Set(['SUCCEEDED', 'FAILED', 'SKIPPED']);

export function JobRepairPreview(props: Props) {
  const { run, snapshot, unconfirmed } = props;
  const account = useAppStore((s) => s.userAccount);
  const tenant = useAppStore((s) => s.tenantId);
  const [dag] = run.taskResults;
  if (!account || !tenant || tenant !== run.tenantId || !run.id || !run.jobId || !run.canRun || run.status !== 'FAILED'
      || run.triggerType === 'REPAIR' || run.sourceRunId || recordedBusinessDate(run.taskResults) === null
      || run.taskResults.length !== 1 || dag.scheduler !== 'AIRFLOW3' || dag.airflowState !== 'failed' || dag.status !== 'FAILED'
      || snapshot?.status !== 'ready' || snapshot.runId !== run.id || snapshot.tenantId !== tenant) return null;
  const nodes = new Map<string, string>();
  const failed: string[] = [];
  for (const { taskKey: key, status } of snapshot.tasks) {
    if (typeof key !== 'string' || !taskKey.test(key) || nodes.has(key) || !terminal.has(status)) return null;
    nodes.set(key, status);
    if (status === 'FAILED') failed.push(key);
  }
  if (unconfirmed && !matchesImpact(unconfirmed.impact, unconfirmed.body.selectedKeys, nodes)) {
    return <Alert tone="warning">上次局部重跑尚未取得回执，节点状态已变化。请先核对运行记录。</Alert>;
  }
  if (!failed.length) return null;
  const scope = JSON.stringify([account, tenant, run.jobId, run.id, [...nodes]]);
  return <Preview key={scope} {...props} account={account} nodes={nodes} failed={failed} />;
}

function Preview({ run, account, nodes, failed, onAccessLost, unconfirmed, onUnconfirmed, onComplete }: Props & {
  account: string;
  nodes: Map<string, string>;
  failed: string[];
}) {
  const [selected, setSelected] = useState<string[]>(unconfirmed?.body.selectedKeys ?? []);
  const [result, setResult] = useState<RepairOutcome>();
  const [plan, setPlan] = useState<RepairPlan>();
  const [busy, setBusy] = useState(false);
  const pending = useRef<symbol | null>(null);
  useLayoutEffect(() => () => { pending.current = null; }, []);

  function toggle(key: string, checked: boolean) {
    if (plan || unconfirmed) return;
    pending.current = null;
    setBusy(false);
    setResult(undefined);
    setSelected((prev) => failed.filter((item) => item === key ? checked : prev.includes(item)));
  }

  async function check() {
    if (!selected.length || pending.current || plan || unconfirmed) return;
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

  const impact = unconfirmed?.impact ?? (result && 'impact' in result ? result.impact : undefined);
  function review() {
    if (!impact || plan || pending.current) return;
    try {
      setPlan(unconfirmed ?? prepareRepair(impact, selected, nodes));
    } catch {
      setResult({ error: '无法生成请求编号，请使用支持安全随机数的浏览器。' });
    }
  }

  return (
    <section className="db-drawersection job-repair" aria-label="失败节点影响预览">
      <div className="job-repair__header">
        <strong>失败节点影响预览</strong>
        <Button size="small" onClick={check} disabled={!selected.length || busy || !!plan || !!unconfirmed}
          loading={busy}>查看影响范围</Button>
      </div>
      <div className="db-field__hint">勾选失败节点，预览其下游和需复用的上游。预览不会提交任务。整单重跑会执行全部节点。</div>
      <div className="job-repair__choices" role="group" aria-label="选择失败节点">
        {failed.map((key) => (
          <label key={key}>
            <input type="checkbox" aria-label={`失败节点 ${key}`} checked={selected.includes(key)} disabled={!!plan || !!unconfirmed}
              onChange={(event) => toggle(key, event.target.checked)} />
            <code>{key}</code>
          </label>
        ))}
      </div>
      {result && 'error' in result && <div role="alert" className="db-field__error">{result.error}</div>}
      {impact && <>
        <RepairSummary impact={impact} />
        {impact.canSubmit ? (
          <div className="job-repair__header">
            <div className="db-field__hint">{unconfirmed ? '尚未确认提交结果，请核对原请求。' : '单独创建运行，保留原运行记录。'}</div>
            <Button size="small" variant="primary" disabled={!!plan} onClick={review}>
              {unconfirmed ? '核对局部重跑' : '局部重跑'}
            </Button>
          </div>
        ) : <Alert tone="warning">{impact.reason}</Alert>}
      </>}
      {plan && <RepairConfirmation run={run} plan={plan} retry={!!unconfirmed} account={account} onClose={() => setPlan(undefined)}
        onAccessLost={onAccessLost} onComplete={onComplete} onUnconfirmed={onUnconfirmed} onReject={() => {
          setPlan(undefined);
          setResult({ error: '运行状态、版本或重跑范围无法核对。请检查运行记录并重新预览。' });
        }} />}
    </section>
  );
}

export function RepairConfirmation({ run, plan, retry, account, onClose, onAccessLost, onComplete, onUnconfirmed, onReject }:
  Pick<Props, 'run' | 'onAccessLost' | 'onComplete' | 'onUnconfirmed'> & {
    plan: RepairPlan;
    retry: boolean;
    account: string;
    onClose: () => void;
    onReject: () => void;
  }) {
  const [sending, setSending] = useState(false);
  const locked = useRef(false);
  const mounted = useRef(true);
  useLayoutEffect(() => {
    mounted.current = true;
    return () => { mounted.current = false; };
  }, []);
  const current = () => {
    const session = useAppStore.getState();
    return mounted.current && session.userAccount === account && session.tenantId === run.tenantId;
  };
  const close = () => { if (!locked.current) onClose(); };
  async function confirm() {
    if (locked.current || !current() || !plan.impact.canSubmit || !run.canRun || run.triggerType === 'REPAIR') return;
    locked.current = true;
    setSending(true);
    const reply = await submitRepair(run.id, plan.body, current);
    if (!reply || !current()) return;
    if (reply === 'unknown') {
      onUnconfirmed(plan);
      locked.current = false;
      setSending(false);
      return;
    }
    onUnconfirmed(undefined);
    if (reply === 'denied') onAccessLost();
    else if (reply === 'rejected') onReject();
    else onComplete(reply.receipt);
  }
  const date = recordedBusinessDate(run.taskResults);
  return (
    <Modal open title="确认局部重跑" width={660} hideClose={sending} onClose={close}
      footer={<>
        <Button disabled={sending} onClick={close}>{retry ? '稍后核对' : '取消'}</Button>
        <Button variant="primary" loading={sending} disabled={sending} onClick={confirm}>
          {retry ? '用原请求重试' : '确认局部重跑'}
        </Button>
      </>}>
      <div className="job-repair">
        <strong>{run.jobName}</strong>
        <div>原运行 <code>{run.id}</code>{date && <> · 业务日期 {date}</>}</div>
        <RepairSummary impact={plan.impact} />
        <Alert tone="warning">将创建独立运行，保留原运行。执行范围内的节点可能再次写入数据，请核对目标表和业务日期。</Alert>
        {retry && <Alert tone="warning">尚未收到有效回执，可能已创建运行。请用原请求重试，避免重复提交。</Alert>}
        <div className="db-field__hint">请求编号 <code>{plan.body.requestKey}</code></div>
      </div>
    </Modal>
  );
}

export function RepairSummary({ impact }: { impact: RepairImpact }) {
  const { selectedKeys, effectiveKeys, inheritedKeys, blockers, outsideKeys, canSubmit } = impact;
  const excluded = outsideKeys.filter((key) => !inheritedKeys.includes(key) && !blockers.includes(key));
  return (
    <dl className="job-repair__impact">
      <dt>已选失败节点</dt><dd><code>{selectedKeys.join('、')}</code></dd>
      <dt>{canSubmit ? '将执行' : '预计重跑范围'} · {effectiveKeys.length}</dt><dd><code>{effectiveKeys.join('、')}</code></dd>
      <dt>{canSubmit ? '复用上游' : '需复用的上游'}</dt><dd><code>{inheritedKeys.join('、') || '无'}</code></dd>
      <dt>排除独立分支</dt><dd><code>{excluded.join('、') || '无'}</code></dd>
      <dt>阻塞的前置节点</dt>
      <dd>{blockers.length ? <strong><code>{blockers.join('、')}</code></strong> : '无'}</dd>
    </dl>
  );
}

export function RepairSource({ run, onOpen }: { run: JobRunItem; onOpen: (id: string) => void }) {
  if (run.triggerType !== 'REPAIR') return null;
  const scope = repairScope(run);
  if (!scope) return <Alert tone="warning">无法核对局部重跑范围，请刷新运行详情。</Alert>;
  return (
    <section className="job-repair" aria-label="局部重跑范围">
      <div className="job-repair__header">
        <Tag tone="accent">局部重跑</Tag>
        <span>原运行 <code>{scope.sourceRunId}</code></span>
        <Button size="small" onClick={() => onOpen(scope.sourceRunId)}>查看原运行</Button>
      </div>
      <dl className="job-repair__impact">
        <dt>原失败节点</dt><dd><code>{scope.selectedKeys.join('、')}</code></dd>
        <dt>本次执行范围</dt><dd><code>{scope.effectiveKeys.join('、')}</code></dd>
        <dt>复用上游</dt><dd><code>{scope.inheritedKeys.join('、') || '无'}</code></dd>
        <dt>排除独立分支</dt><dd><code>{scope.excludedKeys.join('、') || '无'}</code></dd>
      </dl>
      <div className="db-field__hint">时间线仅展示执行范围内的节点。若需再次修复，请返回原运行重新预览。</div>
    </section>
  );
}
