import type { AiEndpointItem } from './ai';
import type { JobRunItem } from './engineering';
import { enc, lhRequest } from './http';
import type { ServingEndpointItem } from './ml';

export interface DomainItem {
  id: string;
  tenantId: string;
  name: string;
  description: string;
  owner: string;
  createdAt: string;
}

export interface DiscoverItem {
  kind: 'query' | 'notebook' | 'dashboard' | 'prep' | 'genie' | 'feature' | 'model';
  id: string;
  name: string;
  description: string;
  owner: string;
  domain: string;
  certified: boolean;
  deprecated: boolean;
  favorite: boolean;
  tags: string[];
  badge: string;
  updatedAt: string;
  route: string;
}

export interface DiscoverFeed {
  domains: DomainItem[];
  items: DiscoverItem[];
  catalogs: Array<{ cid: string; catalog: string; name: string; engine: string; dialect: string }>;
}

export interface MarketplaceListingItem {
  id: string;
  tenantId: string;
  builtIn: boolean;
  title: string;
  summary: string;
  category: string;
  provider: string;
  assetKind: 'QUERY_PACK' | 'DASHBOARD_TEMPLATE' | 'NOTEBOOK_TEMPLATE';
  engine: string;
  payload: Record<string, unknown>;
  installCount: number;
  tags: string[];
  createdAt: string;
  updatedAt: string;
}

export interface MarketplaceInstallItem {
  id: string;
  listingId: string;
  listingTitle: string;
  category: string;
  provider: string;
  account: string;
  installedAssetId: string;
  installedAssetKind: string;
  installedAt: string;
}

export interface ComputeOverview {
  catalogs: Array<{ cid: string; catalog: string; name: string; engine: string; dialect: string }>;
  quota: Record<string, unknown> | null;
  aiEndpoints: AiEndpointItem[];
  servingEndpoints: ServingEndpointItem[];
  recentJobRuns: JobRunItem[];
  dedicatedGateway: boolean;
  dedicatedEndpoint?: string | null;
  defaultResourceGroup?: string | null;
}

export const hubApi = {
  listDomains: async () => (await lhRequest<{ domains?: DomainItem[] }>('GET', '/ws/api/v1/domains')).domains ?? [],
  createDomain: (body: { name: string; description?: string }) => lhRequest<DomainItem>('POST', '/ws/api/v1/domains', body),
  getDiscoverFeed: () => lhRequest<DiscoverFeed>('GET', '/ws/api/v1/discover'),
  getComputeOverview: () => lhRequest<ComputeOverview>('GET', '/ws/api/v1/compute/overview'),

  listMarketplaceListings: async () =>
    (await lhRequest<{ listings?: MarketplaceListingItem[] }>('GET', '/ws/api/v1/marketplace/listings')).listings ?? [],
  publishMarketplaceListing: (body: Record<string, unknown>) =>
    lhRequest<MarketplaceListingItem>('POST', '/ws/api/v1/marketplace/listings', body),
  installMarketplaceListing: (id: string) =>
    lhRequest<{ listingId: string; installedAssetId: string; installedAssetKind: string; asset: Record<string, unknown> }>(
      'POST',
      `/ws/api/v1/marketplace/listings/${enc(id)}/install`,
      {},
    ),
  listMarketplaceInstalls: async () =>
    (await lhRequest<{ installs?: MarketplaceInstallItem[] }>('GET', '/ws/api/v1/marketplace/installs')).installs ?? [],
};
