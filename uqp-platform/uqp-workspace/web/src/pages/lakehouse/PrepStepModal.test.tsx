import { describe, expect, it } from 'vitest';
import type { PrepStep } from '../../api/lakehouse/engineering';
import { prepStepForm, prepStepValue, prepStepError } from './PrepStepModal';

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
});
