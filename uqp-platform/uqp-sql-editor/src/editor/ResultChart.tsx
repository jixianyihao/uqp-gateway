import React, { useEffect, useMemo, useRef, useState } from 'react';
import { Dropdown, Menu, MenuItem, Segmented, Select, SelectOption } from '../components';
import { Icon, type IconName } from '../icons/Icon';
import { formatNumber } from '../lib/format';
import type { QueryResult } from '../mock/types';
import type { ChartConfig, ChartType } from '../store/types';

const PALETTE = [
  'var(--db-viz-category-1)',
  'var(--db-viz-category-2)',
  'var(--db-viz-category-3)',
  'var(--db-viz-category-4)',
  'var(--db-viz-category-5)',
  'var(--db-viz-category-6)',
  'var(--db-viz-category-7)',
  'var(--db-viz-category-8)',
  'var(--db-viz-category-9)',
  'var(--db-viz-category-10)',
];

const CHART_TYPES: Array<{ value: ChartType; label: string; icon: IconName }> = [
  { value: 'bar', label: 'Bar', icon: 'chart-bar' },
  { value: 'line', label: 'Line', icon: 'chart-line' },
  { value: 'area', label: 'Area', icon: 'chart-area' },
  { value: 'pie', label: 'Pie', icon: 'chart-pie' },
  { value: 'scatter', label: 'Scatter', icon: 'chart-scatter' },
];

const MAX_CATEGORIES = 40;

interface Series {
  name: string;
  color: string;
  values: number[];
}

interface ChartData {
  categories: string[];
  series: Series[];
}

const toNumber = (value: unknown): number => {
  const parsed = typeof value === 'number' ? value : Number(value);
  return Number.isFinite(parsed) ? parsed : 0;
};

function buildData(result: QueryResult, config: ChartConfig): ChartData {
  const xIndex = config.x ?? 0;
  const yIndexes = config.y;
  if (!yIndexes.length || xIndex < 0 || xIndex >= result.columns.length) return { categories: [], series: [] };

  const categories: string[] = [];
  const categoryIndex = new Map<string, number>();
  const seriesNames: string[] = [];
  const seriesIndex = new Map<string, number>();
  const values: number[][] = [];

  const categorySlot = () => {
    const slot = categories.length;
    categories.push('');
    for (const series of values) series.push(0);
    return slot;
  };
  const seriesSlot = (name: string) => {
    const slot = seriesNames.length;
    seriesNames.push(name);
    values.push(new Array<number>(categories.length).fill(0));
    return slot;
  };

  for (const row of result.rows) {
    const label = String(row[xIndex] ?? 'null');
    let ci = categoryIndex.get(label);
    if (ci === undefined) {
      ci = categorySlot();
      categoryIndex.set(label, ci);
      categories[ci] = label;
    }
    if (config.group !== null && config.group !== undefined) {
      const name = String(row[config.group] ?? 'null');
      let si = seriesIndex.get(name);
      if (si === undefined) {
        si = seriesSlot(name);
        seriesIndex.set(name, si);
      }
      values[si][ci] += toNumber(row[yIndexes[0]]);
    } else {
      yIndexes.forEach((yIndex) => {
        const name = result.columns[yIndex]?.name ?? `column ${yIndex}`;
        let si = seriesIndex.get(name);
        if (si === undefined) {
          si = seriesSlot(name);
          seriesIndex.set(name, si);
        }
        values[si][ci] += toNumber(row[yIndex]);
      });
    }
  }

  let order = categories.map((_, index) => index);
  if (order.length > MAX_CATEGORIES) {
    const first = values[0] ?? [];
    order = [...order].sort((a, b) => (first[b] ?? 0) - (first[a] ?? 0)).slice(0, MAX_CATEGORIES);
  }

  return {
    categories: order.map((index) => categories[index]),
    series: seriesNames.map((name, si) => ({
      name,
      color: PALETTE[si % PALETTE.length],
      values: order.map((index) => values[si][index] ?? 0),
    })),
  };
}

function niceMax(value: number): number {
  if (value <= 0) return 1;
  const magnitude = 10 ** Math.floor(Math.log10(value));
  const normalized = value / magnitude;
  const step = normalized <= 1 ? 1 : normalized <= 2 ? 2 : normalized <= 5 ? 5 : 10;
  return step * magnitude;
}

const truncate = (text: string, max: number) => (text.length > max ? `${text.slice(0, max - 1)}…` : text);

export interface ResultChartProps {
  result: QueryResult;
  config: ChartConfig;
  onConfigChange: (config: ChartConfig) => void;
}

export const ResultChart: React.FC<ResultChartProps> = ({ result, config, onConfigChange }) => {
  const hostRef = useRef<HTMLDivElement | null>(null);
  const [size, setSize] = useState({ width: 640, height: 280 });

  useEffect(() => {
    const el = hostRef.current;
    if (!el) return;
    const update = () => setSize({ width: Math.max(240, el.clientWidth - 24), height: Math.max(180, el.clientHeight - 24) });
    update();
    if (typeof ResizeObserver === 'undefined') return;
    const observer = new ResizeObserver(update);
    observer.observe(el);
    return () => observer.disconnect();
  }, []);

  const data = useMemo(() => buildData(result, config), [result, config]);
  const columnOptions: SelectOption[] = useMemo(
    () => result.columns.map((column, index) => ({ value: String(index), label: column.name })),
    [result],
  );

  const numericColumns = useMemo(
    () =>
      result.columns
        .map((column, index) => ({ column, index }))
        .filter(({ column }) => /int|double|decimal|float|numeric/i.test(column.type)),
    [result],
  );

  const toggleY = (index: number) => {
    const next = config.y.includes(index) ? config.y.filter((item) => item !== index) : [...config.y, index];
    onConfigChange({ ...config, y: next });
  };

  const pad = { left: 56, right: 16, top: 16, bottom: 40 };
  const plotWidth = Math.max(80, size.width - pad.left - pad.right);
  const plotHeight = Math.max(60, size.height - pad.top - pad.bottom);
  const allValues = data.series.flatMap((series) => series.values);
  const rawMax = allValues.length ? Math.max(...allValues) : 0;
  const rawMin = allValues.length ? Math.min(...allValues) : 0;
  const useZeroBaseline = config.type === 'bar' || config.type === 'area' || config.type === 'pie';
  const yMax = useZeroBaseline ? niceMax(rawMax) : niceMax(rawMax === rawMin ? rawMax + 1 : rawMax);
  const yMin = useZeroBaseline ? 0 : Math.min(0, rawMin);
  const yScale = (value: number) => plotHeight - ((value - yMin) / (yMax - yMin || 1)) * plotHeight;
  const ticks = [0, 0.25, 0.5, 0.75, 1].map((ratio) => yMin + (yMax - yMin) * ratio);

  const renderCartesian = () => {
    const count = data.categories.length || 1;
    const band = plotWidth / count;
    const elements: React.ReactNode[] = [];

    ticks.forEach((tick, i) => {
      const y = pad.top + yScale(tick);
      elements.push(
        <g key={`tick-${i}`}>
          <line x1={pad.left} x2={pad.left + plotWidth} y1={y} y2={y} stroke="var(--db-border-base)" strokeWidth={1} />
          <text x={pad.left - 8} y={y + 4} textAnchor="end" fontSize={11} fill="var(--db-text-subtle)">
            {formatNumber(Math.round(tick * 100) / 100)}
          </text>
        </g>,
      );
    });

    data.categories.forEach((category, i) => {
      const x = pad.left + band * i + band / 2;
      const showLabel = count <= 12 || i % Math.ceil(count / 12) === 0;
      if (!showLabel) return;
      elements.push(
        <text
          key={`label-${i}`}
          x={x}
          y={pad.top + plotHeight + 16}
          textAnchor={count > 8 ? 'end' : 'middle'}
          fontSize={11}
          fill="var(--db-text-subtle)"
          transform={count > 8 ? `rotate(-30 ${x} ${pad.top + plotHeight + 16})` : undefined}
        >
          {truncate(category, 14)}
        </text>,
      );
    });

    if (config.type === 'bar') {
      const seriesCount = data.series.length || 1;
      const barWidth = Math.max(2, Math.min(48, (band * 0.8) / seriesCount));
      data.series.forEach((series, si) => {
        series.values.forEach((value, i) => {
          const height = Math.max(0, yScale(yMin) - yScale(value));
          const x = pad.left + band * i + (band - barWidth * seriesCount) / 2 + si * barWidth;
          elements.push(
            <rect key={`bar-${si}-${i}`} x={x} y={pad.top + yScale(value)} width={barWidth} height={height} fill={series.color} rx={1}>
              <title>{`${data.categories[i]} · ${series.name}: ${formatNumber(value)}`}</title>
            </rect>,
          );
        });
      });
    } else if (config.type === 'line' || config.type === 'area') {
      data.series.forEach((series, si) => {
        const points = series.values.map((value, i) => `${pad.left + band * i + band / 2},${pad.top + yScale(value)}`);
        if (config.type === 'area') {
          const base = pad.top + yScale(yMin);
          elements.push(
            <polygon
              key={`area-${si}`}
              points={`${pad.left + band / 2},${base} ${points.join(' ')} ${pad.left + band * (count - 1) + band / 2},${base}`}
              fill={series.color}
              fillOpacity={0.18}
            />,
          );
        }
        elements.push(
          <polyline key={`line-${si}`} points={points.join(' ')} fill="none" stroke={series.color} strokeWidth={2} strokeLinejoin="round" />,
        );
        series.values.forEach((value, i) => (
          <circle key={`dot-${si}-${i}`} cx={pad.left + band * i + band / 2} cy={pad.top + yScale(value)} r={2.5} fill={series.color}>
            <title>{`${data.categories[i]} · ${series.name}: ${formatNumber(value)}`}</title>
          </circle>
        ));
      });
    } else if (config.type === 'scatter') {
      data.series.forEach((series, si) => {
        series.values.forEach((value, i) => (
          <circle key={`scatter-${si}-${i}`} cx={pad.left + band * i + band / 2} cy={pad.top + yScale(value)} r={4} fill={series.color} fillOpacity={0.75}>
            <title>{`${data.categories[i]} · ${series.name}: ${formatNumber(value)}`}</title>
          </circle>
        ));
      });
    }

    return elements;
  };

  const renderPie = () => {
    const series = data.series[0];
    if (!series) return null;
    const slices = data.categories
      .map((category, index) => ({ category, value: Math.max(0, series.values[index] ?? 0) }))
      .filter((slice) => slice.value > 0)
      .sort((a, b) => b.value - a.value);
    const top = slices.slice(0, 8);
    const rest = slices.slice(8);
    if (rest.length) top.push({ category: 'Other', value: rest.reduce((sum, slice) => sum + slice.value, 0) });
    const total = top.reduce((sum, slice) => sum + slice.value, 0) || 1;
    const radius = Math.min(plotWidth, plotHeight) / 2 - 8;
    const cx = pad.left + plotWidth / 2;
    const cy = pad.top + plotHeight / 2;
    let angle = -Math.PI / 2;

    return (
      <>
        {top.map((slice, index) => {
          const portion = slice.value / total;
          const sweep = portion * Math.PI * 2;
          const x1 = cx + radius * Math.cos(angle);
          const y1 = cy + radius * Math.sin(angle);
          const end = angle + sweep;
          const x2 = cx + radius * Math.cos(end);
          const y2 = cy + radius * Math.sin(end);
          angle = end;
          const large = sweep > Math.PI ? 1 : 0;
          const path = `M ${cx} ${cy} L ${x1} ${y1} A ${radius} ${radius} 0 ${large} 1 ${x2} ${y2} Z`;
          return (
            <path key={`slice-${index}`} d={path} fill={PALETTE[index % PALETTE.length]} stroke="#fff" strokeWidth={1}>
              <title>{`${slice.category}: ${formatNumber(slice.value)} (${(portion * 100).toFixed(1)}%)`}</title>
            </path>
          );
        })}
      </>
    );
  };

  return (
    <div className="db-chart">
      <div className="db-chart__toolbar">
        <Segmented
          ariaLabel="Chart type"
          options={CHART_TYPES}
          value={config.type}
          onChange={(value) => onConfigChange({ ...config, type: value as ChartType })}
        />
        <div style={{ width: 180 }}>
          <Select
            size="small"
            aria-label="X axis"
            value={config.x === null ? '' : String(config.x)}
            options={columnOptions}
            onChange={(value) => onConfigChange({ ...config, x: value === '' ? null : Number(value) })}
          />
        </div>
        <Dropdown
          align="start"
          trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
            <button type="button" className="db-btn db-btn--small" aria-expanded={expanded} aria-haspopup={haspopup}>
              <Icon name="columns" />
              <span>Y axis</span>
              <span className="db-badge">{config.y.length}</span>
              <Icon name="chevron-down" />
            </button>
          )}
        >
          <Menu style={{ minWidth: 220 }}>
            {numericColumns.length === 0 ? (
              <MenuItem label="No numeric columns" disabled />
            ) : (
              numericColumns.map(({ column, index }) => (
                <MenuItem
                  key={column.name}
                  checkable
                  checked={config.y.includes(index)}
                  label={column.name}
                  onSelect={() => toggleY(index)}
                />
              ))
            )}
          </Menu>
        </Dropdown>
        <div style={{ width: 180 }}>
          <Select
            size="small"
            aria-label="Group by"
            value={config.group === null ? '' : String(config.group)}
            options={[{ value: '', label: 'No grouping' }, ...columnOptions]}
            onChange={(value) => onConfigChange({ ...config, group: value === '' ? null : Number(value) })}
          />
        </div>
      </div>

      {data.categories.length === 0 ? (
        <div className="db-chart__hint">Pick at least one numeric column for the Y axis.</div>
      ) : (
        <>
          <div ref={hostRef} className="db-chart__canvas">
            <svg width={size.width} height={size.height} role="img" aria-label={`${config.type} chart of the query result`}>
              {config.type === 'pie' ? renderPie() : renderCartesian()}
            </svg>
          </div>
          <div className="db-chart__legend">
            {config.type === 'pie'
              ? null
              : data.series.map((series) => (
                  <span key={series.name} className="db-chart__legend-item">
                    <span className="db-chart__swatch" style={{ background: series.color }} />
                    {series.name}
                  </span>
                ))}
            {data.categories.length >= MAX_CATEGORIES ? (
              <span className="db-chart__legend-item">Showing the top {MAX_CATEGORIES} categories</span>
            ) : null}
          </div>
        </>
      )}
    </div>
  );
};
