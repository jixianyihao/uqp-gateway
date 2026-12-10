/**
 * Serving（`/ml/endpoints`，页面标题「Serving endpoints」）页的 mock 数据与本地状态。
 *
 * 参考笔记采集到的是一个空工作区：只拿到标题、`Create serving endpoint` 按钮、
 * 两条横幅文案、工具行控件、`Select columns` 菜单的 8 个可选列与空态文案，
 * 没有采集到任何 endpoint 行，行内 ⋮ 菜单与详情页也未采集。
 * 因此这里的 endpoint 数据、状态取值、任务类型都是自行设计的。
 */

import { create } from 'zustand';

export type EndpointState = 'Ready' | 'Not ready' | 'Updating' | 'Stopped';

export interface EndpointUsage {
  /** 近 7 天 token 用量。 */
  tokens: number;
  /** 近 7 天请求数。 */
  requests: number;
}

export interface EndpointRateLimits {
  /** 每分钟请求数。 */
  rpm: number;
  /** 每分钟 token 数。 */
  tpm: number;
}

export interface ServingEndpointRow {
  id: string;
  name: string;
  state: EndpointState;
  /** 已服务的实体（agent / service 名称）。 */
  servedEntities: string[];
  tags: string[];
  task: string;
  createdBy: string;
  /** ISO 时间。 */
  modifiedAt: string;
  inferenceTables: string[];
  usageTracking: EndpointUsage;
  rateLimits: EndpointRateLimits;
  owner: string;
  description: string;
}

interface EndpointSeed {
  name: string;
  state: EndpointState;
  servedEntities: string[];
  tags: string[];
  task: string;
  createdBy: string;
  ageDays: number;
  inferenceTables: string[];
  tokens: number;
  requests: number;
  rpm: number;
  tpm: number;
  description: string;
}

const ENDPOINT_SEED: EndpointSeed[] = [
  {
    name: 'llama-3-3-70b-instruct',
    state: 'Ready',
    servedEntities: ['support-agent', 'docs-assistant'],
    tags: ['production', 'chat'],
    task: 'chat',
    createdBy: 'ml_platform',
    ageDays: 1,
    inferenceTables: ['main.serving.support_inference'],
    tokens: 812_450_000,
    requests: 1_284_000,
    rpm: 240,
    tpm: 400_000,
    description: 'Instruction tuned Llama 3.3 endpoint used by the internal assistants.',
  },
  {
    name: 'gpt-oss-120b',
    state: 'Ready',
    servedEntities: ['recommendation-service'],
    tags: ['production'],
    task: 'chat',
    createdBy: 'ml_platform',
    ageDays: 2,
    inferenceTables: ['main.serving.recommendation_inference'],
    tokens: 431_220_000,
    requests: 742_000,
    rpm: 180,
    tpm: 320_000,
    description: 'Open-weight GPT OSS endpoint behind the recommendation service.',
  },
  {
    name: 'claude-sonnet-4-5',
    state: 'Updating',
    servedEntities: ['docs-assistant'],
    tags: ['preview'],
    task: 'chat',
    createdBy: 'you@example.com',
    ageDays: 3,
    inferenceTables: [],
    tokens: 96_400_000,
    requests: 88_500,
    rpm: 60,
    tpm: 120_000,
    description: 'Managed Anthropic endpoint, currently rolling out a new runtime.',
  },
  {
    name: 'qwen3-embedding-0-6b',
    state: 'Ready',
    servedEntities: ['vector-index'],
    tags: ['production', 'embeddings'],
    task: 'embeddings',
    createdBy: 'you@example.com',
    ageDays: 5,
    inferenceTables: ['main.serving.embedding_inference'],
    tokens: 54_900_000,
    requests: 3_912_000,
    rpm: 600,
    tpm: 900_000,
    description: 'Compact embedding endpoint behind the vector search index.',
  },
  {
    name: 'mistral-7b-instruct',
    state: 'Not ready',
    servedEntities: ['legacy-batch'],
    tags: ['legacy'],
    task: 'chat',
    createdBy: 'platform_team',
    ageDays: 9,
    inferenceTables: [],
    tokens: 12_300_000,
    requests: 21_400,
    rpm: 30,
    tpm: 60_000,
    description: 'Legacy endpoint kept for the nightly batch scoring job.',
  },
  {
    name: 'databricks-bge-large-en',
    state: 'Ready',
    servedEntities: ['search'],
    tags: ['production', 'embeddings'],
    task: 'embeddings',
    createdBy: 'ml_platform',
    ageDays: 12,
    inferenceTables: ['main.serving.search_inference'],
    tokens: 78_100_000,
    requests: 1_884_000,
    rpm: 480,
    tpm: 700_000,
    description: 'English embedding endpoint for the workspace search index.',
  },
  {
    name: 'llama-4-maverick',
    state: 'Stopped',
    servedEntities: [],
    tags: ['experimental'],
    task: 'chat',
    createdBy: 'you@example.com',
    ageDays: 18,
    inferenceTables: [],
    tokens: 3_200_000,
    requests: 4_900,
    rpm: 30,
    tpm: 60_000,
    description: 'Experimental mixture-of-experts endpoint, scaled down to zero.',
  },
  {
    name: 'text-embedding-3-large',
    state: 'Ready',
    servedEntities: ['semantic-search'],
    tags: ['production', 'embeddings'],
    task: 'embeddings',
    createdBy: 'ml_platform',
    ageDays: 22,
    inferenceTables: ['main.serving.semantic_search_inference'],
    tokens: 141_700_000,
    requests: 2_240_000,
    rpm: 360,
    tpm: 540_000,
    description: 'Managed embedding endpoint for semantic search workloads.',
  },
  {
    name: 'gpt-4o-mini-transcribe',
    state: 'Ready',
    servedEntities: ['call-center'],
    tags: ['production', 'speech'],
    task: 'transcription',
    createdBy: 'platform_team',
    ageDays: 27,
    inferenceTables: ['main.serving.call_center_inference'],
    tokens: 38_500_000,
    requests: 312_000,
    rpm: 120,
    tpm: 90_000,
    description: 'Speech-to-text endpoint for the call center transcription pipeline.',
  },
  {
    name: 'cohere-command-r-plus',
    state: 'Not ready',
    servedEntities: ['rag'],
    tags: ['preview'],
    task: 'chat',
    createdBy: 'you@example.com',
    ageDays: 33,
    inferenceTables: ['main.serving.rag_inference'],
    tokens: 7_600_000,
    requests: 12_800,
    rpm: 30,
    tpm: 60_000,
    description: 'Retrieval augmented generation endpoint, waiting on a capacity increase.',
  },
  {
    name: 'phi-4-mini',
    state: 'Ready',
    servedEntities: ['edge-agent'],
    tags: ['production'],
    task: 'chat',
    createdBy: 'platform_team',
    ageDays: 41,
    inferenceTables: [],
    tokens: 22_800_000,
    requests: 96_400,
    rpm: 90,
    tpm: 150_000,
    description: 'Small instruction model served close to the edge agents.',
  },
  {
    name: 'nomic-embed-text',
    state: 'Stopped',
    servedEntities: [],
    tags: ['experimental', 'embeddings'],
    task: 'embeddings',
    createdBy: 'you@example.com',
    ageDays: 52,
    inferenceTables: [],
    tokens: 1_100_000,
    requests: 6_200,
    rpm: 30,
    tpm: 60_000,
    description: 'Experimental embedding endpoint for the research notebooks.',
  },
];

const daysAgoIso = (days: number): string => new Date(Date.now() - days * 24 * 3600_000).toISOString();

const buildEndpoints = (): ServingEndpointRow[] =>
  ENDPOINT_SEED.map((seed, index) => ({
    id: `endpoint-${index + 1}`,
    name: seed.name,
    state: seed.state,
    servedEntities: seed.servedEntities,
    tags: seed.tags,
    task: seed.task,
    createdBy: seed.createdBy,
    modifiedAt: daysAgoIso(seed.ageDays),
    inferenceTables: seed.inferenceTables,
    usageTracking: { tokens: seed.tokens, requests: seed.requests },
    rateLimits: { rpm: seed.rpm, tpm: seed.tpm },
    owner: seed.createdBy === 'you@example.com' ? 'you@example.com' : seed.createdBy,
    description: seed.description,
  }));

export interface ServingState {
  endpoints: ServingEndpointRow[];
  createEndpoint: (input: {
    name: string;
    task: string;
    servedEntities: string[];
    tags: string[];
    description: string;
  }) => void;
  deleteEndpoint: (id: string) => void;
}

export const useServingStore = create<ServingState>((set) => ({
  endpoints: buildEndpoints(),
  createEndpoint: (input) =>
    set((state) => ({
      endpoints: [
        {
          id: `endpoint-created-${state.endpoints.length + 1}`,
          name: input.name,
          state: 'Updating',
          servedEntities: input.servedEntities,
          tags: input.tags,
          task: input.task,
          createdBy: 'you@example.com',
          modifiedAt: new Date().toISOString(),
          inferenceTables: [],
          usageTracking: { tokens: 0, requests: 0 },
          rateLimits: { rpm: 30, tpm: 60_000 },
          owner: 'you@example.com',
          description: input.description || 'Newly created serving endpoint.',
        },
        ...state.endpoints,
      ],
    })),
  deleteEndpoint: (id) => set((state) => ({ endpoints: state.endpoints.filter((row) => row.id !== id) })),
}));

/** 任务类型清单（自行设计，用于创建弹窗与筛选）。 */
export const ENDPOINT_TASKS = ['chat', 'embeddings', 'transcription', 'reranking', 'image-generation'];
