import React, { useCallback, useEffect, useMemo, useState } from 'react';
import {
  gitReviewUrl,
  isGitRelease,
  lakehouseApi,
  type ApprovalItem,
  type ApprovalKind,
  type ApprovalStatus,
  type GitReleasePhase,
  type GovernanceConfigInfo,
  type PrincipalItem,
  type PrincipalStatus,
} from '../api/lakehouseApi';
import {
  Button,
  EmptyState,
  Field,
  Input,
  Modal,
  SearchInput,
  Select,
  Spinner,
  Tabs,
  Tag,
  Textarea,
  toast,
} from '../components';
import { EtlSubmissionReview, useEtlReview } from '../features/jobs/EtlSubmissionReview';
import { formatDateTime } from '../lib/format';
import { isCurrentTenantAdmin } from '../features/access/tenantAccess';
import { useAppStore } from '../store/appStore';
import { KpiStrip, safeErrMsg } from './lakehouse/shared';

const KIND_LABEL: Record<ApprovalKind, string> = {
  TABLE_DDL: '表变更 (DDL/Iceberg)',
  DATA_INGESTION: '数据入湖',
  DATA_EXPORT: '数据出湖',
  ETL_RELEASE: 'ETL 生产发布',
};

type StatusMeta = { label: string; tone: 'neutral' | 'accent' | 'success' | 'warning' | 'danger' };
const STATUS_META: Record<ApprovalStatus, StatusMeta> = {
  PENDING: { label: '待审批', tone: 'warning' },
  GIT_PENDING: { label: '待同步 Git 状态', tone: 'neutral' },
  APPROVED: { label: '已通过 · 待执行', tone: 'accent' },
  REJECTED: { label: '已驳回', tone: 'danger' },
  WITHDRAWN: { label: '已撤回', tone: 'neutral' },
  EXECUTING: { label: '执行中', tone: 'accent' },
  EXECUTED: { label: '已执行', tone: 'success' },
  FAILED: { label: '执行失败', tone: 'danger' },
  EXPIRED: { label: '已过期', tone: 'neutral' },
};

const GIT_STATUS_META: Record<GitReleasePhase, StatusMeta> = {
  SUBMITTING: { label: '正在提交 Git', tone: 'accent' },
  SUBMIT_FAILED: { label: 'Git 提交失败', tone: 'danger' },
  REVIEWING: { label: '待 Git 审核合并', tone: 'warning' },
  WAITING_AIRFLOW: { label: '已合并 · 待 Airflow 加载', tone: 'accent' },
  PUBLISHED: { label: '已发布 · Airflow 已加载', tone: 'success' },
  CLOSED: { label: 'Git 审核已关闭', tone: 'neutral' },
};

export function approvalStatus(item: ApprovalItem): StatusMeta {
  if (!isGitRelease(item)) return STATUS_META[item.status] ?? { label: item.status, tone: 'neutral' };
  const phase = item.result?.phase;
  return typeof phase === 'string' && Object.hasOwn(GIT_STATUS_META, phase)
    ? GIT_STATUS_META[phase as GitReleasePhase]
    : STATUS_META.GIT_PENDING;
}

export function approvalAction(item: ApprovalItem, mode: 'mine' | 'pending') {
  if (isGitRelease(item)) return 'git';
  if (item.status === 'PENDING') return mode === 'pending' ? 'decide' : 'withdraw';
  if (item.status === 'APPROVED' && mode === 'mine') return item.kind === 'DATA_EXPORT' ? 'download' : 'execute';
  return null;
}

export function gitSyncAction(item: ApprovalItem, account: string, isAdmin: boolean) {
  if (!isGitRelease(item)) return null;
  const isSelf = item.requesterAccount === account;
  const phase = item.result?.phase;
  if (phase === 'CLOSED' || phase === 'PUBLISHED') return null;
  if (phase === 'SUBMIT_FAILED') return isSelf ? 'retry' : null;
  if (phase === 'SUBMITTING' && !isSelf) return null;
  return isSelf || isAdmin ? 'sync' : null;
}

const GitReviewLink: React.FC<{ item: ApprovalItem }> = ({ item }) => {
  const url = gitReviewUrl(item.result?.reviewUrl);
  return url ? (
    <a href={url} target="_blank" rel="noopener noreferrer">
      {item.result?.phase === 'REVIEWING' ? '前往 Git 审核' : '查看 Git 变更'}
    </a>
  ) : null;
};

export const GitReleaseDetails: React.FC<{ item: ApprovalItem }> = ({ item }) => {
  const { payload, result } = item;
  const phase = result?.phase;
  const fields = [
    ['Git 仓库', payload.project || payload.repositoryId],
    ['目标分支', payload.branch],
    ['DAG 文件', result?.path || payload.path],
    ['Airflow DAG Bundle', payload.bundle],
    ['DAG ID', result?.dagId || payload.dagId],
    ['Bundle 版本', result?.bundleVersion],
    ['提交 SHA', result?.commitSha],
    ['合并 SHA', result?.mergeSha],
    ['Git 审核人', result?.reviewer || item.approverAccount],
  ] as const;
  return (
    <>
      <div className="db-form-grid" style={{ overflowWrap: 'anywhere' }}>
        {fields.map(([label, value]) => typeof value === 'string' && value ? (
          <Field key={label} label={label}><code>{value}</code></Field>
        ) : null)}
      </div>
      {phase === 'REVIEWING' ? (
        <div>请在 Git 中审核并合并变更，再同步发布状态。<GitReviewLink item={item} /></div>
      ) : phase === 'WAITING_AIRFLOW' ? (
        <div>Git 已合并，正在等待 Airflow 加载此版本的 DAG。请稍后同步状态。</div>
      ) : phase === 'SUBMIT_FAILED' ? (
        <div>申请人可在本单重试 Git 提交，无需新建申请。</div>
      ) : null}
      {typeof result?.message === 'string' && result.message ? (
        <div style={{ overflowWrap: 'anywhere' }}>{result.message}</div>
      ) : null}
    </>
  );
};

const RISK_META: Record<string, { label: string; tone: 'neutral' | 'warning' | 'danger' }> = {
  HIGH: { label: '高风险', tone: 'danger' },
  MEDIUM: { label: '中风险', tone: 'warning' },
  LOW: { label: '低风险', tone: 'neutral' },
};

const PRINCIPAL_STATUS_META: Record<PrincipalStatus, { label: string; tone: 'success' | 'warning' | 'danger' }> = {
  ACTIVE: { label: '正常', tone: 'success' },
  SUSPENDED: { label: '已停用', tone: 'warning' },
  OFFBOARDED: { label: '已离职', tone: 'danger' },
};

function summarizeResult(item: ApprovalItem): string {
  const res = item.result;
  if (isGitRelease(item)) return String(res?.message || res?.path || item.payload.path || item.payload.repositoryId);
  if (!res) return item.expiresAt && item.status === 'APPROVED' ? `有效期至 ${formatDateTime(item.expiresAt)}` : '—';
  if (typeof res.writtenRows === 'number') return `已写入 ${res.writtenRows} 行`;
  if (typeof res.rowCount === 'number' && item.kind === 'DATA_EXPORT') return `已导出 ${res.rowCount} 行 (${String(res.format ?? '').toUpperCase()})`;
  if (typeof res.error === 'string' && res.error) return res.error;
  if (typeof res.message === 'string' && res.message) return res.message;
  if (typeof res.executionId === 'string' && res.executionId) return `执行编号 ${res.executionId}`;
  if (typeof res.servicePrincipalId === 'string' && res.servicePrincipalId) return `已绑定服务主体 ${res.servicePrincipalId}`;
  return '已完成';
}

export const ApprovalsPage: React.FC = () => {
  const userAccount = useAppStore((s) => s.userAccount);
  const isAdmin = useAppStore(isCurrentTenantAdmin);
  const tenantId = useAppStore((s) => s.tenantId);
  const navParams = useAppStore((s) => s.navParams);
  const setNavParam = useAppStore((s) => s.setNavParam);

  const initialTab = navParams.tab === 'principals'
    ? 'principals'
    : navParams.tab === 'mine'
      ? 'mine'
      : isAdmin
        ? 'pending'
        : 'mine';

  const [tab, setTab] = useState<'pending' | 'mine' | 'principals'>(initialTab);
  const [loading, setLoading] = useState(true);
  const [pendingList, setPendingList] = useState<ApprovalItem[]>([]);
  const [mineList, setMineList] = useState<ApprovalItem[]>([]);
  const [principals, setPrincipals] = useState<PrincipalItem[]>([]);
  const [govConfig, setGovConfig] = useState<GovernanceConfigInfo | null>(null);

  const [kindFilter, setKindFilter] = useState<ApprovalKind | ''>('');
  const [search, setSearch] = useState('');
  const [busyId, setBusyId] = useState<string | null>(null);

  // Detail modal
  const [detailItem, setDetailItem] = useState<ApprovalItem | null>(null);
  const detailStatus = detailItem && approvalStatus(detailItem);
  const syncAction = detailItem && gitSyncAction(detailItem, userAccount, isAdmin);

  // Decision modal (approve/reject)
  const [decisionModal, setDecisionModal] = useState<{ item: ApprovalItem; approve: boolean } | null>(null);
  const detailReview = useEtlReview(detailItem);
  const decisionReview = useEtlReview(decisionModal?.item);
  const etlDecision = decisionModal?.item.kind === 'ETL_RELEASE';
  const [decisionComment, setDecisionComment] = useState('');

  // Create OAuth2 Service Principal modal
  const [spModalOpen, setSpModalOpen] = useState(false);
  const [spClientId, setSpClientId] = useState('');
  const [spAccount, setSpAccount] = useState('');
  const [spDisplayName, setSpDisplayName] = useState('');
  const [spOwnerId, setSpOwnerId] = useState('');

  // Handover owner modal
  const [handoverTarget, setHandoverTarget] = useState<PrincipalItem | null>(null);
  const [handoverOwnerId, setHandoverOwnerId] = useState('');

  const loadAll = useCallback(async () => {
    setLoading(true);
    try {
      const [mineRes, pendingRes, prnList] = await Promise.all([
        lakehouseApi.listApprovals({ scope: 'mine' }),
        isAdmin ? lakehouseApi.listApprovals({ scope: 'pending' }) : Promise.resolve({ approvals: [], config: null }),
        lakehouseApi.listPrincipals(),
      ]);
      setMineList(mineRes.approvals);
      setPendingList(pendingRes.approvals);
      setGovConfig(mineRes.config);
      setPrincipals(prnList);
    } catch (err) {
      toast.error('加载审批与主体数据失败', safeErrMsg(err));
    } finally {
      setLoading(false);
    }
  }, [isAdmin]);

  useEffect(() => {
    void loadAll();
  }, [loadAll]);

  useEffect(() => {
    if (loading || !navParams.id) return;
    const submitted = mineList.find((item) => item.id === navParams.id);
    if (submitted) {
      setDetailItem(submitted);
      setNavParam('id', undefined);
    }
  }, [loading, mineList, navParams.id, setNavParam]);

  const activeUsers = useMemo(
    () => principals.filter((p) => p.kind === 'USER' && p.status === 'ACTIVE'),
    [principals],
  );

  const filterApprovals = useCallback(
    (items: ApprovalItem[]) => {
      const q = search.trim().toLowerCase();
      return items.filter((a) => {
        if (kindFilter && a.kind !== kindFilter) return false;
        if (!q) return true;
        return (
          a.title.toLowerCase().includes(q) ||
          a.targetSummary.toLowerCase().includes(q) ||
          a.requesterAccount.toLowerCase().includes(q) ||
          a.reason.toLowerCase().includes(q) ||
          a.id.toLowerCase().includes(q)
        );
      });
    },
    [kindFilter, search],
  );

  const filteredPending = useMemo(() => filterApprovals(pendingList), [filterApprovals, pendingList]);
  const filteredMine = useMemo(() => filterApprovals(mineList), [filterApprovals, mineList]);

  const syncRelease = async () => {
    if (!detailItem || !syncAction || busyId !== null) return;
    const { id, payload } = detailItem;
    setBusyId(id);
    try {
      if (syncAction === 'retry') {
        const jobId = String(payload.jobId || '');
        if (!jobId) throw new Error('发布申请缺少作业编号');
        const job = await lakehouseApi.getJob(jobId);
        if (job.id !== jobId || job.tenantId !== tenantId || !job.canEdit || !job.canRun) {
          throw new Error('重试 Git 提交需要当前作业的编辑和运行权限');
        }
      }
      const updated = await lakehouseApi.syncApproval(id);
      if (updated.id !== id || updated.tenantId !== tenantId || !isGitRelease(updated)) {
        throw new Error('返回的发布状态与当前申请不匹配');
      }
      setDetailItem((current) => current?.id === id ? updated : current);
      const status = approvalStatus(updated);
      if (status.tone === 'danger') toast.error(status.label, summarizeResult(updated));
      else if (status.tone === 'success') toast.success(status.label, updated.title);
      else toast.info(status.label, updated.title);
      await loadAll();
    } catch (err) {
      toast.error(syncAction === 'retry' ? '重试 Git 提交失败' : '同步发布状态失败', safeErrMsg(err));
    } finally {
      setBusyId(null);
    }
  };

  const submitDecision = async () => {
    if (!isAdmin || !decisionModal || (decisionModal.approve && decisionReview.pending)) return;
    setBusyId(decisionModal.item.id);
    try {
      if (decisionModal.approve) {
        await lakehouseApi.approveRequest(decisionModal.item.id, decisionComment.trim());
        toast.success('审批已通过', etlDecision ? '请在作业调度中核对后续发布状态' : `${decisionModal.item.title} · 票据有效期 ${govConfig?.approvalTtlHours ?? 24} 小时`);
      } else {
        await lakehouseApi.rejectRequest(decisionModal.item.id, decisionComment.trim() || '不符合生产数据变更规范');
        toast.info('审批已驳回', decisionModal.item.title);
      }
      setDecisionModal(null);
      setDecisionComment('');
      await loadAll();
    } catch (err) {
      toast.error(decisionModal.approve ? '批准失败' : '驳回失败', safeErrMsg(err));
    } finally {
      setBusyId(null);
    }
  };

  const handleWithdraw = async (item: ApprovalItem) => {
    setBusyId(item.id);
    try {
      await lakehouseApi.withdrawRequest(item.id);
      toast.info('已撤回申请', item.title);
      await loadAll();
    } catch (err) {
      toast.error('撤回失败', safeErrMsg(err));
    } finally {
      setBusyId(null);
    }
  };

  const handleExecute = async (item: ApprovalItem) => {
    setBusyId(item.id);
    try {
      const res = await lakehouseApi.executeApproval(item.id);
      if (res.status === 'EXECUTED') {
        toast.success('审批票据执行成功', summarizeResult(res));
      } else {
        toast.error('执行失败', summarizeResult(res));
      }
      await loadAll();
    } catch (err) {
      toast.error('凭票执行失败', safeErrMsg(err));
    } finally {
      setBusyId(null);
    }
  };

  const handleApprovedExportDownload = async (item: ApprovalItem) => {
    const stmtId = String(item.payload.statementId ?? '');
    const format = String(item.payload.format ?? 'csv').toLowerCase();
    if (!stmtId) {
      toast.error('导出参数缺失', '审批单未包含有效的查询执行编号');
      return;
    }
    setBusyId(item.id);
    try {
      const url = `/ws/api/v1/statements/${encodeURIComponent(stmtId)}/download?format=${encodeURIComponent(format)}&approvalId=${encodeURIComponent(item.id)}`;
      const resp = await fetch(url, { credentials: 'same-origin' });
      if (!resp.ok) {
        const txt = await resp.text();
        let msg = `导出失败（HTTP ${resp.status}）`;
        try {
          const parsed = JSON.parse(txt) as { message?: string };
          if (parsed.message) msg = parsed.message;
        } catch {
          // ignore non-json
        }
        throw new Error(msg);
      }
      const blob = await resp.blob();
      const objUrl = URL.createObjectURL(blob);
      const a = document.createElement('a');
      a.href = objUrl;
      a.download = `uqp-${stmtId}.${format}`;
      document.body.appendChild(a);
      a.click();
      a.remove();
      URL.revokeObjectURL(objUrl);
      toast.success('受审批数据出湖下载完成', `审批单 ${item.id} 已核销并记入审计日志`);
      await loadAll();
    } catch (err) {
      toast.error('凭票下载失败', safeErrMsg(err));
    } finally {
      setBusyId(null);
    }
  };

  const handleCreateSp = async () => {
    if (!spClientId.trim()) return;
    setBusyId('create-sp');
    try {
      await lakehouseApi.createServicePrincipal({
        oauthClientId: spClientId.trim(),
        account: spAccount.trim() || spClientId.trim(),
        displayName: spDisplayName.trim() || spAccount.trim() || spClientId.trim(),
        ownerPrincipalId: spOwnerId || undefined,
      });
      toast.success('已登记 OAuth2.0 服务主体', spClientId.trim());
      setSpModalOpen(false);
      setSpClientId('');
      setSpAccount('');
      setSpDisplayName('');
      setSpOwnerId('');
      await loadAll();
    } catch (err) {
      toast.error('登记服务主体失败', safeErrMsg(err));
    } finally {
      setBusyId(null);
    }
  };

  const handleHandover = async () => {
    if (!handoverTarget || !handoverOwnerId) return;
    setBusyId(handoverTarget.id);
    try {
      await lakehouseApi.transferPrincipalOwner(handoverTarget.id, handoverOwnerId);
      toast.success('已完成服务主体责任人交接', handoverTarget.account);
      setHandoverTarget(null);
      setHandoverOwnerId('');
      await loadAll();
    } catch (err) {
      toast.error('交接失败', safeErrMsg(err));
    } finally {
      setBusyId(null);
    }
  };

  const handleStatusChange = async (p: PrincipalItem, status: PrincipalStatus) => {
    setBusyId(p.id);
    try {
      await lakehouseApi.updatePrincipalStatus(p.id, status);
      toast.success('已更新主体状态', `${p.account} -> ${PRINCIPAL_STATUS_META[status].label}`);
      await loadAll();
    } catch (err) {
      toast.error('更新主体状态失败', safeErrMsg(err));
    } finally {
      setBusyId(null);
    }
  };

  const renderApprovalTable = (items: ApprovalItem[], mode: 'pending' | 'mine') => {
    if (items.length === 0) {
      return (
        <EmptyState
          icon="shield"
          title={mode === 'pending' ? '当前没有待审批的数据工单' : '暂无我提交的数据审批记录'}
          description={
            mode === 'pending'
              ? '当租户成员提交生产库表变更（含 Iceberg）、数据入湖、超阈值数据出湖或 ETL 生产发布审批时，会实时展示于此。'
              : '在 SQL 编辑器、数据接入或作业调度中提交审批后，可在此跟踪审批与发布进度。'
          }
        />
      );
    }
    return (
      <div className="db-table-scroll">
        <table className="db-table">
          <thead>
            <tr>
              <th>审批类型</th>
              <th>申请标题与目标对象</th>
              <th>风险</th>
              <th>状态</th>
              <th>{mode === 'pending' ? '申请人 (OAuth2 Sub)' : '审批人 / 进度'}</th>
              <th>载荷摘要 (SHA-256)</th>
              <th>提交时间</th>
              <th style={{ textAlign: 'right' }}>操作</th>
            </tr>
          </thead>
          <tbody>
            {items.map((item) => {
              const st = approvalStatus(item);
              const action = approvalAction(item, mode);
              const rk = RISK_META[item.riskLevel] ?? { label: item.riskLevel, tone: 'neutral' as const };
              const isSelf = item.requesterAccount === userAccount;
              const sodBlocked = Boolean(govConfig?.enforceSoD && isSelf);
              return (
                <tr key={item.id}>
                  <td className="db-nowrap">
                    <Tag tone="accent">{KIND_LABEL[item.kind] ?? item.kind}</Tag>
                  </td>
                  <td>
                    <strong>{item.title}</strong>
                    <div className="muted" style={{ fontSize: 12 }}>
                      {item.targetSummary || item.id}
                    </div>
                    {item.reason ? (
                      <div className="muted" style={{ fontSize: 12 }}>
                        理由：{item.reason}
                      </div>
                    ) : null}
                  </td>
                  <td className="db-nowrap">
                    <Tag tone={rk.tone}>{rk.label}</Tag>
                  </td>
                  <td className="db-nowrap">
                    <Tag tone={st.tone}>{st.label}</Tag>
                  </td>
                  <td>
                    {mode === 'pending' ? (
                      <>
                        <div>{item.requesterDisplayName || item.requesterAccount}</div>
                        <div className="muted" style={{ fontSize: 11 }}>
                          <code>{item.requesterOauthSub || item.requesterAccount}</code>
                        </div>
                      </>
                    ) : action === 'git' ? (
                      <div className="muted" style={{ fontSize: 12, overflowWrap: 'anywhere' }}>
                        {summarizeResult(item)}
                      </div>
                    ) : (
                      <>
                        <div>{item.approverAccount ? `审批人：${item.approverAccount}` : '等待租户/平台管理员审批'}</div>
                        <div className="muted" style={{ fontSize: 12 }}>{summarizeResult(item)}</div>
                      </>
                    )}
                  </td>
                  <td className="db-nowrap">
                    <code title={item.payloadSha256}>{item.payloadSha256.slice(0, 12)}…</code>
                  </td>
                  <td className="db-nowrap">{formatDateTime(item.createdAt)}</td>
                  <td style={{ textAlign: 'right' }} className="db-nowrap">
                    <Button size="small" variant="ghost" onClick={() => setDetailItem(item)}>
                      详情
                    </Button>{' '}
                    {action === 'git' ? <GitReviewLink item={item} /> : null}
                    {action === 'decide' ? (
                      <>
                        <Button
                          size="small"
                          variant="primary"
                          disabled={busyId !== null || sodBlocked}
                          title={sodBlocked ? '已启用职责分离（SoD），不能审批本人提交的申请' : undefined}
                          onClick={() => {
                            setDecisionComment('');
                            setDecisionModal({ item, approve: true });
                          }}
                        >
                          {sodBlocked ? '不可自批' : '批准'}
                        </Button>{' '}
                        <Button
                          size="small"
                          variant="danger"
                          disabled={busyId !== null}
                          onClick={() => {
                            setDecisionComment('');
                            setDecisionModal({ item, approve: false });
                          }}
                        >
                          驳回
                        </Button>
                      </>
                    ) : null}
                    {action === 'withdraw' ? (
                      <Button
                        size="small"
                        variant="ghost"
                        loading={busyId === item.id}
                        disabled={busyId !== null}
                        onClick={() => void handleWithdraw(item)}
                      >
                        撤回
                      </Button>
                    ) : null}
                    {action === 'download' ? (
                      <Button
                        size="small"
                        variant="primary"
                        icon="download"
                        loading={busyId === item.id}
                        disabled={busyId !== null}
                        onClick={() => void handleApprovedExportDownload(item)}
                      >
                        凭票下载
                      </Button>
                    ) : null}
                    {action === 'execute' ? (
                      <Button
                        size="small"
                        variant="primary"
                        icon="play"
                        loading={busyId === item.id}
                        disabled={busyId !== null}
                        onClick={() => void handleExecute(item)}
                      >
                        一键执行
                      </Button>
                    ) : null}
                  </td>
                </tr>
              );
            })}
          </tbody>
        </table>
      </div>
    );
  };

  const userCount = principals.filter((p) => p.kind === 'USER').length;
  const spCount = principals.filter((p) => p.kind === 'SERVICE_PRINCIPAL').length;
  const approvedReadyCount = mineList.filter((a) => a.status === 'APPROVED' && !isGitRelease(a)).length;

  return (
    <div className="db-page">
      <header className="db-page__header" style={{ flexWrap: 'wrap' }}>
        <div className="db-page__title-group">
          <h1 className="db-page__title">审批与主体</h1>
          <p className="db-page__subtitle">
            统一数据变更审批门禁（生产库表变更 / Iceberg 演进 / 数据入湖 / 大批量出湖 / ETL 发布）与企业 OAuth2.0 账号主体台账。
          </p>
        </div>
        <div className="db-page__actions">
          {isAdmin ? (
            <Button
              variant="primary"
              icon="plus"
              onClick={() => {
                setSpOwnerId(activeUsers[0]?.id ?? '');
                setSpModalOpen(true);
              }}
            >
              登记 OAuth2 服务主体
            </Button>
          ) : null}
          <Button icon="refresh" onClick={() => void loadAll()}>
            刷新
          </Button>
        </div>
      </header>

      <div className="db-page__body">
        <KpiStrip
          items={[
            {
              label: '待工作区审批',
              value: pendingList.filter((a) => approvalAction(a, 'pending') === 'decide').length,
              sub: isAdmin ? '仅统计可在工作区审批的申请' : '仅管理员可见审批队列',
            },
            {
              label: '我已获批待执行',
              value: approvedReadyCount,
              sub: `累计提交 ${mineList.length} 条申请`,
            },
            {
              label: 'OAuth2 账号主体',
              value: `${userCount} 个人 / ${spCount} 服务`,
              sub: '统一对接企业 OIDC 与控制台服务账号',
            },
            {
              label: '生产治理门禁',
              value: govConfig?.requireDdlApproval || govConfig?.requireEtlApproval ? '严格开启' : '观察模式',
              sub: `免费导出 ≤ ${govConfig?.exportFreeRowLimit ?? 1000} 行 · ${govConfig?.enforceSoD ? '职责分离开启' : '允许自批'} · 票据 ${govConfig?.approvalTtlHours ?? 24}h`,
            },
          ]}
        />

        <div className="db-tabsline" style={{ marginBottom: 14 }}>
          <Tabs
            value={tab}
            onChange={(id) => setTab(id as 'pending' | 'mine' | 'principals')}
            tabs={[
              ...(isAdmin ? [{ id: 'pending', label: `待处理申请（${pendingList.length}）` }] : []),
              { id: 'mine', label: `我的申请（${mineList.length}）` },
              { id: 'principals', label: `OAuth2 账号主体（${principals.length}）` },
            ]}
          />
        </div>

        {tab !== 'principals' ? (
          <div className="lh-filterbar" style={{ marginBottom: 12 }}>
            <div style={{ width: 280 }}>
              <SearchInput value={search} placeholder="搜索标题、目标表、申请人或单号…" onChange={setSearch} />
            </div>
            <div style={{ width: 200 }}>
              <Select
                aria-label="审批类型筛选"
                value={kindFilter}
                options={[
                  { value: '', label: '全部审批类型' },
                  { value: 'TABLE_DDL', label: KIND_LABEL.TABLE_DDL },
                  { value: 'DATA_INGESTION', label: KIND_LABEL.DATA_INGESTION },
                  { value: 'DATA_EXPORT', label: KIND_LABEL.DATA_EXPORT },
                  { value: 'ETL_RELEASE', label: KIND_LABEL.ETL_RELEASE },
                ]}
                onChange={(v) => setKindFilter(v as ApprovalKind | '')}
              />
            </div>
          </div>
        ) : (
          <div className="muted" style={{ fontSize: 12, marginBottom: 12 }}>
            工作区严格采用企业统一 OAuth2.0 / OIDC 身份认证，不维护任何独立本地密码库；个人主体随登录自动同步，服务主体自动从控制台权威服务账号（<code>uqp_service_account</code>）同步，并支持人员离职时一键交接责任人。
          </div>
        )}

        {loading ? (
          <div style={{ padding: 48, textAlign: 'center' }}>
            <Spinner size={24} label="正在加载治理数据…" />
          </div>
        ) : tab === 'pending' ? (
          renderApprovalTable(filteredPending, 'pending')
        ) : tab === 'mine' ? (
          renderApprovalTable(filteredMine, 'mine')
        ) : principals.length === 0 ? (
          <EmptyState
            icon="users"
            title="暂无已同步的 OAuth2 主体"
            description="个人用户完成企业 OAuth2.0 / SSO 登录后自动落账，服务账号会从平台控制台自动同步。"
          />
        ) : (
          <div className="db-table-scroll">
            <table className="db-table">
              <thead>
                <tr>
                  <th>主体类型</th>
                  <th>账号 / 名称</th>
                  <th>OAuth2 身份标识 (Issuer / Sub / ClientId)</th>
                  <th>邮箱 / 部门</th>
                  <th>责任人 (Owner)</th>
                  <th>状态</th>
                  <th>最近登录 / 更新</th>
                  {isAdmin ? <th style={{ textAlign: 'right' }}>管理操作</th> : null}
                </tr>
              </thead>
              <tbody>
                {principals.map((p) => {
                  const sm = PRINCIPAL_STATUS_META[p.status] ?? { label: p.status, tone: 'warning' as const };
                  return (
                    <tr key={p.id}>
                      <td className="db-nowrap">
                        <Tag tone={p.kind === 'SERVICE_PRINCIPAL' ? 'accent' : 'neutral'}>
                          {p.kind === 'SERVICE_PRINCIPAL' ? '服务主体' : '企业个人'}
                        </Tag>
                      </td>
                      <td>
                        <strong>{p.account}</strong>
                        {p.displayName && p.displayName !== p.account ? (
                          <div className="muted" style={{ fontSize: 12 }}>{p.displayName}</div>
                        ) : null}
                      </td>
                      <td>
                        <div style={{ fontSize: 12 }}>
                          <code>sub={p.oauthSub}</code>
                          {p.oauthClientId ? <> · <code>client={p.oauthClientId}</code></> : null}
                        </div>
                        <div className="muted" style={{ fontSize: 11 }}>{p.oauthIssuer}</div>
                      </td>
                      <td>
                        <div style={{ fontSize: 12 }}>{p.email || '—'}</div>
                        {p.deptPath?.length ? (
                          <div className="muted" style={{ fontSize: 11 }}>{p.deptPath.join(' / ')}</div>
                        ) : null}
                      </td>
                      <td>{p.ownerAccount ? `${p.ownerDisplayName || p.ownerAccount} (${p.ownerAccount})` : '—'}</td>
                      <td className="db-nowrap">
                        <Tag tone={sm.tone}>{sm.label}</Tag>
                      </td>
                      <td className="db-nowrap">{formatDateTime(p.lastLoginAt || p.updatedAt)}</td>
                      {isAdmin ? (
                        <td style={{ textAlign: 'right' }} className="db-nowrap">
                          {p.kind === 'SERVICE_PRINCIPAL' ? (
                            <Button
                              size="small"
                              variant="ghost"
                              disabled={busyId !== null || activeUsers.length === 0}
                              onClick={() => {
                                setHandoverTarget(p);
                                setHandoverOwnerId(p.ownerPrincipalId || activeUsers[0]?.id || '');
                              }}
                            >
                              交接责任人
                            </Button>
                          ) : null}{' '}
                          {p.status === 'ACTIVE' ? (
                            <Button
                              size="small"
                              variant="ghost"
                              disabled={busyId !== null}
                              onClick={() => void handleStatusChange(p, 'SUSPENDED')}
                            >
                              停用
                            </Button>
                          ) : (
                            <Button
                              size="small"
                              variant="ghost"
                              disabled={busyId !== null}
                              onClick={() => void handleStatusChange(p, 'ACTIVE')}
                            >
                              恢复启用
                            </Button>
                          )}
                        </td>
                      ) : null}
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
        )}
      </div>

      {/* Approval detail modal */}
      <Modal
        open={detailItem !== null}
        onClose={() => setDetailItem(null)}
        title={detailItem ? `审批单详情 · ${detailItem.id}` : '审批单详情'}
        width={detailItem?.kind === 'ETL_RELEASE' ? 840 : 680}
        footer={
          <>
            <Button onClick={() => setDetailItem(null)}>关闭</Button>
            {syncAction ? (
              <Button
                variant="primary"
                icon="refresh"
                loading={busyId === detailItem?.id}
                disabled={busyId !== null}
                onClick={() => void syncRelease()}
              >
                {syncAction === 'retry' ? '重试 Git 提交' : '同步发布状态'}
              </Button>
            ) : null}
          </>
        }
      >
        {detailItem && detailStatus ? (
          <div className="db-form-stack">
            <div className="db-form-grid">
              <Field label="审批类型">
                <Tag tone="accent">{KIND_LABEL[detailItem.kind]}</Tag>
              </Field>
              <Field label="当前状态">
                <Tag tone={detailStatus.tone}>{detailStatus.label}</Tag>
              </Field>
              <Field label="申请人 OAuth2 主体">
                <span>
                  {detailItem.requesterAccount} (<code>{detailItem.requesterOauthSub || detailItem.requesterPrincipalId || '-'}</code>)
                </span>
              </Field>
              {isGitRelease(detailItem) ? (
                <Field label="审核方式">Git 仓库审核</Field>
              ) : (
                <Field label="审批人 OAuth2 主体">
                  <span>
                    {detailItem.approverAccount
                      ? `${detailItem.approverAccount} (${detailItem.approverOauthSub || detailItem.approverPrincipalId || '-'})`
                      : '尚未审批'}
                  </span>
                </Field>
              )}
            </div>
            {isGitRelease(detailItem) ? <GitReleaseDetails item={detailItem} /> : null}
            {detailItem.kind === 'ETL_RELEASE' ? (
              <EtlSubmissionReview item={detailItem} review={detailReview} />
            ) : <Field label="防篡改载荷指纹 (SHA-256)">
              <code style={{ wordBreak: 'break-all' }}>{detailItem.payloadSha256}</code>
            </Field>}
            {detailItem.decisionComment ? (
              <Field label="审批意见">
                <div>{detailItem.decisionComment}</div>
              </Field>
            ) : null}
            {detailItem.kind !== 'ETL_RELEASE' && <Field label="审批载荷快照 (不可篡改)">
              <pre className="db-sqlblock" style={{ maxHeight: 220 }}>
                {JSON.stringify(detailItem.payload, null, 2)}
              </pre>
            </Field>}
            {detailItem.result && !isGitRelease(detailItem) ? (
              <Field label="执行结果回执">
                <pre className="db-sqlblock" style={{ maxHeight: 160 }}>
                  {JSON.stringify(detailItem.result, null, 2)}
                </pre>
              </Field>
            ) : null}
          </div>
        ) : null}
      </Modal>

      {/* Approve / Reject decision modal */}
      <Modal
        open={decisionModal !== null}
        onClose={() => setDecisionModal(null)}
        title={etlDecision ? '核对 ETL 生产发布申请' : decisionModal?.approve ? '确认批准数据变更申请' : '确认驳回数据变更申请'}
        width={etlDecision ? 840 : 600}
        footer={
          <>
            <Button onClick={() => setDecisionModal(null)}>取消</Button>
            <Button
              variant={decisionModal?.approve ? 'primary' : 'danger'}
              loading={busyId !== null}
              disabled={!!decisionModal?.approve && decisionReview.pending}
              onClick={() => void submitDecision()}
            >
              {decisionModal?.approve ? etlDecision ? '确认批准本次发布申请' : '确认批准并签发一次性票据' : '确认驳回'}
            </Button>
          </>
        }
      >
        {decisionModal ? (
          <div className="db-form-stack">
            <div>
              <strong>{decisionModal.item.title}</strong>
              <div className="muted" style={{ fontSize: 12 }}>
                申请人：{decisionModal.item.requesterAccount} · 目标：{decisionModal.item.targetSummary}
              </div>
            </div>
            {etlDecision ? <EtlSubmissionReview item={decisionModal.item} review={decisionReview} /> : (
              <pre className="db-sqlblock" style={{ maxHeight: 180 }}>
                {JSON.stringify(decisionModal.item.payload, null, 2)}
              </pre>
            )}
            <Field label="审批意见">
              <Textarea
                value={decisionComment}
                placeholder={decisionModal.approve ? etlDecision ? '说明核对的版本、排期和执行身份' : '已复核 Iceberg 分区变更与回滚方案，同意执行' : '请填写驳回原因'}
                onChange={(e) => setDecisionComment(e.target.value)}
              />
            </Field>
          </div>
        ) : null}
      </Modal>

      {/* Register OAuth2 Service Principal modal */}
      <Modal
        open={spModalOpen}
        onClose={() => setSpModalOpen(false)}
        title="登记企业 OAuth2.0 服务主体"
        footer={
          <>
            <Button onClick={() => setSpModalOpen(false)}>取消</Button>
            <Button variant="primary" disabled={!spClientId.trim()} loading={busyId === 'create-sp'} onClick={() => void handleCreateSp()}>
              登记主体
            </Button>
          </>
        }
      >
        <div className="db-form-stack">
          <div className="muted" style={{ fontSize: 12 }}>
            仅记录企业 OAuth2.0 <code>client_id</code> 映射与责任人，不生成本地密码；生产 ETL 作业和数据接入管道将绑定此主体运行。
          </div>
          <Field label="OAuth2 Client ID" required>
            <Input value={spClientId} placeholder="例如：sa-sales-etl-prod" onChange={(e) => setSpClientId(e.target.value)} />
          </Field>
          <div className="db-form-grid">
            <Field label="服务账号名（默认同 Client ID）">
              <Input value={spAccount} placeholder="sa-sales-etl-prod" onChange={(e) => setSpAccount(e.target.value)} />
            </Field>
            <Field label="展示名称">
              <Input value={spDisplayName} placeholder="销售域生产 ETL 服务主体" onChange={(e) => setSpDisplayName(e.target.value)} />
            </Field>
          </div>
          <Field label="责任人（离职可交接）">
            <Select
              aria-label="服务主体责任人"
              value={spOwnerId}
              options={activeUsers.map((u) => ({ value: u.id, label: `${u.displayName || u.account} (${u.account})` }))}
              onChange={setSpOwnerId}
            />
          </Field>
        </div>
      </Modal>

      {/* Transfer Service Principal Owner modal */}
      <Modal
        open={handoverTarget !== null}
        onClose={() => setHandoverTarget(null)}
        title={handoverTarget ? `责任人交接 · ${handoverTarget.account}` : '责任人交接'}
        footer={
          <>
            <Button onClick={() => setHandoverTarget(null)}>取消</Button>
            <Button variant="primary" disabled={!handoverOwnerId} loading={busyId !== null} onClick={() => void handleHandover()}>
              确认交接
            </Button>
          </>
        }
      >
        <div className="db-form-stack">
          <div className="muted" style={{ fontSize: 12 }}>
            将 OAuth2.0 服务主体 <code>{handoverTarget?.oauthClientId || handoverTarget?.account}</code> 的管理责任人移交至同租户其他在职人员，不中断正在调度的生产 ETL 作业。
          </div>
          <Field label="选择新责任人（在职个人主体）" required>
            <Select
              aria-label="新责任人"
              value={handoverOwnerId}
              options={activeUsers.map((u) => ({ value: u.id, label: `${u.displayName || u.account} (${u.account})` }))}
              onChange={setHandoverOwnerId}
            />
          </Field>
        </div>
      </Modal>
    </div>
  );
};
