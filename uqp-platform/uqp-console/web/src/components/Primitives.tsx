import React, { useId, useRef } from 'react';
import { Button as BaseButton } from '@uqp/ui';
import { toast } from '../store/appStore';
import { Tip } from './Tip';

export type BtnKind = 'primary' | 'secondary' | 'danger' | 'text' | 'text-danger' | 'link' | 'ghost';

export interface BtnProps {
  children: React.ReactNode;
  onClick?: (e: React.MouseEvent<HTMLButtonElement>) => void;
  kind?: BtnKind;
  type?: 'button' | 'submit' | 'reset';
  disabled?: boolean;
  title?: string;
  ariaLabel?: string;
  className?: string;
  form?: string;
}

export const Btn: React.FC<BtnProps> = ({
  children,
  onClick,
  kind = 'secondary',
  type = 'button',
  disabled,
  title,
  ariaLabel,
  className,
  form,
}) => (
  <BaseButton
    type={type}
    form={form}
    className={['btn', `btn-${kind}`, className].filter(Boolean).join(' ')}
    onClick={onClick}
    disabled={disabled}
    title={title}
    aria-label={ariaLabel}
  >
    {children}
  </BaseButton>
);

export interface ActionButtonProps {
  label: string;
  onClick: () => void;
  kind?: BtnKind;
  disabled?: string | null | false;
  ariaLabel?: string;
}

export const ActionButton: React.FC<ActionButtonProps> = ({
  label,
  onClick,
  kind = 'text',
  disabled,
  ariaLabel,
}) => (
  <BaseButton
    type="button"
    className={`btn btn-${kind}`}
    onClick={() => (disabled ? toast(disabled) : onClick())}
    aria-label={ariaLabel}
    title={disabled || undefined}
    aria-disabled={disabled ? 'true' : undefined}
  >
    {label}
  </BaseButton>
);

export const Tag: React.FC<{ children: React.ReactNode }> = ({ children }) => (
  <span className="tag">{children}</span>
);

export type StatusKind = 'ok' | 'warn' | 'error' | 'off';

export const Status: React.FC<{ kind: StatusKind; children?: React.ReactNode }> = ({ kind, children }) => (
  <span className={kind === 'ok' ? 'status' : `status status-${kind}`}>{children}</span>
);

export const Sub: React.FC<{ children: React.ReactNode }> = ({ children }) => (
  <span className="sub">{children}</span>
);

export const Lines: React.FC<{ items: ReadonlyArray<React.ReactNode> }> = ({ items }) => (
  <div className="lines">
    {items
      .filter((x) => x !== null && x !== undefined && x !== false && x !== '')
      .map((x, i) => (
        <div key={i}>{x}</div>
      ))}
  </div>
);

export const RowActions: React.FC<{ children: React.ReactNode }> = ({ children }) => (
  <div className="row-actions">{children}</div>
);

export type PillKind = 'ok' | 'warn' | 'err' | 'info' | 'ded' | 'muted' | 'vip-p0' | 'vip-p1' | 'vip-p2';

export const Pill: React.FC<{ children: React.ReactNode; kind?: PillKind }> = ({ children, kind = 'muted' }) => (
  <span className={`pill pill-${kind}`}>{children}</span>
);

export const VipPill: React.FC<{ tier?: string | null }> = ({ tier }) => {
  const t = String(tier || 'NONE').toUpperCase();
  if (t === 'P0') return <Pill kind="vip-p0">VIP P0</Pill>;
  if (t === 'P1') return <Pill kind="vip-p1">VIP P1</Pill>;
  if (t === 'P2') return <Pill kind="vip-p2">VIP P2</Pill>;
  return <Pill kind="muted">普通</Pill>;
};

export const IsoPill: React.FC<{ mode?: string | null }> = ({ mode }) => {
  const m = String(mode || 'SHARED').toUpperCase();
  if (m === 'DEDICATED') return <Pill kind="ded">独占</Pill>;
  if (m === 'VIP_ELASTIC') return <Pill kind="info">VIP 弹性</Pill>;
  return <Pill kind="muted">共享</Pill>;
};

export interface NameCellProps {
  name: React.ReactNode;
  onOpen?: () => void;
  ariaLabel?: string;
  sub?: React.ReactNode;
  tags?: ReadonlyArray<React.ReactNode>;
}

export const NameCell: React.FC<NameCellProps> = ({ name, onOpen, ariaLabel, sub: subText, tags }) => {
  const visibleTags = (tags || []).filter(Boolean);
  return (
    <div>
      <div>
        {onOpen ? (
          <button type="button" className="name-link" onClick={onOpen} aria-label={ariaLabel}>
            {name}
          </button>
        ) : (
          <span className="name-text">{name}</span>
        )}
        {visibleTags.length ? (
          <>
            {' '}
            {visibleTags.map((t, i) => (
              <React.Fragment key={i}>{t}</React.Fragment>
            ))}
          </>
        ) : null}
      </div>
      {subText ? <span className="sub">{subText}</span> : null}
    </div>
  );
};

export interface SectionProps {
  title: string;
  tipKey?: string;
  note?: React.ReactNode;
  actions?: React.ReactNode;
  children?: React.ReactNode;
}

export const Section: React.FC<SectionProps> = ({ title, tipKey, note, actions, children }) => {
  const titleId = useId();
  return (
    <section className="section" aria-labelledby={titleId}>
      <div className="section-head">
        <div className="section-title-row">
          <h2 id={titleId} className="section-title">
            {title}
          </h2>
          {tipKey ? <Tip helpKey={tipKey} label={`${title}说明`} /> : null}
          {note ? <span className="section-note">{note}</span> : null}
        </div>
        {actions ? <div className="section-actions">{actions}</div> : null}
      </div>
      <div className="section-body">{children}</div>
    </section>
  );
};

export const Toolbar: React.FC<{ start?: React.ReactNode; end?: React.ReactNode }> = ({ start, end }) => (
  <div className="toolbar">
    <div className="toolbar-start">{start}</div>
    {end ? <div className="toolbar-end">{end}</div> : null}
  </div>
);

export const EmptyState: React.FC<{ message: React.ReactNode; action?: React.ReactNode }> = ({ message, action }) => (
  <div className="empty" role="status">
    <p>{message}</p>
    {action}
  </div>
);

export const EmptyContent: React.FC<{ message: React.ReactNode; action?: React.ReactNode }> = ({
  message,
  action,
}) => (
  <>
    <p>{message}</p>
    {action}
  </>
);

export const LoadingBlock: React.FC<{ text?: string }> = ({ text = '正在读取…' }) => (
  <p className="loading" role="status">
    {text}
  </p>
);

export const ErrorBlock: React.FC<{ err: unknown; retry?: () => void; what?: string }> = ({ err, retry, what }) => {
  const msg = (err instanceof Error && err.message) || '读取失败，请重试。';
  return (
    <div className="error-block" role="alert">
      <p>{what ? `无法读取${what}。${msg}` : msg}</p>
      {retry ? <Btn onClick={retry}>重试</Btn> : null}
    </div>
  );
};

export const Notice: React.FC<{
  children: React.ReactNode;
  kind?: 'warn' | 'error' | 'info';
  detail?: string;
}> = ({ children, kind = 'warn', detail }) => (
  <div className={kind === 'warn' ? 'notice' : `notice notice-${kind}`} role={kind === 'error' ? 'alert' : 'status'}>
    <span className="notice-text">{children}</span>
    {detail ? <Tip text={detail} label="原因" /> : null}
  </div>
);

export interface AttentionItem {
  level?: 'warn' | 'error';
  text: string;
  action?: { label: string; onClick?: () => void; href?: string };
}

export const Attention: React.FC<{ items: ReadonlyArray<AttentionItem | null | undefined | false> }> = ({ items }) => {
  const list = items.filter((x): x is AttentionItem => Boolean(x));
  if (!list.length) return null;
  return (
    <ul className="attention" aria-label="需要处理">
      {list.map((it, i) => (
        <li key={i}>
          <Status kind={it.level === 'error' ? 'error' : 'warn'} />
          <span className="attention-text">{it.text}</span>
          {it.action ? (
            it.action.href ? (
              <a href={it.action.href}>{it.action.label}</a>
            ) : (
              <Btn kind="text" onClick={it.action.onClick}>
                {it.action.label}
              </Btn>
            )
          ) : null}
        </li>
      ))}
    </ul>
  );
};

export const Legend: React.FC = () => (
  <div className="legend" aria-label="颜色说明">
    <Status kind="ok">正常</Status>
    <Status kind="warn">接近上限（≥80%）</Status>
    <Status kind="error">已到上限</Status>
  </div>
);

export type KvPair = [React.ReactNode, React.ReactNode] | null | undefined | false;

export const Kv: React.FC<{ pairs: ReadonlyArray<KvPair>; compact?: boolean }> = ({ pairs, compact = false }) => (
  <dl className={compact ? 'kv kv-compact' : 'kv'}>
    {pairs.filter((p): p is [React.ReactNode, React.ReactNode] => Boolean(p)).map(([k, v], i) => (
      <React.Fragment key={i}>
        <dt>{k}</dt>
        <dd>{v === null || v === undefined || v === '' ? '—' : v}</dd>
      </React.Fragment>
    ))}
  </dl>
);

export const Facts: React.FC<{ pairs: ReadonlyArray<KvPair> }> = ({ pairs }) => (
  <dl className="facts">
    {pairs.filter((p): p is [React.ReactNode, React.ReactNode] => Boolean(p)).map(([k, v], i) => (
      <React.Fragment key={i}>
        <dt>{k}</dt>
        <dd>{v === null || v === undefined || v === '' ? '—' : v}</dd>
      </React.Fragment>
    ))}
  </dl>
);

export interface TabItem {
  id: string;
  label: string;
}

export interface TabsProps {
  items: ReadonlyArray<TabItem | null | undefined | false>;
  active: string;
  onSelect: (id: string) => void;
  label?: string;
}

export const Tabs: React.FC<TabsProps> = ({ items, active, onSelect, label }) => {
  const list = items.filter((x): x is TabItem => Boolean(x));
  const btnRefs = useRef<Record<string, HTMLButtonElement | null>>({});
  const current = list.some((t) => t.id === active) ? active : list[0]?.id || '';

  return (
    <div className="tabs" role="tablist" aria-label={label}>
      {list.map((t) => (
        <button
          key={t.id}
          ref={(el) => {
            btnRefs.current[t.id] = el;
          }}
          type="button"
          role="tab"
          className="tab"
          aria-selected={t.id === current}
          tabIndex={t.id === current ? 0 : -1}
          onClick={() => onSelect(t.id)}
          onKeyDown={(e) => {
            if (e.key !== 'ArrowRight' && e.key !== 'ArrowLeft') return;
            e.preventDefault();
            const ids = list.map((x) => x.id);
            const i = ids.indexOf(current);
            const next = ids[(i + (e.key === 'ArrowRight' ? 1 : ids.length - 1)) % ids.length];
            onSelect(next);
            btnRefs.current[next]?.focus();
          }}
        >
          {t.label}
        </button>
      ))}
    </div>
  );
};

export interface KpiItem {
  label: string;
  value: React.ReactNode;
  sub?: React.ReactNode;
  accent?: string;
  onClick?: () => void;
  /** 值是标识符而不是数字时用小字号，避免撑破指标卡的节奏。 */
  compact?: boolean;
}

export const KpiRow: React.FC<{ items: ReadonlyArray<KpiItem | null | undefined | false> }> = ({ items }) => (
  <div className="kpi-grid">
    {items.filter((x): x is KpiItem => Boolean(x)).map((it, i) => {
      const style = it.accent ? ({ '--kpi-accent': it.accent } as React.CSSProperties) : undefined;
      const valueClass = it.compact ? 'kpi-value is-compact' : 'kpi-value';
      if (it.onClick) {
        return (
          <button key={i} type="button" className="kpi-card is-clickable" style={style} onClick={it.onClick}>
            <span className="kpi-label">{it.label}</span>
            <span className={valueClass}>{it.value}</span>
            {it.sub ? <span className="kpi-sub">{it.sub}</span> : null}
          </button>
        );
      }
      return (
        <div key={i} className="kpi-card" style={style}>
          <span className="kpi-label">{it.label}</span>
          <span className={valueClass}>{it.value}</span>
          {it.sub ? <span className="kpi-sub">{it.sub}</span> : null}
        </div>
      );
    })}
  </div>
);

export interface CardProps {
  title?: string;
  sub?: React.ReactNode;
  tipKey?: string;
  actions?: React.ReactNode;
  flush?: boolean;
  children?: React.ReactNode;
}

export const Card: React.FC<CardProps> = ({ title, sub: subText, tipKey, actions, flush = false, children }) => (
  <section className="uqp-card">
    {title || actions ? (
      <div className="uqp-card-head">
        <div className="uqp-card-head-text">
          {title ? <h2 className="uqp-card-title">{title}</h2> : null}
          {tipKey ? <Tip helpKey={tipKey} label={`${title || ''}说明`} /> : null}
          {subText ? <span className="uqp-card-sub">{subText}</span> : null}
        </div>
        {actions ? <div className="uqp-card-actions">{actions}</div> : null}
      </div>
    ) : null}
    <div className={flush ? 'uqp-card-body is-flush' : 'uqp-card-body'}>{children}</div>
  </section>
);

export const MiniBar: React.FC<{
  label?: string;
  valueText?: string;
  pct?: number;
  level?: 'primary' | 'ok' | 'warn' | 'err';
}> = ({ label, valueText = '—', pct = 0, level = 'primary' }) => {
  const clamped = Math.max(0, Math.min(100, Number.isFinite(Number(pct)) ? Number(pct) : 0));
  return (
    <div className="mini-bar-wrap">
      <div className="mini-bar-meta">
        <span>{label || ''}</span>
        <span className="mini-bar-value">{valueText}</span>
      </div>
      <div className="mini-bar">
        <div
          className={level !== 'primary' ? `mini-bar-fill is-${level}` : 'mini-bar-fill'}
          style={{ width: `${clamped}%` }}
        />
      </div>
    </div>
  );
};

export const DiffTable: React.FC<{ rows: ReadonlyArray<[string, React.ReactNode, React.ReactNode]> }> = ({ rows }) => (
  <table className="diff-table">
    <thead>
      <tr>
        <th>字段</th>
        <th>变更前</th>
        <th>变更后</th>
      </tr>
    </thead>
    <tbody>
      {rows.map(([field, beforeVal, afterVal], i) => (
        <tr key={i}>
          <td className="strong">{field}</td>
          <td>
            <span className="diff-old">{beforeVal}</span>
          </td>
          <td>
            <span className="diff-new">{afterVal}</span>
          </td>
        </tr>
      ))}
    </tbody>
  </table>
);

export interface PageLayoutProps {
  title: string;
  desc?: string;
  tipKey?: string;
  crumbs?: string[];
  actions?: React.ReactNode;
  children?: React.ReactNode;
}

export const PageLayout: React.FC<PageLayoutProps> = ({ title, desc, tipKey, crumbs, actions, children }) => {
  // 面包屑末项常与标题同名，标题已经写了一遍，这里不再重复。
  const trail = (crumbs || []).filter((c) => c !== title);
  return (
    <div className="page">
      <div className="page-head">
        <div className="page-head-text">
          {trail.length ? (
            <div className="page-crumbs">
              {trail.map((c, i) => (
                <React.Fragment key={i}>
                  {i > 0 ? (
                    <span className="page-crumb-sep" aria-hidden="true">
                      ›
                    </span>
                  ) : null}
                  <span className="page-crumb">{c}</span>
                </React.Fragment>
              ))}
            </div>
          ) : null}
          <div className="page-title-row">
            <h1 className="page-title" tabIndex={-1}>
              {title}
            </h1>
            {tipKey ? <Tip helpKey={tipKey} label={`${title}说明`} /> : null}
          </div>
          {desc ? <p className="page-desc">{desc}</p> : null}
        </div>
        <div className="page-actions" hidden={!actions}>
          {actions}
        </div>
      </div>
      <div className="page-body">{children}</div>
    </div>
  );
};
