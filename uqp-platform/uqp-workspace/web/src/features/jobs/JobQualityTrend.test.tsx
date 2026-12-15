import { renderToStaticMarkup } from 'react-dom/server';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { JobQualityObservation, JobQualityReport } from '../../api/lakehouse/engineering';
import type { ButtonProps } from '../../components';
import { JobQualityTrend, QualityReport } from './JobQualityTrend';
import { qualityRate, qualitySeries, readJobQuality } from './jobQualityHistory';

const session = vi.hoisted(() => ({ userAccount: 'analyst', tenantId: 'quality' }));
vi.mock('../../store/appStore', () => ({
  useAppStore: Object.assign((select: (state: typeof session) => string) => select(session), { getState: () => session }),
}));
let open: () => Promise<void>;
let inspect: () => void;
vi.mock('../../components', async (original) => {
  const ui = await original<typeof import('../../components')>();
  return {
    ...ui,
    Button: (props: ButtonProps) => {
      if (props.children === '查看质量趋势') open = props.onClick as unknown as typeof open;
      if (props.children === '查看运行详情') inspect = props.onClick as unknown as typeof inspect;
      return <ui.Button {...props} />;
    },
  };
});

const run = { id: 'r3', jobId: 'j/8', tenantId: 'quality', canViewLogs: true, jobName: '指纹日报' };
const blocked: JobQualityObservation = {
  ruleKey: 'valid_counts', taskKey: 'quality_unlock', ruleSha256: 'c'.repeat(64),
  recordedAt: '2026-12-13T01:02:03Z', attempt: 1, blocked: true, policy: 'FAIL',
  outcome: 'BLOCKED', inputCount: '9223372036854775807', invalidCount: '31415',
};
const passed: JobQualityObservation = {
  ...blocked, attempt: 2, blocked: false, outcome: 'PASSED', invalidCount: '0', recordedAt: '2026-12-13T01:05:06Z',
};
const older = { ...blocked, ruleSha256: 'c'.repeat(63) + 'b' };
const report: JobQualityReport = {
  jobId: run.jobId, tenantId: run.tenantId, canViewCounts: true, runs: [
    { runId: 'r3', startedAt: '2026-12-13T01:02:00Z', businessDate: '2026-12-10', status: 'SUCCEEDED',
      triggerType: 'BACKFILL', observations: [passed, blocked] },
    { runId: 'r2', startedAt: '2026-12-12T01:02:00Z', status: 'FAILED', triggerType: 'MANUAL', observations: [older] },
    { runId: 'r1', startedAt: '2026-12-11T01:02:00Z', status: 'FAILED', triggerType: 'RERUN', observations: [] },
  ],
};
const lost = vi.fn();
const current = () => true;
const browse = (data = report, id = run.id, onInspect = vi.fn()) => renderToStaticMarkup(
  <QualityReport report={data} currentId={id} onInspect={onInspect} />,
);
const trigger = () => renderToStaticMarkup(<JobQualityTrend run={run} onSelect={vi.fn()} onAccessLost={lost} />);

afterEach(() => {
  vi.unstubAllGlobals();
  session.userAccount = 'analyst';
  lost.mockClear();
});

describe('运行质量趋势', () => {
  it('仅点击后读取本作业最近 30 次，连点不重复请求，另支持 10 与 100 次', async () => {
    const fetch = vi.fn().mockImplementation(async () => Response.json(report));
    vi.stubGlobal('fetch', fetch);
    expect(trigger()).toContain('查看质量趋势');
    expect(fetch).not.toHaveBeenCalled();
    await Promise.all([open(), open()]);
    expect(fetch).toHaveBeenCalledOnce();
    expect(fetch.mock.calls[0][0]).toBe('/ws/api/v1/jobs/j%2F8/quality?limit=30');
    expect(fetch.mock.calls[0][1].method).toBe('GET');
    for (const limit of [10, 100] as const) {
      await readJobQuality(run, limit, current);
      expect(fetch.mock.calls.at(-1)?.[0]).toBe('/ws/api/v1/jobs/j%2F8/quality?limit=' + limit);
    }
  });

  it('按节点、规则和完整版本区分，图用最后尝试，表保留所有尝试和业务日', () => {
    const series = qualitySeries(report.runs);
    expect(series).toHaveLength(2);
    expect(series[0].byRun.get('r3')).toEqual([passed, blocked]);
    expect(series[0].byRun.get('r2')).toBeUndefined();
    expect(series[1].byRun.get('r2')).toEqual([older]);
    const separate = qualitySeries([{ ...report.runs[0], observations: [
      blocked, { ...blocked, taskKey: 'other' }, { ...blocked, ruleKey: 'another' },
    ] }]);
    expect(separate).toHaveLength(3);
    const html = browse();
    expect(html).toContain('有记录 1 / 3 次 · 阻断 0 次');
    expect(html).toContain('2026-12-10');
    expect(html).toContain('区间补数');
    expect(html).toContain('2026-12-13 09:05:06');
    expect(html).toContain('第 2 次尝试 · 通过 · 异常率 0%');
    expect(html).toContain('9,223,372,036,854,775,807');
    expect(html).toContain('31,415');
    expect(html).toContain('&lt;0.01%');
    expect(html).toContain('异常时阻断');
    expect(html).toContain('无记录');
    expect(html).not.toContain('查看运行详情');
  });

  it('计数按大整数精确处理，空输入与缺失都不误报为 0%，极小率不归零', () => {
    const rate = (invalidCount?: string, inputCount?: string) => qualityRate({ ...passed, invalidCount, inputCount })?.label;
    expect(rate()).toBeUndefined();
    expect(rate('0', '0')).toBeUndefined();
    expect(rate('0', '1')).toBe('0%');
    expect(rate('1', '8')).toBe('12.50%');
    expect(rate('1', '9223372036854775807')).toBe('<0.01%');
    expect(rate('9223372036854775806', '9223372036854775807')).toBe('>99.99%');
    expect(rate('9223372036854775807', '9223372036854775807')).toBe('100%');
    const html = browse({ ...report, runs: [{ ...report.runs[0], observations: [
      { ...passed, inputCount: '0' }, { ...blocked, inputCount: undefined, invalidCount: undefined },
    ] }] });
    expect(html).not.toContain('0%');
    expect(html).toContain('异常率 —');
  });

  it('无日志权限时只保留阻断事实，即使意外收到敏感字段也不存储或展示', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json({ ...report, canViewCounts: false })));
    const response = await readJobQuality({ ...run, canViewLogs: false }, 30, current);
    if (!response || !('report' in response)) throw new Error('缺少质量历史');
    expect(JSON.stringify(response)).not.toMatch(/31415|inputCount|invalidCount|policy|outcome/);
    const html = browse(response.report);
    expect(html).toContain('当前没有日志权限');
    expect(html).toContain('未阻断');
    expect(html).not.toMatch(/31,415|9,223|异常时阻断|策略|通过|异常率|行数/);
  });

  it('检查执行异常与规则未通过均计为阻断，只有日志授权可区分原因', async () => {
    const error = { ...blocked, attempt: 2, outcome: 'UNAVAILABLE', inputCount: undefined, invalidCount: undefined };
    const runs = [{ ...report.runs[0], status: 'FAILED', observations: [blocked, error] }];
    for (const canViewLogs of [true, false]) {
      vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json({ ...report, canViewCounts: canViewLogs, runs })));
      const response = await readJobQuality({ ...run, canViewLogs }, 30, current);
      if (!response || !('report' in response)) throw new Error('缺少质量历史');
      const html = browse(response.report);
      expect(html).toContain('阻断 1 次');
      if (canViewLogs) {
        expect(html).toContain('阻断 · 检查执行异常');
        expect(html).toContain('阻断 · 规则未通过');
        expect(html).toContain('检查执行异常 · 异常率 —');
      } else {
        expect(html).toContain('第 2 次尝试 · 阻断');
        expect(html).not.toMatch(/检查执行异常|规则未通过|异常率/);
      }
    }
    const invalid = [{ ...runs[0], observations: [{ ...error, blocked: false }] }];
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json({ ...report, runs: invalid })));
    expect(await readJobQuality(run, 30, current)).toHaveProperty('error');
  });

  it('保留缺失点，使用实际运行 ID 跳转，不拼接旧作业的规则', () => {
    expect(browse(report, 'r1')).toContain('本次运行没有该规则版本的观测记录');
    expect(browse({ ...report, runs: [report.runs[2]] })).toContain('无法判断规则是否通过');
    const jump = vi.fn();
    expect(browse(report, 'outside', jump)).toContain('原运行不在所选范围内');
    inspect();
    expect(jump).toHaveBeenCalledExactlyOnceWith('r3');
  });

  it('历史格式错误时不使用半份报告，过期访问、降权和身份切换清空记录', async () => {
    for (const change of [{ attempt: 0 }, { invalidCount: '3', inputCount: '2' }, { inputCount: 5 },
      { inputCount: '9223372036854775808' }, { ruleSha256: 'abc' }, { attempt: 2 }]) {
      const runs = [{ ...report.runs[0], observations: [passed, { ...blocked, ...change }] }];
      vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json({ ...report, runs })));
      expect(await readJobQuality(run, 30, current)).toHaveProperty('error');
    }
    for (const patch of [{ canViewCounts: false }, { tenantId: 'other' }, { jobId: 'other' }]) {
      vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json({ ...report, ...patch })));
      expect(await readJobQuality(run, 30, current)).toEqual({ denied: true });
    }
    const fetch = vi.fn().mockImplementation(async () => Response.json({}, { status: 403 }));
    vi.stubGlobal('fetch', fetch);
    trigger();
    await open();
    expect(lost).toHaveBeenCalledOnce();
    trigger();
    const stale = open();
    session.userAccount = 'someone-else';
    await stale;
    expect(lost).toHaveBeenCalledOnce();
  });
});
