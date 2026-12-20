import React, { useMemo, useState } from 'react';
import type { JobTaskDef, JobTaskRunResult } from '../../api/lakehouse/engineering';
import { Button, Input, Tag } from '../../components';
import { inspectTaskGraph } from './jobGraph';

interface Props {
  tasks: JobTaskDef[];
  selectedIndex: number;
  disabled?: boolean;
  controlled?: boolean;
  latestRunTasks?: JobTaskRunResult[];
  onSelect: (index: number) => void;
  onAddRoot: () => void;
  onAddDownstream: () => void;
  onCloneSelected: () => void;
  onDeleteSelected: () => void;
  canDeleteSelected: boolean;
  onEnableGraphMode?: () => void;
}

const TASK_TYPE_LABEL: Record<string, string> = {
  SQL: 'Trino SQL',
  SPARK_SQL: 'Spark ETL',
  QUERY_REF: '查询引用',
  PREP_FLOW: '数据准备流',
  NOTEBOOK: '交互式笔记本',
  CONDITION: '条件检查',
};

function resolveTaskTypeLabel(task: JobTaskDef): string {
  if (task.qualitySource) return '质量规则';
  if (task.taskType && TASK_TYPE_LABEL[task.taskType]) return TASK_TYPE_LABEL[task.taskType];
  if (task.queryId?.trim() && !task.sql?.trim()) return '查询引用';
  return task.engine === 'SPARK' ? 'Spark ETL' : 'Trino SQL';
}

function statusColor(status?: string): string {
  if (status === 'SUCCEEDED') return '#1b8a4b';
  if (status === 'FAILED') return '#c83a3a';
  if (status === 'RUNNING') return '#2272b4';
  if (status === 'SKIPPED') return '#d97706';
  return '#94a3b8';
}

export const JobDagCanvas: React.FC<Props> = ({
  tasks,
  selectedIndex,
  disabled,
  controlled,
  latestRunTasks,
  onSelect,
  onAddRoot,
  onAddDownstream,
  onCloneSelected,
  onDeleteSelected,
  canDeleteSelected,
  onEnableGraphMode,
}) => {
  const [zoom, setZoom] = useState(1);
  const [filterText, setFilterText] = useState('');

  const graph = useMemo(() => inspectTaskGraph(tasks), [tasks]);

  const statusByKey = useMemo(() => {
    const map = new Map<string, string>();
    for (const r of latestRunTasks ?? []) {
      if (r.taskKey) map.set(r.taskKey, r.status);
      if (r.taskName) map.set(r.taskName, r.status);
    }
    return map;
  }, [latestRunTasks]);

  const layout = useMemo(() => {
    const nodeW = 200;
    const nodeH = 64;
    const gapX = 76;
    const gapY = 24;
    const padX = 28;
    const padY = 28;

    const layers: number[][] = [];
    const edges: Array<{ from: number; to: number }> = [];

    if (graph.kind === 'graph') {
      layers.push(...graph.layers);
      graph.nodes.forEach((node, idx) => {
        for (const pIdx of node.parents) {
          edges.push({ from: pIdx, to: idx });
        }
      });
    } else {
      tasks.forEach((_, idx) => {
        layers.push([idx]);
        if (idx > 0) edges.push({ from: idx - 1, to: idx });
      });
    }

    const pos = new Map<number, { x: number; y: number }>();
    const maxRows = Math.max(1, ...layers.map((l) => l.length));
    const height = Math.max(220, maxRows * nodeH + Math.max(0, maxRows - 1) * gapY + padY * 2);
    const width = Math.max(640, layers.length * nodeW + Math.max(0, layers.length - 1) * gapX + padX * 2);

    layers.forEach((col, colIdx) => {
      const colH = col.length * nodeH + Math.max(0, col.length - 1) * gapY;
      const startY = Math.max(padY, (height - colH) / 2);
      col.forEach((taskIdx, rowIdx) => {
        pos.set(taskIdx, {
          x: padX + colIdx * (nodeW + gapX),
          y: startY + rowIdx * (nodeH + gapY),
        });
      });
    });

    return { pos, edges, width, height, nodeW, nodeH };
  }, [tasks, graph]);

  const needle = filterText.trim().toLowerCase();

  return (
    <div className="db-dag-canvas-wrap">
      <div className="db-dag-toolbar">
        <div className="row gap-2" style={{ flexWrap: 'wrap' }}>
          <div style={{ width: 170 }}>
            <Input
              aria-label="在画布中搜索任务"
              value={filterText}
              placeholder="搜索任务节点…"
              onChange={(e) => setFilterText(e.target.value)}
            />
          </div>
          <Tag tone={graph.kind === 'graph' ? 'accent' : 'neutral'}>
            {graph.kind === 'graph' ? 'DAG 依赖编排' : '顺序链编排'} · {tasks.length} 个任务
          </Tag>
          {!controlled && graph.kind === 'sequence' && onEnableGraphMode ? (
            <Button size="small" disabled={disabled || tasks.length === 0} onClick={onEnableGraphMode}>
              切换为 DAG 分支编排
            </Button>
          ) : null}
        </div>
        <div className="row gap-1" style={{ flexWrap: 'wrap' }}>
          <Button size="small" variant="ghost" icon="zoom-out" onClick={() => setZoom((z) => Math.max(0.65, +(z - 0.15).toFixed(2)))} />
          <Button size="small" variant="ghost" onClick={() => setZoom(1)}>
            {Math.round(zoom * 100)}%
          </Button>
          <Button size="small" variant="ghost" icon="zoom-in" onClick={() => setZoom((z) => Math.min(1.5, +(z + 0.15).toFixed(2)))} />
          {!controlled ? (
            <>
              <Button size="small" icon="plus" disabled={disabled} onClick={onAddRoot}>
                {graph.kind === 'graph' ? '添加起点' : '添加任务'}
              </Button>
              {graph.kind === 'graph' ? (
                <Button size="small" variant="primary" icon="plus" disabled={disabled || tasks.length === 0} onClick={onAddDownstream}>
                  添加下游
                </Button>
              ) : null}
              <Button size="small" variant="ghost" icon="copy" disabled={disabled || tasks.length === 0} onClick={onCloneSelected}>
                克隆节点
              </Button>
              <Button size="small" variant="ghost" icon="trash" disabled={disabled || !canDeleteSelected} onClick={onDeleteSelected}>
                删除节点
              </Button>
            </>
          ) : null}
        </div>
      </div>

      <div style={{ overflow: 'auto', padding: 8 }}>
        <svg
          width={layout.width * zoom}
          height={layout.height * zoom}
          viewBox={`0 0 ${layout.width} ${layout.height}`}
          role="img"
          aria-label="作业任务 DAG 编排画布"
        >
          <defs>
            <marker id="uqp-dag-arrow" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
              <path d="M 0 1 L 10 5 L 0 9 z" fill="#64748b" />
            </marker>
          </defs>
          {layout.edges.map((edge, idx) => {
            const p1 = layout.pos.get(edge.from);
            const p2 = layout.pos.get(edge.to);
            if (!p1 || !p2) return null;
            const x1 = p1.x + layout.nodeW;
            const y1 = p1.y + layout.nodeH / 2;
            const x2 = p2.x;
            const y2 = p2.y + layout.nodeH / 2;
            const mx = (x1 + x2) / 2;
            const active = edge.from === selectedIndex || edge.to === selectedIndex;
            return (
              <path
                key={`${edge.from}-${edge.to}-${idx}`}
                d={`M ${x1} ${y1} C ${mx} ${y1}, ${mx} ${y2}, ${x2} ${y2}`}
                fill="none"
                stroke={active ? '#2272b4' : '#94a3b8'}
                strokeWidth={active ? 2.2 : 1.5}
                markerEnd="url(#uqp-dag-arrow)"
              />
            );
          })}
          {tasks.map((task, idx) => {
            const p = layout.pos.get(idx);
            if (!p) return null;
            const isSel = idx === selectedIndex;
            const key = task.taskKey || `task_${idx + 1}`;
            const label = task.name || key;
            const matched = !needle || label.toLowerCase().includes(needle) || key.toLowerCase().includes(needle);
            const runStatus = statusByKey.get(key) ?? statusByKey.get(label);
            const dotColor = statusColor(runStatus);
            const typeText = resolveTaskTypeLabel(task);
            return (
              <g
                key={`${key}-${idx}`}
                transform={`translate(${p.x}, ${p.y})`}
                style={{ cursor: 'pointer', opacity: matched ? 1 : 0.3 }}
                onClick={() => onSelect(idx)}
              >
                <rect
                  width={layout.nodeW}
                  height={layout.nodeH}
                  rx={8}
                  fill={isSel ? '#eff6ff' : '#ffffff'}
                  stroke={isSel ? '#2272b4' : '#cbd5e1'}
                  strokeWidth={isSel ? 2.2 : 1.2}
                />
                <circle cx={16} cy={22} r={4.5} fill={dotColor} />
                <text x={28} y={26} fontSize={12.5} fontWeight={600} fill="#0f172a">
                  {label.length > 18 ? `${label.slice(0, 17)}…` : label}
                </text>
                <text x={14} y={48} fontSize={10.5} fill="#475569">
                  {typeText} · {key}
                </text>
              </g>
            );
          })}
        </svg>
      </div>
    </div>
  );
};
