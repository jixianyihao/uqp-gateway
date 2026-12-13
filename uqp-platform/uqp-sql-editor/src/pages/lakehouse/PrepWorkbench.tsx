import React, { useEffect, useState } from 'react';
import { httpWorkspaceBackend } from '../../api/httpBackend';
import { engineeringApi, type PrepFlowItem, type PrepStep } from '../../api/lakehouse/engineering';
import { toQueryResult, type CompactQueryResult } from '../../api/lakehouse/http';
import type { ColumnType } from '../../api/WorkspaceBackend';
import { Alert, Button, DataGrid, EmptyState, Field, Input, Select, Tag, toast } from '../../components';
import { formatCell, formatDuration, formatNumber } from '../../lib/format';
import { useAppStore } from '../../store/appStore';
import type { EngineType } from '../../store/types';
import { PREP_STEP_LABELS, PrepStepModal } from './PrepStepModal';
import { DatasourcePicker, PageBackHeader, openSqlInEditor, safeErrMsg } from './shared';

export interface PrepWorkbenchProps {
  initialFlow: PrepFlowItem;
  onBack: () => void;
}

export const PrepWorkbench: React.FC<PrepWorkbenchProps> = ({ initialFlow, onBack }) => {
  const navigate = useAppStore((s) => s.navigate);
  const [editing, setEditing] = useState<PrepFlowItem>(initialFlow);
  const [schemas, setSchemas] = useState<string[]>([]);
  const [tables, setTables] = useState<string[]>([]);
  const [columns, setColumns] = useState<string[]>([]);
  const [compiledSql, setCompiledSql] = useState(initialFlow.compiledSql || '');
  const [previewResult, setPreviewResult] = useState<CompactQueryResult | null>(null);
  const [previewErr, setPreviewErr] = useState<string | null>(null);
  const [previewing, setPreviewing] = useState(false);
  const [saving, setSaving] = useState(false);
  const [stepModalOpen, setStepModalOpen] = useState(false);

  useEffect(() => {
    if (!editing.sourceCid) return;
    let dead = false;
    void httpWorkspaceBackend
      .listSchemas(editing.sourceCid, editing.sourceEngine as EngineType, editing.sourceCatalog)
      .then((list) => {
        if (!dead) setSchemas(list);
      })
      .catch(() => {
        if (!dead) setSchemas([]);
      });
    return () => {
      dead = true;
    };
  }, [editing.sourceCid, editing.sourceEngine, editing.sourceCatalog]);

  useEffect(() => {
    if (!editing.sourceCid || !editing.sourceSchema) {
      setTables([]);
      return;
    }
    let dead = false;
    void httpWorkspaceBackend
      .listTables(editing.sourceCid, editing.sourceEngine as EngineType, editing.sourceCatalog, editing.sourceSchema)
      .then((list) => {
        if (!dead) setTables(list);
      })
      .catch(() => {
        if (!dead) setTables([]);
      });
    return () => {
      dead = true;
    };
  }, [editing.sourceCid, editing.sourceEngine, editing.sourceCatalog, editing.sourceSchema]);

  useEffect(() => {
    if (!editing.sourceCid || !editing.sourceSchema || !editing.sourceTable) {
      setColumns([]);
      return;
    }
    let dead = false;
    void httpWorkspaceBackend
      .listColumns(
        editing.sourceCid,
        editing.sourceEngine as EngineType,
        editing.sourceCatalog,
        editing.sourceSchema,
        editing.sourceTable,
      )
      .then((list) => {
        if (!dead) setColumns(list.map((c) => c.name));
      })
      .catch(() => {
        if (!dead) setColumns([]);
      });
    return () => {
      dead = true;
    };
  }, [editing.sourceCid, editing.sourceEngine, editing.sourceCatalog, editing.sourceSchema, editing.sourceTable]);

  const runPreview = async () => {
    setPreviewing(true);
    setPreviewErr(null);
    try {
      const res = await engineeringApi.previewPrepFlow({
        sourceCid: editing.sourceCid,
        sourceEngine: editing.sourceEngine,
        sourceCatalog: editing.sourceCatalog,
        sourceSchema: editing.sourceSchema,
        sourceTable: editing.sourceTable,
        steps: editing.steps,
      });
      setCompiledSql(res.compiledSql);
      const exec = res.execution;
      if (exec.status === 'SUCCEEDED') {
        setPreviewResult({
          columns: (exec.columns as Array<{ name: string; type: string }>) ?? [],
          rows: (exec.rows as unknown[][]) ?? [],
          rowCount: Number(exec.rowCount ?? 0),
          durationMs: Number(exec.durationMs ?? 0),
          truncated: Boolean(exec.truncated),
        });
        toast.success('实时预览成功', `返回 ${exec.rowCount ?? 0} 行`);
      } else {
        setPreviewResult(null);
        setPreviewErr(String((exec.error as { message?: string } | undefined)?.message ?? '网关执行失败'));
      }
    } catch (err) {
      setPreviewErr(safeErrMsg(err));
    } finally {
      setPreviewing(false);
    }
  };

  const saveFlow = async () => {
    setSaving(true);
    try {
      const updated = await engineeringApi.updatePrepFlow(editing.id, {
        name: editing.name,
        description: editing.description,
        sourceCid: editing.sourceCid,
        sourceEngine: editing.sourceEngine,
        sourceCatalog: editing.sourceCatalog,
        sourceSchema: editing.sourceSchema,
        sourceTable: editing.sourceTable,
        steps: editing.steps,
      });
      setEditing(updated);
      setCompiledSql(updated.compiledSql);
      toast.success('数据准备流已保存');
    } catch (err) {
      toast.error('保存失败', safeErrMsg(err));
    } finally {
      setSaving(false);
    }
  };

  const promoteToJob = async () => {
    try {
      const sql = compiledSql || editing.compiledSql;
      await engineeringApi.createJob({
        name: `数据准备作业 · ${editing.name}`,
        description: `由可视化数据准备流 [${editing.name}] 转换生成`,
        scheduleCron: '0 7 * * *',
        tags: ['可视化数据准备'],
        tasks: [
          {
            name: editing.name,
            sql,
            cid: editing.sourceCid,
            engine: editing.sourceEngine,
            catalog: editing.sourceCatalog,
            schema: editing.sourceSchema,
            readOnly: true,
          },
        ],
      });
      toast.success('已生成定时作业', '正在跳转至作业调度中心');
      navigate('jobs');
    } catch (err) {
      toast.error('转换作业失败', safeErrMsg(err));
    }
  };

  const qr = toQueryResult(previewResult, compiledSql);

  return (
    <div className="db-page">
      <PageBackHeader
        title={`可视化数据准备 · ${editing.name}`}
        subtitle="低代码编排筛选、派生列、分组聚合与排序步骤，自动编译标准 CTE SQL 并实时预览网关数据。"
        onBack={onBack}
        actions={
          <>
            <Button
              icon="terminal"
              disabled={!compiledSql}
              onClick={() =>
                openSqlInEditor(editing.name, compiledSql, {
                  cid: editing.sourceCid,
                  engine: editing.sourceEngine,
                  catalog: editing.sourceCatalog,
                  schema: editing.sourceSchema,
                })
              }
            >
              在 SQL 编辑器打开
            </Button>
            <Button icon="nav-jobs" disabled={!compiledSql} onClick={() => void promoteToJob()}>
              转为定时作业
            </Button>
            <Button icon="save" loading={saving} onClick={() => void saveFlow()}>
              保存流程
            </Button>
            <Button variant="primary" icon="play" loading={previewing} onClick={() => void runPreview()}>
              编译并实时预览
            </Button>
          </>
        }
      />

      <div className="db-page__body">
        <div className="lh-split lh-split--wide-left">
          <div className="lh-pane">
            <div className="lh-pane__head">
              <span>1. 源表与转换步骤</span>
              <Button size="small" variant="primary" icon="plus" onClick={() => setStepModalOpen(true)}>
                添加步骤
              </Button>
            </div>
            <div className="lh-pane__body">
              <div className="db-form-stack" style={{ marginBottom: 14 }}>
                <Field label="数据源">
                  <DatasourcePicker
                    value={`${editing.sourceCid}::${editing.sourceCatalog}`}
                    onChange={(sel) =>
                      setEditing({
                        ...editing,
                        sourceCid: sel.cid,
                        sourceEngine: sel.engine,
                        sourceCatalog: sel.catalog,
                        sourceSchema: '',
                        sourceTable: '',
                      })
                    }
                  />
                </Field>
                <div className="db-form-grid">
                  <Field label="Schema / 库">
                    {schemas.length > 0 ? (
                      <Select
                        aria-label="源 Schema"
                        value={editing.sourceSchema}
                        options={[{ value: '', label: '请选择' }, ...schemas.map((s) => ({ value: s, label: s }))]}
                        onChange={(v) => setEditing({ ...editing, sourceSchema: v, sourceTable: '' })}
                      />
                    ) : (
                      <Input
                        value={editing.sourceSchema}
                        placeholder="如 tiny"
                        onChange={(e) => setEditing({ ...editing, sourceSchema: e.target.value })}
                      />
                    )}
                  </Field>
                  <Field label="源数据表">
                    {tables.length > 0 ? (
                      <Select
                        aria-label="源表"
                        value={editing.sourceTable}
                        options={[{ value: '', label: '请选择' }, ...tables.map((t) => ({ value: t, label: t }))]}
                        onChange={(v) => setEditing({ ...editing, sourceTable: v })}
                      />
                    ) : (
                      <Input
                        value={editing.sourceTable}
                        placeholder="如 orders"
                        onChange={(e) => setEditing({ ...editing, sourceTable: e.target.value })}
                      />
                    )}
                  </Field>
                </div>
                {columns.length > 0 ? (
                  <div className="muted" style={{ fontSize: 11.5 }}>
                    已探测字段（{columns.length} 列）：{columns.slice(0, 8).join(', ')}
                    {columns.length > 8 ? ' …' : ''}
                  </div>
                ) : null}
              </div>

              <div style={{ fontWeight: 600, fontSize: 12.5, marginBottom: 8 }}>
                转换流水线（共 {editing.steps?.length ?? 0} 步）
              </div>
              {(editing.steps ?? []).length === 0 ? (
                <div className="muted" style={{ fontSize: 12 }}>
                  尚未添加转换步骤，点击右上角「添加步骤」编排数据清洗与聚合。
                </div>
              ) : (
                (editing.steps ?? []).map((st: PrepStep, idx: number) => (
                  <div key={idx} className="lh-step-card">
                    <div>
                      <div className="row gap-1">
                        <Tag tone="accent">#{idx + 1}</Tag>
                        <strong style={{ fontSize: 12.5 }}>{PREP_STEP_LABELS[st.type]}</strong>
                      </div>
                      <div className="muted" style={{ fontSize: 12, marginTop: 4 }}>
                        {st.type === 'SELECT_COLS' && `字段：${(st.columns ?? []).join(', ')}`}
                        {st.type === 'FILTER' && `${st.column} ${st.operator} ${st.value ?? ''}`}
                        {st.type === 'DERIVE' && `${st.alias} = ${st.expression}`}
                        {st.type === 'AGGREGATE' &&
                          `分组: ${(st.groupBy ?? []).join(', ') || '全局'} · 指标: ${(st.metrics ?? []).map((m) => `${m.func}(${m.column}) AS ${m.alias}`).join(', ')}`}
                        {st.type === 'SORT' && `${st.column} ${st.direction}`}
                        {st.type === 'LIMIT' && `前 ${st.limit} 行`}
                      </div>
                    </div>
                    <Button
                      size="small"
                      variant="ghost"
                      icon="trash"
                      onClick={() => setEditing({ ...editing, steps: editing.steps.filter((_, i) => i !== idx) })}
                    />
                  </div>
                ))
              )}
            </div>
          </div>

          <div className="lh-pane">
            <div className="lh-pane__head">
              <span>2. 编译生成的标准 SQL 与实时数据预览</span>
              {previewResult ? (
                <span className="muted" style={{ fontSize: 12, fontWeight: 400 }}>
                  共 {formatNumber(previewResult.rowCount)} 行 · 耗时 {formatDuration(previewResult.durationMs ?? 0)}
                </span>
              ) : null}
            </div>
            <div className="lh-pane__body" style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
              <pre className="db-sqlblock">{compiledSql || '-- 点击「编译并实时预览」生成标准 CTE SQL 并拉取真实网关数据'}</pre>
              {previewErr ? (
                <Alert tone="error" title="实时预览失败">
                  {previewErr}
                </Alert>
              ) : null}
              {qr ? (
                <div style={{ flex: 1, minHeight: 280, border: '1px solid var(--db-border-base)', borderRadius: 4, overflow: 'hidden' }}>
                  <DataGrid
                    ariaLabel="数据准备预览结果"
                    columns={qr.columns}
                    rows={qr.rows}
                    formatCell={(v, col) => formatCell(v, (col.type ?? 'string') as ColumnType)}
                  />
                </div>
              ) : (
                <EmptyState
                  icon="play-circle"
                  title="等待实时预览"
                  description="点击右上角「编译并实时预览」，UQP 网关将直接执行上方只读 SQL 并返回真实结果集。"
                />
              )}
            </div>
          </div>
        </div>
      </div>

      <PrepStepModal
        open={stepModalOpen}
        columns={columns}
        onClose={() => setStepModalOpen(false)}
        onAdd={(step) => setEditing({ ...editing, steps: [...(editing.steps ?? []), step] })}
      />
    </div>
  );
};
