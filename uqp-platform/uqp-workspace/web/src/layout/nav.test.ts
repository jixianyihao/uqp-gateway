import { describe, expect, it } from 'vitest';
import { VALID_ROUTES } from '../lib/router';
import { getNavGroups } from './nav';

describe('Workspace navigation', () => {
  const fullCaps = { dashboards: true, notebooks: true, jobs: true, lakehouseFull: true };

  it('includes every Workspace route and keeps data approvals in the engineering group', () => {
    const groups = getNavGroups(fullCaps);
    expect(groups.map((g) => g.label)).toEqual([null, '数据分析', '湖仓 SQL', '数据工程', 'AI 与机器学习']);
    expect(groups.find((g) => g.label === '数据工程')?.items.map((item) => item.id)).toContain('approvals');
    const routes = groups.flatMap((g) => g.items.map((item) => item.id)).filter((id) => id !== 'new');
    expect(new Set(routes)).toEqual(VALID_ROUTES);
  });

  it('keeps the reduced SQL-only mode available', () => {
    const groups = getNavGroups({ ...fullCaps, lakehouseFull: false });
    expect(groups.map((g) => g.label)).toEqual([null, '湖仓 SQL']);
    expect(groups[0].items.map((item) => item.id)).toEqual(['new', 'workspace', 'recents', 'catalog']);
  });
});
