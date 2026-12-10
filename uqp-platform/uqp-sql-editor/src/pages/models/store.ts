/**
 * Registered Models 页的 mock 数据与本地状态。
 *
 * 前 12 行来自对原版页面的采集（`.refs/models.md`），其余行、以及每行的第二个标签、
 * 描述、别名、认证/弃用标记都是为了让筛选、排序、列选择这些功能可演示而补的。
 */

import { create } from 'zustand';

export interface ModelRow {
  id: string;
  name: string;
  location: string;
  /** ISO 时间；表格里用相对时间展示。 */
  modifiedAt: string;
  owner: string;
  tags: string[];
  description: string;
  aliases: string[];
  domain: string;
  certified: boolean;
  deprecated: boolean;
  favorite: boolean;
}

interface SeedRow {
  name: string;
  creator: string;
  family: string;
  ageHours: number;
  owner?: string;
  certified?: boolean;
  deprecated?: boolean;
  description: string;
  aliases?: string[];
}

const SEED_ROWS: SeedRow[] = [
  {
    name: 'databricks-gemini-3-1-flash-lite',
    creator: 'google',
    family: 'gemini',
    ageHours: 18,
    description: 'Small, low-latency Gemini variant served by Databricks.',
    aliases: ['gemini-3-1-flash-lite'],
  },
  {
    name: 'llama-4-maverick',
    creator: 'meta',
    family: 'llama',
    ageHours: 18,
    description: 'Mixture-of-experts Llama 4 checkpoint tuned for chat and code.',
    aliases: ['llama-4-maverick-17b-128e'],
  },
  {
    name: 'databricks-deepseek-v4-pro-0813',
    creator: 'deepseek',
    family: 'deepseek',
    ageHours: 18,
    description: 'DeepSeek V4 Pro release from August 13.',
    aliases: ['deepseek-v4-pro'],
  },
  {
    name: 'databricks-claude-fable-5-2',
    creator: 'anthropic',
    family: 'claude',
    ageHours: 26,
    description: 'Anthropic Claude checkpoint served through Databricks.',
    aliases: ['claude-fable-5-2'],
  },
  {
    name: 'dbrx_base',
    creator: 'databricks',
    family: 'dbrx',
    ageHours: 40,
    description: 'Databricks-built open mixture-of-experts base model.',
    aliases: ['dbrx'],
  },
  {
    name: 'databricks-gpt-5',
    creator: 'openai',
    family: 'gpt',
    ageHours: 52,
    description: 'OpenAI GPT-5 endpoint managed by Databricks.',
    aliases: ['gpt-5'],
  },
  {
    name: 'databricks-kimi-k3',
    creator: 'moonshot_ai',
    family: 'kimi',
    ageHours: 64,
    description: 'Moonshot AI Kimi K3 checkpoint.',
    aliases: ['kimi-k3'],
  },
  {
    name: 'databricks-deepseek-v4-1-flash-1017',
    creator: 'deepseek',
    family: 'deepseek',
    ageHours: 76,
    description: 'DeepSeek V4.1 Flash release from October 17.',
    aliases: ['deepseek-v4-1-flash'],
  },
  {
    name: 'meta_llama_3_8b',
    creator: 'meta',
    family: 'llama',
    ageHours: 96,
    description: 'Llama 3 8B instruction checkpoint.',
    aliases: ['llama-3-8b-instruct'],
  },
  {
    name: 'databricks-gpt-5-mini',
    creator: 'openai',
    family: 'gpt',
    ageHours: 120,
    description: 'Smaller GPT-5 variant for high-throughput workloads.',
    aliases: ['gpt-5-mini'],
  },
  {
    name: 'databricks-claude-sonnet-4-5',
    creator: 'anthropic',
    family: 'claude',
    ageHours: 148,
    certified: true,
    description: 'Claude Sonnet 4.5, certified for production use in this workspace.',
    aliases: ['claude-sonnet-4-5'],
  },
  {
    name: 'databricks-gemini-2-5-pro',
    creator: 'google',
    family: 'gemini',
    ageHours: 172,
    certified: true,
    description: 'Gemini 2.5 Pro with a long context window.',
    aliases: ['gemini-2-5-pro'],
  },
  {
    name: 'meta_llama_3_3_70b',
    creator: 'meta',
    family: 'llama',
    ageHours: 210,
    description: 'Llama 3.3 70B instruction checkpoint.',
    aliases: ['llama-3-3-70b-instruct'],
  },
  {
    name: 'databricks-gte-large-en',
    creator: 'databricks',
    family: 'embedding',
    ageHours: 240,
    description: 'English text embedding model for vector search.',
    aliases: ['gte-large-en'],
  },
  {
    name: 'databricks-bge-large-en',
    creator: 'databricks',
    family: 'embedding',
    ageHours: 264,
    description: 'BGE large English embedding model.',
    aliases: ['bge-large-en'],
  },
  {
    name: 'databricks-meta-llama-3-1-405b',
    creator: 'meta',
    family: 'llama',
    ageHours: 300,
    deprecated: true,
    description: 'Llama 3.1 405B. Deprecated in favour of Llama 4.',
    aliases: ['llama-3-1-405b'],
  },
  {
    name: 'databricks-mistral-7b',
    creator: 'mistral',
    family: 'mistral',
    ageHours: 340,
    description: 'Mistral 7B instruction checkpoint.',
    aliases: ['mistral-7b-instruct'],
  },
  {
    name: 'databricks-mixtral-8x7b',
    creator: 'mistral',
    family: 'mistral',
    ageHours: 380,
    description: 'Mixtral 8x7B sparse mixture-of-experts model.',
    aliases: ['mixtral-8x7b-instruct'],
  },
  {
    name: 'databricks-qwen3-235b',
    creator: 'qwen',
    family: 'qwen',
    ageHours: 420,
    description: 'Qwen3 235B checkpoint.',
    aliases: ['qwen3-235b'],
  },
  {
    name: 'databricks-gemma-3-12b',
    creator: 'google',
    family: 'gemma',
    ageHours: 460,
    description: 'Gemma 3 12B instruction checkpoint.',
    aliases: ['gemma-3-12b'],
  },
  {
    name: 'databricks-command-r-plus',
    creator: 'cohere',
    family: 'command',
    ageHours: 520,
    owner: 'you@example.com',
    description: 'Cohere Command R+ tuned for retrieval-augmented generation.',
    aliases: ['command-r-plus'],
  },
  {
    name: 'databricks-jamba-1-5-large',
    creator: 'ai21',
    family: 'jamba',
    ageHours: 580,
    owner: 'you@example.com',
    description: 'AI21 Jamba 1.5 Large hybrid SSM/transformer model.',
    aliases: ['jamba-1-5-large'],
  },
  {
    name: 'databricks-dbrx-instruct',
    creator: 'databricks',
    family: 'dbrx',
    ageHours: 640,
    deprecated: true,
    description: 'DBRX instruction variant. Deprecated in favour of dbrx_base.',
    aliases: ['dbrx-instruct'],
  },
  {
    name: 'databricks-llama-4-scout',
    creator: 'meta',
    family: 'llama',
    ageHours: 700,
    owner: 'you@example.com',
    description: 'Llama 4 Scout checkpoint with a very long context window.',
    aliases: ['llama-4-scout-17b-16e'],
  },
  {
    name: 'databricks-deepseek-r1',
    creator: 'deepseek',
    family: 'deepseek',
    ageHours: 760,
    description: 'DeepSeek R1 reasoning checkpoint.',
    aliases: ['deepseek-r1'],
  },
];

const hoursAgoIso = (hours: number): string => new Date(Date.now() - hours * 3600_000).toISOString();

const buildModels = (): ModelRow[] =>
  SEED_ROWS.map((row, index) => ({
    id: `model-${index + 1}`,
    name: row.name,
    location: 'system.ai',
    modifiedAt: hoursAgoIso(row.ageHours),
    owner: row.owner ?? 'System user',
    tags: [`model_creator:${row.creator}`, `model_family:${row.family}`],
    description: row.description,
    aliases: row.aliases ?? [],
    domain: 'General',
    certified: row.certified ?? false,
    deprecated: row.deprecated ?? false,
    favorite: false,
  }));

export interface ModelsState {
  models: ModelRow[];
  toggleFavorite: (id: string) => void;
}

export const useModelsStore = create<ModelsState>((set) => ({
  models: buildModels(),
  toggleFavorite: (id) =>
    set((state) => ({
      models: state.models.map((model) => (model.id === id ? { ...model, favorite: !model.favorite } : model)),
    })),
}));

/** 原版里 `Domains` 只有一个域，搜索框的 aria-label 也写死了「Search 1 Domains」。 */
export const MODEL_DOMAINS = ['General'];
