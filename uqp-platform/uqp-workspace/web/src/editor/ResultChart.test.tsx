import { renderToStaticMarkup } from 'react-dom/server';
import { describe, expect, it } from 'vitest';
import type { QueryResult } from '../api/WorkspaceBackend';
import { ResultChart } from './ResultChart';

const result: QueryResult = {
  columns: [
    { name: '地区', type: 'string' },
    { name: '订单', type: 'int' },
    { name: '退款', type: 'int' },
  ],
  rows: [['上海', 20, 3], ['杭州', 15, 0]],
  rowCount: 2,
  truncated: false,
  durationMs: 1,
  statementIndex: 0,
  statementText: '',
};

describe('ResultChart', () => {
  it.each(['scatter', 'line', 'area'] as const)('renders every %s point with its category and metric', (type) => {
    const html = renderToStaticMarkup(
      <ResultChart result={result} config={{ type, x: 0, y: [1, 2], group: null }} onConfigChange={() => undefined} />,
    );
    const plot = html.split('aria-label="查询结果可视化图表"')[1].split('</svg>')[0];
    const labels = Array.from(plot.matchAll(/<circle\b[^>]*><title>([^<]*)<\/title><\/circle>/g), (match) => match[1]);
    expect(labels).toEqual(['上海 · 订单: 20', '杭州 · 订单: 15', '上海 · 退款: 3', '杭州 · 退款: 0']);
    expect(plot.includes('<polyline')).toBe(type !== 'scatter');
    expect(plot.includes('<polygon')).toBe(type === 'area');
  });
});
