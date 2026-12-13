import React, { useState } from 'react';
import type { PrepStep } from '../../api/lakehouse/engineering';
import { Button, Field, Input, Modal, Select } from '../../components';

export const PREP_STEP_LABELS: Record<PrepStep['type'], string> = {
  SELECT_COLS: '选择字段 (SELECT)',
  FILTER: '条件筛选 (WHERE)',
  DERIVE: '新增派生列 (CALC)',
  AGGREGATE: '分组聚合 (GROUP BY)',
  SORT: '结果排序 (ORDER BY)',
  LIMIT: '行数截断 (LIMIT)',
};

export interface PrepStepModalProps {
  open: boolean;
  columns: string[];
  onClose: () => void;
  onAdd: (step: PrepStep) => void;
}

export const PrepStepModal: React.FC<PrepStepModalProps> = ({ open, columns, onClose, onAdd }) => {
  const [stepType, setStepType] = useState<PrepStep['type']>('FILTER');
  const [stepCol, setStepCol] = useState('');
  const [stepOp, setStepOp] = useState('>');
  const [stepVal, setStepVal] = useState('0');
  const [stepAlias, setStepAlias] = useState('derived_col');
  const [stepExpr, setStepExpr] = useState('');
  const [stepGroupBy, setStepGroupBy] = useState('');
  const [stepAggFunc, setStepAggFunc] = useState('COUNT');
  const [stepAggCol, setStepAggCol] = useState('*');
  const [stepAggAlias, setStepAggAlias] = useState('cnt');
  const [stepDir, setStepDir] = useState<'ASC' | 'DESC'>('DESC');
  const [stepLimit, setStepLimit] = useState('50');
  const [stepSelectCols, setStepSelectCols] = useState('');

  const submit = () => {
    let step: PrepStep;
    switch (stepType) {
      case 'SELECT_COLS':
        step = {
          type: 'SELECT_COLS',
          columns: stepSelectCols
            .split(/[,，]/)
            .map((s) => s.trim())
            .filter(Boolean),
        };
        break;
      case 'FILTER':
        step = { type: 'FILTER', column: stepCol.trim() || columns[0] || '', operator: stepOp, value: stepVal };
        break;
      case 'DERIVE':
        step = { type: 'DERIVE', alias: stepAlias.trim(), expression: stepExpr.trim() };
        break;
      case 'AGGREGATE':
        step = {
          type: 'AGGREGATE',
          groupBy: stepGroupBy
            .split(/[,，]/)
            .map((s) => s.trim())
            .filter(Boolean),
          metrics: [{ func: stepAggFunc, column: stepAggCol.trim() || '*', alias: stepAggAlias.trim() || 'metric_val' }],
        };
        break;
      case 'SORT':
        step = { type: 'SORT', column: stepCol.trim() || columns[0] || '', direction: stepDir };
        break;
      case 'LIMIT':
        step = { type: 'LIMIT', limit: Number(stepLimit) || 50 };
        break;
    }
    onAdd(step);
    onClose();
  };

  return (
    <Modal
      open={open}
      onClose={onClose}
      title="添加数据准备步骤"
      footer={
        <>
          <Button onClick={onClose}>取消</Button>
          <Button variant="primary" onClick={submit}>
            添加步骤
          </Button>
        </>
      }
    >
      <div className="db-form-stack">
        <Field label="步骤类型">
          <Select
            aria-label="步骤类型"
            value={stepType}
            options={(Object.keys(PREP_STEP_LABELS) as PrepStep['type'][]).map((k) => ({
              value: k,
              label: PREP_STEP_LABELS[k],
            }))}
            onChange={(v) => setStepType(v as PrepStep['type'])}
          />
        </Field>
        {stepType === 'SELECT_COLS' ? (
          <Field label="保留字段列表（逗号分隔）" hint={columns.length ? `可用列：${columns.join(', ')}` : undefined}>
            <Input
              value={stepSelectCols}
              placeholder="orderkey, orderpriority, totalprice"
              onChange={(e) => setStepSelectCols(e.target.value)}
            />
          </Field>
        ) : null}
        {stepType === 'FILTER' ? (
          <>
            <Field label="筛选字段" hint={columns.length ? `可用列：${columns.join(', ')}` : undefined}>
              <Input value={stepCol} placeholder={columns[0] || 'totalprice'} onChange={(e) => setStepCol(e.target.value)} />
            </Field>
            <div className="db-form-grid">
              <Field label="运算符">
                <Select
                  aria-label="筛选运算符"
                  value={stepOp}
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
                  onChange={setStepOp}
                />
              </Field>
              <Field label="比较值">
                <Input value={stepVal} onChange={(e) => setStepVal(e.target.value)} />
              </Field>
            </div>
          </>
        ) : null}
        {stepType === 'DERIVE' ? (
          <>
            <Field label="新列别名">
              <Input value={stepAlias} placeholder="price_k" onChange={(e) => setStepAlias(e.target.value)} />
            </Field>
            <Field label="SQL 计算表达式">
              <Input
                value={stepExpr}
                placeholder="ROUND(totalprice / 1000.0, 2)"
                onChange={(e) => setStepExpr(e.target.value)}
              />
            </Field>
          </>
        ) : null}
        {stepType === 'AGGREGATE' ? (
          <>
            <Field label="分组字段（逗号分隔，可留空）">
              <Input value={stepGroupBy} placeholder="orderpriority" onChange={(e) => setStepGroupBy(e.target.value)} />
            </Field>
            <div className="db-form-grid">
              <Field label="聚合函数">
                <Select
                  aria-label="聚合函数"
                  value={stepAggFunc}
                  options={['COUNT', 'SUM', 'AVG', 'MIN', 'MAX', 'COUNT_DISTINCT'].map((f) => ({ value: f, label: f }))}
                  onChange={setStepAggFunc}
                />
              </Field>
              <Field label="聚合字段（COUNT 可填 *）">
                <Input value={stepAggCol} onChange={(e) => setStepAggCol(e.target.value)} />
              </Field>
            </div>
            <Field label="输出指标别名">
              <Input value={stepAggAlias} onChange={(e) => setStepAggAlias(e.target.value)} />
            </Field>
          </>
        ) : null}
        {stepType === 'SORT' ? (
          <div className="db-form-grid">
            <Field label="排序字段">
              <Input value={stepCol} placeholder="totalprice" onChange={(e) => setStepCol(e.target.value)} />
            </Field>
            <Field label="排序方向">
              <Select
                aria-label="排序方向"
                value={stepDir}
                options={[
                  { value: 'DESC', label: '降序 (DESC)' },
                  { value: 'ASC', label: '升序 (ASC)' },
                ]}
                onChange={(v) => setStepDir(v as 'ASC' | 'DESC')}
              />
            </Field>
          </div>
        ) : null}
        {stepType === 'LIMIT' ? (
          <Field label="最大返回行数">
            <Input type="number" value={stepLimit} onChange={(e) => setStepLimit(e.target.value)} />
          </Field>
        ) : null}
      </div>
    </Modal>
  );
};
