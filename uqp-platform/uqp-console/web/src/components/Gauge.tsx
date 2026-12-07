import React from 'react';
import { fmtClock } from '../lib/format';

export interface GaugeRaise {
  until?: string | null;
  original?: number | null;
}

export interface GaugeProps {
  title: string;
  used: number | null | undefined;
  limit: number | null | undefined;
  base?: number | null;
  fmt: (v: number) => string;
  raise?: GaugeRaise | null;
  note?: string | null;
  mark?: string;
  zeroText?: string;
}

export const Gauge: React.FC<GaugeProps> = ({
  title,
  used,
  limit,
  base,
  fmt,
  raise,
  note,
  mark = '上限',
  zeroText = '0（拒绝新查询）',
}) => {
  const unlimited = limit === null || limit === undefined;
  const zero = !unlimited && Number(limit) === 0;
  const hasUsed = used !== null && used !== undefined && Number.isFinite(Number(used));
  const u = hasUsed ? Number(used) : 0;
  let level: 'ok' | 'warn' | 'over' = 'ok';
  let pct = '';
  if (!unlimited && !zero && hasUsed) {
    if (u >= limit) level = 'over';
    else if (u / limit >= 0.8) level = 'warn';
    pct = `${Math.floor((u / limit) * 100)}%`;
  }
  const levelText = level === 'over' ? `已到${mark}` : level === 'warn' ? `接近${mark}` : '';

  const baseNum = base === null || base === undefined ? 0 : Number(base);
  const top = unlimited || zero ? 1 : Math.max(Number(limit), baseNum, u);
  const scale = top > 0 ? top / 0.8 : 1;
  const pos = (v: number) => Math.min(100, Math.max(0, (v / scale) * 100));
  const lp = unlimited || zero ? 0 : pos(Number(limit));
  const raised = Boolean(raise && base !== null && base !== undefined && Number(base) !== Number(limit));

  return (
    <div className={['gauge', `lvl-${level}`, unlimited ? 'is-unlimited' : null, zero ? 'is-zero' : null].filter(Boolean).join(' ')}>
      <div className="gauge-head">
        <span className="gauge-title">{title}</span>
        <span className="gauge-value">
          {hasUsed ? fmt(u) : '—'}
          {pct ? <span className="gauge-pct">{` · ${pct}`}</span> : null}
          {levelText ? <span className="gauge-level">{levelText}</span> : null}
          <span className="sr-only">
            {hasUsed ? '' : '，暂无数据'}
            {unlimited ? '，不限' : `，${mark} ${zero ? zeroText : fmt(Number(limit))}`}
          </span>
        </span>
      </div>
      <div className={unlimited ? 'gauge-rail is-unlimited' : 'gauge-rail'} aria-hidden="true">
        {!unlimited && !zero ? (
          <>
            {hasUsed ? <div className="gauge-fill" style={{ width: `${pos(u)}%` }} /> : null}
            {raised ? <div className="gauge-line is-base" style={{ left: `${pos(baseNum)}%` }} /> : null}
            <div className="gauge-line" style={{ left: `${lp}%` }} />
          </>
        ) : null}
      </div>
      <div className="gauge-marks" aria-hidden="true">
        {unlimited ? (
          <span className="gauge-mark-label at-start">不限</span>
        ) : zero ? (
          <span className="gauge-mark-label at-start">{`${mark} ${zeroText}`}</span>
        ) : (
          <span className={lp < 35 ? 'gauge-mark-label at-start' : 'gauge-mark-label'} style={{ left: `${lp}%` }}>
            {`${mark} ${fmt(Number(limit))}`}
          </span>
        )}
      </div>
      {raise ? (
        <p className="gauge-note is-raise">
          {`${raise.until ? `临时提额，到 ${fmtClock(raise.until)}` : '临时提额生效中'}（${
            raise.original === null || raise.original === undefined ? '原不限' : `原${mark} ${fmt(raise.original)}`
          }）`}
        </p>
      ) : null}
      {note ? <p className="gauge-note">{note}</p> : null}
    </div>
  );
};

export function gaugeLevel(used: number | null | undefined, limit: number | null | undefined): 'ok' | 'warn' | 'over' {
  if (limit === null || limit === undefined || Number(limit) === 0) return 'ok';
  if (used === null || used === undefined || !Number.isFinite(Number(used))) return 'ok';
  if (Number(used) >= Number(limit)) return 'over';
  return Number(used) / Number(limit) >= 0.8 ? 'warn' : 'ok';
}
