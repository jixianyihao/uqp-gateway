import { renderToStaticMarkup } from 'react-dom/server';
import { describe, expect, it, vi } from 'vitest';
import type { PrepStep } from '../../api/lakehouse/engineering';
import type { ModalProps } from '../../components';
import { PrepStepModal, prepStepForm, prepStepValue, prepStepError } from './PrepStepModal';

vi.mock('../../components', async (importOriginal) => ({
  ...await importOriginal<typeof import('../../components')>(),
  Modal: ({ children, footer }: ModalProps) => <>{children}{footer}</>,
}));

const quality: PrepStep = {
  id: 'rule1', type: 'QUALITY', ruleKey: 'valid_counts', action: 'FAIL', column: 'successes', op: '<=', otherColumn: 'attempts',
};

describe('preparation step editor', () => {
  it.each<PrepStep>([
    { id: 'a', type: 'SELECT_COLS', columns: ['model', 'os_version'] },
    { id: 'b', type: 'FILTER', column: 'attempts', operator: '>=', value: '0' },
    { id: 'c', type: 'DERIVE', alias: 'ratio', expression: 'successes / attempts' },
    { id: 'd', type: 'AGGREGATE', groupBy: ['model'], metrics: [
      { func: 'SUM', column: 'attempts', alias: 'total' },
      { func: 'COUNT_DISTINCT', column: 'device_id', alias: 'devices' },
    ] },
    { id: 'e', type: 'SORT', column: 'devices', direction: 'ASC' },
    { id: 'f', type: 'LIMIT', limit: 25000 },
    quality,
    { type: 'QUALITY', ruleKey: 'positive', action: 'DROP', column: 'attempts', op: '>', value: '0' },
    { type: 'QUALITY', ruleKey: 'populated', action: 'KEEP', column: 'os_build', op: 'NOT_NULL' },
  ])('preserves existing $type fields and identity', (step) => {
    const value = prepStepValue(prepStepForm(step));
    expect(value).toEqual(step);
    expect(prepStepError(value)).toBeNull();
  });

  it('does not carry previous field or limit values into a new step', () => {
    const form = prepStepForm();
    expect(form.column).toBe('');
    expect(form.limit).toBe('');
    expect(prepStepError(prepStepValue(form))).toBeTruthy();
    for (const limit of ['', '0', '1.5', '2147483648']) {
      expect(prepStepError(prepStepValue({ ...form, type: 'LIMIT', limit }))).toBeTruthy();
    }
  });

  it('requires a real column for aggregates other than COUNT', () => {
    const step: PrepStep = { type: 'AGGREGATE', metrics: [{ func: 'SUM', column: '*', alias: 'total' }] };
    expect(prepStepError(step)).toBeTruthy();
  });

  it('切换比较方式时不提交隐藏输入，非空检查不携带右值', () => {
    const form = { ...prepStepForm(quality), value: '-0.25' };
    expect(prepStepValue(form)).toEqual(quality);
    const numeric = prepStepValue({ ...form, compareColumn: false });
    expect(numeric).toMatchObject({ value: '-0.25', column: 'successes' });
    expect(numeric).not.toHaveProperty('otherColumn');
    const unary = prepStepValue({ ...form, op: 'NOT_NULL' });
    expect(unary).not.toHaveProperty('otherColumn');
    expect(unary).not.toHaveProperty('value');
    expect(prepStepError(unary)).toBeNull();
  });
  it('限制规则数、大小写重复及数字精度，不把数值转换为浮点数', () => {
    const others = Array.from({ length: 8 }, (_, i) => ({ ...quality, ruleKey: `check_${i}` }));
    expect(prepStepError(quality, others)).toContain('8');
    expect(prepStepError(quality, others.slice(0, 7))).toBeNull();
    expect(prepStepError(quality, [{ ...quality, ruleKey: 'Valid_Counts' }])).toContain('重复');
    const scalar = { ...prepStepForm(quality), compareColumn: false };
    const exact = '-' + '8'.repeat(37) + '.5';
    const step = prepStepValue({ ...scalar, value: exact });
    expect(prepStepError(step)).toBeNull();
    expect(step.value).toBe(exact);
    for (const value of ['0e1', '1.', '', '12 + 1', '1'.repeat(39)]) {
      expect(prepStepError(prepStepValue({ ...scalar, value }))).toBeTruthy();
    }
  });
  it.each([
    { ruleKey: '0rule' }, { ruleKey: 'x'.repeat(41) }, { column: 'successes + 1' }, { column: 'NULL' },
    { otherColumn: 'a.b' }, { value: '0' }, { op: 'NOT_NULL' as const }, { expression: 'true' },
  ])('拦截不完整或混合字段 %o', (patch) => {
    expect(prepStepError({ ...quality, ...patch })).toBeTruthy();
  });
  it('显示当前字段的常用检查、异常处理和通过条件', () => {
    const draw = (initialStep?: PrepStep, otherSteps?: PrepStep[]) => renderToStaticMarkup(
      <PrepStepModal open columns={['successes', 'attempts']} defaultType="QUALITY" initialStep={initialStep}
        otherSteps={otherSteps} onAdd={vi.fn()} onClose={vi.fn()} />,
    );
    expect(draw()).toContain('常用条件');
    expect(draw()).toContain('异常行保留在输出中');
    const html = draw(quality);
    expect(html).toContain('比较字段');
    expect(html).toContain('successes &lt;= attempts');
    expect(html).toContain('阻断预览和正式作业');
    expect(html).toContain('NULL');
    expect(draw(quality, [quality])).toContain('规则标识不能重复');
  });
});
