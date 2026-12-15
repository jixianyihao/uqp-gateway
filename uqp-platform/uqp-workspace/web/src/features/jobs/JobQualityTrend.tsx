import { useLayoutEffect, useMemo, useRef, useState } from 'react';
import type { JobQualityObservation, JobQualityReport, JobQualityRun, JobRunItem } from '../../api/lakehouse/engineering';
import { Alert, Button, Field, Modal, Segmented, Select, Spinner, Tag } from '../../components';
import { formatDateTime } from '../../lib/format';
import { RunStatusTag } from '../../pages/lakehouse/shared';
import { useAppStore } from '../../store/appStore';
import { qualityRate, qualitySeries, readJobQuality, type QualityLimit, type QualityTarget } from './jobQualityHistory';
import './jobQualityTrend.css';

const policies = { KEEP: '保留并计数', DROP: '剔除异常行', FAIL: '异常时阻断' };
const triggers = new Map([
  ['REPAIR', '局部重跑'],
  ['BACKFILL', '区间补数'], ['RERUN', '重跑'], ['MANUAL', '手动'], ['SCHEDULE', '调度'], ['SCHEDULED', '调度'],
]);
const limits = [10, 30, 100] as const;
const integer = new Intl.NumberFormat('zh-CN');
const rows = (text?: string) => text === undefined ? '—' : integer.format(BigInt(text));

function verdict(item: JobQualityObservation | undefined, counts: boolean) {
  if (!item) return '无记录';
  if (counts && item.outcome === 'UNAVAILABLE') return '阻断 · 检查执行异常';
  if (counts && item.outcome === 'BLOCKED') return '阻断 · 规则未通过';
  if (item.blocked) return '阻断';
  if (!counts) return '未阻断';
  if (item.outcome === 'VIOLATIONS') return '存在异常';
  if (item.outcome === 'PASSED') return '通过';
  return '未阻断';
}

function Trend({ runs, byRun, counts, selected, onSelect }: {
  runs: JobQualityRun[];
  byRun: Map<string, JobQualityObservation[]>;
  counts: boolean;
  selected: string;
  onSelect: (id: string) => void;
}) {
  const active = useRef<HTMLButtonElement>(null);
  const points = [...runs].reverse().map((run) => {
    const last = byRun.get(run.runId)?.[0];
    const rate = counts && last ? qualityRate(last) : undefined;
    const state = verdict(last, counts);
    return { run, last, rate, state };
  });
  const plotted = points.some((p) => p.rate);
  const ceiling = Math.max(1, ...points.map((p) => Math.ceil((p.rate?.bps ?? 0) / 100)));
  const blocked = points.filter((p) => p.last?.blocked).length;
  const states = new Set(points.map((p) => p.state));

  useLayoutEffect(() => {
    const button = active.current;
    const track = button?.parentElement;
    if (button && track && track.scrollWidth > track.clientWidth) {
      track.scrollLeft = button.offsetLeft - (track.clientWidth - button.offsetWidth) / 2;
    }
  }, [selected]);

  return (
    <section className="job-quality__trend" aria-label="历次运行趋势">
      <div className="job-quality__row">
        <strong>{plotted ? '异常率与检查结果' : '检查结果'} · 每次运行取最后一次尝试</strong>
        <span>有记录 {byRun.size} / {runs.length} 次 · 阻断 {blocked} 次</span>
      </div>
      <div className="job-quality__plot">
        {plotted && <div className="job-quality__axis"><span>{ceiling}%</span><span>0%</span></div>}
        <div className="job-quality__points" role="group" aria-label="按运行先后排列，选择查看尝试明细">
          {points.map(({ run, state, rate, last }) => {
            const chosen = selected === run.runId;
            const text = [
              formatDateTime(run.startedAt), run.runId, run.businessDate && '业务日期 ' + run.businessDate,
              last && '第 ' + last.attempt + ' 次尝试', state, counts && '异常率 ' + (rate?.label ?? '—'),
            ].filter(Boolean).join(' · ');
            return (
              <button type="button" key={run.runId} ref={chosen ? active : undefined} aria-pressed={chosen}
                title={text} aria-label={text} data-verdict={state} onClick={() => onSelect(run.runId)}>
                {plotted && <span className="job-quality__bar">
                  {rate?.hasInvalid && <i style={{ height: rate.bps / ceiling + '%' }} />}
                  {!rate && <span>—</span>}
                </span>}
                <i className="job-quality__mark" />
              </button>
            );
          })}
        </div>
      </div>
      <div className="job-quality__legend">
        <span>较早 → 最近</span>
        {[...states].map((state) => <span key={state} data-verdict={state}><i className="job-quality__mark" />{state}</span>)}
      </div>
      <div className="db-field__hint">
        {counts ? '异常率为异常行数占输入行数的比例。输入为零或计数缺失时显示横杠。' :
          '当前没有日志权限，仅显示是否阻断。未阻断的记录也可能包含异常。'}
      </div>
    </section>
  );
}

function Attempts({ items, counts }: { items: JobQualityObservation[]; counts: boolean }) {
  if (!items.length) return <div className="db-field__hint">本次运行没有该规则版本的观测记录。</div>;
  return (
    <div className="job-quality__table" role="region" aria-label="全部尝试，最近一次在前" tabIndex={0}>
      <table className="db-table">
        <thead><tr>
          <th>尝试</th><th>记录时间（上海）</th><th>结果</th>
          {counts && <><th>策略</th><th>输入行数</th><th>异常行数</th><th>异常率</th></>}
        </tr></thead>
        <tbody>{items.map((item) => (
          <tr key={item.attempt}>
            <td>第 {item.attempt} 次</td>
            <td>{formatDateTime(item.recordedAt)}</td>
            <td data-verdict={verdict(item, counts)}><i className="job-quality__mark" />{verdict(item, counts)}</td>
            {counts && <>
              <td>{item.policy ? policies[item.policy] : '—'}</td>
              <td>{rows(item.inputCount)}</td><td>{rows(item.invalidCount)}</td>
              <td>{qualityRate(item)?.label ?? '—'}</td>
            </>}
          </tr>
        ))}</tbody>
      </table>
    </div>
  );
}

export function QualityReport({ report, currentId, onInspect }: {
  report: JobQualityReport;
  currentId: string;
  onInspect: (runId: string) => void;
}) {
  const { runs, canViewCounts } = report;
  const series = useMemo(() => qualitySeries(runs), [runs]);
  const [ruleId, setRuleId] = useState('');
  const [runId, setRunId] = useState('');
  const rule = series.find((s) => s.id === ruleId) ?? series.find((s) => s.byRun.has(currentId)) ?? series[0];
  if (!runs.length) return <Alert tone="info">此作业暂无运行记录。</Alert>;
  if (!rule) return <Alert tone="info">最近的 {runs.length} 次运行中没有质量观测记录，无法判断规则是否通过。</Alert>;
  const original = runs.find((r) => r.runId === currentId);
  const selected = runs.find((r) => r.runId === runId) ?? (!ruleId ? original : undefined)
    ?? runs.find((r) => rule.byRun.has(r.runId))!;
  return (
    <>
      <Field label="节点与规则版本">
        <Select aria-label="节点与规则版本" value={rule.id}
          options={series.map((s, i) => ({ value: s.id, label: `${i + 1}. ${s.title} · ${s.sha.slice(0, 12)}` }))}
          onChange={(id) => { setRuleId(id); setRunId(''); }} />
      </Field>
      <details className="job-quality__version">
        <summary>查看完整规则指纹 · 同名规则按版本分别统计</summary>
        <code>{rule.sha}</code>
      </details>
      <Trend runs={runs} byRun={rule.byRun} counts={canViewCounts} selected={selected.runId} onSelect={setRunId} />
      {!original && <div className="db-field__hint">原运行不在所选范围内。可扩大范围或查看其他运行。</div>}
      <div className="job-quality__run">
        <Field label="运行记录（上海时间）">
          <Select aria-label="运行记录" value={selected.runId} onChange={setRunId}
            options={runs.map((r) => ({ value: r.runId, label: formatDateTime(r.startedAt) + ' · ' + r.runId }))} />
        </Field>
        {selected.runId === currentId ? <Tag tone="accent">当前运行</Tag> : (
          <Button size="small" onClick={() => onInspect(selected.runId)}>查看运行详情</Button>
        )}
      </div>
      <div className="job-quality__row">
        <span>业务日期 <strong>{selected.businessDate ?? '—'}</strong></span>
        <span>{triggers.get(selected.triggerType) ?? '其他触发方式'}</span>
        <RunStatusTag status={selected.status} />
      </div>
      <Attempts items={rule.byRun.get(selected.runId) ?? []} counts={canViewCounts} />
    </>
  );
}

export function JobQualityTrend({ run, onSelect, onAccessLost }: {
  run: QualityTarget & Pick<JobRunItem, 'jobName'>;
  onSelect: (row: Pick<JobRunItem, 'id' | 'jobId' | 'tenantId'>) => void;
  onAccessLost: () => void;
}) {
  const account = useAppStore((s) => s.userAccount);
  const [limit, setLimit] = useState<QualityLimit>(30);
  const [open, setOpen] = useState(false);
  const [report, setReport] = useState<JobQualityReport>();
  const [error, setError] = useState('');
  const pending = useRef<symbol | null>(null);
  useLayoutEffect(() => () => { pending.current = null; }, []);
  const sameSession = () => {
    const session = useAppStore.getState();
    return !!account && account === session.userAccount && run.tenantId === session.tenantId;
  };
  const close = () => {
    pending.current = null;
    setReport(undefined);
    setError('');
    setOpen(false);
  };
  async function load(size: QualityLimit) {
    if (!sameSession() || (pending.current && size === limit)) return;
    const ticket = Symbol();
    pending.current = ticket;
    setOpen(true);
    setLimit(size);
    setReport(undefined);
    setError('');
    const current = () => pending.current === ticket && sameSession();
    const response = await readJobQuality(run, size, current);
    if (!current() || !response) return;
    pending.current = null;
    if ('denied' in response) {
      close();
      onAccessLost();
    } else if ('report' in response) setReport(response.report);
    else setError(response.error);
  }

  return (
    <>
      <Button icon="chart-line" size="small" onClick={() => load(limit)}>查看质量趋势</Button>
      {open && (
        <Modal open title="作业质量趋势" width={910} onClose={close} bodyClassName="job-quality">
          <div className="job-quality__row">
            <strong>{run.jobName}</strong>
            <Segmented ariaLabel="最近运行次数" value={String(limit)}
              options={limits.map((n) => ({ value: String(n), label: `最近 ${n} 次` }))}
              onChange={(value) => void load(limits.find((n) => String(n) === value) ?? 30)} />
            <Button icon="refresh" size="small" variant="ghost" disabled={!report && !error}
              onClick={() => load(limit)}>刷新趋势</Button>
          </div>
          {report ? <QualityReport report={report} currentId={run.id} onInspect={(id) => {
            if (!sameSession()) return;
            close();
            onSelect({ id, jobId: run.jobId, tenantId: run.tenantId });
          }} /> : error ? <Alert tone="warning">{error}</Alert> : <Spinner label="正在核对质量记录…" />}
        </Modal>
      )}
    </>
  );
}
