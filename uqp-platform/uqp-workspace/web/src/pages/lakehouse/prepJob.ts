import type { PrepFlowItem, PrepQualityCheck, PrepStep } from '../../api/lakehouse/engineering';
import { jobDraft, saveJobDraft, validQualityFlowId, type JobDraft } from '../../features/jobs/jobDraft';
import { prepQualityActions, qualityStageErrors } from './prepStages';

// Bind compiler receipts to the ordered recipe. A missing check must never become a single-task job.
export function prepQualityError(steps: PrepStep[], checks: PrepQualityCheck[] = []): string | null {
  const rules = steps.filter((step) => step.type === 'QUALITY');
  if (!Array.isArray(checks) || checks.length !== rules.length) {
    return '质量检查数量与流程不符，请重新编译。';
  }
  if (!rules.length) return null;
  if (rules.some((rule) => typeof rule.ruleKey !== 'string' || typeof rule.action !== 'string')) {
    return '请补充质量规则标识和异常处理动作。';
  }
  const [issue] = qualityStageErrors([], steps);
  if (issue) return `第 ${issue[0] + 1} 步 · ${issue[1]}`;
  for (const [i, rule] of rules.entries()) {
    const check = checks[i];
    if (!check || check.ruleKey !== rule.ruleKey || check.action !== rule.action) {
      return `第 ${i + 1} 项质量检查的规则、顺序或动作不符，请重新编译。`;
    }
    if (typeof check.sql !== 'string' || !check.sql.trim()) return `质量检查 ${rule.ruleKey} 缺少 SQL，请重新编译。`;
  }
  return null;
}

export function prepJobDraft(flow: PrepFlowItem, sql: string, checks: PrepQualityCheck[] = []): JobDraft {
  const error = qualityBindingError(flow, checks);
  if (error) throw new Error(error);
  const source = {
    cid: flow.sourceCid.trim(),
    engine: flow.sourceEngine.trim().toUpperCase(),
    catalog: flow.sourceCatalog.trim(),
    schema: flow.sourceSchema.trim(),
  };
  const name = flow.name.trim() || flow.sourceTable.trim();
  const tasks: JobDraft['tasks'] = checks.map((check, i) => ({
    ...source,
    taskKey: `quality_${check.ruleKey}`,
    qualitySource: { flowId: flow.id, ruleKey: check.ruleKey, policy: check.action },
    dependsOn: i ? [`quality_${checks[i - 1].ruleKey}`] : [],
    name: `质量检查 · ${check.ruleKey} · ${prepQualityActions[check.action]}`,
    sql: check.sql,
    readOnly: true,
  }));
  const lastCheck = tasks.at(-1)?.taskKey;
  tasks.push({
    ...source, name, sql, readOnly: true,
    ...(lastCheck ? { taskKey: 'prepared_result', dependsOn: [lastCheck] } : {}),
  });
  return {
    ...jobDraft(null, source),
    name: `数据准备作业 · ${name}`.slice(0, 200),
    description: `来自数据准备流程「${name}」（${flow.id}），使用创建作业时的 SQL 快照。`,
    enabled: false,
    scheduleCron: '',
    tagsText: '可视化数据准备',
    // The caller supplies the final compiler output. Neither the saved flow's
    // compiledSql nor the SQL for a previewed intermediate step belongs here.
    tasks,
  };
}

function qualityBindingError(flow: PrepFlowItem, checks?: PrepQualityCheck[]) {
  if (flow.steps.some((step) => step.type === 'QUALITY') && !validQualityFlowId(flow.id)) {
    return '缺少已保存的流程编号，请先保存数据准备流程，再重新核对作业。';
  }
  return prepQualityError(flow.steps, checks);
}

export function prepJobSourceError(flow: PrepFlowItem, sql: string, checks?: PrepQualityCheck[]): string | null {
  if (!flow.sourceCid.trim() || !flow.sourceTable.trim()) return '请先在流程中选择数据源和源表。';
  if (!['TRINO', 'SPARK'].includes(flow.sourceEngine.trim().toUpperCase())) {
    return '作业目前只支持 Trino 和 Spark，请返回流程切换数据源并重新编译。';
  }
  if (typeof sql !== 'string' || !sql.trim()) return '请返回流程重新编译完整 SQL。';
  return qualityBindingError(flow, checks);
}

export async function savePrepJob(draft: JobDraft) {
  const job = await saveJobDraft(undefined, draft);
  if (typeof job?.id !== 'string' || !job.id.trim()) throw new Error('未收到有效的作业编号。');
  return job;
}
