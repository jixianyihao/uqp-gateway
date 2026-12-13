import { enc, lhRequest } from './http';

export interface AiEndpointItem {
  id: string;
  tenantId: string;
  name: string;
  provider: string;
  taskType: string;
  baseUrl: string;
  modelName: string;
  hasApiKey: boolean;
  apiKeyHint: string;
  rateLimitRpm: number;
  enabled: boolean;
  owner: string;
  lastProbeStatus?: string | null;
  lastProbeMs?: number | null;
  lastProbeAt?: string | null;
  tokens7d: number;
  calls7d: number;
  createdAt: string;
  updatedAt: string;
}

export interface AiUsageItem {
  id: number;
  endpointId: string;
  endpointName: string;
  account: string;
  source: string;
  statusCode: number;
  promptTokens: number;
  completionTokens: number;
  latencyMs: number;
  errorMessage?: string | null;
  createdAt: string;
}

export interface PlaygroundMessage {
  role: 'user' | 'assistant';
  content: string;
  latencyMs?: number;
  tokens?: number;
}

export interface PlaygroundSessionItem {
  id: string;
  title: string;
  endpointId?: string | null;
  systemPrompt: string;
  temperature: number;
  maxTokens: number;
  messages: PlaygroundMessage[];
  createdAt: string;
  updatedAt: string;
}

export interface AgentItem {
  id: string;
  tenantId: string;
  name: string;
  description: string;
  owner: string;
  endpointId?: string | null;
  systemPrompt: string;
  tools: string[];
  defaultCid: string;
  defaultEngine: string;
  defaultCatalog: string;
  status: string;
  runCount: number;
  lastRunAt?: string | null;
  createdAt: string;
  updatedAt: string;
}

export const aiApi = {
  listAiEndpoints: async () => (await lhRequest<{ endpoints?: AiEndpointItem[] }>('GET', '/ws/api/v1/ai/endpoints')).endpoints ?? [],
  createAiEndpoint: (body: Record<string, unknown>) => lhRequest<AiEndpointItem>('POST', '/ws/api/v1/ai/endpoints', body),
  updateAiEndpoint: (id: string, body: Record<string, unknown>) => lhRequest<AiEndpointItem>('PUT', `/ws/api/v1/ai/endpoints/${enc(id)}`, body),
  deleteAiEndpoint: (id: string) => lhRequest<void>('DELETE', `/ws/api/v1/ai/endpoints/${enc(id)}`),
  probeAiEndpoint: (id: string) =>
    lhRequest<{ status: string; httpStatus: number; latencyMs: number; message: string }>('POST', `/ws/api/v1/ai/endpoints/${enc(id)}/probe`, {}),
  aiChat: (body: {
    endpointId?: string;
    source?: string;
    systemPrompt?: string;
    messages: Array<{ role: string; content: string }>;
    temperature?: number;
    maxTokens?: number;
  }) =>
    lhRequest<{ endpointId: string; model: string; content: string; promptTokens: number; completionTokens: number; latencyMs: number }>(
      'POST',
      '/ws/api/v1/ai/chat',
      body,
    ),
  listAiUsage: async (limit = 100) =>
    (await lhRequest<{ usage?: AiUsageItem[] }>('GET', `/ws/api/v1/ai/usage?limit=${limit}`)).usage ?? [],

  listPlaygroundSessions: async () =>
    (await lhRequest<{ sessions?: PlaygroundSessionItem[] }>('GET', '/ws/api/v1/playground/sessions')).sessions ?? [],
  savePlaygroundSession: (body: Record<string, unknown>) =>
    lhRequest<PlaygroundSessionItem>('POST', '/ws/api/v1/playground/sessions', body),
  deletePlaygroundSession: (id: string) => lhRequest<void>('DELETE', `/ws/api/v1/playground/sessions/${enc(id)}`),

  listAgents: async () => (await lhRequest<{ agents?: AgentItem[] }>('GET', '/ws/api/v1/agents')).agents ?? [],
  createAgent: (body: Record<string, unknown>) => lhRequest<AgentItem>('POST', '/ws/api/v1/agents', body),
  deleteAgent: (id: string) => lhRequest<void>('DELETE', `/ws/api/v1/agents/${enc(id)}`),
  runAgent: (id: string, input: string) =>
    lhRequest<{ agentId: string; answer: string; toolTrace: Array<Record<string, unknown>>; durationMs: number }>(
      'POST',
      `/ws/api/v1/agents/${enc(id)}/run`,
      { input },
    ),
};
