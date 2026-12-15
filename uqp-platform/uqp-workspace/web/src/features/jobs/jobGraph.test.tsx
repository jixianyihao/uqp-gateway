import { renderToStaticMarkup } from 'react-dom/server';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { JobTaskDef } from '../../api/lakehouse/engineering';
import { JobDependencyFields, JobDependencyMap } from './JobDependencies';
import { jobDraft, saveJobDraft } from './jobDraft';
import { blockedUpstreams, inspectTaskGraph, linkSequentialTasks, nextTaskKey, renameTaskKey, taskKeyError } from './jobGraph';

const ds = { cid: '42', engine: 'TRINO', catalog: 'datalake' };
const draft = { ...jobDraft(null, ds), name: '终端维测日报' };
const step = (taskKey: string, dependsOn: string[] = []): JobTaskDef => ({
  name: taskKey, taskKey, dependsOn, queryId: 'q1', readOnly: true,
});
const tasks = [
  step('daily', ['clean', 'check']), step('clean', ['raw']), step('raw'), step('check', ['raw']), step('independent'),
];

afterEach(() => {
  vi.unstubAllGlobals();
});

describe('任务依赖编排', () => {
  it('只在显式转换时为旧作业保留顺序链，不覆盖已有关系', () => {
    const original = [...draft.tasks, { name: '汇总', queryId: 'q1' }];
    expect(inspectTaskGraph(original)).toEqual({ kind: 'sequence' });
    const linked = linkSequentialTasks(original);
    expect(linked).toEqual([
      { ...original[0], taskKey: 'task_1', dependsOn: [] },
      { ...original[1], taskKey: 'task_2', dependsOn: ['task_1'] },
    ]);
    expect(original[1]).not.toHaveProperty('dependsOn');
    expect(() => linkSequentialTasks(linked)).toThrow();
    expect(nextTaskKey([step('task_1'), step('task_3')])).toEqual('task_4');
  });

  it('按依赖关系分层，屏蔽自己和任意深度的下游，允许独立分支作为上游', () => {
    const graph = inspectTaskGraph(tasks);
    if (graph.kind !== 'graph') throw new Error('应识别依赖图');
    expect(graph.layers).toEqual([[2, 4], [1, 3], [0]]);
    expect(graph.nodes[0].parents).toEqual([1, 3]);
    expect(blockedUpstreams(graph, 2)).toEqual(new Set([0, 1, 2, 3]));
    expect(blockedUpstreams(graph, 1)).toEqual(new Set([0, 1]));
    expect(blockedUpstreams(graph, 0)).toEqual(new Set([0]));
  });

  it('改标识时同步所有下游，保存时保留原始节点顺序和查询引用', async () => {
    const fetch = vi.fn().mockResolvedValue(Response.json({ id: 'job1' }));
    vi.stubGlobal('fetch', fetch);
    const renamed = renameTaskKey(tasks, 2, 'terminal_01');
    expect(tasks[1].dependsOn).toEqual(['raw']);
    expect(renamed[3].dependsOn).toEqual(['terminal_01']);
    expect(renamed[1].dependsOn).toEqual(['terminal_01']);
    expect(renamed[0]).toBe(tasks[0]);
    expect(taskKeyError(tasks, 2, 'raw')).toBeNull();
    expect(() => renameTaskKey(tasks, 2, 'daily')).toThrow();
    await saveJobDraft(undefined, { ...draft, tasks: renamed });
    expect(JSON.parse(fetch.mock.calls[0][1].body).tasks).toEqual(renamed);
  });

  it.each([
    { bad: [step('a'), draft.tasks[0]] },
    { bad: [{ name: 'a', taskKey: 'a', queryId: 'q1' }] },
    { bad: [{ name: 'a', dependsOn: [], queryId: 'q1' }] },
    { bad: [step('a'), step('a')] },
    { bad: [step('x-y')] },
    { bad: [step('a'.repeat(65))] },
    { bad: [step('1a')] },
    { bad: [step('a', ['a'])] },
    { bad: [step('a', ['b', 'b']), step('b')] },
    { bad: [step('a', ['missing'])] },
    { bad: [step('a', ['b']), step('b', ['c']), step('c', ['a']), step('independent')] },
  ])('错误图不能发出保存请求 %j', async ({ bad }) => {
    const fetch = vi.fn();
    vi.stubGlobal('fetch', fetch);
    const graph = inspectTaskGraph(bad);
    if (graph.kind !== 'invalid') throw new Error('应拦截无效图');
    await expect(saveJobDraft('job1', { ...draft, tasks: bad })).rejects.toThrow(graph.error);
    expect(fetch).not.toHaveBeenCalled();
  });

  it('图中显示全部节点、依赖边和当前选择，编辑区可核对多个上游', () => {
    const graph = inspectTaskGraph(tasks);
    if (graph.kind !== 'graph') throw new Error('应识别依赖图');
    const props = { tasks, graph, selected: 0, disabled: false };
    const map = renderToStaticMarkup(<JobDependencyMap {...props} select={vi.fn()} />);
    expect(map.match(/<button/g)).toHaveLength(5);
    expect(map.match(/<path/g)).toHaveLength(4);
    expect(map).toContain('上游 clean、check');
    expect(map.match(/aria-pressed="true"/g)).toHaveLength(1);
    const fields = (selected: number) => renderToStaticMarkup(
      <JobDependencyFields {...props} selected={selected} pendingKey={null} setPendingKey={vi.fn()} onChange={vi.fn()} />,
    );
    expect(fields(0)).toContain('已选 2');
    expect(fields(0).match(/checked=""/g)).toHaveLength(2);
    expect(fields(2)).toContain('无上游');
    expect(fields(2).match(/disabled=""/g)).toHaveLength(3);
  });
});
