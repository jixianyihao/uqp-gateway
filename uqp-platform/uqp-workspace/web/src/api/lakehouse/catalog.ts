import { enc, lhRequest } from './http';

export type CatalogObjectKind = 'CATALOG' | 'SCHEMA' | 'TABLE' | 'COLUMN';
export type CatalogCertification = 'NONE' | 'CERTIFIED' | 'DEPRECATED';

export interface CatalogAnnotation {
  cid: string;
  objectKind: CatalogObjectKind;
  objectFqn: string;
  comment: string;
  tags: Record<string, string>;
  certification: CatalogCertification;
  updatedBy?: string;
  updatedAt?: string;
}

export interface TableDetailsPayload {
  cid: string;
  engine: string;
  catalog: string;
  schema: string;
  table: string;
  fqn: string;
  tableType: string;
  format: string;
  iceberg: boolean;
  storageLocation: string;
  ddl: string;
  ddlError?: string;
  permissionName: string;
  propertyGroups: Record<string, Record<string, string>>;
  properties: Record<string, string>;
}

export interface TablePermissionGrant {
  principal: string;
  principalType: string;
  privilege: string;
  object: string;
  matched: boolean;
}

export interface TablePermissionsPayload {
  cid: string;
  fqn: string;
  permissionName: string;
  account: string;
  canRead: boolean;
  canWrite: boolean;
  readReason?: string;
  writeReason?: string;
  authzConfigured: boolean;
  userRoles: string[];
  grants: TablePermissionGrant[];
  note?: string;
}

export interface TableHistoryEvent {
  id: string;
  source: 'ICEBERG_SNAPSHOT' | 'GOVERNANCE_APPROVAL';
  version: string;
  parentVersion?: string | null;
  timestamp: string;
  operation: string;
  user: string;
  approver?: string | null;
  title?: string;
  status?: string;
  riskLevel?: string;
  targetSummary?: string;
  sql?: string;
  timeTravelSql?: string;
  metrics?: Record<string, unknown>;
}

export interface TableHistoryPayload {
  cid: string;
  fqn: string;
  snapshotsSupported: boolean;
  snapshotCount: number;
  governanceCount: number;
  snapshotsHint?: string;
  events: TableHistoryEvent[];
}

export interface LineageItem {
  id: string;
  nodeId: string;
  name: string;
  direction: 'UPSTREAM' | 'DOWNSTREAM';
  assetType: 'TABLE' | 'JOB' | 'PIPELINE' | 'QUERY' | 'NOTEBOOK' | 'DASHBOARD' | 'EXTERNAL';
  owner?: string;
  lastActivity?: string;
  path?: string;
  systemType?: string;
  entityType?: string;
  url?: string;
  description?: string;
  removable?: boolean;
}

export interface LineageNode {
  id: string;
  label: string;
  fqn: string;
  assetType: string;
  direction: 'UPSTREAM' | 'CENTER' | 'DOWNSTREAM';
}

export interface LineageEdge {
  from: string;
  to: string;
  label: string;
}

export interface TableLineagePayload {
  cid: string;
  fqn: string;
  items: LineageItem[];
  nodes: LineageNode[];
  edges: LineageEdge[];
  impact: {
    upstreamCount: number;
    downstreamCount: number;
    downstreamTables: number;
    downstreamJobs: number;
    downstreamDashboards: number;
    downstreamQueries: number;
  };
}

export interface TableInsightsPayload {
  cid: string;
  fqn: string;
  totalQueries30d: number;
  dailyUsage: Array<{ date: string; count: number }>;
  frequentUsers: Array<{ account: string; queryCount: number; lastRunAt: string }>;
  frequentDashboards: Array<{ id: string; name: string; owner: string; updatedAt: string }>;
  frequentNotebooks: Array<{ id: string; name: string; owner: string; updatedAt: string }>;
  frequentJoinedTables: Array<{ tableFqn: string; name: string; joinCount: number }>;
  frequentQueries: Array<{
    queryId?: string | null;
    name: string;
    sql: string;
    runCount: number;
    avgDurationMs: number;
    lastRunAt: string;
    lastAccount: string;
  }>;
}

export interface TableQualityObservation {
  runId: string;
  jobId: string;
  jobName: string;
  taskKey: string;
  ruleKey: string;
  policy: string;
  outcome: string;
  inputCount: number | null;
  invalidCount: number | null;
  recordedAt: string;
}

export interface TableQualityPayload {
  cid: string;
  fqn: string;
  totalObservations: number;
  passedCount: number;
  violationsCount: number;
  blockedCount: number;
  passRate: number;
  linkedFlows: Array<{ id: string; name: string; owner: string; updatedAt: string }>;
  observations: TableQualityObservation[];
}

export interface ColumnProfilePayload {
  column: string;
  totalRows: number;
  nonNullRows: number;
  nullRows: number;
  nonNullPct: number;
  nullPct: number;
  distinctCount: number | null;
  minValue: string | null;
  maxValue: string | null;
  avgLength: number | null;
  maxLength: number | null;
  profiledAt: string;
}

export const catalogApi = {
  listAnnotations: async (cid = '', prefix = ''): Promise<CatalogAnnotation[]> => {
    const qs = new URLSearchParams();
    if (cid) qs.set('cid', cid);
    if (prefix) qs.set('prefix', prefix);
    const res = await lhRequest<{ annotations?: CatalogAnnotation[] }>(
      'GET',
      `/ws/api/v1/catalogs/annotations${qs.toString() ? `?${qs.toString()}` : ''}`,
    );
    return res.annotations ?? [];
  },

  upsertAnnotation: (body: {
    cid: string;
    objectKind: CatalogObjectKind;
    objectFqn: string;
    comment: string;
    tags: Record<string, string>;
    certification: CatalogCertification;
  }) => lhRequest<CatalogAnnotation>('PUT', '/ws/api/v1/catalogs/annotations', body),

  tableDetails: (cid: string, engine: string, catalog: string, schema: string, table: string) =>
    lhRequest<TableDetailsPayload>(
      'GET',
      `/ws/api/v1/catalogs/${enc(cid)}/table-details?engine=${enc(engine)}&catalog=${enc(catalog)}&schema=${enc(schema)}&table=${enc(table)}`,
    ),

  tablePermissions: (cid: string, engine: string, catalog: string, schema: string, table: string) =>
    lhRequest<TablePermissionsPayload>(
      'GET',
      `/ws/api/v1/catalogs/${enc(cid)}/table-permissions?engine=${enc(engine)}&catalog=${enc(catalog)}&schema=${enc(schema)}&table=${enc(table)}`,
    ),

  tableHistory: (cid: string, engine: string, catalog: string, schema: string, table: string) =>
    lhRequest<TableHistoryPayload>(
      'GET',
      `/ws/api/v1/catalogs/${enc(cid)}/table-history?engine=${enc(engine)}&catalog=${enc(catalog)}&schema=${enc(schema)}&table=${enc(table)}`,
    ),

  tableLineage: (cid: string, catalog: string, schema: string, table: string) =>
    lhRequest<TableLineagePayload>(
      'GET',
      `/ws/api/v1/catalogs/${enc(cid)}/table-lineage?catalog=${enc(catalog)}&schema=${enc(schema)}&table=${enc(table)}`,
    ),

  addExternalLineage: (
    cid: string,
    body: {
      tableFqn: string;
      direction: 'UPSTREAM' | 'DOWNSTREAM';
      name: string;
      systemType: string;
      entityType: string;
      url?: string;
      description?: string;
    },
  ) => lhRequest<Record<string, unknown>>('POST', `/ws/api/v1/catalogs/${enc(cid)}/external-lineage`, body),

  deleteExternalLineage: (id: string) =>
    lhRequest<void>('DELETE', `/ws/api/v1/catalogs/external-lineage/${enc(id)}`),

  tableInsights: (cid: string, catalog: string, schema: string, table: string) =>
    lhRequest<TableInsightsPayload>(
      'GET',
      `/ws/api/v1/catalogs/${enc(cid)}/table-insights?catalog=${enc(catalog)}&schema=${enc(schema)}&table=${enc(table)}`,
    ),

  tableQuality: (cid: string, catalog: string, schema: string, table: string) =>
    lhRequest<TableQualityPayload>(
      'GET',
      `/ws/api/v1/catalogs/${enc(cid)}/table-quality?catalog=${enc(catalog)}&schema=${enc(schema)}&table=${enc(table)}`,
    ),

  columnProfile: (cid: string, body: { engine: string; catalog: string; schema: string; table: string; column: string }) =>
    lhRequest<ColumnProfilePayload>('POST', `/ws/api/v1/catalogs/${enc(cid)}/column-profile`, body),
};
