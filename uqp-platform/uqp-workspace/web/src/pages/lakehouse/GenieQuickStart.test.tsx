import { renderToStaticMarkup } from 'react-dom/server';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { lakehouseApi, type GenieSpaceItem } from '../../api/lakehouseApi';
import * as store from '../../store/appStore';
import { GenieConversation } from './GenieConversation';
import { GenieQuickStart } from './GenieQuickStart';

const space: GenieSpaceItem = {
  id: 'sales-space', tenantId: 'one', name: '销售订单分析', description: '', owner: 'owner', domain: '销售',
  canEdit: false, canDelete: false, certified: true, deprecated: false, favorite: false, tags: [],
  cid: 'lake', engine: 'TRINO', catalog: 'lakehouse', schema: 'sales',
  tables: ['lakehouse.sales.orders'], sampleQuestions: ['昨天的记录数', '昨天的记录数'],
  instructions: '', createdAt: '', updatedAt: '',
};

function render(item: GenieSpaceItem, account = 'analyst') {
  const state = { ...store.useAppStore.getState(), tenantId: 'one', userAccount: account };
  vi.spyOn(store, 'useAppStore').mockImplementation(selector => selector(state));
  return renderToStaticMarkup(
    <GenieConversation space={item} onBack={vi.fn()} renderStart={ask => (
      <GenieQuickStart spaces={[item]} space={item} onAsk={ask}
        draft="" onSelect={vi.fn()} onDraft={vi.fn()} />
    )} />,
  );
}

describe('问数首页', () => {
  afterEach(() => { vi.restoreAllMocks(); });

  it('仅有问数空间查看权限时能直接提问，且预设问题去重不自动触发查询', () => {
    const ask = vi.spyOn(lakehouseApi, 'askGenie');
    const html = render(space);
    expect(html).toContain('aria-label="选择问数空间"');
    expect(html).toContain('问数空间常用问题');
    expect(html).toContain('直接提问');
    expect(html.match(/>昨天的记录数<\/button>/g)).toHaveLength(1);
    expect(ask).not.toHaveBeenCalled();
  });

  it('未配预设问题时按实际绑定表提供通用总行数提问', () => {
    const html = render({ ...space, tables: ['lakehouse.sales.daily_revenue'], sampleQuestions: [] });
    expect(html).toContain('统计 lakehouse.sales.daily_revenue 表总行数');
  });

  it('跨租户或缺少个人身份时不渲染入口和预设问题', () => {
    expect(render({ ...space, tenantId: 'two' })).toBe('');
    expect(render(space, '')).toBe('');
  });
});
