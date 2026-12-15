import React, { useState } from 'react';
import { analyticsApi, type NotebookCell, type NotebookItem } from '../../api/lakehouse/analytics';
import { toQueryResult } from '../../api/lakehouse/http';
import type { ColumnType } from '../../api/WorkspaceBackend';
import { Alert, Button, DataGrid, Input, Segmented, Switch, Tag, toast } from '../../components';
import { ResultChart } from '../../editor/ResultChart';
import { downloadText, formatCell, formatDateTime, formatDuration, formatNumber } from '../../lib/format';
import type { ChartConfig } from '../../store/types';
import { cellDefinition, mergeCellRun, savedSqlCellId } from './analysisResults';
import { DatasourcePicker, PageBackHeader, RunStatusTag, safeErrMsg, useDefaultDatasource } from './shared';

function makeDefaultChart(cols: Array<{ name: string; type: string }>): ChartConfig {
  const numIdx = cols.findIndex((c) => /int|double|decimal|float|numeric|bigint/i.test(c.type));
  const xIdx = cols.findIndex((c) => !/int|double|decimal|float|numeric|bigint/i.test(c.type));
  return { type: 'bar', x: xIdx >= 0 ? xIdx : 0, y: numIdx >= 0 ? [numIdx] : [0], group: null };
}

export interface NotebookEditorProps {
  notebook: NotebookItem;
  onUpdated: (nb: NotebookItem) => void;
  onBack: () => void;
}

export const NotebookEditor: React.FC<NotebookEditorProps> = ({ notebook, onUpdated, onBack }) => {
  const defaultDs = useDefaultDatasource();
  const [cells, setCells] = useState<NotebookCell[]>(() => notebook.cells?.map(cellDefinition) ?? []);
  const [runningCellId, setRunningCellId] = useState<string | null>(null);
  const [runningAll, setRunningAll] = useState(false);
  const [saving, setSaving] = useState(false);
  const [cellView, setCellView] = useState<Record<string, 'grid' | 'chart'>>({});
  const [cellChart, setCellChart] = useState<Record<string, ChartConfig>>({});
  const busy = runningAll || runningCellId !== null || saving;
  const editable = notebook.canEdit && !busy;
  const dirty = JSON.stringify(cells.map(cellDefinition)) !== JSON.stringify((notebook.cells ?? []).map(cellDefinition));

  const saveNotebook = async (): Promise<NotebookItem | null> => {
    if (!dirty) return { ...notebook, cells };
    if (!notebook.canEdit) return null;
    setSaving(true);
    try {
      const updated = await analyticsApi.updateNotebook(notebook.id, {
        name: notebook.name,
        description: notebook.description,
        defaultCid: notebook.defaultCid,
        defaultEngine: notebook.defaultEngine,
        defaultCatalog: notebook.defaultCatalog,
        defaultSchema: notebook.defaultSchema,
        cells: cells.map(cellDefinition),
      });
      const saved = mergeCellRun({ ...notebook, cells }, updated, '');
      onUpdated(saved);
      setCells(saved.cells ?? []);
      toast.success('笔记本已保存');
      return saved;
    } catch (err) {
      toast.error('保存失败', safeErrMsg(err));
      return null;
    } finally {
      setSaving(false);
    }
  };

  const runCell = async (cell: NotebookCell, index: number) => {
    if (cell.cellType !== 'SQL' || busy) return;
    setRunningCellId(cell.id);
    try {
      const saved = await saveNotebook();
      if (!saved) return;
      const id = savedSqlCellId(notebook, saved, cell, index);
      setRunningCellId(id);
      setCells((prev) => prev.map((c) => c.id === id ? cellDefinition(c) : c));
      const res = await analyticsApi.runNotebookCell(saved.id, id);
      const merged = mergeCellRun(saved, res.notebook, id);
      onUpdated(merged);
      setCells(merged.cells ?? []);
      const execStatus = String(res.execution.status ?? '');
      if (execStatus === 'SUCCEEDED') {
        toast.success('单元执行成功');
      } else {
        toast.error('单元执行失败，请查看单元提示');
      }
    } catch (err) {
      toast.error('运行单元失败', safeErrMsg(err));
    } finally {
      setRunningCellId(null);
    }
  };

  const runAllCells = async () => {
    if (busy) return;
    setRunningAll(true);
    try {
      const saved = await saveNotebook();
      if (!saved) return;
      const list = (saved.cells ?? []).map(cellDefinition);
      let latestNb: NotebookItem = { ...saved, cells: list };
      setCells(list);
      for (const c of list) {
        if (c.cellType !== 'SQL') continue;
        setRunningCellId(c.id);
        const res = await analyticsApi.runNotebookCell(latestNb.id, c.id);
        latestNb = mergeCellRun(latestNb, res.notebook, c.id);
        onUpdated(latestNb);
        setCells(latestNb.cells ?? []);
        if (res.execution.status !== 'SUCCEEDED') {
          toast.error('单元执行失败，已停止批量运行');
          return;
        }
      }
      toast.success('全部 SQL 单元执行完成');
    } catch (err) {
      toast.error('批量执行中断', safeErrMsg(err));
    } finally {
      setRunningCellId(null);
      setRunningAll(false);
    }
  };

  const addCell = (cellType: 'SQL' | 'MARKDOWN') => {
    const newCell: NotebookCell = {
      id: `cell-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 6)}`,
      position: cells.length,
      cellType,
      title: cellType === 'SQL' ? `查询单元 ${cells.length + 1}` : '分析说明',
      content: cellType === 'SQL' ? 'SELECT 1 AS ok' : '### 阶段结论\n在此记录分析洞察…',
      cid: notebook.defaultCid || defaultDs.cid,
      engine: notebook.defaultEngine || defaultDs.engine,
      catalog: notebook.defaultCatalog || defaultDs.catalog,
      schema: notebook.defaultSchema || '',
      readOnly: true,
    };
    setCells((prev) => [...prev, newCell]);
  };

  const updateCell = (id: string, patch: Partial<NotebookCell>) => {
    setCells((prev) => prev.map((c) => (c.id === id ? { ...cellDefinition(c), ...patch } : c)));
  };

  const moveCell = (idx: number, delta: number) => {
    const target = idx + delta;
    if (target < 0 || target >= cells.length) return;
    setCells((prev) => {
      const next = [...prev];
      const [item] = next.splice(idx, 1);
      next.splice(target, 0, item);
      return next.map((c, i) => ({ ...c, position: i }));
    });
  };

  const exportNotebookSql = () => {
    const text = cells
      .map((c, i) =>
        c.cellType === 'MARKDOWN'
          ? `-- ===== [${i + 1}] ${c.title} =====\n${c.content.split('\n').map((l) => `-- ${l}`).join('\n')}`
          : `-- ===== [${i + 1}] ${c.title} (${c.engine || notebook.defaultEngine}) =====\n${c.content};`,
      )
      .join('\n\n');
    downloadText(`${notebook.name}.sql`, text, 'text/sql;charset=utf-8');
    toast.success('已导出笔记本脚本', `${notebook.name}.sql`);
  };

  return (
    <div className="db-page">
      <PageBackHeader
        title={notebook.name}
        subtitle={`默认引擎：${notebook.defaultEngine} · 目录 ${notebook.defaultCatalog || '默认'} · 创建者 ${notebook.owner} · 更新于 ${formatDateTime(notebook.updatedAt)}`}
        onBack={onBack}
        actions={
          <>
            {notebook.canEdit ? <Button disabled={busy} icon="plus" onClick={() => addCell('SQL')}>
              添加 SQL 单元
            </Button> : null}
            {notebook.canEdit ? <Button disabled={busy} icon="file-text" onClick={() => addCell('MARKDOWN')}>
              添加说明单元
            </Button> : null}
            <Button icon="download" onClick={exportNotebookSql}>
              导出 .sql
            </Button>
            {notebook.canEdit ? <Button icon="save" disabled={busy || !dirty} loading={saving} onClick={() => void saveNotebook()}>
              保存
            </Button> : null}
            <Button variant="primary" icon="run-all" disabled={busy} loading={runningAll} onClick={() => void runAllCells()}>
              全部运行
            </Button>
          </>
        }
      />

      <div className="db-page__body">
        <p className="muted">按你的数据权限运行。结果仅在本页显示，保存和共享笔记本时不会附带结果。</p>
        <div className="lh-nb-list">
          {cells.map((cell, idx) => {
            const qr = toQueryResult(cell.lastResult, cell.content);
            const view = cellView[cell.id] ?? 'grid';
            const chartCfg =
              cellChart[cell.id] ?? (qr ? makeDefaultChart(qr.columns) : { type: 'bar', x: 0, y: [0], group: null });
            const isRunning = runningCellId === cell.id;

            return (
              <div key={cell.id} className="lh-nb-cell">
                <div className="lh-nb-cell__head">
                  <Tag tone={cell.cellType === 'SQL' ? 'accent' : 'neutral'}>
                    [{idx + 1}] {cell.cellType === 'SQL' ? 'SQL' : 'Markdown'}
                  </Tag>
                  <Input
                    value={cell.title}
                    aria-label="单元标题"
                    readOnly={!editable}
                    style={{ maxWidth: 220, height: 26 }}
                    onChange={(e) => updateCell(cell.id, { title: e.target.value })}
                  />
                  {cell.cellType === 'SQL' ? (
                    <>
                      {editable ? <div style={{ width: 260 }}>
                        <DatasourcePicker
                          value={`${cell.cid || notebook.defaultCid || defaultDs.cid}::${cell.catalog ?? notebook.defaultCatalog ?? defaultDs.catalog}`}
                          onChange={(sel) => updateCell(cell.id, { cid: sel.cid, engine: sel.engine, catalog: sel.catalog })}
                        />
                      </div> : <Tag>{cell.catalog || notebook.defaultCatalog || '默认目录'}</Tag>}
                      {editable ? <Switch
                        checked={cell.readOnly}
                        onChange={(checked) => updateCell(cell.id, { readOnly: checked })}
                        label="只读"
                      /> : <Tag>{!notebook.canEdit || cell.readOnly ? '只读' : '读写'}</Tag>}
                    </>
                  ) : null}
                  <span className="spacer" />
                  {cell.lastStatus ? <RunStatusTag status={cell.lastStatus} /> : null}
                  {editable ? <Button size="small" variant="ghost" icon="arrow-up" disabled={idx === 0} onClick={() => moveCell(idx, -1)} /> : null}
                  {editable ? <Button
                    size="small"
                    variant="ghost"
                    icon="arrow-down"
                    disabled={idx === cells.length - 1}
                    onClick={() => moveCell(idx, 1)}
                  /> : null}
                  {cell.cellType === 'SQL' ? (
                    <Button size="small" variant="primary" icon="play" disabled={busy} loading={isRunning} onClick={() => void runCell(cell, idx)}>
                      运行
                    </Button>
                  ) : null}
                  {editable ? <Button
                    size="small"
                    variant="ghost"
                    icon="trash"
                    onClick={() => setCells((prev) => prev.filter((x) => x.id !== cell.id))}
                  /> : null}
                </div>

                <textarea
                  className="lh-nb-cell__editor"
                  readOnly={!editable}
                  value={cell.content}
                  placeholder={cell.cellType === 'SQL' ? '输入 SQL 查询语句…' : '输入 Markdown 分析说明…'}
                  onChange={(e) => updateCell(cell.id, { content: e.target.value })}
                />

                {cell.cellType === 'MARKDOWN' && cell.content.trim() ? (
                  <div className="lh-nb-cell__output">
                    <div className="lh-md-preview">{cell.content}</div>
                  </div>
                ) : null}

                {cell.cellType === 'SQL' && (cell.lastError || qr) ? (
                  <div className="lh-nb-cell__output">
                    {cell.lastError ? (
                      <Alert tone="error" title={cell.lastError.code || '执行失败'}>
                        {cell.lastError.message || '网关执行返回错误'}
                      </Alert>
                    ) : qr ? (
                      <div>
                        <div className="row gap-2" style={{ marginBottom: 8 }}>
                          <span className="muted" style={{ fontSize: 12 }}>
                            共 {formatNumber(qr.rowCount)} 行 · 耗时 {formatDuration(cell.lastDurationMs ?? qr.durationMs)}
                          </span>
                          <span className="spacer" />
                          <Segmented
                            ariaLabel="单元结果视图"
                            options={[
                              { value: 'grid', label: '表格', icon: 'table' },
                              { value: 'chart', label: '图表', icon: 'chart-bar' },
                            ]}
                            value={view}
                            onChange={(v) => setCellView((m) => ({ ...m, [cell.id]: v as 'grid' | 'chart' }))}
                          />
                        </div>
                        {view === 'chart' ? (
                          <div style={{ height: 280 }}>
                            <ResultChart
                              result={qr}
                              config={chartCfg}
                              onConfigChange={(cfg) => setCellChart((m) => ({ ...m, [cell.id]: cfg }))}
                            />
                          </div>
                        ) : (
                          <div
                            style={{
                              height: Math.min(280, Math.max(120, qr.rows.length * 32 + 44)),
                              border: '1px solid var(--db-border-base)',
                              borderRadius: 4,
                              overflow: 'hidden',
                            }}
                          >
                            <DataGrid
                              ariaLabel="单元结果"
                              columns={qr.columns}
                              rows={qr.rows}
                              formatCell={(v, col) => formatCell(v, (col.type ?? 'string') as ColumnType)}
                            />
                          </div>
                        )}
                      </div>
                    ) : null}
                  </div>
                ) : null}
              </div>
            );
          })}
        </div>
      </div>
    </div>
  );
};
