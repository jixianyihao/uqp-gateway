import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { engineeringApi, type JobRunItem } from '../../api/lakehouse/engineering';
import {
  Alert,
  Button,
  Drawer,
  EmptyState,
  Input,
  KeyValueList,
  SearchInput,
  Select,
  Spinner,
  Tag,
  toast,
} from '../../components';
import { formatDateTime, formatDuration } from '../../lib/format';
import { FilterChip, KpiStrip, RunStatusTag, safeErrMsg } from '../../pages/lakehouse/shared';
import { useAppStore } from '../../store/appStore';
import { jobAccessLost, readRunDetail, type RunDetailLogs } from './jobAccess';
import { ManualJobRun, recordedBusinessDate, type RunnableJob } from './ManualJobRun';
import { JobRunComparison } from './JobRunComparison';
import { JobQualityTrend } from './JobQualityTrend';
import { JobRepairPreview, RepairSource } from './JobRepairPreview';
import type { RepairPlan } from './jobRepair';
import { JobRunTimeline, readJobTimeline, type TimelineSnapshot } from './JobRunTimeline';

function showBusinessDate(run: JobRunItem) {
  const date = recordedBusinessDate(run.taskResults);
  return date === null ? '日期异常' : date ?? '—';
}

const triggerLabel = (cause: string) =>
  cause === 'REPAIR' ? '局部重跑' : cause === 'BACKFILL' ? '区间补数' : cause === 'ASSET' ? '表更新触发 (Asset)' : cause;

/** SVG 作业运行时长直方图（吸收原 M4 RunHistogram 视觉范式，展示最近 30 次真实运行耗时）。 */
const RunHistogram: React.FC<{
  runs: JobRunItem[];
  onSelect: (run: JobRunItem) => void;
}> = ({ runs, onSelect }) => {
  const sample = [...runs].slice(0, 30).reverse();
  const maxDur = Math.max(100, ...sample.map((r) => r.durationMs || 100));
  if (sample.length === 0) return null;

  return (
    <div className="lh-histogram-box">
      <div className="row" style={{ justifyContent: 'space-between', marginBottom: 8 }}>
        <strong style={{ fontSize: 13 }}>最近 {sample.length} 次运行耗时分布（毫秒）</strong>
        <div className="row gap-2" style={{ fontSize: 12 }}>
          <span style={{ color: '#1b8a4b' }}>● 成功</span>
          <span style={{ color: '#c83a3a' }}>● 失败</span>
          <span style={{ color: '#2272b4' }}>● 运行中</span>
        </div>
      </div>
      <svg width="100%" height={116} viewBox={`0 0 ${Math.max(300, sample.length * 26)} 116`} preserveAspectRatio="none">
        {sample.map((r, i) => {
          const h = Math.max(10, Math.round(((r.durationMs || 50) / maxDur) * 92));
          const x = i * 26 + 4;
          const y = 104 - h;
          const fill = r.status === 'SUCCEEDED' ? '#279b5b' : r.status === 'FAILED' ? '#d44545' : '#2272b4';
          return (
            <g key={r.id} style={{ cursor: 'pointer' }} onClick={() => onSelect(r)}>
              <title>{`${r.jobName} · ${r.status} · ${formatDuration(r.durationMs)} · ${formatDateTime(r.startedAt)}`}</title>
              <rect x={x} y={y} width={18} height={h} rx={3} fill={fill} opacity={0.9} />
            </g>
          );
        })}
        <line x1={0} y1={106} x2={Math.max(300, sample.length * 26)} y2={106} stroke="var(--db-border-base)" strokeWidth={1} />
      </svg>
    </div>
  );
};

export const RunsPage: React.FC = () => {
  const jobFilter = useAppStore((s) => s.navParams.id ?? '');
  const tenantId = useAppStore((s) => s.tenantId);
  const userAccount = useAppStore((s) => s.userAccount);
  // Drop old details, task timelines and logs at render time when changing identities.
  return <RunBrowser key={JSON.stringify([tenantId, userAccount, jobFilter])}
    tenantId={tenantId} userAccount={userAccount} jobFilter={jobFilter} />;
};

function RunBrowser({ tenantId, userAccount, jobFilter }: {
  tenantId: string;
  userAccount: string;
  jobFilter: string;
}) {
  const setNavParam = useAppStore((s) => s.setNavParam);
  const navigate = useAppStore((s) => s.navigate);

  const [runs, setRuns] = useState<JobRunItem[]>([]);
  const [jobs, setJobs] = useState<RunnableJob[]>([]);
  const byId = useMemo(() => new Map(jobs.map((job) => [job.id, job])), [jobs]);
  const [loading, setLoading] = useState(true);
  const [statusFilter, setStatusFilter] = useState<string>('');
  const [triggerFilter, setTriggerFilter] = useState<string>('');
  const [dateFrom, setDateFrom] = useState<string>('');
  const [dateTo, setDateTo] = useState<string>('');
  const [search, setSearch] = useState('');
  const [selectedRun, setSelectedRun] = useState<JobRunItem | null>(null);
  const [timeline, setTimeline] = useState<TimelineSnapshot>();
  const [afLogs, setAfLogs] = useState<RunDetailLogs>(null);
  const [afLogsLoading, setAfLogsLoading] = useState(false);
  const [rerunning, setRerunning] = useState(false);
  // Keep lost receipts across drawer refreshes, scoped to this account and tenant.
  const [unconfirmed, setUnconfirmed] = useState(new Map<string, RepairPlan>());
  const detailRequest = useRef(0);
  const listRequest = useRef(0);

  const closeDetail = useCallback(() => {
    ++detailRequest.current;
    setSelectedRun(null);
    setTimeline(undefined);
    setAfLogs(null);
    setAfLogsLoading(false);
  }, []);

  const loadAll = useCallback(async () => {
    const ticket = ++listRequest.current;
    closeDetail();
    setLoading(true);
    setRuns([]);
    setJobs([]);
    try {
      const [r, j] = await Promise.all([engineeringApi.listRuns(jobFilter || undefined, 100), engineeringApi.listJobs()]);
      if (ticket !== listRequest.current) return;
      setRuns(r);
      setJobs(j.map(({ id, tenantId, name, timezone, canRun, businessDateOffsetDays, runTimezone, runBusinessDateOffsetDays }) =>
        ({ id, tenantId, name, timezone, canRun, businessDateOffsetDays, runTimezone, runBusinessDateOffsetDays })));
      return true;
    } catch (err) {
      if (ticket !== listRequest.current) return;
      if (jobFilter && jobAccessLost(err)) setNavParam('id', undefined);
      toast.error('加载作业运行记录失败', safeErrMsg(err));
    } finally {
      if (ticket === listRequest.current) setLoading(false);
    }
  }, [jobFilter, closeDetail, setNavParam]);

  useEffect(() => {
    void loadAll();
    return () => {
      listRequest.current += 1;
      detailRequest.current += 1;
    };
  }, [loadAll, tenantId, userAccount]);

  const openRunDetail = async (row: Pick<JobRunItem, 'id' | 'tenantId' | 'jobId'>, expectedSource?: string) => {
    if (row.tenantId !== tenantId) return;
    closeDetail();
    const ticket = detailRequest.current;
    const current = () => {
      const identity = useAppStore.getState();
      return ticket === detailRequest.current && identity.tenantId === tenantId && identity.userAccount === userAccount;
    };
    setAfLogsLoading(true);
    try {
      const logs = await readRunDetail(row.id, current, (fresh) => {
        if (fresh.tenantId !== tenantId || fresh.jobId !== row.jobId) throw new Error('运行所属作业或租户已变化');
        if (expectedSource && (fresh.triggerType !== 'REPAIR' || fresh.sourceRunId !== expectedSource)) {
          throw new Error('无法核对局部重跑的原运行，请刷新列表');
        }
        setSelectedRun(fresh);
        void readJobTimeline(fresh, current).then((snapshot) => {
          if (!snapshot || !current()) return;
          if (snapshot.status === 'denied') {
            void loadAll();
            toast.warning('运行记录访问权限已变化，已刷新列表');
          } else setTimeline(snapshot);
        });
        setRuns((list) => list.map((r) => {
          if (r.id === fresh.id) return fresh;
          return r.jobId === fresh.jobId ? { ...r, canRun: fresh.canRun, canViewLogs: fresh.canViewLogs } : r;
        }));
      });
      if (current()) setAfLogs(logs);
    } catch (err) {
      if (!current()) return;
      if (jobAccessLost(err)) void loadAll();
      toast.error('无法读取运行详情或日志', safeErrMsg(err));
    } finally {
      if (current()) setAfLogsLoading(false);
    }
  };

  const filtered = useMemo(() => {
    const q = search.trim().toLowerCase();
    return runs.filter((r) => {
      if (statusFilter && r.status !== statusFilter) return false;
      if (triggerFilter && r.triggerType !== triggerFilter) return false;
      if (dateFrom && r.startedAt && r.startedAt.slice(0, 10) < dateFrom) return false;
      if (dateTo && r.startedAt && r.startedAt.slice(0, 10) > dateTo) return false;
      if (!q) return true;
      return r.jobName.toLowerCase().includes(q) || r.id.toLowerCase().includes(q) ||
        r.triggeredBy.toLowerCase().includes(q) || recordedBusinessDate(r.taskResults)?.includes(q);
    });
  }, [runs, statusFilter, triggerFilter, dateFrom, dateTo, search]);

  const rerunJob = async (row: JobRunItem, businessDate?: string, parameters?: Record<string, string>) => {
    if (!row.canRun || row.tenantId !== tenantId || rerunning || row.triggerType === 'REPAIR' || unconfirmed.has(row.id)) return;
    closeDetail();
    const ticket = detailRequest.current;
    setRerunning(true);
    try {
      const run = await engineeringApi.runJob(row.jobId, 'RERUN', businessDate, parameters);
      if (ticket !== detailRequest.current) return;
      toast.success('已重新触发运行', `${run.jobName} · 状态 ${run.status}`);
      const pending = loadAll();
      const reload = detailRequest.current;
      if (await pending && reload === detailRequest.current) void openRunDetail(run);
    } catch (err) {
      if (ticket !== detailRequest.current) return;
      if (jobAccessLost(err)) void loadAll();
      toast.error('重跑失败', safeErrMsg(err));
    } finally {
      setRerunning(false);
    }
  };

  const finished = filtered.filter((r) => r.status === 'SUCCEEDED' || r.status === 'FAILED');
  const avgMs = finished.length
    ? Math.round(finished.reduce((s, r) => s + (r.durationMs || 0), 0) / finished.length)
    : 0;

  return (
    <div className="db-page">
      <header className="db-page__header">
        <div className="db-page__title-group">
          <h1 className="db-page__title">作业运行记录</h1>
          <p className="db-page__subtitle">查看有权访问的作业状态和耗时，获授权后可查看脱敏日志。</p>
        </div>
        <div className="db-page__actions">
          <Button icon="nav-jobs" onClick={() => navigate('jobs')}>
            前往作业调度
          </Button>
          <Button variant="primary" icon="refresh" onClick={() => void loadAll()}>
            刷新
          </Button>
        </div>
      </header>

      <div className="db-page__body">
        <KpiStrip
          items={[
            { label: '运行总次数', value: filtered.length },
            { label: '成功次数', value: filtered.filter((r) => r.status === 'SUCCEEDED').length },
            { label: '失败次数', value: filtered.filter((r) => r.status === 'FAILED').length },
            { label: '已结束运行平均耗时', value: finished.length ? formatDuration(avgMs) : '—' },
          ]}
        />

        <RunHistogram runs={finished} onSelect={(r) => void openRunDetail(r)} />

        <div className="lh-filterbar" style={{ flexWrap: 'wrap' }}>
          <div style={{ width: 240 }}>
            <SearchInput value={search} placeholder="作业名、运行 ID、业务日期或触发人…" onChange={setSearch} />
          </div>
          <div style={{ width: 190 }}>
            <Select
              aria-label="按作业筛选"
              value={jobFilter}
              options={[{ value: '', label: '全部作业' }, ...jobs.map((j) => ({ value: j.id, label: j.name }))]}
              onChange={(value) => setNavParam('id', value || undefined)}
            />
          </div>
          <div style={{ width: 140 }}>
            <Select
              aria-label="按触发方式筛选"
              value={triggerFilter}
              options={[
                { value: '', label: '全部触发方式' },
                { value: 'MANUAL', label: '手动触发' },
                { value: 'SCHEDULED', label: '定时计划' },
                { value: 'ASSET', label: '表更新触发 (Asset)' },
                { value: 'BACKFILL', label: '区间补数' },
                { value: 'REPAIR', label: '局部重跑' },
                { value: 'RERUN', label: '整单重跑' },
              ]}
              onChange={setTriggerFilter}
            />
          </div>
          <div style={{ width: 140 }}>
            <Input aria-label="开始日期" type="date" value={dateFrom} onChange={(e) => setDateFrom(e.target.value)} />
          </div>
          <div style={{ width: 140 }}>
            <Input aria-label="截止日期" type="date" value={dateTo} onChange={(e) => setDateTo(e.target.value)} />
          </div>
          <FilterChip active={statusFilter === ''} onClick={() => setStatusFilter('')}>
            全部状态
          </FilterChip>
          <FilterChip active={statusFilter === 'QUEUED'} onClick={() => setStatusFilter('QUEUED')}>
            排队中
          </FilterChip>
          <FilterChip active={statusFilter === 'RUNNING'} onClick={() => setStatusFilter('RUNNING')}>
            运行中
          </FilterChip>
          <FilterChip active={statusFilter === 'SUCCEEDED'} onClick={() => setStatusFilter('SUCCEEDED')}>
            仅看成功
          </FilterChip>
          <FilterChip active={statusFilter === 'FAILED'} onClick={() => setStatusFilter('FAILED')}>
            仅看失败
          </FilterChip>
        </div>

        {loading ? (
          <div style={{ padding: 48, textAlign: 'center' }}>
            <Spinner size={24} label="正在加载运行记录…" />
          </div>
        ) : filtered.length === 0 ? (
          <EmptyState
            icon="nav-runs"
            title="暂无运行记录"
            description="在「作业调度」页面触发作业运行后，所有真实执行历史与耗时直方图将在此展示。"
            actions={
              <Button variant="primary" onClick={() => navigate('jobs')}>
                前往作业调度
              </Button>
            }
          />
        ) : (
          <div className="db-table-scroll">
            <table className="db-table">
              <thead>
                <tr>
                  <th>运行 ID</th>
                  <th>作业名称</th>
                  <th>业务日期</th>
                  <th>状态</th>
                  <th>触发方式</th>
                  <th>触发人</th>
                  <th>任务进度</th>
                  <th>总耗时</th>
                  <th>入队或开始时间</th>
                  <th style={{ textAlign: 'right' }}>操作</th>
                </tr>
              </thead>
              <tbody>
                {filtered.map((r) => (
                  <tr key={r.id}>
                    <td className="db-nowrap">
                      <button type="button" className="db-namecell__link" onClick={() => void openRunDetail(r)}>
                        {r.id}
                      </button>
                    </td>
                    <td>{r.jobName}</td>
                    <td className="db-nowrap">{showBusinessDate(r)}</td>
                    <td>
                      <RunStatusTag status={r.status} />
                    </td>
                    <td>
                      <Tag>{triggerLabel(r.triggerType)}</Tag>
                    </td>
                    <td>{r.triggeredBy}</td>
                    <td>{r.triggerType === 'REPAIR' ? '局部执行' :
                      r.taskResults?.some((task) => task.scheduler === 'AIRFLOW3') ? '整单状态' : `${r.taskResults?.length ?? 0} 个任务`}</td>
                    <td className="db-nowrap">{r.status === 'QUEUED' ? '—' : formatDuration(r.durationMs)}</td>
                    <td className="db-nowrap">{formatDateTime(r.startedAt)}</td>
                    <td style={{ textAlign: 'right' }} className="db-nowrap">
                      <Button size="small" variant="ghost" onClick={() => void openRunDetail(r)}>
                        {r.canViewLogs && r.hasAirflowLogs ? '详情与日志' : '运行详情'}
                      </Button>
                      <ManualJobRun
                        job={byId.get(r.jobId)}
                        run={r}
                        variant="ghost"
                        disabled={rerunning || unconfirmed.has(r.id)}
                        onRun={(date, params) => void rerunJob(r, date, params)}
                      >
                        整单重跑
                      </ManualJobRun>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </div>

      <Drawer
        open={Boolean(selectedRun) || afLogsLoading}
        onClose={closeDetail}
        title={selectedRun ? `运行详情 · ${selectedRun.jobName}` : '运行详情'}
        width={760}
      >
        {!selectedRun && afLogsLoading && <Spinner label="正在核对当前运行记录…" />}
        {selectedRun ? (
          <div className="db-form-stack">
            <div className="row gap-2" style={{ flexWrap: 'wrap' }}>
              <RunStatusTag status={selectedRun.status} />
              <div className="spacer" />
              <JobQualityTrend key={JSON.stringify([tenantId, userAccount, selectedRun.jobId, selectedRun.id, selectedRun.canViewLogs])}
                run={selectedRun} onSelect={openRunDetail} onAccessLost={() => {
                  void loadAll();
                  toast.warning('作业或质量记录访问权限已变化，已刷新列表');
                }} />
              <ManualJobRun
                job={byId.get(selectedRun.jobId)}
                run={selectedRun}
                variant="primary"
                loading={rerunning}
                disabled={unconfirmed.has(selectedRun.id)}
                onRun={(date, params) => void rerunJob(selectedRun, date, params)}
              >
                整单重跑
              </ManualJobRun>
            </div>
            <KeyValueList
              items={[
                { label: '运行 ID', value: selectedRun.id },
                { label: '所属作业', value: selectedRun.jobName },
                { label: '业务日期', value: showBusinessDate(selectedRun) },
                { label: '触发方式', value: `${triggerLabel(selectedRun.triggerType)}（${selectedRun.triggeredBy}）` },
                { label: selectedRun.status === 'QUEUED' ? '入队时间' : '开始时间', value: formatDateTime(selectedRun.startedAt) },
                { label: '总耗时', value: selectedRun.status === 'QUEUED' ? '—' : formatDuration(selectedRun.durationMs) },
              ]}
            />
            <RepairSource run={selectedRun} onOpen={(id) => void openRunDetail({ id, tenantId, jobId: selectedRun.jobId })} />
            <JobRunTimeline run={selectedRun} snapshot={timeline} onRefresh={() => void openRunDetail(selectedRun)} />
            <JobRepairPreview key={JSON.stringify(['repair', tenantId, userAccount, selectedRun.id])}
              run={selectedRun} snapshot={timeline} unconfirmed={unconfirmed.get(selectedRun.id)}
              onUnconfirmed={(plan) => setUnconfirmed((previous) => {
                const next = new Map(previous);
                if (plan) next.set(selectedRun.id, plan);
                else next.delete(selectedRun.id);
                return next;
              })}
              onComplete={async ({ runId, sourceRunId, created }) => {
                toast.success(created ? '已创建局部重跑' : '已核对原局部重跑请求', runId);
                const loadingList = loadAll();
                const ticket = detailRequest.current;
                if (await loadingList && ticket === detailRequest.current) {
                  void openRunDetail({ id: runId, jobId: selectedRun.jobId, tenantId }, sourceRunId);
                }
              }}
              onAccessLost={() => {
                void loadAll();
                toast.warning('作业运行权限已变化，已刷新列表');
              }} />
            <JobRunComparison key={JSON.stringify([tenantId, userAccount, selectedRun.id])}
              selected={selectedRun} runs={runs} snapshot={timeline} onSelect={openRunDetail}
              onAccessLost={() => {
                void loadAll();
                toast.warning('历史运行的访问权限已变化，已刷新列表');
              }} />

            {!selectedRun.canViewLogs && selectedRun.taskResults.some((task) => task.scheduler === 'AIRFLOW' || task.scheduler === 'AIRFLOW3') && (
              <Alert tone="info" title="当前账号没有日志查看权限" />
            )}
            {selectedRun.canViewLogs && selectedRun.hasAirflowLogs ? (
              <div className="db-drawersection">
                <div className="row" style={{ justifyContent: 'space-between', marginBottom: 6 }}>
                  <div className="db-drawersection__title" style={{ margin: 0 }}>
                    Apache Airflow 脱敏日志
                  </div>
                  <Button
                    size="small"
                    variant="ghost"
                    icon="refresh"
                    loading={afLogsLoading}
                    onClick={() => void openRunDetail(selectedRun)}
                  >
                    刷新日志
                  </Button>
                </div>
                {afLogsLoading ? (
                  <Spinner size={18} label="正在加载脱敏日志…" />
                ) : afLogs === 'unverified' ? (
                  <Alert tone="info" title="无法核验这次运行对应的 Airflow 日志。你仍可查看运行详情。" />
                ) : (afLogs?.taskInstances ?? []).length > 0 ? (
                  (afLogs?.taskInstances ?? []).map((ti) => (
                    <div key={ti.taskId} style={{ marginBottom: 10 }}>
                      <div className="row gap-2" style={{ fontSize: 12, marginBottom: 4 }}>
                        <strong>{ti.taskId}</strong>
                        <Tag tone={ti.state === 'success' ? 'success' : ti.state === 'failed' ? 'danger' : 'neutral'}>
                          {ti.state}
                        </Tag>
                        <span className="muted">第 {ti.tryNumber} 次尝试</span>
                      </div>
                      <pre
                        style={{
                          margin: 0,
                          padding: 10,
                          borderRadius: 6,
                          background: '#0f172a',
                          color: '#e2e8f0',
                          fontSize: 11.5,
                          maxHeight: 220,
                          overflow: 'auto',
                          whiteSpace: 'pre-wrap',
                        }}
                      >
                        {ti.log || '（暂无日志输出）'}
                      </pre>
                    </div>
                  ))
                ) : afLogs?.cachedLog ? (
                  <pre
                    style={{
                      margin: 0,
                      padding: 10,
                      borderRadius: 6,
                      background: '#0f172a',
                      color: '#e2e8f0',
                      fontSize: 11.5,
                      maxHeight: 220,
                      overflow: 'auto',
                      whiteSpace: 'pre-wrap',
                    }}
                  >
                    {afLogs.cachedLog}
                  </pre>
                ) : <span className="db-muted">暂无日志内容，可稍后刷新。</span>}
              </div>
            ) : null}
          </div>
        ) : null}
      </Drawer>
    </div>
  );
}
