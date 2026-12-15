import { describe, expect, it } from 'vitest';
import { navTargetFor, PLATFORM_NAV, PLATFORM_PAGES, RESOURCE_TABS, resourceTab, TENANT_NAV, TITLES } from './nav';
import { hashFor, navHref, oidcLoginUrl, parseHash } from './url';

describe('Console 导航', () => {
  it.each([
    ['adapters', 'overview'],
    ['backstop', 'trino'],
    ['pools', 'overview'],
    ['unknown', 'overview'],
  ])('资源池页签与选中的菜单一致 %s', (tab, expected) => {
    const route = parseHash(navHref('resources', tab));
    expect(resourceTab(route.params.get('tab'))).toBe(expected);
    expect(navTargetFor(route.name, tab, true).tab || 'overview').toBe(expected);
  });

  it.each([
    ['', 'overview'],
    ['#/overrides', 'overrides'],
    ['#/gov-overrides', 'overrides'],
    ['#/gov-routing', 'trino-routing'],
    ['#/gov-trino-routing', 'trino-routing'],
  ])('兼容书签 %s', (hash, route) => {
    expect(parseHash(hash).name).toBe(route);
  });

  it('仅展示 Trino 和 Spark 两类计算引擎，历史代理书签回到资源总览', () => {
    expect(RESOURCE_TABS.map(({ id }) => id)).toEqual(['overview', 'trino', 'spark', 'groups']);
    expect(navTargetFor('protection', 'adapters', true)).toEqual({ key: 'resources', tab: '' });
  });

  it('治理导航保留页签，租户导航不展示平台专属页面', () => {
    for (const group of [...PLATFORM_NAV, ...TENANT_NAV]) {
      for (const item of group.items) {
        expect(TITLES[item.key]).toBeTruthy();
        expect(parseHash(navHref(item.key)).name).toBe(item.key);
        for (const child of item.children || []) {
          expect(parseHash(navHref(item.key, child.tab)).params.get('tab')).toBe(child.tab ?? null);
        }
      }
    }
    for (const group of TENANT_NAV) {
      for (const item of group.items) expect(PLATFORM_PAGES.has(item.key)).toBe(false);
    }
  });

  it('OIDC 使用控制台入口且保留深链中已编码的查询参数', () => {
    const hash = hashFor('usage', { tab: 'log', account: 'A&B + 商务' });
    const login = new URL(oidcLoginUrl(hash), 'https://console.test');
    expect(login.pathname).toBe('/api/v1/auth/oidc/login');
    expect(login.searchParams.get('next')).toBe('/ui/' + hash);
    expect(parseHash(hash).params.get('account')).toBe('A&B + 商务');
    expect(new URL(oidcLoginUrl('//other.test'), login).searchParams.get('next')).toBe('/ui/#/gov-overview');
  });
});
