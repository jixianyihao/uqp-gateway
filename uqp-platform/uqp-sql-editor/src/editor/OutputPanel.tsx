import React, { useState } from 'react';
import {
  Button,
  DataGrid,
  Dropdown,
  IconButton,
  Menu,
  MenuItem,
  Segmented,
  Spinner,
  toast,
} from '../components';
import { Icon } from '../icons/Icon';
import { copyText, formatDuration, formatNumber, toCsv, toJson, toTsv, downloadText } from '../lib/format';
import { formatCell, type ColumnType } from '../mock';
import { useAppStore } from '../store/appStore';
import type { EditorTab } from '../store/types';
import type { DownloadFormat } from './EditorToolbar';
import { ResultChart } from './ResultChart';

const cx = (...parts: Array<string | false | null | undefined>) => parts.filter(Boolean).join(' ');

export interface OutputPanelProps {
  tab: EditorTab;
  collapsed: boolean;
  onToggleCollapse: () => void;
  onClose: () => void;
  onRun: () => void;
}

export const OutputPanel: React.FC<OutputPanelProps> = ({ tab, collapsed, onToggleCollapse, onClose, onRun }) => {
  const setTabRun = useAppStore((s) => s.setTabRun);
  const warehouses = useAppStore((s) => s.warehouses);
  const { run } = tab;
  const [busy, setBusy] = useState(false);

  const result = run.results[run.activeResult] ?? run.results[0];
  const warehouse = warehouses.find((w) => w.id === tab.warehouseId);
  const totalRows = run.results.reduce((sum, item) => sum + item.rowCount, 0);

  const copyResult = async () => {
    if (!result) return;
    const ok = await copyText(toTsv(result.columns.map((column) => column.name), result.rows));
    if (ok) toast.success('Copied to clipboard', `${formatNumber(result.rowCount)} rows as TSV`);
    else toast.error('Copy failed', 'The clipboard is not available in this browser.');
  };

  const downloadResult = (format: DownloadFormat) => {
    if (!result) return;
    const names = result.columns.map((column) => column.name);
    const base = `${tab.title.replace(/[^\w.-]+/g, '_') || 'results'}`;
    if (format === 'csv') downloadText(`${base}.csv`, toCsv(names, result.rows), 'text/csv;charset=utf-8');
    if (format === 'json') downloadText(`${base}.json`, toJson(names, result.rows), 'application/json;charset=utf-8');
    if (format === 'tsv') downloadText(`${base}.tsv`, toTsv(names, result.rows), 'text/tab-separated-values;charset=utf-8');
    toast.success('Download started', `${base}.${format}`);
  };

  const body = () => {
    if (run.phase === 'starting-warehouse') {
      return (
        <div className="db-output__state">
          <Spinner size={20} />
          <div>Starting {warehouse?.name ?? 'the warehouse'}…</div>
          <div className="muted">The query runs as soon as the warehouse is ready.</div>
        </div>
      );
    }
    if (run.phase === 'running') {
      return (
        <div className="db-output__state">
          <Spinner size={20} />
          <div>Running…</div>
          <div className="muted">{run.executedSql.split('\n')[0]?.slice(0, 80)}</div>
        </div>
      );
    }
    if (run.phase === 'idle') {
      return (
        <div className="db-output__state">
          <Icon name="play-circle" size={28} />
          <div>Run the query to see results</div>
          <Button size="small" icon="play" onClick={onRun}>
            Run
          </Button>
        </div>
      );
    }
    if (run.phase === 'cancelled') {
      return (
        <div className="db-output__state">
          <Icon name="cancel-circle" size={24} />
          <div>Query cancelled</div>
          <div className="muted">No results were returned.</div>
        </div>
      );
    }
    if (run.phase === 'error' && run.error) {
      return (
        <div className="db-output__error">
          <div style={{ fontWeight: 600, marginBottom: 4 }}>
            Statement {run.error.statementIndex + 1} failed
            {run.error.line > 0 ? ` at line ${run.error.line}, pos ${run.error.column}` : ''}
          </div>
          {run.error.message}
        </div>
      );
    }
    if (!result) {
      return (
        <div className="db-output__state">
          <Icon name="table" size={24} />
          <div>No results</div>
        </div>
      );
    }
    if (run.view === 'chart') {
      return (
        <ResultChart
          result={result}
          config={run.chart}
          onConfigChange={(chart) => setTabRun(tab.id, { chart })}
        />
      );
    }
    return (
      <DataGrid
        ariaLabel="Query results"
        columns={result.columns}
        rows={result.rows}
        sort={run.sort}
        onSortChange={(sort) => setTabRun(tab.id, { sort })}
        selectedRow={run.selectedRow}
        onRowClick={(index) => setTabRun(tab.id, { selectedRow: run.selectedRow === index ? null : index })}
        formatCell={(value, column) => formatCell(value, (column.type ?? 'string') as ColumnType)}
        emptyText="The query returned no rows."
      />
    );
  };

  return (
    <section className="db-output" aria-label="Output">
      <div className="db-output__header">
        <span className="db-output__title">Output</span>
        {run.results.length > 1 ? (
          <div className="db-output__statements" role="tablist" aria-label="Statement results">
            {run.results.map((item, index) => (
              <button
                key={item.statementIndex}
                type="button"
                role="tab"
                aria-selected={index === run.activeResult}
                className={cx('db-output__stmt', index === run.activeResult && 'db-output__stmt--active')}
                onClick={() => setTabRun(tab.id, { activeResult: index, selectedRow: null, sort: null })}
              >
                Result {index + 1}
                <span className="muted">{formatNumber(item.rowCount)}</span>
              </button>
            ))}
          </div>
        ) : null}
        <div className="db-output__spacer" />
        {result && run.phase === 'success' ? (
          <Segmented
            ariaLabel="Result view"
            options={[
              { value: 'grid', label: 'Table', icon: 'table' },
              { value: 'chart', label: 'Chart', icon: 'chart-bar' },
            ]}
            value={run.view}
            onChange={(view) => setTabRun(tab.id, { view: view as 'grid' | 'chart' })}
          />
        ) : null}
        <IconButton
          icon={collapsed ? 'chevron-up' : 'chevron-down'}
          label={collapsed ? 'Expand output' : 'Collapse output'}
          onClick={onToggleCollapse}
        />
        <IconButton icon="close" label="Close output" onClick={onClose} />
      </div>

      {collapsed ? null : (
        <>
          <div className="db-output__body">
            <div className="db-output__content">{body()}</div>
          </div>
          {run.phase === 'success' && result ? (
            <div className="db-output__footer">
              <span className="db-output__footer-stat">
                <Icon name="table" size={14} />
                {formatNumber(result.rowCount)} rows
                {result.truncated ? ` · limited to ${formatNumber(tab.limit)}` : ''}
                {run.results.length > 1 ? ` · ${formatNumber(totalRows)} across ${run.results.length} statements` : ''}
              </span>
              <span className="db-output__footer-stat">
                <Icon name="clock" size={14} />
                {formatDuration(run.durationMs)}
              </span>
              <span className="db-output__footer-stat">
                <Icon name="database" size={14} />
                {tab.catalog}.{tab.schema}
              </span>
              <div className="db-output__footer-actions">
                <Dropdown
                  align="end"
                  trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
                    <Button size="small" variant="ghost" icon="download" aria-expanded={expanded} aria-haspopup={haspopup}>
                      Download
                    </Button>
                  )}
                >
                  <Menu>
                    <MenuItem icon="file-text" label="CSV" onSelect={() => downloadResult('csv')} />
                    <MenuItem icon="code" label="JSON" onSelect={() => downloadResult('json')} />
                    <MenuItem icon="table" label="TSV" onSelect={() => downloadResult('tsv')} />
                  </Menu>
                </Dropdown>
                <Button size="small" variant="ghost" icon="copy" onClick={() => void copyResult()}>
                  Copy
                </Button>
                <Button
                  size="small"
                  variant="ghost"
                  icon="dashboard"
                  loading={busy}
                  onClick={() => {
                    setBusy(true);
                    window.setTimeout(() => {
                      setBusy(false);
                      toast.success('Added to dashboard', 'Revenue overview now includes this result.');
                    }, 400);
                  }}
                >
                  Add to dashboard
                </Button>
              </div>
            </div>
          ) : null}
        </>
      )}
    </section>
  );
};
