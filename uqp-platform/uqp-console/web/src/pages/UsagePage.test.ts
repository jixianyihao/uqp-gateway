import { describe, expect, it } from 'vitest';
import { hashFor, parseHash, query } from '../lib/url';
import { accountAfterGroupChange, resetConsequence, resolveUsageSelection } from './UsagePage';

const a = { name: 'rg_a', tenant: 'a', isDefault: true };
const b = { name: 'rg_b', tenant: 'b', isDefault: true };
const b2 = { name: 'rg_b2', tenant: 'b' };

describe('用量审计的资源组与账号', () => {
  it('在其他页面切到 B 后退到 A 的用量记录，首次请求和清零表单都不带旧账号', () => {
    const { params } = parseHash('#/gov-usage?rg=rg_a&account=alice&focus=account&tab=log');
    const selected = resolveUsageSelection([b2, b], params);
    expect(selected).toEqual({ group: b, account: '', stale: true });
    expect(query({ rg: selected.group?.name, account: selected.account })).toBe('?rg=rg_b');
  });

  it('元数据加载后恢复有效深链，保留不在服务账号列表中的个人账号', () => {
    const { params } = parseHash(hashFor('usage', { rg: b2.name, account: 'A&B + 商务' }));
    expect(resolveUsageSelection([], params).group).toBeNull();
    expect(resolveUsageSelection([a, b, b2], params)).toEqual({ group: b2, account: 'A&B + 商务', stale: false });
    expect(resolveUsageSelection([b], new URLSearchParams('account=alice'))).toEqual({
      group: b, account: 'alice', stale: false,
    });
  });

  it('全部租户下仅允许同一租户的资源组沿用账号', () => {
    const groups = [a, b, b2];
    expect(accountAfterGroupChange(groups, b.name, b2.name, 'alice')).toBe('alice');
    expect(accountAfterGroupChange(groups, a.name, b.name, 'alice')).toBe('');
    expect(accountAfterGroupChange(groups, 'missing', b.name, 'alice')).toBe('');
    expect(accountAfterGroupChange(groups, b.name, 'missing', 'alice')).toBe('');
  });

  it('清零弹窗跨租户换组后提示重新填写，不扩大为全组清零', () => {
    const account = accountAfterGroupChange([a, b], a.name, b.name, 'alice');
    const preview = resetConsequence({ resourceGroup: b.name, target: 'account', account, meter: 'cpu' });
    expect(preview).toContain('只清掉账号 （未填） 在 rg_b');
    expect(preview).not.toContain('alice');
  });
});
