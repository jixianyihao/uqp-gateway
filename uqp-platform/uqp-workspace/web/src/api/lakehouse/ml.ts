import { enc, lhRequest } from './http';

export interface MlRunItem {
  id: string;
  experimentId: string;
  runName: string;
  owner: string;
  status: string;
  params: Record<string, unknown>;
  metrics: Record<string, number>;
  tags: Record<string, string>;
  artifactUri: string;
  durationMs: number;
  startedAt: string;
  finishedAt?: string | null;
}

export interface MlExperimentItem {
  id: string;
  tenantId: string;
  name: string;
  expType: 'ML' | 'AGENT' | 'FORECASTING';
  description: string;
  artifactLocation: string;
  owner: string;
  favorite: boolean;
  tags: Record<string, string>;
  runCount?: number;
  runs?: MlRunItem[];
  createdAt: string;
  updatedAt: string;
}

export interface FeatureTableItem {
  canEdit: boolean;
  canDelete: boolean;
  id: string;
  tenantId: string;
  name: string;
  description: string;
  owner: string;
  cid: string;
  engine: string;
  catalog: string;
  schema: string;
  tableName: string;
  primaryKeys: string[];
  timestampCol: string;
  features: string[];
  onlineStore: string;
  comment: string;
  tags: string[];
  lastProfile?: {
    totalRows: number;
    columnCount: number;
    sampleSize: number;
    columnStats: Array<{ name: string; type: string; sampleCompletenessPct: number; sampleDistinctCount: number }>;
    sampleRows: unknown[][];
  } | null;
  lastProfiledAt?: string | null;
  createdAt: string;
  updatedAt: string;
}

export interface ModelVersionItem {
  id: string;
  modelId: string;
  versionNum: number;
  stage: 'DEVELOPMENT' | 'STAGING' | 'PRODUCTION' | 'ARCHIVED';
  sourceRunId?: string | null;
  artifactUri: string;
  metrics: Record<string, number>;
  description: string;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface RegisteredModelItem {
  id: string;
  tenantId: string;
  name: string;
  description: string;
  owner: string;
  domain: string;
  certified: boolean;
  deprecated: boolean;
  favorite: boolean;
  registryScope: 'CATALOG' | 'WORKSPACE';
  aliases: string[];
  framework: string;
  tags: string[];
  latestVersion: number;
  versions?: ModelVersionItem[];
  createdAt: string;
  updatedAt: string;
}

export interface ServingEndpointItem {
  id: string;
  tenantId: string;
  name: string;
  description: string;
  owner: string;
  modelId?: string | null;
  modelName: string;
  modelVersion?: number | null;
  targetUrl: string;
  trafficPct: number;
  hasAuthHeader: boolean;
  status: string;
  requestCount: number;
  avgLatencyMs: number;
  lastInvokedAt?: string | null;
  createdAt: string;
  updatedAt: string;
}

export interface ServingLogItem {
  id: number;
  endpointId: string;
  account: string;
  statusCode: number;
  latencyMs: number;
  requestPreview: string;
  responsePreview: string;
  errorMessage?: string | null;
  createdAt: string;
}

export const mlApi = {
  listExperiments: async () => (await lhRequest<{ experiments?: MlExperimentItem[] }>('GET', '/ws/api/v1/experiments')).experiments ?? [],
  getExperiment: (id: string) => lhRequest<MlExperimentItem>('GET', `/ws/api/v1/experiments/${enc(id)}`),
  createExperiment: (body: Record<string, unknown>) => lhRequest<MlExperimentItem>('POST', '/ws/api/v1/experiments', body),
  updateExperiment: (id: string, body: Record<string, unknown>) => lhRequest<MlExperimentItem>('PUT', `/ws/api/v1/experiments/${enc(id)}`, body),
  deleteExperiment: (id: string) => lhRequest<void>('DELETE', `/ws/api/v1/experiments/${enc(id)}`),
  logMlRun: (experimentId: string, body: Record<string, unknown>) =>
    lhRequest<MlExperimentItem>('POST', `/ws/api/v1/experiments/${enc(experimentId)}/runs`, body),

  listFeatures: async () => (await lhRequest<{ features?: FeatureTableItem[] }>('GET', '/ws/api/v1/features')).features ?? [],
  createFeature: (body: Record<string, unknown>) => lhRequest<FeatureTableItem>('POST', '/ws/api/v1/features', body),
  updateFeature: (id: string, body: Record<string, unknown>) => lhRequest<FeatureTableItem>('PUT', `/ws/api/v1/features/${enc(id)}`, body),
  deleteFeature: (id: string) => lhRequest<void>('DELETE', `/ws/api/v1/features/${enc(id)}`),
  profileFeature: (id: string) => lhRequest<FeatureTableItem>('POST', `/ws/api/v1/features/${enc(id)}/profile`, {}),

  listModels: async () => (await lhRequest<{ models?: RegisteredModelItem[] }>('GET', '/ws/api/v1/models')).models ?? [],
  getModel: (id: string) => lhRequest<RegisteredModelItem>('GET', `/ws/api/v1/models/${enc(id)}`),
  createModel: (body: Record<string, unknown>) => lhRequest<RegisteredModelItem>('POST', '/ws/api/v1/models', body),
  updateModel: (id: string, body: Record<string, unknown>) => lhRequest<RegisteredModelItem>('PUT', `/ws/api/v1/models/${enc(id)}`, body),
  deleteModel: (id: string) => lhRequest<void>('DELETE', `/ws/api/v1/models/${enc(id)}`),
  addModelVersion: (id: string, body: Record<string, unknown>) =>
    lhRequest<RegisteredModelItem>('POST', `/ws/api/v1/models/${enc(id)}/versions`, body),
  transitionModelStage: (id: string, vid: string, stage: string) =>
    lhRequest<RegisteredModelItem>('PUT', `/ws/api/v1/models/${enc(id)}/versions/${enc(vid)}/stage`, { stage }),

  listServingEndpoints: async () =>
    (await lhRequest<{ endpoints?: ServingEndpointItem[] }>('GET', '/ws/api/v1/serving/endpoints')).endpoints ?? [],
  createServingEndpoint: (body: Record<string, unknown>) => lhRequest<ServingEndpointItem>('POST', '/ws/api/v1/serving/endpoints', body),
  deleteServingEndpoint: (id: string) => lhRequest<void>('DELETE', `/ws/api/v1/serving/endpoints/${enc(id)}`),
  invokeServingEndpoint: (id: string, payload: Record<string, unknown>) =>
    lhRequest<{ statusCode: number; latencyMs: number; responseBody: string; error?: string; endpoint: ServingEndpointItem }>(
      'POST',
      `/ws/api/v1/serving/endpoints/${enc(id)}/invoke`,
      { payload },
    ),
  listServingLogs: async (id: string, limit = 50) =>
    (await lhRequest<{ logs?: ServingLogItem[] }>('GET', `/ws/api/v1/serving/endpoints/${enc(id)}/logs?limit=${limit}`)).logs ?? [],
};
