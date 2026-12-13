import { describe, expect, it } from 'vitest';
import { getNavGroups } from './nav';
import { VALID_ROUTES } from '../lib/router';

describe('role and capability aware navigation', () => {
  const fullCaps = {
    governance: true,
    dashboards: true,
    notebooks: true,
    jobs: true,
    lakehouseFull: true,
  };

  it('shows full lakehouse groups for regular members without governance groups', () => {
    const groups = getNavGroups('member', fullCaps);
    expect(groups.map((g) => g.label)).toEqual([null, '数据分析', '湖仓 SQL', '数据工程', 'AI 与机器学习']);
  });

  it('adds tenant governance group for tenant_admin', () => {
    const groups = getNavGroups('tenant_admin', fullCaps);
    expect(groups.map((g) => g.label)).toEqual([null, '数据分析', '湖仓 SQL', '数据工程', 'AI 与机器学习', '租户治理']);
  });

  it('adds both tenant and platform governance groups for platform_admin', () => {
    const groups = getNavGroups('platform_admin', fullCaps);
    expect(groups.map((g) => g.label)).toEqual([
      null,
      '数据分析',
      '湖仓 SQL',
      '数据工程',
      'AI 与机器学习',
      '租户治理',
      '平台治理',
    ]);
  });

  it('hides governance groups when governance capability is disabled', () => {
    const groups = getNavGroups('platform_admin', { ...fullCaps, governance: false });
    expect(groups.map((g) => g.label)).toEqual([null, '数据分析', '湖仓 SQL', '数据工程', 'AI 与机器学习']);
  });

  it('shows only governance groups when running standalone on uqp-console (workspace=false)', () => {
    const consoleCaps = {
      workspace: false,
      governance: true,
      dashboards: false,
      notebooks: false,
      jobs: false,
      lakehouseFull: false,
    };
    expect(getNavGroups('platform_admin', consoleCaps).map((g) => g.label)).toEqual(['租户治理', '平台治理']);
    expect(getNavGroups('tenant_admin', consoleCaps).map((g) => g.label)).toEqual(['租户治理']);
  });

  it('every navigable item (except new menu trigger) maps to a registered route', () => {
    const groups = getNavGroups('platform_admin', fullCaps);
    for (const group of groups) {
      for (const item of group.items) {
        if (item.id === 'new') continue;
        expect(VALID_ROUTES.has(item.id)).toBe(true);
      }
    }
  });
});
