import React from 'react';
import { Tip } from './Tip';

export interface Column<T> {
  label: React.ReactNode;
  tip?: string;
  key?: keyof T & string;
  render?: (row: T, index: number) => React.ReactNode;
  num?: boolean;
  priority?: 2 | 3;
  className?: string;
  width?: string;
  srLabel?: boolean;
  actionsCol?: boolean;
}

export interface DataTableProps<T> {
  columns: ReadonlyArray<Column<T> | null | undefined | false>;
  rows: ReadonlyArray<T>;
  rowKey?: (row: T, index: number) => string | number;
  caption?: string;
  rowClass?: (row: T) => string | undefined | null;
  actions?: (row: T, index: number) => React.ReactNode;
  empty?: React.ReactNode;
  summary?: ReadonlyArray<React.ReactNode>;
  footer?: React.ReactNode;
}

function labelText(lbl: React.ReactNode): string {
  return typeof lbl === 'string' ? lbl : '';
}

function colClass<T>(c: Column<T>, index: number): string {
  return [
    c.num ? 'num' : null,
    c.priority === 2 ? 'col-p2' : null,
    c.priority === 3 ? 'col-p3' : null,
    index === 0 ? 'cell-first' : null,
    c.actionsCol ? 'cell-actions' : null,
    c.className || null,
  ]
    .filter(Boolean)
    .join(' ');
}

export function DataTable<T>({
  columns,
  rows,
  rowKey,
  caption,
  rowClass,
  actions,
  empty,
  summary,
  footer,
}: DataTableProps<T>): React.ReactElement {
  const cols = columns.filter((c): c is Column<T> => Boolean(c));
  const all: Column<T>[] = actions ? [...cols, { label: '操作', srLabel: true, actionsCol: true }] : cols;

  if (!rows.length && empty !== undefined) {
    return (
      <div className="table-wrap">
        <div className="table-empty" role="status">
          {empty}
        </div>
      </div>
    );
  }

  return (
    <div className="table-wrap">
      <table className="table">
        {caption ? <caption className="sr-only">{caption}</caption> : null}
        <thead>
          <tr>
            {all.map((c, i) => (
              <th key={i} scope="col" className={colClass(c, i) || undefined} style={c.width ? { width: c.width } : undefined}>
                {c.srLabel ? (
                  <span className="sr-only">{c.label}</span>
                ) : c.tip ? (
                  <span className="th-tip">
                    {c.label}
                    <Tip helpKey={c.tip} label={`${labelText(c.label)}说明`} />
                  </span>
                ) : (
                  c.label
                )}
              </th>
            ))}
          </tr>
        </thead>
        <tbody>
          {rows.map((row, ri) => (
            <tr key={rowKey ? rowKey(row, ri) : ri} className={rowClass ? rowClass(row) || undefined : undefined}>
              {all.map((c, i) => {
                let content: React.ReactNode;
                if (c.actionsCol && actions) {
                  content = actions(row, ri);
                } else if (c.render) {
                  content = c.render(row, ri);
                } else if (c.key) {
                  const v = row[c.key];
                  content = v === null || v === undefined || v === '' ? '—' : String(v);
                } else {
                  content = '—';
                }
                return (
                  <td key={i} className={colClass(c, i) || undefined} data-label={labelText(c.label) || undefined}>
                    <div className="cell">{content}</div>
                  </td>
                );
              })}
            </tr>
          ))}
          {summary ? (
            <tr className="is-summary">
              {all.map((c, i) => {
                const v = summary[i];
                const isEmpty = v === undefined || v === null || v === '';
                const cls = [colClass(c, i), isEmpty ? 'is-empty-cell' : null].filter(Boolean).join(' ');
                return (
                  <td key={i} className={cls || undefined} data-label={labelText(c.label) || undefined}>
                    {v ?? ''}
                  </td>
                );
              })}
            </tr>
          ) : null}
        </tbody>
      </table>
      {footer ? <p className="table-foot">{footer}</p> : null}
    </div>
  );
}
