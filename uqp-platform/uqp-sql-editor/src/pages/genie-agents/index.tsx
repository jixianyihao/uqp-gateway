import React, { useMemo, useState } from 'react';
import { Button, Dropdown, IconButton, Input, KeyValueList, Menu, MenuItem, Modal, Radio, Tag, toast } from '../../components';
import { Icon } from '../../icons/Icon';
import { formatRelativeTime } from '../../lib/format';
import { useAppStore } from '../../store/appStore';
import { CURRENT_USER } from '../../store/seed';
import {
  CellText,
  Chip,
  ChipMenu,
  FavoriteButton,
  FilterCheckboxList,
  FilterPanel,
  FilterSection,
  GhostMenu,
  LinkButton,
  ListPage,
  LpBody,
  LpCard,
  LpCards,
  LpControls,
  LpEmpty,
  LpMain,
  LpSearch,
  LpTable,
  LpToolbar,
  PageTitle,
  RowIconButton,
  RowLink,
  SectionRow,
  SectionTitle,
  TagList,
  type LpColumn,
} from '../shared';
import { GENIE_DOMAINS, useGenieAgentsStore, type GenieAgent } from './store';
import '../../styles/pages-genie-agents.css';

type OptionalColumnKey = 'description' | 'modified' | 'owner' | 'tags';
type StatusValue = 'certified' | 'deprecated' | 'favorited' | 'shared';
type LastModifiedValue = 'within-24-hours' | 'within-7-days' | 'within-30-days';
type SortKey = 'relevance' | 'name' | 'modified' | 'owner';
type ViewMode = 'list' | 'grid';

interface GenieSort {
  key: SortKey;
  direction: 'asc' | 'desc';
}

/** 可选列。`Name` 是固定列，不在菜单里。 */
const OPTIONAL_COLUMNS: Array<{ key: OptionalColumnKey; label: string; grow: number; defaultVisible: boolean }> = [
  { key: 'description', label: 'Description', grow: 420, defaultVisible: true },
  { key: 'modified', label: 'Modified', grow: 140, defaultVisible: true },
  { key: 'owner', label: 'Owner', grow: 220, defaultVisible: true },
  { key: 'tags', label: 'Tags', grow: 180, defaultVisible: true },
];

const STATUS_OPTIONS: Array<{ value: StatusValue; label: string }> = [
  { value: 'certified', label: 'Certified' },
  { value: 'deprecated', label: 'Deprecated' },
  { value: 'favorited', label: 'Favorited' },
  { value: 'shared', label: 'Shared with me' },
];

const LAST_MODIFIED_OPTIONS: Array<{ value: LastModifiedValue; label: string; hours: number }> = [
  { value: 'within-24-hours', label: 'Within 24 hours', hours: 24 },
  { value: 'within-7-days', label: 'Within 7 days', hours: 24 * 7 },
  { value: 'within-30-days', label: 'Within 30 days', hours: 24 * 30 },
];

const SORT_OPTIONS: Array<{ key: SortKey; label: string }> = [
  { key: 'relevance', label: 'Relevance' },
  { key: 'name', label: 'Name' },
  { key: 'modified', label: 'Modified' },
  { key: 'owner', label: 'Owner' },
];

/** Relevance：推荐分区、热门、认证与被提问次数的加权和。 */
const relevanceScore = (agent: GenieAgent): number =>
  (agent.suggested ? 3 : 0) + (agent.popular ? 2 : 0) + (agent.certified ? 1 : 0) + agent.questionCount / 100;

const initialColumns = (): Record<OptionalColumnKey, boolean> =>
  OPTIONAL_COLUMNS.reduce(
    (acc, column) => ({ ...acc, [column.key]: column.defaultVisible }),
    {} as Record<OptionalColumnKey, boolean>,
  );

const hoursSince = (iso: string): number => (Date.now() - new Date(iso).getTime()) / 3600_000;

/**
 * Genie Agents（`/genie`）。
 *
 * 结构按 `.refs/genie.md` 对齐：标题 + `New`、`Search Genie Agents...` 搜索框、
 * Domain / Owned by me / Modified this week / Favorited / Certified / Popular 过滤片、
 * 左侧筛选面板（Location / Status / Popular / Last Modified / Domains）、
 * 可关闭的 Genie One 横幅、`Suggested` 与 `All Agents` 两个分区、
 * 分区右侧的 `Send feedback`、排序菜单 `Relevance`、视图菜单 `List`，
 * 以及表格尾列的 `Select columns`。
 *
 * 行内控件只有 `Favorite` 与 `Preview`：原版没有行内 ⋮ 菜单，这里也不加。
 */
export const GenieAgentsPage: React.FC = () => {
  const agents = useGenieAgentsStore((state) => state.agents);
  const toggleFavorite = useGenieAgentsStore((state) => state.toggleFavorite);
  const navParams = useAppStore((state) => state.navParams);

  const [search, setSearch] = useState(navParams.q ?? '');
  const [filtersOpen, setFiltersOpen] = useState(false);
  const [bannerVisible, setBannerVisible] = useState(true);
  const [ownedByMe, setOwnedByMe] = useState(navParams.filter === 'owned-by-me');
  const [modifiedThisWeek, setModifiedThisWeek] = useState(navParams.filter === 'modified-this-week');
  const [popularOnly, setPopularOnly] = useState(navParams.filter === 'popular');
  const [statusFilter, setStatusFilter] = useState<StatusValue[]>(
    navParams.filter === 'favorited'
      ? ['favorited']
      : navParams.filter === 'certified'
        ? ['certified']
        : [],
  );
  const [domainFilter, setDomainFilter] = useState<string[]>([]);
  const [locationQuery, setLocationQuery] = useState('');
  const [domainQuery, setDomainQuery] = useState('');
  const [lastModified, setLastModified] = useState<LastModifiedValue | null>(null);
  const [sort, setSort] = useState<GenieSort>({ key: 'relevance', direction: 'desc' });
  const [view, setView] = useState<ViewMode>('list');
  const [visibleColumns, setVisibleColumns] = useState<Record<OptionalColumnKey, boolean>>(initialColumns);
  const [previewId, setPreviewId] = useState<string | null>(navParams.id ?? null);

  const toggleStatus = (value: StatusValue) =>
    setStatusFilter((prev) => (prev.includes(value) ? prev.filter((item) => item !== value) : [...prev, value]));

  const toggleColumn = (key: OptionalColumnKey) => setVisibleColumns((prev) => ({ ...prev, [key]: !prev[key] }));

  const domainOptions = useMemo(() => {
    const term = domainQuery.trim().toLowerCase();
    return GENIE_DOMAINS.filter((domain) => !term || domain.toLowerCase().includes(term)).map((domain) => ({
      value: domain,
      label: domain,
    }));
  }, [domainQuery]);

  const rows = useMemo(() => {
    const term = search.trim().toLowerCase();
    const location = locationQuery.trim().toLowerCase();
    const filtered = agents.filter((agent) => {
      if (ownedByMe && agent.owner !== CURRENT_USER.email) return false;
      if (modifiedThisWeek && hoursSince(agent.modifiedAt) > 24 * 7) return false;
      if (popularOnly && !agent.popular) return false;
      if (domainFilter.length > 0 && !domainFilter.includes(agent.domain)) return false;
      if (statusFilter.length > 0) {
        const matches = statusFilter.some((value) =>
          value === 'certified'
            ? agent.certified
            : value === 'deprecated'
              ? agent.deprecated
              : value === 'favorited'
                ? agent.favorite
                : agent.sharedWithMe,
        );
        if (!matches) return false;
      }
      if (lastModified) {
        const hours = LAST_MODIFIED_OPTIONS.find((option) => option.value === lastModified)?.hours ?? 0;
        if (hoursSince(agent.modifiedAt) > hours) return false;
      }
      if (location && !agent.location.toLowerCase().includes(location)) return false;
      if (!term) return true;
      return (
        agent.name.toLowerCase().includes(term) ||
        agent.owner.toLowerCase().includes(term) ||
        agent.description.toLowerCase().includes(term) ||
        agent.domain.toLowerCase().includes(term) ||
        agent.tags.some((tag) => tag.toLowerCase().includes(term))
      );
    });

    const direction = sort.direction === 'asc' ? 1 : -1;
    const compare = (a: GenieAgent, b: GenieAgent): number => {
      switch (sort.key) {
        case 'name':
          return a.name.localeCompare(b.name);
        case 'modified':
          return new Date(a.modifiedAt).getTime() - new Date(b.modifiedAt).getTime();
        case 'owner':
          return a.owner.localeCompare(b.owner);
        default:
          return relevanceScore(a) - relevanceScore(b);
      }
    };
    return [...filtered].sort((a, b) => compare(a, b) * direction);
  }, [agents, search, ownedByMe, modifiedThisWeek, popularOnly, domainFilter, statusFilter, lastModified, locationQuery, sort]);

  const suggestedRows = useMemo(() => rows.filter((row) => row.suggested).slice(0, 5), [rows]);

  const columns = useMemo<Array<LpColumn<GenieAgent>>>(() => {
    const list: Array<LpColumn<GenieAgent>> = [
      {
        key: 'name',
        label: 'Name',
        grow: 280,
        render: (row) => <RowLink onClick={() => setPreviewId(row.id)}>{row.name}</RowLink>,
      },
    ];
    for (const column of OPTIONAL_COLUMNS) {
      if (!visibleColumns[column.key]) continue;
      switch (column.key) {
        case 'description':
          list.push({
            key: 'description',
            label: 'Description',
            grow: column.grow,
            render: (row) => <CellText title={row.description}>{row.description}</CellText>,
          });
          break;
        case 'modified':
          list.push({
            key: 'modified',
            label: 'Modified',
            grow: column.grow,
            render: (row) => <CellText>{formatRelativeTime(row.modifiedAt)}</CellText>,
          });
          break;
        case 'owner':
          list.push({
            key: 'owner',
            label: 'Owner',
            grow: column.grow,
            render: (row) => <CellText>{row.owner}</CellText>,
          });
          break;
        case 'tags':
          list.push({
            key: 'tags',
            label: 'Tags',
            grow: column.grow,
            render: (row) => (row.tags.length > 0 ? <TagList tags={row.tags} max={2} /> : <CellText>-</CellText>),
          });
          break;
      }
    }
    return list;
  }, [visibleColumns]);

  const rowActions = (row: GenieAgent) => (
    <>
      <FavoriteButton active={row.favorite} onToggle={() => toggleFavorite(row.id)} />
      <RowIconButton icon="eye" label="Preview" onClick={() => setPreviewId(row.id)} />
    </>
  );

  const headerActions = (
    <Dropdown
      align="end"
      trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
        <button
          type="button"
          className="db-lp__iconbtn"
          aria-label="Select columns"
          aria-expanded={expanded}
          aria-haspopup={haspopup}
        >
          <Icon name="columns" size={16} />
        </button>
      )}
    >
      <Menu>
        {OPTIONAL_COLUMNS.map((column) => (
          <MenuItem
            key={column.key}
            checkable
            checked={visibleColumns[column.key]}
            label={column.label}
            closeOnSelect={false}
            onSelect={() => toggleColumn(column.key)}
          />
        ))}
      </Menu>
    </Dropdown>
  );

  const empty = (
    <LpEmpty
      title="No results matched your search"
      description="Try using a different keyword or adjusting your filters"
    />
  );

  const renderList = (list: GenieAgent[]) =>
    view === 'list' ? (
      <LpTable
        ariaLabel="Genie Agents"
        columns={columns}
        rows={list}
        getRowKey={(row) => row.id}
        onRowClick={(row) => setPreviewId(row.id)}
        rowActions={rowActions}
        headerActions={headerActions}
        sort={sort}
        empty={empty}
      />
    ) : list.length === 0 ? (
      empty
    ) : (
      <LpCards>
        {list.map((row) => (
          <LpCard
            key={row.id}
            icon="genie"
            title={row.name}
            description={row.description}
            meta={
              <>
                {row.owner} · {formatRelativeTime(row.modifiedAt)}
              </>
            }
            badge={row.certified ? <Tag tone="success">Certified</Tag> : null}
            onClick={() => setPreviewId(row.id)}
          />
        ))}
      </LpCards>
    );

  const preview = previewId ? (agents.find((agent) => agent.id === previewId) ?? null) : null;

  return (
    <ListPage className="db-genie-agents">
      <PageTitle
        title="Genie Agents"
        actions={
          <Button variant="primary" onClick={() => toast.info('New Genie Agent', 'This replica does not create agents.')}>
            New
          </Button>
        }
      />

      {bannerVisible ? (
        <div className="db-lp__banner db-genie-agents-banner" role="status">
          <div className="db-lp__banner-body">
            <div className="db-genie-agents-banner__title">Take your agents further in Genie One</div>
            <p>
              Genie One is the AI coworker for business teams. Start a conversation across all your agents, dashboards,
              documents, and more.
            </p>
          </div>
          <div className="db-lp__banner-actions">
            <Button
              variant="primary"
              onClick={() => toast.info('Explore Genie One', 'This replica does not link to external documentation.')}
            >
              Explore Genie One
            </Button>
          </div>
          <IconButton
            className="db-lp__banner-close"
            icon="close"
            label="Dismiss Genie One banner"
            size="small"
            noTooltip
            onClick={() => setBannerVisible(false)}
          />
        </div>
      ) : null}

      <LpSearch
        value={search}
        onChange={setSearch}
        placeholder="Search Genie Agents..."
        ariaLabel="Search Genie Agents..."
      />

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
        <ChipMenu label="Domain" ariaLabel="Domain filter" active={domainFilter.length > 0}>
          {GENIE_DOMAINS.map((domain) => (
            <MenuItem
              key={domain}
              checkable
              checked={domainFilter.includes(domain)}
              label={domain}
              closeOnSelect={false}
              onSelect={() =>
                setDomainFilter((prev) =>
                  prev.includes(domain) ? prev.filter((item) => item !== domain) : [...prev, domain],
                )
              }
            />
          ))}
        </ChipMenu>
        <Chip label="Owned by me" active={ownedByMe} onClick={() => setOwnedByMe((value) => !value)} />
        <Chip
          label="Modified this week"
          active={modifiedThisWeek}
          onClick={() => setModifiedThisWeek((value) => !value)}
        />
        <Chip
          label="Favorited"
          active={statusFilter.includes('favorited')}
          onClick={() => toggleStatus('favorited')}
        />
        <Chip
          label="Certified"
          active={statusFilter.includes('certified')}
          onClick={() => toggleStatus('certified')}
        />
        <Chip label="Popular" active={popularOnly} onClick={() => setPopularOnly((value) => !value)} />
      </LpToolbar>

      <LpBody>
        {filtersOpen ? (
          <FilterPanel ariaLabel="Genie Agent filters">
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
                options={STATUS_OPTIONS}
                selected={statusFilter}
                onChange={(next) => setStatusFilter(next as StatusValue[])}
              />
            </FilterSection>
            <FilterSection title="Popular">
              <FilterCheckboxList
                options={[{ value: 'popular', label: 'Popular' }]}
                selected={popularOnly ? ['popular'] : []}
                onChange={(next) => setPopularOnly(next.includes('popular'))}
              />
            </FilterSection>
            <FilterSection title="Last Modified">
              <div className="db-lp__filterlist">
                {LAST_MODIFIED_OPTIONS.map((option) => (
                  <Radio
                    key={option.value}
                    name="genie-last-modified"
                    checked={lastModified === option.value}
                    onChange={() =>
                      setLastModified((prev) => (prev === option.value ? null : option.value))
                    }
                    label={option.label}
                  />
                ))}
              </div>
            </FilterSection>
            <FilterSection title="Domains">
              {/* 原版采集工作区为 0 个域，此处按实际数量动态生成。 */}
              <Input
                placeholder={`Search ${GENIE_DOMAINS.length} Domains`}
                aria-label={`Search ${GENIE_DOMAINS.length} Domains`}
                value={domainQuery}
                onChange={(event) => setDomainQuery(event.target.value)}
              />
              <FilterCheckboxList options={domainOptions} selected={domainFilter} onChange={setDomainFilter} />
            </FilterSection>
          </FilterPanel>
        ) : null}

        <LpMain>
          <SectionRow className="db-genie-agents-section">
            <SectionTitle>Suggested</SectionTitle>
          </SectionRow>
          {renderList(suggestedRows)}

          <SectionRow className="db-genie-agents-section db-genie-agents-section--all">
            <SectionTitle>All Agents</SectionTitle>
            <LpControls>
              <LinkButton onClick={() => toast.info('Send feedback', 'This replica does not submit feedback.')}>
                Send feedback
              </LinkButton>
              <GhostMenu
                label={SORT_OPTIONS.find((option) => option.key === sort.key)?.label ?? 'Relevance'}
                ariaLabel="Sort Genie Agents"
              >
                {SORT_OPTIONS.map((option) => (
                  <MenuItem
                    key={option.key}
                    checkable
                    checked={sort.key === option.key}
                    label={option.label}
                    onSelect={() =>
                      setSort((prev) =>
                        prev.key === option.key
                          ? { key: option.key, direction: prev.direction === 'asc' ? 'desc' : 'asc' }
                          : { key: option.key, direction: option.key === 'relevance' ? 'desc' : 'asc' },
                      )
                    }
                  />
                ))}
              </GhostMenu>
              <GhostMenu
                label={view === 'list' ? 'List' : 'Grid'}
                ariaLabel="View mode"
                icon={view === 'list' ? 'list-bullet' : 'layout-grid'}
              >
                <MenuItem checkable checked={view === 'list'} label="List" onSelect={() => setView('list')} />
                <MenuItem checkable checked={view === 'grid'} label="Grid" onSelect={() => setView('grid')} />
              </GhostMenu>
            </LpControls>
          </SectionRow>
          {renderList(rows)}
        </LpMain>
      </LpBody>

      <Modal
        open={preview !== null}
        onClose={() => setPreviewId(null)}
        title={preview?.name}
        width={560}
        footer={<Button onClick={() => setPreviewId(null)}>Close</Button>}
      >
        {preview ? (
          <div style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
            <div>{preview.description}</div>
            <KeyValueList
              items={[
                { label: 'Location', value: preview.location },
                { label: 'Owner', value: preview.owner },
                { label: 'Modified', value: formatRelativeTime(preview.modifiedAt) },
                { label: 'Domain', value: preview.domain },
                { label: 'Tags', value: <TagList tags={preview.tags} max={8} /> },
                { label: 'Questions asked', value: String(preview.questionCount) },
                {
                  label: 'Status',
                  value: preview.deprecated ? 'Deprecated' : preview.certified ? 'Certified' : '—',
                },
              ]}
            />
          </div>
        ) : null}
      </Modal>
    </ListPage>
  );
};
