import React, { useMemo, useState } from 'react';
import { Button, Dropdown, Input, KeyValueList, Menu, MenuItem, Modal, Tag, toast } from '../../components';
import { Icon } from '../../icons/Icon';
import { formatRelativeTime } from '../../lib/format';
import { useAppStore } from '../../store/appStore';
import { CURRENT_USER } from '../../store/seed';
import {
  CellText,
  Chip,
  ChipIconButton,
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
  LpTabs,
  LpToolbar,
  MetaText,
  PageTitle,
  RowIconButton,
  RowLink,
  SectionRow,
  SectionTitle,
  TagList,
  type LpColumn,
  type LpSort,
} from '../shared';
import { MODEL_DOMAINS, useModelsStore, type ModelRow } from './store';

type TabId = 'unity-catalog' | 'workspace-registry';
type ViewMode = 'list' | 'grid';
type OptionalColumnKey = 'location' | 'modified' | 'owner' | 'tags' | 'description' | 'aliases';
type StatusValue = 'certified' | 'deprecated' | 'favorited';

/** 可选列。`Name` 是固定列，不在菜单里。grow 取自原版列宽比例（264/181/140/140/181）。 */
const OPTIONAL_COLUMNS: Array<{ key: OptionalColumnKey; label: string; grow: number; defaultVisible: boolean }> = [
  { key: 'location', label: 'Location', grow: 181, defaultVisible: true },
  { key: 'modified', label: 'Modified', grow: 140, defaultVisible: true },
  { key: 'owner', label: 'Owner', grow: 140, defaultVisible: true },
  { key: 'tags', label: 'Tags', grow: 181, defaultVisible: true },
  { key: 'description', label: 'Description', grow: 200, defaultVisible: false },
  { key: 'aliases', label: 'Aliases', grow: 160, defaultVisible: false },
];

const STATUS_OPTIONS: Array<{ value: StatusValue; label: string }> = [
  { value: 'certified', label: 'Certified' },
  { value: 'deprecated', label: 'Deprecated' },
  { value: 'favorited', label: 'Favorited' },
];

const SORT_OPTIONS: Array<{ key: string; label: string }> = [
  { key: 'modified', label: 'Modified' },
  { key: 'name', label: 'Name' },
  { key: 'location', label: 'Location' },
  { key: 'owner', label: 'Owner' },
];

const initialColumns = (): Record<OptionalColumnKey, boolean> =>
  OPTIONAL_COLUMNS.reduce(
    (acc, column) => ({ ...acc, [column.key]: column.defaultVisible }),
    {} as Record<OptionalColumnKey, boolean>,
  );

/**
 * Registered Models（`/ml/models`）。
 *
 * 结构按 `.refs/models.md` 对齐：标题 + 副标题、Unity Catalog / Workspace Model Registry 标签页、
 * 通栏搜索框、`Show all filters` + Domain / Owned by me / Favorited / Certified 过滤片、
 * 左侧筛选面板（Location / Status / Domains）、分区标题行（Send feedback、排序、视图）、
 * 表头尾列的 `Select columns`，以及行内的 `+N` 标签溢出、Favorite、Preview。
 */
export const ModelsPage: React.FC = () => {
  const models = useModelsStore((state) => state.models);
  const toggleFavorite = useModelsStore((state) => state.toggleFavorite);
  const navParams = useAppStore((state) => state.navParams);

  const [tab, setTab] = useState<TabId>('unity-catalog');
  const [search, setSearch] = useState('');
  const [filtersOpen, setFiltersOpen] = useState(false);
  const [ownedByMe, setOwnedByMe] = useState(navParams.filter === 'owned-by-me');
  const [statusFilter, setStatusFilter] = useState<StatusValue[]>(
    navParams.filter === 'favorited' ? ['favorited'] : navParams.filter === 'certified' ? ['certified'] : [],
  );
  const [domainFilter, setDomainFilter] = useState<string[]>([]);
  const [locationQuery, setLocationQuery] = useState('');
  const [domainQuery, setDomainQuery] = useState('');
  const [sort, setSort] = useState<LpSort | null>({ key: 'modified', direction: 'desc' });
  const [view, setView] = useState<ViewMode>('list');
  const [visibleColumns, setVisibleColumns] = useState<Record<OptionalColumnKey, boolean>>(initialColumns);
  const [previewId, setPreviewId] = useState<string | null>(navParams.id ?? null);

  const toggleStatus = (value: StatusValue) =>
    setStatusFilter((prev) => (prev.includes(value) ? prev.filter((item) => item !== value) : [...prev, value]));

  const toggleColumn = (key: OptionalColumnKey) => setVisibleColumns((prev) => ({ ...prev, [key]: !prev[key] }));

  const domainOptions = useMemo(() => {
    const term = domainQuery.trim().toLowerCase();
    return MODEL_DOMAINS.filter((domain) => !term || domain.toLowerCase().includes(term)).map((domain) => ({
      value: domain,
      label: domain,
    }));
  }, [domainQuery]);

  const rows = useMemo(() => {
    if (tab !== 'unity-catalog') return [];
    const term = search.trim().toLowerCase();
    const location = locationQuery.trim().toLowerCase();
    const filtered = models.filter((model) => {
      if (ownedByMe && model.owner !== CURRENT_USER.email) return false;
      if (domainFilter.length > 0 && !domainFilter.includes(model.domain)) return false;
      if (statusFilter.length > 0) {
        const matches = statusFilter.some((value) =>
          value === 'certified' ? model.certified : value === 'deprecated' ? model.deprecated : model.favorite,
        );
        if (!matches) return false;
      }
      if (location && !model.location.toLowerCase().includes(location)) return false;
      if (!term) return true;
      return (
        model.name.toLowerCase().includes(term) ||
        model.owner.toLowerCase().includes(term) ||
        model.tags.some((tag) => tag.toLowerCase().includes(term))
      );
    });
    if (!sort) return filtered;
    const direction = sort.direction === 'asc' ? 1 : -1;
    const compare = (a: ModelRow, b: ModelRow): number => {
      switch (sort.key) {
        case 'modified':
          return new Date(a.modifiedAt).getTime() - new Date(b.modifiedAt).getTime();
        case 'location':
          return a.location.localeCompare(b.location);
        case 'owner':
          return a.owner.localeCompare(b.owner);
        default:
          return a.name.localeCompare(b.name);
      }
    };
    return [...filtered].sort((a, b) => compare(a, b) * direction);
  }, [models, tab, search, ownedByMe, domainFilter, statusFilter, locationQuery, sort]);

  const columns = useMemo<Array<LpColumn<ModelRow>>>(() => {
    const list: Array<LpColumn<ModelRow>> = [
      {
        key: 'name',
        label: 'Name',
        grow: 264,
        render: (row) => <RowLink onClick={() => setPreviewId(row.id)}>{row.name}</RowLink>,
      },
    ];
    for (const column of OPTIONAL_COLUMNS) {
      if (!visibleColumns[column.key]) continue;
      switch (column.key) {
        case 'location':
          list.push({
            key: 'location',
            label: 'Location',
            grow: column.grow,
            render: (row) => <MetaText>{row.location}</MetaText>,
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
            render: (row) => <TagList tags={row.tags} max={1} />,
          });
          break;
        case 'description':
          list.push({
            key: 'description',
            label: 'Description',
            grow: column.grow,
            render: (row) => <CellText title={row.description}>{row.description}</CellText>,
          });
          break;
        case 'aliases':
          list.push({
            key: 'aliases',
            label: 'Aliases',
            grow: column.grow,
            render: (row) => <CellText>{row.aliases.join(', ') || '—'}</CellText>,
          });
          break;
      }
    }
    return list;
  }, [visibleColumns]);

  const rowActions = (row: ModelRow) => (
    <>
      <FavoriteButton
        active={row.favorite}
        onToggle={() => toggleFavorite(row.id)}
        testId={`UC_MODEL-${row.id}-favorite-asset-indicator`}
      />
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
      title="No models found"
      description={
        tab === 'unity-catalog'
          ? 'No model matches the current search or filters.'
          : 'There are no models in the Workspace Model Registry yet.'
      }
    />
  );

  const preview = previewId ? (models.find((model) => model.id === previewId) ?? null) : null;
  const searchLabel =
    tab === 'unity-catalog' ? 'Search Unity Catalog models...' : 'Search Workspace Model Registry models...';

  return (
    <ListPage>
      <PageTitle
        title="Registered Models"
        subtitle={
          <>
            Share and serve machine learning models.{' '}
            <a
              href="#"
              onClick={(event) => {
                event.preventDefault();
                toast.info('Model Registry documentation', 'This replica does not link to external documentation.');
              }}
            >
              Learn more
            </a>
          </>
        }
      />

      <LpTabs
        ariaLabel="Model registry"
        value={tab}
        onChange={(id) => setTab(id as TabId)}
        tabs={[
          { id: 'unity-catalog', label: 'Unity Catalog' },
          { id: 'workspace-registry', label: 'Workspace Model Registry' },
        ]}
      />

      <LpSearch value={search} onChange={setSearch} placeholder={searchLabel} ariaLabel={searchLabel} />

      <LpToolbar>
        <ChipIconButton
          icon="filter"
          label="Show all filters"
          active={filtersOpen}
          onClick={() => setFiltersOpen((value) => !value)}
        />
        <ChipMenu
          label="Domain"
          ariaLabel="Domain filter"
          active={domainFilter.length > 0}
          multiselectable
        >
          {MODEL_DOMAINS.map((domain) => (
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
          label="Favorited"
          active={statusFilter.includes('favorited')}
          onClick={() => toggleStatus('favorited')}
        />
        <Chip
          label="Certified"
          active={statusFilter.includes('certified')}
          onClick={() => toggleStatus('certified')}
        />
      </LpToolbar>

      <LpBody>
        {filtersOpen ? (
          <FilterPanel>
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
            <FilterSection title="Domains">
              <Input
                placeholder="Search 1 Domains"
                aria-label="Search 1 Domains"
                value={domainQuery}
                onChange={(event) => setDomainQuery(event.target.value)}
              />
              <FilterCheckboxList options={domainOptions} selected={domainFilter} onChange={setDomainFilter} />
            </FilterSection>
          </FilterPanel>
        ) : null}

        <LpMain>
          <SectionRow>
            <SectionTitle>
              {tab === 'unity-catalog' ? 'All Unity Catalog models' : 'All Workspace Model Registry models'}
            </SectionTitle>
            <LpControls>
              <LinkButton onClick={() => toast.info('Send feedback', 'This replica does not submit feedback.')}>
                Send feedback
              </LinkButton>
              <GhostMenu
                label={SORT_OPTIONS.find((option) => option.key === sort?.key)?.label ?? 'Sort'}
                ariaLabel="Sort models"
              >
                {SORT_OPTIONS.map((option) => (
                  <MenuItem
                    key={option.key}
                    checkable
                    checked={sort?.key === option.key}
                    label={option.label}
                    onSelect={() =>
                      setSort((prev) =>
                        prev && prev.key === option.key
                          ? { key: option.key, direction: prev.direction === 'asc' ? 'desc' : 'asc' }
                          : { key: option.key, direction: 'desc' },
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

          {view === 'list' ? (
            <LpTable
              ariaLabel="Models"
              columns={columns}
              rows={rows}
              getRowKey={(row) => row.id}
              rowActions={rowActions}
              headerActions={headerActions}
              sort={sort}
              onSortChange={setSort}
              empty={empty}
            />
          ) : rows.length === 0 ? (
            empty
          ) : (
            <LpCards>
              {rows.map((row) => (
                <LpCard
                  key={row.id}
                  icon="package"
                  title={row.name}
                  description={row.description}
                  meta={
                    <>
                      {row.location} · {formatRelativeTime(row.modifiedAt)}
                    </>
                  }
                  badge={
                    row.certified ? (
                      <Tag tone="success">Certified</Tag>
                    ) : row.deprecated ? (
                      <Tag tone="warning">Deprecated</Tag>
                    ) : null
                  }
                  onClick={() => setPreviewId(row.id)}
                />
              ))}
            </LpCards>
          )}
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
                { label: 'Aliases', value: preview.aliases.join(', ') || '—' },
                { label: 'Status', value: preview.certified ? 'Certified' : preview.deprecated ? 'Deprecated' : '—' },
              ]}
            />
          </div>
        ) : null}
      </Modal>
    </ListPage>
  );
};
