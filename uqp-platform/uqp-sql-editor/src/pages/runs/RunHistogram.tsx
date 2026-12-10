/**
 * Runs 标签页里的时间堆叠直方图（`.refs/runs.md`：堆叠柱状图，x 轴为日期刻度，
 * y 轴 0..N，图例 `Failed` / `Skipped / Succeeded`）。
 *
 * 图表的具体尺寸、柱宽、刻度密度参考里没有采集到，这里按 12 小时一个桶自行设计。
 */

import React, { useMemo } from 'react';
import { HISTOGRAM_SERIES, type RunRow, type RunStatus } from '../jobs/store';

const HOUR = 3600_000;
const DAY = 24 * HOUR;
const MAX_BUCKETS = 48;

const VIEW_W = 720;
const VIEW_H = 220;
const PLOT_X0 = 48;
const PLOT_X1 = 712;
const PLOT_Y0 = 12;
const PLOT_Y1 = 168;

const dayMonth = new Intl.DateTimeFormat('en-US', { day: 'numeric', month: 'short' });
const hourLabel = new Intl.DateTimeFormat('en-US', { hour: 'numeric', hour12: true });

interface Bucket {
  start: number;
  counts: Record<RunStatus, number>;
}

const emptyCounts = (): Record<RunStatus, number> => ({
  Succeeded: 0,
  Failed: 0,
  Skipped: 0,
  Running: 0,
  Cancelled: 0,
});

export interface RunHistogramProps {
  runs: RunRow[];
}

export const RunHistogram: React.FC<RunHistogramProps> = ({ runs }) => {
  const { buckets, maxCount, bucketMs } = useMemo(() => {
    if (runs.length === 0) return { buckets: [] as Bucket[], maxCount: 0, bucketMs: 12 * HOUR };

    let min = Infinity;
    let max = -Infinity;
    for (const run of runs) {
      const time = new Date(run.startedAt).getTime();
      if (time < min) min = time;
      if (time > max) max = time;
    }

    // 桶宽跟着数据跨度走：3 天内 12 小时一桶，更宽的区间用天 / 周，避免刻度过多。
    const span = Math.max(max - min, 0);
    let size = span <= 3 * DAY ? 12 * HOUR : span <= 21 * DAY ? DAY : 7 * DAY;
    let count = Math.floor(span / size) + 1;
    while (count > MAX_BUCKETS) {
      size *= 2;
      count = Math.floor(span / size) + 1;
    }

    const start = Math.floor(min / size) * size;
    const list: Bucket[] = Array.from({ length: count }, (_, index) => ({
      start: start + index * size,
      counts: emptyCounts(),
    }));
    for (const run of runs) {
      const index = Math.floor((new Date(run.startedAt).getTime() - start) / size);
      const bucket = list[Math.min(Math.max(index, 0), list.length - 1)];
      bucket.counts[run.status] += 1;
    }
    const peak = list.reduce((acc, bucket) => {
      const total = HISTOGRAM_SERIES.reduce((sum, status) => sum + bucket.counts[status], 0);
      return Math.max(acc, total);
    }, 0);
    return { buckets: list, maxCount: peak, bucketMs: size };
  }, [runs]);

  const ticks = maxCount > 0 ? [0, Math.ceil(maxCount / 2), maxCount] : [0];
  const slot = buckets.length > 0 ? (PLOT_X1 - PLOT_X0) / buckets.length : 0;
  const barWidth = Math.min(56, slot * 0.6);
  const scale = maxCount > 0 ? (PLOT_Y1 - PLOT_Y0) / maxCount : 0;

  return (
    <div className="db-runs-histogram">
      <div className="db-runs-histogram__legend">
        {HISTOGRAM_SERIES.map((status) => (
          <span key={status} className="db-runs-histogram__legenditem">
            <span className={`db-runs-histogram__swatch db-runs-histogram__swatch--${status.toLowerCase()}`} />
            {status}
          </span>
        ))}
      </div>

      <svg
        className="db-runs-histogram__svg"
        viewBox={`0 0 ${VIEW_W} ${VIEW_H}`}
        preserveAspectRatio="xMidYMid meet"
        role="img"
        aria-label={`Runs by time. Peak of ${maxCount} run${maxCount === 1 ? '' : 's'} per bucket.`}
      >
        {ticks.map((tick) => {
          const y = PLOT_Y1 - tick * scale;
          return (
            <g key={tick}>
              <line
                className="db-runs-histogram__grid"
                x1={PLOT_X0}
                x2={PLOT_X1}
                y1={y}
                y2={y}
              />
              <text className="db-runs-histogram__ytick" x={PLOT_X0 - 8} y={y + 4} textAnchor="end">
                {tick}
              </text>
            </g>
          );
        })}

        {buckets.map((bucket, index) => {
          let cursor = PLOT_Y1;
          const segments = HISTOGRAM_SERIES.map((status) => {
            const count = bucket.counts[status];
            if (count === 0) return null;
            const height = count * scale;
            const y = cursor - height;
            cursor = y;
            const x = PLOT_X0 + index * slot + (slot - barWidth) / 2;
            return (
              <rect
                key={status}
                className={`db-runs-histogram__bar db-runs-histogram__bar--${status.toLowerCase()}`}
                x={x}
                y={y}
                width={barWidth}
                height={height}
                rx={2}
              />
            );
          });
          return (
            <g key={bucket.start}>
              {segments}
              <text
                className="db-runs-histogram__xtick"
                x={PLOT_X0 + index * slot + slot / 2}
                y={PLOT_Y1 + 18}
                textAnchor="middle"
              >
                {bucketMs >= DAY
                  ? dayMonth.format(bucket.start)
                  : `${dayMonth.format(bucket.start)} ${hourLabel.format(bucket.start)}`}
              </text>
            </g>
          );
        })}
      </svg>

      {buckets.length === 0 ? <div className="db-runs-histogram__empty">No runs in the current selection.</div> : null}
    </div>
  );
};
