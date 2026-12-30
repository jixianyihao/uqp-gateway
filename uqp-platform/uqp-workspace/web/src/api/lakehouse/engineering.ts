import { enc, lhRequest } from './http';

export interface BackfillRange {
  from: string;
  to: string;
  failedOnly: boolean;
}

export interface BackfillSubmission extends BackfillRange {
  previewReadyDates: string[];
  approvalId: string;
  payloadSha256: string;
  requestKey: string;
}

export interface BackfillDay {
  failureReason?: 'release_changed' | 'dispatch_rejected';
  businessDate: string;
  status: string;
  runId?: string;
}

export interface BackfillBatch extends BackfillRange {
  jobId: string;
  approvalId: string;
  payloadSha256: string;
  timezone: string;
  parallelism: number;
  batchId?: string;
  days: BackfillDay[];
}

export interface JobTaskDef {
  /** Only compiler-generated rule checks carry a source. The final result node has none. */
  qualitySource?: { flowId: string; ruleKey: string; policy: PrepQualityCheck['action'] };
  businessDateOffsetDays?: number;
  taskKey?: string;
  dependsOn?: string[];
  taskType?: 'SQL' | 'SPARK_SQL' | 'QUERY_REF' | 'PREP_FLOW' | 'NOTEBOOK' | 'CONDITION';
  prepFlowId?: string;
  notebookId?: string;
  description?: string;
  name: string;
  queryId?: string;
  // A saved-query reference can omit all three. The server resolves them together.
  sql?: string;
  cid?: string;
  engine?: string;
  catalog?: string;
  schema?: string;
  readOnly?: boolean;
}

export interface JobRecentRun {
  id: string;
  status: string;
  triggerType: string;
  durationMs: number;
  startedAt: string;
}

export interface JobNotificationsConfig {
  webhookUrl?: string;
  email?: string;
  onStart?: boolean;
  onSuccess?: boolean;
  onFailure?: boolean;
  onDurationWarning?: boolean;
}

export interface JobTriggerConfig {
  type?: 'MANUAL' | 'CRON' | 'TABLE_UPDATE' | 'CRON_OR_TABLE_UPDATE';
  assetInputs?: string[];
  assetLogic?: 'ALL' | 'ANY';
  assetOutputs?: string[];
}

export interface ExternalAirflowDagTask {
  taskKey: string;
  name: string;
  operatorName?: string;
  triggerRule?: string;
  retries?: number;
  dependsOn?: string[];
  downstreamTaskIds?: string[];
  outlets?: string[];
}

export interface ExternalAirflowDagMeta {
  dagId?: string;
  dagDisplayName?: string;
  description?: string;
  isPaused?: boolean;
  isActive?: boolean;
  hasImportErrors?: boolean;
  schedule?: string;
  nextDagrunLogicalDate?: string;
  maxActiveRuns?: number;
  tags?: string[];
  owners?: string[];
  airflowUiUrl?: string;
  tasks?: ExternalAirflowDagTask[];
}

export interface ExternalAirflowDagItem extends ExternalAirflowDagMeta {
  dagId: string;
  bound: boolean;
  boundInCurrentTenant: boolean;
  boundJobId?: string;
}

export interface NativeBackfillRequest {
  from: string;
  to: string;
  reprocessBehavior: 'none' | 'failed' | 'completed';
  maxActiveRuns: number;
  runBackwards?: boolean;
}

export interface NativeBackfillBatch {
  batchId?: string;
  mode?: 'AIRFLOW3_NATIVE';
  jobId: string;
  airflowDagId?: string;
  airflowBackfillId?: number;
  timezone: string;
  from: string;
  to: string;
  reprocessBehavior?: 'none' | 'failed' | 'completed';
  failedOnly: boolean;
  maxActiveRuns?: number;
  parallelism: number;
  runBackwards?: boolean;
  status?: string;
  isPaused?: boolean;
  completedAt?: string;
  triggeredBy?: string;
  createdAt?: string;
  days?: BackfillDay[];
}

export interface JobItem {
  runBusinessDateOffsetDays?: number;
  runTimezone?: string;
  businessDateOffsetDays?: number;
  id: string;
  tenantId: string;
  name: string;
  description: string;
  owner: string;
  projectId?: string | null;
  canEdit: boolean;
  canRun: boolean;
  canDelete: boolean;
  canManageAcl: boolean;
  canBindProject: boolean;
  canViewLogs: boolean;
  scheduleCron: string;
  timezone: string;
  enabled: boolean;
  favorite: boolean;
  maxRetries: number;
  timeoutSec: number;
  maxConcurrentRuns?: number;
  queueEnabled?: boolean;
  durationThresholdSec?: number | null;
  tags: string[];
  parameters?: Record<string, string>;
  notifications?: JobNotificationsConfig;
  triggerConfig?: JobTriggerConfig;
  recentRuns?: JobRecentRun[];
  tasks: JobTaskDef[];
  lastRunStatus?: string | null;
  lastRunAt?: string | null;
  servicePrincipalId?: string | null;
  approvedApprovalId?: string | null;
  scheduleLocked?: boolean;
  approvedPayloadSha256?: string | null;
  jobSource?: 'WORKSPACE' | 'AIRFLOW_EXTERNAL';
  externalDagId?: string;
  externalDagMeta?: ExternalAirflowDagMeta;
  createdAt: string;
  updatedAt: string;
}

export interface UnifiedPipelineItem {
  id: string;
  name: string;
  description: string;
  pipelineType: 'ETL' | 'INGESTION';
  connectorType?: string;
  owner: string;
  favorite?: boolean;
  status: string;
  sourceSummary: string;
  targetSummary: string;
  scheduleCron?: string;
  stepCount?: number;
  compiledSql?: string;
  steps?: PrepStep[];
  lastRunAt?: string | null;
  lastAirflowDagId?: string;
  lastAirflowRunId?: string;
  approvedApprovalId?: string | null;
  servicePrincipalId?: string | null;
  updatedAt: string;
}

export interface JobGrant {
  granteeKind: 'USER' | 'TENANT';
  granteeId: string;
  permission: 'VIEWER' | 'EDITOR' | 'OWNER';
  actions: ('RUN' | 'LOG')[];
}

export interface JobAcl {
  projectId: string | null;
  entries: JobGrant[];
  revision?: string;
}

export interface JobProjectMembers {
  projectId: string;
  members: string[];
  revision?: string;
}

export const JOB_PROJECT_ID = /^[a-zA-Z0-9][a-zA-Z0-9_.-]{0,63}$/;

async function projectMembers(projectId: string, members?: string[], revision?: string): Promise<JobProjectMembers> {
  if (!JOB_PROJECT_ID.test(projectId)) throw new Error('项目 ID 格式无效');
  const path = `/ws/api/v1/job-projects/${enc(projectId)}/members`;
  const data = members === undefined
    ? await lhRequest<JobProjectMembers>('GET', path)
    : await lhRequest<JobProjectMembers>('PUT', path, { projectId, members, revision });
  if (data.projectId !== projectId || !Array.isArray(data.members) || data.members.some((id) => typeof id !== 'string')) {
    throw new Error('无法核对项目成员，请重新加载');
  }
  return data;
}

export interface JobTaskRunResult {
  businessDate?: string;
  taskKey?: string;
  taskName?: string;
  engine?: string;
  scheduler?: string;
  channel?: string;
  status: string;
  attempts?: number;
  /** Execution starts this many milliseconds after this run's startedAt. */
  offsetMs?: number;
  queueMs?: number;
  durationMs?: number;
  rowCount?: number;
  airflowState?: string;
}

export interface RepairRequest {
  selectedKeys: string[];
  effectiveKeys: string[];
  requestKey: string;
  previewSha256: string;
}

export interface RepairImpact extends Omit<RepairRequest, 'requestKey'> {
  blockers: string[];
  outsideKeys: string[];
  inheritedKeys: string[];
  canSubmit: boolean;
  reason: string;
}

export interface RepairReceipt {
  runId: string;
  sourceRunId: string;
  created: boolean;
}

export interface AirflowStatus {
  enabled: boolean;
  healthy: boolean;
  defaultDagId?: string;
  publicUrl?: string;
  metadatabase?: string;
  scheduler?: string;
  dagCount?: number;
  message?: string;
  error?: string;
}

export interface AirflowDagItem {
  dagId: string;
  description: string;
  isPaused: boolean;
  isActive: boolean;
  schedule: string;
}

export interface AirflowTaskLogItem {
  taskId: string;
  state: string;
  tryNumber: number;
  durationSec: number;
  startDate?: string;
  endDate?: string;
  log?: string;
}

export interface AirflowLogsResp {
  runId: string;
  enabled: boolean;
  state?: string;
  taskInstances: AirflowTaskLogItem[];
  cachedLog?: string;
}

export interface SparkStatus {
  enabled: boolean;
  healthy: boolean;
  url?: string;
  tenantSparkQuota: number;
  maxPoolConcurrency?: number;
  activeSlots?: number;
}

export interface SparkExecResult {
  id: string;
  engine: string;
  channel: string;
  status: string;
  columns: Array<{ name: string; type: string }>;
  rows: unknown[][];
  rowCount: number;
  truncated: boolean;
  durationMs: number;
  authorizedTables?: string[];
}

export interface JobRunItem {
  id: string;
  sourceRunId?: string;
  selectedKeys?: string[];
  effectiveKeys?: string[];
  inheritedKeys?: string[];
  excludedKeys?: string[];
  jobId: string;
  jobName: string;
  tenantId: string;
  triggerType: string;
  triggeredBy: string;
  status: 'QUEUED' | 'RUNNING' | 'SUCCEEDED' | 'FAILED' | 'CANCELLED';
  startedAt: string;
  finishedAt?: string | null;
  durationMs: number;
  taskResults: JobTaskRunResult[];
  canRun: boolean;
  canViewLogs: boolean;
  hasAirflowLogs: boolean;
}

export interface JobQualityObservation {
  taskKey: string;
  ruleKey: string;
  ruleSha256: string;
  attempt: number;
  blocked: boolean;
  recordedAt: string;
  policy?: 'KEEP' | 'DROP' | 'FAIL';
  outcome?: 'PASSED' | 'VIOLATIONS' | 'BLOCKED' | 'UNAVAILABLE';
  inputCount?: string;
  invalidCount?: string;
}

export interface JobQualityRun extends Pick<JobRunItem, 'startedAt' | 'triggerType' | 'status'> {
  runId: string;
  businessDate?: string;
  observations: JobQualityObservation[];
}

export interface JobQualityReport {
  jobId: string;
  tenantId: string;
  canViewCounts: boolean;
  runs: JobQualityRun[];
}

export interface PrepQualityCheck {
  ruleKey: string;
  action: 'KEEP' | 'DROP' | 'FAIL';
  sql: string;
}

export interface PrepQualityResult extends Omit<PrepQualityCheck, 'sql'> {
  checkedRows: string;
  failedRows: string;
}

export interface PrepStep {
  ruleKey?: string;
  action?: PrepQualityCheck['action'];
  op?: '<=' | '<' | '=' | '!=' | '>' | '>=' | 'NOT_NULL';
  otherColumn?: string;
  id?: string;
  type: 'SELECT_COLS' | 'FILTER' | 'DERIVE' | 'AGGREGATE' | 'SORT' | 'LIMIT' | 'QUALITY';
  columns?: string[];
  column?: string;
  operator?: string;
  value?: string;
  alias?: string;
  expression?: string;
  groupBy?: string[];
  metrics?: Array<{ func: string; column: string; alias: string }>;
  direction?: 'ASC' | 'DESC';
  limit?: number;
}

export interface PrepFlowItem {
  canEdit?: boolean;
  canDelete?: boolean;
  id: string;
  tenantId: string;
  name: string;
  description: string;
  owner: string;
  domain: string;
  certified: boolean;
  deprecated: boolean;
  favorite: boolean;
  sourceCid: string;
  sourceEngine: string;
  sourceCatalog: string;
  sourceSchema: string;
  sourceTable: string;
  steps: PrepStep[];
  compiledSql: string;
  createdAt: string;
  updatedAt: string;
}

export interface IngestionPipelineItem {
  canEdit: boolean;
  canDelete: boolean;
  id: string;
  tenantId: string;
  name: string;
  description: string;
  owner: string;
  connectorType: string;
  sourceConfig: Record<string, unknown>;
  targetCid: string;
  targetEngine: string;
  targetCatalog: string;
  targetSchema: string;
  targetTable: string;
  scheduleCron: string;
  status: string;
  lastRunAt?: string | null;
  lastRows: number | null;
  lastMessage: string | null;
  servicePrincipalId?: string | null;
  approvedApprovalId?: string | null;
  approvedPayloadSha256?: string | null;
  createdAt: string;
  updatedAt: string;
}

export const engineeringApi = {
  getProjectMembers: (projectId: string) => projectMembers(projectId),
  replaceProjectMembers: ({ projectId, members, revision }: JobProjectMembers) => projectMembers(projectId, members, revision),
  listJobs: async () => (await lhRequest<{ jobs?: JobItem[] }>('GET', '/ws/api/v1/jobs')).jobs ?? [],
  getJob: (id: string) => lhRequest<JobItem>('GET', `/ws/api/v1/jobs/${enc(id)}`),
  getJobAcl: (id: string) => lhRequest<JobAcl>('GET', `/ws/api/v1/acl/job/${enc(id)}`),
  replaceJobAcl: (id: string, { projectId, entries, revision }: JobAcl) =>
    lhRequest<JobAcl>('PUT', `/ws/api/v1/acl/job/${enc(id)}`, {
      projectId,
      revision,
      entries: entries.map(({ granteeKind, granteeId, permission, actions }) => ({ granteeKind, granteeId, permission, actions })),
    }),
  createJob: (body: Record<string, unknown>) => lhRequest<JobItem>('POST', '/ws/api/v1/jobs', body),
  bindExternalAirflowDag: (body: { dagId: string; name?: string; description?: string; projectId?: string }) =>
    lhRequest<JobItem>('POST', '/ws/api/v1/jobs/bind-airflow-dag', body),
  syncExternalAirflowDag: (id: string) =>
    lhRequest<JobItem & { syncedRuns?: number }>('POST', `/ws/api/v1/jobs/${enc(id)}/sync-external-dag`, {}),
  pauseJob: (id: string, paused: boolean) =>
    lhRequest<{ jobId: string; dagId: string; isPaused: boolean; enabled: boolean; updatedAt?: string }>(
      'POST', `/ws/api/v1/jobs/${enc(id)}/pause`, { paused },
    ),
  updateJob: (id: string, body: Record<string, unknown>) => lhRequest<JobItem>('PUT', `/ws/api/v1/jobs/${enc(id)}`, body),
  deleteJob: (id: string) => lhRequest<void>('DELETE', `/ws/api/v1/jobs/${enc(id)}`),
  cloneJob: (id: string, name?: string) => lhRequest<JobItem>('POST', `/ws/api/v1/jobs/${enc(id)}/clone`, name ? { name } : {}),
  exportJobCode: (id: string, format: 'yaml' | 'json' | 'airflow' = 'yaml') =>
    lhRequest<{ format: string; filename: string; code: string }>('GET', `/ws/api/v1/jobs/${enc(id)}/code?format=${enc(format)}`),
  testJobNotification: (id: string) =>
    lhRequest<{ delivered: boolean; httpStatus: number; targetHost: string; event: string }>(
      'POST', `/ws/api/v1/jobs/${enc(id)}/test-notification`, {},
    ),
  listUnifiedPipelines: async () =>
    (await lhRequest<{ pipelines?: UnifiedPipelineItem[] }>('GET', '/ws/api/v1/pipelines')).pipelines ?? [],
  runJob: (id: string, triggerType = 'MANUAL', businessDate?: string, parameters?: Record<string, string>) =>
    lhRequest<JobRunItem>('POST', `/ws/api/v1/jobs/${enc(id)}/run`, {
      triggerType,
      businessDate,
      parameters: parameters && Object.keys(parameters).length > 0 ? parameters : undefined,
    }),
  previewBackfill: (id: string, body: BackfillRange) =>
    lhRequest<BackfillBatch>('POST', `/ws/api/v1/jobs/${enc(id)}/backfills/preview`, body),
  submitBackfill: (id: string, body: BackfillSubmission) =>
    lhRequest<BackfillBatch>('POST', `/ws/api/v1/jobs/${enc(id)}/backfills`, body),
  previewNativeBackfill: (id: string, body: NativeBackfillRequest) =>
    lhRequest<NativeBackfillBatch>('POST', `/ws/api/v1/jobs/${enc(id)}/backfills/preview`, body),
  submitNativeBackfill: (id: string, body: NativeBackfillRequest) =>
    lhRequest<NativeBackfillBatch>('POST', `/ws/api/v1/jobs/${enc(id)}/backfills`, body),
  listBackfills: async (id: string) =>
    (await lhRequest<{ batches: BackfillBatch[] }>('GET', `/ws/api/v1/jobs/${enc(id)}/backfills`)).batches,
  listAllBackfills: async (id: string) =>
    (await lhRequest<{ batches: NativeBackfillBatch[] }>('GET', `/ws/api/v1/jobs/${enc(id)}/backfills`)).batches ?? [],
  controlBackfill: (jobId: string, backfillId: string | number, action: 'pause' | 'unpause' | 'cancel') =>
    lhRequest<NativeBackfillBatch>('POST', `/ws/api/v1/jobs/${enc(jobId)}/backfills/${enc(String(backfillId))}/control`, { action }),
  getJobQuality: (id: string, limit: 10 | 30 | 100 = 30) =>
    lhRequest<JobQualityReport>('GET', `/ws/api/v1/jobs/${enc(id)}/quality?limit=${limit}`),
  listRuns: async (jobId?: string, limit = 100) => {
    const qs = jobId ? `?jobId=${enc(jobId)}&limit=${limit}` : `?limit=${limit}`;
    return (await lhRequest<{ runs?: JobRunItem[] }>('GET', `/ws/api/v1/runs${qs}`)).runs ?? [];
  },
  getRun: (id: string) => lhRequest<JobRunItem>('GET', `/ws/api/v1/runs/${enc(id)}`),
  getRunTimeline: (id: string) =>
    lhRequest<{ runId?: string; tasks: JobTaskRunResult[] }>('GET', `/ws/api/v1/runs/${enc(id)}/timeline`),
  previewRunRepair: (id: string, selectedKeys: string[]) =>
    lhRequest<RepairImpact>('POST', `/ws/api/v1/runs/${enc(id)}/repair-preview`, { selectedKeys }),
  submitRunRepair: (id: string, { selectedKeys, effectiveKeys, requestKey, previewSha256 }: RepairRequest) =>
    lhRequest<RepairReceipt>('POST', `/ws/api/v1/runs/${enc(id)}/repair`,
      { selectedKeys, effectiveKeys, requestKey, previewSha256 }),
  getRunAirflowLogs: (runId: string) => lhRequest<AirflowLogsResp>('GET', `/ws/api/v1/runs/${enc(runId)}/airflow-logs`),
  airflowStatus: () => lhRequest<AirflowStatus>('GET', '/ws/api/v1/airflow/status'),
  listAirflowDags: async () => (await lhRequest<{ dags?: AirflowDagItem[] }>('GET', '/ws/api/v1/airflow/dags')).dags ?? [],
  listExternalAirflowDags: async (search = '', limit = 100) => {
    const qs = `?search=${enc(search)}&limit=${limit}`;
    return (await lhRequest<{ dags?: ExternalAirflowDagItem[] }>('GET', `/ws/api/v1/airflow/external-dags${qs}`)).dags ?? [];
  },
  pauseAirflowDag: (dagId: string, paused: boolean) =>
    lhRequest<{ dagId: string; isPaused: boolean }>('POST', `/ws/api/v1/airflow/dags/${enc(dagId)}/pause`, { paused }),
  sparkStatus: () => lhRequest<SparkStatus>('GET', '/ws/api/v1/spark/status'),
  executeSparkSql: (body: { sql: string; schema?: string; readOnly?: boolean; limit?: number }) =>
    lhRequest<SparkExecResult>('POST', '/ws/api/v1/spark/execute', body),

  listPrepFlows: async () => (await lhRequest<{ flows?: PrepFlowItem[] }>('GET', '/ws/api/v1/prep-flows')).flows ?? [],
  createPrepFlow: (body: Record<string, unknown>) => lhRequest<PrepFlowItem>('POST', '/ws/api/v1/prep-flows', body),
  updatePrepFlow: (id: string, body: Record<string, unknown>) => lhRequest<PrepFlowItem>('PUT', `/ws/api/v1/prep-flows/${enc(id)}`, body),
  deletePrepFlow: (id: string) => lhRequest<void>('DELETE', `/ws/api/v1/prep-flows/${enc(id)}`),
  compilePrepFlow: (body: Record<string, unknown>) => lhRequest<{ compiledSql: string; purpose?: 'PREVIEW' | 'JOB'; qualityChecks?: PrepQualityCheck[] }>('POST', '/ws/api/v1/prep-flows/compile', body),
  previewPrepFlow: (body: Record<string, unknown>) =>
    lhRequest<{ compiledSql: string; execution: Record<string, unknown>; qualityResults?: PrepQualityResult[] }>('POST', '/ws/api/v1/prep-flows/preview', body),

  listIngestionPipelines: async () =>
    (await lhRequest<{ pipelines?: IngestionPipelineItem[] }>('GET', '/ws/api/v1/ingestion/pipelines')).pipelines ?? [],
  createIngestionPipeline: (body: Record<string, unknown>) =>
    lhRequest<IngestionPipelineItem>('POST', '/ws/api/v1/ingestion/pipelines', body),
  probeIngestionPipeline: (id: string) =>
    lhRequest<IngestionPipelineItem>('POST', `/ws/api/v1/ingestion/pipelines/${enc(id)}/probe`, {}),
  triggerIngestionPipeline: (id: string) =>
    lhRequest<Record<string, unknown>>('POST', `/ws/api/v1/ingestion/pipelines/${enc(id)}/trigger`, {}),
  syncIngestionPipelineStatus: (id: string) =>
    lhRequest<IngestionPipelineItem>('POST', `/ws/api/v1/ingestion/pipelines/${enc(id)}/sync-status`, {}),
  exportPipelineCode: (id: string, format: 'airflow' | 'yaml' | 'json' = 'airflow') =>
    lhRequest<{ format: string; filename: string; code: string }>(
      'GET', `/ws/api/v1/ingestion/pipelines/${enc(id)}/code?format=${enc(format)}`,
    ),
  deleteIngestionPipeline: (id: string) => lhRequest<void>('DELETE', `/ws/api/v1/ingestion/pipelines/${enc(id)}`),
};
