import { engineeringApi, type JobItem, type JobTaskDef } from '../../api/lakehouse/engineering';
import type { DatasourceSelection } from '../../pages/lakehouse/shared';

type EditableJob = Pick<JobItem, 'name' | 'description' | 'scheduleCron' | 'enabled' | 'maxRetries' | 'tags' | 'tasks'>;
export type JobDraft = Omit<EditableJob, 'tags' | 'maxRetries'> & { tagsText: string; maxRetries: string };

export function newTask(ds: DatasourceSelection, number: number): JobTaskDef {
  return {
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
      name: job.name,
      description: job.description,
      scheduleCron: job.scheduleCron,
      enabled: job.enabled,
      maxRetries: String(job.maxRetries),
      tagsText: (job.tags ?? []).join(','),
      tasks: job.tasks.map((task) => ({ ...task })),
    };
  }
  return {
    name: '',
    description: '',
    scheduleCron: '0 8 * * *',
    enabled: true,
    maxRetries: '1',
    tagsText: '数仓调度',
    tasks: [{
      ...newTask(ds, 1),
      name: '步骤 1：订单日汇总校验',
      sql: 'SELECT orderpriority, COUNT(*) AS cnt, ROUND(SUM(totalprice), 2) AS total_amount FROM tpch.tiny.orders GROUP BY orderpriority',
    }],
  };
}

export function switchTaskEngine(task: JobTaskDef, engine: string): JobTaskDef {
  return {
    ...task,
    engine,
    schema: engine === 'SPARK' ? task.schema || 'default' : task.schema,
    sql: engine === 'SPARK' && task.sql.includes('tpch.tiny.')
      ? 'SELECT region, COUNT(*) AS cnt, ROUND(SUM(revenue), 2) AS total_rev FROM default.spark_sales GROUP BY region'
      : task.sql,
  };
}

export function saveJobDraft(id: string | undefined, draft: JobDraft) {
  const body = {
    name: draft.name.trim(),
    description: draft.description.trim(),
    scheduleCron: draft.scheduleCron.trim(),
    timezone: 'Asia/Shanghai',
    enabled: draft.enabled,
    maxRetries: Number(draft.maxRetries) || 0,
    tags: draft.tagsText.split(/[,，]/).map((tag) => tag.trim()).filter(Boolean),
    tasks: draft.tasks,
  };
  return id ? engineeringApi.updateJob(id, body) : engineeringApi.createJob(body);
}
