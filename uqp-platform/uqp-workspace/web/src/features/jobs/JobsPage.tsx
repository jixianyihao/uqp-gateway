import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { engineeringApi, type AirflowStatus, type JobAcl, type JobItem, type SparkStatus } from '../../api/lakehouse/engineering';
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
  EmptyState,
  Field,
  Input,
  Modal,
  SearchInput,
  Select,
  Spinner,
  Tag,
  Textarea,
  toast,
} from '../../components';
import { formatDateTime } from '../../lib/format';
import { useAppStore } from '../../store/appStore';
import { isCurrentTenantAdmin } from '../access/tenantAccess';
import { JobAclModal } from './JobAclModal';
import { JobEditorModal } from './JobEditorModal';
import { JobProjectMembersModal } from './JobProjectMembersModal';
import { ManualJobRun } from './ManualJobRun';
import { BackfillJob } from './BackfillJob';
import { loadReleaseJob, ReleaseJobSummary } from './ReleaseJobSummary';
import { jobAccessLost } from './jobAccess';
import {
  FavoriteStarButton,
  FilterChip,
  KpiStrip,
  RunStatusTag,
  safeErrMsg,
} from '../../pages/lakehouse/shared';

export const JobsPage: React.FC = () => {
  const navParams = useAppStore((s) => s.navParams);
  const setNavParam = useAppStore((s) => s.setNavParam);
  const navigate = useAppStore((s) => s.navigate);
  const tenantId = useAppStore((s) => s.tenantId);
  const userAccount = useAppStore((s) => s.userAccount);
  const canManageProjects = useAppStore(isCurrentTenantAdmin);

  const [jobs, setJobs] = useState<JobItem[]>([]);
  const [servicePrincipals, setServicePrincipals] = useState<PrincipalItem[]>([]);
  const [afStatus, setAfStatus] = useState<AirflowStatus | null>(null);
  const [spStatus, setSpStatus] = useState<SparkStatus | null>(null);
  const [loading, setLoading] = useState(true);
  const [search, setSearch] = useState('');
  const [onlyFavorite, setOnlyFavorite] = useState(false);
  const [onlyEnabled, setOnlyEnabled] = useState(false);
  const [runningId, setRunningId] = useState<string | null>(null);
  const [acl, setAcl] = useState<{ job: JobItem; initial: JobAcl } | null>(null);
  const [membersOpen, setMembersOpen] = useState(false);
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
      const [list, af, sp, sps] = await Promise.all([
        engineeringApi.listJobs(),
        engineeringApi.airflowStatus().catch(() => null),
        engineeringApi.sparkStatus().catch(() => null),
        governanceApi.listPrincipals('SERVICE_PRINCIPAL').catch(() => [] as PrincipalItem[]),
      ]);
      if (ticket !== request.current) return;
      setJobs(list);
      setAfStatus(af);
      setSpStatus(sp);
      setServicePrincipals(sps.filter((item) => item.status === 'ACTIVE'));
    } catch (err) {
      if (ticket !== request.current) return;
      setJobs([]);
      setAfStatus(null);
      setSpStatus(null);
      toast.error('加载作业列表失败', safeErrMsg(err));
    } finally {
      if (ticket === request.current) setLoading(false);
    }
  }, []);

  useEffect(() => {
    setJobs([]);
    setReleaseDialog(null);
    setReleaseConfig(null);
    void loadJobs();
    return () => {
      request.current += 1;
      opening.current += 1;
      releaseRequest.current += 1;
    };
  }, [loadJobs, tenantId, userAccount]);

  const refreshAccess = () => {
    ++releaseRequest.current;
    setMembersOpen(false);
    setAcl(null);
    setReleaseDialog(null);
    setEditor(null);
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

  const openJob = async (id: string, mode: 'edit' | 'acl') => {
    const ticket = ++opening.current;
    try {
      const job = await engineeringApi.getJob(id);
      if (ticket !== opening.current) return;
      if (job.id !== id || !(mode === 'edit' ? job.canEdit : job.canManageAcl)) {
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
      setEditor({ job });
    } catch (err) {
      if (ticket === opening.current) reportError('打开作业失败', err);
    }
  };

  const filtered = useMemo(() => {
    const q = search.trim().toLowerCase();
    return jobs.filter((j) => {
      if (onlyFavorite && !j.favorite) return false;
      if (onlyEnabled && !j.enabled) return false;
      if (!q) return true;
      return j.name.toLowerCase().includes(q) || j.description.toLowerCase().includes(q) || j.owner.toLowerCase().includes(q);
    });
  }, [jobs, search, onlyFavorite, onlyEnabled]);

  const repository = releaseConfig?.repositories.find((repo) => repo.id === destination.repositoryId);
  const releasePayload = referenceUnavailable ? null : etlReleasePayload(releaseTarget, releaseSpId, releaseConfig, destination);
  const directoryValid = validEtlDirectory(destination.directory);

  const openReleaseModal = async (j: JobItem) => {
    if (!j.canEdit || !j.canRun || j.tenantId !== tenantId) return;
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

  const triggerRun = async (j: JobItem, businessDate?: string) => {
    if (!j.canRun || runningId !== null || j.tenantId !== tenantId) return;
    const releaseTicket = releaseRequest.current;
    setRunningId(j.id);
    try {
      const run = await engineeringApi.runJob(j.id, 'MANUAL', businessDate);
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
        // Do not replace a newer release form or reopen one after switching tenants.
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

  return (
    <div className="db-page">
      <header className="db-page__header" style={{ flexWrap: 'wrap' }}>
        <div className="db-page__title-group">
          <h1 className="db-page__title">作业调度</h1>
          <p className="db-page__subtitle">
            开发运行和送审时检查表权限。已发布作业按租户服务主体执行，定时计划在 Airflow 加载后生效。
          </p>
        </div>
        <div className="db-page__actions" style={{ flexWrap: 'wrap' }}>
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
              打开 Airflow 控制台
            </Button>
          ) : null}
          <Button icon="nav-runs" onClick={() => navigate('runs')}>
            查看全部运行记录
          </Button>
          <Button icon="refresh" onClick={() => void loadJobs()}>
            刷新
          </Button>
          <Button variant="primary" icon="plus" onClick={openCreate}>
            新建作业
          </Button>
        </div>
      </header>

      <div className="db-page__body">
        <KpiStrip
          items={[
            { label: '作业总数', value: jobs.length, sub: `已启用 ${jobs.filter((j) => j.enabled).length} 个` },
            {
              label: 'Apache Airflow 调度器',
              value: afStatus?.healthy ? '健康运行中' : afStatus?.enabled ? '状态异常' : '本地直跑',
              sub: afStatus?.enabled
                ? `DAG 模板 ${afStatus.dagCount ?? 0} 个`
                : '未配置 Airflow',
            },
            {
              label: 'Spark Connect ETL 通道',
              value: spStatus?.healthy ? '已就绪' : '未启用',
              sub: spStatus
                ? `租户配额 ${spStatus.tenantSparkQuota} · 当前占位 ${spStatus.activeSlots ?? 0}/${spStatus.maxPoolConcurrency ?? 4}`
                : '暂无通道状态',
            },
            {
              label: '最近运行结果',
              value: `${jobs.filter((j) => j.lastRunStatus === 'SUCCEEDED').length} 成功 / ${jobs.filter((j) => j.lastRunStatus === 'FAILED').length} 失败`,
              sub: '获授权后可在运行记录中查看脱敏日志',
            },
          ]}
        />

        <div className="lh-filterbar">
          <div style={{ width: 280 }}>
            <SearchInput value={search} placeholder="搜索作业名称、说明或负责人…" onChange={setSearch} />
          </div>
          <FilterChip active={onlyEnabled} onClick={() => setOnlyEnabled((v) => !v)}>
            仅看已启用
          </FilterChip>
          <FilterChip active={onlyFavorite} onClick={() => setOnlyFavorite((v) => !v)}>
            仅看收藏
          </FilterChip>
        </div>

        {loading ? (
          <div style={{ padding: 48, textAlign: 'center' }}>
            <Spinner size={24} label="正在加载作业…" />
          </div>
        ) : filtered.length === 0 ? (
          <EmptyState
            icon="nav-jobs"
            title="暂无可见作业"
            description="在「新建作业」中编排 SQL 任务。成功提交后，可在「作业运行记录」查看进度和耗时。"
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
                  <th>作业名称</th>
                  <th>任务数</th>
                  <th>作业定义中的触发计划</th>
                  <th>发布状态</th>
                  <th>标签</th>
                  <th>最近运行状态</th>
                  <th>最近运行时间</th>
                  <th>负责人</th>
                  <th style={{ textAlign: 'right' }}>操作</th>
                </tr>
              </thead>
              <tbody>
                {filtered.map((j) => (
                  <tr key={j.id}>
                    <td>
                      <div className="db-namecell">
                        {j.canEdit && (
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
                        )}
                        <div className="db-namecell__text">
                          {j.canEdit ? (
                            <button type="button" className="db-namecell__link" onClick={() => void openJob(j.id, 'edit')}>
                              {j.name}
                            </button>
                          ) : <span>{j.name} <Tag>只读</Tag></span>}
                          {j.projectId && <span className="db-muted">项目 {j.projectId}</span>}
                          {j.description ? <span className="db-muted" style={{ fontSize: 12 }}>{j.description}</span> : null}
                        </div>
                      </div>
                    </td>
                    <td>{j.canEdit ? `${j.tasks.length} 个任务` : '—'}</td>
                    <td className="db-nowrap">
                      {j.scheduleCron?.trim() ? <code>{j.scheduleCron}</code> : <span className="muted">手动触发</span>}{' '}
                      <Tag tone={j.enabled ? 'success' : 'neutral'}>{j.enabled ? '启用' : '暂停'}</Tag>
                      {j.scheduleCron?.trim() && <div className="db-muted">{j.timezone}</div>}
                    </td>
                    <td className="db-nowrap">
                      {j.approvedApprovalId ? (
                        <Tag tone="success" title={j.servicePrincipalId ? `服务主体 ${j.servicePrincipalId}` : undefined}>
                          已获批
                        </Tag>
                      ) : (
                        <Tag tone="neutral">未获批</Tag>
                      )}
                    </td>
                    <td>
                      <div className="db-tags">
                        {(j.tags ?? []).map((t) => (
                          <Tag key={t}>{t}</Tag>
                        ))}
                      </div>
                    </td>
                    <td>{j.lastRunStatus ? <RunStatusTag status={j.lastRunStatus} /> : <span className="muted">未运行</span>}</td>
                    <td className="db-nowrap">{j.lastRunAt ? formatDateTime(j.lastRunAt) : '-'}</td>
                    <td>{j.owner}</td>
                    <td style={{ textAlign: 'right' }} className="db-nowrap">
                      <ManualJobRun
                        job={j}
                        variant="primary"
                        loading={runningId === j.id}
                        disabled={runningId !== null}
                        onRun={(date) => void triggerRun(j, date)}
                      />
                      {j.tenantId === tenantId && (
                        <BackfillJob
                          key={JSON.stringify([userAccount, tenantId, j.id, j.approvedApprovalId, j.approvedPayloadSha256, j.canRun])}
                          job={j}
                          onDenied={() => {
                            toast.error('补数权限已变化，已刷新作业列表');
                            refreshAccess();
                          }}
                        />
                      )}
                      {j.canEdit && j.canRun && (
                        <Button size="small" variant="ghost" icon="shield" onClick={() => void openReleaseModal(j)}>
                          发布审批
                        </Button>
                      )}
                      <Button size="small" variant="ghost" onClick={() => navigate('runs', { id: j.id })}>
                        运行记录
                      </Button>
                      {j.canManageAcl && (
                        <Button size="small" variant="ghost" onClick={() => void openJob(j.id, 'acl')}>授权</Button>
                      )}
                      {j.canDelete && (
                        <Button
                          size="small"
                          variant="ghost"
                          aria-label={`删除作业 ${j.name}`}
                          icon="trash"
                          onClick={async () => {
                            try {
                              await engineeringApi.deleteJob(j.id);
                              toast.success('已删除作业', j.name);
                              await loadJobs();
                            } catch (err) {
                              reportError('删除作业失败', err);
                            }
                          }}
                        />
                      )}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </div>

      {acl && <JobAclModal {...acl} onClose={() => setAcl(null)} onRefresh={refreshAccess} />}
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
            setEditor((current) => current === editor ? null : current);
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
    </div>
  );
};
