import { useEffect, useRef, useState } from 'react';
import { WorkspaceHttpError } from '../../api/httpBackend';
import { engineeringApi, type BackfillBatch, type BackfillRange } from '../../api/lakehouse/engineering';
import { Alert, Button, Checkbox, Field, Input, Modal, Switch, Tabs } from '../../components';
import { safeErrMsg } from '../../pages/lakehouse/shared';
import { BackfillDetails, BackfillHistory } from './BackfillDetails';
import {
  dateCount, matchesReceipt, prepareBackfill, rangeError, type BackfillPlan, type BackfillTarget,
} from './BackfillPolicy';
import { jobAccessLost } from './jobAccess';
import { previewBusinessDate } from './jobBusinessDate';
import './BackfillJob.css';

interface Props {
  job: BackfillTarget;
  onDenied: () => void;
}

export function BackfillJob({ job, onDenied }: Props) {
  const [open, setOpen] = useState(false);
  const [uncertain, setUncertain] = useState<BackfillPlan>();
  const offset = job.runBusinessDateOffsetDays;
  if (!job.runTimezone || offset === undefined || !Number.isInteger(offset) || offset < -31 || offset > 0) return null;
  return (
    <>
      <Button size="small" variant="ghost" onClick={() => setOpen(true)}>
        {job.canRun ? '区间补数' : '补数记录'}
      </Button>
      {open && (
        <BackfillDialog job={job} onDenied={onDenied} uncertain={uncertain}
          onClose={(pending) => { setUncertain(pending); setOpen(false); }} />
      )}
    </>
  );
}

export function BackfillDialog({ job, onDenied, uncertain, onClose }: Props & {
  uncertain?: BackfillPlan;
  onClose: (pending?: BackfillPlan) => void;
}) {
  const [tab, setTab] = useState(job.canRun ? 'new' : 'history');
  const [range, setRange] = useState<BackfillRange>(() => {
    const day = previewBusinessDate(job.runTimezone!, job.runBusinessDateOffsetDays!);
    const { from, to, failedOnly } = uncertain?.preview ?? { from: day, to: day, failedOnly: false };
    return { from, to, failedOnly };
  });
  const [plan, setPlan] = useState(uncertain);
  const [receipt, setReceipt] = useState<BackfillBatch>();
  const [confirmed, setConfirmed] = useState(!!uncertain);
  const [unresolved, setUnresolved] = useState(!!uncertain);
  const [busy, setBusy] = useState<'preview' | 'submit'>();
  const [error, setError] = useState('');
  const locked = useRef(false);
  const mounted = useRef(true);
  useEffect(() => {
    mounted.current = true;
    return () => { mounted.current = false; };
  }, []);

  const rangeIssue = rangeError(range);
  const ready = plan?.preview.days.filter((day) => day.status === 'READY').length ?? 0;
  const change = (next: BackfillRange) => {
    setRange(next);
    setPlan(undefined);
    setReceipt(undefined);
    setConfirmed(false);
    setError('');
  };
  const preview = async (next: BackfillRange) => {
    if (!job.canRun || locked.current || unresolved || rangeError(next)) return;
    locked.current = true;
    setBusy('preview');
    setTab('new');
    change(next);
    try {
      const batch = await engineeringApi.previewBackfill(job.id, next);
      if (mounted.current) setPlan(prepareBackfill(job, next, batch));
    } catch (err) {
      if (!mounted.current) return;
      if (jobAccessLost(err)) onDenied();
      else setError(safeErrMsg(err));
    } finally {
      locked.current = false;
      if (mounted.current) setBusy(undefined);
    }
  };
  const submit = async () => {
    if (!job.canRun || locked.current || !plan || !ready || !confirmed) return;
    locked.current = true;
    setBusy('submit');
    setError('');
    try {
      const batch = await engineeringApi.submitBackfill(job.id, plan.submission);
      if (!mounted.current) return;
      if (!matchesReceipt(job, plan, batch)) throw new Error('无法核对补数回执');
      setReceipt(batch);
      setPlan(undefined);
      setConfirmed(false);
      setUnresolved(false);
    } catch (err) {
      if (!mounted.current) return;
      if (jobAccessLost(err)) onDenied();
      else if (err instanceof WorkspaceHttpError && err.status >= 400 && err.status < 500 && err.status !== 408) {
        setPlan(undefined);
        setConfirmed(false);
        setUnresolved(false);
        setError(err.status === 409 ? '版本或执行状态已变化，请刷新作业列表并重新预览。' : safeErrMsg(err));
      } else {
        // The POST may have committed. Never create another key for an ambiguous submission.
        setUnresolved(true);
      }
    } finally {
      locked.current = false;
      if (mounted.current) setBusy(undefined);
    }
  };
  const dismiss = () => {
    if (!locked.current) onClose(unresolved ? plan : undefined);
  };
  const retry = job.canRun && !unresolved ? (next: BackfillRange) => void preview(next) : undefined;

  return (
    <Modal open width={740} onClose={dismiss} hideClose={!!busy} title={`区间补数 · ${job.name}`}
      footer={
        <>
          <Button disabled={!!busy} onClick={dismiss}>关闭</Button>
          {job.canRun && tab === 'new' && !!ready && (
            <Button variant="primary" disabled={!confirmed || !!busy} loading={busy === 'submit'} onClick={() => void submit()}>
              {unresolved ? '用原请求键重试' : `确认补数 ${ready} 天`}
            </Button>
          )}
        </>
      }>
      <div className="db-form-stack">
        {job.canRun && (
          <Tabs ariaLabel="补数操作" value={tab} tabs={[
            { id: 'new', label: '新建补数', disabled: !!busy },
            { id: 'history', label: '近期批次', disabled: !!busy },
          ]} onChange={setTab} />
        )}
        {tab === 'history' || !job.canRun ? (
          <BackfillHistory job={job} onDenied={onDenied} retry={retry} />
        ) : (
          <>
            <div className="db-field__hint">
              使用 Git 已发布版本 · {job.runTimezone}。直接按指定业务日期执行，不再叠加偏移。含首尾日期，最多 31 天。
            </div>
            <div className="backfill-inputs">
              <Field label="开始日期">
                <Input aria-label="补数开始日期" type="date" min="1900-01-01" max="9999-12-31" value={range.from}
                  disabled={!!busy || unresolved} onChange={(e) => change({ ...range, from: e.target.value })} />
              </Field>
              <Field label="结束日期">
                <Input aria-label="补数结束日期" type="date" min="1900-01-01" max="9999-12-31" value={range.to}
                  disabled={!!busy || unresolved} onChange={(e) => change({ ...range, to: e.target.value })} />
              </Field>
              <Switch label="仅重试失败日期" checked={range.failedOnly} disabled={!!busy || unresolved}
                onChange={(failedOnly) => change({ ...range, failedOnly })} />
              <Button disabled={!!busy || unresolved || !!rangeIssue} loading={busy === 'preview'} onClick={() => void preview(range)}>
                {rangeIssue ? '预览' : `预览 ${dateCount(range)} 天`}
              </Button>
            </div>
            {rangeIssue && <div className="db-field__error" role="alert">{rangeIssue}</div>}
            {range.failedOnly && (
              <span className="db-field__hint">
                逐日检查生效版本最近一次运行。仅纳入明确失败的日期，取消、处理中、无记录或状态不明的日期均跳过。
              </span>
            )}
            {error && <Alert tone="error">{error}</Alert>}
            {receipt && (
              <Alert tone={receipt.batchId ? 'success' : 'info'}>
                {receipt.batchId ? '已受理补数请求。请在「近期批次」刷新执行进度。' : '所有日期均已跳过，未创建补数批次。'}
              </Alert>
            )}
            {(receipt || plan) && <BackfillDetails job={job} batch={receipt ?? plan!.preview} retry={retry} />}
            {plan && !ready && <Alert tone="info">当前范围没有可提交的日期。</Alert>}
            {plan && !!ready && (
              <Alert tone="warning" title="补数可能重复写入或覆盖已有数据">
                <Checkbox checked={confirmed} onChange={setConfirmed} disabled={!!busy || unresolved}
                  label={`已核对发布版本和 ${ready} 个待提交日期，确认可以重新执行写入`} />
              </Alert>
            )}
            {unresolved && (
              <Alert tone="warning">
                尚未确认提交结果。请先查看「近期批次」，重试会沿用同一请求键，避免重复创建批次。
                <code>{plan?.submission.requestKey}</code>
              </Alert>
            )}
          </>
        )}
      </div>
    </Modal>
  );
}
