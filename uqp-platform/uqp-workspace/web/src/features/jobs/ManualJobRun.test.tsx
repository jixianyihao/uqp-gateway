import { renderToStaticMarkup } from 'react-dom/server';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { engineeringApi, type JobRunItem } from '../../api/lakehouse/engineering';
import type { ModalProps } from '../../components';
import { ManualJobRun, recordedBusinessDate, RunDateDialog, runDateSettings, type RunnableJob, validBusinessDate } from './ManualJobRun';

vi.mock('../../components', async (importOriginal) => ({
  ...await importOriginal<typeof import('../../components')>(),
  Modal: ({ children, footer }: ModalProps) => <>{children}{footer}</>,
}));

const job: RunnableJob = {
  id: 'activate', tenantId: 'terminal', name: '激活量日报', canRun: true,
  timezone: 'Asia/Shanghai', businessDateOffsetDays: -1,
};
const run: JobRunItem = {
  id: 'r1', jobId: job.id, tenantId: job.tenantId, jobName: job.name,
  triggerType: 'MANUAL', triggeredBy: 'operator', status: 'FAILED', startedAt: '', durationMs: 4,
  canRun: true, canViewLogs: false, hasAirflowLogs: false,
  taskResults: [{ taskName: '激活汇总', status: 'FAILED', durationMs: 4, rowCount: 0, businessDate: '2024-02-29' }],
};

afterEach(() => {
  vi.useRealTimers();
  vi.unstubAllGlobals();
});

describe('手动作业业务日期', () => {
  it('Git 生效版本单独决定运行时区和日期参数，不从草稿继承缺失参数', () => {
    const draw = (j: RunnableJob, r?: JobRunItem) =>
      renderToStaticMarkup(<ManualJobRun job={j} run={r} onRun={vi.fn()} />);
    const published = { ...job, runTimezone: 'UTC' };
    expect(runDateSettings(published)).toEqual({ timezone: 'UTC', offset: undefined });
    expect(draw(published)).toContain('立即运行');
    expect(draw(published, run)).toContain('当前作业未启用业务日期');
    const enabled = { ...published, businessDateOffsetDays: undefined, runBusinessDateOffsetDays: 0 };
    expect(runDateSettings(enabled)).toEqual({ timezone: 'UTC', offset: 0 });
    expect(draw(enabled)).toContain('选择日期运行');
    expect(runDateSettings({ ...job, runBusinessDateOffsetDays: -4 })).toEqual({ timezone: job.timezone, offset: -1 });
  });

  it('排队中或未取得终态时不提供手动重跑', () => {
    for (const status of ['QUEUED', 'RUNNING'] as const) {
      expect(renderToStaticMarkup(<ManualJobRun job={job} run={{ ...run, status }} onRun={vi.fn()}>重跑</ManualJobRun>)).toBe('');
    }
  });

  it('只接受完整的 1900 至 9999 年公历日期', () => {
    for (const value of ['1900-01-01', '2000-02-29', '9999-12-31']) expect(validBusinessDate(value)).toBe(true);
    for (const value of ['', '1899-12-31', '1900-02-29', '2026-2-08', '2026-04-31', '2024-01-01Z', '10000-01-01']) {
      expect(validBusinessDate(value)).toBe(false);
    }
  });

  it('按作业时区展示默认日期，重跑优先沿用执行时的实际日期', () => {
    vi.useFakeTimers();
    vi.setSystemTime(new Date('2026-12-14T20:00:00Z'));
    const dialog = (original?: string) => renderToStaticMarkup(
      <RunDateDialog name={job.name} timezone={job.timezone} offset={-1}
        original={original} rerun={!!original} onClose={vi.fn()} onRun={vi.fn()} />,
    );
    const manual = dialog();
    expect(manual).toContain('预计 2026-12-14');
    expect(manual).toContain(job.timezone);
    expect(manual).not.toContain('沿用原日期');
    const rerun = dialog(recordedBusinessDate(run.taskResults) ?? undefined);
    expect(rerun).toContain('沿用原日期');
    expect(rerun).toContain('2024-02-29');
    expect(rerun).not.toContain('2026-12-14');
    expect(rerun).toContain('指定日期不再应用偏移');
  });

  it('历史运行无参数时不生成日期，拒绝使用矛盾或无效的日期重跑', () => {
    expect(recordedBusinessDate([{}, {}])).toBeUndefined();
    expect(recordedBusinessDate([{ businessDate: '2026-02-29' }])).toBeNull();
    const original = run.taskResults[0];
    expect(recordedBusinessDate([original, original])).toBe('2024-02-29');
    const taskResults = [original, { ...original, businessDate: '2024-03-01' }];
    const draw = (j: RunnableJob, r: JobRunItem) => renderToStaticMarkup(
      <ManualJobRun job={j} run={r} onRun={vi.fn()}>重跑</ManualJobRun>,
    );
    expect(draw(job, { ...run, taskResults })).toContain('原业务日期异常');
    expect(draw({ ...job, businessDateOffsetDays: undefined }, run)).toContain('当前作业未启用业务日期');
    expect(draw(job, { ...run, tenantId: 'other' })).toBe('');
    expect(draw(job, { ...run, canRun: false })).toBe('');
    expect(draw({ ...job, canRun: false }, run)).toBe('');
    expect(draw(job, run)).toContain('重跑');
  });

  it('仅提交触发模式和选定日期，默认运行不传空参数', async () => {
    const fetch = vi.fn()
      .mockResolvedValueOnce(Response.json(run))
      .mockResolvedValueOnce(Response.json(run))
      .mockResolvedValueOnce(Response.json(run));
    vi.stubGlobal('fetch', fetch);
    await engineeringApi.runJob(job.id, 'MANUAL');
    await engineeringApi.runJob(job.id, 'RERUN', recordedBusinessDate(run.taskResults) ?? undefined);
    await engineeringApi.runJob(job.id, 'MANUAL', undefined, { region: 'cn-east' });
    expect(JSON.parse(fetch.mock.calls[0][1].body)).toEqual({ triggerType: 'MANUAL' });
    expect(JSON.parse(fetch.mock.calls[1][1].body)).toEqual({ triggerType: 'RERUN', businessDate: '2024-02-29' });
    expect(JSON.parse(fetch.mock.calls[2][1].body)).toEqual({ triggerType: 'MANUAL', parameters: { region: 'cn-east' } });
  });

  it('作业声明默认参数时显示带参运行入口与参数覆盖输入框', () => {
    const paramJob: RunnableJob = { ...job, businessDateOffsetDays: undefined, parameters: { region: 'cn-east' } };
    expect(renderToStaticMarkup(<ManualJobRun job={paramJob} onRun={vi.fn()} />)).toContain('带参运行');
    const dialog = renderToStaticMarkup(
      <RunDateDialog name={paramJob.name} timezone={paramJob.timezone} declaredParams={paramJob.parameters}
        rerun={false} onClose={vi.fn()} onRun={vi.fn()} />,
    );
    expect(dialog).toContain('运行时作业参数覆盖');
    expect(dialog).toContain('region');
  });
});
