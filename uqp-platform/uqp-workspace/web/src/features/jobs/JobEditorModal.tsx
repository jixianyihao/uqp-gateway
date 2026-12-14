import { useState } from 'react';
import type { JobItem, JobTaskDef } from '../../api/lakehouse/engineering';
import { Button, Field, Input, Modal, Select, Switch, Tag, Textarea, toast } from '../../components';
import { DatasourcePicker, useDefaultDatasource } from '../../pages/lakehouse/shared';
import { jobDraft, newTask, saveJobDraft, switchTaskEngine, type JobDraft } from './jobDraft';

interface Props {
  job: JobItem | null;
  onClose: () => void;
  onSaved: () => void;
  onError: (error: unknown) => void;
}

export function JobEditorModal({ job, onClose, onSaved, onError }: Props) {
  const defaultDs = useDefaultDatasource();
  const [draft, setDraft] = useState(() => jobDraft(job, defaultDs));
  const [saving, setSaving] = useState(false);
  const { name, description, scheduleCron, tagsText, maxRetries, enabled, tasks } = draft;
  const canSave = !!name.trim() && tasks.length > 0;

  const change = (patch: Partial<JobDraft>) => setDraft((prev) => ({ ...prev, ...patch }));
  const changeTask = (index: number, patch: Partial<JobTaskDef>) => {
    change({ tasks: tasks.map((task, i) => i === index ? { ...task, ...patch } : task) });
  };

  const save = async () => {
    if (!canSave || saving) return;
    setSaving(true);
    try {
      await saveJobDraft(job?.id, draft);
      toast.success(job ? '已更新作业' : '已保存作业', name);
      onSaved();
    } catch (err) {
      onError(err);
    } finally {
      setSaving(false);
    }
  };

  return (
    <Modal
      open
      onClose={onClose}
      title={job ? '编辑作业' : '新建多任务 SQL 作业'}
      width={720}
      footer={
        <>
          <Button onClick={onClose}>取消</Button>
          <Button variant="primary" loading={saving} disabled={!canSave} onClick={() => void save()}>
            保存作业
          </Button>
        </>
      }
    >
      <div className="db-form-stack">
        <div className="db-form-grid">
          <Field label="作业名称" required>
            <Input value={name} placeholder="例如：每日经营指标汇总流水线" onChange={(e) => change({ name: e.target.value })} />
          </Field>
          <Field label="Cron 调度计划（东八区）">
            <Input value={scheduleCron} placeholder="0 8 * * *" onChange={(e) => change({ scheduleCron: e.target.value })} />
          </Field>
        </div>
        <Field label="作业说明">
          <Input value={description} placeholder="说明该作业的下游依赖与数据产出" onChange={(e) => change({ description: e.target.value })} />
        </Field>
        <div className="db-form-grid">
          <Field label="标签（逗号分隔）">
            <Input value={tagsText} onChange={(e) => change({ tagsText: e.target.value })} />
          </Field>
          <Field label="单任务最大重试次数">
            <Input type="number" value={maxRetries} onChange={(e) => change({ maxRetries: e.target.value })} />
          </Field>
        </div>
        <Switch checked={enabled} onChange={(next) => change({ enabled: next })} label="启用该作业" />

        <div className="row" style={{ justifyContent: 'space-between', marginTop: 6 }}>
          <strong>SQL 任务节点列表（顺序执行）</strong>
          <Button
            size="small"
            icon="plus"
            onClick={() => change({ tasks: [...tasks, newTask(defaultDs, tasks.length + 1)] })}
          >
            添加任务节点
          </Button>
        </div>

        {tasks.map((task, idx) => (
          <div key={idx} className="lh-step-card" style={{ flexDirection: 'column', alignItems: 'stretch' }}>
            <div className="row gap-2" style={{ flexWrap: 'wrap' }}>
              <Tag tone="accent">#{idx + 1}</Tag>
              <div style={{ flex: 1, minWidth: 160 }}>
                <Input
                  value={task.name}
                  placeholder="任务名称"
                  onChange={(e) => changeTask(idx, { name: e.target.value })}
                />
              </div>
              <div style={{ width: 170 }}>
                <Select
                  aria-label="执行引擎通道"
                  value={task.engine === 'SPARK' ? 'SPARK' : 'TRINO'}
                  options={[
                    { value: 'TRINO', label: 'Trino 分析（网关）' },
                    { value: 'SPARK', label: 'Spark ETL' },
                  ]}
                  onChange={(engine) => changeTask(idx, switchTaskEngine(task, engine))}
                />
              </div>
              {task.engine === 'SPARK' ? (
                <div style={{ width: 140 }}>
                  <Input
                    value={task.schema ?? 'default'}
                    placeholder="Spark Schema"
                    onChange={(e) => changeTask(idx, { schema: e.target.value })}
                  />
                </div>
              ) : (
                <div style={{ width: 230 }}>
                  <DatasourcePicker
                    value={`${task.cid}::${task.catalog ?? ''}`}
                    onChange={(sel) => changeTask(idx, { cid: sel.cid, engine: 'TRINO', catalog: sel.catalog })}
                  />
                </div>
              )}
              <Button
                size="small"
                variant="ghost"
                icon="trash"
                disabled={tasks.length <= 1}
                onClick={() => change({ tasks: tasks.filter((_, i) => i !== idx) })}
              />
            </div>
            <Textarea
              value={task.sql}
              style={{ fontFamily: 'var(--db-mono)', minHeight: 72, marginTop: 6 }}
              onChange={(e) => changeTask(idx, { sql: e.target.value })}
            />
          </div>
        ))}
      </div>
    </Modal>
  );
}
