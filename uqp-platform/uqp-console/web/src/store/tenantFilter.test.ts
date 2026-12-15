import { afterEach, describe, expect, it, vi } from 'vitest';
import { useAppStore } from './appStore';

const initial = useAppStore.getState();

afterEach(() => {
  useAppStore.setState(initial, true);
  vi.unstubAllGlobals();
});

describe('用量审计切换租户', () => {
  it.each(['tenant-b', ''])('切到 %s 后地址和查询都丢弃旧租户的资源组和账号', (tenant) => {
    const replaceState = vi.fn();
    vi.stubGlobal('window', { history: { replaceState, state: null } });
    const params = new URLSearchParams('rg=rg_a&account=alice&focus=account&tab=history');
    useAppStore.setState({ tenant: 'tenant-a', route: 'usage', params });
    const mixed: string[] = [];
    const unsubscribe = useAppStore.subscribe((s) => {
      if (s.tenant === tenant && s.params.has('account')) mixed.push(s.tenant);
    });
    try {
      useAppStore.getState().setTenant(tenant);
      expect(useAppStore.getState().tenant).toBe(tenant);
      expect(useAppStore.getState().params.toString()).toBe('tab=history');
      expect(mixed).toEqual([]);
      expect(replaceState).toHaveBeenCalledWith(null, '', '#/gov-usage?tab=history');
    } finally {
      unsubscribe();
    }
  });

  it('同一租户及其他页面保留原筛选', () => {
    const params = new URLSearchParams('account=alice');
    useAppStore.setState({ tenant: 'a', route: 'usage', params });
    useAppStore.getState().setTenant('a');
    expect(useAppStore.getState().params).toBe(params);
    useAppStore.setState({ route: 'accounts' });
    useAppStore.getState().setTenant('b');
    expect(useAppStore.getState().params).toBe(params);
  });
});
