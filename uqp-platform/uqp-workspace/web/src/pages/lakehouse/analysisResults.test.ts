import { describe, expect, it } from 'vitest';
import type { DashboardItem, DashboardWidget, NotebookCell, NotebookItem } from '../../api/lakehouse/analytics';
import { cellDefinition, clearWidget, mergeCellRun, mergeWidgetRun, savedSqlCellId } from './analysisResults';

const sample = (value: number) => ({ columns: [{ name: 'amount', type: 'bigint' }], rows: [[value]], rowCount: 1 });
const cell = (id: string, amount: number): NotebookCell => ({
  id, cellType: 'SQL', title: '金额', position: 0, content: 'SELECT amount FROM orders', readOnly: true,
  lastResult: sample(amount), lastRowCount: 1, lastStatus: 'SUCCEEDED', lastDurationMs: 2,
});
const widget = (id: string, amount: number): DashboardWidget => ({
  id, dashboardId: 'd', widgetType: 'TABLE', title: '金额', position: 0, colSpan: 6,
  sql: 'SELECT amount FROM orders', cid: '1', engine: 'TRINO', catalog: 'c', schema: 's',
  markdown: '', config: {}, lastResult: sample(amount), lastRefreshedAt: 'today',
});

describe('shared assets keep outputs on the active page', () => {
  it('runs the clicked new SQL cell by its assigned ID after deletion and a save of identical cells', () => {
    const before = { id: 'nb', tenantId: 't', defaultCid: '17', defaultEngine: 'TRINO', defaultCatalog: 'mysql',
      defaultSchema: '', cells: [cell('kept', 1), cell('deleted', 2)] } as NotebookItem;
    const draft = { ...cellDefinition(cell('temporary', 0)), position: 3 };
    const first = { ...draft, id: 'new-a', position: 1, cid: '17', engine: 'TRINO', catalog: 'mysql', schema: '' };
    const second = { ...first, id: 'new-b', position: 2 };
    const saved = { ...before, cells: [cell('kept', 1), first, second] };
    const id = savedSqlCellId(before, saved, draft, 2);
    expect(id).toBe('new-b');
    const result = mergeCellRun(saved, { ...saved, cells: [cell('kept', 8), first, { ...second, lastResult: sample(9) }] }, id);
    expect(result.cells?.map((c) => c.lastResult?.rows)).toEqual([[[1]], undefined, [[9]]]);
    for (const change of [{ id: 'kept' }, { cellType: 'MARKDOWN' as const }, { content: 'SELECT 2' }, { cid: '42' }]) {
      expect(() => savedSqlCellId(before, { ...saved, cells: [cell('kept', 1), first, { ...second, ...change }] }, draft, 2)).toThrow();
    }
    expect(() => savedSqlCellId(before, { ...saved, cells: [] }, draft, 2)).toThrow();
  });

  it('keeps existing IDs even after reordering and never substitutes a different cell for a missing ID', () => {
    const a = cell('a', 1);
    const b = cell('b', 2);
    const before = { tenantId: 't', id: 'nb', cells: [a, b] } as NotebookItem;
    expect(savedSqlCellId(before, { ...before, cells: [b, a] }, a, 0)).toBe('a');
    expect(() => savedSqlCellId(before, { ...before, cells: [b] }, a, 0)).toThrow();
  });

  it('serializes only cell definitions even if the response contains new result fields', () => {
    const withResult = { ...cell('a', 100), lastError: { message: 'private' }, futureResultField: 'private' };
    expect(JSON.parse(JSON.stringify(cellDefinition(withResult)))).toEqual({
      id: 'a', cellType: 'SQL', title: '金额', position: 0, content: 'SELECT amount FROM orders', readOnly: true,
    });
  });

  it('keeps local outputs of unchanged cells and accepts the run target only', () => {
    const current = { tenantId: 't', id: 'nb', cells: [cell('a', 1), cell('b', 2)] } as NotebookItem;
    const response = { ...current, cells: [cell('a', 9), cell('b', 777)] };
    const merged = mergeCellRun(current, response, 'a');
    expect(merged.cells?.map((c) => c.lastResult?.rows)).toEqual([[[9]], [[2]]]);
    expect(mergeCellRun(current, { ...response, defaultCatalog: 'other' }, 'a').cells?.[1].lastResult).toBeUndefined();
    expect(() => mergeCellRun(current, { ...response, tenantId: 'other' }, 'a')).toThrow();
  });

  it('clears results after dataset changes, on a failed refresh or when opening another asset', () => {
    const current = { tenantId: 't', id: 'd', widgets: [widget('a', 2), widget('b', 3)] } as DashboardItem;
    const response = { ...current, widgets: [clearWidget(widget('a', 999)), clearWidget(widget('b', 777))] };
    const merged = mergeWidgetRun(current, response, 'a');
    expect(merged.widgets?.map((w) => w.lastResult?.rows)).toEqual([undefined, [[3]]]);
    response.widgets[1].queryId = 'another-query';
    expect(mergeWidgetRun(current, response, 'a').widgets?.[1].lastResult).toBeUndefined();
    expect(() => mergeWidgetRun(current, { ...response, id: 'another-dashboard' }, 'a')).toThrow();
  });
});
