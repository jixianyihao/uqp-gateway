import { renderToStaticMarkup } from 'react-dom/server';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { GenieMessageItem, GenieSpaceItem } from '../../api/lakehouse/analytics';
import { toast } from '../../components';
import * as store from '../../store/appStore';
import { useAppStore } from '../../store/appStore';
import { SEED_WAREHOUSES } from '../../store/seed';
import { GenieAnswer, openAnswerQuery } from './GenieAnswer';
import { FollowUpActions, GenieConversation } from './GenieConversation';

const space: GenieSpaceItem = {
  id: 'a', tenantId: 'sales', name: '销售订单分析', description: '', owner: 'owner', domain: '销售',
  canEdit: false, canDelete: false, certified: false, deprecated: false, favorite: false, tags: [],
  cid: '80', engine: 'TRINO', catalog: 'lakehouse', schema: 'sales', tables: ['orders'],
  instructions: '', sampleQuestions: [], createdAt: '', updatedAt: '',
};
const reply: GenieMessageItem = {
  id: 'r', spaceId: 'a', account: 'me', question: '我的问题', answerText: '按区域和渠道统计转化率。',
  generatedSql: 'SELECT region, channel, pct FROM lakehouse.sales.orders',
  status: 'SUCCEEDED', durationMs: 128, engineMode: 'LLM_GATEWAY', createdAt: '',
  analysis: {
    context: {
      table: 'orders', groupBy: ['region', 'channel'],
      from: '2026-11-01', to: '2026-11-07',
    },
    formula: '成交订单 / 总订单 × 100%', valueColumn: 'pct', queryId: 'q-152',
  },
  result: {
    columns: [
      { name: 'region', type: 'varchar' }, { name: 'channel', type: 'varchar' },
      { name: 'PCT', type: 'decimal(5,2)' },
    ],
    rows: [['华东', '线上', '95.25'], ['华南', '门店', 90], ['华北', '门店', null]],
    rowCount: 3,
  },
};

const render = (change: Partial<GenieMessageItem> = {}, busy = false) => renderToStaticMarkup(
  <GenieAnswer space={space} message={{ ...reply, ...change }} busy={busy} onAsk={() => {}} />,
);

describe('conversational answer', () => {
  afterEach(() => { vi.restoreAllMocks(); });

  it('opens the original read-only statement only for the exact account, tenant, engine and catalog', () => {
    const warehouse = {
      ...SEED_WAREHOUSES[0], id: 'lake', cid: space.cid, engine: 'TRINO' as const, tags: { catalog: space.catalog },
    };
    const newTab = vi.fn().mockReturnValue('tab');
    const navigate = vi.fn();
    const state = {
      ...useAppStore.getState(), tenantId: space.tenantId, userAccount: reply.account,
      warehouses: [{ ...warehouse, id: 'wrong', tags: { catalog: 'another' } }, warehouse], newTab, navigate,
    };
    vi.spyOn(useAppStore, 'getState').mockReturnValue(state);
    vi.spyOn(toast, 'error').mockReturnValue('');
    openAnswerQuery({ ...space, tenantId: 'other' }, reply);
    openAnswerQuery(space, { ...reply, account: 'other' });
    openAnswerQuery({ ...space, catalog: 'other' }, reply);
    openAnswerQuery({ ...space, engine: 'SPARK' }, reply);
    openAnswerQuery(space, { ...reply, spaceId: 'other' });
    expect(newTab).not.toHaveBeenCalled();
    expect(navigate).not.toHaveBeenCalled();
    openAnswerQuery(space, reply);
    expect(newTab).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({
      warehouseId: 'lake', catalog: 'lakehouse', schema: 'sales', sql: reply.generatedSql, readOnly: true,
    }));
    expect(navigate).toHaveBeenCalledExactlyOnceWith('sql-editor');
  });

  it('plots percentage columns, shows dimensions, factual sources and SQL', () => {
    const html = render();
    expect(html).toContain('95.25%');
    expect(html).toContain('90%');
    expect(html).not.toContain('185.25%');
    expect(html).toContain('华东 · 线上');
    expect(html).toContain('华南 · 门店');
    expect(html).toContain('暂无值');
    expect(html).toContain('2026-11-01 至 2026-11-07');
    expect(html).toContain('成交订单 / 总订单 × 100%');
    expect(html).toContain('q-152');
    expect(html).toContain('复制 SQL');
    expect(html).toContain('在 SQL 编辑器打开');
    expect(html).toContain(reply.generatedSql);
    expect(html).not.toContain(reply.question);
  });

  it('distinguishes zero from missing data and never turns a ratio into a percentage twice', () => {
    const html = render({ result: { ...reply.result!, rows: [['华东', '线上', '0.5'], ['华南', '门店', 0]], rowCount: 2 } });
    expect(html).toContain('0.5%');
    expect(html).toContain('>0%<');
    expect(html).not.toContain('50%');
  });

  it('falls back to table view when the selected value column is absent or all null', () => {
    for (const valueColumn of ['missing', 'pct']) {
      const html = render({
        analysis: { ...reply.analysis!, valueColumn },
        result: { ...reply.result!, rows: [['华东', '线上', null]], rowCount: 1 },
      });
      expect(html).toContain('aria-label="问数结果"');
    }
  });

  it('displays scalar and grouped counts cleanly with dateColumn metadata', () => {
    const scalarHtml = render({
      analysis: { context: { metric: 'count' }, valueColumn: 'total_rows', formula: 'COUNT(*)' },
      result: { columns: [{ name: 'total_rows', type: 'bigint' }], rows: [[13500]], rowCount: 1 },
    });
    expect(scalarHtml).toContain('13,500 行');
    expect(scalarHtml).toContain('表格');

    const groupedHtml = render({
      analysis: {
        context: { metric: 'count', table: 'lakehouse.sales.orders', dateColumn: 'order_date', from: '2026-11-01', to: '2026-11-07', groupBy: ['region', 'channel'] },
        formula: 'COUNT(*)', valueColumn: 'total_rows',
      },
      result: {
        columns: [{ name: 'region', type: 'varchar' }, { name: 'channel', type: 'varchar' }, { name: 'total_rows', type: 'bigint' }],
        rows: [['华东', '线上', 420], ['华南', '门店', 210]], rowCount: 2,
      },
    });
    expect(groupedHtml).toContain('统计周期（order_date）');
    expect(groupedHtml).toContain('region、channel');
    expect(groupedHtml).toContain('华东 · 线上');
    expect(groupedHtml).toContain('420 行');
    expect(groupedHtml).not.toContain('lakehouse.sales.lakehouse');
  });

  it('keeps legacy table answers readable and makes preview limits explicit', () => {
    const html = render({
      analysis: undefined,
      result: { columns: [{ name: 'region', type: 'varchar' }], rows: [['华东']], rowCount: 3, truncated: true },
    });
    expect(html).toContain('aria-label="问数结果"');
    expect(html).toContain('仅展示');
    expect(html).not.toContain('统计周期');
  });

  it('renders space detail without external product hooks and renders generic follow-up actions', () => {
    const state = { ...useAppStore.getState(), tenantId: space.tenantId, userAccount: 'me' };
    vi.spyOn(store, 'useAppStore').mockImplementation(selector => selector(state));
    expect(renderToStaticMarkup(<GenieConversation space={{ ...space, tenantId: 'other' }} onBack={vi.fn()} />)).toBe('');
    const html = renderToStaticMarkup(<GenieConversation space={{ ...space, tables: ['lakehouse.sales.orders', 'lakehouse.sales.daily_revenue'] }} onBack={vi.fn()} />);
    expect(html).toContain('问数空间详情');
    expect(html).toContain('绑定表不会授予访问权');
    expect(html).toContain('统计 lakehouse.sales.orders 表总行数');
    expect(html).not.toContain('AresClaw');
    const actions = (pending: boolean) => renderToStaticMarkup(
      <FollowUpActions context={{ metric: 'count', groupBy: ['region'] }} onAsk={vi.fn()} pending={pending} />,
    );
    expect(actions(true)).toContain('指定日期范围');
    expect(actions(true)).not.toContain('整体呢？');
    expect(actions(false)).toContain('整体呢？');
    expect(actions(false)).toContain('按此范围追问');
  });

  it('shows only server choices before a query, including the complete follow-up and busy state', () => {
    const clarification = {
      status: 'NEEDS_CLARIFICATION', answerText: '请选择统计范围',
      analysis: { context: {}, choices: [{ label: '订单表 · 总行数', question: '统计 lakehouse.sales.orders 表总行数' }] },
    };
    const html = render(clarification, true);
    expect(html).toContain('订单表 · 总行数');
    expect(html).toContain('统计 lakehouse.sales.orders 表总行数');
    expect(html).toContain('disabled=""');
    expect(html).not.toContain('查看 SQL');
    expect(html).not.toContain('95.25%');
    expect(render(clarification)).not.toContain('disabled=""');
  });

  it('never renders stale results or a reply from another space', () => {
    const error = render({ status: 'FAILED', errorMessage: '无权访问' });
    expect(error).toContain('无权访问');
    expect(error).not.toContain('95.25%');
    expect(render({ spaceId: 'b' })).toBe('');
  });
});
