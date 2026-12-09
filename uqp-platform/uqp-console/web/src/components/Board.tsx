import React, { useId } from 'react';
import { Tip } from './Tip';

export interface BoardColumn {
  label: string;
  tip?: string;
}

export const Board: React.FC<{
  firstLabel?: string;
  columns: ReadonlyArray<BoardColumn>;
  caption?: string;
  children?: React.ReactNode;
}> = ({ firstLabel, columns, caption, children }) => (
  <div className="board" role="group" aria-label={caption} style={{ '--board-cols': columns.length } as React.CSSProperties}>
    <div className="board-row board-head" aria-hidden="true">
      <div>{firstLabel || ''}</div>
      {columns.map((c, i) => (
        <div key={i}>
          {c.label}
          {c.tip ? <Tip helpKey={c.tip} label={`${c.label}说明`} /> : null}
        </div>
      ))}
    </div>
    {children}
  </div>
);

export const BoardRow: React.FC<{
  title: React.ReactNode;
  titleExtra?: React.ReactNode;
  sub?: React.ReactNode;
  actions?: React.ReactNode;
  note?: React.ReactNode;
  cells: ReadonlyArray<React.ReactNode>;
  labels?: ReadonlyArray<string>;
}> = ({ title, titleExtra, sub: subText, actions, note, cells, labels }) => {
  const id = useId();
  return (
    <section className="board-row" aria-labelledby={id}>
      <div className="board-name">
        <h3 id={id} className="board-group">
          {title}
          {titleExtra}
        </h3>
        {subText ? <span className="sub">{subText}</span> : null}
        {actions ? <div className="board-actions">{actions}</div> : null}
        {note}
      </div>
      {cells.map((c, i) => (
        <div key={i} className="board-cell">
          {labels && labels[i] ? <div className="cell-label">{labels[i]}</div> : null}
          {c}
        </div>
      ))}
    </section>
  );
};
