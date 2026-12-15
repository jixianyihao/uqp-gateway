import { engineeringApi, type JobItem, type JobTaskDef } from '../../api/lakehouse/engineering';
import type { DatasourceSelection } from '../../pages/lakehouse/shared';
import { scheduleError } from '../scheduling/cron';
import { inspectTaskGraph } from './jobGraph';
import { businessDateError } from './jobBusinessDate';

type EditableJob = Pick<JobItem,
  'name' | 'description' | 'scheduleCron' | 'timezone' | 'enabled' | 'maxRetries' | 'timeoutSec' | 'tags' | 'tasks' | 'updatedAt'>;
// A historical job can contain both queryId and inline SQL. Keep its mode stable while the user retypes the SQL.
type DraftTask = JobTaskDef & { inlineQuery?: boolean };
export type JobDraft = Omit<EditableJob, 'tags' | 'maxRetries' | 'timeoutSec' | 'tasks' | 'updatedAt'> & {
  expectedUpdatedAt?: string;
  tagsText: string;
  maxRetries: string;
  timeoutSec: string;
  tasks: DraftTask[];
};

export function newTask(ds: DatasourceSelection, number: number, businessDateOffsetDays?: number): JobTaskDef {
  return {
    ...(businessDateOffsetDays === undefined ? {} : { businessDateOffsetDays }),
    name: `步骤 ${number}`,
    sql: 'SELECT 1 AS ok',
    cid: ds.cid,
    engine: ds.engine,
    catalog: ds.catalog,
    schema: '',
    readOnly: true,
  };
}

export function jobDraft(job: EditableJob | null, ds: DatasourceSelection): JobDraft {
  if (job) {
    return {
      expectedUpdatedAt: job.updatedAt,
      name: job.name,
      description: job.description,
      scheduleCron: job.scheduleCron ?? '',
      timezone: job.timezone || 'Asia/Shanghai',
      enabled: job.enabled,
      maxRetries: String(job.maxRetries ?? 0),
      timeoutSec: String(job.timeoutSec ?? 300),
      tagsText: (job.tags ?? []).join(','),
      tasks: job.tasks.map((task) => task.queryId?.trim() && task.sql?.trim()
        ? { ...task, inlineQuery: true }
        : { ...task }),
    };
  }
  return {
    name: '',
    description: '',
    scheduleCron: '0 8 * * *',
    timezone: 'Asia/Shanghai',
    enabled: true,
    maxRetries: '1',
    timeoutSec: '300',
    tagsText: '',
    tasks: [newTask(ds, 1)],
  };
}

export function isQueryReference(task: DraftTask) {
  return Boolean(task.queryId?.trim() && !task.inlineQuery && !task.sql?.trim());
}

export function editTask(task: DraftTask, patch: Partial<JobTaskDef>): DraftTask {
  if (isQueryReference(task)) return { ...task, name: patch.name ?? task.name };
  return { ...task, ...patch };
}

export function switchTaskEngine(task: DraftTask, engine: string): DraftTask {
  return editTask(task, { engine });
}

function inRange(value: string, min: number, max: number) {
  return /^\d+$/.test(value) && Number(value) >= min && Number(value) <= max;
}

export function jobDraftErrors(draft: JobDraft, graph = inspectTaskGraph(draft.tasks)) {
  // JobTaskPreflight resolves blank SQL and the engine from a bound query.
  const missingSql = draft.tasks.findIndex((task) => !task.sql?.trim() && !isQueryReference(task));
  return {
    name: draft.name.trim() ? null : '请填写作业名称',
    schedule: scheduleError(draft.scheduleCron, draft.timezone, true),
    maxRetries: inRange(draft.maxRetries, 0, 5) ? null : '重试次数须为 0 到 5 的整数',
    timeoutSec: inRange(draft.timeoutSec, 10, 3600) ? null : '超时秒数须为 10 到 3600 的整数',
    businessDate: businessDateError(draft.tasks),
    tasks: !draft.tasks.length ? '请至少添加一个任务节点'
      : graph.kind === 'invalid' ? graph.error
      : missingSql >= 0 ? `请填写第 ${missingSql + 1} 个任务节点的 SQL` : null,
  };
}

export async function saveJobDraft(id: string | undefined, draft: JobDraft) {
  const error = Object.values(jobDraftErrors(draft)).find(Boolean);
  if (error) throw new Error(error);
  const body = {
    ...(id ? { expectedUpdatedAt: draft.expectedUpdatedAt } : {}),
    name: draft.name.trim(),
    description: draft.description.trim(),
    scheduleCron: draft.scheduleCron.trim(),
    timezone: draft.timezone,
    enabled: draft.enabled,
    maxRetries: Number(draft.maxRetries),
    timeoutSec: Number(draft.timeoutSec),
    tags: draft.tagsText.split(/[,，]/).map((tag) => tag.trim()).filter(Boolean),
    tasks: draft.tasks.map(({ inlineQuery: _inlineQuery, ...task }) => task),
  };
  return id ? engineeringApi.updateJob(id, body) : engineeringApi.createJob(body);
}
