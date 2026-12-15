import type { JobTaskDef } from '../../api/lakehouse/engineering';

type TaskLink = Pick<JobTaskDef, 'taskKey' | 'dependsOn'>;
type GraphNode = { key: string; parents: number[]; children: number[] };
export type DependencyGraph = { kind: 'graph'; nodes: GraphNode[]; layers: number[][] };
export type TaskGraph = { kind: 'sequence' } | { kind: 'invalid'; error: string } | DependencyGraph;

const keyPattern = /^[a-zA-Z][a-zA-Z0-9_]{0,63}$/;

export function taskKeyError(tasks: TaskLink[], index: number, key: string) {
  if (typeof key !== 'string' || !keyPattern.test(key)) {
    return '标识用英文字母开头，只能包含字母、数字或下划线，最多 64 个字符';
  }
  return tasks.some((task, i) => i !== index && task.taskKey === key) ? '该标识已被其他节点使用' : null;
}

// Keep authored order for saving and review. Layers are a view of the graph, never a reordered payload.
export function inspectTaskGraph(tasks: TaskLink[]): TaskGraph {
  if (!tasks.some((task) => 'taskKey' in task || 'dependsOn' in task)) return { kind: 'sequence' };

  const nodes: GraphNode[] = [];
  const byKey = new Map<string, number>();
  for (const [i, task] of tasks.entries()) {
    if (typeof task.taskKey !== 'string' || !Array.isArray(task.dependsOn)) {
      return { kind: 'invalid', error: `第 ${i + 1} 个节点缺少标识或上游列表，不能混用顺序执行和依赖编排` };
    }
    if (!keyPattern.test(task.taskKey) || byKey.has(task.taskKey)) {
      return { kind: 'invalid', error: `第 ${i + 1} 个节点的标识无效或重复` };
    }
    byKey.set(task.taskKey, i);
    nodes.push({ key: task.taskKey, parents: [], children: [] });
  }

  for (const [i, task] of tasks.entries()) {
    const parents = new Set<string>();
    for (const key of task.dependsOn!) {
      const upstream = byKey.get(key);
      if (upstream === undefined) return { kind: 'invalid', error: `节点 ${task.taskKey} 引用了不存在的上游` };
      if (upstream === i) return { kind: 'invalid', error: `节点 ${key} 不能依赖自身` };
      if (parents.has(key)) return { kind: 'invalid', error: `节点 ${task.taskKey} 重复引用了上游 ${key}` };
      parents.add(key);
      nodes[i].parents.push(upstream);
      nodes[upstream].children.push(i);
    }
  }

  const layers: number[][] = [];
  const remaining = nodes.map((node) => node.parents.length);
  let ready = nodes.flatMap((node, i) => node.parents.length ? [] : [i]);
  while (ready.length) {
    layers.push(ready);
    const next: number[] = [];
    for (const i of ready) {
      for (const child of nodes[i].children) {
        if (--remaining[child] === 0) next.push(child);
      }
    }
    ready = next.sort((a, b) => a - b);
  }
  if (remaining.some(Boolean)) return { kind: 'invalid', error: '上游依赖存在环路，请检查依赖关系' };
  return { kind: 'graph', nodes, layers };
}

export function blockedUpstreams(graph: DependencyGraph, index: number) {
  const blocked = new Set([index]);
  for (const i of blocked) {
    for (const child of graph.nodes[i].children) blocked.add(child);
  }
  return blocked;
}

export function linkSequentialTasks<T extends JobTaskDef>(tasks: T[]) {
  if (inspectTaskGraph(tasks).kind !== 'sequence') throw new Error('已有依赖关系，不能自动覆盖');
  return tasks.map((task, i) => ({ ...task, taskKey: `task_${i + 1}`, dependsOn: i ? [`task_${i}`] : [] }));
}

export function nextTaskKey(tasks: TaskLink[]) {
  const used = new Set(tasks.map((task) => task.taskKey));
  let index = tasks.length + 1;
  while (used.has(`task_${index}`)) index++;
  return `task_${index}`;
}

export function renameTaskKey<T extends JobTaskDef>(tasks: T[], index: number, key: string) {
  const current = tasks[index].taskKey;
  if (!current || taskKeyError(tasks, index, key)) throw new Error('无法变更节点标识');
  return tasks.map((task, i) => {
    if (i === index) return { ...task, taskKey: key };
    if (!task.dependsOn?.includes(current)) return task;
    return { ...task, dependsOn: task.dependsOn.map((parent) => parent === current ? key : parent) };
  });
}
