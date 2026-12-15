import { renderToStaticMarkup } from 'react-dom/server';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { JobRunItem } from '../../api/lakehouse/engineering';
import type { ButtonProps } from '../../components';
import { useAppStore } from '../../store/appStore';
import { JobRunComparison } from './JobRunComparison';
import type { TimelineSnapshot } from './JobRunTimeline';

// Capture the explicit action during server rendering without initiating the request.
let add: () => Promise<void>;
vi.mock('../../components', async (importOriginal) => {
  const ui = await importOriginal<typeof import('../../components')>();
  return {
    ...ui,
    Button: (props: ButtonProps) => {
      if (props.children === '加入对比') add = props.onClick as unknown as typeof add;
      return <ui.Button {...props} />;
    },
  };
});

function run(id: string, day = 1, scheduler = 'AIRFLOW3'): JobRunItem {
  return {
    id, tenantId: 'quality', jobId: 'daily', jobName: '维测日报', triggerType: 'MANUAL', triggeredBy: 'operator',
    status: 'SUCCEEDED', startedAt: `2026-12-${String(day).padStart(2, '0')}T00:30:00Z`, durationMs: 800,
    taskResults: [{ scheduler, taskKey: 'check', status: 'SUCCEEDED' }],
    canRun: false, canViewLogs: false, hasAirflowLogs: false,
  };
}

const selected = run('current', 14);
const ready = {
  runId: selected.id, tenantId: selected.tenantId, status: 'ready', tasks: [{ taskKey: 'check', status: 'FAILED' }],
} satisfies TimelineSnapshot;
const denied = vi.fn();
const render = (runs: JobRunItem[], snapshot?: TimelineSnapshot, current = selected) =>
  renderToStaticMarkup(<JobRunComparison selected={current} runs={runs} snapshot={snapshot}
    onSelect={vi.fn()} onAccessLost={denied} />);

afterEach(() => {
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
  denied.mockClear();
});

describe('作业跨次运行对比', () => {
  it('本地矩阵不使用 Airflow 3 整单占位记录，不读取远端', () => {
    const fetch = vi.fn();
    vi.stubGlobal('fetch', fetch);
    const html = render([run('earlier', 2, 'DIRECT'), run('remote')], ready, run('local', 3, 'DIRECT'));
    expect(html).toContain('节点对比 · 2 次运行');
    expect(html).toContain('查看运行 earlier');
    expect(html).not.toMatch(/remote|加入对比/);
    expect(fetch).not.toHaveBeenCalled();
  });

  it('当前运行排队、节点不可用或快照不属于当前运行时不提供对比', () => {
    const runs = [run('other')];
    expect(render(runs)).toBe('');
    expect(render(runs, ready, { ...selected, status: 'QUEUED' })).toBe('');
    expect(render(runs, { ...ready, status: 'denied' })).toBe('');
    expect(render(runs, { ...ready, status: 'error' })).toBe('');
    expect(render(runs, { ...ready, tasks: [] })).toBe('');
    expect(render(runs, { ...ready, tenantId: 'other' })).toBe('');
    expect(render(runs, { ...ready, runId: 'other' })).toBe('');
    expect(render([selected, run('local', 3, 'DIRECT')], ready)).toBe('');
  });

  it('只列出已加载的同租户同作业最近九次已投递运行，未点按钮时不请求、不显示整单矩阵', () => {
    const fetch = vi.fn();
    vi.stubGlobal('fetch', fetch);
    const html = render([
      selected, run('h12', 12), run('local', 13, 'DIRECT'), run('legacy', 13, 'AIRFLOW'),
      { ...run('foreign', 13), tenantId: 'foreign' }, { ...run('another', 13), jobId: 'another' },
      { ...run('queued', 13), status: 'QUEUED' }, { ...run('invalid'), startedAt: '' },
      ...Array.from({ length: 12 }, (_, i) => run('h' + (i + 1), i + 1)),
    ], ready);
    expect(html.match(/<option /g)).toHaveLength(9);
    expect(html).toContain('2026-12-12 08:30:00 · h12');
    expect(html.indexOf('h12')).toBeLessThan(html.indexOf('h4'));
    expect(html).not.toMatch(/foreign|another|local|legacy|queued|invalid|current|节点对比 ·|value="h[123]"/);
    expect(html).toContain('加入对比');
    expect(fetch).not.toHaveBeenCalled();
  });

  it('一次只查选中运行的时间线，连点时不重复请求，不查日志', async () => {
    const identity = { ...useAppStore.getState(), tenantId: selected.tenantId };
    vi.spyOn(useAppStore, 'getState').mockReturnValue(identity);
    const fetch = vi.fn().mockResolvedValue(Response.json({ tasks: ready.tasks }));
    vi.stubGlobal('fetch', fetch);
    render([run('old'), run('latest/2', 2)], ready);
    await Promise.all([add(), add()]);
    expect(fetch).toHaveBeenCalledOnce();
    expect(fetch.mock.calls[0][0]).toMatch(/\/runs\/latest%2F2\/timeline$/);
    expect(denied).not.toHaveBeenCalled();
  });

  it('权限收回时清空并通知外层，忽略切换身份后才到达的旧拒绝响应', async () => {
    const identity = { ...useAppStore.getState(), tenantId: selected.tenantId };
    const session = vi.spyOn(useAppStore, 'getState').mockReturnValue(identity);
    const fetch = vi.fn().mockImplementation(async () => Response.json({}, { status: 403 }));
    vi.stubGlobal('fetch', fetch);
    render([run('old')], ready);
    await add();
    expect(denied).toHaveBeenCalledOnce();
    render([run('old')], ready);
    const stale = add();
    session.mockReturnValue({ ...identity, userAccount: 'someone-else' });
    await stale;
    expect(fetch).toHaveBeenCalledTimes(2);
    expect(denied).toHaveBeenCalledOnce();
  });
});
