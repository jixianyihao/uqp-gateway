import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { Icon } from '../icons/Icon';

const cx = (...parts: Array<string | false | null | undefined>) => parts.filter(Boolean).join(' ');

export interface GridColumn {
  name: string;
  type?: string;
}

export type SortDirection = 'asc' | 'desc';
export interface GridSort {
  column: number;
  dir: SortDirection;
}

export interface DataGridProps {
  columns: GridColumn[];
  /** 位置数组，顺序与 columns 一致。 */
  rows: unknown[][];
  rowHeight?: number;
  /** 不传时按列名估算。 */
  columnWidths?: number[];
  onColumnWidthsChange?: (widths: number[]) => void;
  sort?: GridSort | null;
  onSortChange?: (sort: GridSort | null) => void;
  selectedRow?: number | null;
  onRowClick?: (index: number) => void;
  formatCell?: (value: unknown, column: GridColumn, rowIndex: number, colIndex: number) => React.ReactNode;
  emptyText?: string;
  ariaLabel?: string;
  className?: string;
  minColumnWidth?: number;
  maxColumnWidth?: number;
  overscan?: number;
}

const NUMERIC = /int|double|decimal|float|numeric|real/i;

export const isNumericType = (type?: string) => Boolean(type && NUMERIC.test(type));

function compareValues(a: unknown, b: unknown): number {
  const aNull = a === null || a === undefined;
  const bNull = b === null || b === undefined;
  if (aNull || bNull) return aNull && bNull ? 0 : aNull ? -1 : 1;
  if (typeof a === 'number' && typeof b === 'number') return a - b;
  if (typeof a === 'boolean' && typeof b === 'boolean') return Number(a) - Number(b);
  return String(a).localeCompare(String(b), undefined, { numeric: true, sensitivity: 'base' });
}

function cellText(value: unknown): string {
  if (value === null || value === undefined) return 'null';
  if (typeof value === 'object') return JSON.stringify(value);
  return String(value);
}

/** 虚拟滚动的结果网格：30px 表头、25px 数据行、52px 行号列。 */
export const DataGrid: React.FC<DataGridProps> = ({
  columns,
  rows,
  rowHeight = 25,
  columnWidths,
  onColumnWidthsChange,
  sort: sortProp,
  onSortChange,
  selectedRow,
  onRowClick,
  formatCell,
  emptyText = 'No data',
  ariaLabel,
  className,
  minColumnWidth = 96,
  maxColumnWidth = 360,
  overscan = 12,
}) => {
  const containerRef = useRef<HTMLDivElement | null>(null);
  const [scrollTop, setScrollTop] = useState(0);
  const [viewportHeight, setViewportHeight] = useState(480);

  const signature = useMemo(() => columns.map((c) => c.name).join('\u0001'), [columns]);
  const estimate = useCallback(
    (col: GridColumn) => Math.max(minColumnWidth, Math.min(maxColumnWidth, col.name.length * 8 + 56)),
    [minColumnWidth, maxColumnWidth],
  );
  const [internalWidths, setInternalWidths] = useState<number[]>(() => columns.map(estimate));
  useEffect(() => {
    setInternalWidths(columns.map(estimate));
    setScrollTop(0);
    if (containerRef.current) containerRef.current.scrollTop = 0;
  }, [signature, estimate]); // eslint-disable-line react-hooks/exhaustive-deps

  const widths = columnWidths ?? internalWidths;

  const [internalSort, setInternalSort] = useState<GridSort | null>(null);
  const sort = sortProp !== undefined ? sortProp : internalSort;
  const applySort = useCallback(
    (next: GridSort | null) => {
      if (sortProp === undefined) setInternalSort(next);
      onSortChange?.(next);
    },
    [sortProp, onSortChange],
  );
  const toggleSort = (colIndex: number) => {
    if (!sort || sort.column !== colIndex) applySort({ column: colIndex, dir: 'asc' });
    else if (sort.dir === 'asc') applySort({ column: colIndex, dir: 'desc' });
    else applySort(null);
  };

  const sortedRows = useMemo(() => {
    if (!sort) return rows;
    const { column, dir } = sort;
    const factor = dir === 'asc' ? 1 : -1;
    return [...rows].sort((a, b) => compareValues(a[column], b[column]) * factor);
  }, [rows, sort]);

  useEffect(() => {
    const el = containerRef.current;
    if (!el) return;
    const update = () => setViewportHeight(el.clientHeight || 480);
    update();
    if (typeof ResizeObserver === 'undefined') return;
    const ro = new ResizeObserver(update);
    ro.observe(el);
    return () => ro.disconnect();
  }, []);

  const start = Math.max(0, Math.floor(scrollTop / rowHeight) - overscan);
  const end = Math.min(sortedRows.length, Math.ceil((scrollTop + viewportHeight) / rowHeight) + overscan);
  const visible: number[] = [];
  for (let i = start; i < end; i += 1) visible.push(i);

  const totalWidth = widths.reduce((sum, w) => sum + w, 0) + 52;

  const startResize = (e: React.PointerEvent, colIndex: number) => {
    e.preventDefault();
    e.stopPropagation();
    const startX = e.clientX;
    const startWidth = widths[colIndex] ?? minColumnWidth;
    const onMove = (ev: PointerEvent) => {
      const next = Math.max(60, Math.min(900, startWidth + ev.clientX - startX));
      const updated = widths.map((w, i) => (i === colIndex ? next : w));
      if (columnWidths === undefined) setInternalWidths(updated);
      onColumnWidthsChange?.(updated);
    };
    const onUp = () => {
      window.removeEventListener('pointermove', onMove);
      window.removeEventListener('pointerup', onUp);
      document.body.style.cursor = '';
      document.body.style.userSelect = '';
    };
    document.body.style.cursor = 'col-resize';
    document.body.style.userSelect = 'none';
    window.addEventListener('pointermove', onMove);
    window.addEventListener('pointerup', onUp);
  };

  return (
    <div
      ref={containerRef}
      role="grid"
      aria-label={ariaLabel}
      aria-rowcount={sortedRows.length}
      aria-colcount={columns.length}
      className={cx('db-grid', className)}
      onScroll={(e) => setScrollTop(e.currentTarget.scrollTop)}
    >
      <div className="db-grid__header" style={{ width: totalWidth }}>
        <div className="db-grid__hcell db-grid__rownum" />
        {columns.map((col, i) => (
          <div
            key={`${col.name}-${i}`}
            role="columnheader"
            aria-sort={sort?.column === i ? (sort.dir === 'asc' ? 'ascending' : 'descending') : 'none'}
            title={col.type ? `${col.name} (${col.type})` : col.name}
            className={cx(
              'db-grid__hcell',
              'db-grid__hcell--sortable',
              isNumericType(col.type) && 'db-grid__hcell--num',
            )}
            style={{ width: widths[i] }}
            onClick={() => toggleSort(i)}
          >
            <span className="db-grid__hcell-title">{col.name}</span>
            {sort?.column === i ? (
              <span className="db-grid__sort">
                <Icon name={sort.dir === 'asc' ? 'sort-asc' : 'sort-desc'} size={12} />
              </span>
            ) : null}
            <span className="db-grid__resize" onPointerDown={(e) => startResize(e, i)} onClick={(e) => e.stopPropagation()} />
          </div>
        ))}
      </div>
      <div className="db-grid__body" style={{ height: sortedRows.length * rowHeight, width: totalWidth }}>
        {sortedRows.length === 0 ? (
          <div style={{ padding: 24, color: 'var(--db-text-subtle)' }}>{emptyText}</div>
        ) : (
          visible.map((rowIndex) => {
            const row = sortedRows[rowIndex];
            return (
              <div
                key={rowIndex}
                role="row"
                aria-rowindex={rowIndex + 1}
                className={cx('db-grid__row', selectedRow === rowIndex && 'db-grid__row--selected')}
                style={{ top: rowIndex * rowHeight, width: totalWidth }}
                onClick={() => onRowClick?.(rowIndex)}
              >
                <div className="db-grid__cell db-grid__rownum">{rowIndex + 1}</div>
                {columns.map((col, colIndex) => {
                  const value = row[colIndex];
                  const isNull = value === null || value === undefined;
                  const text = cellText(value);
                  return (
                    <div
                      key={colIndex}
                      role="gridcell"
                      title={text.length > 24 ? text : undefined}
                      className={cx(
                        'db-grid__cell',
                        isNumericType(col.type) && 'db-grid__cell--num',
                        isNull && 'db-grid__cell--null',
                        typeof value === 'boolean' && 'db-grid__cell--bool',
                      )}
                      style={{ width: widths[colIndex] }}
                    >
                      <span className="db-grid__cell-text">
                        {formatCell ? formatCell(value, col, rowIndex, colIndex) : text}
                      </span>
                    </div>
                  );
                })}
              </div>
            );
          })
        )}
      </div>
    </div>
  );
};
