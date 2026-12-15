import { useState } from 'react';
import type { GenieAnalysis, GenieMessageItem, GenieSpaceItem } from '../../api/lakehouse/analytics';
import { toQueryResult } from '../../api/lakehouse/http';
import type { ColumnType, QueryResult } from '../../api/WorkspaceBackend';
import { Alert, Button, DataGrid, Segmented, toast } from '../../components';
import { Icon } from '../../icons/Icon';
import { copyText, formatCell, formatDuration, formatNumber } from '../../lib/format';
import { useAppStore } from '../../store/appStore';
import { dimensionLabel, metricLabels, usesWeekEnd } from './genieThread';
import './genie-answer.css';

interface Props {
  message: GenieMessageItem;
  space: GenieSpaceItem;
  onAsk: (question: string) => void;
  busy: boolean;
}

const formulas = new Map([
  ['SUM(successes) * 100.0 / NULLIF(SUM(attempts), 0)', '成功总次数 ÷ 尝试总次数 × 100%（无尝试时为空）'],
  ['COUNT(*)', '统计符合条件的全部记录数'],
]);
const expectedColumn = {
  count: /^(?:cnt|count|row_count|total_count|total_rows)$/,
  fingerprint_rate: /^(?:pct|fingerprint_rate_pct)$/,
  activations: /^activated$/,
  top_apps: /^active$/,
  apr: /^affected_pct$/,
};
const numeric = /^(?:tinyint|smallint|int(?:eger)?|bigint|double|real|decimal|float|numeric)\b/i;
const percentage = /(?:^|_)pct$/i;
const decimal = new Intl.NumberFormat('zh-CN', { maximumFractionDigits: 6 });

function numberValue(cell: unknown): number | null {
  if (typeof cell !== 'number' && !(typeof cell === 'string' && /^[-+]?\d+(?:\.\d+)?(?:e[-+]?\d+)?$/i.test(cell.trim()))) {
    return null;
  }
  const value = Number(cell);
  return Number.isFinite(value) && Math.abs(value) <= Number.MAX_SAFE_INTEGER ? value : null;
}

// Keep one mark per returned row. Adding or averaging rates would require the original denominators.
function chartData(result: QueryResult, analysis?: GenieAnalysis) {
  const { rows, columns } = result;
  const names = columns.map((c) => c.name.toLowerCase());
  const metric = analysis?.context.metric;
  const valueColumn = analysis?.valueColumn?.trim().toLowerCase();
  const groups = (analysis?.context.groupBy ?? []).map((field) => names.indexOf(field.toLowerCase()));
  if (!rows.length || groups.includes(-1)) return null;
  for (const field of ['model', 'os_build', 'app', 'dt', 'week_end']) {
    const idx = names.indexOf(field);
    if (idx >= 0 && !groups.includes(idx)) groups.push(idx);
  }
  const expected = metric ? expectedColumn[metric] : undefined;
  if (expected && valueColumn && !expected.test(valueColumn)) return null;
  let valueIndex = valueColumn ? names.indexOf(valueColumn) : names.findIndex((name) => (expected ?? percentage).test(name));
  if (!valueColumn && valueIndex < 0 && !expected) {
    valueIndex = columns.findIndex((col, i) => !groups.includes(i) && numeric.test(col.type) && !percentage.test(col.name));
  }
  if (valueIndex < 0 || groups.includes(valueIndex)) return null;
  if (!groups.length) {
    const category = columns.findIndex((col, i) => i !== valueIndex && !numeric.test(col.type));
    if (category >= 0) groups.push(category);
    else if (rows.length !== 1) return null;
  }
  const percent = metric === 'fingerprint_rate' || metric === 'apr' || percentage.test(names[valueIndex]);
  const unit = percent ? '%' : metric === 'top_apps' || metric === 'activations' ? ' 台' : metric === 'count' ? ' 行' : '';
  const values = rows.map((row) => numberValue(row[valueIndex]));
  if (values.every((v) => v === null) || values.some((v) => v !== null && (v < 0 || (percent && v > 100)))) {
    return null;
  }
  const peak = values.reduce<number>((max, v) => Math.max(max, v ?? 0), 0);
  // Low APR percentages are otherwise sub-pixel. Always show the actual axis range.
  const maximum = metric === 'apr' ? Math.max(0.1, Math.ceil(peak * 10) / 10) : percent ? 100 : peak;
  const title = (metric && metricLabels[metric]) || columns[valueIndex].name;
  return {
    title,
    scale: percent && groups.length ? `图轴 0–${decimal.format(maximum)}%` : '',
    scalar: !groups.length,
    points: rows.map((row, index) => {
      const value = values[index];
      return {
        label: groups.map((i) => String(row[i] ?? '未填写')).join(' · '),
        text: value === null ? '暂无值' : decimal.format(value) + unit,
        width: value === null ? null : maximum ? (value / maximum) * 100 : 0,
      };
    }),
  };
}

function AnswerResult({ result, analysis }: { result: QueryResult; analysis?: GenieAnalysis }) {
  const [view, setView] = useState('chart');
  const chart = chartData(result, analysis);
  const visible = result.rows.length;
  const limited = result.truncated || result.rowCount > visible;
  return (
    <section className="genie-result" aria-label="查询结果">
      <div className="genie-result__head">
        <strong>{chart?.title ?? '结果明细'}</strong>
        <span>
          {limited ? '仅展示前 ' : ''}{formatNumber(visible)} 行
          {view === 'chart' && chart?.scale && ` · ${chart.scale}`}
        </span>
        {chart && (
          <Segmented
            ariaLabel="问数结果视图"
            value={view}
            onChange={setView}
            options={[
              { value: 'chart', label: chart.scalar ? '指标' : '图表', icon: 'chart-bar' },
              { value: 'grid', label: '表格', icon: 'table' },
            ]}
          />
        )}
      </div>
      {chart && view === 'chart' ? (
        chart.scalar ? <strong className="genie-result__value">{chart.points[0].text}</strong> : (
          <ol className="genie-bars" aria-label={chart.title}>
            {chart.points.map((point, index) => (
              <li key={index}>
                <span>{point.label}</span>
                <span className="genie-bars__track" aria-hidden="true">
                  {point.width !== null && <span style={{ width: `${point.width}%` }} />}
                </span>
                <strong>{point.text}</strong>
              </li>
            ))}
          </ol>
        )
      ) : (
        <div className="genie-result__grid" style={{ height: Math.min(300, Math.max(90, visible * 26 + 50)) }}>
          <DataGrid
            ariaLabel="问数结果"
            columns={result.columns}
            rows={result.rows}
            emptyText="当前条件下没有匹配的记录"
            formatCell={(value, column) => formatCell(value, (column.type ?? 'string') as ColumnType)}
          />
        </div>
      )}
    </section>
  );
}

function explainFormula({ formula, context: { metric, brand } }: GenieAnalysis) {
  if (metric === 'activations') {
    return `仅统计${brand === 'oppo' ? ' OPPO ' : ''}最新上市批次，每组按设备去重（台）`;
  }
  if (metric === 'top_apps') return '按应用统计去重活跃设备数（台），取前 5 名';
  if (metric === 'apr') return '去重异常设备数 ÷ 去重活跃设备数 × 100%（崩溃或应用无响应均算异常）';
  return formula && (formulas.get(formula) ?? formula);
}

function AnswerFacts({ analysis, space }: { analysis: GenieAnalysis; space: GenieSpaceItem }) {
  const { table, from, to, groupBy } = analysis.context;
  const source = table && !table.includes('.') ? [space.catalog, space.schema, table].filter(Boolean).join('.') : table;
  const interval = from && to ? (from === to ? from : `${from} 至 ${to}（含首尾两天）`)
    : from ? `从 ${from} 起` : to ? `截至 ${to}` : '';
  const formula = explainFormula(analysis);
  if (!source && !interval && !groupBy?.length && !formula) return null;
  return (
    <dl className="genie-facts" aria-label="统计依据">
      {interval && <div><dt>{usesWeekEnd(analysis.context) ? '周结束日（week_end）' : '统计周期'}</dt><dd>{interval}</dd></div>}
      {!!groupBy?.length && <div><dt>分组</dt><dd>{groupBy.map(dimensionLabel).join('、')}</dd></div>}
      {formula && <div><dt>计算口径</dt><dd title={analysis.formula}>{formula}</dd></div>}
      {source && <div><dt>数据表</dt><dd><code>{source}</code></dd></div>}
    </dl>
  );
}

export function openAnswerQuery(space: GenieSpaceItem, message: GenieMessageItem) {
  const state = useAppStore.getState();
  const warehouse = state.warehouses.find((w) => w.cid === space.cid && w.engine === space.engine
    && (w.tags.catalog ?? '') === (space.catalog ?? ''));
  if (!warehouse || message.spaceId !== space.id || state.tenantId !== space.tenantId || state.userAccount !== message.account) {
    toast.error('原查询的数据源或登录身份已变更，请重新打开问数空间');
    return;
  }
  state.newTab({
    title: `问数 · ${message.question.slice(0, 18)}`, sql: message.generatedSql, savedSql: message.generatedSql,
    warehouseId: warehouse.id, catalog: space.catalog, schema: space.schema, readOnly: true,
  });
  state.navigate('sql-editor');
}

function AnswerSql({ space, message }: Pick<Props, 'space' | 'message'>) {
  const sql = message.generatedSql;
  const queryId = message.analysis?.queryId;
  if (!sql?.trim()) return queryId ? <small>查询 ID <code>{queryId}</code></small> : null;
  const copy = async () => {
    if (await copyText(sql).catch(() => false)) toast.success('已复制 SQL');
    else toast.error('复制失败，请选中 SQL 手动复制');
  };
  return (
    <details className="genie-sql">
      <summary>查看 SQL</summary>
      <pre className="db-sqlblock">{sql}</pre>
      <div className="genie-sql__actions">
        {queryId && <small>查询 ID <code>{queryId}</code></small>}
        <Button size="small" icon="copy" onClick={() => void copy()}>复制 SQL</Button>
        <Button size="small" icon="terminal" onClick={() => openAnswerQuery(space, message)}>在 SQL 编辑器打开</Button>
      </div>
    </details>
  );
}

export function GenieAnswer({ message, space, onAsk, busy }: Props) {
  if (message.spaceId !== space.id) return null;
  const { status, answerText, analysis, errorMessage } = message;
  if (status === 'NEEDS_CLARIFICATION') {
    const choices = (analysis?.choices ?? []).filter((c) => c.label.trim() && c.question.trim());
    return (
      <section className="genie-answer" aria-label="补充问题">
        <p>{answerText || '请补充查询条件'}</p>
        {choices.length > 0 && (
          <div className="genie-choices">
            {choices.map(({ label, question }, index) => (
              <button key={index} type="button" disabled={busy} onClick={() => onAsk(question)}>
                <strong>{label}</strong>
                <Icon name="arrow-right" />
                {question !== label && <span>{question}</span>}
              </button>
            ))}
          </div>
        )}
      </section>
    );
  }
  if (status !== 'SUCCEEDED' || errorMessage) {
    return (
      <div className="genie-answer">
        <Alert tone="error" title="本次查询未完成">{errorMessage || answerText || '请检查查询条件后重试。'}</Alert>
        {status === 'FAILED' && <AnswerSql message={message} space={space} />}
      </div>
    );
  }
  const result = toQueryResult(message.result, message.generatedSql);
  return (
    <section className="genie-answer" aria-label="问数答复">
      {answerText && <p>{answerText}</p>}
      {analysis && <AnswerFacts analysis={analysis} space={space} />}
      {result && <AnswerResult result={result} analysis={analysis} />}
      <div className="genie-answer__meta">
        <span>查询耗时 {formatDuration(message.durationMs)}</span>
        <AnswerSql message={message} space={space} />
      </div>
    </section>
  );
}
