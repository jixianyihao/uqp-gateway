import { useEffect, useRef, useState } from 'react';
import { Alert, Button, Field, Input, Modal, Select, Tag, type TagTone } from '../../components';
import { formatDateTime, formatDuration } from '../../lib/format';
import type { BenchmarkSuite } from './genieBenchmark';
import { contextTags } from './genieThread';
import './genieBenchmark.css';

type Case = BenchmarkSuite['cases'][number];
type Run = BenchmarkSuite['history'][number];
type Result = Run['results'][number];
type Props = {
  suite: BenchmarkSuite;
  busy: boolean;
  running?: boolean;
  progress: number;
  onRun: (label: string) => void;
  onStop: () => void;
  onRemove: (id: string) => void;
  onImport: (file: File) => void;
  onExport: () => void;
  onClose: () => void;
};

const statuses = {
  MATCH: { label: '一致', tone: 'success', hint: '统计口径、SQL 与聚合结果均符合基准。' },
  DATA_CHANGED: { label: '数据变化', tone: 'indigo', hint: '口径与 SQL 一致，聚合结果摘要有变化。' },
  LOGIC_CHANGED: { label: '口径变化', tone: 'warning', hint: '统计条件或 SQL 摘要有变化，请核对指标、日期和分组。' },
  CLARIFY: { label: '需澄清', tone: 'warning', hint: '本次问数需要补充条件，尚未得到可比结果。' },
  UNAVAILABLE: { label: '不可用', tone: 'danger', hint: '本题未能完成，请核对所选问数空间、权限及服务状态。' },
  TRUNCATED: { label: '结果截断', tone: 'warning', hint: '结果不完整，无法确认是否与基准一致。' },
} satisfies Record<Result['status'], { label: string; tone: TagTone; hint: string }>;

type Filter = 'all' | 'MATCH' | 'LOGIC_CHANGED' | 'DATA_CHANGED' | 'unverified';
const filters: { key: Filter; label: string }[] = [
  { key: 'all', label: '全部' }, { key: 'MATCH', label: '一致' },
  { key: 'LOGIC_CHANGED', label: '口径变化' }, { key: 'DATA_CHANGED', label: '数据变化' },
  { key: 'unverified', label: '待核对' },
];

function category(result?: Result): Filter {
  const status = result?.status;
  return status === 'MATCH' || status === 'DATA_CHANGED' || status === 'LOGIC_CHANGED' ? status : 'unverified';
}

function Status({ result }: { result?: Result }) {
  if (!result) return <Tag>未评测</Tag>;
  const status = statuses[result.status];
  return (
    <span className="benchmark-status">
      <Tag tone={status.tone} title={status.hint}>{status.label}</Tag>
      <small>{formatDuration(result.durationMs)}</small>
    </span>
  );
}

function Question({ item, index, result, previous, comparing, busy, onRemove }: {
  item: Case;
  index: number;
  result?: Result;
  previous?: Result;
  comparing: boolean;
  busy: boolean;
  onRemove: Props['onRemove'];
}) {
  const [removing, setRemoving] = useState(false);
  const expected = contextTags(item.expected);
  const inherited = contextTags(item.context);
  return (
    <details className="benchmark-case" onToggle={(e) => { if (!e.currentTarget.open) setRemoving(false); }}>
      <summary className="benchmark-grid">
        <span className="benchmark-question">
          <strong>{index + 1}. {item.question}</strong>
          <small>{expected.join(' · ')}</small>
        </span>
        <span><span className="benchmark-mobile">所选版本</span><Status result={result} /></span>
        {comparing && <span><span className="benchmark-mobile">对照版本</span><Status result={previous} /></span>}
      </summary>
      <div className="benchmark-case-body">
        {result && <div>{statuses[result.status].hint}</div>}
        <dl>
          {inherited.length > 0 && <div><dt>追问前提</dt><dd>{inherited.join(' · ')}</dd></div>}
          <div><dt>期望口径</dt><dd>{expected.join(' · ') || '见基准 SQL 摘要'}</dd></div>
          <div><dt>基准 SQL 摘要</dt><dd><code>{item.sqlHash}</code></dd></div>
          <div><dt>聚合结果摘要</dt><dd><code>{item.resultHash}</code></dd></div>
        </dl>
        <div className="benchmark-row">
          {removing ? (
            <>
              <span>确认移除这道题和它的所有评测记录？</span>
              <Button size="small" disabled={busy} onClick={() => setRemoving(false)}>取消</Button>
              <Button size="small" variant="danger" disabled={busy} onClick={() => onRemove(item.id)}>确认移除</Button>
            </>
          ) : (
            <Button size="small" variant="ghost" icon="trash" disabled={busy} onClick={() => setRemoving(true)}>
              移除本题
            </Button>
          )}
        </div>
      </div>
    </details>
  );
}

function Comparison({ suite, busy, onRemove }: Pick<Props, 'suite' | 'busy' | 'onRemove'>) {
  const [selected, setSelected] = useState(0);
  const [comparison, setComparison] = useState(1);
  const [filter, setFilter] = useState<Filter>('all');
  const current: Run | undefined = suite.history[selected];
  const previous: Run | undefined = suite.history[comparison];
  const options = suite.history.map(({ at, label }, index) => ({
    value: String(index), label: `${label} · ${formatDateTime(at)}`,
  }));
  // Compare only cases still in this suite. Stopped runs and newly added questions have no result.
  const rows = suite.cases.map((item, index) => ({
    item, index,
    result: current?.results.find(({ id }) => id === item.id),
    previous: previous?.results.find(({ id }) => id === item.id),
  }));
  const common = rows.filter((row) => row.result && row.previous);
  const changed = common.filter((row) => row.result?.status !== row.previous?.status);
  const visible = rows.filter((row) => filter === 'all' || category(row.result) === filter);
  return (
    <>
      {!!current && (
        <div className="benchmark-versions">
          <Field label="所选版本">
            <Select aria-label="所选评测版本" value={String(selected)} options={options}
              onChange={(value) => {
                const next = Number(value);
                if (next === comparison) setComparison(selected);
                setSelected(next);
                setFilter('all');
              }} />
          </Field>
          {previous && (
            <Field label="对照版本">
              <Select aria-label="对照评测版本" value={String(comparison)}
                options={options.filter(({ value }) => value !== String(selected))}
                onChange={(value) => setComparison(Number(value))} />
            </Field>
          )}
        </div>
      )}
      {previous && (
        <div className="db-field__hint">
          两版都评测了 {common.length} 题，其中 {changed.length} 题状态变化，
          {changed.filter((row) => row.result?.status === 'MATCH').length} 题恢复一致。
          各版均与题目保存时的基准比较。
        </div>
      )}
      {current && (
        <div className="benchmark-row" role="group" aria-label="按所选版本的评测状态筛选">
          {filters.map(({ key, label }) => {
            const count = key === 'all' ? rows.length : rows.filter(({ result }) => category(result) === key).length;
            return (
              <Button key={key} size="small" active={key === filter} aria-pressed={key === filter}
                onClick={() => setFilter(key)}>
                {label} {count}
              </Button>
            );
          })}
        </div>
      )}
      <section className="benchmark-list" data-compare={!!previous} aria-label="基准题目与评测结果">
        <div className="benchmark-grid benchmark-header">
          <span>问题与期望口径 · 展开查看摘要</span>
          <strong>{current?.label || '评测状态'}</strong>
          {previous && <strong>{previous.label}</strong>}
        </div>
        {visible.map((row) => (
          <Question key={row.item.id} {...row} comparing={!!previous} busy={busy} onRemove={onRemove} />
        ))}
        {!visible.length && <p className="db-field__hint">所选版本没有这类结果。</p>}
      </section>
    </>
  );
}

function StopButton({ onStop }: Pick<Props, 'onStop'>) {
  const [requested, setRequested] = useState(false);
  return (
    <Button variant="danger" disabled={requested} onClick={() => { setRequested(true); onStop(); }}>
      {requested ? '正在停止…' : '停止后续问题'}
    </Button>
  );
}

export function GenieBenchmarkPanel({
  suite, busy, running = busy, progress, onRun, onStop, onRemove, onImport, onExport, onClose,
}: Props) {
  const [label, setLabel] = useState('');
  const [pending, setPending] = useState<File>();
  const fileInput = useRef<HTMLInputElement>(null);
  const confirmImport = useRef<HTMLDivElement>(null);
  useEffect(() => {
    if (pending) confirmImport.current?.scrollIntoView({ block: 'nearest' });
  }, [pending]);
  const count = suite.cases.length;
  const ready = count > 0 && count <= 20 && !pending && !busy && !!label.trim() && label.trim().length <= 48;
  const dismiss = () => { if (!busy) onClose(); };
  return (
    <Modal open width={920} className="genie-benchmark" title={`问数基准评测 · ${count}/20 题`}
      onClose={dismiss} hideClose={busy}
      footer={
        <div className="benchmark-footer">
          <div className="benchmark-row">
            <Button size="small" icon="upload" disabled={busy || !!pending} onClick={() => fileInput.current?.click()}>导入 JSON</Button>
            <Button size="small" icon="download" disabled={busy || !count} onClick={onExport}>导出 JSON</Button>
          </div>
          <div className="benchmark-row">
            <Button disabled={busy} onClick={dismiss}>关闭</Button>
            {running ? (
              <StopButton onStop={onStop} />
            ) : (
              <Button variant="primary" icon="play" disabled={!ready}
                onClick={() => { if (ready) onRun(label.trim()); }}>
                开始评测
              </Button>
            )}
          </div>
        </div>
      }>
      <div className="benchmark-body">
        <div className="benchmark-setup">
          <Field label="版本名称" required>
            <Input aria-label="评测版本名称" maxLength={48} value={label} disabled={busy || !!pending}
              placeholder="如 12 月维测周报" onChange={(event) => setLabel(event.target.value)} />
          </Field>
          <div className="db-field__hint">
            每题使用本人当前的表权限重新执行只读查询。含“上周”等相对日期的问题跨周重跑时，统计区间可能变化。
          </div>
        </div>
        {busy && !running && <div role="status">正在核对评测文件…</div>}
        {running && (
          <div className="benchmark-progress" role="status">
            <strong>已完成 {progress}/{count} 题</strong>
            <progress aria-label="评测进度" value={progress} max={count || 1} />
            <span>停止后当前查询会继续完成。</span>
          </div>
        )}
        <input type="file" ref={fileInput} hidden aria-label="导入评测文件" accept=".json,application/json" disabled={busy}
          onChange={(event) => {
            const file = event.target.files?.[0];
            event.target.value = '';
            if (file && !busy) setPending(file);
          }} />
        {pending && (
          <Alert tone="warning" title="导入将替换当前题集和评测记录">
            <div ref={confirmImport}>即将导入 {pending.name}。可先导出当前题集留存。文件没有签名，题目、基准和历史结果均可能被改动。只导入你信任的文件，运行前请核对题目。</div>
            <div className="benchmark-row">
              <Button size="small" disabled={busy} onClick={() => setPending(undefined)}>取消导入</Button>
              <Button size="small" variant="danger" disabled={busy} onClick={() => {
                if (busy) return;
                setPending(undefined);
                onImport(pending);
              }}>确认替换</Button>
            </div>
          </Alert>
        )}
        {count ? (
          <Comparison key={`${suite.history[0]?.at}-${suite.history.length}`} suite={suite}
            busy={busy || !!pending} onRemove={onRemove} />
        ) : (
          <div className="benchmark-empty">
            <strong>从一条核对过的回答开始</strong>
            <p>在问数结果中选择「设为基准」，或导入已有的评测 JSON。每个题集最多 20 题。</p>
          </div>
        )}
        <div className="db-field__hint">
          题集和最近 20 次评测记录仅在本页保留，离开前请导出。
          JSON 文件包含问题文本、表名、结构化条件和校验摘要，不含 SQL 原文或结果行。请按内部数据规范保管。
        </div>
      </div>
    </Modal>
  );
}
