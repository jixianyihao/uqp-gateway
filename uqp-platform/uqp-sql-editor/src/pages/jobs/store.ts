/**
 * Jobs & Pipelines（`/jobs`）与 Runs（`/jobs/runs`）两个标签页共用的 mock 数据。
 *
 * 页面骨架与文案按 `.refs/jobs.md` / `.refs/runs.md` 采集到的结构实现；
 * 表格里的每一行都是为了让搜索、单选组、Tags / Run as 多选、日期区间、状态筛选、
 * Customize columns 这些控件真的生效而补的（参考页面的工作区本身没有任务数据）。
 */

import { create } from 'zustand';
import { CURRENT_USER, daysAgo } from '../../store/seed';

export type JobType = 'Job' | 'ETL pipeline' | 'Ingestion pipeline';

export type RunStatus = 'Succeeded' | 'Failed' | 'Skipped' | 'Running' | 'Cancelled';

export interface JobRow {
  id: string;
  name: string;
  type: JobType;
  tags: string[];
  /** 运行身份（run as）。 */
  runAs: string;
  createdBy: string;
  location: string;
  tasks: number;
  compute: string;
  trigger: string;
  triggerDetails: string;
  /** 最近几次运行的状态，用于 Recent runs 列的状态点序列。 */
  recentRuns: RunStatus[];
  favorite: boolean;
}

export interface RunRow {
  id: string;
  jobId: string;
  jobName: string;
  jobType: JobType;
  runAs: string;
  startedAt: string;
  endedAt: string;
  /** Schedule / Manual / API / Continuous。 */
  launchedBy: string;
  durationMs: number;
  status: RunStatus;
  errorCode: string | null;
  parameters: string[];
}

interface JobSeed {
  id: string;
  name: string;
  type: JobType;
  tags: string[];
  runAs: string;
  createdBy: string;
  location: string;
  tasks: number;
  compute: string;
  trigger: string;
  triggerDetails: string;
  recentRuns: RunStatus[];
  favorite?: boolean;
}

interface RunSeed {
  id: string;
  job: string;
  type: JobType;
  runAs: string;
  /** 相对现在的偏移（天 / 时 / 分）。 */
  days: number;
  hours: number;
  minutes: number;
  durationMs: number;
  launchedBy: string;
  status: RunStatus;
  errorCode: string | null;
  parameters: string[];
}

const JOB_SEEDS: JobSeed[] = [
  {
    id: '4f9c1e2a7b8d4c60',
    name: 'daily-revenue-refresh',
    type: 'ETL pipeline',
    tags: ['analytics', 'prod'],
    runAs: CURRENT_USER.email,
    createdBy: CURRENT_USER.email,
    location: '/Workspace/Shared/analytics/daily-revenue-refresh',
    tasks: 4,
    compute: 'Serverless',
    trigger: 'Daily',
    triggerDetails: 'At 02:00, UTC',
    recentRuns: ['Succeeded', 'Succeeded', 'Failed', 'Succeeded', 'Succeeded'],
    favorite: true,
  },
  {
    id: 'a71d3b5c9e0f4712',
    name: 'customer-360-sync',
    type: 'Ingestion pipeline',
    tags: ['analytics', 'crm'],
    runAs: 'data_platform',
    createdBy: 'data_platform',
    location: '/Workspace/Shared/ingestion/customer-360-sync',
    tasks: 2,
    compute: 'Serverless',
    trigger: 'Hourly',
    triggerDetails: 'At 15 minutes past the hour',
    recentRuns: ['Succeeded', 'Succeeded', 'Succeeded', 'Succeeded', 'Failed'],
  },
  {
    id: '18b6c4d2e5f73091',
    name: 'nightly-orders-aggregation',
    type: 'ETL pipeline',
    tags: ['etl', 'prod'],
    runAs: 'analytics_engineering',
    createdBy: 'analytics_engineering',
    location: '/Workspace/Shared/analytics/nightly-orders-aggregation',
    tasks: 6,
    compute: 'ETL cluster',
    trigger: 'Daily',
    triggerDetails: 'At 01:30, UTC',
    recentRuns: ['Succeeded', 'Succeeded', 'Succeeded', 'Succeeded', 'Succeeded'],
  },
  {
    id: 'c30e8a1f6b2d9457',
    name: 'salesforce-contacts-ingest',
    type: 'Ingestion pipeline',
    tags: ['crm', 'prod'],
    runAs: 'data_platform',
    createdBy: 'retail_analytics',
    location: '/Workspace/Shared/ingestion/salesforce-contacts-ingest',
    tasks: 3,
    compute: 'Serverless',
    trigger: 'File arrival',
    triggerDetails: 'Triggered when new files land',
    recentRuns: ['Succeeded', 'Succeeded', 'Failed', 'Succeeded', 'Succeeded'],
  },
  {
    id: 'e59f2c7b4a1d0683',
    name: 'weekly-finance-close',
    type: 'Job',
    tags: ['critical', 'finance'],
    runAs: 'finance_team',
    createdBy: 'finance_team',
    location: '/Workspace/Users/finance_team/weekly-finance-close',
    tasks: 9,
    compute: 'Job cluster',
    trigger: 'Weekly',
    triggerDetails: 'On Sundays at 23:00, UTC',
    recentRuns: ['Succeeded', 'Succeeded', 'Succeeded', 'Failed', 'Succeeded'],
  },
  {
    id: '72d4b9e0c3a685f1',
    name: 'ml-feature-refresh',
    type: 'ETL pipeline',
    tags: ['ml', 'prod'],
    runAs: CURRENT_USER.email,
    createdBy: CURRENT_USER.email,
    location: '/Workspace/Users/you@example.com/ml-feature-refresh',
    tasks: 5,
    compute: 'Serverless',
    trigger: 'Daily',
    triggerDetails: 'At 03:15, UTC',
    recentRuns: ['Succeeded', 'Succeeded', 'Succeeded', 'Succeeded', 'Succeeded'],
    favorite: true,
  },
  {
    id: 'b85a3f6d1e927c40',
    name: 'marketing-attribution',
    type: 'Job',
    tags: ['marketing'],
    runAs: 'marketing_team',
    createdBy: 'marketing_team',
    location: '/Workspace/Users/marketing_team/marketing-attribution',
    tasks: 2,
    compute: 'Job cluster',
    trigger: 'Manual',
    triggerDetails: 'Runs on demand',
    recentRuns: ['Succeeded', 'Failed', 'Succeeded', 'Succeeded', 'Succeeded'],
  },
  {
    id: '9c17e4b8d0a362f5',
    name: 'shopify-orders-landing',
    type: 'Ingestion pipeline',
    tags: ['prod', 'retail'],
    runAs: 'data_platform',
    createdBy: 'retail_analytics',
    location: '/Workspace/Shared/ingestion/shopify-orders-landing',
    tasks: 4,
    compute: 'Serverless',
    trigger: 'File arrival',
    triggerDetails: 'Triggered when new files land',
    recentRuns: ['Succeeded', 'Succeeded', 'Succeeded', 'Succeeded', 'Succeeded'],
  },
  {
    id: 'd26b5f0a9c7e4183',
    name: 'kafka-stream-monitor',
    type: 'Job',
    tags: ['critical', 'streaming'],
    runAs: 'platform_team',
    createdBy: 'platform_team',
    location: '/Workspace/Shared/platform/kafka-stream-monitor',
    tasks: 1,
    compute: 'All-purpose cluster',
    trigger: 'Continuous',
    triggerDetails: 'Always running',
    recentRuns: ['Running', 'Succeeded', 'Succeeded', 'Failed', 'Succeeded'],
  },
  {
    id: 'f03a7c2e5d914b68',
    name: 'inventory-snapshot',
    type: 'Job',
    tags: ['retail'],
    runAs: 'retail_analytics',
    createdBy: 'retail_analytics',
    location: '/Workspace/Users/retail_analytics/inventory-snapshot',
    tasks: 3,
    compute: 'Job cluster',
    trigger: 'Daily',
    triggerDetails: 'At 06:00, UTC',
    recentRuns: ['Succeeded', 'Succeeded', 'Succeeded', 'Succeeded', 'Succeeded'],
  },
  {
    id: '14e9b7d3c8a250f6',
    name: 'churn-model-training',
    type: 'Job',
    tags: ['critical', 'ml'],
    runAs: CURRENT_USER.email,
    createdBy: CURRENT_USER.email,
    location: '/Workspace/Users/you@example.com/churn-model-training',
    tasks: 7,
    compute: 'ML cluster',
    trigger: 'Weekly',
    triggerDetails: 'On Mondays at 04:00, UTC',
    recentRuns: ['Succeeded', 'Failed', 'Succeeded', 'Succeeded', 'Succeeded'],
  },
  {
    id: '6b8d0f4a1c35e729',
    name: 'google-ads-spend-import',
    type: 'Ingestion pipeline',
    tags: ['marketing'],
    runAs: 'marketing_team',
    createdBy: 'marketing_team',
    location: '/Workspace/Shared/ingestion/google-ads-spend-import',
    tasks: 2,
    compute: 'Serverless',
    trigger: 'Daily',
    triggerDetails: 'At 05:30, UTC',
    recentRuns: ['Succeeded', 'Succeeded', 'Succeeded', 'Succeeded', 'Succeeded'],
  },
  {
    id: '2e5c7a90d3f614b8',
    name: 'hourly-clickstream-aggregate',
    type: 'ETL pipeline',
    tags: ['analytics', 'streaming'],
    runAs: 'mobility_team',
    createdBy: 'mobility_team',
    location: '/Workspace/Shared/analytics/hourly-clickstream-aggregate',
    tasks: 5,
    compute: 'Serverless',
    trigger: 'Hourly',
    triggerDetails: 'At 10 minutes past the hour',
    recentRuns: ['Succeeded', 'Succeeded', 'Succeeded', 'Failed', 'Succeeded'],
  },
  {
    id: '8a1f6b3d0e92c547',
    name: 'support-tickets-etl',
    type: 'ETL pipeline',
    tags: ['support'],
    runAs: 'analytics_engineering',
    createdBy: 'analytics_engineering',
    location: '/Workspace/Shared/analytics/support-tickets-etl',
    tasks: 3,
    compute: 'ETL cluster',
    trigger: 'Daily',
    triggerDetails: 'At 00:45, UTC',
    recentRuns: ['Succeeded', 'Succeeded', 'Succeeded', 'Succeeded', 'Succeeded'],
  },
  {
    id: '5c9e2d7b0a463f18',
    name: 'finance-forecast-notebook',
    type: 'Job',
    tags: ['finance'],
    runAs: 'finance_team',
    createdBy: 'finance_team',
    location: '/Workspace/Users/finance_team/finance-forecast-notebook',
    tasks: 1,
    compute: 'Job cluster',
    trigger: 'Manual',
    triggerDetails: 'Runs on demand',
    recentRuns: ['Succeeded', 'Succeeded', 'Failed', 'Succeeded', 'Succeeded'],
  },
  {
    id: 'ab4e8c1d7f392065',
    name: 'postgres-cdc-to-lake',
    type: 'Ingestion pipeline',
    tags: ['critical', 'prod'],
    runAs: 'platform_team',
    createdBy: 'platform_team',
    location: '/Workspace/Shared/ingestion/postgres-cdc-to-lake',
    tasks: 6,
    compute: 'All-purpose cluster',
    trigger: 'Continuous',
    triggerDetails: 'Always running',
    recentRuns: ['Succeeded', 'Running', 'Succeeded', 'Succeeded', 'Succeeded'],
  },
];

const RUN_SEEDS: RunSeed[] = [
  {
    id: '7c1a94d5e2b3608f',
    job: 'churn-model-training',
    type: 'Job',
    runAs: CURRENT_USER.email,
    days: 0,
    hours: 1,
    minutes: 20,
    durationMs: 3_960_000,
    launchedBy: 'Schedule',
    status: 'Succeeded',
    errorCode: null,
    parameters: ['as_of=2026-12-09', 'sample_rate=1.0'],
  },
  {
    id: 'e4b802f7a1c56930',
    job: 'daily-revenue-refresh',
    type: 'ETL pipeline',
    runAs: CURRENT_USER.email,
    days: 0,
    hours: 4,
    minutes: 5,
    durationMs: 1_240_000,
    launchedBy: 'Schedule',
    status: 'Succeeded',
    errorCode: null,
    parameters: ['date=2026-12-09'],
  },
  {
    id: '0d6f3a9c5e284b71',
    job: 'customer-360-sync',
    type: 'Ingestion pipeline',
    runAs: 'data_platform',
    days: 0,
    hours: 5,
    minutes: 40,
    durationMs: 420_000,
    launchedBy: 'Schedule',
    status: 'Failed',
    errorCode: 'INVALID_STATE',
    parameters: ['source=salesforce'],
  },
  {
    id: '3b95e1a7d0f642c8',
    job: 'hourly-clickstream-aggregate',
    type: 'ETL pipeline',
    runAs: 'mobility_team',
    days: 0,
    hours: 6,
    minutes: 10,
    durationMs: 610_000,
    launchedBy: 'Schedule',
    status: 'Succeeded',
    errorCode: null,
    parameters: ['window=1h'],
  },
  {
    id: '9c27d5b8e1a460f3',
    job: 'postgres-cdc-to-lake',
    type: 'Ingestion pipeline',
    runAs: 'platform_team',
    days: 0,
    hours: 7,
    minutes: 0,
    durationMs: 7_200_000,
    launchedBy: 'Continuous',
    status: 'Running',
    errorCode: null,
    parameters: ['slot=primary'],
  },
  {
    id: '6f04b8d2a3e751c9',
    job: 'kafka-stream-monitor',
    type: 'Job',
    runAs: 'platform_team',
    days: 0,
    hours: 9,
    minutes: 30,
    durationMs: 1_850_000,
    launchedBy: 'Continuous',
    status: 'Succeeded',
    errorCode: null,
    parameters: ['topic=events'],
  },
  {
    id: '2a7e6c9f0b134d58',
    job: 'nightly-orders-aggregation',
    type: 'ETL pipeline',
    runAs: 'analytics_engineering',
    days: 1,
    hours: 0,
    minutes: 15,
    durationMs: 2_310_000,
    launchedBy: 'Schedule',
    status: 'Succeeded',
    errorCode: null,
    parameters: ['date=2026-12-08'],
  },
  {
    id: 'd31b7f5a9c204e86',
    job: 'weekly-finance-close',
    type: 'Job',
    runAs: 'finance_team',
    days: 1,
    hours: 1,
    minutes: 45,
    durationMs: 640_000,
    launchedBy: 'Schedule',
    status: 'Skipped',
    errorCode: 'JOB_RUN_SKIPPED',
    parameters: ['period=2026-W49'],
  },
  {
    id: 'f28c0a4d6e935b17',
    job: 'ml-feature-refresh',
    type: 'ETL pipeline',
    runAs: CURRENT_USER.email,
    days: 1,
    hours: 3,
    minutes: 0,
    durationMs: 1_060_000,
    launchedBy: 'Schedule',
    status: 'Succeeded',
    errorCode: null,
    parameters: ['features=v3'],
  },
  {
    id: '5e93d7b0a2c684f1',
    job: 'marketing-attribution',
    type: 'Job',
    runAs: 'marketing_team',
    days: 1,
    hours: 4,
    minutes: 25,
    durationMs: 380_000,
    launchedBy: 'Manual',
    status: 'Failed',
    errorCode: 'BAD_REQUEST',
    parameters: ['window=7d'],
  },
  {
    id: '8b41e6d9c3f072a5',
    job: 'shopify-orders-landing',
    type: 'Ingestion pipeline',
    runAs: 'data_platform',
    days: 1,
    hours: 6,
    minutes: 0,
    durationMs: 930_000,
    launchedBy: 'File arrival',
    status: 'Succeeded',
    errorCode: null,
    parameters: ['source=shopify'],
  },
  {
    id: '4a7f0b3e7d591c26',
    job: 'inventory-snapshot',
    type: 'Job',
    runAs: 'retail_analytics',
    days: 1,
    hours: 8,
    minutes: 20,
    durationMs: 2_050_000,
    launchedBy: 'Schedule',
    status: 'Succeeded',
    errorCode: null,
    parameters: ['full_refresh=false'],
  },
  {
    id: '1c9e5a8d0b347f62',
    job: 'google-ads-spend-import',
    type: 'Ingestion pipeline',
    runAs: 'marketing_team',
    days: 1,
    hours: 10,
    minutes: 5,
    durationMs: 520_000,
    launchedBy: 'Schedule',
    status: 'Skipped',
    errorCode: 'JOB_RUN_SKIPPED',
    parameters: ['source=google-ads'],
  },
  {
    id: '73d2e6b9f4a058c3',
    job: 'support-tickets-etl',
    type: 'ETL pipeline',
    runAs: 'analytics_engineering',
    days: 1,
    hours: 11,
    minutes: 30,
    durationMs: 1_780_000,
    launchedBy: 'Schedule',
    status: 'Succeeded',
    errorCode: null,
    parameters: ['date=2026-12-08'],
  },
  {
    id: 'b6e0a3c8d1f74952',
    job: 'salesforce-contacts-ingest',
    type: 'Ingestion pipeline',
    runAs: 'data_platform',
    days: 2,
    hours: 0,
    minutes: 10,
    durationMs: 310_000,
    launchedBy: 'File arrival',
    status: 'Failed',
    errorCode: 'RESOURCE_DOES_NOT_EXIST',
    parameters: ['source=salesforce', 'object=Contact'],
  },
  {
    id: '904c7e2f5a136b8d',
    job: 'finance-forecast-notebook',
    type: 'Job',
    runAs: 'finance_team',
    days: 2,
    hours: 2,
    minutes: 45,
    durationMs: 4_500_000,
    launchedBy: 'Manual',
    status: 'Succeeded',
    errorCode: null,
    parameters: ['horizon=12m'],
  },
  {
    id: '2f8b5d0a6c937e41',
    job: 'daily-revenue-refresh',
    type: 'ETL pipeline',
    runAs: CURRENT_USER.email,
    days: 2,
    hours: 5,
    minutes: 15,
    durationMs: 1_190_000,
    launchedBy: 'Schedule',
    status: 'Succeeded',
    errorCode: null,
    parameters: ['date=2026-12-07'],
  },
  {
    id: '6a3c9f1e8b204d75',
    job: 'churn-model-training',
    type: 'Job',
    runAs: CURRENT_USER.email,
    days: 2,
    hours: 7,
    minutes: 40,
    durationMs: 3_400_000,
    launchedBy: 'Schedule',
    status: 'Failed',
    errorCode: 'TIMEOUT',
    parameters: ['as_of=2026-12-07'],
  },
  {
    id: 'd70b4e8c2a956f13',
    job: 'customer-360-sync',
    type: 'Ingestion pipeline',
    runAs: 'data_platform',
    days: 2,
    hours: 9,
    minutes: 0,
    durationMs: 480_000,
    launchedBy: 'Schedule',
    status: 'Succeeded',
    errorCode: null,
    parameters: ['source=salesforce'],
  },
  {
    id: 'e51f7a0c3b684d29',
    job: 'hourly-clickstream-aggregate',
    type: 'ETL pipeline',
    runAs: 'mobility_team',
    days: 2,
    hours: 11,
    minutes: 55,
    durationMs: 700_000,
    launchedBy: 'Schedule',
    status: 'Succeeded',
    errorCode: null,
    parameters: ['window=1h'],
  },
];

const buildJobs = (): JobRow[] =>
  JOB_SEEDS.map((seed) => ({
    id: seed.id,
    name: seed.name,
    type: seed.type,
    tags: seed.tags,
    runAs: seed.runAs,
    createdBy: seed.createdBy,
    location: seed.location,
    tasks: seed.tasks,
    compute: seed.compute,
    trigger: seed.trigger,
    triggerDetails: seed.triggerDetails,
    recentRuns: seed.recentRuns,
    favorite: seed.favorite ?? false,
  }));

const buildRuns = (): RunRow[] => {
  const jobIdByName = new Map(JOB_SEEDS.map((seed) => [seed.name, seed.id]));
  return RUN_SEEDS.map((seed) => {
    const startedAt = daysAgo(seed.days, seed.hours, seed.minutes);
    const endedAt = new Date(new Date(startedAt).getTime() + seed.durationMs).toISOString();
    return {
      id: seed.id,
      jobId: jobIdByName.get(seed.job) ?? seed.job,
      jobName: seed.job,
      jobType: seed.type,
      runAs: seed.runAs,
      startedAt,
      endedAt,
      launchedBy: seed.launchedBy,
      durationMs: seed.durationMs,
      status: seed.status,
      errorCode: seed.errorCode,
      parameters: seed.parameters,
    };
  });
};

export interface JobsRunsState {
  jobs: JobRow[];
  runs: RunRow[];
  toggleJobFavorite: (id: string) => void;
}

export const useJobsRunsStore = create<JobsRunsState>((set) => ({
  jobs: buildJobs(),
  runs: buildRuns(),
  toggleJobFavorite: (id) =>
    set((state) => ({
      jobs: state.jobs.map((job) => (job.id === id ? { ...job, favorite: !job.favorite } : job)),
    })),
}));

/** 「Create new」折叠区与 `Create` 下拉菜单里的三个入口。 */
export const CREATE_ENTRIES: Array<{ type: JobType; description: string }> = [
  { type: 'Ingestion pipeline', description: 'Ingest data from apps, databases and files' },
  { type: 'ETL pipeline', description: 'Build ETL pipelines using SQL and Python' },
  { type: 'Job', description: 'Orchestrate notebooks, pipelines, queries and more' },
];

/** `Create` 下拉菜单里的三个入口（文案与参考里采集到的一致，与折叠区略有差别）。 */
export const CREATE_MENU_ENTRIES: Array<{ type: JobType; description: string }> = [
  { type: 'Job', description: 'Orchestrate notebooks, pipelines, queries and more' },
  { type: 'ETL pipeline', description: 'Build ETL pipelines using SQL and Python' },
  {
    type: 'Ingestion pipeline',
    description: 'Ingest data from popular apps, databases and file sources',
  },
];

export const RUN_STATUSES: RunStatus[] = ['Succeeded', 'Failed', 'Skipped', 'Running', 'Cancelled'];

/** 直方图图例里的三个系列。 */
export const HISTOGRAM_SERIES: RunStatus[] = ['Failed', 'Skipped', 'Succeeded'];

export const isPipeline = (type: JobType): boolean => type !== 'Job';
