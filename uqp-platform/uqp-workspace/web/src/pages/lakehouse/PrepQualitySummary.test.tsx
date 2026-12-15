import { describe, expect, it } from 'vitest';
import { renderToStaticMarkup } from 'react-dom/server';
import { checkQualityResults, PrepQualitySummary } from './PrepQualitySummary';

const step = { type: 'QUALITY', action: 'DROP', ruleKey: 'valid_counts' } as const;
const result = { action: 'DROP', ruleKey: step.ruleKey, checkedRows: '9007199254740993', failedRows: '1' } as const;

describe('数据准备完整输入统计', () => {
  it('不损失大整数精度，少量异常也不能显示为完整通过', () => {
    const rows = checkQualityResults([step], [result]);
    const html = renderToStaticMarkup(<PrepQualitySummary results={rows} />);
    expect(html).toContain('9,007,199,254,740,993');
    expect(html).toContain('99.99%');
    expect(html).toContain('剔除异常行');
  });
  it('无输入不推断通过率', () => {
    expect(renderToStaticMarkup(<PrepQualitySummary results={[{ ...result, checkedRows: '0', failedRows: '0' }]} />))
      .toContain('无输入');
  });
  it('拒绝漏检、规则错配、失败数越界和虚假的阻断成功', () => {
    expect(checkQualityResults([])).toEqual([]);
    expect(() => checkQualityResults([step])).toThrow();
    for (const patch of [{ ruleKey: 'other' }, { checkedRows: '1.0' }, { checkedRows: '0' }, { failedRows: '-1' }]) {
      expect(() => checkQualityResults([step], [{ ...result, ...patch }])).toThrow();
    }
    expect(() => checkQualityResults([{ ...step, action: 'FAIL' }], [{ ...result, action: 'FAIL' }])).toThrow();
  });
});
