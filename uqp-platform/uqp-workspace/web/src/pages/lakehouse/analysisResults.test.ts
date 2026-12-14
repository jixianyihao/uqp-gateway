import { describe, expect, it } from 'vitest';
import type { DashboardItem, DashboardWidget, NotebookCell, NotebookItem } from '../../api/lakehouse/analytics';
import { cellDefinition, clearWidget, mergeCellRun, mergeWidgetRun } from './analysisResults';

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
