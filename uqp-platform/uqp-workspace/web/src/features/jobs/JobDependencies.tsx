import { useEffect, useRef } from 'react';
import type { JobTaskDef } from '../../api/lakehouse/engineering';
import { Button, Checkbox, Field, Input } from '../../components';
import { blockedUpstreams, renameTaskKey, taskKeyError, type DependencyGraph } from './jobGraph';
import './jobDependencies.css';

interface Props {
  tasks: JobTaskDef[];
  graph: DependencyGraph;
  selected: number;
  disabled: boolean;
}

const width = 150;
const height = 50;
const gap = 40;
const row = height + 14;

export function JobDependencyMap({ tasks, graph, selected, disabled, select }: Props & {
  select: (index: number) => void;
}) {
  const viewport = useRef<HTMLDivElement>(null);
  const rows = Math.max(...graph.layers.map((layer) => layer.length));
  const points: { x: number; y: number }[] = [];
  graph.layers.forEach((layer, column) => {
    layer.forEach((index, rank) => {
      points[index] = { x: 12 + column * (width + gap), y: 16 + (rank + (rows - layer.length) / 2) * row };
    });
  });
  const { x, y } = points[selected];
  useEffect(() => {
    const element = viewport.current;
    if (!element) return;
    // Move the canvas only. The SQL editor should stay in place while adding nodes.
    if (x < element.scrollLeft || x + width > element.scrollLeft + element.clientWidth) {
      element.scrollLeft = x + width / 2 - element.clientWidth / 2;
    }
    if (y < element.scrollTop || y + height > element.scrollTop + element.clientHeight) {
      element.scrollTop = y + height / 2 - element.clientHeight / 2;
    }
  }, [x, y]);

  return (
    <div className="job-graph" ref={viewport} role="group" aria-label="任务依赖图">
      <div className="job-graph__canvas" style={{ width: graph.layers.length * (width + gap) - gap + 24, height: rows * row + 14 }}>
        <svg aria-hidden="true" width="100%" height="100%">
          {graph.nodes.map((node, i) => node.parents.map((upstream) => {
            const start = points[upstream].x + width;
            const end = points[i].x;
            const from = points[upstream].y + height / 2;
            const to = points[i].y + height / 2;
            // Route long edges above intervening nodes.
            const line = end - start > gap
              ? `M${start},${from} h14 V7 H${end - 14} V${to} H${end - 3}`
              : `M${start},${from} C${start + gap / 2},${from} ${end - gap / 2},${to} ${end - 3},${to}`;
            return (
              <path key={`${upstream}-${i}`} d={`${line} M${end - 7},${to - 4} l5,4 -5,4`}
                stroke={selected === i || selected === upstream ? 'var(--db-accent-border)' : 'var(--db-border-strong)'} />
            );
          }))}
        </svg>
        {graph.nodes.map((node, i) => {
          const label = tasks[i].name?.trim() || `步骤 ${i + 1}`;
          const parents = node.parents.map((index) => graph.nodes[index].key);
          const description = `${label} · ${node.key} · ${parents.length ? '上游 ' + parents.join('、') : '起点'}`;
          return (
            <button type="button" key={i} className="job-graph__node" disabled={disabled}
              style={{ left: points[i].x, top: points[i].y, width, height }}
              aria-pressed={selected === i} aria-label={description} title={description} onClick={() => select(i)}>
              <strong>#{i + 1} {label}</strong>
              <code>{node.key}</code>
            </button>
          );
        })}
      </div>
    </div>
  );
}

export function JobDependencyFields({ tasks, graph, selected, disabled, pendingKey, setPendingKey, onChange }: Props & {
  pendingKey: string | null;
  setPendingKey: (value: string | null) => void;
  onChange: (tasks: JobTaskDef[]) => void;
}) {
  const node = graph.nodes[selected];
  const blocked = blockedUpstreams(graph, selected);
  const rename = (value: string) => {
    if (taskKeyError(tasks, selected, value)) {
      setPendingKey(value);
      return;
    }
    setPendingKey(null);
    onChange(renameTaskKey(tasks, selected, value));
  };
  const toggle = (key: string, checked: boolean) => {
    const previous = tasks[selected].dependsOn!;
    const dependsOn = checked ? [...previous, key] : previous.filter((id) => id !== key);
    onChange(tasks.map((task, i) => i === selected ? { ...task, dependsOn } : task));
  };

  return (
    <div className="job-graph__fields">
      <Field label="节点标识" error={pendingKey !== null && taskKeyError(tasks, selected, pendingKey)}>
        <div className="row gap-1">
          <Input size="small" aria-label="节点标识" value={pendingKey ?? node.key} disabled={disabled}
            spellCheck={false} invalid={pendingKey !== null} onChange={(e) => rename(e.target.value)} />
          {pendingKey !== null && <Button size="small" onClick={() => setPendingKey(null)}>还原</Button>}
        </div>
      </Field>
      <Field label={`上游任务 · ${node.parents.length ? '已选 ' + node.parents.length : '无上游，作为起点'}`}
        hint={node.children.length > 0 ? '灰色节点在当前任务下游。删除当前任务前，请先在下游解除依赖。' : null}>
        <div className="job-graph__options">
          {tasks.length === 1 ? <span className="db-field__hint">添加任务后可勾选多个上游</span> :
            graph.nodes.map((candidate, i) => i !== selected && (
              <Checkbox key={i} disabled={disabled || blocked.has(i)}
                label={`#${i + 1} ${tasks[i].name?.trim() || candidate.key}`}
                ariaLabel={`依赖 ${candidate.key}`} checked={node.parents.includes(i)}
                onChange={(checked) => toggle(candidate.key, checked)} />
            ))}
        </div>
      </Field>
    </div>
  );
}
