import type { PrepFlowItem, PrepStep } from '../../api/lakehouse/engineering';
import type { CompactQueryResult } from '../../api/lakehouse/http';

export const prepQualityActions = {
  KEEP: '保留并计数',
  DROP: '剔除异常行',
  FAIL: '异常时阻断',
} as const;
export const qualityOperators = ['NOT_NULL', '=', '!=', '>', '>=', '<', '<='] as const;
const validColumn = (name?: string) => typeof name === 'string' && /^[A-Za-z_][A-Za-z0-9_]{0,127}$/.test(name)
  && !/^(?:true|false|null|current_date|current_time|current_timestamp)$/i.test(name);
const qualityKeys = new Set(['id', 'type', 'ruleKey', 'action', 'column', 'op', 'otherColumn', 'value']);

export function qualityRuleError(step: PrepStep, others: PrepStep[] = []): string | null {
  if (step.type !== 'QUALITY') return null;
  const rules = others.filter((other) => other.type === 'QUALITY');
  if (rules.length >= 8) return '每个流程最多配置 8 条质量规则';
  if (Object.keys(step).some((key) => !qualityKeys.has(key))) return '质量规则包含不支持的字段';
  if (typeof step.ruleKey !== 'string' || !/^[A-Za-z][A-Za-z0-9_]{0,39}$/.test(step.ruleKey)) {
    return '规则标识用英文字母开头，只能包含字母、数字或下划线，最多 40 个字符';
  }
  if (rules.some((other) => typeof other.ruleKey === 'string' && other.ruleKey.toLowerCase() === step.ruleKey?.toLowerCase())) {
    return '规则标识不能重复，大小写视作相同';
  }
  if (!step.action || !Object.hasOwn(prepQualityActions, step.action)) return '请选择异常处理动作';
  if (!validColumn(step.column)) return '请填写有效的检查字段名';
  if (!step.op || !qualityOperators.includes(step.op)) return '请选择通过条件';
  const hasColumn = 'otherColumn' in step;
  const hasValue = 'value' in step;
  if (step.op === 'NOT_NULL') return hasColumn || hasValue ? '非空检查不需要比较对象' : null;
  if (hasColumn === hasValue) return '请选择一个比较字段或填写一个数值';
  if (hasColumn) return validColumn(step.otherColumn) ? null : '请填写有效的比较字段名';
  if (typeof step.value !== 'string' || !/^-?[0-9]+(?:\.[0-9]+)?$/.test(step.value)
      || step.value.replace(/[-.]/g, '').length > 38) return '比较值须为十进制数，整数和小数合计最多 38 位';
  return null;
}

export function qualityCondition(step: PrepStep) {
  const column = step.column || '待选字段';
  return step.op === 'NOT_NULL' ? `${column} IS NOT NULL`
    : `${column} ${step.op} ${step.otherColumn || step.value || '待填写'}`;
}

// Source metadata may be unavailable. Only assert a missing column when the input shape is known.
export function qualityStageErrors(source: string[], steps: PrepStep[]) {
  const issues = new Map<number, string>();
  let known = source.length > 0;
  let columns = source;
  const prior: PrepStep[] = [];
  for (const [index, step] of steps.entries()) {
    if (step.type === 'QUALITY') {
      const issue = qualityRuleError(step, prior);
      const missing = !issue && [step.column, step.otherColumn].find((name) => name
        && !columns.some((column) => column.toLowerCase() === name.toLowerCase()));
      if (issue) issues.set(index, issue);
      else if (known && missing) issues.set(index, `当前步骤的输入中没有 ${missing}，请修改字段或调整步骤顺序`);
      prior.push(step);
    }
    columns = stageColumns(columns, [step]);
    if (step.type === 'SELECT_COLS' || step.type === 'AGGREGATE') known = true;
  }
  return issues;
}

// Stage 0 is the source. Stage n contains exactly the first n transformations.
export function stageDefinition(flow: PrepFlowItem, stage = flow.steps.length) {
  if (!Number.isInteger(stage) || stage < 0 || stage > flow.steps.length) throw new Error('步骤已变更，请重新选择');
  const { sourceCid, sourceEngine, sourceCatalog, sourceSchema, sourceTable } = flow;
  return { sourceCid, sourceEngine, sourceCatalog, sourceSchema, sourceTable, steps: flow.steps.slice(0, stage) };
}

export function stageColumns(source: string[], steps: PrepStep[]) {
  return steps.reduce((columns, step) => {
    switch (step.type) {
      case 'SELECT_COLS':
        return step.columns ?? [];
      case 'DERIVE':
        return step.alias ? [...columns, step.alias] : columns;
      case 'AGGREGATE':
        return [...(step.groupBy ?? []), ...(step.metrics ?? []).map((m) => m.alias)];
      default:
        return columns;
    }
  }, source);
}

export function stepSummary(step: PrepStep) {
  switch (step.type) {
    case 'SELECT_COLS':
      return (step.columns ?? []).join(', ');
    case 'FILTER':
      return [step.column, step.operator, step.value].filter(Boolean).join(' ');
    case 'QUALITY':
      return `${step.ruleKey} · 通过条件 ${qualityCondition(step)}`;
    case 'DERIVE':
      return `${step.alias} = ${step.expression}`;
    case 'AGGREGATE':
      return [
        step.groupBy?.join(', ') || '全表',
        ...(step.metrics ?? []).map((m) => `${m.func}(${m.column}) → ${m.alias}`),
      ].join(' · ');
    case 'SORT':
      return [step.column, step.direction].join(' ');
    case 'LIMIT':
      return `仅保留前 ${step.limit} 行，作业也生效`;
  }
}

export function inspectPreview({
  compiledSql,
  execution,
}: {
  compiledSql: string;
  execution: Record<string, unknown>;
}) {
  if (execution.status !== 'SUCCEEDED') {
    throw new Error(String((execution.error as { message?: string })?.message || '网关未成功执行预览，请重新运行'));
  }
  if (
    !compiledSql?.trim() ||
    !Array.isArray(execution.columns) ||
    !execution.columns.length ||
    !Array.isArray(execution.rows)
  ) {
    throw new Error('网关未返回完整的预览结构，请重新运行');
  }
  const result: CompactQueryResult = {
    columns: execution.columns,
    rows: execution.rows,
    rowCount: execution.rows.length,
    durationMs: Number(execution.durationMs ?? 0),
    truncated: Boolean(execution.truncated),
  };
  return { sql: compiledSql, result };
}

export function jobStatement(response: { purpose?: string; compiledSql: string }) {
  if (response.purpose !== 'JOB' || !response.compiledSql?.trim()) {
    throw new Error('服务端未返回正式 SQL，已阻止使用预览 SQL 创建作业。请核对 Workspace 服务版本。');
  }
  return response.compiledSql;
}

export function columnProfile(rows: unknown[][], index: number) {
  const distinct = new Set<string>();
  let missing = 0;
  for (const row of rows) {
    const value = row[index];
    if (value == null) missing++;
    else distinct.add(JSON.stringify(value));
  }
  return { distinct: distinct.size, missing };
}
