import type { PrepFlowItem, PrepStep } from '../../api/lakehouse/engineering';
import type { CompactQueryResult } from '../../api/lakehouse/http';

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
