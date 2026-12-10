/**
 * Visual data prep 页（`/editor/designer-files`）的 mock 数据与本地状态。
 *
 * 原版采集时该工作区没有任何文件，参考笔记里只采到空态、标签页、过滤片与左侧筛选面板；
 * 表格列、行内控件与详情没有采集到。下面的表结构与全部行都是按原版形态自行设计的 mock。
 */

import { create } from 'zustand';

export type DesignerFileType = 'Designer file' | 'Imported file' | 'Recipe';

export interface DesignerFile {
  id: string;
  name: string;
  type: DesignerFileType;
  /** 来源表。 */
  source: string;
  /** ISO 时间；表格里用相对时间展示。 */
  modifiedAt: string;
  owner: string;
  location: string;
  certified: boolean;
  deprecated: boolean;
  favorite: boolean;
  sharedWithMe: boolean;
  domain: string;
}

interface FileSeed {
  name: string;
  type: DesignerFileType;
  source: string;
  /** 距今多少小时。 */
  ageHours: number;
  owner: string;
  certified?: boolean;
  deprecated?: boolean;
  favorite?: boolean;
  shared?: boolean;
}

const SEED_FILES: FileSeed[] = [
  {
    name: 'Bakehouse sales preparation',
    type: 'Designer file',
    source: 'samples.bakehouse.sales_transactions',
    ageHours: 4,
    owner: 'you@example.com',
    favorite: true,
  },
  {
    name: 'Customer 360 clean-up',
    type: 'Designer file',
    source: 'samples.tpch.customer',
    ageHours: 20,
    owner: 'analytics_engineering',
  },
  {
    name: 'Orders with line items',
    type: 'Imported file',
    source: 'samples.tpch.orders',
    ageHours: 40,
    owner: 'you@example.com',
  },
  {
    name: 'Taxi trips hourly rollup',
    type: 'Recipe',
    source: 'samples.nyctaxi.trips',
    ageHours: 60,
    owner: 'mobility_team',
  },
  {
    name: 'Franchise margin inputs',
    type: 'Designer file',
    source: 'samples.bakehouse.sales_franchises',
    ageHours: 90,
    owner: 'retail_analytics',
  },
  {
    name: 'Nation dimension',
    type: 'Imported file',
    source: 'samples.tpch.nation',
    ageHours: 120,
    owner: 'platform_team',
  },
  {
    name: 'Part supplier pricing',
    type: 'Designer file',
    source: 'samples.tpch.partsupp',
    ageHours: 150,
    owner: 'finance_ops',
  },
  {
    name: 'Line item delivery scan',
    type: 'Recipe',
    source: 'samples.tpch.lineitem',
    ageHours: 200,
    owner: 'logistics_team',
  },
  {
    name: 'Monthly zone revenue',
    type: 'Imported file',
    source: 'samples.nyctaxi.fhv_monthly_zones',
    ageHours: 260,
    owner: 'analytics_engineering',
  },
  {
    name: 'Order status enrichment',
    type: 'Designer file',
    source: 'samples.tpch.orders',
    ageHours: 320,
    owner: 'you@example.com',
    certified: true,
  },
  {
    name: 'Vendor master clean-up',
    type: 'Imported file',
    source: 'samples.tpch.part',
    ageHours: 400,
    owner: 'finance_ops',
    deprecated: true,
  },
  {
    name: 'Customer segment builder',
    type: 'Designer file',
    source: 'samples.tpch.customer',
    ageHours: 520,
    owner: 'retail_analytics',
    shared: true,
  },
  {
    name: 'Taxi trip sampling',
    type: 'Recipe',
    source: 'samples.nyctaxi.trips',
    ageHours: 700,
    owner: 'mobility_team',
  },
  {
    name: 'Sales transaction normalization',
    type: 'Designer file',
    source: 'samples.bakehouse.sales_transactions',
    ageHours: 900,
    owner: 'retail_analytics',
    shared: true,
  },
  {
    name: 'Region lookup',
    type: 'Imported file',
    source: 'samples.tpch.region',
    ageHours: 1100,
    owner: 'platform_team',
    deprecated: true,
  },
];

const hoursAgoIso = (hours: number): string => new Date(Date.now() - hours * 3600_000).toISOString();

const locationFor = (owner: string): string =>
  owner === 'you@example.com' ? '/Users/you@example.com/Lakeflow Designer' : '/Shared/Lakeflow Designer';

const buildFiles = (): DesignerFile[] =>
  SEED_FILES.map((seed, index) => ({
    id: `designer-${index + 1}`,
    name: seed.name,
    type: seed.type,
    source: seed.source,
    modifiedAt: hoursAgoIso(seed.ageHours),
    owner: seed.owner,
    location: locationFor(seed.owner),
    certified: seed.certified ?? false,
    deprecated: seed.deprecated ?? false,
    favorite: seed.favorite ?? false,
    sharedWithMe: seed.shared ?? false,
    domain: 'General',
  }));

export interface VisualDataPrepState {
  files: DesignerFile[];
  toggleFavorite: (id: string) => void;
}

export const useVisualDataPrepStore = create<VisualDataPrepState>((set) => ({
  files: buildFiles(),
  toggleFavorite: (id) =>
    set((state) => ({
      files: state.files.map((file) => (file.id === id ? { ...file, favorite: !file.favorite } : file)),
    })),
}));

/** 原版采集时这个工作区里只有 `General` 一个域。 */
export const DESIGNER_DOMAINS = ['General'];
