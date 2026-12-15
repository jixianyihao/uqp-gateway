import { useState } from 'react';
import type { JobItem, JobTaskDef } from '../../api/lakehouse/engineering';
import type { DatasourceEntry } from '../../api/WorkspaceBackend';
import { Button, Field, Input, Modal, Select, Switch, Tag, Textarea, toast } from '../../components';
import { useAppStore } from '../../store/appStore';
import { prepQualityActions } from '../../pages/lakehouse/prepStages';
import { ScheduleFields } from '../scheduling/ScheduleFields';
import { JobBusinessDateFields } from './JobBusinessDateFields';
import { setBusinessDate } from './jobBusinessDate';
import { JobDependencyFields, JobDependencyMap } from './JobDependencies';
import { inspectTaskGraph, linkSequentialTasks, nextTaskKey } from './jobGraph';
import { editTask, isQualityGraph, isQueryReference, jobDraft, jobDraftErrors, newTask, saveJobDraft, switchTaskEngine, type JobDraft } from './jobDraft';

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
  const [selected, setSelected] = useState(0);
  const [pendingKey, setPendingKey] = useState<string | null>(null);
  const { name, description, scheduleCron, timezone, tagsText, maxRetries, timeoutSec, enabled, tasks } = draft;
  const graph = inspectTaskGraph(tasks);
  const controlled = isQualityGraph(tasks);
  const errors = jobDraftErrors(draft, graph);
  const locked = saving || pendingKey !== null || graph.kind === 'invalid';
  const canSave = !locked && !Object.values(errors).some(Boolean);

  const change = (patch: Partial<JobDraft>) => setDraft((prev) => ({ ...prev, ...patch }));
  const changeTask = (index: number, patch: Partial<JobTaskDef>) => {
    change({ tasks: tasks.map((task, i) => i === index ? editTask(task, patch, controlled) : task) });
  };
  const appendTask = (downstream = false) => {
    const task = newTask(defaultDs, tasks.length + 1, tasks[0]?.businessDateOffsetDays);
    if (graph.kind === 'graph') {
      task.taskKey = nextTaskKey(tasks);
      task.dependsOn = downstream ? [graph.nodes[selected].key] : [];
      setSelected(tasks.length);
    }
    change({ tasks: [...tasks, task] });
  };
  const canDelete = (index: number) => !locked && tasks.length > 1
    && (graph.kind !== 'graph' || graph.nodes[index].children.length === 0);
  const removeTask = (index: number) => {
    if (!canDelete(index)) return;
    setSelected(Math.max(0, index - 1));
    change({ tasks: tasks.filter((_, i) => i !== index) });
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
        {!controlled && <JobBusinessDateFields tasks={tasks} timezone={timezone} disabled={saving} error={errors.businessDate}
          onChange={(offset) => change({ tasks: setBusinessDate(tasks, offset) })} />}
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

        <div className="row gap-2" style={{ flexWrap: 'wrap', marginTop: 6 }}>
          <strong style={{ marginRight: 'auto' }}>
            SQL 任务 · {graph.kind === 'sequence' ? '顺序执行' : '依赖编排'}（{tasks.length}）
          </strong>
          {controlled ? <Tag tone="accent">数据准备 · 规则绑定</Tag> : graph.kind === 'sequence' && (
            <Button size="small" disabled={saving || tasks.length === 0}
              title="按当前执行顺序连接节点，随后可调整上游"
              onClick={() => {
                setSelected(tasks.length - 1);
                change({ tasks: linkSequentialTasks(tasks) });
              }}>
              按依赖编排
            </Button>
          )}
          {!controlled && <Button size="small" icon="plus" disabled={locked} onClick={() => appendTask()}>
            {graph.kind === 'graph' ? '添加起点' : '添加任务节点'}
          </Button>}
          {!controlled && graph.kind === 'graph' && (
            <Button size="small" icon="plus" disabled={locked} onClick={() => appendTask(true)}>添加下游</Button>
          )}
        </div>

        {graph.kind === 'graph' && (
          <>
            <div className="db-field__hint">
              {controlled && !errors.tasks
                ? <>绑定流程 <code>{tasks[0]?.qualitySource?.flowId}</code>。点击节点核对 SQL 或修改任务名称。
                  如需调整数据源、规则、SQL 或依赖，请回到数据准备修改流程并重新生成作业。</>
                : !controlled && '点击节点编辑任务。只有所选上游全部成功，该任务才会执行。添加下游时会自动连接当前节点。'}
            </div>
            <JobDependencyMap tasks={tasks} graph={graph} selected={selected} disabled={locked} select={setSelected} />
          </>
        )}
        {errors.tasks && <div role="alert" className="db-field__error">{errors.tasks}</div>}
        {tasks.map((task, idx) => (graph.kind !== 'graph' || idx === selected) && (
          <div key={idx} className="lh-step-card" style={{ flexDirection: 'column', alignItems: 'stretch' }}>
            <div className="row gap-2" style={{ flexWrap: 'wrap' }}>
              <Tag tone="accent">#{idx + 1}</Tag>
              <div style={{ flex: 1, minWidth: 160 }}>
                <Input
                  aria-label={`第 ${idx + 1} 个任务的名称`}
                  value={task.name}
                  placeholder="任务名称"
                  onChange={(e) => changeTask(idx, { name: e.target.value })}
                />
              </div>
              {!controlled && <TaskRuntime task={task} sources={trinoSources} onChange={(patch) => changeTask(idx, patch)} />}
              {!controlled && <Button
                size="small"
                variant="ghost"
                icon="trash"
                aria-label={`删除第 ${idx + 1} 个任务`}
                disabled={!canDelete(idx)}
                onClick={() => removeTask(idx)}
              />}
            </div>
            {!controlled && graph.kind === 'graph' && (
              <JobDependencyFields tasks={tasks} graph={graph} selected={selected} disabled={saving}
                pendingKey={pendingKey} setPendingKey={setPendingKey} onChange={(tasks) => change({ tasks })} />
            )}
            {controlled ? (
              !errors.tasks && <div className="col gap-1" style={{ overflowWrap: 'anywhere' }}>
                <div>
                  {task.qualitySource
                    ? <>质量规则 <code>{task.qualitySource.ruleKey}</code> · {prepQualityActions[task.qualitySource.policy]}</>
                    : '流程结果'}
                  {' · '}{task.dependsOn?.length ? '上游 ' + task.dependsOn.join('、') : '起点'}
                </div>
                <div className="db-field__hint">只读 · {task.engine} · 数据源 {task.cid} · {[task.catalog, task.schema].filter(Boolean).join('.')}</div>
                <pre className="db-sqlblock" tabIndex={0} aria-label={`第 ${idx + 1} 个任务的只读 SQL`}><code>{task.sql}</code></pre>
              </div>
            ) : isQueryReference(task) ? (
              <div className="db-field__hint">
                SQL 和引擎来自已保存查询 {task.queryId}。如需改动 SQL 请编辑原查询。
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
