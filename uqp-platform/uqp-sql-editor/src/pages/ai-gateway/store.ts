/**
 * AI Gateway（`/ml/ai-gateway`，页面标题「Unity Gateway」）的 mock 数据与本地状态。
 *
 * Models 标签页的 12 行来自 `.refs/ai-gateway.md` 的实测采集，模型名 / 供应方 /
 * 最后修改 / 位置原样照抄。采集笔记里写明 Capabilities 与 Total tokens (7d) 在那个
 * 工作区是空的，这里补了 mock 值，好让排序、筛选、列选择能真的生效（属于自行设计）。
 *
 * 其余标签页（Providers / MCPs / Skills / Coding & Work Agents / Agent registry / Labs）
 * 的数据、模型描述、负责人、实验室归属全部是自行设计的。
 */

import { create } from 'zustand';

export interface AiGatewayModel {
  id: string;
  name: string;
  /** 供应方；采集笔记里缺失供应方的行用 '—'。 */
  provider: string;
  capabilities: string[];
  /** 近 7 天 token 用量；null 表示该模型没有用量。 */
  totalTokens7d: number | null;
  /** ISO 时间；表格用绝对日期展示（实测原版是 "Apr 22, 2026"）。 */
  modifiedAt: string;
  location: string;
  owner: string;
  description: string;
  /** 所属实验室，用于 `Labs` 过滤片。 */
  lab: string;
  /** 通过 `Add custom model` 新增的模型。 */
  custom: boolean;
}

/** 非 Models 标签页共用的行形态（自行设计）。 */
export interface GatewayItem {
  id: string;
  name: string;
  description: string;
  owner: string;
  status: string;
  /** 该标签页的计数列（模型数、工具数…）；null 表示该标签页没有这一列。 */
  count: number | null;
  modifiedAt: string;
  tags: string[];
}

export type AiGatewayTabId =
  | 'models'
  | 'providers'
  | 'mcps'
  | 'skills'
  | 'coding-work-agents'
  | 'agent-registry'
  | 'labs';

type ModelSeed = Omit<AiGatewayModel, 'id' | 'custom'>;

/** 12 行实测数据；`provider` 与 `modifiedAt` 与采集笔记逐字对应。 */
const MODEL_SEED: ModelSeed[] = [
  {
    name: 'Qwen3.5 122B A10B',
    provider: 'Qwen',
    capabilities: ['Chat completion', 'Code completion'],
    totalTokens7d: 184_320_000,
    modifiedAt: '2026-04-22T12:00:00.000Z',
    location: 'system.ai',
    owner: 'ml_platform',
    description: 'Qwen3.5 mixture-of-experts checkpoint served on A10B accelerators.',
    lab: 'General',
  },
  {
    name: 'GPT OSS 120B',
    provider: 'OpenAI',
    capabilities: ['Chat completion', 'Reranking'],
    totalTokens7d: 96_410_000,
    modifiedAt: '2025-08-02T12:00:00.000Z',
    location: 'system.ai',
    owner: 'ml_platform',
    description: 'OpenAI open-weight model with a large context window.',
    lab: 'General',
  },
  {
    name: 'GPT OSS 20B',
    provider: 'OpenAI',
    capabilities: ['Chat completion'],
    totalTokens7d: 41_280_000,
    modifiedAt: '2025-08-02T12:00:00.000Z',
    location: 'system.ai',
    owner: 'ml_platform',
    description: 'Smaller GPT OSS variant for low-latency completions.',
    lab: 'General',
  },
  {
    name: 'Gte Large EN',
    provider: '—',
    capabilities: ['Embeddings'],
    totalTokens7d: 22_090_000,
    modifiedAt: '2023-11-10T12:00:00.000Z',
    location: 'system.ai',
    owner: 'ml_platform',
    description: 'English text embedding model used for vector search indexes.',
    lab: 'General',
  },
  {
    name: 'Meta Llama 3.3 70B Instruct',
    provider: 'Meta',
    capabilities: ['Chat completion', 'Code completion'],
    totalTokens7d: 78_650_000,
    modifiedAt: '2023-11-10T12:00:00.000Z',
    location: 'system.ai',
    owner: 'ml_platform',
    description: 'Instruction-tuned Llama 3.3 checkpoint.',
    lab: 'General',
  },
  {
    name: 'Llama 4 Maverick',
    provider: 'Meta',
    capabilities: ['Chat completion', 'Vision'],
    totalTokens7d: 121_540_000,
    modifiedAt: '2023-11-10T12:00:00.000Z',
    location: 'system.ai',
    owner: 'ml_platform',
    description: 'Mixture-of-experts Llama 4 checkpoint tuned for chat and code.',
    lab: 'General',
  },
  {
    name: 'Qwen3 Embedding 0 6B',
    provider: 'Qwen',
    capabilities: ['Embeddings'],
    totalTokens7d: 12_770_000,
    modifiedAt: '2023-11-10T12:00:00.000Z',
    location: 'system.ai',
    owner: 'ml_platform',
    description: 'Compact multilingual embedding model.',
    lab: 'General',
  },
  {
    name: 'Qwen3 Next 80B A3B Instruct',
    provider: 'Qwen',
    capabilities: ['Chat completion'],
    totalTokens7d: 33_450_000,
    modifiedAt: '2023-11-10T12:00:00.000Z',
    location: 'system.ai',
    owner: 'ml_platform',
    description: 'Sparse mixture-of-experts model with high throughput.',
    lab: 'General',
  },
  {
    name: 'Meta Llama 3.1 8B Instruct',
    provider: 'Meta',
    capabilities: ['Chat completion'],
    totalTokens7d: 8_930_000,
    modifiedAt: '2023-11-10T12:00:00.000Z',
    location: 'system.ai',
    owner: 'ml_platform',
    description: 'Lightweight Llama checkpoint for on-demand workloads.',
    lab: 'Preview',
  },
  {
    name: 'Gemma 3 12B',
    provider: 'Gemma',
    capabilities: ['Chat completion', 'Vision'],
    totalTokens7d: 15_610_000,
    modifiedAt: '2023-11-10T12:00:00.000Z',
    location: 'system.ai',
    owner: 'ml_platform',
    description: 'Google Gemma instruction model with multimodal support.',
    lab: 'Preview',
  },
  {
    name: 'BGE Large EN',
    provider: '—',
    capabilities: ['Embeddings'],
    totalTokens7d: 19_220_000,
    modifiedAt: '2023-11-10T12:00:00.000Z',
    location: 'system.ai',
    owner: 'ml_platform',
    description: 'BAAI large English embedding model.',
    lab: 'General',
  },
  {
    name: 'Databricks Genie',
    provider: '—',
    capabilities: [],
    totalTokens7d: null,
    modifiedAt: '2026-04-30T12:00:00.000Z',
    location: 'Workspace',
    owner: 'you@example.com',
    description: 'Workspace AI assistant connected to Unity Catalog.',
    lab: 'Workspace',
  },
];

const PROVIDER_SEED: GatewayItem[] = [
  {
    id: 'provider-openai',
    name: 'OpenAI',
    description: 'GPT OSS weights served through Unity Gateway.',
    owner: 'ml_platform',
    status: 'Active',
    count: 2,
    modifiedAt: '2025-08-02T12:00:00.000Z',
    tags: ['external', 'weights'],
  },
  {
    id: 'provider-meta',
    name: 'Meta',
    description: 'Llama family checkpoints served through Unity Gateway.',
    owner: 'ml_platform',
    status: 'Active',
    count: 3,
    modifiedAt: '2023-11-10T12:00:00.000Z',
    tags: ['external', 'weights'],
  },
  {
    id: 'provider-qwen',
    name: 'Qwen',
    description: 'Qwen chat and embedding checkpoints served through Unity Gateway.',
    owner: 'ml_platform',
    status: 'Active',
    count: 3,
    modifiedAt: '2023-11-10T12:00:00.000Z',
    tags: ['external', 'weights'],
  },
  {
    id: 'provider-gemma',
    name: 'Gemma',
    description: 'Google Gemma instruction models.',
    owner: 'ml_platform',
    status: 'Active',
    count: 1,
    modifiedAt: '2023-11-10T12:00:00.000Z',
    tags: ['external', 'weights'],
  },
  {
    id: 'provider-databricks',
    name: 'Databricks',
    description: 'First-party embeddings and workspace assistants.',
    owner: 'ml_platform',
    status: 'Active',
    count: 2,
    modifiedAt: '2026-04-30T12:00:00.000Z',
    tags: ['internal'],
  },
  {
    id: 'provider-mistral',
    name: 'Mistral AI',
    description: 'Mistral and Mixtral checkpoints.',
    owner: 'ml_platform',
    status: 'Review',
    count: 2,
    modifiedAt: '2026-02-11T12:00:00.000Z',
    tags: ['external', 'weights'],
  },
  {
    id: 'provider-anthropic',
    name: 'Anthropic',
    description: 'Managed Anthropic endpoints routed through Unity Gateway.',
    owner: 'ml_platform',
    status: 'Active',
    count: 2,
    modifiedAt: '2026-03-05T12:00:00.000Z',
    tags: ['external', 'managed'],
  },
  {
    id: 'provider-google',
    name: 'Google DeepMind',
    description: 'Managed Gemini endpoints routed through Unity Gateway.',
    owner: 'ml_platform',
    status: 'Active',
    count: 3,
    modifiedAt: '2026-04-18T12:00:00.000Z',
    tags: ['external', 'managed'],
  },
];

const MCP_SEED: GatewayItem[] = [
  {
    id: 'mcp-uc',
    name: 'Unity Catalog MCP',
    description: 'Browse catalogs, schemas and tables from an agent.',
    owner: 'you@example.com',
    status: 'Connected',
    count: 12,
    modifiedAt: '2026-04-27T12:00:00.000Z',
    tags: ['catalog', 'read-only'],
  },
  {
    id: 'mcp-sql',
    name: 'SQL Analytics MCP',
    description: 'Run read-only SQL and fetch result sets.',
    owner: 'ml_platform',
    status: 'Connected',
    count: 8,
    modifiedAt: '2026-04-12T12:00:00.000Z',
    tags: ['sql', 'read-only'],
  },
  {
    id: 'mcp-files',
    name: 'Workspace Files MCP',
    description: 'Read notebooks and workspace files.',
    owner: 'ml_platform',
    status: 'Connected',
    count: 5,
    modifiedAt: '2026-03-22T12:00:00.000Z',
    tags: ['files'],
  },
  {
    id: 'mcp-docs',
    name: 'Product Docs MCP',
    description: 'Search product documentation and release notes.',
    owner: 'you@example.com',
    status: 'Connected',
    count: 3,
    modifiedAt: '2026-02-28T12:00:00.000Z',
    tags: ['docs'],
  },
  {
    id: 'mcp-git',
    name: 'Source Control MCP',
    description: 'Browse and diff workspace repository files.',
    owner: 'ml_platform',
    status: 'Needs approval',
    count: 6,
    modifiedAt: '2026-01-19T12:00:00.000Z',
    tags: ['git', 'write'],
  },
  {
    id: 'mcp-monitor',
    name: 'Lakehouse Monitoring MCP',
    description: 'Inspect monitoring dashboards and drift metrics.',
    owner: 'ml_platform',
    status: 'Connected',
    count: 4,
    modifiedAt: '2025-12-14T12:00:00.000Z',
    tags: ['monitoring'],
  },
];

const SKILL_SEED: GatewayItem[] = [
  {
    id: 'skill-sql',
    name: 'Write SQL',
    description: 'Turn a business question into a runnable SQL statement.',
    owner: 'ml_platform',
    status: 'Available',
    count: 9,
    modifiedAt: '2026-04-24T12:00:00.000Z',
    tags: ['sql', 'core'],
  },
  {
    id: 'skill-explain',
    name: 'Explain Query',
    description: 'Summarize a query plan and its cost.',
    owner: 'ml_platform',
    status: 'Available',
    count: 4,
    modifiedAt: '2026-04-02T12:00:00.000Z',
    tags: ['sql'],
  },
  {
    id: 'skill-dashboard',
    name: 'Build Dashboard',
    description: 'Scaffold a dashboard from natural language.',
    owner: 'you@example.com',
    status: 'Available',
    count: 7,
    modifiedAt: '2026-03-15T12:00:00.000Z',
    tags: ['dashboard'],
  },
  {
    id: 'skill-forecast',
    name: 'Forecast Series',
    description: 'Build a forecasting notebook for a time series.',
    owner: 'ml_platform',
    status: 'Preview',
    count: 2,
    modifiedAt: '2026-02-09T12:00:00.000Z',
    tags: ['ml', 'preview'],
  },
  {
    id: 'skill-review',
    name: 'Review Changes',
    description: 'Summarize pull request changes in the workspace.',
    owner: 'you@example.com',
    status: 'Available',
    count: 3,
    modifiedAt: '2026-01-30T12:00:00.000Z',
    tags: ['git'],
  },
];

const CODING_AGENT_SEED: GatewayItem[] = [
  {
    id: 'agent-code-review',
    name: 'Code Review Agent',
    description: 'Reviews workspace changes and posts review comments.',
    owner: 'you@example.com',
    status: 'Ready',
    count: 12,
    modifiedAt: '2026-04-29T12:00:00.000Z',
    tags: ['coding'],
  },
  {
    id: 'agent-migration',
    name: 'Migration Assistant',
    description: 'Assists with Unity Catalog table migration.',
    owner: 'ml_platform',
    status: 'Ready',
    count: 5,
    modifiedAt: '2026-04-06T12:00:00.000Z',
    tags: ['coding', 'catalog'],
  },
  {
    id: 'agent-test',
    name: 'Test Generator',
    description: 'Writes unit tests for notebook functions.',
    owner: 'ml_platform',
    status: 'Updating',
    count: 4,
    modifiedAt: '2026-03-20T12:00:00.000Z',
    tags: ['coding'],
  },
  {
    id: 'agent-doc',
    name: 'Docs Writer',
    description: 'Drafts reference documentation from code.',
    owner: 'you@example.com',
    status: 'Ready',
    count: 2,
    modifiedAt: '2026-02-25T12:00:00.000Z',
    tags: ['coding', 'docs'],
  },
];

const AGENT_REGISTRY_SEED: GatewayItem[] = [
  {
    id: 'registry-catalog-agent',
    name: 'catalog-agent',
    description: 'Answers questions about registered Unity Catalog objects.',
    owner: 'you@example.com',
    status: 'Active',
    count: 1,
    modifiedAt: '2026-04-26T12:00:00.000Z',
    tags: ['catalog'],
  },
  {
    id: 'registry-support-agent',
    name: 'support-agent',
    description: 'Summarizes support tickets for the platform team.',
    owner: 'ml_platform',
    status: 'Active',
    count: 1,
    modifiedAt: '2026-04-08T12:00:00.000Z',
    tags: ['support'],
  },
  {
    id: 'registry-ops-agent',
    name: 'ops-agent',
    description: 'Reads job runs and clusters to explain incidents.',
    owner: 'ml_platform',
    status: 'Paused',
    count: 1,
    modifiedAt: '2026-03-01T12:00:00.000Z',
    tags: ['operations'],
  },
  {
    id: 'registry-doc-agent',
    name: 'doc-agent',
    description: 'Drafts product documentation from release notes.',
    owner: 'you@example.com',
    status: 'Active',
    count: 1,
    modifiedAt: '2026-01-08T12:00:00.000Z',
    tags: ['docs'],
  },
];

const LAB_SEED: GatewayItem[] = [
  {
    id: 'lab-general',
    name: 'General',
    description: 'Generally available models available to every workspace.',
    owner: 'ml_platform',
    status: 'Active',
    count: 9,
    modifiedAt: '2026-04-30T12:00:00.000Z',
    tags: ['ga'],
  },
  {
    id: 'lab-preview',
    name: 'Preview',
    description: 'Preview models with limited support and no SLA.',
    owner: 'ml_platform',
    status: 'Active',
    count: 2,
    modifiedAt: '2026-04-10T12:00:00.000Z',
    tags: ['preview'],
  },
  {
    id: 'lab-workspace',
    name: 'Workspace',
    description: 'Models and assistants scoped to a single workspace.',
    owner: 'you@example.com',
    status: 'Active',
    count: 1,
    modifiedAt: '2026-04-30T12:00:00.000Z',
    tags: ['workspace'],
  },
  {
    id: 'lab-sandbox',
    name: 'Sandbox',
    description: 'Unreleased checkpoints available to a limited allow list.',
    owner: 'ml_platform',
    status: 'Review',
    count: 3,
    modifiedAt: '2026-02-14T12:00:00.000Z',
    tags: ['sandbox'],
  },
];

const buildModels = (): AiGatewayModel[] =>
  MODEL_SEED.map((seed, index) => ({
    ...seed,
    id: `model-${index + 1}`,
    custom: false,
  }));

export interface AiGatewayState {
  models: AiGatewayModel[];
  /** 非 Models 标签页的数据。 */
  items: Record<Exclude<AiGatewayTabId, 'models'>, GatewayItem[]>;
  /** `Add custom model` 新增自定义模型。 */
  addCustomModel: (input: { name: string; provider: string; description: string }) => void;
}

export const useAiGatewayStore = create<AiGatewayState>((set) => ({
  models: buildModels(),
  items: {
    providers: PROVIDER_SEED,
    mcps: MCP_SEED,
    skills: SKILL_SEED,
    'coding-work-agents': CODING_AGENT_SEED,
    'agent-registry': AGENT_REGISTRY_SEED,
    labs: LAB_SEED,
  },
  addCustomModel: (input) =>
    set((state) => ({
      models: [
        {
          id: `model-custom-${state.models.length + 1}`,
          name: input.name,
          provider: input.provider || '—',
          capabilities: [],
          totalTokens7d: null,
          modifiedAt: new Date().toISOString(),
          location: 'Workspace',
          owner: 'you@example.com',
          description: input.description || 'Custom model registered from the workspace.',
          lab: 'Workspace',
          custom: true,
        },
        ...state.models,
      ],
    })),
}));

/** `Capabilities` 过滤片与筛选面板共用的能力清单（自行设计）。 */
export const AI_GATEWAY_CAPABILITIES = [
  'Chat completion',
  'Code completion',
  'Embeddings',
  'Reranking',
  'Vision',
  'Image generation',
];

/** `Labs` 过滤片与筛选面板共用的实验室清单（自行设计）。 */
export const AI_GATEWAY_LABS = ['General', 'Preview', 'Workspace', 'Sandbox'];

/** 筛选面板里的供应方清单（来自 mock 数据，去重后排序）。 */
export const AI_GATEWAY_PROVIDERS = Array.from(
  new Set(MODEL_SEED.map((seed) => seed.provider).filter((provider) => provider !== '—')),
).sort();
