import React, { useMemo, useState } from 'react';
import { Button, KeyValueList, MenuItem, Modal, Tag, toast } from '../../components';
import { Icon } from '../../icons/Icon';
import { formatDate } from '../../lib/format';
import { useAppStore } from '../../store/appStore';
import {
  Chip,
  ChipMenu,
  FilterCheckboxList,
  FilterPanel,
  FilterSection,
  GhostMenu,
  LinkButton,
  ListPage,
  LpBody,
  LpEmpty,
  LpMain,
  LpSearch,
  LpToolbar,
  PageTitle,
  SectionRow,
  SectionTitle,
} from '../shared';
import {
  CATEGORIES,
  FEATURED_PROVIDERS,
  MARKETPLACE_SECTIONS,
  PRODUCT_TYPES,
  useMarketplaceStore,
  type MarketplaceCategory,
  type MarketplaceProduct,
  type MarketplaceProvider,
  type ProductType,
} from './store';
import '../../styles/pages-marketplace.css';

/** 供应方标识用的两字母缩写。 */
const initials = (name: string): string =>
  name
    .split(/\s+/)
    .filter(Boolean)
    .slice(0, 2)
    .map((word) => word[0]?.toUpperCase() ?? '')
    .join('');

const toggleValue = <T,>(list: T[], value: T): T[] =>
  list.includes(value) ? list.filter((item) => item !== value) : [...list, value];

/**
 * Databricks Marketplace（`/marketplace`）。
 *
 * 结构按 `.refs/marketplace.md` 对齐：标题 + 右上动作（Send feedback / Learn 菜单 /
 * My requests / Provider console）、Hero、搜索框、Product / Category / Free 过滤片、
 * 左侧筛选面板，以及 13 个分区（Featured providers、Staff picks、Apps、Agent skills
 * 和 9 个后续分区），每个分区都有 `View all`。
 */
export const MarketplacePage: React.FC = () => {
  const products = useMarketplaceStore((state) => state.products);
  const providers = useMarketplaceStore((state) => state.providers);
  const requests = useMarketplaceStore((state) => state.requests);
  const requestProduct = useMarketplaceStore((state) => state.requestProduct);
  const navParams = useAppStore((state) => state.navParams);

  const [search, setSearch] = useState(navParams.q ?? '');
  const [filtersOpen, setFiltersOpen] = useState(false);
  const [typeFilter, setTypeFilter] = useState<ProductType[]>([]);
  const [categoryFilter, setCategoryFilter] = useState<MarketplaceCategory[]>([]);
  const [providerFilter, setProviderFilter] = useState<string[]>([]);
  const [freeOnly, setFreeOnly] = useState(navParams.filter === 'free');
  const [expanded, setExpanded] = useState<string[]>([]);
  const [detailId, setDetailId] = useState<string | null>(navParams.id ?? null);
  const [providerDetailId, setProviderDetailId] = useState<string | null>(null);
  const [requestsOpen, setRequestsOpen] = useState(false);

  const toggleSection = (id: string) =>
    setExpanded((prev) => (prev.includes(id) ? prev.filter((item) => item !== id) : [...prev, id]));

  const filtered = useMemo(() => {
    const term = search.trim().toLowerCase();
    return products.filter((product) => {
      if (typeFilter.length > 0 && !typeFilter.includes(product.type)) return false;
      if (categoryFilter.length > 0 && !categoryFilter.includes(product.category)) return false;
      if (providerFilter.length > 0 && !providerFilter.includes(product.provider)) return false;
      if (freeOnly && !product.free) return false;
      if (!term) return true;
      return (
        product.name.toLowerCase().includes(term) ||
        product.provider.toLowerCase().includes(term) ||
        product.description.toLowerCase().includes(term) ||
        product.category.toLowerCase().includes(term)
      );
    });
  }, [products, search, typeFilter, categoryFilter, providerFilter, freeOnly]);

  /** 有匹配产品的供应方。 */
  const visibleProviders = useMemo(
    () => providers.filter((provider) => filtered.some((product) => product.provider === provider.name)),
    [providers, filtered],
  );

  const typeOptions = useMemo(
    () =>
      PRODUCT_TYPES.map((type) => ({
        value: type,
        label: type,
        count: products.filter((product) => product.type === type).length,
      })),
    [products],
  );

  const categoryOptions = useMemo(
    () =>
      CATEGORIES.map((category) => ({
        value: category,
        label: category,
        count: products.filter((product) => product.category === category).length,
      })),
    [products],
  );

  const providerOptions = useMemo(
    () => providers.map((provider) => ({ value: provider.name, label: provider.name })),
    [providers],
  );

  const detail = detailId ? (products.find((product) => product.id === detailId) ?? null) : null;
  const providerDetail = providerDetailId
    ? (providers.find((provider) => provider.id === providerDetailId) ?? null)
    : null;
  const providerProducts = providerDetail
    ? filtered.filter((product) => product.provider === providerDetail.name)
    : [];
  const requestedProducts = requests
    .map((id) => products.find((product) => product.id === id))
    .filter((product): product is MarketplaceProduct => Boolean(product));

  const productCard = (product: MarketplaceProduct) => (
    <button key={product.id} type="button" className="db-marketplace-card" onClick={() => setDetailId(product.id)}>
      <span className="db-marketplace-card__head">
        <span className="db-marketplace-card__provider">{product.provider}</span>
        {product.free ? <Tag tone="teal">Free</Tag> : null}
      </span>
      <span className="db-marketplace-card__name">{product.name}</span>
      <span className="db-marketplace-card__desc">{product.description}</span>
      <span className="db-marketplace-card__meta">
        {product.type} · {product.category}
      </span>
    </button>
  );

  const providerCard = (provider: MarketplaceProvider) => (
    <button
      key={provider.id}
      type="button"
      className="db-marketplace-provider"
      onClick={() => setProviderDetailId(provider.id)}
    >
      <span className="db-marketplace-provider__logo" aria-hidden="true">
        {initials(provider.name)}
      </span>
      <span className="db-marketplace-provider__body">
        <span className="db-marketplace-provider__name">{provider.name}</span>
        <span className="db-marketplace-provider__desc">{provider.description}</span>
      </span>
    </button>
  );

  const renderSection = (section: (typeof MARKETPLACE_SECTIONS)[number]) => {
    if (section.kind === 'providers') {
      const featured = visibleProviders.filter((provider) => FEATURED_PROVIDERS.includes(provider.name));
      const isExpanded = expanded.includes(section.id);
      const shown = isExpanded ? visibleProviders : featured;
      if (shown.length === 0) return null;
      return (
        <section key={section.id} className="db-marketplace-section">
          <SectionRow>
            <SectionTitle>{section.title}</SectionTitle>
            <button
              type="button"
              className="db-lp__viewall"
              data-testid={section.testId}
              onClick={() => toggleSection(section.id)}
            >
              {section.viewAllLabel}
            </button>
          </SectionRow>
          <div className="db-marketplace-grid">{shown.map((provider) => providerCard(provider))}</div>
        </section>
      );
    }

    const items = filtered.filter((product) => section.match(product));
    if (items.length === 0) return null;
    const isExpanded = expanded.includes(section.id);
    const shown = isExpanded ? items : items.slice(0, section.preview);
    return (
      <section key={section.id} className="db-marketplace-section">
        <SectionRow>
          <SectionTitle>{section.title}</SectionTitle>
          <button
            type="button"
            className="db-lp__viewall"
            data-testid={section.testId}
            onClick={() => toggleSection(section.id)}
          >
            {isExpanded ? 'Show less' : section.viewAllLabel}
          </button>
        </SectionRow>
        <div className="db-marketplace-grid">{shown.map((product) => productCard(product))}</div>
      </section>
    );
  };

  return (
    <ListPage className="db-marketplace">
      <PageTitle
        title="Databricks Marketplace"
        actions={
          <>
            <LinkButton onClick={() => toast.info('Send feedback', 'This replica does not submit feedback.')}>
              Send feedback
            </LinkButton>
            <GhostMenu label="Learn" ariaLabel="Learn about the Marketplace">
              <MenuItem
                label="What is the Databricks Marketplace?"
                onSelect={() => toast.info('Learn', 'This replica does not link to external documentation.')}
              />
              <MenuItem
                label="Browse the product catalog"
                onSelect={() => toast.info('Learn', 'This replica does not link to external documentation.')}
              />
              <MenuItem
                label="Provider documentation"
                onSelect={() => toast.info('Learn', 'This replica does not link to external documentation.')}
              />
              <MenuItem
                label="Read the announcement"
                onSelect={() =>
                  toast.info('Read the announcement', 'This replica does not link to external announcements.')
                }
              />
            </GhostMenu>
            <LinkButton onClick={() => setRequestsOpen(true)}>My requests</LinkButton>
            <LinkButton
              onClick={() => toast.info('Provider console', 'This replica does not link to the provider console.')}
            >
              Provider console
            </LinkButton>
          </>
        }
      />

      <div className="db-marketplace-hero">
        <h1 className="db-marketplace-hero__title">Production apps. Deployed to your data.</h1>
        <p className="db-marketplace-hero__lede">
          Install apps from 20+ launch partners and run them natively in your governed Databricks workspace, with
          any data movement under your control.
        </p>
        <div className="db-marketplace-hero__actions">
          <Button
            variant="primary"
            onClick={() => toast.info('Explore apps', 'This replica does not link to external catalogs.')}
          >
            Explore apps
          </Button>
          <Button
            onClick={() =>
              toast.info('Read the announcement', 'This replica does not link to external announcements.')
            }
          >
            Read the announcement
          </Button>
        </div>
        <div className="db-marketplace-hero__foot">
          <p className="db-marketplace-hero__foot-title">20+ launch partners, ready on day one.</p>
          <p className="db-marketplace-hero__foot-desc">
            From global brands to specialist providers, across advertising, healthcare, finance, dev tools, and
            more.
          </p>
        </div>
      </div>

      <LpSearch value={search} onChange={setSearch} placeholder="Search for products" ariaLabel="Search bar" />

      <LpToolbar>
        <button
          type="button"
          className={filtersOpen ? 'db-chip db-chip--icon db-chip--active' : 'db-chip db-chip--icon'}
          data-testid="filter-panel-toggle-button"
          aria-label="Show all filters"
          aria-pressed={filtersOpen}
          onClick={() => setFiltersOpen((value) => !value)}
        >
          <Icon name="filter" />
        </button>
        <ChipMenu label="Product" ariaLabel="Product filter" active={typeFilter.length > 0} multiselectable>
          {PRODUCT_TYPES.map((type) => (
            <MenuItem
              key={type}
              checkable
              checked={typeFilter.includes(type)}
              label={type}
              closeOnSelect={false}
              onSelect={() => setTypeFilter((prev) => toggleValue(prev, type))}
            />
          ))}
        </ChipMenu>
        <ChipMenu label="Category" ariaLabel="Category filter" active={categoryFilter.length > 0} multiselectable>
          {CATEGORIES.map((category) => (
            <MenuItem
              key={category}
              checkable
              checked={categoryFilter.includes(category)}
              label={category}
              closeOnSelect={false}
              onSelect={() => setCategoryFilter((prev) => toggleValue(prev, category))}
            />
          ))}
        </ChipMenu>
        <Chip label="Free" active={freeOnly} onClick={() => setFreeOnly((value) => !value)} />
      </LpToolbar>

      <LpBody>
        {filtersOpen ? (
          <FilterPanel ariaLabel="Marketplace filters">
            <FilterSection title="Product type">
              <FilterCheckboxList
                options={typeOptions}
                selected={typeFilter}
                onChange={(next) => setTypeFilter(next as ProductType[])}
              />
            </FilterSection>
            <FilterSection title="Category">
              <FilterCheckboxList
                options={categoryOptions}
                selected={categoryFilter}
                onChange={(next) => setCategoryFilter(next as MarketplaceCategory[])}
              />
            </FilterSection>
            <FilterSection title="Provider">
              <FilterCheckboxList options={providerOptions} selected={providerFilter} onChange={setProviderFilter} />
            </FilterSection>
          </FilterPanel>
        ) : null}

        <LpMain>
          {filtered.length === 0 ? (
            <LpEmpty title="No products found" description="Try using a different keyword or adjusting your filters." />
          ) : (
            MARKETPLACE_SECTIONS.map((section) => renderSection(section))
          )}
        </LpMain>
      </LpBody>

      <Modal
        open={detail !== null}
        onClose={() => setDetailId(null)}
        title={detail?.name}
        width={560}
        footer={
          <>
            <Button onClick={() => setDetailId(null)}>Close</Button>
            {detail && !detail.free ? (
              <Button
                variant="primary"
                onClick={() => {
                  requestProduct(detail.id);
                  toast.success('Request submitted', `${detail.name} was added to your requests.`);
                }}
              >
                Request access
              </Button>
            ) : null}
          </>
        }
      >
        {detail ? (
          <KeyValueList
            items={[
              { label: 'Provider', value: detail.provider },
              { label: 'Product', value: detail.type },
              { label: 'Category', value: detail.category },
              { label: 'Pricing', value: detail.free ? 'Free' : 'Paid' },
              { label: 'Last updated', value: formatDate(detail.updatedAt) },
              { label: 'Description', value: detail.description },
            ]}
          />
        ) : null}
      </Modal>

      <Modal
        open={providerDetail !== null}
        onClose={() => setProviderDetailId(null)}
        title={providerDetail?.name}
        width={560}
        footer={<Button onClick={() => setProviderDetailId(null)}>Close</Button>}
      >
        {providerDetail ? (
          <div className="db-marketplace-providerdetail">
            <KeyValueList
              items={[
                { label: 'Description', value: providerDetail.description },
                { label: 'Categories', value: providerDetail.categories.join(', ') },
                { label: 'Products', value: String(providerProducts.length) },
              ]}
            />
            <div className="db-marketplace-providerdetail__list">
              {providerProducts.map((product) => (
                <button
                  key={product.id}
                  type="button"
                  className="db-marketplace-providerdetail__row"
                  onClick={() => {
                    setProviderDetailId(null);
                    setDetailId(product.id);
                  }}
                >
                  <span>{product.name}</span>
                  {product.free ? <Tag tone="teal">Free</Tag> : null}
                </button>
              ))}
            </div>
          </div>
        ) : null}
      </Modal>

      <Modal
        open={requestsOpen}
        onClose={() => setRequestsOpen(false)}
        title="My requests"
        width={480}
        footer={<Button onClick={() => setRequestsOpen(false)}>Close</Button>}
      >
        {requestedProducts.length === 0 ? (
          <LpEmpty title="No requests" description="You have not requested access to any product yet." />
        ) : (
          <div className="db-marketplace-providerdetail__list">
            {requestedProducts.map((product) => (
              <button
                key={product.id}
                type="button"
                className="db-marketplace-providerdetail__row"
                onClick={() => {
                  setRequestsOpen(false);
                  setDetailId(product.id);
                }}
              >
                <span>{product.name}</span>
                <span className="db-marketplace-providerdetail__row-meta">{product.provider}</span>
              </button>
            ))}
          </div>
        )}
      </Modal>
    </ListPage>
  );
};
