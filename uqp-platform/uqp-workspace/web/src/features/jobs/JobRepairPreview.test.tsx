import { renderToStaticMarkup } from 'react-dom/server';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { JobRunItem, RepairImpact } from '../../api/lakehouse/engineering';
import type { ButtonProps, ModalProps } from '../../components';
import { JobRepairPreview, RepairConfirmation, RepairSource, RepairSummary } from './JobRepairPreview';
import { matchesImpact, prepareRepair, readRepairImpact, submitRepair } from './jobRepair';
import { JobRunTimeline, readJobTimeline, type TimelineSnapshot } from './JobRunTimeline';
import { ManualJobRun } from './ManualJobRun';

const identity = vi.hoisted(() => ({ userAccount: 'ops', tenantId: 'terminal' }));
const actions = new Map<string, () => Promise<void>>();
vi.mock('../../components', async (original) => {
  const ui = await original<typeof import('../../components')>();
  return {
    ...ui,
    Modal: ({ title, children, footer }: ModalProps) => <section>{title}{children}{footer}</section>,
    Button: (props: ButtonProps) => {
      if (!props.disabled && props.onClick) {
        actions.set(String(props.children), props.onClick as unknown as () => Promise<void>);
      }
      return <ui.Button {...props} />;
    },
  };
});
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
  inheritedKeys: ['input'], canSubmit: false, reason: '仍有未成功的依赖节点', previewSha256: '',
};
const both: RepairImpact = {
  selectedKeys: ['left', 'right'], effectiveKeys: ['left', 'right', 'joined'], blockers: [], outsideKeys: ['input'],
  inheritedKeys: ['input'], canSubmit: true, reason: '', previewSha256: 'e'.repeat(64),
};
const receipt = { runId: 'run-fix-ab1234567890', sourceRunId: run.id, created: true };
const lost = vi.fn();
const current = () => true;
const render = (record = run, snapshot?: TimelineSnapshot) =>
  renderToStaticMarkup(<JobRepairPreview run={record} snapshot={snapshot} onAccessLost={lost}
    onComplete={vi.fn()} onUnconfirmed={vi.fn()} />);

afterEach(() => {
  lost.mockClear();
  identity.userAccount = 'ops';
  actions.clear();
  vi.unstubAllGlobals();
});

describe('Airflow 3 失败节点影响预览', () => {
  it('仅勾选明确失败的节点，默认不选、不请求，先预览后确认', () => {
    const fetch = vi.fn();
    vi.stubGlobal('fetch', fetch);
    const html = render(run, ready);
    expect(html.match(/type="checkbox"/g)).toHaveLength(2);
    expect(html).toContain('失败节点 left');
    expect(html).toContain('失败节点 right');
    expect(html).not.toMatch(/失败节点 (input|joined)|checked=/);
    expect(html).toMatch(/<button [^>]*disabled[^>]*>查看影响范围/);
    expect(html.match(/<button /g)).toHaveLength(1);
    expect(html).toContain('预览不会提交任务');
    expect(html).toContain('整单重跑会执行全部节点');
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
    for (const text of ['预计重跑范围 · 2', 'left、joined', '阻塞的前置节点', '需复用的上游', '排除独立分支', 'right']) {
      expect(html).toContain(text);
    }
    expect(html).not.toContain('button');
  });

  it('允许按图顺序返回，拒绝选中项变更、不完整或重叠范围、错误阻塞项', async () => {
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

  it('只有完整、可提交、无阻塞且输入与预览一致的结果才能生成独立请求', () => {
    expect(prepareRepair(impact, ['left'], nodes)).toBeUndefined();
    for (const item of [
      { ...both, previewSha256: 'bad' }, { ...both, canSubmit: false }, { ...both, inheritedKeys: ['left'] },
      { ...both, reason: '尚未核对' }, { ...impact, canSubmit: true, reason: '', previewSha256: both.previewSha256 },
      { ...impact, inheritedKeys: ['right'] }, { ...impact, reason: '' },
    ]) expect(matchesImpact(item, item.selectedKeys, nodes)).toBe(false);
    expect(prepareRepair(both, ['left'], nodes)).toBeUndefined();
    const plan = prepareRepair(both, ['right', 'left'], nodes)!;
    expect(plan.body.requestKey).toMatch(/^[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}$/);
    expect(plan.body.selectedKeys).toEqual(['left', 'right']);
    expect(plan.body.effectiveKeys).toEqual(['left', 'right', 'joined']);
  });

  it('独立确认，取消不发送。连点防重，丢回执用原编号和原范围重试，定位已创建运行', async () => {
    const plan = prepareRepair(both, both.selectedKeys, nodes)!;
    const onClose = vi.fn();
    const onComplete = vi.fn();
    const onUnconfirmed = vi.fn();
    const onReject = vi.fn();
    const show = (retry: boolean) => renderToStaticMarkup(
      <RepairConfirmation run={run} account="ops" onAccessLost={lost} onClose={onClose} onReject={onReject}
        plan={plan} retry={retry} onComplete={onComplete} onUnconfirmed={onUnconfirmed} />,
    );
    const replay = { ...receipt, created: false };
    const fetch = vi.fn().mockRejectedValueOnce(new Error('connection lost')).mockResolvedValueOnce(Response.json(replay));
    vi.stubGlobal('fetch', fetch);
    const html = show(false);
    for (const text of ['将执行 · 3', 'left、right、joined', '复用上游', 'input', '排除独立分支',
      '阻塞的前置节点', '保留原运行', '再次写入数据', '确认局部重跑']) expect(html).toContain(text);
    await actions.get('取消')!();
    expect(onClose).toHaveBeenCalledOnce();
    expect(fetch).not.toHaveBeenCalled();
    show(false);
    const confirm = actions.get('确认局部重跑')!;
    await Promise.all([confirm(), confirm()]);
    expect(fetch).toHaveBeenCalledOnce();
    expect(fetch.mock.calls[0][0]).toBe('/ws/api/v1/runs/run%2F4/repair');
    expect(fetch.mock.calls[0][1].method).toBe('POST');
    expect(JSON.parse(fetch.mock.calls[0][1].body)).toEqual({
      selectedKeys: both.selectedKeys, effectiveKeys: both.effectiveKeys,
      previewSha256: both.previewSha256, requestKey: plan.body.requestKey,
    });
    expect(onUnconfirmed).toHaveBeenCalledWith(plan);
    expect(onComplete).not.toHaveBeenCalled();
    expect(show(true)).toContain('尚未收到有效回执');
    await actions.get('用原请求重试')!();
    expect(fetch.mock.calls[1][1].body).toBe(fetch.mock.calls[0][1].body);
    expect(onComplete).toHaveBeenCalledExactlyOnceWith(replay);
    expect(onUnconfirmed).toHaveBeenLastCalledWith(undefined);
    expect(onReject).not.toHaveBeenCalled();
  });

  it('拒绝伪造回执，冲突必须重新预览，权限丢失和过期会话不跳转，不触发整单', async () => {
    const plan = prepareRepair(both, both.selectedKeys, nodes)!;
    const fetch = vi.fn()
      .mockResolvedValueOnce(Response.json({ ...receipt, sourceRunId: 'foreign' }))
      .mockResolvedValueOnce(Response.json({ ...receipt, runId: 'run-fix-wrong' }))
      .mockResolvedValueOnce(Response.json({ ...receipt, created: 'yes' }))
      .mockResolvedValueOnce(Response.json({}, { status: 503 }))
      .mockResolvedValueOnce(Response.json({}, { status: 409 }))
      .mockResolvedValueOnce(Response.json({}, { status: 403 }))
      .mockResolvedValueOnce(Response.json(receipt));
    vi.stubGlobal('fetch', fetch);
    for (let i = 0; i < 4; i++) expect(await submitRepair(run.id, plan.body, current)).toBe('unknown');
    const onReject = vi.fn();
    const onComplete = vi.fn();
    const open = () => renderToStaticMarkup(<RepairConfirmation run={run} account="ops" onAccessLost={lost}
      plan={plan} retry={false} onClose={vi.fn()} onUnconfirmed={vi.fn()} onComplete={onComplete} onReject={onReject} />);
    open();
    await actions.get('确认局部重跑')!();
    expect(onReject).toHaveBeenCalledOnce();
    open();
    await actions.get('确认局部重跑')!();
    expect(lost).toHaveBeenCalledOnce();
    open();
    const stale = actions.get('确认局部重跑')!();
    identity.userAccount = 'other';
    await stale;
    expect(onComplete).not.toHaveBeenCalled();
    expect(fetch.mock.calls.every(([path]) => path.endsWith('/repair'))).toBe(true);
  });

  it('修复运行保留原运行入口、复用和排除清单，旁路节点不作为执行成功展示，不允许嵌套修复', async () => {
    const repaired: JobRunItem = {
      ...run, id: receipt.runId, triggerType: 'REPAIR', sourceRunId: 'run-abc',
      selectedKeys: ['left'], effectiveKeys: ['left', 'joined'], inheritedKeys: ['input'], excludedKeys: ['independent'],
    };
    const onOpen = vi.fn();
    const html = renderToStaticMarkup(<RepairSource run={repaired} onOpen={onOpen} />);
    for (const text of ['run-abc', 'left、joined', '复用上游', 'input', '排除独立分支', 'independent']) expect(html).toContain(text);
    await actions.get('查看原运行')!();
    expect(onOpen).toHaveBeenCalledExactlyOnceWith('run-abc');
    expect(render(repaired, { ...ready, runId: repaired.id })).toBe('');
    const job = { id: run.jobId, name: '日报', tenantId: run.tenantId, timezone: 'UTC', canRun: true };
    expect(renderToStaticMarkup(<ManualJobRun run={repaired} job={job} onRun={vi.fn()} />)).toBe('');
    const fetch = vi.fn().mockResolvedValue(Response.json({ tasks: [
      { taskKey: 'input', status: 'SUCCEEDED' }, { taskKey: 'independent', status: 'SUCCEEDED' },
      { taskKey: 'left', status: 'FAILED' }, { taskKey: 'joined', status: 'SKIPPED' },
    ] }));
    vi.stubGlobal('fetch', fetch);
    const snapshot = await readJobTimeline(repaired, current);
    const timeline = renderToStaticMarkup(<JobRunTimeline run={repaired} snapshot={snapshot} onRefresh={vi.fn()} />);
    expect(timeline).toContain('left');
    expect(timeline).toContain('joined');
    expect(timeline).not.toMatch(/independent|input|成功/);
    expect(await readJobTimeline({ ...repaired, excludedKeys: ['left'] }, current)).toMatchObject({ status: 'error' });
    expect(fetch).toHaveBeenCalledOnce();
  });
});
