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
  id: 'a', tenantId: 'quality', name: '维测', description: '', owner: 'owner', domain: '',
  canEdit: false, canDelete: false, certified: false, deprecated: false, favorite: false, tags: [],
  cid: '80', engine: 'TRINO', catalog: 'datalake', schema: 'ods', tables: ['unlock_events'],
  instructions: '', sampleQuestions: [], createdAt: '', updatedAt: '',
};
const reply: GenieMessageItem = {
  id: 'r', spaceId: 'a', account: 'me', question: '我的问题', answerText: '按机型和系统版本统计。',
  generatedSql: 'SELECT model, os_build, attempts, pct FROM datalake.ods.unlock_events',
  status: 'SUCCEEDED', durationMs: 128, engineMode: 'SCHEMA', createdAt: '',
  analysis: {
    context: {
      table: 'unlock_events', metric: 'fingerprint_rate', groupBy: ['model', 'os_build'],
      from: '2026-11-01', to: '2026-11-07',
    },
    formula: '成功次数 / 尝试次数 × 100%', valueColumn: 'pct', queryId: 'q-152',
  },
  result: {
    columns: [
      { name: 'model', type: 'varchar' }, { name: 'os_build', type: 'varchar' },
      { name: 'attempts', type: 'bigint' }, { name: 'PCT', type: 'decimal(5,2)' },
    ],
    rows: [['A', '14.2', 20, '95.25'], ['A', '14.3', 10, 90], ['B', '14.3', 0, null]],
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
      warehouseId: 'lake', catalog: 'datalake', schema: 'ods', sql: reply.generatedSql, readOnly: true,
    }));
    expect(navigate).toHaveBeenCalledExactlyOnceWith('sql-editor');
  });

  it('plots the chosen percentage, shows both dimensions and reports factual sources and SQL', () => {
    const html = render();
    expect(html).toContain('95.25%');
    expect(html).toContain('90%');
    expect(html).not.toContain('185.25%');
    expect(html).toContain('A · 14.2');
    expect(html).toContain('A · 14.3');
    expect(html).toContain('暂无值');
    expect(html).toContain('2026-11-01 至 2026-11-07');
    expect(html).toContain('成功次数 / 尝试次数 × 100%');
    expect(html).toContain('q-152');
    expect(html).toContain('复制 SQL');
    expect(html).toContain('在 SQL 编辑器打开');
    expect(html).toContain(reply.generatedSql);
    expect(html).not.toContain(reply.question);
  });

  it('distinguishes zero from missing data and never turns a ratio into a percentage twice', () => {
    const html = render({ result: { ...reply.result!, rows: [['A', '14.2', 100, '0.5'], ['B', '14.3', 50, 0]], rowCount: 2 } });
    expect(html).toContain('0.5%');
    expect(html).toContain('>0%<');
    expect(html).not.toContain('50%');
  });

  it('does not silently plot attempts when the selected column is absent or null', () => {
    for (const valueColumn of ['missing', 'pct']) {
      const html = render({
        analysis: { ...reply.analysis!, valueColumn },
        result: { ...reply.result!, rows: [['A', '14.2', 20, null]], rowCount: 1 },
      });
      expect(html).toContain('aria-label="问数结果"');
      expect(html).not.toContain('>20%<');
    }
  });

  it('displays a scalar count from the result and keeps the raw table accessible', () => {
    const html = render({
      analysis: { context: { metric: 'count' }, valueColumn: 'total_rows', formula: 'COUNT(*)' },
      result: { columns: [{ name: 'total_rows', type: 'bigint' }], rows: [[13500]], rowCount: 1 },
    });
    expect(html).toContain('13,500');
    expect(html).toContain('表格');
  });

  it('explains the exact planner formula and preserves the date dimension in the returned order', () => {
    const html = render({
      analysis: {
        context: { metric: 'fingerprint_rate', table: 'datalake.ods.fingerprint', groupBy: ['model', 'os_build', 'dt'] },
        formula: 'SUM(successes) * 100.0 / NULLIF(SUM(attempts), 0)', valueColumn: 'pct',
      },
      result: {
        columns: [...reply.result!.columns, { name: 'dt', type: 'date' }],
        rows: [['A', '15.1', 140, 94.22, '2026-11-04']], rowCount: 1,
      },
    });
    expect(html).toContain('成功总次数 ÷ 尝试总次数 × 100%');
    expect(html).toContain('机型、系统版本、日期');
    expect(html).toContain('A · 15.1 · 2026-11-04');
    expect(html).not.toContain('datalake.ods.datalake');
  });

  it('keeps legacy table answers readable and makes preview limits explicit', () => {
    const html = render({
      analysis: undefined,
      result: { columns: [{ name: 'model', type: 'varchar' }], rows: [['A']], rowCount: 3, truncated: true },
    });
    expect(html).toContain('aria-label="问数结果"');
    expect(html).toContain('仅展示');
    expect(html).not.toContain('统计周期');
  });

  it('shows the latest OPPO launch cohort and device units without summing daily distincts', () => {
    const html = render({
      analysis: {
        context: { ...reply.analysis!.context, table: 'device_activation', metric: 'activations', brand: 'oppo', groupBy: ['model', 'dt'] },
        formula: 'COUNT(DISTINCT device_key)', valueColumn: 'activated',
      },
      result: {
        columns: [{ name: 'model', type: 'varchar' }, { name: 'dt', type: 'date' }, { name: 'activated', type: 'bigint' }],
        rows: [['OPPO Find X10', '2026-11-01', 2500], ['OPPO Find X10', '2026-11-02', 3200]], rowCount: 2,
      },
    });
    expect(html).toContain('OPPO 最新上市批次');
    expect(html).toContain('OPPO Find X10 · 2026-11-02');
    expect(html).toContain('3,200 台');
    expect(html).not.toContain('5,700');
  });

  it('keeps app rank and uses active instead of launches, reporting the weekly filter', () => {
    const html = render({
      analysis: { context: { ...reply.analysis!.context, metric: 'top_apps', table: 'app_weekly', groupBy: ['app'] } },
      result: {
        columns: [{ name: 'app', type: 'varchar' }, { name: 'launches', type: 'bigint' }, { name: 'active', type: 'bigint' }],
        rows: [['相机', 72001, 9632], ['相册', 80000, 9180]], rowCount: 2,
      },
    });
    expect(html).toContain('周结束日（week_end）');
    expect(html).toContain('应用活跃设备数 Top 5');
    expect(html).toContain('9,632 台');
    expect(html).not.toContain('72,001');
    expect(html.indexOf('相机')).toBeLessThan(html.indexOf('相册'));
  });

  it('plots low APR percentages on a labelled axis and refuses a mismatched count as a rate', () => {
    const analysis = {
      context: { ...reply.analysis!.context, metric: 'apr' as const, table: 'app_weekly', groupBy: ['os_build', 'app'] },
      valueColumn: 'affected_pct',
    };
    const result = {
      columns: [{ name: 'os_build', type: 'varchar' }, { name: 'app', type: 'varchar' },
        { name: 'active', type: 'bigint' }, { name: 'affected_pct', type: 'double' }],
      rows: [['B.31', '相机', 4000, 0.36], ['B.32', '相机', 5000, 0.16]], rowCount: 2,
    };
    const html = render({ analysis, result });
    for (const text of ['APR 异常设备占比', '崩溃或应用无响应', '周结束日', '图轴 0–0.4%', 'B.31 · 相机', '0.36%']) {
      expect(html).toContain(text);
    }
    expect(render({ result, analysis: { ...analysis, valueColumn: 'active' } })).toContain('aria-label="问数结果"');
  });

  it('renders cards for the bound tables and a weekly date picker without guessing a pending grouping', () => {
    const state = { ...useAppStore.getState(), tenantId: space.tenantId, userAccount: 'me' };
    vi.spyOn(store, 'useAppStore').mockImplementation(selector => selector(state));
    expect(renderToStaticMarkup(<GenieConversation space={{ ...space, tenantId: 'other' }} onBack={vi.fn()} />)).toBe('');
    const html = renderToStaticMarkup(<GenieConversation space={{ ...space, tables: ['app_weekly', 'device_activation'] }} onBack={vi.fn()} />);
    expect(html).toContain('专家详情');
    expect(html).toContain('复制专家 ID');
    expect(html).toContain('绑定表不会授予访问权');
    expect(html).toContain('上周 Top 5 应用有哪些？');
    expect(html).toContain('上周 OPPO 最新上市产品的激活量');
    expect(html).not.toContain('指纹解锁率');
    const actions = (pending: boolean) => renderToStaticMarkup(
      <FollowUpActions context={{ metric: 'apr', groupBy: ['os_build'] }} onAsk={vi.fn()} pending={pending} />,
    );
    expect(actions(true)).toContain('指定周结束日范围');
    expect(actions(true)).not.toContain('按应用呢？');
    expect(actions(false)).toContain('按应用呢？');
    expect(actions(false)).toContain('按此范围追问');
  });

  it('shows only server choices before a query, including the complete follow-up and busy state', () => {
    const clarification = {
      status: 'NEEDS_CLARIFICATION', answerText: '请选择统计范围',
      analysis: { context: {}, choices: [{ label: '最近一周', question: '按最近七天统计解锁率' }] },
    };
    const html = render(clarification, true);
    expect(html).toContain('最近一周');
    expect(html).toContain('按最近七天统计解锁率');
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
