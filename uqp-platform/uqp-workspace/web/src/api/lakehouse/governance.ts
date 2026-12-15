import { enc, lhRequest } from './http';
import type { JobItem } from './engineering';

export type PrincipalKind = 'USER' | 'SERVICE_PRINCIPAL';
export type PrincipalStatus = 'ACTIVE' | 'SUSPENDED' | 'OFFBOARDED';

export interface PrincipalItem {
  id: string;
  tenantId: string;
  kind: PrincipalKind;
  oauthIssuer: string;
  oauthSub: string;
  oauthClientId: string;
  account: string;
  displayName: string;
  email: string;
  deptPath: string[];
  ownerPrincipalId?: string | null;
  ownerAccount?: string | null;
  ownerDisplayName?: string | null;
  status: PrincipalStatus;
  lastLoginAt?: string | null;
  createdAt: string;
  updatedAt: string;
}

export type ApprovalKind = 'TABLE_DDL' | 'DATA_INGESTION' | 'DATA_EXPORT' | 'ETL_RELEASE';
export type ApprovalStatus =
  | 'PENDING'
  | 'GIT_PENDING'
  | 'APPROVED'
  | 'REJECTED'
  | 'WITHDRAWN'
  | 'EXECUTING'
  | 'EXECUTED'
  | 'FAILED'
  | 'EXPIRED';

export interface GovernanceConfigInfo {
  requireDdlApproval: boolean;
  requireEtlApproval: boolean;
  exportFreeRowLimit: number;
  enforceSoD: boolean;
  approvalTtlHours: number;
  sandboxSchemaPrefixes: string[];
  oaWebhookEnabled: boolean;
}

export interface ApprovalItem {
  id: string;
  tenantId: string;
  kind: ApprovalKind;
  title: string;
  reason: string;
  riskLevel: 'LOW' | 'MEDIUM' | 'HIGH';
  status: ApprovalStatus;
  requesterPrincipalId?: string | null;
  requesterAccount: string;
  requesterOauthSub?: string | null;
  requesterDisplayName?: string | null;
  approverPrincipalId?: string | null;
  approverAccount?: string | null;
  approverOauthSub?: string | null;
  approverDisplayName?: string | null;
  decisionComment: string;
  targetSummary: string;
  payload: Record<string, unknown>;
  payloadSha256: string;
  result?: Record<string, unknown> | null;
  externalOaId?: string | null;
  expiresAt?: string | null;
  decidedAt?: string | null;
  executedAt?: string | null;
  createdAt: string;
  updatedAt: string;
}

export interface EtlReviewTask {
  businessDateOffsetDays?: number;
  index: number;
  taskKey?: string;
  dependsOn?: string[];
  name?: string;
  queryId?: string;
  engine?: string;
  cid?: string;
  catalog?: string;
  schema?: string;
  readOnly?: boolean;
  status: 'MATCHED' | 'CHANGED' | 'UNAVAILABLE';
  sql?: string;
}

export interface EtlReview {
  approvalId: string;
  jobId: string;
  version: string;
  payloadSha256: string;
  definitionSha256: string;
  createdAt: string;
  scheduleCron: string;
  timezone: string;
  maxRetries: number;
  timeoutSec: number;
  servicePrincipalId: string;
  dagId: string;
  definitionMatches: boolean;
  tasks: EtlReviewTask[];
}

export interface SubmitApprovalReq {
  kind: ApprovalKind;
  title?: string;
  reason: string;
  payload: Record<string, unknown>;
}

export interface EtlRepository {
  id: string;
  label: string;
  project: string;
  branch: string;
  root: string;
  bundle: string;
  reviewers: string[];
}

export interface EtlDestination {
  repositoryId: string;
  directory: string;
}

export interface EtlRepositories {
  enabled: boolean;
  connected?: boolean;
  repositories: EtlRepository[];
  selected?: EtlDestination | null;
}

export type GitReleasePhase =
  | 'SUBMITTING'
  | 'SUBMIT_FAILED'
  | 'REVIEWING'
  | 'WAITING_AIRFLOW'
  | 'PUBLISHED'
  | 'CLOSED';

export function isGitRelease(item: Pick<ApprovalItem, 'kind' | 'payload' | 'status'>): boolean {
  return item.kind === 'ETL_RELEASE' &&
    (item.status === 'GIT_PENDING' || (typeof item.payload.repositoryId === 'string' && !!item.payload.repositoryId));
}

export function gitReviewUrl(value: unknown): string | undefined {
  if (typeof value !== 'string' || !/^https:\/\//i.test(value)) return;
  try {
    const url = new URL(value);
    if (url.protocol === 'https:' && !url.username && !url.password) return url.href;
  } catch {
    return;
  }
}

export function validEtlDirectory(directory: string): boolean {
  if (directory === '') return true;
  return directory.length <= 240 && directory.split('/').every((part) =>
    /^[A-Za-z0-9_][A-Za-z0-9._-]{0,62}$/.test(part) && !part.endsWith('.') && !part.includes('..'),
  );
}

export function etlReleasePayload(
  job: Pick<JobItem, 'id' | 'canEdit' | 'canRun' | 'enabled' | 'scheduleCron'> | null,
  servicePrincipalId: string,
  config: EtlRepositories | null,
  target: EtlDestination,
) {
  if (!job?.canEdit || !job.canRun || !servicePrincipalId || !config) return null;
  const base = { jobId: job.id, servicePrincipalId };
  if (config.enabled === false) return base;
  if (job.scheduleCron?.trim() && !job.enabled) return null;
  const { repositoryId, directory } = target;
  const fixed = config.selected;
  if (config.connected === false || !repositoryId) return null;
  if (!config.repositories.find((repo) => repo.id === repositoryId)?.reviewers.length) return null;
  if (fixed && (repositoryId !== fixed.repositoryId || directory !== fixed.directory)) return null;
  if (!validEtlDirectory(directory)) return null;
  return { ...base, repositoryId, directory };
}

export const governanceApi = {
  getGovernanceConfig: () => lhRequest<GovernanceConfigInfo>('GET', '/ws/api/v1/governance/config'),

  listEtlRepositories: async (jobId: string, requester: string): Promise<EtlRepositories> => {
    const config = await lhRequest<EtlRepositories>('GET', `/ws/api/v1/etl/repositories?jobId=${enc(jobId)}`);
    if (typeof config.enabled !== 'boolean' || !Array.isArray(config.repositories)) {
      throw new Error('未获取到有效的 ETL 发布配置');
    }
    // An empty object denotes a job that has never been bound to a Git destination.
    const selected = config.selected && Object.keys(config.selected).length ? config.selected : null;
    if (selected && (!selected.repositoryId || typeof selected.directory !== 'string' || !validEtlDirectory(selected.directory))) {
      throw new Error('已绑定的 Git 发布目录无效，请联系管理员');
    }
    const repositories = config.repositories.map((repo) => ({
      ...repo,
      reviewers: repo.reviewers.filter((account) => account.toLowerCase() !== requester.toLowerCase()),
    }));
    return { ...config, selected, repositories };
  },

  listPrincipals: async (kind?: PrincipalKind): Promise<PrincipalItem[]> => {
    const qs = kind ? `?kind=${enc(kind)}` : '';
    return (await lhRequest<{ principals?: PrincipalItem[] }>('GET', `/ws/api/v1/principals${qs}`)).principals ?? [];
  },

  createServicePrincipal: (body: {
    oauthClientId: string;
    account?: string;
    displayName?: string;
    oauthIssuer?: string;
    oauthSub?: string;
    ownerPrincipalId?: string;
    email?: string;
  }) => lhRequest<PrincipalItem>('POST', '/ws/api/v1/principals/service', body),

  transferPrincipalOwner: (id: string, ownerPrincipalId: string) =>
    lhRequest<PrincipalItem>('PUT', `/ws/api/v1/principals/${enc(id)}/owner`, { ownerPrincipalId }),

  updatePrincipalStatus: (id: string, status: PrincipalStatus) =>
    lhRequest<PrincipalItem>('PUT', `/ws/api/v1/principals/${enc(id)}/status`, { status }),

  listApprovals: async (opts?: {
    scope?: 'mine' | 'pending' | 'all';
    kind?: ApprovalKind | '';
    status?: ApprovalStatus | '';
  }): Promise<{ approvals: ApprovalItem[]; config: GovernanceConfigInfo }> => {
    const params = new URLSearchParams();
    if (opts?.scope) params.set('scope', opts.scope);
    if (opts?.kind) params.set('kind', opts.kind);
    if (opts?.status) params.set('status', opts.status);
    const qs = params.toString();
    const res = await lhRequest<{ approvals?: ApprovalItem[]; config?: GovernanceConfigInfo }>(
      'GET',
      `/ws/api/v1/approvals${qs ? `?${qs}` : ''}`,
    );
    return {
      approvals: res.approvals ?? [],
      config: res.config ?? {
        requireDdlApproval: true,
        requireEtlApproval: true,
        exportFreeRowLimit: 1000,
        enforceSoD: true,
        approvalTtlHours: 24,
        sandboxSchemaPrefixes: ['sandbox', 'tmp', 'temp', 'dev'],
        oaWebhookEnabled: false,
      },
    };
  },

  submitApproval: (req: SubmitApprovalReq) => lhRequest<ApprovalItem>('POST', '/ws/api/v1/approvals', req),

  getApproval: (id: string) => lhRequest<ApprovalItem>('GET', `/ws/api/v1/approvals/${enc(id)}`),

  getEtlReview: (id: string) => lhRequest<EtlReview>('GET', `/ws/api/v1/approvals/${enc(id)}/etl-review`),

  syncApproval: (id: string) => lhRequest<ApprovalItem>('POST', `/ws/api/v1/approvals/${enc(id)}/sync`, {}),

  approveRequest: (id: string, comment = '') =>
    lhRequest<ApprovalItem>('POST', `/ws/api/v1/approvals/${enc(id)}/approve`, { comment }),

  rejectRequest: (id: string, comment = '') =>
    lhRequest<ApprovalItem>('POST', `/ws/api/v1/approvals/${enc(id)}/reject`, { comment }),

  withdrawRequest: (id: string) => lhRequest<ApprovalItem>('POST', `/ws/api/v1/approvals/${enc(id)}/withdraw`, {}),

  executeApproval: (id: string) => lhRequest<ApprovalItem>('POST', `/ws/api/v1/approvals/${enc(id)}/execute`, {}),
};
