import { renderToStaticMarkup } from 'react-dom/server';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { lakehouseApi, type GenieSpaceItem } from '../../api/lakehouseApi';
import * as store from '../../store/appStore';
import { GenieConversation } from './GenieConversation';
import { GenieQuickStart } from './GenieQuickStart';

const space: GenieSpaceItem = {
  id: 'ops', tenantId: 'one', name: '终端维测', description: '', owner: 'owner', domain: '',
  canEdit: false, canDelete: false, certified: true, deprecated: false, favorite: false, tags: [],
  cid: 'lake', engine: 'TRINO', catalog: 'datalake', schema: 'terminal_ops',
  tables: ['datalake.terminal_ops.app_weekly'], sampleQuestions: ['昨天的记录数', '昨天的记录数'],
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

  it('仅有专家查看权限时能直接提问，首屏仅显示绑定指标，不触发查询', () => {
    const ask = vi.spyOn(lakehouseApi, 'askGenie');
    const html = render(space);
    expect(html).toContain('aria-label="选择专家"');
    expect(html).toContain('专家常用问题');
    expect(html).toContain('直接提问');
    expect(html).toContain('快捷指标时间范围');
    expect(html).toContain('上周 Top 5 应用有哪些？');
    expect(html).toContain('上周 APR 稳定性如何？按版本统计');
    expect(html).not.toContain('指纹解锁率');
    expect(html.match(/>昨天的记录数<\/button>/g)).toHaveLength(1);
    expect(ask).not.toHaveBeenCalled();
  });

  it('其他业务表使用实际表名提供通用提问，不显示维测指标和周期', () => {
    const html = render({ ...space, tables: ['datalake.ops.daily_log'], sampleQuestions: [] });
    expect(html).toContain('统计 datalake.ops.daily_log 表总行数');
    expect(html).not.toContain('快捷指标时间范围');
    expect(html).not.toContain('APR');
  });

  it('跨租户或缺少个人身份时不渲染入口和预设问题', () => {
    expect(render({ ...space, tenantId: 'two' })).toBe('');
    expect(render(space, '')).toBe('');
  });
});
