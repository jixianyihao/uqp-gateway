import { enc, lhRequest, type CompactQueryResult } from './http';

export interface NotebookCell {
  id: string;
  notebookId?: string;
  position: number;
  cellType: 'SQL' | 'MARKDOWN';
  title: string;
  content: string;
  cid?: string | null;
  engine?: string | null;
  catalog?: string;
  schema?: string;
  readOnly: boolean;
  lastStatus?: string | null;
  lastDurationMs?: number | null;
  lastRowCount?: number | null;
  lastResult?: CompactQueryResult | null;
  lastError?: { code?: string; message?: string } | null;
}

interface AnalyticsAccess {
  canEdit: boolean;
  canDelete: boolean;
}

export interface NotebookItem extends AnalyticsAccess {
  id: string;
  tenantId: string;
  name: string;
  description: string;
  defaultCid?: string | null;
  defaultEngine: string;
  defaultCatalog: string;
  defaultSchema: string;
  owner: string;
  tags: string[];
  cellCount?: number;
  cells?: NotebookCell[];
  createdAt: string;
  updatedAt: string;
}

export type WidgetType = 'KPI' | 'BAR' | 'LINE' | 'AREA' | 'PIE' | 'SCATTER' | 'TABLE' | 'TEXT';

export interface DashboardWidget {
  id: string;
  dashboardId: string;
  title: string;
  widgetType: WidgetType;
  position: number;
  colSpan: number;
  queryId?: string | null;
  sql: string;
  cid?: string | null;
  engine: string;
  catalog: string;
  schema: string;
  config: Record<string, unknown>;
  markdown: string;
  lastResult?: CompactQueryResult | null;
  lastError?: string | null;
  lastRefreshedAt?: string | null;
}

export interface DashboardItem extends AnalyticsAccess {
  id: string;
  tenantId: string;
  name: string;
  description: string;
  owner: string;
  domain: string;
  certified: boolean;
  deprecated: boolean;
  favorite: boolean;
  published: boolean;
  refreshCron: string;
  tags: string[];
  widgetCount?: number;
  widgets?: DashboardWidget[];
  createdAt: string;
  updatedAt: string;
}

export interface AlertItem extends AnalyticsAccess {
  id: string;
  tenantId: string;
  name: string;
  description: string;
  owner: string;
  queryId?: string | null;
  sql: string;
  cid: string;
  engine: string;
  catalog: string;
  schema: string;
  valueColumn: string;
  operator: 'GT' | 'GTE' | 'LT' | 'LTE' | 'EQ' | 'NEQ' | 'ROW_COUNT_GT';
  threshold: number;
  severity: 'INFO' | 'WARNING' | 'CRITICAL';
  scheduleCron: string;
  webhookUrl: string;
  enabled: boolean;
  favorite: boolean;
  state: 'UNKNOWN' | 'OK' | 'TRIGGERED' | 'ERROR';
  lastValue?: string | null;
  lastCheckedAt?: string | null;
  lastTriggeredAt?: string | null;
  createdAt: string;
  updatedAt: string;
}

export interface AlertEventItem {
  id: number;
  alertId: string;
  triggeredBy: string;
  state: string;
  webhookStatus?: string | null;
  durationMs: number;
  createdAt: string;
}

export interface GenieContext {
  table?: string;
  metric?: 'count';
  dateColumn?: string;
  from?: string;
  to?: string;
  groupBy?: string[];
}

export interface GenieAnalysis {
  context: GenieContext;
  formula?: string;
  valueColumn?: string;
  choices?: Array<{ label: string; question: string }>;
  queryId?: string;
}

export interface GenieMessageItem {
  analysis?: GenieAnalysis;
  queryFingerprint?: string;
  id: string;
  spaceId: string;
  account: string;
  question: string;
  answerText: string;
  generatedSql: string;
  engineMode: string;
  status: string;
  result?: CompactQueryResult | null;
  errorMessage?: string | null;
  durationMs: number;
  createdAt: string;
}

export interface GenieQueryRequest {
  expectedAccount: string;
  expectedTenantId: string;
  question: string;
  context?: GenieContext;
  name: string;
  queryFingerprint: string;
  requestKey: string;
}

export interface GenieQueryReceipt {
  id: string;
  name: string;
  owner: string;
  created: boolean;
}

export interface GenieSpaceItem extends AnalyticsAccess {
  id: string;
  tenantId: string;
  name: string;
  description: string;
  owner: string;
  domain: string;
  certified: boolean;
  deprecated: boolean;
  favorite: boolean;
  tags: string[];
  cid: string;
  engine: string;
  catalog: string;
  schema: string;
  tables: string[];
  instructions: string;
  sampleQuestions: string[];
  aiEndpointId?: string | null;
  messageCount?: number;
  messages?: GenieMessageItem[];
  createdAt: string;
  updatedAt: string;
}

export interface JupyterKernelInfo {
  id: string;
  name: string;
  executionState: string;
  lastActivity?: string;
}

export interface JupyterFileInfo {
  name: string;
  path: string;
  type: string;
  lastModified?: string;
}

export interface JupyterStatus {
  enabled: boolean;
  healthy: boolean;
  mode?: string;
  tenant?: string;
  account?: string;
  state: string;
  userProvisioned?: boolean;
  publicUrl?: string;
  connections?: number;
  started?: string;
  kernels?: JupyterKernelInfo[];
  files?: JupyterFileInfo[];
  error?: string;
}

export interface JupyterExecResult {
  kernelId: string;
  status: 'SUCCEEDED' | 'FAILED';
  stdout: string;
  stderr: string;
  results: string[];
  error?: string | null;
  durationMs: number;
}

export const analyticsApi = {
  listNotebooks: async () => (await lhRequest<{ notebooks?: NotebookItem[] }>('GET', '/ws/api/v1/notebooks')).notebooks ?? [],
  getNotebook: (id: string) => lhRequest<NotebookItem>('GET', `/ws/api/v1/notebooks/${enc(id)}`),
  createNotebook: (body: Record<string, unknown>) => lhRequest<NotebookItem>('POST', '/ws/api/v1/notebooks', body),
  updateNotebook: (id: string, body: Record<string, unknown>) => lhRequest<NotebookItem>('PUT', `/ws/api/v1/notebooks/${enc(id)}`, body),
  deleteNotebook: (id: string) => lhRequest<void>('DELETE', `/ws/api/v1/notebooks/${enc(id)}`),
  runNotebookCell: (notebookId: string, cellId: string, body: Record<string, unknown> = {}) =>
    lhRequest<{ notebook: NotebookItem; execution: Record<string, unknown> }>(
      'POST',
      `/ws/api/v1/notebooks/${enc(notebookId)}/cells/${enc(cellId)}/run`,
      body,
    ),

  jupyterStatus: () => lhRequest<JupyterStatus>('GET', '/ws/api/v1/jupyter/status'),
  jupyterStart: () => lhRequest<JupyterStatus>('POST', '/ws/api/v1/jupyter/start', {}),
  jupyterStop: (kernelId?: string) => lhRequest<JupyterStatus>('POST', '/ws/api/v1/jupyter/stop', kernelId ? { kernelId } : {}),
  jupyterExecute: (code: string, kernelId?: string) =>
    lhRequest<JupyterExecResult>('POST', '/ws/api/v1/jupyter/execute', { code, ...(kernelId ? { kernelId } : {}) }),
  jupyterFiles: async (path = '') =>
    (await lhRequest<{ files?: JupyterFileInfo[] }>('GET', `/ws/api/v1/jupyter/files${path ? `?path=${enc(path)}` : ''}`)).files ?? [],

  listDashboards: async () => (await lhRequest<{ dashboards?: DashboardItem[] }>('GET', '/ws/api/v1/dashboards')).dashboards ?? [],
  getDashboard: (id: string) => lhRequest<DashboardItem>('GET', `/ws/api/v1/dashboards/${enc(id)}`),
  createDashboard: (body: Record<string, unknown>) => lhRequest<DashboardItem>('POST', '/ws/api/v1/dashboards', body),
  updateDashboard: (id: string, body: Record<string, unknown>) => lhRequest<DashboardItem>('PUT', `/ws/api/v1/dashboards/${enc(id)}`, body),
  deleteDashboard: (id: string) => lhRequest<void>('DELETE', `/ws/api/v1/dashboards/${enc(id)}`),
  addDashboardWidget: (dashboardId: string, body: Record<string, unknown>) =>
    lhRequest<DashboardItem>('POST', `/ws/api/v1/dashboards/${enc(dashboardId)}/widgets`, body),
  deleteDashboardWidget: (dashboardId: string, wid: string) =>
    lhRequest<void>('DELETE', `/ws/api/v1/dashboards/${enc(dashboardId)}/widgets/${enc(wid)}`),
  refreshDashboardWidget: (dashboardId: string, wid: string) =>
    lhRequest<DashboardItem>('POST', `/ws/api/v1/dashboards/${enc(dashboardId)}/widgets/${enc(wid)}/run`, {}),
  refreshDashboard: (dashboardId: string) =>
    lhRequest<DashboardItem>('POST', `/ws/api/v1/dashboards/${enc(dashboardId)}/refresh`, {}),

  listAlerts: async () => (await lhRequest<{ alerts?: AlertItem[] }>('GET', '/ws/api/v1/alerts')).alerts ?? [],
  createAlert: (body: Record<string, unknown>) => lhRequest<AlertItem>('POST', '/ws/api/v1/alerts', body),
  updateAlert: (id: string, body: Record<string, unknown>) => lhRequest<AlertItem>('PUT', `/ws/api/v1/alerts/${enc(id)}`, body),
  deleteAlert: (id: string) => lhRequest<void>('DELETE', `/ws/api/v1/alerts/${enc(id)}`),
  evaluateAlert: (id: string) =>
    lhRequest<{ alert: AlertItem; state: AlertItem['state']; observedValue: string; message: string }>(
      'POST',
      `/ws/api/v1/alerts/${enc(id)}/evaluate`,
      {},
    ),
  listAllAlertEvents: async (limit = 100) =>
    (await lhRequest<{ events?: AlertEventItem[] }>('GET', `/ws/api/v1/alerts/events?limit=${limit}`)).events ?? [],

  listGenieSpaces: async () => (await lhRequest<{ spaces?: GenieSpaceItem[] }>('GET', '/ws/api/v1/genie/spaces')).spaces ?? [],
  getGenieSpace: (id: string) => lhRequest<GenieSpaceItem>('GET', `/ws/api/v1/genie/spaces/${enc(id)}`),
  createGenieSpace: (body: Record<string, unknown>) => lhRequest<GenieSpaceItem>('POST', '/ws/api/v1/genie/spaces', body),
  updateGenieSpace: (id: string, body: Record<string, unknown>) => lhRequest<GenieSpaceItem>('PUT', `/ws/api/v1/genie/spaces/${enc(id)}`, body),
  deleteGenieSpace: (id: string) => lhRequest<void>('DELETE', `/ws/api/v1/genie/spaces/${enc(id)}`),
  benchmarkGenie: (spaceId: string, question: string, context: GenieContext | undefined,
    expectedAccount: string, expectedTenantId: string) =>
    lhRequest<GenieMessageItem>('POST', `/ws/api/v1/genie/spaces/${enc(spaceId)}/benchmark`,
      { question, context, expectedAccount, expectedTenantId }),
  askGenie: (spaceId: string, question: string, context?: GenieContext) =>
    lhRequest<GenieMessageItem>('POST', `/ws/api/v1/genie/spaces/${enc(spaceId)}/ask`, { question, context }),
  saveGenieQuery: (spaceId: string, { expectedAccount, expectedTenantId, question, context, name,
    queryFingerprint, requestKey }: GenieQueryRequest) =>
    lhRequest<GenieQueryReceipt>('POST', `/ws/api/v1/genie/spaces/${enc(spaceId)}/queries`,
      { expectedAccount, expectedTenantId, question, context, name, queryFingerprint, requestKey }),
};
