import { renderToStaticMarkup } from 'react-dom/server';
import { describe, expect, it, vi } from 'vitest';
import type { JobTaskDef } from '../../api/lakehouse/engineering';
import { JobDagCanvas } from './JobDagCanvas';

describe('JobDagCanvas', () => {
  const dagTasks: JobTaskDef[] = [
    { taskKey: 'extract_raw', name: '抽取原始订单', engine: 'TRINO', sql: 'SELECT 1', dependsOn: [] },
    { taskKey: 'transform_mart', name: '构建宽表', engine: 'SPARK', taskType: 'SPARK_SQL', sql: 'SELECT 2', dependsOn: ['extract_raw'] },
    { taskKey: 'check_quality', name: '数据质量校验', engine: 'TRINO', taskType: 'CONDITION', sql: 'SELECT 3', dependsOn: ['transform_mart'] },
  ];

  it('renders layered DAG nodes, directional edges, and task type labels', () => {
    const html = renderToStaticMarkup(
      <JobDagCanvas
        tasks={dagTasks}
        selectedIndex={0}
        onSelect={vi.fn()}
        onAddRoot={vi.fn()}
        onAddDownstream={vi.fn()}
        onCloneSelected={vi.fn()}
        onDeleteSelected={vi.fn()}
        canDeleteSelected={false}
      />,
    );

    expect(html).toContain('DAG 依赖编排 · 3 个任务');
    expect(html).toContain('抽取原始订单');
    expect(html).toContain('构建宽表');
    expect(html).toContain('Spark ETL · transform_mart');
    expect(html).toContain('数据质量校验');
    expect(html).toContain('条件检查 · check_quality');
    expect(html).toContain('marker-end="url(#uqp-dag-arrow)"');
  });
});
