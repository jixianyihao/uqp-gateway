/**
 * Marketplace 页的 mock 数据与本地状态。
 *
 * 「Staff picks」「Apps」里出现的产品名与供应方来自 `.refs/marketplace.md` 的采集样本；
 * 其余产品、描述、分类、更新时间，以及「Featured providers」里的供应方介绍，都是按
 * 同样形态补齐的 mock。原版的产品详情页与行内菜单未采集，这里没有对应字段。
 */

import { create } from 'zustand';

export type ProductType = 'App' | 'Agent skill' | 'Dataset' | 'AI function';

export const PRODUCT_TYPES: ProductType[] = ['App', 'Agent skill', 'Dataset', 'AI function'];

export const CATEGORIES = [
  'Financial',
  'Media',
  'Health and life sciences',
  'Retail',
  'Transportation and logistics',
  'Advertising',
  'Developer tools',
] as const;

export type MarketplaceCategory = (typeof CATEGORIES)[number];

export interface MarketplaceProduct {
  id: string;
  name: string;
  provider: string;
  description: string;
  type: ProductType;
  category: MarketplaceCategory;
  free: boolean;
  /** ISO 时间；卡片里显示相对时间。 */
  updatedAt: string;
  staffPick: boolean;
  popular: boolean;
}

export interface MarketplaceProvider {
  id: string;
  name: string;
  description: string;
  categories: MarketplaceCategory[];
}

interface ProductSeed {
  name: string;
  provider: string;
  description: string;
  type: ProductType;
  category: MarketplaceCategory;
  free?: boolean;
  /** 距今天数，决定「New or recently updated」分区。 */
  ageDays: number;
  staffPick?: boolean;
  popular?: boolean;
}

/* 「Staff picks」里的 4 个采集样本 + Apps 分区里的 2 个采集样本，其余按同样形态补齐。 */
const PRODUCT_SEEDS: ProductSeed[] = [
  {
    name: 'Daily Weather Observations | NOAA',
    provider: 'Rearc',
    description: 'Daily weather observations from the National Oceanic and Atmospheric Administration.',
    type: 'Dataset',
    category: 'Media',
    free: true,
    ageDays: 12,
    staffPick: true,
  },
  {
    name: 'FactSet Fundamentals',
    provider: 'FactSet',
    description: 'Company fundamentals, financials and estimates sourced from FactSet.',
    type: 'Dataset',
    category: 'Financial',
    ageDays: 20,
    staffPick: true,
  },
  {
    name: 'AI Ready Data',
    provider: 'S&P Global Energy',
    description: 'Curated, AI ready energy datasets published by S&P Global.',
    type: 'Dataset',
    category: 'Financial',
    ageDays: 30,
    staffPick: true,
  },
  {
    name: 'Healthcare Map via Delta Sharing',
    provider: 'Komodo Health',
    description: 'De-identified healthcare location data shared through Delta Sharing.',
    type: 'Dataset',
    category: 'Health and life sciences',
    ageDays: 45,
    staffPick: true,
  },
  {
    name: 'Stripe Payments Add-on',
    provider: 'Stripe',
    description: 'Connect Stripe payments to your Databricks workspace and reconcile daily settlement files.',
    type: 'App',
    category: 'Financial',
    ageDays: 6,
    staffPick: true,
  },
  {
    name: 'Trade Desk Audience Sync',
    provider: 'The Trade Desk',
    description: 'Sync audience segments between Databricks tables and The Trade Desk.',
    type: 'App',
    category: 'Advertising',
    ageDays: 9,
    staffPick: true,
  },
  {
    name: 'StewardOps: AI Accelerated Metadata Generation',
    provider: 'Slalom',
    description: 'Generate business descriptions and data classifications for Unity Catalog objects.',
    type: 'App',
    category: 'Developer tools',
    free: true,
    ageDays: 3,
  },
  {
    name: 'Honeycomb Maps',
    provider: 'Honeycomb Maps',
    description: 'Embed interactive store and market maps directly in your dashboards.',
    type: 'App',
    category: 'Retail',
    ageDays: 25,
  },
  {
    name: 'dbt Semantic Layer',
    provider: 'dbt Labs',
    description: 'Query governed dbt semantic models from SQL and AI agents.',
    type: 'App',
    category: 'Developer tools',
    free: true,
    ageDays: 40,
  },
  {
    name: 'Fivetran Automated Data Movement',
    provider: 'Fivetran',
    description: 'Move data into Unity Catalog with managed connectors and schema drift handling.',
    type: 'App',
    category: 'Developer tools',
    ageDays: 55,
  },
  {
    name: 'Cotality Property Insights',
    provider: 'Cotality',
    description: 'Property valuations and market trends for your portfolio dashboards.',
    type: 'App',
    category: 'Retail',
    ageDays: 18,
  },
  {
    name: 'IQVIA Medical Insights',
    provider: 'IQVIA',
    description: 'Prescription, trial and therapy insights delivered as governed tables.',
    type: 'App',
    category: 'Health and life sciences',
    ageDays: 33,
  },
  {
    name: 'Genie Space Insights',
    provider: 'Databricks',
    description: 'Ask questions over Genie spaces and monitor the answers your teams rely on.',
    type: 'App',
    category: 'Developer tools',
    free: true,
    ageDays: 2,
  },
  {
    name: 'Notebook Performance Advisor',
    provider: 'Databricks',
    description: 'Find slow queries and recommend cheaper warehouse and cluster settings.',
    type: 'App',
    category: 'Developer tools',
    free: true,
    ageDays: 5,
  },
  {
    name: 'Weather Briefing Agent',
    provider: 'Rearc',
    description: 'An agent skill that turns observation tables into a daily weather briefing.',
    type: 'Agent skill',
    category: 'Media',
    free: true,
    ageDays: 8,
  },
  {
    name: 'Earnings Summary Agent',
    provider: 'FactSet',
    description: 'Summarise earnings releases and analyst revisions for watched tickers.',
    type: 'Agent skill',
    category: 'Financial',
    ageDays: 15,
  },
  {
    name: 'Energy Market Analyst',
    provider: 'S&P Global Energy',
    description: 'Explains commodity movements and highlights the affected products.',
    type: 'Agent skill',
    category: 'Financial',
    ageDays: 26,
  },
  {
    name: 'Clinical Trial Watch',
    provider: 'Komodo Health',
    description: 'Tracks trial status changes and the sites that enrol the most patients.',
    type: 'Agent skill',
    category: 'Health and life sciences',
    ageDays: 38,
  },
  {
    name: 'Ad Campaign Auditor',
    provider: 'The Trade Desk',
    description: 'Reviews campaign setup and flags spend that is unlikely to convert.',
    type: 'Agent skill',
    category: 'Advertising',
    free: true,
    ageDays: 10,
  },
  {
    name: 'Unity Catalog Lineage Agent',
    provider: 'Databricks',
    description: 'Answers lineage questions across catalogs, schemas and downstream dashboards.',
    type: 'Agent skill',
    category: 'Developer tools',
    free: true,
    ageDays: 4,
  },
  {
    name: 'Route Optimization Assistant',
    provider: 'DHL',
    description: 'Compares routes against freight rate tables and suggests cheaper lanes.',
    type: 'Agent skill',
    category: 'Transportation and logistics',
    ageDays: 60,
  },
  {
    name: 'Global Property Index',
    provider: 'Cotality',
    description: 'Valuation and property type index for major markets worldwide.',
    type: 'Dataset',
    category: 'Retail',
    ageDays: 21,
    popular: true,
  },
  {
    name: 'Retail Foot Traffic Analytics',
    provider: 'Cotality',
    description: 'Aggregated foot traffic and catchment demographics around store estates.',
    type: 'Dataset',
    category: 'Retail',
    ageDays: 70,
  },
  {
    name: 'Prescription Trends',
    provider: 'IQVIA',
    description: 'Monthly prescription volumes by therapy area and geography.',
    type: 'Dataset',
    category: 'Health and life sciences',
    free: true,
    ageDays: 14,
    popular: true,
  },
  {
    name: 'Clinical Trial Landscape',
    provider: 'IQVIA',
    description: 'Active trial registry with phase, sponsor and indication coverage.',
    type: 'Dataset',
    category: 'Health and life sciences',
    ageDays: 50,
  },
  {
    name: 'Global Equity Fundamentals',
    provider: 'FactSet',
    description: 'Standardised income statement, balance sheet and cash flow history.',
    type: 'Dataset',
    category: 'Financial',
    ageDays: 11,
    popular: true,
  },
  {
    name: 'Company Estimates Feed',
    provider: 'FactSet',
    description: 'Consensus estimates with revision history for covered companies.',
    type: 'Dataset',
    category: 'Financial',
    free: true,
    ageDays: 28,
  },
  {
    name: 'Programmatic Ad Spend Benchmarks',
    provider: 'The Trade Desk',
    description: 'Spend and CPM benchmarks by channel, region and device.',
    type: 'Dataset',
    category: 'Advertising',
    free: true,
    ageDays: 19,
    popular: true,
  },
  {
    name: 'Audience Segment Library',
    provider: 'The Trade Desk',
    description: 'Ready made segments with reach estimates and overlap.',
    type: 'Dataset',
    category: 'Advertising',
    ageDays: 65,
  },
  {
    name: 'Retail Payments Benchmarks',
    provider: 'Stripe',
    description: 'Payment mix, authorisation rates and basket sizes by vertical.',
    type: 'Dataset',
    category: 'Financial',
    ageDays: 44,
  },
  {
    name: 'Chargeback Insights',
    provider: 'Stripe',
    description: 'Chargeback reasons and issuer performance for your processed payments.',
    type: 'Dataset',
    category: 'Financial',
    free: true,
    ageDays: 7,
  },
  {
    name: 'Streaming Audio Trends',
    provider: 'Spotify',
    description: 'Audio streaming hours, genre mix and playlist reach.',
    type: 'Dataset',
    category: 'Media',
    free: true,
    ageDays: 16,
    popular: true,
  },
  {
    name: 'Podcast Market Share',
    provider: 'Spotify',
    description: 'Podcast downloads and advertiser supported episode statistics.',
    type: 'Dataset',
    category: 'Media',
    ageDays: 75,
  },
  {
    name: 'Public Web Index',
    provider: 'Google Cloud',
    description: 'Sampled public web index for entity and content enrichment.',
    type: 'Dataset',
    category: 'Media',
    ageDays: 90,
  },
  {
    name: 'Parcel Delivery Index',
    provider: 'FedEx',
    description: 'Delivery performance index by lane, service level and season.',
    type: 'Dataset',
    category: 'Transportation and logistics',
    free: true,
    ageDays: 13,
    popular: true,
  },
  {
    name: 'Global Freight Rates',
    provider: 'DHL',
    description: 'Spot and contract freight rates for the major trade lanes.',
    type: 'Dataset',
    category: 'Transportation and logistics',
    ageDays: 52,
  },
  {
    name: 'Online Grocery Basket Trends',
    provider: 'Instacart',
    description: 'Basket composition and substitution trends for online grocery.',
    type: 'Dataset',
    category: 'Retail',
    free: true,
    ageDays: 22,
  },
  {
    name: 'Retail Media Benchmarks',
    provider: 'Instacart',
    description: 'Retail media spend, ROAS and audience reach by retailer.',
    type: 'Dataset',
    category: 'Retail',
    ageDays: 58,
  },
  {
    name: 'Schema Change Feed',
    provider: 'MongoDB',
    description: 'Schema evolution events for operational collections.',
    type: 'Dataset',
    category: 'Developer tools',
    free: true,
    ageDays: 24,
  },
  {
    name: 'System Tables Product Usage',
    provider: 'Databricks',
    description: 'Workspace level usage of every compute and AI product.',
    type: 'Dataset',
    category: 'Developer tools',
    free: true,
    ageDays: 1,
    popular: true,
  },
  {
    name: 'DBQL Assistant',
    provider: 'Databricks',
    description: 'Translates plain language questions into validated DBQL queries.',
    type: 'AI function',
    category: 'Developer tools',
    free: true,
    ageDays: 6,
  },
  {
    name: 'Hourly Climate Observations',
    provider: 'NOAA',
    description: 'Hourly temperature, pressure and humidity observations.',
    type: 'Dataset',
    category: 'Media',
    free: true,
    ageDays: 17,
  },
  {
    name: 'Population Health Signals',
    provider: 'Komodo Health',
    description: 'Aggregated disease burden signals by geography and demographic.',
    type: 'Dataset',
    category: 'Health and life sciences',
    ageDays: 41,
  },
  {
    name: 'Commodity Price Series',
    provider: 'S&P Global Energy',
    description: 'Daily spot and forward prices for the major energy commodities.',
    type: 'Dataset',
    category: 'Financial',
    free: true,
    ageDays: 23,
  },
  {
    name: 'Air Quality Observations',
    provider: 'Rearc',
    description: 'Sensor and satellite air quality observations with pollutant detail.',
    type: 'Dataset',
    category: 'Media',
    free: true,
    ageDays: 9,
    popular: true,
  },
  {
    name: 'dbt Semantic Metrics',
    provider: 'dbt Labs',
    description: 'Governed business metrics exposed as a SQL function.',
    type: 'AI function',
    category: 'Financial',
    free: true,
    ageDays: 34,
  },
  {
    name: 'Data Movement Audit Log',
    provider: 'Fivetran',
    description: 'Connector run history, syncs and schema drift events.',
    type: 'Dataset',
    category: 'Developer tools',
    free: true,
    ageDays: 48,
  },
  {
    name: 'Store Footfall Index',
    provider: 'Honeycomb Maps',
    description: 'Relative footfall index around store locations.',
    type: 'Dataset',
    category: 'Retail',
    ageDays: 29,
  },
  {
    name: 'Metadata Quality Scorecard',
    provider: 'Slalom',
    description: 'Data quality scores for freshness, completeness and documentation.',
    type: 'Dataset',
    category: 'Developer tools',
    free: true,
    ageDays: 31,
  },
  {
    name: 'Supply Path Analytics',
    provider: 'The Trade Desk',
    description: 'Cost and outcome breakdowns across the programmatic supply path.',
    type: 'Dataset',
    category: 'Advertising',
    ageDays: 36,
  },
];

const PROVIDER_SEEDS: Array<Omit<MarketplaceProvider, 'id'>> = [
  { name: 'Cotality', description: 'Property insights, valuations and retail foot traffic data.', categories: ['Retail'] },
  { name: 'FactSet', description: 'Financial data, fundamentals and company estimates.', categories: ['Financial'] },
  { name: 'IQVIA', description: 'Healthcare data across the pharmaceutical pipeline.', categories: ['Health and life sciences'] },
  { name: 'Stripe', description: 'Payments data and add-ons for revenue teams.', categories: ['Financial'] },
  {
    name: 'The Trade Desk',
    description: 'Programmatic advertising and supply path analytics.',
    categories: ['Advertising'],
  },
  { name: 'Rearc', description: 'Environmental and weather observation datasets.', categories: ['Media'] },
  { name: 'S&P Global Energy', description: 'Commodity, energy and market data.', categories: ['Financial'] },
  {
    name: 'Komodo Health',
    description: 'Population health and clinical trial data.',
    categories: ['Health and life sciences'],
  },
  { name: 'Slalom', description: 'Data and AI enablement apps for Databricks.', categories: ['Developer tools'] },
  { name: 'Honeycomb Maps', description: 'Location intelligence for retail networks.', categories: ['Retail'] },
  { name: 'Databricks', description: 'Apps, datasets and agent skills built by Databricks.', categories: ['Developer tools'] },
  { name: 'NOAA', description: 'Climate and weather observations.', categories: ['Media'] },
  { name: 'dbt Labs', description: 'dbt semantic layer and data transformation.', categories: ['Developer tools'] },
  { name: 'Fivetran', description: 'Automated data movement and connectors.', categories: ['Developer tools'] },
  { name: 'Google Cloud', description: 'Public datasets and BigQuery connectors.', categories: ['Media'] },
  { name: 'MongoDB', description: 'Operational data and schema change feeds.', categories: ['Developer tools'] },
  { name: 'Spotify', description: 'Audio, podcast and streaming audience data.', categories: ['Media'] },
  {
    name: 'FedEx',
    description: 'Parcel delivery and logistics performance data.',
    categories: ['Transportation and logistics'],
  },
  { name: 'DHL', description: 'Global freight rate and logistics data.', categories: ['Transportation and logistics'] },
  { name: 'Instacart', description: 'Online grocery and retail media benchmarks.', categories: ['Retail'] },
];

/** 「Featured providers」分区展示的供应方（原版采集到的 5 个）。 */
export const FEATURED_PROVIDERS = ['Cotality', 'FactSet', 'IQVIA', 'Stripe', 'The Trade Desk'];

const daysAgoIso = (days: number): string => new Date(Date.now() - days * 86_400_000).toISOString();

const slug = (value: string): string =>
  value
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, '-')
    .replace(/(^-|-$)/g, '');

export type MarketplaceSection =
  | {
      id: string;
      title: string;
      testId: string;
      viewAllLabel: string;
      kind: 'providers';
    }
  | {
      id: string;
      title: string;
      testId: string;
      viewAllLabel: string;
      kind: 'products';
      /** 未展开时最多显示几张卡片。 */
      preview: number;
      match: (product: MarketplaceProduct) => boolean;
    };

/** 页面自上而下的分区。顺序照 `.refs/marketplace.md`。 */
export const MARKETPLACE_SECTIONS: MarketplaceSection[] = [
  {
    id: 'featured-providers',
    title: 'Featured providers',
    testId: 'view-all-featured-providers',
    viewAllLabel: 'View all providers',
    kind: 'providers',
  },
  {
    id: 'staff-picks',
    title: 'Staff picks',
    testId: 'view-all-staff-picks',
    viewAllLabel: 'View all',
    kind: 'products',
    preview: 4,
    match: (product) => product.staffPick,
  },
  {
    id: 'apps',
    title: 'Apps',
    testId: 'view-all-apps',
    viewAllLabel: 'View all',
    kind: 'products',
    preview: 4,
    match: (product) => product.type === 'App',
  },
  {
    id: 'agent-skills',
    title: 'Agent skills',
    testId: 'view-all-agent-skills',
    viewAllLabel: 'View all',
    kind: 'products',
    preview: 4,
    match: (product) => product.type === 'Agent skill',
  },
  {
    id: 'popular',
    title: 'Popular',
    testId: 'view-all-popular',
    viewAllLabel: 'View all',
    kind: 'products',
    preview: 4,
    match: (product) => product.popular,
  },
  {
    id: 'free-and-instantly-available',
    title: 'Free and instantly available',
    testId: 'view-all-free-and-instantly-available',
    viewAllLabel: 'View all',
    kind: 'products',
    preview: 4,
    match: (product) => product.free,
  },
  {
    id: 'new-or-recently-updated',
    title: 'New or recently updated',
    testId: 'view-all-new-or-recently-updated',
    viewAllLabel: 'View all',
    kind: 'products',
    preview: 4,
    match: (product) => Date.now() - new Date(product.updatedAt).getTime() <= 30 * 86_400_000,
  },
  {
    id: 'financial',
    title: 'Financial',
    testId: 'view-all-financial',
    viewAllLabel: 'View all',
    kind: 'products',
    preview: 4,
    match: (product) => product.category === 'Financial',
  },
  {
    id: 'media',
    title: 'Media',
    testId: 'view-all-media',
    viewAllLabel: 'View all',
    kind: 'products',
    preview: 4,
    match: (product) => product.category === 'Media',
  },
  {
    id: 'health-and-life-sciences',
    title: 'Health and life sciences',
    testId: 'view-all-health-and-life-sciences',
    viewAllLabel: 'View all',
    kind: 'products',
    preview: 4,
    match: (product) => product.category === 'Health and life sciences',
  },
  {
    id: 'retail',
    title: 'Retail',
    testId: 'view-all-retail',
    viewAllLabel: 'View all',
    kind: 'products',
    preview: 4,
    match: (product) => product.category === 'Retail',
  },
  {
    id: 'transportation-and-logistics',
    title: 'Transportation and logistics',
    testId: 'view-all-transportation-and-logistics',
    viewAllLabel: 'View all',
    kind: 'products',
    preview: 4,
    match: (product) => product.category === 'Transportation and logistics',
  },
  {
    id: 'from-databricks',
    title: 'From Databricks',
    testId: 'view-all-from-databricks',
    viewAllLabel: 'View all',
    kind: 'products',
    preview: 4,
    match: (product) => product.provider === 'Databricks',
  },
];

export interface MarketplaceState {
  products: MarketplaceProduct[];
  providers: MarketplaceProvider[];
  /** 我已经发起过申请的产品 id。 */
  requests: string[];
  requestProduct: (productId: string) => void;
}

const buildProducts = (): MarketplaceProduct[] =>
  PRODUCT_SEEDS.map((seed, index) => ({
    id: `product-${index + 1}-${slug(seed.provider)}`,
    name: seed.name,
    provider: seed.provider,
    description: seed.description,
    type: seed.type,
    category: seed.category,
    free: seed.free ?? false,
    updatedAt: daysAgoIso(seed.ageDays),
    staffPick: seed.staffPick ?? false,
    popular: seed.popular ?? false,
  }));

const buildProviders = (): MarketplaceProvider[] =>
  PROVIDER_SEEDS.map((seed) => ({
    id: `provider-${slug(seed.name)}`,
    name: seed.name,
    description: seed.description,
    categories: seed.categories,
  }));

const PRODUCTS = buildProducts();
const ALL_PROVIDERS = buildProviders();

/** 预置两条已发起的申请。 */
const REQUEST_SEED_NAMES = ['FactSet Fundamentals', 'Notebook Performance Advisor'];

export const useMarketplaceStore = create<MarketplaceState>((set) => ({
  products: PRODUCTS,
  providers: ALL_PROVIDERS,
  requests: PRODUCTS.filter((product) => REQUEST_SEED_NAMES.includes(product.name)).map((product) => product.id),
  requestProduct: (productId) =>
    set((state) => (state.requests.includes(productId) ? state : { requests: [...state.requests, productId] })),
}));
