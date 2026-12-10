/**
 * Experiments（`/ml/experiments`，标题「Experiments」）页的 mock 数据与本地状态。
 *
 * 参考笔记里采集到的只是一个空工作区（表头 `Name | Type | Description | Created by |
 * Last modified`、空态文案），没有任何数据行，所以这里的数据全部是自行设计的；
 * 只有列结构与文案照抄采集结果。
 */

import { create } from 'zustand';

export type ExperimentType = 'Agents' | 'Machine learning' | 'Forecasting';

export type ExperimentTabId = 'all' | 'agents' | 'machine-learning' | 'forecasting';

export interface ExperimentRow {
  id: string;
  name: string;
  type: ExperimentType;
  description: string;
  createdBy: string;
  createdAt: string;
  modifiedAt: string;
  tags: string[];
  favorite: boolean;
}

interface ExperimentSeed {
  name: string;
  type: ExperimentType;
  description: string;
  createdBy: string;
  ageDays: number;
  tags: string[];
}

const EXPERIMENT_SEED: ExperimentSeed[] = [
  {
    name: 'support-agent-eval',
    type: 'Agents',
    description: 'Evaluation suite for the customer support agent.',
    createdBy: 'you@example.com',
    ageDays: 1,
    tags: ['agents', 'evaluation'],
  },
  {
    name: 'tool-calling-latency',
    type: 'Agents',
    description: 'Measures tool-calling latency across provider models.',
    createdBy: 'you@example.com',
    ageDays: 3,
    tags: ['agents', 'latency'],
  },
  {
    name: 'retrieval-quality',
    type: 'Agents',
    description: 'Grounded-answer quality for the documentation agent.',
    createdBy: 'ml_platform',
    ageDays: 6,
    tags: ['agents', 'retrieval'],
  },
  {
    name: 'sql-agent-benchmark',
    type: 'Agents',
    description: 'Compares text-to-SQL accuracy on the sample schemas.',
    createdBy: 'ml_platform',
    ageDays: 11,
    tags: ['agents', 'sql'],
  },
  {
    name: 'churn-classifier',
    type: 'Machine learning',
    description: 'Gradient boosting baseline for churn prediction.',
    createdBy: 'you@example.com',
    ageDays: 2,
    tags: ['classification'],
  },
  {
    name: 'demand-elasticity',
    type: 'Machine learning',
    description: 'Price elasticity model trained on order history.',
    createdBy: 'retail_analytics',
    ageDays: 8,
    tags: ['regression', 'pricing'],
  },
  {
    name: 'fraud-signals',
    type: 'Machine learning',
    description: 'Feature importance study for fraudulent transactions.',
    createdBy: 'platform_team',
    ageDays: 14,
    tags: ['fraud', 'features'],
  },
  {
    name: 'household-segmentation',
    type: 'Machine learning',
    description: 'K-means clustering of household purchasing behaviour.',
    createdBy: 'retail_analytics',
    ageDays: 21,
    tags: ['clustering'],
  },
  {
    name: 'trip-demand-forecast',
    type: 'Forecasting',
    description: 'Daily taxi demand forecast with seasonality.',
    createdBy: 'mobility_team',
    ageDays: 4,
    tags: ['forecasting', 'taxi'],
  },
  {
    name: 'inventory-replenishment',
    type: 'Forecasting',
    description: 'Six-week replenishment forecast per warehouse.',
    createdBy: 'analytics_engineering',
    ageDays: 9,
    tags: ['forecasting', 'inventory'],
  },
  {
    name: 'weekly-sales-forecast',
    type: 'Forecasting',
    description: 'Weekly aggregate sales forecast with holiday effects.',
    createdBy: 'you@example.com',
    ageDays: 17,
    tags: ['forecasting', 'sales'],
  },
  {
    name: 'lead-scoring',
    type: 'Machine learning',
    description: 'Lead scoring model for the marketing funnel.',
    createdBy: 'ml_platform',
    ageDays: 26,
    tags: ['classification', 'marketing'],
  },
];

const daysAgoIso = (days: number): string => new Date(Date.now() - days * 24 * 3600_000).toISOString();

const buildExperiments = (): ExperimentRow[] =>
  EXPERIMENT_SEED.map((seed, index) => ({
    id: `experiment-${index + 1}`,
    name: seed.name,
    type: seed.type,
    description: seed.description,
    createdBy: seed.createdBy,
    createdAt: daysAgoIso(seed.ageDays + 5),
    modifiedAt: daysAgoIso(seed.ageDays),
    tags: seed.tags,
    favorite: false,
  }));

export interface ExperimentsState {
  experiments: ExperimentRow[];
  toggleFavorite: (id: string) => void;
  deleteExperiment: (id: string) => void;
  createExperiment: (input: { name: string; type: ExperimentType; description: string }) => void;
}

export const useExperimentsStore = create<ExperimentsState>((set) => ({
  experiments: buildExperiments(),
  toggleFavorite: (id) =>
    set((state) => ({
      experiments: state.experiments.map((experiment) =>
        experiment.id === id ? { ...experiment, favorite: !experiment.favorite } : experiment,
      ),
    })),
  deleteExperiment: (id) =>
    set((state) => ({ experiments: state.experiments.filter((experiment) => experiment.id !== id) })),
  createExperiment: (input) =>
    set((state) => {
      const now = new Date().toISOString();
      return {
        experiments: [
          {
            id: `experiment-created-${state.experiments.length + 1}`,
            name: input.name,
            type: input.type,
            description: input.description || 'Newly created experiment.',
            createdBy: 'you@example.com',
            createdAt: now,
            modifiedAt: now,
            tags: [],
            favorite: false,
          },
          ...state.experiments,
        ],
      };
    }),
}));

/** 标签页与类型过滤共用的类型清单。 */
export const EXPERIMENT_TYPES: ExperimentType[] = ['Agents', 'Machine learning', 'Forecasting'];

/** 筛选面板里的标签清单（来自 mock 数据，去重后排序）。 */
export const EXPERIMENT_TAGS = Array.from(new Set(EXPERIMENT_SEED.flatMap((seed) => seed.tags))).sort();
