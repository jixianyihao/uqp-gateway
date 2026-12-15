import React, { useEffect, useState } from 'react';
import { httpWorkspaceBackend } from '../../api/httpBackend';
import { engineeringApi, type PrepFlowItem } from '../../api/lakehouse/engineering';
import { Button, Field, Input, Select, Tag, toast } from '../../components';
import { useAppStore } from '../../store/appStore';
import type { EngineType } from '../../store/types';
import { PREP_STEP_LABELS, PrepStepModal } from './PrepStepModal';
import { PrepInspector } from './PrepInspector';
import { prepQualityActions, qualityStageErrors, stageColumns, stageDefinition, stepSummary } from './prepStages';
import { PageBackHeader, safeErrMsg } from './shared';
import './prep.css';

export interface PrepWorkbenchProps {
  initialFlow: PrepFlowItem;
  onBack: () => void;
}

function recipeKey(flow: PrepFlowItem) {
  return JSON.stringify(stageDefinition(flow));
}

export const PrepWorkbench: React.FC<PrepWorkbenchProps> = ({ initialFlow, onBack }) => {
  const sources = useAppStore((s) => s.datasources);
  const [editing, setEditing] = useState(initialFlow);
  const [savedKey, setSavedKey] = useState(() => recipeKey(initialFlow));
  const [schemas, setSchemas] = useState<string[]>([]);
  const [tables, setTables] = useState<string[]>([]);
  const [columns, setColumns] = useState<string[]>([]);
  const [saving, setSaving] = useState(false);
  const [editor, setEditor] = useState<{ index: number; quality?: boolean } | null>(null);
  const [selected, setSelected] = useState(initialFlow.steps.length);
  const key = recipeKey(editing);
  const editable = editing.canEdit === true;
  const dirty = savedKey !== key;
  const sourceIndex = sources.findIndex(
    (d) =>
      d.cid === editing.sourceCid &&
      d.catalog === editing.sourceCatalog &&
      d.engine.toUpperCase() === editing.sourceEngine.toUpperCase(),
  );
  const connected = sourceIndex !== -1;
  const ready = connected && Boolean(editing.sourceSchema.trim() && editing.sourceTable.trim());
  const ruleCount = editing.steps.filter((step) => step.type === 'QUALITY').length;
  const supportsQuality = ['TRINO', 'SPARK'].includes(editing.sourceEngine.toUpperCase());
  const issues = qualityStageErrors(columns, editing.steps);
  const invalidQuality = issues.size > 0 || (!supportsQuality && ruleCount > 0);
  const update = (changes: Partial<PrepFlowItem>, stage = 0) => {
    setEditor(null);
    setEditing({ ...editing, ...changes });
    setSelected(stage);
  };

  useEffect(() => {
    setSchemas([]);
    if (!connected) return;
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
  }, [connected, editing.sourceCid, editing.sourceEngine, editing.sourceCatalog]);

  useEffect(() => {
    setTables([]);
    if (!connected || !editing.sourceSchema) {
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
  }, [connected, editing.sourceCid, editing.sourceEngine, editing.sourceCatalog, editing.sourceSchema]);

  useEffect(() => {
    setColumns([]);
    if (!connected || !editing.sourceSchema || !editing.sourceTable) {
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
  }, [
    connected,
    editing.sourceCid,
    editing.sourceEngine,
    editing.sourceCatalog,
    editing.sourceSchema,
    editing.sourceTable,
  ]);

  const saveFlow = async () => {
    if (saving || !editable || !ready || invalidQuality) return;
    setSaving(true);
    try {
      const updated = await engineeringApi.updatePrepFlow(editing.id, stageDefinition(editing));
      setSavedKey(recipeKey(updated));
      setEditing((current) => (recipeKey(current) === key ? updated : current));
      toast.success('数据准备流已保存');
    } catch (err) {
      toast.error('保存失败', safeErrMsg(err));
    } finally {
      setSaving(false);
    }
  };

  const move = (i: number, to: number) => {
    const steps = [...editing.steps];
    steps.splice(to, 0, ...steps.splice(i, 1));
    update({ steps }, to + 1);
  };
  const sourceLabel = [editing.sourceCatalog, editing.sourceSchema, editing.sourceTable].filter(Boolean).join('.');
  return (
    <div className="db-page">
      <PageBackHeader
        title={editing.name}
        subtitle={`数据准备  /  ${editing.sourceEngine}  /  ${sourceLabel || '待选择源表'}`}
        onBack={() => {
          if (!dirty || window.confirm('当前流程还有未保存的更改，确定放弃并返回吗？')) onBack();
        }}
        actions={
          !editable ? (
            <Tag>仅查看</Tag>
          ) : (
            <>
              <span className="muted">{dirty ? '流程有未保存的更改' : '已保存'}</span>
              <Button
                icon="save"
                loading={saving}
                disabled={saving || !dirty || !ready || invalidQuality}
                onClick={() => void saveFlow()}
              >
                保存流程
              </Button>
            </>
          )
        }
      />
      <div className="db-page__body">
        <div className="lh-split lh-split--wide-left prep-layout">
          <section className="lh-pane">
            <div className="lh-pane__head prep-row">
              <span>转换流程 · {editing.steps.length} 步</span>
              {editable && (
                <div className="row gap-1">
                  {supportsQuality && (
                    <Button size="small" disabled={!ready || ruleCount >= 8}
                      onClick={() => setEditor({ index: editing.steps.length, quality: true })}>
                      质量规则 {ruleCount}/8
                    </Button>
                  )}
                  <Button size="small" icon="plus" disabled={!ready} onClick={() => setEditor({ index: editing.steps.length })}>
                    添加步骤
                  </Button>
                </div>
              )}
            </div>
            <div className="lh-pane__body">
              <div className="db-form-stack">
                <Field label="数据源">
                  <Select
                    disabled={!editable}
                    aria-label="选择数据源"
                    value={String(sourceIndex)}
                    options={[
                      ...(!connected
                        ? [{ value: '-1', label: editing.sourceCid ? '原数据源不可用，请重新选择' : '请选择数据源' }]
                        : []),
                      ...sources.map((d, i) => ({ value: String(i), label: `[${d.engine}] ${d.name} · ${d.catalog}` })),
                    ]}
                    onChange={(value) => {
                      const d = sources[Number(value)];
                      if (d)
                        update({
                          sourceCid: d.cid,
                          sourceEngine: d.engine,
                          sourceCatalog: d.catalog,
                          sourceSchema: '',
                          sourceTable: '',
                        });
                    }}
                  />
                </Field>
                <div className="db-form-grid">
                  <Field label="Schema / 库">
                    {schemas.length > 0 ? (
                      <Select
                        disabled={!editable}
                        aria-label="源 Schema"
                        value={editing.sourceSchema}
                        options={[
                          { value: '', label: '请选择' },
                          ...Array.from(new Set([...schemas, editing.sourceSchema]))
                            .filter(Boolean)
                            .map((v) => ({ value: v, label: v })),
                        ]}
                        onChange={(sourceSchema) => update({ sourceSchema, sourceTable: '' })}
                      />
                    ) : (
                      <Input
                        aria-label="源 Schema"
                        disabled={!editable || !connected}
                        value={editing.sourceSchema}
                        placeholder="terminal_ops"
                        onChange={(e) => update({ sourceSchema: e.target.value, sourceTable: '' })}
                      />
                    )}
                  </Field>
                  <Field label="源数据表">
                    {tables.length > 0 ? (
                      <Select
                        disabled={!editable}
                        aria-label="源表"
                        value={editing.sourceTable}
                        options={[
                          { value: '', label: '请选择' },
                          ...Array.from(new Set([...tables, editing.sourceTable]))
                            .filter(Boolean)
                            .map((v) => ({ value: v, label: v })),
                        ]}
                        onChange={(sourceTable) => update({ sourceTable })}
                      />
                    ) : (
                      <Input
                        aria-label="源表"
                        disabled={!editable || !connected || !editing.sourceSchema}
                        value={editing.sourceTable}
                        placeholder="fold_fingerprint"
                        onChange={(e) => update({ sourceTable: e.target.value })}
                      />
                    )}
                  </Field>
                </div>
              </div>
              {ruleCount > 0 && !supportsQuality && (
                <p role="alert" className="db-field__error">质量规则仅支持 Trino 和 Spark，请切换数据源或移除规则。</p>
              )}
              <ol className="prep-track">
                <li aria-current={selected === 0 ? 'step' : undefined}>
                  <button className="prep-node" onClick={() => setSelected(0)}>
                    <strong>源表</strong>
                    <span>
                      {sourceLabel || '选择需要分析的源表'} {columns.length > 0 && ` · ${columns.length} 列`}
                    </span>
                  </button>
                </li>
                {editing.steps.map((step, i) => (
                  <li key={step.id || i} aria-current={selected === i + 1 ? 'step' : undefined}>
                    <button className="prep-node" onClick={() => setSelected(i + 1)}>
                      <strong>
                        {i + 1} · {PREP_STEP_LABELS[step.type]}{' '}
                        {step.type === 'LIMIT' && <Tag tone="warning">限制行数</Tag>}
                        {step.type === 'QUALITY' && step.action && (
                          <Tag tone={step.action === 'FAIL' ? 'danger' : step.action === 'DROP' ? 'warning' : 'teal'}>
                            {prepQualityActions[step.action]}
                          </Tag>
                        )}
                      </strong>
                      <span>{stepSummary(step)}</span>
                      {issues.has(i) && <span className="prep-quality-error">{issues.get(i)}</span>}
                    </button>
                    {editable && selected === i + 1 && (
                      <div className="row gap-1 prep-actions">
                        <Button size="small" variant="ghost" icon="edit" onClick={() => setEditor({ index: i })}>
                          编辑
                        </Button>
                        <Button
                          size="small"
                          variant="ghost"
                          icon="arrow-up"
                          aria-label="上移步骤"
                          disabled={i === 0}
                          onClick={() => move(i, i - 1)}
                        />
                        <Button
                          size="small"
                          variant="ghost"
                          icon="arrow-down"
                          aria-label="下移步骤"
                          disabled={i === editing.steps.length - 1}
                          onClick={() => move(i, i + 1)}
                        />
                        <Button
                          size="small"
                          variant="ghost"
                          icon="trash"
                          aria-label="移除步骤"
                          onClick={() => update({ steps: editing.steps.filter((_, idx) => idx !== i) }, i)}
                        />
                      </div>
                    )}
                  </li>
                ))}
              </ol>
              {editing.steps.length === 0 && <p className="muted">添加筛选、质量规则、分组聚合或派生列，逐步检查转换结果。</p>}
            </div>
          </section>
          <PrepInspector
            key={key + String(connected) + String(editable)}
            flow={editing}
            ready={ready}
            saved={!dirty && !saving && !invalidQuality}
            selected={selected}
            onSelect={setSelected}
          />
        </div>
      </div>
      {editable && editor && (
        <PrepStepModal
          key={editor.index}
          open
          initialStep={editing.steps[editor.index]}
          defaultType={editor.quality ? 'QUALITY' : undefined}
          otherSteps={editing.steps.filter((_, i) => i !== editor.index)}
          supportsQuality={supportsQuality}
          columns={stageColumns(columns, editing.steps.slice(0, editor.index))}
          onClose={() => setEditor(null)}
          onAdd={(step) => {
            const steps = [...editing.steps];
            steps[editor.index] = step;
            update({ steps }, editor.index + 1);
          }}
        />
      )}
    </div>
  );
};
