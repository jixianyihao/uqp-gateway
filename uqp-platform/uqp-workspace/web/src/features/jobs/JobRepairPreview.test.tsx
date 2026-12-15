import { renderToStaticMarkup } from 'react-dom/server';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { JobRunItem, RepairImpact } from '../../api/lakehouse/engineering';
import { JobRepairPreview, readRepairImpact, RepairSummary } from './JobRepairPreview';
import type { TimelineSnapshot } from './JobRunTimeline';

const identity = vi.hoisted(() => ({ userAccount: 'ops', tenantId: 'terminal' }));
vi.mock('../../store/appStore', () => ({
  useAppStore: Object.assign((select: (state: typeof identity) => string) => select(identity), { getState: () => identity }),
}));

const dag = { status: 'FAILED', scheduler: 'AIRFLOW3', airflowState: 'failed' };
const run: JobRunItem = {
  id: 'run/4', jobId: 'daily', tenantId: 'terminal', jobName: '激活量日报', canRun: true,
  canViewLogs: false, hasAirflowLogs: false, triggerType: 'BACKFILL', triggeredBy: 'ops',
  status: 'FAILED', taskResults: [dag], startedAt: '2026-12-11T00:00:00Z', durationMs: 2423,
};
const nodes = new Map([
  ['input', 'SUCCEEDED'], ['left', 'FAILED'], ['right', 'FAILED'], ['joined', 'SKIPPED'],
]);
const ready = {
  runId: run.id, tenantId: run.tenantId, status: 'ready',
  tasks: [...nodes].map(([taskKey, status]) => ({ taskKey, status })),
} satisfies TimelineSnapshot;
const impact: RepairImpact = {
  selectedKeys: ['left'], effectiveKeys: ['left', 'joined'], blockers: ['right'], outsideKeys: ['input', 'right'],
};
const lost = vi.fn();
const current = () => true;
const render = (record = run, snapshot?: TimelineSnapshot) =>
  renderToStaticMarkup(<JobRepairPreview run={record} snapshot={snapshot} onAccessLost={lost} />);

afterEach(() => {
  lost.mockClear();
  vi.unstubAllGlobals();
});

describe('Airflow 3 失败节点影响预览', () => {
  it('仅勾选明确失败的节点，默认不选、不请求，不提供局部执行按钮', () => {
    const fetch = vi.fn();
    vi.stubGlobal('fetch', fetch);
    const html = render(run, ready);
    expect(html.match(/type="checkbox"/g)).toHaveLength(2);
    expect(html).toContain('失败节点 left');
    expect(html).toContain('失败节点 right');
    expect(html).not.toMatch(/失败节点 (input|joined)|checked=/);
    expect(html).toMatch(/<button [^>]*disabled[^>]*>查看影响范围/);
    expect(html.match(/<button /g)).toHaveLength(1);
    expect(html).toContain('未验证历史产物');
    expect(html).toContain('仍会执行整单');
    expect(fetch).not.toHaveBeenCalled();
  });

  it('缺少权限、整单未确认失败、快照过期或存在非终态时不提供预览', () => {
    expect(render()).toBe('');
    for (const patch of [
      { canRun: false }, { tenantId: 'other' }, { status: 'RUNNING' as const }, { taskResults: [] },
      { taskResults: [dag, dag] }, { taskResults: [{ ...dag, status: 'SUCCEEDED' }] },
      { taskResults: [{ ...dag, scheduler: 'DIRECT' }] },
      ...['dispatch_rejected', 'release_changed', 'unknown', 'unverified', 'queued', 'running', 'success']
        .map((airflowState) => ({ taskResults: [{ ...dag, airflowState }] })),
    ]) expect(render({ ...run, ...patch }, ready)).toBe('');
    for (const snapshot of [
      { ...ready, status: 'denied' as const }, { ...ready, status: 'error' as const },
      { ...ready, runId: 'different' }, { ...ready, tenantId: 'different' },
      { ...ready, tasks: [] }, { ...ready, tasks: [ready.tasks[0]] },
      { ...ready, tasks: [...ready.tasks, ready.tasks[1]] },
      { ...ready, tasks: [{ taskKey: 'bad key', status: 'FAILED' }] },
      { ...ready, tasks: [...ready.tasks, { taskKey: 'extra', status: 'UNKNOWN' }] },
    ]) expect(render(run, snapshot)).toBe('');
  });

  it('明确预览仅发送所选标识，返回范围包含所选和下游，阻塞项仍在范围外', async () => {
    const fetch = vi.fn().mockResolvedValue(Response.json(impact));
    vi.stubGlobal('fetch', fetch);
    for (const invalid of [[], ['input'], ['joined'], ['absent'], ['left', 'left']]) {
      expect(await readRepairImpact(run.id, nodes, invalid, current, lost)).toBeUndefined();
    }
    expect(await readRepairImpact(run.id, nodes, ['left'], current, lost)).toEqual({ impact });
    expect(fetch).toHaveBeenCalledOnce();
    expect(fetch.mock.calls[0][0]).toBe('/ws/api/v1/runs/run%2F4/repair-preview');
    expect(fetch.mock.calls[0][1]).toMatchObject({ method: 'POST', body: '{"selectedKeys":["left"]}' });
    const html = renderToStaticMarkup(<RepairSummary impact={impact} />);
    for (const text of ['预计重跑范围 · 2', 'left、joined', '未成功的前置节点', '阻塞', '范围外节点 · 2', 'input、right']) {
      expect(html).toContain(text);
    }
    expect(html).not.toContain('button');
  });

  it('允许按图顺序返回，拒绝选中项变更、不完整或重叠范围、错误阻塞项', async () => {
    const both = { selectedKeys: ['left', 'right'], effectiveKeys: ['left', 'right', 'joined'], blockers: [], outsideKeys: ['input'] };
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json(both)));
    expect(await readRepairImpact(run.id, nodes, ['right', 'left'], current, lost)).toEqual({ impact: both });
    for (const patch of [
      { selectedKeys: ['right'] }, { effectiveKeys: ['left'] }, { effectiveKeys: ['left', 'left', 'joined'] },
      { outsideKeys: ['input', 'right', 'left'] }, { outsideKeys: ['joined', 'right'] },
      { outsideKeys: ['other', 'right'] }, { blockers: ['left'] }, { blockers: ['input'] }, { blockers: null },
    ]) {
      vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json({ ...impact, ...patch })));
      expect(await readRepairImpact(run.id, nodes, ['left'], current, lost)).toEqual({ error: expect.stringContaining('刷新') });
    }
  });

  it('选项或账号变化时丢弃旧结果和拒绝响应，当前权限丢失通知外层', async () => {
    const fetch = vi.fn()
      .mockResolvedValueOnce(Response.json(impact))
      .mockResolvedValueOnce(Response.json({}, { status: 403 }))
      .mockResolvedValueOnce(Response.json({}, { status: 403 }))
      .mockResolvedValueOnce(Response.json({}, { status: 404 }))
      .mockResolvedValueOnce(Response.json({ message: 'sensitive' }, { status: 409 }));
    vi.stubGlobal('fetch', fetch);
    let active = true;
    const successful = readRepairImpact(run.id, nodes, ['left'], () => active, lost);
    const denied = readRepairImpact(run.id, nodes, ['left'], () => active, lost);
    active = false;
    expect(await successful).toBeUndefined();
    expect(await denied).toBeUndefined();
    expect(lost).not.toHaveBeenCalled();
    await readRepairImpact(run.id, nodes, ['left'], current, lost);
    await readRepairImpact(run.id, nodes, ['left'], current, lost);
    expect(lost).toHaveBeenCalledTimes(2);
    const conflict = await readRepairImpact(run.id, nodes, ['left'], current, lost);
    expect(conflict).toMatchObject({ error: expect.stringContaining('刷新') });
    expect(JSON.stringify(conflict)).not.toContain('sensitive');
  });
});
