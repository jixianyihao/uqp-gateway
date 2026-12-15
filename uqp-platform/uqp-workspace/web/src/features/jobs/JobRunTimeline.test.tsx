import { renderToStaticMarkup } from 'react-dom/server';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { JobRunItem } from '../../api/lakehouse/engineering';
import { JobRunTimeline, readJobTimeline, type TimelineSnapshot } from './JobRunTimeline';

const direct: JobRunItem = {
  id: 'r/1', jobId: 'daily', jobName: '激活量日报', tenantId: 'terminal',
  triggerType: 'MANUAL', triggeredBy: 'operator', status: 'SUCCEEDED',
  startedAt: '2026-12-14T00:00:00Z', durationMs: 1000,
  taskResults: [{
    taskName: '激活汇总', scheduler: 'DIRECT', status: 'SUCCEEDED', attempts: 2,
    rowCount: 0, offsetMs: 200, durationMs: 400,
  }],
  canRun: false, canViewLogs: false, hasAirflowLogs: false,
};
const remote: JobRunItem = {
  ...direct,
  taskResults: [{ scheduler: 'AIRFLOW3', airflowState: 'success', status: 'SUCCEEDED', taskName: '整单占位' }],
};
const current = () => true;
const draw = (run: JobRunItem, snapshot?: TimelineSnapshot) =>
  renderToStaticMarkup(<JobRunTimeline run={run} snapshot={snapshot} onRefresh={vi.fn()} />);

afterEach(() => vi.unstubAllGlobals());

describe('作业运行节点时间线', () => {
  it.each([
    ['dispatch_rejected', '任务未投递'], ['release_changed', '本次未投递'],
    ['unknown', '请勿重复提交'], ['unverified', '缺少调度回执'],
  ])('未取得调度回执时单独说明 %s，避免误报节点失败', async (airflowState, note) => {
    const fetch = vi.fn();
    vi.stubGlobal('fetch', fetch);
    const run = { ...remote, taskResults: [{ ...remote.taskResults[0], airflowState }] };
    expect(await readJobTimeline(run, current)).toBeUndefined();
    expect(fetch).not.toHaveBeenCalled();
    expect(draw(run)).toContain(note);
    expect(draw(run)).not.toContain('正在获取');
  });

  it('直连及旧调度记录只读本地信息，等待投递的补数也不查询远端', async () => {
    const fetch = vi.fn();
    vi.stubGlobal('fetch', fetch);
    const legacy = { ...direct, taskResults: [{ taskName: '旧节点', scheduler: 'AIRFLOW', status: 'SUCCEEDED' }] };
    const queued: JobRunItem = { ...remote, triggerType: 'BACKFILL', status: 'QUEUED' };
    for (const run of [direct, legacy, queued]) expect(await readJobTimeline(run, current)).toBeUndefined();
    expect(fetch).not.toHaveBeenCalled();
    expect(draw(queued)).toContain('整单正在排队');
    const local = draw(direct);
    expect(local).toContain('激活汇总');
    expect(local).toContain('直连执行');
    expect(local).toContain('尝试 2 次');
    expect(local).toContain('返回 0 行');
    expect(local).toContain('left:20%;width:40%');
    const old = draw(legacy);
    expect(old).toContain('尝试 —');
    expect(old).toContain('执行耗时 —');
    expect(old).not.toContain('run-time-track');
  });

  it('无日志授权也可以按需查看节点，共用相对坐标、剪裁越界排队段并保留真实时长', async () => {
    const fetch = vi.fn().mockResolvedValue(Response.json({ tasks: [
      { taskKey: 'left', status: 'SUCCEEDED', offsetMs: 200, queueMs: 250, durationMs: 400, sql: 'private' },
      { taskKey: 'right', status: 'FAILED', offsetMs: 300, queueMs: 100, durationMs: 500, log: 'private' },
    ] }));
    vi.stubGlobal('fetch', fetch);
    const snapshot = await readJobTimeline(remote, current);
    expect(fetch).toHaveBeenCalledOnce();
    expect(fetch.mock.calls[0][0]).toMatch(/\/ws\/api\/v1\/runs\/r%2F1\/timeline$/);
    expect(fetch.mock.calls[0][1].method).toBe('GET');
    expect(JSON.stringify(snapshot)).not.toContain('private');
    const html = draw(remote, snapshot);
    expect(html).toContain('Airflow 3 · 整单成功');
    expect(html).not.toContain('整单占位');
    expect(html).toContain('排队 250 毫秒');
    expect(html).toContain('left:0%;width:20%');
    expect(html).toContain('left:20%;width:40%');
    expect(html).toContain('left:20%;width:10%');
    expect(html).toContain('left:30%;width:50%');
  });

  it('不反推旧时刻，不伪造重试、耗时和跳过节点的执行条', () => {
    const html = draw({ ...direct, taskResults: [
      { taskName: '仅时长', status: 'SUCCEEDED', durationMs: 550 },
      { taskName: '仅开始', status: 'RUNNING', offsetMs: 900 },
      { taskName: '零耗时', status: 'SUCCEEDED', offsetMs: 100, durationMs: 0 },
      { taskName: '跳过', status: 'SKIPPED', offsetMs: 800, durationMs: 500, attempts: 0 },
      { taskName: '未知', status: 'UNKNOWN', offsetMs: -1, durationMs: -8, attempts: -1 },
    ] });
    expect(html).toContain('执行耗时 550 毫秒');
    expect(html).toContain('执行耗时 —');
    expect(html).toContain('执行耗时 0 毫秒');
    expect(html).toContain('尝试 0 次');
    expect(html).toContain('尝试 —');
    expect(html).not.toContain('尝试 1 次');
    expect(html).toContain('状态未知');
    expect(html).toContain('已跳过');
    expect(html.match(/class="run-time-track"/g)).toHaveLength(2);
    expect(html).toContain('left:90%');
    expect(html).not.toContain('data-state=');
  });

  it('切换运行、租户或身份后忽略旧响应与错误', async () => {
    const fetch = vi.fn()
      .mockResolvedValueOnce(Response.json({ tasks: [{ taskKey: 'previous', status: 'SUCCEEDED' }] }))
      .mockResolvedValueOnce(Response.json({}, { status: 403 }));
    vi.stubGlobal('fetch', fetch);
    let active = true;
    const first = readJobTimeline(remote, () => active);
    const second = readJobTimeline(remote, () => active);
    active = false;
    expect(await first).toBeUndefined();
    expect(await second).toBeUndefined();
    expect(await readJobTimeline(remote, () => active)).toBeUndefined();
    expect(fetch).toHaveBeenCalledTimes(2);
    const old: TimelineSnapshot = {
      tenantId: remote.tenantId, runId: remote.id, status: 'ready', tasks: [{ taskKey: 'previous', status: 'FAILED' }],
    };
    for (const stale of [{ ...old, runId: 'other' }, { ...old, tenantId: 'other' }]) {
      expect(draw(remote, stale)).not.toContain('previous');
    }
    expect(draw(direct, old)).not.toContain('previous');
  });

  it('空列表保留整单状态，权限撤销与临时故障分开处理', async () => {
    const fetch = vi.fn()
      .mockResolvedValueOnce(Response.json({ tasks: [] }))
      .mockResolvedValueOnce(Response.json({ message: 'private' }, { status: 403 }))
      .mockResolvedValueOnce(Response.json({ message: 'private' }, { status: 503 }));
    vi.stubGlobal('fetch', fetch);
    expect(draw(remote, await readJobTimeline(remote, current))).toContain('暂无可核对的节点记录');
    expect(await readJobTimeline(remote, current)).toMatchObject({ status: 'denied' });
    const error = await readJobTimeline(remote, current);
    expect(error).toMatchObject({ status: 'error' });
    expect(draw(remote, error)).toContain('暂时无法核对节点时间线');
    expect(draw(remote, error)).not.toContain('private');
  });

  it('拒绝错误运行、重复键和形状异常的节点', async () => {
    const task = { taskKey: 'a', status: 'SUCCEEDED' };
    for (const body of [{ runId: 'other', tasks: [task] }, { tasks: [task, task] }, { tasks: [null] }, {}]) {
      vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json(body)));
      expect(await readJobTimeline(remote, current)).toMatchObject({ status: 'error' });
    }
  });
});
