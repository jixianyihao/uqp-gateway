import React, { useMemo, useRef, useState } from 'react';
import { Button, Combobox, Drawer, Dropdown, Input, KeyValueList, Menu, MenuItem, Modal, Tag, toast } from '../../components';
import { Icon, type IconName } from '../../icons/Icon';
import { formatRelativeTime } from '../../lib/format';
import { useAppStore } from '../../store/appStore';
import { CURRENT_USER } from '../../store/seed';
import '../../styles/pages-discover.css';
import {
  Chip,
  FilterCheckboxList,
  FilterPanel,
  FilterSection,
  LinkButton,
  ListPage,
  LpBody,
  LpEmpty,
  LpMain,
  LpToolbar,
  PageTitle,
  SectionTitle,
} from '../shared';
import { FILTER_TYPES, MORE_TYPES, useDiscoverStore, type AssetType, type Domain } from './store';

const cx = (...parts: Array<string | false | null | undefined>) => parts.filter(Boolean).join(' ');

/** 资产类型图标（自定，原版未采集）。 */
const ASSET_ICON: Record<AssetType, IconName> = {
  Table: 'table',
  Notebook: 'notebook',
  Job: 'workflow',
  Dashboard: 'dashboard',
  Alert: 'bell',
  App: 'apps',
  Connection: 'plug',
  Page: 'file-text',
};

const TYPE_LABEL: Record<string, string> = {
  Table: 'Tables',
  Notebook: 'Notebooks',
  Job: 'Jobs',
  Alert: 'Alerts',
  App: 'Apps',
  Connection: 'Connections',
  Dashboard: 'Dashboards',
  Page: 'Pages',
};

const SCOPE_OPTIONS = [
  { value: 'current-workspace', label: 'Current workspace' },
  { value: 'all-workspaces', label: 'All workspaces' },
];

const MORE_TYPE_OPTIONS = [{ value: 'all', label: 'All types' }, ...MORE_TYPES];

/** 轮播每页显示两张域卡片。 */
const CAROUSEL_PAGE_SIZE = 2;

/** 默认展示的资产卡片数量，`View all` 之后展示全部。 */
const ASSET_PREVIEW_COUNT = 6;
/** Genie 推荐域默认展示 4 个，`View all` 之后展示全部 8 个。 */
const RECOMMENDATION_PREVIEW_COUNT = 4;

/**
 * Discover（`/search/discover`）。
 *
 * 结构按 `.refs/discover.md` 对齐：H2「Discover」、搜索框（`Search across assets...` + `Clear search`
 * + `Search`）、`Scope` 下拉、类型 chip、`Show all filters` 开关与左侧筛选面板（Type / Location /
 * Status / Domains）、可关闭的 Domains 横幅与域卡片轮播，以及 `Browse by domain` /
 * `Domains suggested by Genie` / `Suggested assets` 三个分区。
 */
export const DiscoverPage: React.FC = () => {
  const navParams = useAppStore((state) => state.navParams);

  const assets = useDiscoverStore((state) => state.assets);
  const bannerDomains = useDiscoverStore((state) => state.bannerDomains);
  const domains = useDiscoverStore((state) => state.domains);
  const recommendations = useDiscoverStore((state) => state.recommendations);
  const createdRecommendations = useDiscoverStore((state) => state.createdRecommendations);
  const createDomain = useDiscoverStore((state) => state.createDomain);
  const createRecommendation = useDiscoverStore((state) => state.createRecommendation);

  const [query, setQuery] = useState(navParams.q ?? '');
  const [appliedQuery, setAppliedQuery] = useState('');
  const [scope, setScope] = useState('current-workspace');
  const [typeFilter, setTypeFilter] = useState<string[]>([]);
  const [moreType, setMoreType] = useState<string | null>(null);
  const [domainChip, setDomainChip] = useState<string | null>(null);
  const [ownedByMe, setOwnedByMe] = useState(false);
  const [certifiedOnly, setCertifiedOnly] = useState(false);
  const [filtersOpen, setFiltersOpen] = useState(false);
  const [panelTypes, setPanelTypes] = useState<string[]>([]);
  const [locationQuery, setLocationQuery] = useState('');
  const [statusFilter, setStatusFilter] = useState<string[]>([]);
  const [domainFilter, setDomainFilter] = useState<string[]>([]);
  const [domainQuery, setDomainQuery] = useState('');
  const [bannerVisible, setBannerVisible] = useState(true);
  const [carouselPage, setCarouselPage] = useState(0);
  const [showAllDomains, setShowAllDomains] = useState(false);
  const [showAllRecommendations, setShowAllRecommendations] = useState(false);
  const [showAllAssets, setShowAllAssets] = useState(false);
  const [detailId, setDetailId] = useState<string | null>(navParams.id ?? null);
  const [createDomainOpen, setCreateDomainOpen] = useState(false);
  const [newDomainName, setNewDomainName] = useState('');
  const [newDomainDescription, setNewDomainDescription] = useState('');

  const assetsRef = useRef<HTMLElement | null>(null);
  const genieRef = useRef<HTMLElement | null>(null);

  const toggleType = (type: string) =>
    setTypeFilter((prev) => (prev.includes(type) ? prev.filter((item) => item !== type) : [...prev, type]));

  const filteredAssets = useMemo(() => {
    const term = query.trim().toLowerCase();
    const types = new Set<string>([...typeFilter, ...panelTypes]);
    if (moreType) types.add(moreType);
    const selectedDomains = new Set<string>(domainFilter);
    if (domainChip) selectedDomains.add(domainChip);
    const location = locationQuery.trim().toLowerCase();
    return assets.filter((asset) => {
      if (scope === 'current-workspace' && asset.shared) return false;
      if (types.size > 0 && !types.has(asset.type)) return false;
      if (selectedDomains.size > 0 && !selectedDomains.has(asset.domain)) return false;
      if (ownedByMe && asset.owner !== CURRENT_USER.email) return false;
      if (certifiedOnly && !asset.certified) return false;
      if (statusFilter.includes('certified') && !asset.certified) return false;
      if (statusFilter.includes('deprecated') && !asset.deprecated) return false;
      if (location && !asset.location.toLowerCase().includes(location)) return false;
      if (!term) return true;
      return (
        asset.name.toLowerCase().includes(term) ||
        asset.location.toLowerCase().includes(term) ||
        asset.description.toLowerCase().includes(term) ||
        asset.type.toLowerCase().includes(term)
      );
    });
  }, [
    assets,
    query,
    typeFilter,
    panelTypes,
    moreType,
    domainFilter,
    domainChip,
    ownedByMe,
    certifiedOnly,
    statusFilter,
    locationQuery,
    scope,
  ]);

  const domainOptions = useMemo(() => {
    const term = domainQuery.trim().toLowerCase();
    return domains
      .filter((domain) => !term || domain.name.toLowerCase().includes(term))
      .map((domain) => ({ value: domain.name, label: domain.name }));
  }, [domains, domainQuery]);

  const domainChipOptions = useMemo(
    () => [{ value: 'all', label: 'All domains' }, ...domains.map((domain) => ({ value: domain.name, label: domain.name }))],
    [domains],
  );

  const carouselPageCount = Math.max(1, Math.ceil(bannerDomains.length / CAROUSEL_PAGE_SIZE));
  const carouselSafePage = Math.min(Math.max(0, carouselPage), carouselPageCount - 1);
  const visibleBannerDomains = bannerDomains.slice(
    carouselSafePage * CAROUSEL_PAGE_SIZE,
    carouselSafePage * CAROUSEL_PAGE_SIZE + CAROUSEL_PAGE_SIZE,
  );

  const visibleDomains = showAllDomains ? domains : domains.slice(0, 1);
  const visibleRecommendations = showAllRecommendations
    ? recommendations
    : recommendations.slice(0, RECOMMENDATION_PREVIEW_COUNT);
  const visibleAssets = showAllAssets ? filteredAssets : filteredAssets.slice(0, ASSET_PREVIEW_COUNT);

  const submitSearch = () => {
    setAppliedQuery(query.trim());
    assetsRef.current?.scrollIntoView({ behavior: 'smooth', block: 'start' });
  };

  const applyDomain = (name: string) => {
    setDomainFilter([name]);
    setDomainChip(null);
    assetsRef.current?.scrollIntoView({ behavior: 'smooth', block: 'start' });
  };

  const submitCreateDomain = () => {
    const name = newDomainName.trim();
    if (!name) {
      toast.warning('Name is required', 'Enter a name for the new domain.');
      return;
    }
    createDomain({ name, description: newDomainDescription.trim() });
    setCreateDomainOpen(false);
    setNewDomainName('');
    setNewDomainDescription('');
    toast.success('Domain created', name);
  };

  const detail = detailId ? assets.find((asset) => asset.id === detailId) ?? null : null;

  const renderDomainCard = (domain: Domain) => (
    <div key={domain.id} className="db-discover__domaincard">
      <button type="button" className="db-discover__domaincard-title" onClick={() => applyDomain(domain.name)}>
        <Icon name="folder" />
        <span>{domain.name}</span>
      </button>
      <div className="db-discover__domaincard-meta">{domain.subdomains} subdomains</div>
      <p className="db-discover__domaincard-desc">{domain.description}</p>
      <div className="db-discover__domaincard-meta">{domain.assets} assets</div>
    </div>
  );

  return (
    <ListPage className="db-discover">
      <PageTitle
        title="Discover"
        actions={
          <>
            <LinkButton onClick={() => toast.info('Send feedback', 'This replica does not submit feedback.')}>
              Send feedback
            </LinkButton>
            <Dropdown
              align="end"
              trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
                <button
                  type="button"
                  className="db-lp__iconbtn"
                  aria-label="More actions"
                  data-testid="discover-kebab-trigger"
                  aria-expanded={expanded}
                  aria-haspopup={haspopup}
                >
                  <Icon name="more-vertical" size={16} />
                </button>
              )}
            >
              <Menu>
                <MenuItem label="Export search results" onSelect={() => toast.info('Export search results', 'This replica does not export results.')} />
                <MenuItem label="Save this search" onSelect={() => toast.info('Save this search', 'This replica does not save searches.')} />
                <MenuItem label="View search history" onSelect={() => toast.info('View search history', 'This replica does not keep search history.')} />
              </Menu>
            </Dropdown>
            <Dropdown
              align="end"
              trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
                <button
                  type="button"
                  className="db-lp__ghost"
                  aria-label="Edit"
                  aria-expanded={expanded}
                  aria-haspopup={haspopup}
                >
                  <span>Edit</span>
                  <Icon name="chevron-down" />
                </button>
              )}
            >
              <Menu>
                <MenuItem label="Edit search" onSelect={() => toast.info('Edit search', 'This replica does not edit saved searches.')} />
                <MenuItem label="Manage filters" onSelect={() => setFiltersOpen((value) => !value)} />
              </Menu>
            </Dropdown>
            <Button variant="ghost" onClick={() => toast.info('Import', 'This replica does not import assets.')}>
              Import
            </Button>
            <Dropdown
              align="end"
              trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
                <button
                  type="button"
                  className="db-lp__ghost"
                  aria-label="Add"
                  aria-expanded={expanded}
                  aria-haspopup={haspopup}
                >
                  <span>Add</span>
                  <Icon name="chevron-down" />
                </button>
              )}
            >
              <Menu>
                <MenuItem label="Add table" onSelect={() => toast.info('Add table', 'This replica does not create assets.')} />
                <MenuItem label="Add notebook" onSelect={() => toast.info('Add notebook', 'This replica does not create assets.')} />
                <MenuItem label="Add dashboard" onSelect={() => toast.info('Add dashboard', 'This replica does not create assets.')} />
              </Menu>
            </Dropdown>
          </>
        }
      />

      <div className="db-discover__searchrow">
        <div className="db-discover__searchfield">
          <Icon name="search" />
          <input
            value={query}
            placeholder="Search across assets..."
            aria-label="Search across assets..."
            onChange={(event) => setQuery(event.target.value)}
            onKeyDown={(event) => {
              if (event.key === 'Enter' && query.trim()) submitSearch();
            }}
          />
          {query ? (
            <button
              type="button"
              className="db-lp__iconbtn"
              aria-label="Clear search"
              onClick={() => {
                setQuery('');
                setAppliedQuery('');
              }}
            >
              <Icon name="close" size={14} />
            </button>
          ) : null}
          <Button size="small" disabled={!query.trim()} onClick={submitSearch}>
            Search
          </Button>
        </div>
        <span className="db-discover__scopelabel">Scope</span>
        <Combobox
          ariaLabel="Scope"
          value={scope}
          options={SCOPE_OPTIONS}
          onChange={setScope}
          searchable={false}
        />
      </div>

      <LpToolbar>
        <button
          type="button"
          className={cx('db-chip', 'db-chip--icon', filtersOpen && 'db-chip--active')}
          aria-label="Show all filters"
          aria-pressed={filtersOpen}
          data-testid="filter-panel-toggle-button"
          onClick={() => setFiltersOpen((value) => !value)}
        >
          <Icon name="filter" />
        </button>
        <Chip label="Notebooks" active={typeFilter.includes('Notebook')} onClick={() => toggleType('Notebook')} />
        <Chip label="Tables" active={typeFilter.includes('Table')} onClick={() => toggleType('Table')} />
        <Chip label="Jobs" active={typeFilter.includes('Job')} onClick={() => toggleType('Job')} />
        <Chip label="Dashboards" active={typeFilter.includes('Dashboard')} onClick={() => toggleType('Dashboard')} />
        <Combobox
          className="db-discover__combo"
          ariaLabel="More types"
          placeholder="More types"
          value={moreType ?? undefined}
          options={MORE_TYPE_OPTIONS}
          onChange={(value) => setMoreType(value === 'all' ? null : value)}
          searchable={false}
        />
        <Combobox
          className="db-discover__combo"
          ariaLabel="Domain"
          placeholder="Domain"
          value={domainChip ?? undefined}
          options={domainChipOptions}
          onChange={(value) => setDomainChip(value === 'all' ? null : value)}
        />
        <Chip label="Pages" active={typeFilter.includes('Page')} onClick={() => toggleType('Page')} />
        <Chip label="Owned by me" active={ownedByMe} onClick={() => setOwnedByMe((value) => !value)} />
        <Chip label="Certified" active={certifiedOnly} onClick={() => setCertifiedOnly((value) => !value)} />
      </LpToolbar>

      {bannerVisible ? (
        <section className="db-discover__banner" role="status" aria-label="Domains">
          <div className="db-discover__banner-text">
            <h3 className="db-discover__banner-title">Supercharge discovery with Domains</h3>
            <p className="db-discover__banner-desc">
              Help users find data that relates to their needs while building a context layer for Genie by
              grouping assets with governed tags.
            </p>
            <div className="db-discover__banner-actions">
              <Button size="small" variant="primary" onClick={() => setCreateDomainOpen(true)}>
                Create domains
              </Button>
              <Button
                size="small"
                onClick={() => genieRef.current?.scrollIntoView({ behavior: 'smooth', block: 'start' })}
              >
                View recommended domains
              </Button>
              <LinkButton onClick={() => toast.info('Domains', 'This replica does not link to external documentation.')}>
                Learn more
              </LinkButton>
              <Dropdown
                align="start"
                trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
                  <button
                    type="button"
                    className="db-lp__ghost"
                    aria-label="More create options"
                    aria-expanded={expanded}
                    aria-haspopup={haspopup}
                  >
                    <span>More create options</span>
                    <Icon name="chevron-down" />
                  </button>
                )}
              >
                <Menu>
                  <MenuItem label="Create domain from assets" onSelect={() => setCreateDomainOpen(true)} />
                  <MenuItem
                    label="Import domain definition"
                    onSelect={() => toast.info('Import domain definition', 'This replica does not import domain definitions.')}
                  />
                </Menu>
              </Dropdown>
            </div>
          </div>
          <div className="db-discover__carousel">
            <div className="db-discover__carousel-track">
              {visibleBannerDomains.map((domain) => (
                <button
                  key={domain.id}
                  type="button"
                  className="db-discover__carouselcard"
                  onClick={() => applyDomain(domain.name)}
                >
                  <span className="db-discover__carouselcard-name">{domain.name}</span>
                  <span className="db-discover__carouselcard-meta">{domain.assets} assets</span>
                </button>
              ))}
            </div>
            <div className="db-discover__carousel-nav">
              <button
                type="button"
                className="db-discover__carousel-btn"
                aria-label="Scroll left"
                disabled={carouselSafePage <= 0}
                onClick={() => setCarouselPage((page) => Math.max(0, page - 1))}
              >
                <Icon name="chevron-left" size={14} />
              </button>
              <button
                type="button"
                className="db-discover__carousel-btn"
                aria-label="Scroll right"
                disabled={carouselSafePage >= carouselPageCount - 1}
                onClick={() => setCarouselPage((page) => Math.min(carouselPageCount - 1, page + 1))}
              >
                <Icon name="chevron-right" size={14} />
              </button>
            </div>
          </div>
          <button
            type="button"
            className="db-discover__banner-close"
            aria-label="Dismiss banner"
            onClick={() => setBannerVisible(false)}
          >
            <Icon name="close" size={14} />
          </button>
        </section>
      ) : null}

      <LpBody>
        {filtersOpen ? (
          <FilterPanel ariaLabel="Asset filters">
            <FilterSection title="Type">
              <FilterCheckboxList
                options={FILTER_TYPES.map((type) => ({ value: type, label: TYPE_LABEL[type] }))}
                selected={panelTypes}
                onChange={setPanelTypes}
              />
              <button type="button" className="db-lp__linkbtn" onClick={() => setPanelTypes([...FILTER_TYPES])}>
                Show all
              </button>
            </FilterSection>
            <FilterSection title="Location">
              <Input
                placeholder="Select location"
                aria-label="Select location"
                value={locationQuery}
                onChange={(event) => setLocationQuery(event.target.value)}
              />
            </FilterSection>
            <FilterSection title="Status">
              <FilterCheckboxList
                options={[
                  { value: 'certified', label: 'Certified' },
                  { value: 'deprecated', label: 'Deprecated' },
                ]}
                selected={statusFilter}
                onChange={setStatusFilter}
              />
            </FilterSection>
            <FilterSection title="Domains">
              {/* 原版采集工作区为 0 个域，此处按实际数量动态生成。 */}
              <Input
                placeholder={`Search ${domains.length} Domains`}
                aria-label={`Search ${domains.length} Domains`}
                value={domainQuery}
                onChange={(event) => setDomainQuery(event.target.value)}
              />
              <FilterCheckboxList options={domainOptions} selected={domainFilter} onChange={setDomainFilter} />
            </FilterSection>
          </FilterPanel>
        ) : null}

        <LpMain>
          <section className="db-discover__section">
            <div className="db-discover__sectionhead">
              <div className="db-discover__sectionheading">
                <SectionTitle>Browse by domain</SectionTitle>
                <p className="db-discover__sectionsub">
                  Explore data and insights organized by business area.
                </p>
              </div>
              <button
                type="button"
                className="db-lp__viewall"
                data-testid="view-all-domains-section-heading"
                onClick={() => setShowAllDomains((value) => !value)}
              >
                View all
              </button>
            </div>
            <div className="db-discover__cards">{visibleDomains.map(renderDomainCard)}</div>
          </section>

          <section className="db-discover__section" ref={genieRef}>
            <div className="db-discover__sectionhead">
              <div className="db-discover__sectionheading">
                <SectionTitle>Domains suggested by Genie</SectionTitle>
                <p className="db-discover__sectionsub">
                  AI-discovered domains, grouping related data and assets by business area or use case
                </p>
              </div>
              <div className="db-discover__sectionactions">
                <LinkButton onClick={() => toast.info('Genie domains', 'This replica does not link to external documentation.')}>
                  Learn more
                </LinkButton>
                <button
                  type="button"
                  className="db-lp__viewall"
                  data-testid="view-all-discovered-domains-section"
                  onClick={() => setShowAllRecommendations((value) => !value)}
                >
                  View all
                </button>
              </div>
            </div>
            <div className="db-discover__cards">
              {visibleRecommendations.map((recommendation) => {
                const created = createdRecommendations.includes(recommendation.id);
                return (
                  <div key={recommendation.id} className="db-discover__reccard">
                    <div className="db-discover__reccard-head">
                      <span className="db-discover__reccard-name">{recommendation.name}</span>
                      <Dropdown
                        align="end"
                        trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
                          <button
                            type="button"
                            className="db-lp__iconbtn"
                            aria-label={`Actions for ${recommendation.name} domain recommendation`}
                            aria-expanded={expanded}
                            aria-haspopup={haspopup}
                          >
                            <Icon name="more-vertical" size={16} />
                          </button>
                        )}
                      >
                        <Menu>
                          <MenuItem
                            label="Create domain"
                            onSelect={() => createRecommendation(recommendation.id)}
                          />
                          <MenuItem
                            label="Copy domain name"
                            onSelect={() => toast.success('Domain name copied', recommendation.name)}
                          />
                          <MenuItem
                            label="Dismiss recommendation"
                            danger
                            onSelect={() =>
                              toast.info('Recommendation dismissed', recommendation.name)
                            }
                          />
                        </Menu>
                      </Dropdown>
                    </div>
                    <p className="db-discover__reccard-desc">{recommendation.description}</p>
                    <div className="db-discover__reccard-foot">
                      <span className="db-discover__reccard-assets">{recommendation.assets} assets</span>
                      <Button
                        size="small"
                        disabled={created}
                        onClick={() => {
                          createRecommendation(recommendation.id);
                          toast.success('Domain created', recommendation.name);
                        }}
                      >
                        {created ? 'Created' : 'Create'}
                      </Button>
                    </div>
                  </div>
                );
              })}
            </div>
          </section>

          <section className="db-discover__section" ref={assetsRef}>
            <div className="db-discover__sectionhead">
              <div className="db-discover__sectionheading">
                <SectionTitle>Suggested assets</SectionTitle>
                {appliedQuery ? (
                  <p className="db-discover__sectionsub">Results for “{appliedQuery}”</p>
                ) : null}
              </div>
              <button
                type="button"
                className="db-lp__viewall"
                data-testid="view-all-discover.suggested-assets-section"
                onClick={() => setShowAllAssets((value) => !value)}
              >
                View all
              </button>
            </div>
            {visibleAssets.length === 0 ? (
              <LpEmpty
                title="No assets found"
                description="No asset matches the current search and filters."
              />
            ) : (
              <div className="db-discover__cards">
                {visibleAssets.map((asset) => (
                  <button
                    key={asset.id}
                    type="button"
                    className="db-discover__assetcard"
                    onClick={() => setDetailId(asset.id)}
                  >
                    <span className="db-discover__assetcard-head">
                      <Icon name={ASSET_ICON[asset.type]} />
                      <span className="db-discover__assetcard-name">{asset.name}</span>
                      {asset.certified ? <Tag tone="success">Certified</Tag> : null}
                      {asset.deprecated ? <Tag tone="warning">Deprecated</Tag> : null}
                    </span>
                    <span className="db-discover__assetcard-desc">{asset.description}</span>
                    <span className="db-discover__assetcard-meta">
                      {asset.type} · {asset.location}
                    </span>
                    <span className="db-discover__assetcard-meta">
                      {asset.owner} · {formatRelativeTime(asset.updatedAt)}
                    </span>
                  </button>
                ))}
              </div>
            )}
          </section>
        </LpMain>
      </LpBody>

      <Modal
        open={createDomainOpen}
        onClose={() => setCreateDomainOpen(false)}
        title="Create domains"
        width={480}
        footer={
          <>
            <Button onClick={() => setCreateDomainOpen(false)}>Cancel</Button>
            <Button variant="primary" onClick={submitCreateDomain}>
              Create
            </Button>
          </>
        }
      >
        <div className="db-discover__form">
          <Input
            placeholder="Domain name"
            aria-label="Domain name"
            value={newDomainName}
            onChange={(event) => setNewDomainName(event.target.value)}
          />
          <Input
            placeholder="Description"
            aria-label="Description"
            value={newDomainDescription}
            onChange={(event) => setNewDomainDescription(event.target.value)}
          />
        </div>
      </Modal>

      <Drawer
        open={detail !== null}
        onClose={() => setDetailId(null)}
        title={detail?.name}
        width={420}
        footer={<Button onClick={() => setDetailId(null)}>Close</Button>}
      >
        {detail ? (
          <div className="db-discover__drawer">
            <p className="db-discover__drawer-desc">{detail.description}</p>
            <KeyValueList
              items={[
                { label: 'Type', value: detail.type },
                { label: 'Location', value: detail.location },
                { label: 'Owner', value: detail.owner },
                { label: 'Domain', value: detail.domain },
                {
                  label: 'Status',
                  value: detail.certified ? 'Certified' : detail.deprecated ? 'Deprecated' : '—',
                },
                { label: 'Last modified', value: formatRelativeTime(detail.updatedAt) },
              ]}
            />
          </div>
        ) : null}
      </Drawer>
    </ListPage>
  );
};
