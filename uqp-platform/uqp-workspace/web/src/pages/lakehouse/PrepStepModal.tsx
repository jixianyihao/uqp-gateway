import React, { useState } from 'react';
import type { PrepStep } from '../../api/lakehouse/engineering';
import { Button, Field, Input, Modal, Select } from '../../components';
import { prepQualityActions, qualityCondition, qualityOperators, qualityRuleError } from './prepStages';

export const PREP_STEP_LABELS: Record<PrepStep['type'], string> = {
  SELECT_COLS: '选择字段 (SELECT)',
  FILTER: '条件筛选 (WHERE)',
  QUALITY: '数据质量校验',
  DERIVE: '新增派生列 (CALC)',
  AGGREGATE: '分组聚合 (GROUP BY)',
  SORT: '结果排序 (ORDER BY)',
  LIMIT: '行数截断 (LIMIT)',
};

export interface PrepStepModalProps {
  open: boolean;
  columns: string[];
  initialStep?: PrepStep;
  defaultType?: PrepStep['type'];
  otherSteps?: PrepStep[];
  supportsQuality?: boolean;
  onClose: () => void;
  onAdd: (step: PrepStep) => void;
}

export function prepStepForm(step: PrepStep = { type: 'FILTER' }) {
  return {
    id: step.id,
    type: step.type,
    columns: (step.columns ?? []).join(', '),
    column: step.column ?? '',
    operator: step.operator ?? '=',
    value: step.value ?? '',
    ruleKey: step.ruleKey ?? '',
    action: step.action ?? 'KEEP' as const,
    op: step.op ?? 'NOT_NULL' as const,
    compareColumn: step.otherColumn !== undefined,
    otherColumn: step.otherColumn ?? '',
    alias: step.alias ?? '',
    expression: step.expression ?? '',
    groupBy: (step.groupBy ?? []).join(', '),
    metrics: step.metrics?.length ? step.metrics.map((metric) => ({ ...metric }))
      : [{ func: 'COUNT', column: '*', alias: 'row_count' }],
    direction: step.direction ?? 'DESC' as const,
    limit: String(step.limit ?? ''),
  };
}

type StepForm = ReturnType<typeof prepStepForm>;
const names = (text: string) => text.split(/[,，]/).map((s) => s.trim()).filter(Boolean);
const unary = (operator: string) => operator === 'IS_NULL' || operator === 'NOT_NULL';

export function prepStepValue(form: StepForm): PrepStep {
  const { type, operator } = form;
  const identity = form.id ? { id: form.id } : {};
  switch (type) {
    case 'SELECT_COLS':
      return { ...identity, type, columns: names(form.columns) };
    case 'FILTER':
      return { ...identity, type, column: form.column.trim(), operator, ...(unary(operator) ? {} : { value: form.value }) };
    case 'QUALITY':
      return {
        ...identity, type, ruleKey: form.ruleKey.trim(), action: form.action, column: form.column.trim(), op: form.op,
        ...(form.op === 'NOT_NULL' ? {} : form.compareColumn
          ? { otherColumn: form.otherColumn.trim() } : { value: form.value.trim() }),
      };
    case 'DERIVE':
      return { ...identity, type, alias: form.alias.trim(), expression: form.expression.trim() };
    case 'AGGREGATE':
      return {
        ...identity, type, groupBy: names(form.groupBy),
        metrics: form.metrics.map(({ func, column, alias }) => ({ func, column: column.trim(), alias: alias.trim() })),
      };
    case 'SORT':
      return { ...identity, type, column: form.column.trim(), direction: form.direction };
    case 'LIMIT':
      return { ...identity, type, limit: Number(form.limit) };
  }
}

export function prepStepError(step: PrepStep, others: PrepStep[] = []): string | null {
  switch (step.type) {
    case 'QUALITY':
      return qualityRuleError(step, others);
    case 'SELECT_COLS':
      return step.columns?.length ? null : '请至少填写一个保留字段';
    case 'FILTER':
    case 'SORT':
      return step.column ? null : '请填写字段名';
    case 'DERIVE':
      return step.alias && step.expression ? null : '请填写新列别名和计算表达式';
    case 'AGGREGATE':
      if (step.metrics?.some((m) => !m.column || (m.func !== 'COUNT' && m.column === '*'))) {
        return '请填写聚合字段，仅 COUNT 支持 *';
      }
      return step.metrics?.every((m) => m.alias) ? null : '请填写输出指标别名';
    case 'LIMIT':
      return step.limit && Number.isInteger(step.limit) && step.limit >= 1 && step.limit <= 2147483647
        ? null : '请输入 1 到 2147483647 之间的整数';
  }
}

export const PrepStepModal: React.FC<PrepStepModalProps> = (props) =>
  props.open ? <StepEditor {...props} /> : null;

const ruleExamples: Partial<StepForm>[] = [
  { ruleKey: 'valid_counts', column: 'successes', op: '<=', compareColumn: true, otherColumn: 'attempts', value: '' },
  { ruleKey: 'positive_attempts', column: 'attempts', op: '>', compareColumn: false, value: '0', otherColumn: '' },
  { ruleKey: 'nonnegative_successes', column: 'successes', op: '>=', compareColumn: false, value: '0', otherColumn: '' },
];

const actionHints = {
  KEEP: '异常行保留在输出中，仍会参与后续计算。',
  DROP: '异常行从本步骤的输出中剔除，源表保持不变。',
  FAIL: '出现任意异常行时阻断预览和正式作业。',
};

function QualityFields({ form, columns, change }: {
  form: StepForm;
  columns: string[];
  change: (patch: Partial<StepForm>) => void;
}) {
  const list = React.useId();
  const examples = ruleExamples.filter((rule) => columns.includes(rule.column!)
    && (!rule.otherColumn || columns.includes(rule.otherColumn)));
  return (
    <>
      <datalist id={list}>{columns.map((column) => <option key={column} value={column} />)}</datalist>
      {examples.length > 0 && (
        <div className="row gap-1" style={{ flexWrap: 'wrap' }}>
          <span className="db-field__hint">常用条件</span>
          {examples.map((rule) => (
            <Button key={rule.ruleKey} size="small" onClick={() => change(rule)}>
              {rule.column} {rule.op} {rule.otherColumn || rule.value}
            </Button>
          ))}
        </div>
      )}
      <div className="db-form-grid">
        <Field label="规则标识" required hint="流程内唯一，最多 40 个字符">
          <Input aria-label="规则标识" value={form.ruleKey} placeholder="valid_counts"
            onChange={(e) => change({ ruleKey: e.target.value })} />
        </Field>
        <Field label="未通过时" required>
          <Select aria-label="质量处理动作" value={form.action}
            options={Object.entries(prepQualityActions).map(([value, label]) => ({ value, label }))}
            onChange={(value) => change({ action: value as StepForm['action'] })} />
        </Field>
      </div>
      <div className="db-form-grid">
        <Field label="检查字段" required>
          <Input aria-label="检查字段" value={form.column} placeholder={columns[0] || 'successes'} list={list}
            onChange={(e) => change({ column: e.target.value })} />
        </Field>
        <Field label="通过条件">
          <Select aria-label="质量通过条件" value={form.op}
            options={qualityOperators.map((value) => ({ value, label: value === 'NOT_NULL' ? '非空 (IS NOT NULL)' : value }))}
            onChange={(value) => change({ op: value as StepForm['op'] })} />
        </Field>
      </div>
      {form.op !== 'NOT_NULL' && (
        <div className="db-form-grid">
          <Field label="比较对象">
            <Select aria-label="比较对象" value={form.compareColumn ? 'column' : 'number'}
              options={[{ value: 'number', label: '固定数值' }, { value: 'column', label: '同一行的另一字段' }]}
              onChange={(value) => change({ compareColumn: value === 'column' })} />
          </Field>
          {form.compareColumn ? (
            <Field label="比较字段" required>
              <Input aria-label="比较字段" list={list} value={form.otherColumn} placeholder="attempts"
                onChange={(e) => change({ otherColumn: e.target.value })} />
            </Field>
          ) : (
            <Field label="比较数值" required>
              <Input aria-label="比较数值" value={form.value} placeholder="0" inputMode="decimal"
                onChange={(e) => change({ value: e.target.value })} />
            </Field>
          )}
        </div>
      )}
      <div className="prep-quality-preview" aria-live="polite">
        <strong>通过条件</strong> <code>{qualityCondition(prepStepValue(form))}</code>
        <div>比较结果为 NULL 时也算异常。{actionHints[form.action]}</div>
      </div>
    </>
  );
}

function StepEditor({ columns, initialStep, defaultType, otherSteps, supportsQuality = true, onClose, onAdd }: PrepStepModalProps) {
  const [form, setForm] = useState(() => prepStepForm(initialStep ?? { type: defaultType ?? 'FILTER' }));
  const change = (patch: Partial<StepForm>) => setForm((prev) => ({ ...prev, ...patch }));
  const metricChange = (index: number, patch: Partial<StepForm['metrics'][number]>) =>
    change({ metrics: form.metrics.map((m, i) => i === index ? { ...m, ...patch } : m) });
  const step = prepStepValue(form);
  const error = !supportsQuality && step.type === 'QUALITY'
    ? '质量规则仅支持 Trino 和 Spark 数据源' : prepStepError(step, otherSteps);
  const submit = () => {
    if (error) return;
    onAdd(step);
    onClose();
  };

  return (
    <Modal
      open
      onClose={onClose}
      title={initialStep ? '编辑数据准备步骤' : '添加数据准备步骤'}
      footer={
        <>
          <Button onClick={onClose}>取消</Button>
          <Button variant="primary" disabled={!!error} onClick={submit}>
            {initialStep ? '更新步骤' : '添加步骤'}
          </Button>
        </>
      }
    >
      <div className="db-form-stack">
        <Field label="步骤类型" hint={columns.length && form.type !== 'LIMIT' && form.type !== 'QUALITY' ? `可用列：${columns.join(', ')}` : undefined}>
          <Select
            aria-label="步骤类型"
            value={form.type}
            options={(Object.keys(PREP_STEP_LABELS) as PrepStep['type'][]).map((value) => ({
              value, label: PREP_STEP_LABELS[value], disabled: value === 'QUALITY' && !supportsQuality,
            }))}
            onChange={(value) => setForm(prepStepForm(initialStep?.type === value
              ? initialStep
              : { id: initialStep?.id, type: value as PrepStep['type'] }))}
          />
        </Field>
        {form.type === 'QUALITY' && (
          <QualityFields form={form} columns={columns} change={change} />
        )}
        {form.type === 'SELECT_COLS' && (
          <Field label="保留字段列表（逗号分隔）" required>
            <Input aria-label="保留字段" value={form.columns} placeholder="model, os_version, unlock_success"
              onChange={(e) => change({ columns: e.target.value })} />
          </Field>
        )}
        {form.type === 'FILTER' && (
          <>
            <Field label="筛选字段" required>
              <Input aria-label="筛选字段" value={form.column} placeholder={columns[0] || 'model'}
                onChange={(e) => change({ column: e.target.value })} />
            </Field>
            <div className="db-form-grid">
              <Field label="运算符">
                <Select
                  aria-label="筛选运算符"
                  value={form.operator}
                  options={[
                    { value: '=', label: '等于 (=)' },
                    { value: '!=', label: '不等于 (!=)' },
                    { value: '>', label: '大于 (>)' },
                    { value: '>=', label: '大于等于 (>=)' },
                    { value: '<', label: '小于 (<)' },
                    { value: '<=', label: '小于等于 (<=)' },
                    { value: 'CONTAINS', label: '包含文本 (LIKE)' },
                    { value: 'NOT_NULL', label: '非空 (IS NOT NULL)' },
                    { value: 'IS_NULL', label: '为空 (IS NULL)' },
                  ]}
                  onChange={(operator) => change({ operator })}
                />
              </Field>
              {!unary(form.operator) && (
                <Field label="比较值">
                  <Input aria-label="比较值" value={form.value} onChange={(e) => change({ value: e.target.value })} />
                </Field>
              )}
            </div>
          </>
        )}
        {form.type === 'DERIVE' && (
          <>
            <Field label="新列别名" required>
              <Input aria-label="新列别名" value={form.alias} placeholder="unlock_rate"
                onChange={(e) => change({ alias: e.target.value })} />
            </Field>
            <Field label="SQL 计算表达式" required>
              <Input aria-label="SQL 计算表达式" value={form.expression}
                placeholder="100.0 * successes / NULLIF(attempts, 0)"
                onChange={(e) => change({ expression: e.target.value })} />
            </Field>
          </>
        )}
        {form.type === 'AGGREGATE' && (
          <>
            <Field label="分组字段（逗号分隔，可留空）">
              <Input aria-label="分组字段" value={form.groupBy} placeholder="model, os_version"
                onChange={(e) => change({ groupBy: e.target.value })} />
            </Field>
            {form.metrics.map((metric, index) => (
              <React.Fragment key={index}>
                <div className="db-form-grid">
                  <Field label="聚合函数">
                    <Select
                      aria-label="聚合函数"
                      value={metric.func}
                      options={['COUNT', 'SUM', 'AVG', 'MIN', 'MAX', 'COUNT_DISTINCT'].map((f) => ({ value: f, label: f }))}
                      onChange={(func) => metricChange(index, { func })}
                    />
                  </Field>
                  <Field label="聚合字段（COUNT 可填 *）" required>
                    <Input aria-label="聚合字段" value={metric.column}
                      onChange={(e) => metricChange(index, { column: e.target.value })} />
                  </Field>
                </div>
                <Field label="输出指标别名" required>
                  <Input aria-label="输出指标别名" value={metric.alias}
                    onChange={(e) => metricChange(index, { alias: e.target.value })} />
                </Field>
              </React.Fragment>
            ))}
          </>
        )}
        {form.type === 'SORT' && (
          <div className="db-form-grid">
            <Field label="排序字段" required>
              <Input aria-label="排序字段" value={form.column} placeholder={columns[0] || 'unlock_rate'}
                onChange={(e) => change({ column: e.target.value })} />
            </Field>
            <Field label="排序方向">
              <Select
                aria-label="排序方向"
                value={form.direction}
                options={[
                  { value: 'DESC', label: '降序 (DESC)' },
                  { value: 'ASC', label: '升序 (ASC)' },
                ]}
                onChange={(direction) => change({ direction: direction as 'ASC' | 'DESC' })}
              />
            </Field>
          </div>
        )}
        {form.type === 'LIMIT' && (
          <Field label="最大返回行数" required hint="显式行数限制会影响后续步骤和正式作业。">
            <Input aria-label="最大返回行数" type="number" min={1} max={2147483647} step={1} value={form.limit}
              onChange={(e) => change({ limit: e.target.value })} />
          </Field>
        )}
        {error && <div className="db-field__error" aria-live="polite">{error}</div>}
      </div>
    </Modal>
  );
}
