import { useState } from 'react';
import type { JobItem, JobTaskDef } from '../../api/lakehouse/engineering';
import type { DatasourceEntry } from '../../api/WorkspaceBackend';
import { Button, Field, Input, Modal, Select, Switch, Tag, Textarea, toast } from '../../components';
import { useAppStore } from '../../store/appStore';
import { ScheduleFields } from '../scheduling/ScheduleFields';
import { editTask, isQueryReference, jobDraft, jobDraftErrors, newTask, saveJobDraft, switchTaskEngine, type JobDraft } from './jobDraft';

interface Props {
  job: JobItem | null;
  onClose: () => void;
  onSaved: () => void;
  onError: (error: unknown) => void;
}

function TaskRuntime({ task, sources, onChange }: {
  task: JobTaskDef;
  sources: DatasourceEntry[];
  onChange: (patch: Partial<JobTaskDef>) => void;
}) {
  if (isQueryReference(task)) {
    return <Tag>已保存查询引用</Tag>;
  }
  const source = sources.findIndex((ds) => ds.cid === task.cid && ds.catalog === (task.catalog ?? ''));
  return (
    <>
      <div style={{ width: 170 }}>
        <Select
          aria-label="执行引擎通道"
          value={task.engine || 'TRINO'}
          options={[
            { value: 'TRINO', label: 'Trino 分析（网关）' },
            { value: 'SPARK', label: 'Spark ETL' },
          ]}
          onChange={(engine) => onChange(switchTaskEngine(task, engine))}
        />
      </div>
      {task.engine === 'SPARK' ? (
        <div style={{ width: 140 }}>
          <Input
            aria-label="Spark Schema"
            value={task.schema ?? ''}
            placeholder="Spark Schema"
            onChange={(e) => onChange({ schema: e.target.value })}
          />
        </div>
      ) : (
        <div style={{ width: 230 }}>
          <Select
            aria-label="选择数据源"
            value={source >= 0 ? String(source) : ''}
            placeholder={task.cid ? `原数据源 ${task.cid} · ${task.catalog ?? ''}` : '未指定数据源'}
            options={sources.map((ds, i) => ({ value: String(i), label: `${ds.name} (${ds.catalog})` }))}
            onChange={(value) => {
              const ds = sources[Number(value)];
              onChange({ cid: ds.cid, engine: ds.engine, catalog: ds.catalog });
            }}
          />
        </div>
      )}
    </>
  );
}

export function JobEditorModal({ job, onClose, onSaved, onError }: Props) {
  const datasources = useAppStore((state) => state.datasources);
  const defaultDs = datasources.find((ds) => ds.engine === 'TRINO' || ds.engine === 'SPARK')
    ?? { cid: '', catalog: '', engine: 'TRINO' };
  const trinoSources = datasources.filter((ds) => ds.engine === 'TRINO');
  const [draft, setDraft] = useState(() => jobDraft(job, defaultDs));
  const [saving, setSaving] = useState(false);
  const { name, description, scheduleCron, timezone, tagsText, maxRetries, timeoutSec, enabled, tasks } = draft;
  const errors = jobDraftErrors(draft);
  const canSave = !Object.values(errors).some(Boolean);

  const change = (patch: Partial<JobDraft>) => setDraft((prev) => ({ ...prev, ...patch }));
  const changeTask = (index: number, patch: Partial<JobTaskDef>) => {
    change({ tasks: tasks.map((task, i) => i === index ? editTask(task, patch) : task) });
  };

  const save = async () => {
    if (!canSave || saving) return;
    setSaving(true);
    try {
      await saveJobDraft(job?.id, draft);
      toast.success('已保存作业定义', `${name.trim()} · 本次保存不会更新 Airflow`);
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
          <Field label="作业名称" required error={name || job ? errors.name : null}>
            <Input aria-label="作业名称" value={name} placeholder="折叠屏指纹解锁率日报" onChange={(e) => change({ name: e.target.value })} />
          </Field>
          <Field label="标签（逗号分隔）">
            <Input aria-label="标签" placeholder="终端维测，指纹解锁" value={tagsText} onChange={(e) => change({ tagsText: e.target.value })} />
          </Field>
        </div>
        <Field label="作业说明">
          <Input value={description} placeholder="说明该作业的下游依赖与数据产出" onChange={(e) => change({ description: e.target.value })} />
        </Field>
        <ScheduleFields
          cron={scheduleCron}
          timezone={timezone}
          allowManual
          disabled={saving}
          onChange={(cron, zone) => change({ scheduleCron: cron, timezone: zone })}
        />
        <div className="db-field__hint">
          保存只更新 Workspace 作业定义。要让计划在 Airflow 生效，需另行提交发布，审核通过后由调度器加载。
        </div>
        <div className="db-form-grid">
          <Field label="单任务最大重试次数" error={errors.maxRetries} hint="0 到 5 次，0 表示不重试">
            <Input aria-label="单任务最大重试次数" type="number" min={0} max={5} step={1} required
              value={maxRetries} onChange={(e) => change({ maxRetries: e.target.value })} />
          </Field>
          <Field label="超时设置（秒）" error={errors.timeoutSec} hint="10 到 3600 秒">
            <Input aria-label="超时设置（秒）" type="number" min={10} max={3600} step={1} required
              value={timeoutSec} onChange={(e) => change({ timeoutSec: e.target.value })} />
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

        {errors.tasks && <div role="alert" className="db-field__error">{errors.tasks}</div>}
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
              <TaskRuntime task={task} sources={trinoSources} onChange={(patch) => changeTask(idx, patch)} />
              <Button
                size="small"
                variant="ghost"
                icon="trash"
                disabled={tasks.length <= 1}
                onClick={() => change({ tasks: tasks.filter((_, i) => i !== idx) })}
              />
            </div>
            {isQueryReference(task) ? (
              <div className="db-field__hint">
                引用查询 {task.queryId} 的 SQL 和引擎。此处只能修改节点名称，如需改动 SQL 请编辑原查询。
              </div>
            ) : (
              <>
                {task.queryId?.trim() && (
                  <div className="db-field__hint">保留查询 {task.queryId} 的绑定，执行本节点填写的 SQL。</div>
                )}
                <Textarea
                  aria-label={`第 ${idx + 1} 个任务的 SQL`}
                  value={task.sql ?? ''}
                  placeholder="填写 SQL"
                  style={{ fontFamily: 'var(--db-mono)', minHeight: 72, marginTop: 6 }}
                  onChange={(e) => changeTask(idx, { sql: e.target.value })}
                />
              </>
            )}
          </div>
        ))}
      </div>
    </Modal>
  );
}
