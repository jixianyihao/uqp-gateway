import type { PrepFlowItem } from '../../api/lakehouse/engineering';
import { jobDraft, saveJobDraft, type JobDraft } from '../../features/jobs/jobDraft';

export function prepJobDraft(flow: PrepFlowItem, sql: string): JobDraft {
  const source = {
    cid: flow.sourceCid.trim(),
    engine: flow.sourceEngine.trim().toUpperCase(),
    catalog: flow.sourceCatalog.trim(),
    schema: flow.sourceSchema.trim(),
  };
  const name = flow.name.trim() || flow.sourceTable.trim();
  return {
    ...jobDraft(null, source),
    name: `数据准备作业 · ${name}`.slice(0, 200),
    description: `来自数据准备流程「${name}」（${flow.id}），使用创建作业时的 SQL 快照。`,
    enabled: false,
    scheduleCron: '',
    tagsText: '可视化数据准备',
    // The caller supplies the final compiler output. Neither the saved flow's
    // compiledSql nor the SQL for a previewed intermediate step belongs here.
    tasks: [{ ...source, name, sql, readOnly: true }],
  };
}

export function prepJobSourceError(flow: PrepFlowItem, sql: string): string | null {
  if (!flow.sourceCid.trim() || !flow.sourceTable.trim()) return '请先在流程中选择数据源和源表。';
  if (!['TRINO', 'SPARK'].includes(flow.sourceEngine.trim().toUpperCase())) {
    return '作业目前只支持 Trino 和 Spark，请返回流程切换数据源并重新编译。';
  }
  if (!sql.trim()) return '请返回流程重新编译完整 SQL。';
  return null;
}

export async function savePrepJob(draft: JobDraft) {
  const job = await saveJobDraft(undefined, draft);
  if (typeof job?.id !== 'string' || !job.id.trim()) throw new Error('未收到有效的作业编号。');
  return job;
}
