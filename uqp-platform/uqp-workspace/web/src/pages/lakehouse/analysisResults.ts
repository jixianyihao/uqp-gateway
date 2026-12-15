import type { DashboardItem, DashboardWidget, NotebookCell, NotebookItem } from '../../api/lakehouse/analytics';

// Allowlist the saved definition. Unknown response fields must not become part of a shared notebook.
export function cellDefinition(cell: NotebookCell): NotebookCell {
  const { id, position, cellType, title, content, cid, engine, catalog, schema, readOnly } = cell;
  return { id, position, cellType, title, content, cid, engine, catalog, schema, readOnly };
}

// PUT preserves existing IDs and assigns new ones in submitted order. A deletion may leave draft positions stale.
export function savedSqlCellId(before: NotebookItem, saved: NotebookItem, cell: NotebookCell, index: number): string {
  const existing = before.cells?.some((c) => c.id === cell.id);
  const target = existing ? saved.cells?.find((c) => c.id === cell.id) : saved.cells?.[index];
  if (!target?.id || target.cellType !== 'SQL' || target.content !== cell.content || target.readOnly !== cell.readOnly) {
    throw new Error('无法确认保存后的 SQL 单元，请核对笔记本后重试');
  }
  if (existing) return target.id;
  if (target.position !== index || before.cells?.some((c) => c.id === target.id) ||
      (target.cid || '') !== (cell.cid || before.defaultCid || '') ||
      target.engine !== (cell.engine || before.defaultEngine).toUpperCase() ||
      target.catalog !== (cell.catalog || before.defaultCatalog) || target.schema !== (cell.schema || before.defaultSchema)) {
    throw new Error('新单元位置或数据源已变化，请核对笔记本后重试');
  }
  return target.id;
}

export function clearWidget(widget: DashboardWidget): DashboardWidget {
  const { id, dashboardId, title, widgetType, position, colSpan, queryId, sql, cid, engine, catalog, schema, config, markdown } = widget;
  return { id, dashboardId, title, widgetType, position, colSpan, queryId, sql, cid, engine, catalog, schema, config, markdown };
}

export function mergeCellRun(current: NotebookItem, response: NotebookItem, cellId: string): NotebookItem {
  if (current.id !== response.id || current.tenantId !== response.tenantId) throw new Error('笔记本已切换，请重新打开');
  const defaultsChanged = current.defaultCatalog !== response.defaultCatalog || current.defaultSchema !== response.defaultSchema ||
    current.defaultCid !== response.defaultCid || current.defaultEngine !== response.defaultEngine;
  const prior = new Map(current.cells?.map((c) => [c.id, c]));
  return {
    ...response,
    cells: response.cells?.map((cell) => {
      if (cell.id === cellId) return cell;
      const previous = prior.get(cell.id);
      const definition = cellDefinition(cell);
      return !defaultsChanged && previous && JSON.stringify(cellDefinition(previous)) === JSON.stringify(definition)
        ? previous
        : definition;
    }),
  };
}

export function mergeWidgetRun(current: DashboardItem, response: DashboardItem, widgetId: string): DashboardItem {
  if (current.id !== response.id || current.tenantId !== response.tenantId) throw new Error('仪表板已切换，请重新打开');
  const prior = new Map(current.widgets?.map((w) => [w.id, w]));
  return {
    ...response,
    widgets: response.widgets?.map((widget) => {
      if (widget.id === widgetId) return widget;
      const previous = prior.get(widget.id);
      const definition = clearWidget(widget);
      return previous && JSON.stringify(clearWidget(previous)) === JSON.stringify(definition) ? previous : definition;
    }),
  };
}
