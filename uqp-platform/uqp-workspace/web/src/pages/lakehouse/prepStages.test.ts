import { describe, expect, it } from 'vitest';
import type { PrepFlowItem, PrepStep } from '../../api/lakehouse/engineering';
import { columnProfile, inspectPreview, jobStatement, qualityStageErrors, stageColumns, stageDefinition, stepSummary } from './prepStages';

const flow = {
  sourceCid: 'lake',
  sourceEngine: 'TRINO',
  sourceCatalog: 'datalake',
  sourceSchema: 'terminal_ops',
  sourceTable: 'fold_fingerprint',
  steps: [
    { type: 'FILTER', column: 'attempts', operator: '>', value: '0' },
    {
      type: 'AGGREGATE',
      groupBy: ['model'],
      metrics: [
        { func: 'SUM', column: 'successes', alias: 'ok' },
        { func: 'SUM', column: 'attempts', alias: 'total' },
      ],
    },
    { type: 'DERIVE', alias: 'pct', expression: '100.0 * ok / NULLIF(total,0)' },
    { type: 'SELECT_COLS', columns: ['model', 'pct'] },
    { type: 'LIMIT', limit: 50 },
  ],
  compiledSql: 'stale SQL LIMIT 200',
} as PrepFlowItem;

describe('数据准备工作台', () => {
  it('只预览指定的步骤前缀，保留原定义并排除旧 SQL', () => {
    expect(stageDefinition(flow, 0).steps).toEqual([]);
    expect(stageDefinition(flow, 2).steps).toEqual(flow.steps.slice(0, 2));
    expect(stageDefinition(flow).steps).toHaveLength(5);
    expect(stageDefinition(flow)).not.toHaveProperty('compiledSql');
    expect(stageDefinition(flow)).toMatchObject({
      sourceCatalog: 'datalake',
      sourceSchema: 'terminal_ops',
      sourceTable: 'fold_fingerprint',
    });
    expect(stepSummary(flow.steps[4])).toContain('作业也生效');
  });
  it.each([-1, 0.1, 6, NaN])('拒绝失效位置 %s', (n) => expect(() => stageDefinition(flow, n)).toThrow());
  it('新步骤承接上一步字段名和聚合别名', () => {
    const source = ['model', 'attempts', 'successes'];
    expect(stageColumns(source, flow.steps.slice(0, 1))).toEqual(source);
    expect(stageColumns(source, flow.steps.slice(0, 3))).toEqual(['model', 'ok', 'total', 'pct']);
    expect(stageColumns(source, flow.steps)).toEqual(['model', 'pct']);
  });
  it('质量校验保留列结构，调序后对照实际输入识别丢失的比较字段', () => {
    const columns = ['successes', 'attempts', 'model'];
    const rule: PrepStep = {
      type: 'QUALITY', ruleKey: 'valid_counts', action: 'DROP', column: 'successes', op: '<=', otherColumn: 'attempts',
    };
    const select: PrepStep = { type: 'SELECT_COLS', columns: ['successes', 'model'] };
    expect(stageColumns(columns, [rule])).toEqual(columns);
    expect(stepSummary(rule)).toContain('successes <= attempts');
    expect(qualityStageErrors(columns, [rule, select]).size).toBe(0);
    expect(qualityStageErrors(columns, [select, rule]).get(1)).toContain('attempts');
    expect(qualityStageErrors([], [rule]).size).toBe(0);
    expect(qualityStageErrors([], [select, rule]).get(1)).toContain('attempts');
    expect(qualityStageErrors(columns, [rule, rule]).get(1)).toContain('重复');
  });
  it('基于实际返回行显示空值和去重数，区分数字和文本', () => {
    expect(columnProfile([[null], [0], [0], ['0'], [''], [null]], 0)).toEqual({ distinct: 3, missing: 2 });
    expect(columnProfile([], 0)).toEqual({ distinct: 0, missing: 0 });
  });
  it('允许有效空结果，拒绝网关失败和缺少结果结构的响应', () => {
    const response = {
      compiledSql: 'SELECT pct',
      execution: { status: 'SUCCEEDED', columns: [{ name: 'pct', type: 'double' }], rows: [], rowCount: 999 },
    };
    expect(inspectPreview(response).result.rowCount).toBe(0);
    expect(() =>
      inspectPreview({ ...response, execution: { status: 'FAILED', error: { message: '访问被拒绝' } } }),
    ).toThrow('访问被拒绝');
    expect(() => inspectPreview({ ...response, execution: { status: 'SUCCEEDED' } })).toThrow();
  });
  it('禁止预览、旧服务和空 SQL 晋升为作业，保留用户设置的行数', () => {
    expect(() => jobStatement({ compiledSql: flow.compiledSql })).toThrow();
    expect(() => jobStatement({ purpose: 'PREVIEW', compiledSql: flow.compiledSql })).toThrow();
    expect(() => jobStatement({ purpose: 'JOB', compiledSql: ' ' })).toThrow();
    const sql = 'SELECT model, pct FROM by_model LIMIT 50';
    expect(jobStatement({ purpose: 'JOB', compiledSql: sql })).toBe(sql);
  });
});
