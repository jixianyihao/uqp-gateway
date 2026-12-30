import React, { useCallback, useEffect, useState } from 'react';
import {
  engineeringApi,
  type JobItem,
  type NativeBackfillBatch,
  type NativeBackfillRequest,
} from '../../api/lakehouse/engineering';
import {
  Alert,
  Button,
  Checkbox,
  Field,
  Input,
  Modal,
  Select,
  Spinner,
  Switch,
  Tabs,
  Tag,
  toast,
} from '../../components';
import { formatDateTime } from '../../lib/format';
import { safeErrMsg } from '../../pages/lakehouse/shared';
import { dateCount, rangeError } from './BackfillPolicy';
import './BackfillJob.css';

function todayIso(timeZone?: string): string {
  const tz = timeZone?.trim() || 'Asia/Shanghai';
  try {
    return new Intl.DateTimeFormat('en-CA', {
      timeZone: tz,
      year: 'numeric',
      month: '2-digit',
      day: '2-digit',
    }).format(new Date());
  } catch {
    const now = new Date();
    const y = now.getFullYear();
    const m = String(now.getMonth() + 1).padStart(2, '0');
    const d = String(now.getDate()).padStart(2, '0');
    return `${y}-${m}-${d}`;
  }
}

interface Props {
  job: Pick<JobItem, 'id' | 'name' | 'canRun' | 'timezone' | 'maxConcurrentRuns' | 'jobSource' | 'externalDagId' | 'approvedApprovalId'>;
  size?: 'small' | 'medium';
  onChanged?: () => void;
}

const REPROCESS_OPTIONS = [
  { value: 'none', label: '仅补缺失日期 (none)' },
  { value: 'failed', label: '仅重跑失败日期 (failed)' },
  { value: 'completed', label: '全量强制重跑 (completed)' },
];

function backfillStatusTone(status?: string): 'success' | 'warning' | 'danger' | 'accent' | 'neutral' {
  if (status === 'COMPLETED' || status === 'SUCCEEDED') return 'success';
  if (status === 'PAUSED') return 'warning';
  if (status === 'FAILED' || status === 'CANCELLED') return 'danger';
  if (status === 'RUNNING') return 'accent';
  return 'neutral';
}

export const NativeBackfillButton: React.FC<Props> = ({ job, size = 'small', onChanged }) => {
  const [open, setOpen] = useState(false);
  const eligible = job.jobSource === 'AIRFLOW_EXTERNAL' || Boolean(job.approvedApprovalId);
  if (!eligible) return null;

  return (
    <>
      <Button size={size} variant="ghost" onClick={() => setOpen(true)}>
        {job.canRun ? '原生补数' : '补数记录'}
      </Button>
      {open ? (
        <NativeBackfillDialog job={job} onClose={() => setOpen(false)} onChanged={onChanged} />
      ) : null}
    </>
  );
};

export const NativeBackfillDialog: React.FC<Props & { onClose: () => void }> = ({ job, onClose, onChanged }) => {
  const [tab, setTab] = useState<'new' | 'history'>(job.canRun ? 'new' : 'history');
  const [from, setFrom] = useState(() => todayIso(job.timezone));
  const [to, setTo] = useState(() => todayIso(job.timezone));
  const [reprocessBehavior, setReprocessBehavior] = useState<'none' | 'failed' | 'completed'>('none');
  const [maxActiveRuns, setMaxActiveRuns] = useState('1');
  const [runBackwards, setRunBackwards] = useState(false);
  const [preview, setPreview] = useState<NativeBackfillBatch | null>(null);
  const [confirmed, setConfirmed] = useState(false);
  const [busy, setBusy] = useState<'preview' | 'submit' | 'control' | null>(null);
  const [error, setError] = useState('');

  const [history, setHistory] = useState<NativeBackfillBatch[] | null>(null);
  const [historyLoading, setHistoryLoading] = useState(false);

  const loadHistory = useCallback(async () => {
    setHistoryLoading(true);
    setError('');
    try {
      const list = await engineeringApi.listAllBackfills(job.id);
      setHistory(list.filter((b) => b.mode === 'AIRFLOW3_NATIVE' || b.airflowBackfillId != null));
    } catch (err) {
      setError(safeErrMsg(err));
      setHistory([]);
    } finally {
      setHistoryLoading(false);
    }
  }, [job.id]);

  useEffect(() => {
    if (tab === 'history') {
      void loadHistory();
    }
  }, [tab, loadHistory]);

  const maxAllowedConc = Math.max(1, Math.min(5, job.maxConcurrentRuns ?? 5));
  const rangeErr = rangeError({ from, to, failedOnly: reprocessBehavior === 'failed' });
  const daysTotal = dateCount({ from, to, failedOnly: false });

  const buildReq = (): NativeBackfillRequest => ({
    from,
    to,
    reprocessBehavior,
    maxActiveRuns: Math.max(1, Math.min(maxAllowedConc, Number(maxActiveRuns) || 1)),
    runBackwards,
  });

  const handlePreview = async () => {
    if (rangeErr || busy) return;
    setBusy('preview');
    setError('');
    setConfirmed(false);
    try {
      const res = await engineeringApi.previewNativeBackfill(job.id, buildReq());
      setPreview(res);
    } catch (err) {
      setError(safeErrMsg(err));
      setPreview(null);
    } finally {
      setBusy(null);
    }
  };

  const handleSubmit = async () => {
    if (!preview || !confirmed || busy) return;
    setBusy('submit');
    setError('');
    try {
      const created = await engineeringApi.submitNativeBackfill(job.id, buildReq());
      toast.success('已创建 Airflow 3 原生补数任务', `补数 #${created.airflowBackfillId ?? created.batchId}`);
      setPreview(null);
      setConfirmed(false);
      setTab('history');
      void loadHistory();
      onChanged?.();
    } catch (err) {
      setError(safeErrMsg(err));
    } finally {
      setBusy(null);
    }
  };

  const handleControl = async (batch: NativeBackfillBatch, action: 'pause' | 'unpause' | 'cancel') => {
    const targetId = batch.batchId ?? batch.airflowBackfillId;
    if (!targetId || busy) return;
    setBusy('control');
    setError('');
    try {
      await engineeringApi.controlBackfill(job.id, targetId, action);
      toast.success(
        action === 'pause' ? '已暂停补数任务' : action === 'unpause' ? '已恢复补数任务' : '已取消补数任务',
        `#${batch.airflowBackfillId ?? batch.batchId}`,
      );
      await loadHistory();
      onChanged?.();
    } catch (err) {
      setError(safeErrMsg(err));
    } finally {
      setBusy(null);
    }
  };

  return (
    <Modal
      open
      width={740}
      title={`Airflow 3 原生区间补数 · ${job.name}`}
      onClose={busy ? () => {} : onClose}
      hideClose={!!busy}
      footer={
        <>
          <Button disabled={!!busy} onClick={onClose}>关闭</Button>
          {job.canRun && tab === 'new' && preview ? (
            <Button
              variant="primary"
              disabled={!confirmed || !!busy}
              loading={busy === 'submit'}
              onClick={() => void handleSubmit()}
            >
              提交原生补数（{preview.days?.length ?? daysTotal} 天）
            </Button>
          ) : null}
        </>
      }
    >
      <div className="db-form-stack" style={{ gap: 12 }}>
        {job.canRun ? (
          <Tabs
            ariaLabel="原生补数视图"
            value={tab}
            tabs={[
              { id: 'new', label: '新建原生补数', disabled: !!busy },
              { id: 'history', label: '补数批次与控制', disabled: !!busy },
            ]}
            onChange={(v) => setTab(v as 'new' | 'history')}
          />
        ) : null}

        {error ? <Alert tone="error">{error}</Alert> : null}

        {tab === 'history' || !job.canRun ? (
          <div className="db-form-stack" style={{ gap: 10 }}>
            <div className="row" style={{ justifyContent: 'space-between' }}>
              <span className="db-field__hint">直接调用 Airflow 3.4.1 `/api/v2/backfills` 实时同步状态与暂停/恢复/取消控制。</span>
              <Button size="small" icon="refresh" loading={historyLoading} onClick={() => void loadHistory()}>
                刷新进度
              </Button>
            </div>
            {historyLoading && !history ? (
              <Spinner label="正在加载 Airflow 3 原生补数记录…" />
            ) : !history || history.length === 0 ? (
              <span className="db-muted">暂无原生补数记录</span>
            ) : (
              <div className="db-form-stack" style={{ gap: 8 }}>
                {history.map((b) => {
                  const active = b.status === 'RUNNING' || b.status === 'PAUSED';
                  return (
                    <div key={String(b.batchId ?? b.airflowBackfillId)} className="lh-card" style={{ padding: 12 }}>
                      <div className="row" style={{ justifyContent: 'space-between', alignItems: 'center', flexWrap: 'wrap', gap: 8 }}>
                        <div className="row gap-2" style={{ alignItems: 'center' }}>
                          <strong>{b.from} 至 {b.to}</strong>
                          <Tag tone={backfillStatusTone(b.status)}>{b.status ?? 'RUNNING'}</Tag>
                          <Tag>{b.reprocessBehavior ?? 'none'}</Tag>
                          <span className="db-muted" style={{ fontSize: 12 }}>
                            Airflow #{b.airflowBackfillId} · 并发 {b.maxActiveRuns ?? b.parallelism}
                          </span>
                        </div>
                        {job.canRun && active ? (
                          <div className="row gap-1">
                            {b.status === 'PAUSED' ? (
                              <Button size="small" disabled={!!busy} onClick={() => void handleControl(b, 'unpause')}>
                                恢复
                              </Button>
                            ) : (
                              <Button size="small" disabled={!!busy} onClick={() => void handleControl(b, 'pause')}>
                                暂停
                              </Button>
                            )}
                            <Button size="small" variant="danger" disabled={!!busy} onClick={() => void handleControl(b, 'cancel')}>
                              取消
                            </Button>
                          </div>
                        ) : null}
                      </div>
                      <div className="db-muted" style={{ fontSize: 11.5, marginTop: 4 }}>
                        DAG: <code>{b.airflowDagId}</code> · 发起人: {b.triggeredBy || '—'}
                        {b.createdAt ? ` · ${formatDateTime(b.createdAt)}` : ''}
                      </div>
                    </div>
                  );
                })}
              </div>
            )}
          </div>
        ) : (
          <>
            <div className="db-field__hint">
              通过 Airflow 3.4.1 原生 <code>POST /api/v2/backfills</code> 调度区间补数（时区 {job.timezone || 'Asia/Shanghai'}，单次最多 31 天，并发上限 {maxAllowedConc}）。
            </div>
            <div className="backfill-inputs">
              <Field label="开始日期">
                <Input
                  aria-label="原生补数开始日期"
                  type="date"
                  value={from}
                  disabled={!!busy}
                  onChange={(e) => { setFrom(e.target.value); setPreview(null); setConfirmed(false); }}
                />
              </Field>
              <Field label="结束日期">
                <Input
                  aria-label="原生补数结束日期"
                  type="date"
                  value={to}
                  disabled={!!busy}
                  onChange={(e) => { setTo(e.target.value); setPreview(null); setConfirmed(false); }}
                />
              </Field>
              <Field label="重跑策略">
                <Select
                  aria-label="补数重跑策略"
                  value={reprocessBehavior}
                  options={REPROCESS_OPTIONS}
                  onChange={(v) => { setReprocessBehavior(v as 'none' | 'failed' | 'completed'); setPreview(null); setConfirmed(false); }}
                />
              </Field>
              <Field label={`最大并发 (1~${maxAllowedConc})`}>
                <Input
                  aria-label="补数最大并发"
                  type="number"
                  min={1}
                  max={maxAllowedConc}
                  value={maxActiveRuns}
                  disabled={!!busy}
                  onChange={(e) => { setMaxActiveRuns(e.target.value); setPreview(null); setConfirmed(false); }}
                />
              </Field>
            </div>
            <div className="row" style={{ justifyContent: 'space-between', alignItems: 'center' }}>
              <Switch
                label="倒序补跑（从最新日期向前）"
                checked={runBackwards}
                disabled={!!busy}
                onChange={(v) => { setRunBackwards(v); setPreview(null); setConfirmed(false); }}
              />
              <Button disabled={!!rangeErr || !!busy} loading={busy === 'preview'} onClick={() => void handlePreview()}>
                {rangeErr ? '预览' : `预览 ${daysTotal} 天`}
              </Button>
            </div>
            {rangeErr ? <div className="db-field__error" role="alert">{rangeErr}</div> : null}

            {preview ? (
              <div className="lh-card" style={{ padding: 12 }}>
                <div style={{ fontWeight: 600, fontSize: 13, marginBottom: 6 }}>
                  预览确认 · DAG <code>{preview.airflowDagId}</code> · {preview.from} 至 {preview.to}（{preview.days?.length ?? daysTotal} 天）
                </div>
                <div className="db-field__hint" style={{ marginBottom: 8 }}>
                  策略：{preview.reprocessBehavior} · 最大并发：{preview.maxActiveRuns} · {preview.runBackwards ? '倒序执行' : '正序执行'}
                </div>
                <Alert tone="warning" title="原生补数可能重复写入目标表">
                  <Checkbox
                    checked={confirmed}
                    onChange={setConfirmed}
                    disabled={!!busy}
                    label={`已核对目标 DAG、日期范围（${preview.from} ~ ${preview.to}）与重跑策略，确认提交 Airflow 3 原生补数`}
                  />
                </Alert>
              </div>
            ) : null}
          </>
        )}
      </div>
    </Modal>
  );
};
