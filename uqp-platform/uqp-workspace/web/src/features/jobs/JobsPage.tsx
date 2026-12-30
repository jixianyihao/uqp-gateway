import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  engineeringApi,
  type AirflowStatus,
  type JobAcl,
  type JobItem,
  type JobRecentRun,
  type SparkStatus,
  type UnifiedPipelineItem,
} from '../../api/lakehouse/engineering';
import {
  etlReleasePayload,
  governanceApi,
  validEtlDirectory,
  type EtlDestination,
  type EtlRepositories,
  type PrincipalItem,
} from '../../api/lakehouse/governance';
import { WorkspaceHttpError } from '../../api/httpBackend';
import {
  Button,
  Dropdown,
  EmptyState,
  Field,
  Input,
  Menu,
  MenuItem,
  MenuSeparator,
  Modal,
  SearchInput,
  Select,
  Spinner,
  Tabs,
  Tag,
  Textarea,
  toast,
} from '../../components';
import { Icon } from '../../icons/Icon';
import { formatDateTime, formatDuration } from '../../lib/format';
import { useAppStore } from '../../store/appStore';
import { isCurrentTenantAdmin } from '../access/tenantAccess';
import { AssetLegoCanvas } from './AssetLegoCanvas';
import { BackfillJob } from './BackfillJob';
import { BindAirflowDagModal } from './BindAirflowDagModal';
import { JobAclModal } from './JobAclModal';
import { JobCodeModal } from './JobCodeModal';
import { JobDetailView } from './JobDetailView';
import { JobEditorModal } from './JobEditorModal';
import { JobProjectMembersModal } from './JobProjectMembersModal';
import { ManualJobRun } from './ManualJobRun';
import { NativeBackfillButton } from './NativeBackfillModal';
import { PipelineDetailView } from './PipelineDetailView';
import { loadReleaseJob, ReleaseJobSummary } from './ReleaseJobSummary';
import { RunsPage } from './RunsPage';
import { jobAccessLost } from './jobAccess';
import {
  FavoriteStarButton,
  FilterChip,
  KpiStrip,
  RunStatusTag,
  safeErrMsg,
} from '../../pages/lakehouse/shared';

function miniRunColor(status: string): string {
  if (status === 'SUCCEEDED') return '#1b8a4b';
  if (status === 'FAILED') return '#c83a3a';
  if (status === 'RUNNING' || status === 'QUEUED') return '#2272b4';
  if (status === 'CANCELLED') return '#d97706';
  return '#cbd5e1';
}

const MiniRunsBar: React.FC<{ runs?: JobRecentRun[]; onOpenRuns: () => void }> = ({ runs, onOpenRuns }) => {
  const list = [...(runs ?? [])].slice(0, 5).reverse();
  const padded = Array.from({ length: 5 }, (_, idx) => {
    const offset = 5 - list.length;
    return idx >= offset ? list[idx - offset] : null;
  });
  return (
    <span className="db-runs-mini" title={list.length ? `最近 ${list.length} 次运行（点击查看全部）` : '暂无运行记录'}>
      {padded.map((r, i) => (
        <button
          key={r?.id ?? `empty-${i}`}
          type="button"
          className="db-runs-mini__dot"
          style={{ background: r ? miniRunColor(r.status) : '#e2e8f0' }}
          title={r ? `${r.id} · ${r.status} · ${formatDuration(r.durationMs)} · ${formatDateTime(r.startedAt)}` : '无记录'}
          aria-label={r ? `运行 ${r.id} 状态 ${r.status}` : '无历史运行'}
          onClick={onOpenRuns}
        />
      ))}
    </span>
  );
};

export const JobsPage: React.FC = () => {
  const navParams = useAppStore((s) => s.navParams);
  const setNavParam = useAppStore((s) => s.setNavParam);
  const navigate = useAppStore((s) => s.navigate);
  const tenantId = useAppStore((s) => s.tenantId);
  const userAccount = useAppStore((s) => s.userAccount);
  const canManageProjects = useAppStore(isCurrentTenantAdmin);

  const [topTab, setTopTab] = useState<'list' | 'lego' | 'runs'>(() =>
    navParams.tab === 'runs' ? 'runs' : navParams.tab === 'lego' ? 'lego' : 'list',
  );
  const [jobs, setJobs] = useState<JobItem[]>([]);
  const [pipelines, setPipelines] = useState<UnifiedPipelineItem[]>([]);
  const [servicePrincipals, setServicePrincipals] = useState<PrincipalItem[]>([]);
  const [afStatus, setAfStatus] = useState<AirflowStatus | null>(null);
  const [spStatus, setSpStatus] = useState<SparkStatus | null>(null);
  const [loading, setLoading] = useState(true);

  // Filters matching Databricks Jobs & Pipelines
  const [search, setSearch] = useState('');
  const [assetKind, setAssetKind] = useState<'ALL' | 'JOBS' | 'PIPELINES'>('ALL');
  const [pipelineSubType, setPipelineSubType] = useState<'ALL' | 'ETL' | 'INGESTION'>('ALL');
  const [scopeFilter, setScopeFilter] = useState<'ACCESSIBLE' | 'OWNED' | 'FAVORITES'>('ACCESSIBLE');
  const [onlyEnabled, setOnlyEnabled] = useState(false);
  const [tagFilter, setTagFilter] = useState('');
  const [showCreateBanner, setShowCreateBanner] = useState(true);
  const [cols, setCols] = useState({
    id: false,
    tasks: true,
    trigger: true,
    runAs: true,
    tags: true,
    recentRuns: true,
  });

  // Full-page detail selection
  const [selectedJob, setSelectedJob] = useState<JobItem | null>(null);
  const [selectedPipeline, setSelectedPipeline] = useState<UnifiedPipelineItem | null>(null);

  const [runningId, setRunningId] = useState<string | null>(null);
  const [acl, setAcl] = useState<{ job: JobItem; initial: JobAcl } | null>(null);
  const [codeTarget, setCodeTarget] = useState<{ id: string; name: string } | null>(null);
  const [membersOpen, setMembersOpen] = useState(false);
  const [bindDagOpen, setBindDagOpen] = useState(false);
  const [releaseDialog, setReleaseDialog] = useState<{ tenantId: string; userAccount: string; job: JobItem | null } | null>(null);
  const releaseOpen = releaseDialog?.tenantId === tenantId && releaseDialog.userAccount === userAccount;
  const releaseTarget = releaseOpen ? releaseDialog.job : null;
  const [referenceUnavailable, setReferenceUnavailable] = useState(false);
  const blockRelease = useCallback(() => setReferenceUnavailable(true), []);
  const [releaseConfig, setReleaseConfig] = useState<EtlRepositories | null>(null);
  const [destination, setDestination] = useState<EtlDestination>({ repositoryId: '', directory: '' });
  const [releaseSpId, setReleaseSpId] = useState('');
  const [releaseReason, setReleaseReason] = useState('');
  const [releaseBusy, setReleaseBusy] = useState(false);
  const request = useRef(0);
  const opening = useRef(0);
  const releaseRequest = useRef(0);

  const [editor, setEditor] = useState<{ job: JobItem | null } | null>(null);

  const loadJobs = useCallback(async () => {
    ++opening.current;
    const ticket = ++request.current;
    setLoading(true);
    try {
      const [list, pipes, af, sp, sps] = await Promise.all([
        engineeringApi.listJobs(),
        engineeringApi.listUnifiedPipelines().catch(() => [] as UnifiedPipelineItem[]),
        engineeringApi.airflowStatus().catch(() => null),
        engineeringApi.sparkStatus().catch(() => null),
        governanceApi.listPrincipals('SERVICE_PRINCIPAL').catch(() => [] as PrincipalItem[]),
      ]);
      if (ticket !== request.current) return;
      setJobs(list);
      setPipelines(pipes);
      setAfStatus(af);
      setSpStatus(sp);
      setServicePrincipals(sps.filter((item) => item.status === 'ACTIVE'));
    } catch (err) {
      if (ticket !== request.current) return;
      setJobs([]);
      setPipelines([]);
      setAfStatus(null);
      setSpStatus(null);
      toast.error('加载作业与流水线失败', safeErrMsg(err));
    } finally {
      if (ticket === request.current) setLoading(false);
    }
  }, []);

  useEffect(() => {
    setJobs([]);
    setPipelines([]);
    setSelectedJob(null);
    setSelectedPipeline(null);
    setReleaseDialog(null);
    setReleaseConfig(null);
    void loadJobs();
    return () => {
      request.current += 1;
      opening.current += 1;
      releaseRequest.current += 1;
    };
  }, [loadJobs, tenantId, userAccount]);

  // Open full-page job detail directly when navigated with ?id=<jobId>
  useEffect(() => {
    if (!navParams.id) return;
    const found = jobs.find((j) => j.id === navParams.id);
    if (found) {
      setSelectedJob(found);
      setSelectedPipeline(null);
      return;
    }
    const foundPipe = pipelines.find((p) => p.id === navParams.id);
    if (foundPipe) {
      setSelectedPipeline(foundPipe);
      setSelectedJob(null);
    }
  }, [navParams.id, jobs, pipelines]);

  const refreshAccess = () => {
    ++releaseRequest.current;
    setMembersOpen(false);
    setAcl(null);
    setReleaseDialog(null);
    setEditor(null);
    setSelectedJob(null);
    setSelectedPipeline(null);
    setJobs([]);
    void loadJobs();
  };

  const reportError = (title: string, err: unknown) => {
    if (jobAccessLost(err)) refreshAccess();
    toast.error(title, safeErrMsg(err));
  };

  const openCreate = useCallback(() => {
    ++opening.current;
    setEditor({ job: null });
  }, []);

  useEffect(() => {
    if (navParams.filter === 'create') {
      openCreate();
      setNavParam('filter', undefined);
    }
  }, [navParams.filter, openCreate, setNavParam]);

  const openJob = async (id: string, mode: 'detail' | 'acl') => {
    const ticket = ++opening.current;
    try {
      const job = await engineeringApi.getJob(id);
      if (ticket !== opening.current) return;
      if (job.id !== id || (mode === 'acl' && !job.canManageAcl)) {
        refreshAccess();
        toast.error('作业权限已变化，已刷新列表');
        return;
      }
      if (mode === 'acl') {
        const initial = await engineeringApi.getJobAcl(id);
        if (ticket !== opening.current) return;
        if (!Array.isArray(initial.entries)) throw new Error('未获取到作业授权列表');
        setAcl({ job, initial });
        return;
      }
      setSelectedJob(job);
      setSelectedPipeline(null);
      setNavParam('id', job.id);
    } catch (err) {
      if (ticket === opening.current) reportError('打开作业失败', err);
    }
  };

  const allTags = useMemo(() => {
    const set = new Set<string>();
    for (const j of jobs) {
      for (const t of j.tags ?? []) set.add(t);
    }
    return [...set].sort();
  }, [jobs]);

  const spMap = useMemo(() => new Map(servicePrincipals.map((sp) => [sp.id, sp.account])), [servicePrincipals]);

  const knownOutputTables = useMemo(() => {
    const tables = new Set<string>();
    for (const j of jobs) {
      for (const out of j.triggerConfig?.assetOutputs ?? []) {
        if (out.trim()) tables.add(out.trim().toLowerCase());
      }
    }
    for (const p of pipelines) {
      if (p.pipelineType === 'INGESTION' && p.targetSummary?.trim()) {
        tables.add(p.targetSummary.trim().toLowerCase());
      }
    }
    return [...tables].sort();
  }, [jobs, pipelines]);

  const filteredJobs = useMemo(() => {
    if (assetKind === 'PIPELINES') return [];
    const q = search.trim().toLowerCase();
    return jobs.filter((j) => {
      if (scopeFilter === 'FAVORITES' && !j.favorite) return false;
      if (scopeFilter === 'OWNED' && j.owner !== userAccount) return false;
      if (onlyEnabled && !j.enabled) return false;
      if (tagFilter && !(j.tags ?? []).includes(tagFilter)) return false;
      if (!q) return true;
      return (
        j.name.toLowerCase().includes(q) ||
        j.id.toLowerCase().includes(q) ||
        j.description.toLowerCase().includes(q) ||
        j.owner.toLowerCase().includes(q)
      );
    });
  }, [jobs, assetKind, search, scopeFilter, userAccount, onlyEnabled, tagFilter]);

  const filteredPipelines = useMemo(() => {
    if (assetKind === 'JOBS') return [];
    const q = search.trim().toLowerCase();
    return pipelines.filter((p) => {
      if (pipelineSubType !== 'ALL' && p.pipelineType !== pipelineSubType) return false;
      if (scopeFilter === 'FAVORITES' && !p.favorite) return false;
      if (scopeFilter === 'OWNED' && p.owner !== userAccount) return false;
      if (tagFilter) return false;
      if (!q) return true;
      return (
        p.name.toLowerCase().includes(q) ||
        p.id.toLowerCase().includes(q) ||
        (p.description ?? '').toLowerCase().includes(q) ||
        p.owner.toLowerCase().includes(q)
      );
    });
  }, [pipelines, assetKind, pipelineSubType, search, scopeFilter, userAccount, tagFilter]);

  const repository = releaseConfig?.repositories.find((repo) => repo.id === destination.repositoryId);
  const releasePayload = referenceUnavailable ? null : etlReleasePayload(releaseTarget, releaseSpId, releaseConfig, destination);
  const directoryValid = validEtlDirectory(destination.directory);

  const openReleaseModal = async (j: JobItem) => {
    if (j.jobSource === 'AIRFLOW_EXTERNAL' || !j.canEdit || !j.canRun || j.tenantId !== tenantId) return;
    ++opening.current;
    const ticket = ++releaseRequest.current;
    setReleaseDialog({ tenantId, userAccount, job: null });
    setReferenceUnavailable(false);
    setReleaseConfig(null);
    setReleaseSpId('');
    setReleaseReason('');
    try {
      const [job, config] = await Promise.all([
        loadReleaseJob(j.id, tenantId),
        governanceApi.listEtlRepositories(j.id, userAccount),
      ]);
      if (ticket !== releaseRequest.current) return;
      setReleaseDialog({ tenantId, userAccount, job });
      const preferred = job.servicePrincipalId || servicePrincipals[0]?.id;
      setReleaseSpId(servicePrincipals.find((sp) => sp.id === preferred)?.id ?? '');
      setDestination(config.selected ?? { repositoryId: '', directory: '' });
      setReleaseConfig(config);
    } catch (err) {
      if (ticket !== releaseRequest.current) return;
      setReleaseDialog(null);
      reportError('读取作业或 ETL 发布配置失败', err);
    }
  };

  const closeReleaseModal = () => {
    if (releaseBusy) return;
    ++releaseRequest.current;
    setReleaseDialog(null);
  };

  const submitReleaseApproval = async () => {
    if (!releaseTarget || !releasePayload || releaseBusy) return;
    const ticket = releaseRequest.current;
    setReleaseBusy(true);
    try {
      const created = await governanceApi.submitApproval({
        kind: 'ETL_RELEASE',
        title: `ETL 生产发布 · ${releaseTarget.name}`,
        reason: releaseReason.trim() || `申请发布生产 ETL 作业 ${releaseTarget.name}`,
        payload: releasePayload,
      });
      if (ticket !== releaseRequest.current) return;
      setReleaseDialog(null);
      if (releaseConfig?.enabled) {
        if (created.result?.phase === 'SUBMIT_FAILED') {
          toast.error('Git 提交失败', `请在申请单 ${created.id} 中重试，无需重新提审`);
        } else if (created.result?.phase === 'REVIEWING') {
          toast.success('已提交 Git 审核', '合并后需等待 Airflow 加载 DAG');
        } else {
          toast.info('已记录 ETL 发布申请', `请在申请单 ${created.id} 中同步进度`);
        }
        navigate('approvals', { tab: 'mine', id: created.id });
      } else {
        toast.success('已提交 ETL 发布审批', `单号 ${created.id}，获批后可在「我的申请」中执行`);
        navigate('approvals', { tab: 'mine' });
      }
    } catch (err) {
      if (ticket === releaseRequest.current) reportError('提交发布审批失败', err);
    } finally {
      setReleaseBusy(false);
    }
  };

  const triggerRun = async (j: JobItem, businessDate?: string, parameters?: Record<string, string>) => {
    if (!j.canRun || runningId !== null || j.tenantId !== tenantId) return;
    const releaseTicket = releaseRequest.current;
    setRunningId(j.id);
    try {
      const run = await engineeringApi.runJob(j.id, 'MANUAL', businessDate, parameters);
      if (run.status === 'SUCCEEDED') {
        toast.success(`作业运行成功：${j.name}`, `共执行 ${run.taskResults.length} 个任务 · 耗时 ${run.durationMs} ms`);
      } else if (run.status === 'RUNNING') {
        toast.success('已提交作业', j.name);
      } else {
        toast.error(`作业运行失败：${j.name}`, '请前往运行记录查看明细');
      }
      await loadJobs();
    } catch (err) {
      if (err instanceof WorkspaceHttpError && err.code === 'ETL_APPROVAL_REQUIRED') {
        if (releaseTicket !== releaseRequest.current) return;
        if (j.canEdit && j.canRun) {
          toast.warning('生产 ETL 作业需先完成发布审批', '请绑定服务主体并提交发布审批');
          void openReleaseModal(j);
        } else {
          toast.warning('生产 ETL 作业需先完成发布审批', '请联系同时拥有作业编辑和运行权限的人员提审');
        }
      } else {
        reportError('触发作业失败', err);
      }
    } finally {
      setRunningId(null);
    }
  };

  // Render full-page Job Detail Workbench when a job is selected
  if (selectedJob) {
    return (
      <>
        <JobDetailView
          job={selectedJob}
          servicePrincipals={servicePrincipals}
          knownOutputTables={knownOutputTables}
          running={runningId === selectedJob.id}
          onBack={() => {
            setSelectedJob(null);
            setNavParam('id', undefined);
          }}
          onUpdated={(next) => {
            setSelectedJob(next);
            void loadJobs();
          }}
          onRun={(j, date, params) => void triggerRun(j, date, params)}
          onOpenAcl={(j) => void openJob(j.id, 'acl')}
          onOpenRelease={(j) => void openReleaseModal(j)}
          onCloned={(cloned) => {
            setSelectedJob(cloned);
            setNavParam('id', cloned.id);
            void loadJobs();
          }}
          onDeleted={() => {
            setSelectedJob(null);
            setNavParam('id', undefined);
            void loadJobs();
          }}
          onAccessLost={refreshAccess}
        />
        {acl && <JobAclModal {...acl} onClose={() => setAcl(null)} onRefresh={refreshAccess} />}
      </>
    );
  }

  // Render full-page Pipeline Detail Monitor when a pipeline is selected
  if (selectedPipeline) {
    return (
      <PipelineDetailView
        pipeline={selectedPipeline}
        onBack={() => {
          setSelectedPipeline(null);
          setNavParam('id', undefined);
        }}
        onRefresh={() => void loadJobs()}
      />
    );
  }

  const totalVisible = filteredJobs.length + filteredPipelines.length;

  return (
    <div className="db-page">
      <header className="db-page__header" style={{ flexWrap: 'wrap' }}>
        <div className="db-page__title-group">
          <h1 className="db-page__title">作业与流水线</h1>
          <p className="db-page__subtitle">
            统一编排多任务 DAG 作业、可视化 ETL 流水线与数据入湖管道；已发布作业按租户服务主体在 Airflow 周期执行。
          </p>
        </div>
        <div className="db-page__actions" style={{ flexWrap: 'wrap' }}>
          {canManageProjects && afStatus?.enabled ? (
            <Button icon="link" onClick={() => setBindDagOpen(true)}>
              纳管 Airflow DAG
            </Button>
          ) : null}
          {canManageProjects && (
            <Button
              icon="users"
              onClick={() => {
                ++opening.current;
                setMembersOpen(true);
              }}
            >
              项目成员
            </Button>
          )}
          {afStatus?.publicUrl ? (
            <Button
              icon="arrow-up-right"
              onClick={() => window.open(afStatus.publicUrl, '_blank', 'noopener,noreferrer')}
            >
              Airflow 控制台
            </Button>
          ) : null}
          <Button icon="refresh" onClick={() => void loadJobs()}>
            刷新
          </Button>
          <Dropdown
            align="end"
            trigger={(props) => (
              <Button {...props} variant="primary" icon="plus" iconRight="chevron-down">
                创建
              </Button>
            )}
          >
            <Menu>
              <MenuItem icon="workflow" label="多任务编排作业 (Job)" description="编排 Trino SQL、Spark ETL、查询与数据流 DAG" onSelect={openCreate} />
              {canManageProjects && afStatus?.enabled ? (
                <MenuItem icon="link" label="纳管既有 Airflow 3 DAG" description="发现并绑定自建 Airflow 3 中的存量 Python/Spark/dbt DAG" onSelect={() => setBindDagOpen(true)} />
              ) : null}
              <MenuItem icon="sparkles" label="ETL 流水线 (数据准备)" description="可视化清洗转换、质量校验与表产出" onSelect={() => navigate('visual-data-prep')} />
              <MenuItem icon="data-ingestion" label="数据入湖管道 (Ingestion)" description="从关系库、对象存储或文件接入湖仓表" onSelect={() => navigate('data-ingestion')} />
            </Menu>
          </Dropdown>
        </div>
      </header>

      <div style={{ padding: '0 20px', borderBottom: '1px solid var(--db-border-base)' }}>
        <Tabs
          tabs={[
            { id: 'list', label: '作业与流水线', badge: jobs.length + pipelines.length },
            { id: 'lego', label: '积木拓扑图 (Airflow 3 Assets)' },
            { id: 'runs', label: '运行监控 (Runs)' },
          ]}
          value={topTab}
          onChange={(v) => {
            const next = v as 'list' | 'lego' | 'runs';
            setTopTab(next);
            setNavParam('tab', next === 'list' ? undefined : next);
          }}
          ariaLabel="作业与流水线视图切换"
        />
      </div>

      {topTab === 'runs' ? (
        <RunsPage />
      ) : topTab === 'lego' ? (
        <div className="db-page__body">
          <AssetLegoCanvas
            jobs={jobs}
            pipelines={pipelines}
            onOpenJob={(id) => void openJob(id, 'detail')}
            onOpenPipeline={(p) => {
              setSelectedPipeline(p);
              setSelectedJob(null);
              setNavParam('id', p.id);
            }}
            onOpenCatalogTable={(fqn) => navigate('catalog', { table: fqn })}
            onCreateJob={openCreate}
          />
        </div>
      ) : (
        <div className="db-page__body">
          <KpiStrip
            items={[
              {
                label: '作业 / 流水线总数',
                value: `${jobs.length} 作业 · ${pipelines.length} 流水线`,
                sub: `已启用计划 ${jobs.filter((j) => j.enabled).length} 个`,
              },
              {
                label: 'Apache Airflow 调度器',
                value: afStatus?.healthy ? '健康运行中' : afStatus?.enabled ? '状态异常' : '本地直跑',
                sub: afStatus?.enabled ? `DAG 模板 ${afStatus.dagCount ?? 0} 个` : '未配置外部 Airflow',
              },
              {
                label: 'Spark Connect ETL 通道',
                value: spStatus?.healthy ? '已就绪' : '未启用',
                sub: spStatus
                  ? `租户配额 ${spStatus.tenantSparkQuota} · 当前占位 ${spStatus.activeSlots ?? 0}/${spStatus.maxPoolConcurrency ?? 4}`
                  : '暂无通道状态',
              },
              {
                label: '最近运行健康度',
                value: `${jobs.filter((j) => j.lastRunStatus === 'SUCCEEDED').length} 成功 / ${jobs.filter((j) => j.lastRunStatus === 'FAILED').length} 失败`,
                sub: '点击任意作业进入全页 DAG 详情与运行矩阵',
              },
            ]}
          />

          {/* Collapsible Quick Create Strip (Databricks Create new cards) */}
          <div className="lh-card" style={{ padding: '10px 14px' }}>
            <div className="row" style={{ justifyContent: 'space-between', marginBottom: showCreateBanner ? 10 : 0 }}>
              <strong style={{ fontSize: 12.5 }}>快速新建数据工程资产</strong>
              <Button size="small" variant="ghost" onClick={() => setShowCreateBanner((v) => !v)}>
                {showCreateBanner ? '收起' : '展开'}
              </Button>
            </div>
            {showCreateBanner ? (
              <div className="db-cat-insights-grid">
                <button type="button" className="db-explorer-card" style={{ textAlign: 'left' }} onClick={openCreate}>
                  <span className="db-explorer-card__title"><Icon name="workflow" />多任务编排作业 (Job)</span>
                  <span className="db-explorer-card__meta">可视化 DAG 编排 Trino SQL、Spark ETL、笔记本与子流程</span>
                </button>
                <button type="button" className="db-explorer-card" style={{ textAlign: 'left' }} onClick={() => navigate('visual-data-prep')}>
                  <span className="db-explorer-card__title"><Icon name="sparkles" />ETL 流水线 (数据准备)</span>
                  <span className="db-explorer-card__meta">构建声明式数据清洗转换与质量校验规则，一键生成作业</span>
                </button>
                <button type="button" className="db-explorer-card" style={{ textAlign: 'left' }} onClick={() => navigate('data-ingestion')}>
                  <span className="db-explorer-card__title"><Icon name="data-ingestion" />数据入湖管道 (Ingestion)</span>
                  <span className="db-explorer-card__meta">连接关系库、对象存储与文件数据并纳入生产审批入湖</span>
                </button>
              </div>
            ) : null}
          </div>

          {/* Databricks-style Unified Filter Bar */}
          <div className="lh-filterbar" style={{ justifyContent: 'space-between', flexWrap: 'wrap' }}>
            <div className="row gap-2" style={{ flexWrap: 'wrap', alignItems: 'center' }}>
              <div style={{ width: 240 }}>
                <SearchInput value={search} placeholder="按名称、ID、说明或负责人筛选…" onChange={setSearch} />
              </div>
              <FilterChip active={assetKind === 'ALL'} onClick={() => setAssetKind('ALL')}>全部</FilterChip>
              <FilterChip active={assetKind === 'JOBS'} onClick={() => setAssetKind('JOBS')}>作业（{jobs.length}）</FilterChip>
              <FilterChip active={assetKind === 'PIPELINES'} onClick={() => setAssetKind('PIPELINES')}>流水线（{pipelines.length}）</FilterChip>
              {assetKind === 'PIPELINES' ? (
                <div style={{ width: 140 }}>
                  <Select
                    aria-label="流水线子类型"
                    value={pipelineSubType}
                    options={[
                      { value: 'ALL', label: '全部流水线' },
                      { value: 'ETL', label: 'ETL 数据准备' },
                      { value: 'INGESTION', label: '数据入湖管道' },
                    ]}
                    onChange={(v) => setPipelineSubType(v as 'ALL' | 'ETL' | 'INGESTION')}
                  />
                </div>
              ) : null}
              <FilterChip active={scopeFilter === 'ACCESSIBLE'} onClick={() => setScopeFilter('ACCESSIBLE')}>我有权的</FilterChip>
              <FilterChip active={scopeFilter === 'OWNED'} onClick={() => setScopeFilter('OWNED')}>我负责的</FilterChip>
              <FilterChip active={scopeFilter === 'FAVORITES'} onClick={() => setScopeFilter('FAVORITES')}>收藏</FilterChip>
              <FilterChip active={onlyEnabled} onClick={() => setOnlyEnabled((v) => !v)}>仅已启用</FilterChip>
              {allTags.length > 0 ? (
                <div style={{ width: 140 }}>
                  <Select
                    aria-label="按标签筛选"
                    value={tagFilter}
                    options={[{ value: '', label: '全部标签' }, ...allTags.map((t) => ({ value: t, label: t }))]}
                    onChange={setTagFilter}
                  />
                </div>
              ) : null}
            </div>

            <Dropdown
              align="end"
              trigger={(props) => <Button {...props} size="small" icon="columns">自定义列</Button>}
            >
              <Menu>
                <MenuItem checkable checked={cols.id} closeOnSelect={false} label="资产 ID" onSelect={() => setCols((c) => ({ ...c, id: !c.id }))} />
                <MenuItem checkable checked={cols.tasks} closeOnSelect={false} label="任务 / 步骤数" onSelect={() => setCols((c) => ({ ...c, tasks: !c.tasks }))} />
                <MenuItem checkable checked={cols.trigger} closeOnSelect={false} label="触发计划" onSelect={() => setCols((c) => ({ ...c, trigger: !c.trigger }))} />
                <MenuItem checkable checked={cols.runAs} closeOnSelect={false} label="运行身份 (Run as)" onSelect={() => setCols((c) => ({ ...c, runAs: !c.runAs }))} />
                <MenuItem checkable checked={cols.tags} closeOnSelect={false} label="标签" onSelect={() => setCols((c) => ({ ...c, tags: !c.tags }))} />
                <MenuItem checkable checked={cols.recentRuns} closeOnSelect={false} label="近期运行条" onSelect={() => setCols((c) => ({ ...c, recentRuns: !c.recentRuns }))} />
              </Menu>
            </Dropdown>
          </div>

          {loading ? (
            <div style={{ padding: 48, textAlign: 'center' }}>
              <Spinner size={24} label="正在加载作业与流水线…" />
            </div>
          ) : totalVisible === 0 ? (
            <EmptyState
              icon="nav-jobs"
              title="暂无匹配的作业或流水线"
              description="点击「创建」新建多任务 DAG 作业、可视化 ETL 流水线或数据入湖管道。"
              actions={
                <Button variant="primary" icon="plus" onClick={openCreate}>
                  新建第一个作业
                </Button>
              }
            />
          ) : (
            <div className="db-table-scroll">
              <table className="db-table">
                <thead>
                  <tr>
                    <th>名称</th>
                    <th>类型</th>
                    {cols.id ? <th>ID</th> : null}
                    {cols.tasks ? <th>任务 / 步骤</th> : null}
                    {cols.trigger ? <th>触发计划</th> : null}
                    {cols.runAs ? <th>运行身份 / 发布状态</th> : null}
                    {cols.tags ? <th>标签</th> : null}
                    {cols.recentRuns ? <th>近期运行（近 5 次）</th> : null}
                    <th>最近状态</th>
                    <th>负责人</th>
                    <th style={{ textAlign: 'right' }}>操作</th>
                  </tr>
                </thead>
                <tbody>
                  {filteredJobs.map((j) => (
                    <tr key={`job-${j.id}`}>
                      <td>
                        <div className="db-namecell">
                          {j.canEdit ? (
                            <FavoriteStarButton
                              active={j.favorite}
                              onClick={async () => {
                                try {
                                  await engineeringApi.updateJob(j.id, { favorite: !j.favorite });
                                  await loadJobs();
                                } catch (err) {
                                  reportError('更新收藏失败', err);
                                }
                              }}
                            />
                          ) : null}
                          <div className="db-namecell__text">
                            <button type="button" className="db-namecell__link" onClick={() => void openJob(j.id, 'detail')}>
                              {j.name}
                            </button>
                            {j.projectId ? <span className="db-muted">项目 {j.projectId}</span> : null}
                            {j.description ? <span className="db-muted" style={{ fontSize: 12 }}>{j.description}</span> : null}
                          </div>
                        </div>
                      </td>
                      <td className="db-nowrap">
                        {j.jobSource === 'AIRFLOW_EXTERNAL' ? (
                          <Tag tone="warning">Airflow 外部 DAG</Tag>
                        ) : (
                          <Tag tone="accent">编排作业</Tag>
                        )}
                      </td>
                      {cols.id ? <td className="db-nowrap"><code>{j.externalDagId || j.id}</code></td> : null}
                      {cols.tasks ? (
                        <td className="db-nowrap">
                          {j.jobSource === 'AIRFLOW_EXTERNAL'
                            ? `${j.externalDagMeta?.tasks?.length ?? 0} 个节点`
                            : j.canEdit ? `${j.tasks.length} 个任务` : '—'}
                        </td>
                      ) : null}
                      {cols.trigger ? (
                        <td className="db-nowrap">
                          {j.triggerConfig?.assetInputs && j.triggerConfig.assetInputs.length > 0 ? (
                            <div className="row gap-1" style={{ alignItems: 'center', flexWrap: 'wrap' }}>
                              <Tag tone="warning">
                                {j.scheduleCron?.trim() ? '表+定时' : '表更新'} · {j.triggerConfig.assetLogic === 'ANY' ? 'OR' : 'AND'} ({j.triggerConfig.assetInputs.length})
                              </Tag>
                              {j.scheduleCron?.trim() ? <code>{j.scheduleCron}</code> : null}
                              <Tag tone={j.enabled ? 'success' : 'neutral'}>{j.enabled ? '启用' : '暂停'}</Tag>
                            </div>
                          ) : (
                            <>
                              {j.scheduleCron?.trim() ? <code>{j.scheduleCron}</code> : <span className="muted">手动触发</span>}{' '}
                              <Tag tone={j.enabled ? 'success' : 'neutral'}>{j.enabled ? '启用' : '暂停'}</Tag>
                            </>
                          )}
                          {j.triggerConfig?.assetOutputs && j.triggerConfig.assetOutputs.length > 0 ? (
                            <div className="db-muted" style={{ fontSize: 11, marginTop: 2 }}>
                              产出 Asset：{j.triggerConfig.assetOutputs.length} 张表
                            </div>
                          ) : null}
                        </td>
                      ) : null}
                      {cols.runAs ? (
                        <td className="db-nowrap">
                          {j.approvedApprovalId ? (
                            <Tag tone="success">{j.servicePrincipalId ? spMap.get(j.servicePrincipalId) ?? '已绑服务主体' : '已获批'}</Tag>
                          ) : (
                            <Tag tone="neutral">草稿 / 未发布</Tag>
                          )}
                        </td>
                      ) : null}
                      {cols.tags ? (
                        <td>
                          <div className="db-tags">
                            {(j.tags ?? []).map((t) => <Tag key={t}>{t}</Tag>)}
                          </div>
                        </td>
                      ) : null}
                      {cols.recentRuns ? (
                        <td className="db-nowrap">
                          <MiniRunsBar runs={j.recentRuns} onOpenRuns={() => navigate('runs', { id: j.id })} />
                        </td>
                      ) : null}
                      <td className="db-nowrap">
                        {j.lastRunStatus ? <RunStatusTag status={j.lastRunStatus} /> : <span className="muted">未运行</span>}
                        {j.lastRunAt ? <div className="db-muted" style={{ fontSize: 11 }}>{formatDateTime(j.lastRunAt)}</div> : null}
                      </td>
                      <td>{j.owner}</td>
                      <td style={{ textAlign: 'right' }} className="db-nowrap">
                        <ManualJobRun
                          job={j}
                          variant="primary"
                          loading={runningId === j.id}
                          disabled={runningId !== null}
                          onRun={(date, params) => void triggerRun(j, date, params)}
                        />
                        {j.tenantId === tenantId ? (
                          <>
                            <BackfillJob
                              key={JSON.stringify([userAccount, tenantId, j.id, j.approvedApprovalId, j.approvedPayloadSha256, j.canRun])}
                              job={j}
                              onDenied={() => {
                                toast.error('补数权限已变化，已刷新作业列表');
                                refreshAccess();
                              }}
                            />
                            {afStatus?.enabled && (j.jobSource === 'AIRFLOW_EXTERNAL' || (Boolean(j.approvedApprovalId) && j.runBusinessDateOffsetDays === undefined)) ? (
                              <NativeBackfillButton job={j} onChanged={() => void loadJobs()} />
                            ) : null}
                          </>
                        ) : null}
                        <Dropdown
                          align="end"
                          trigger={(props) => <Button {...props} size="small" variant="ghost" icon="more-horizontal" aria-label={`更多操作 ${j.name}`} />}
                        >
                          <Menu>
                            <MenuItem icon="workflow" label="打开全页 DAG 编排详情" onSelect={() => void openJob(j.id, 'detail')} />
                            <MenuItem icon="nav-runs" label="查看运行记录与日志" onSelect={() => navigate('runs', { id: j.id })} />
                            {j.jobSource === 'AIRFLOW_EXTERNAL' ? (
                              <MenuItem
                                icon="refresh"
                                label="同步外部 Airflow DAG"
                                onSelect={async () => {
                                  try {
                                    const synced = await engineeringApi.syncExternalAirflowDag(j.id);
                                    toast.success('已同步外部 Airflow DAG', `同步 ${synced.syncedRuns ?? 0} 条运行记录`);
                                    await loadJobs();
                                  } catch (err) {
                                    reportError('同步外部 DAG 失败', err);
                                  }
                                }}
                              />
                            ) : null}
                            {j.canEdit && j.jobSource !== 'AIRFLOW_EXTERNAL' ? <MenuItem icon="code" label="查看 / 导出代码 (YAML/JSON/Airflow)" onSelect={() => setCodeTarget({ id: j.id, name: j.name })} /> : null}
                            {j.canEdit && j.jobSource !== 'AIRFLOW_EXTERNAL' ? (
                              <MenuItem
                                icon="copy"
                                label="克隆作业"
                                onSelect={async () => {
                                  try {
                                    const cloned = await engineeringApi.cloneJob(j.id);
                                    toast.success('已克隆作业', cloned.name);
                                    await loadJobs();
                                  } catch (err) {
                                    reportError('克隆作业失败', err);
                                  }
                                }}
                              />
                            ) : null}
                            {j.canEdit && j.canRun && j.jobSource !== 'AIRFLOW_EXTERNAL' ? <MenuItem icon="shield" label="提交生产发布审批" onSelect={() => void openReleaseModal(j)} /> : null}
                            {j.canManageAcl ? <MenuItem icon="users" label="权限管理 (ACL)" onSelect={() => void openJob(j.id, 'acl')} /> : null}
                            {j.canDelete ? (
                              <>
                                <MenuSeparator />
                                <MenuItem
                                  icon="trash"
                                  danger
                                  label="删除作业"
                                  onSelect={async () => {
                                    try {
                                      await engineeringApi.deleteJob(j.id);
                                      toast.success('已删除作业', j.name);
                                      await loadJobs();
                                    } catch (err) {
                                      reportError('删除作业失败', err);
                                    }
                                  }}
                                />
                              </>
                            ) : null}
                          </Menu>
                        </Dropdown>
                      </td>
                    </tr>
                  ))}

                  {filteredPipelines.map((p) => (
                    <tr key={`pipe-${p.pipelineType}-${p.id}`}>
                      <td>
                        <div className="db-namecell">
                          <div className="db-namecell__text">
                            <button
                              type="button"
                              className="db-namecell__link"
                              onClick={() => {
                                setSelectedPipeline(p);
                                setNavParam('id', p.id);
                              }}
                            >
                              {p.name}
                            </button>
                            <span className="db-muted" style={{ fontSize: 12 }}>
                              {p.sourceSummary}{p.targetSummary ? ` → ${p.targetSummary}` : ''}
                            </span>
                          </div>
                        </div>
                      </td>
                      <td className="db-nowrap">
                        <Tag tone={p.pipelineType === 'ETL' ? 'purple' : 'teal'}>
                          {p.pipelineType === 'ETL' ? 'ETL 流水线' : '入湖管道'}
                        </Tag>
                      </td>
                      {cols.id ? <td className="db-nowrap"><code>{p.id}</code></td> : null}
                      {cols.tasks ? (
                        <td className="db-nowrap">
                          {p.pipelineType === 'ETL' ? `${p.stepCount ?? 0} 个转换步` : p.connectorType || '连接器'}
                        </td>
                      ) : null}
                      {cols.trigger ? (
                        <td className="db-nowrap">
                          {p.scheduleCron ? <code>{p.scheduleCron}</code> : <span className="muted">手动 / 作业联动</span>}
                        </td>
                      ) : null}
                      {cols.runAs ? (
                        <td className="db-nowrap">
                          {p.approvedApprovalId ? <Tag tone="success">已审批</Tag> : <Tag tone="neutral">{p.status}</Tag>}
                        </td>
                      ) : null}
                      {cols.tags ? <td><span className="muted">—</span></td> : null}
                      {cols.recentRuns ? <td><span className="muted">—</span></td> : null}
                      <td className="db-nowrap">
                        <Tag tone="teal">{p.status}</Tag>
                        {p.lastRunAt ? <div className="db-muted" style={{ fontSize: 11 }}>{formatDateTime(p.lastRunAt)}</div> : null}
                      </td>
                      <td>{p.owner}</td>
                      <td style={{ textAlign: 'right' }} className="db-nowrap">
                        <Button
                          size="small"
                          variant="ghost"
                          onClick={() => {
                            setSelectedPipeline(p);
                            setNavParam('id', p.id);
                          }}
                        >
                          流水线详情
                        </Button>
                        <Button
                          size="small"
                          variant="ghost"
                          onClick={() => navigate(p.pipelineType === 'ETL' ? 'visual-data-prep' : 'data-ingestion', { id: p.id })}
                        >
                          编辑
                        </Button>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </div>
      )}

      {acl && <JobAclModal {...acl} onClose={() => setAcl(null)} onRefresh={refreshAccess} />}
      {codeTarget && <JobCodeModal jobId={codeTarget.id} jobName={codeTarget.name} onClose={() => setCodeTarget(null)} />}
      {canManageProjects && membersOpen && (
        <JobProjectMembersModal
          key={tenantId}
          tenantId={tenantId}
          onClose={() => setMembersOpen(false)}
          onRefresh={refreshAccess}
        />
      )}

      {editor && (
        <JobEditorModal
          key={editor.job?.id ?? 'create'}
          job={editor.job}
          onClose={() => setEditor(null)}
          onSaved={() => {
            setEditor((current) => (current === editor ? null : current));
            void loadJobs();
          }}
          onError={(err) => reportError('保存作业失败', err)}
        />
      )}

      <Modal
        open={releaseOpen}
        onClose={closeReleaseModal}
        hideClose={releaseBusy}
        width={760}
        title={releaseTarget ? `ETL 生产发布审批 · ${releaseTarget.name}` : 'ETL 生产发布审批'}
        footer={
          <>
            <Button disabled={releaseBusy} onClick={closeReleaseModal}>取消</Button>
            <Button
              variant="primary"
              loading={releaseBusy}
              disabled={!releasePayload}
              onClick={() => void submitReleaseApproval()}
            >
              {releaseConfig?.enabled ? '提交 Git 审核' : '提交发布审批'}
            </Button>
          </>
        }
      >
        <div className="db-form-stack">
          {releaseTarget && <ReleaseJobSummary job={releaseTarget} onUnavailable={blockRelease} />}
          {referenceUnavailable && <div role="alert">无法核对引用查询，已暂停提交。请关闭窗口并重新打开后再核对。</div>}
          {!releaseConfig ? (
            <Spinner label="正在读取最新作业定义和发布配置…" />
          ) : releaseConfig.enabled ? (
            <>
              {releaseTarget?.scheduleCron?.trim() && !releaseTarget.enabled && (
                <div role="alert">该定时作业已暂停，请先在作业编辑器中启用计划并保存，再提交 Git 审核。</div>
              )}
              {releaseConfig.connected === false ? (
                <div role="alert">企业 Git 审核尚未接入，请联系管理员完成配置后再提交。</div>
              ) : (
                <div className="muted" style={{ fontSize: 12 }}>
                  系统先将 DAG 提交到 Git 审核分支，再通知仓库审核人。审核合并后，需确认 Airflow 已加载该版本才算发布完成。
                </div>
              )}
              <Field
                label="Git 仓库"
                required
                error={
                  !releaseConfig.repositories.length
                    ? '当前租户未配置可用仓库，请联系管理员。'
                    : releaseConfig.selected && !repository
                      ? '作业原先绑定的仓库已不可用，请联系管理员。'
                      : undefined
                }
                hint={releaseConfig.selected ? '为避免重复调度，后续发布沿用首次提交的仓库和目录。' : undefined}
              >
                <Select
                  aria-label="Git 仓库"
                  placeholder="请选择当前租户的仓库"
                  value={destination.repositoryId}
                  disabled={releaseBusy || !!releaseConfig.selected || !releaseConfig.repositories.length}
                  options={releaseConfig.repositories.map((repo) => ({
                    value: repo.id,
                    label: `${repo.label} · ${repo.project}`,
                  }))}
                  onChange={(repositoryId) => setDestination({ repositoryId, directory: '' })}
                />
              </Field>
              {repository ? (
                <>
                  <div className="db-form-grid" style={{ overflowWrap: 'anywhere' }}>
                    <Field label="目录前缀"><code>{repository.root || '仓库根目录'}</code></Field>
                    <Field label="目标分支"><code>{repository.branch}</code></Field>
                    <Field label="Airflow DAG Bundle"><code>{repository.bundle}</code></Field>
                    <Field label="Git 审核人" error={!repository.reviewers.length && '缺少独立于申请人的审核人，请联系管理员。'}>
                      {repository.reviewers.join('、')}
                    </Field>
                  </div>
                  <Field
                    label="相对目录（留空使用目录前缀）"
                    error={!directoryValid && '请用 / 分隔目录，每段以字母、数字或下划线开头，可含短横线和单个非末尾的点。每段最多 63 个字符，总长不超过 240。'}
                    hint={<span style={{ overflowWrap: 'anywhere' }}>目标目录 <code>{[repository.root, destination.directory].filter(Boolean).join('/') || '仓库根目录'}</code></span>}
                  >
                    <Input
                      aria-label="相对目录"
                      value={destination.directory}
                      disabled={releaseBusy || !!releaseConfig.selected}
                      invalid={!directoryValid}
                      aria-invalid={!directoryValid}
                      placeholder="quality/daily"
                      onChange={(e) => setDestination({ ...destination, directory: e.target.value })}
                    />
                  </Field>
                </>
              ) : null}
            </>
          ) : (
            <div className="muted" style={{ fontSize: 12 }}>
              当前使用工作区审批。获批后请在「我的申请」中执行，周期调度需另行确认。
            </div>
          )}
          <Field label="绑定 OAuth2.0 服务主体" required>
            {servicePrincipals.length === 0 ? (
              <div className="muted" style={{ fontSize: 12 }}>
                当前租户暂无可用服务主体，请先前往「审批与主体 → OAuth2 账号主体」同步或登记服务主体。
              </div>
            ) : (
              <Select
                aria-label="绑定服务主体"
                placeholder="请选择可用的服务主体"
                value={releaseSpId}
                disabled={releaseBusy || !releaseTarget}
                options={servicePrincipals.map((sp) => ({
                  value: sp.id,
                  label: `${sp.account} (${sp.oauthClientId || sp.oauthSub})`,
                }))}
                onChange={setReleaseSpId}
              />
            )}
          </Field>
          <Field label="发布说明与变更影响" required>
            <Textarea
              value={releaseReason}
              disabled={releaseBusy || !releaseTarget}
              placeholder="请说明改动的任务、涉及的湖仓表及下游影响"
              onChange={(e) => setReleaseReason(e.target.value)}
            />
          </Field>
        </div>
      </Modal>

      <BindAirflowDagModal
        open={bindDagOpen}
        onClose={() => setBindDagOpen(false)}
        onBound={(boundJob) => {
          void loadJobs();
          setSelectedJob(boundJob);
          setNavParam('id', boundJob.id);
        }}
      />
    </div>
  );
};
