import React, { useMemo, useState } from 'react';
import {
  Button,
  Dropdown,
  Input,
  KeyValueList,
  Menu,
  MenuItem,
  Modal,
  Radio,
  Tag,
  Textarea,
  toast,
} from '../../components';
import { Icon } from '../../icons/Icon';
import { copyText, formatDate, formatNumber } from '../../lib/format';
import { useAppStore } from '../../store/appStore';
import { CURRENT_USER } from '../../store/seed';
import {
  CellText,
  Chip,
  ChipMenu,
  FilterCheckboxList,
  FilterPanel,
  FilterSection,
  LinkButton,
  ListPage,
  LpBody,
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
import {
  AI_GATEWAY_CAPABILITIES,
  AI_GATEWAY_LABS,
  AI_GATEWAY_PROVIDERS,
  useAiGatewayStore,
  type AiGatewayModel,
  type AiGatewayTabId,
  type GatewayItem,
} from './store';
import '../../styles/pages-ai-gateway.css';

type ModelColumnKey = 'capabilities' | 'tokens' | 'provider' | 'modified' | 'location';
type ItemColumnKey = 'description' | 'status' | 'count' | 'owner' | 'itemModified';
type LastModifiedValue = 'any' | '30-days' | '6-months' | '1-year';

interface TabConfig {
  id: AiGatewayTabId;
  label: string;
  /** 表格的 aria-label。 */
  tableLabel: string;
  /** 搜索框 placeholder / aria-label。 */
  searchLabel: string;
  /** 计数列的表头。 */
  countLabel: string;
  emptyTitle: string;
  emptyDescription: string;
}

const TABS: TabConfig[] = [
  {
    id: 'models',
    label: 'Models',
    tableLabel: 'Models',
    searchLabel: 'Search models',
    countLabel: 'Total tokens (7d)',
    emptyTitle: 'No models found',
    emptyDescription: 'No model matches the current search or filters.',
  },
  {
    id: 'providers',
    label: 'Providers',
    tableLabel: 'Providers',
    searchLabel: 'Search providers',
    countLabel: 'Models',
    emptyTitle: 'No providers found',
    emptyDescription: 'No provider matches the current search or filters.',
  },
  {
    id: 'mcps',
    label: 'MCPs',
    tableLabel: 'MCP servers',
    searchLabel: 'Search MCPs',
    countLabel: 'Tools',
    emptyTitle: 'No MCP servers found',
    emptyDescription: 'No MCP server matches the current search or filters.',
  },
  {
    id: 'skills',
    label: 'Skills',
    tableLabel: 'Skills',
    searchLabel: 'Search skills',
    countLabel: 'Prompts',
    emptyTitle: 'No skills found',
    emptyDescription: 'No skill matches the current search or filters.',
  },
  {
    id: 'coding-work-agents',
    label: 'Coding & Work Agents',
    tableLabel: 'Coding and work agents',
    searchLabel: 'Search agents',
    countLabel: 'Tasks',
    emptyTitle: 'No agents found',
    emptyDescription: 'No agent matches the current search or filters.',
  },
  {
    id: 'agent-registry',
    label: 'Agent registry',
    tableLabel: 'Agent registry',
    searchLabel: 'Search registered agents',
    countLabel: 'Versions',
    emptyTitle: 'No registered agents found',
    emptyDescription: 'No registered agent matches the current search or filters.',
  },
  {
    id: 'labs',
    label: 'Labs',
    tableLabel: 'Labs',
    searchLabel: 'Search labs',
    countLabel: 'Models',
    emptyTitle: 'No labs found',
    emptyDescription: 'No lab matches the current search or filters.',
  },
];

/** Models 标签页的可选列；`Model` 是固定列，不在菜单里。 */
const MODEL_COLUMNS: Array<{ key: ModelColumnKey; label: string; grow: number }> = [
  { key: 'capabilities', label: 'Capabilities', grow: 260 },
  { key: 'tokens', label: 'Total tokens (7d)', grow: 180 },
  { key: 'provider', label: 'Provider', grow: 160 },
  { key: 'modified', label: 'Last modified', grow: 160 },
  { key: 'location', label: 'Location', grow: 140 },
];

/** 其余标签页的可选列；`Name` 是固定列。 */
const ITEM_COLUMNS: Array<{ key: ItemColumnKey; label: string; grow: number }> = [
  { key: 'description', label: 'Description', grow: 420 },
  { key: 'status', label: 'Status', grow: 150 },
  { key: 'count', label: 'Count', grow: 120 },
  { key: 'owner', label: 'Owner', grow: 180 },
  { key: 'itemModified', label: 'Last modified', grow: 160 },
];

const LAST_MODIFIED_OPTIONS: Array<{ value: LastModifiedValue; label: string; months: number }> = [
  { value: '30-days', label: 'Within 30 days', months: 1 },
  { value: '6-months', label: 'Within 6 months', months: 6 },
  { value: '1-year', label: 'Within 1 year', months: 12 },
];

const GOVERN_ITEMS = [
  'Governance policies',
  'Audit logs',
  'Manage providers',
  'Usage and rate limits',
];

const monthsSince = (iso: string): number => (Date.now() - new Date(iso).getTime()) / (30 * 24 * 3600_000);

const initialModelColumns = (): Record<ModelColumnKey, boolean> => ({
  capabilities: true,
  tokens: true,
  provider: true,
  modified: true,
  location: true,
});

const initialItemColumns = (): Record<ItemColumnKey, boolean> => ({
  description: true,
  status: true,
  count: true,
  owner: true,
  itemModified: true,
});

/**
 * AI Gateway（`/ml/ai-gateway`，标题「Unity Gateway」）。
 *
 * 结构按 `.refs/ai-gateway.md` 对齐：H2 + `Send feedback`、头部动作 `What's new` 与
 * `Govern` 菜单、简介「Govern and access your AI. Learn more」、7 个按钮式标签页、
 * 工具行（`Labs` 菜单 / `Capabilities` 菜单 / `Owned by me` / `Add custom model` /
 * `Search models` / `Select columns` / 左侧 `Show all filters`）、
 * 以及 `Model | Capabilities | Total tokens (7d) | Provider | Last modified | Location` 表格。
 *
 * 行内只有 `Copy` 图标按钮（原版没有行内 ⋮ 菜单，这里也不加）。
 */
export const AiGatewayPage: React.FC = () => {
  const models = useAiGatewayStore((state) => state.models);
  const items = useAiGatewayStore((state) => state.items);
  const addCustomModel = useAiGatewayStore((state) => state.addCustomModel);
  const navParams = useAppStore((state) => state.navParams);

  const [tab, setTab] = useState<AiGatewayTabId>('models');
  const [search, setSearch] = useState(navParams.q ?? '');
  const [filtersOpen, setFiltersOpen] = useState(false);
  const [ownedByMe, setOwnedByMe] = useState(navParams.filter === 'owned-by-me');
  const [labFilter, setLabFilter] = useState<string[]>([]);
  const [capabilityFilter, setCapabilityFilter] = useState<string[]>([]);
  const [providerFilter, setProviderFilter] = useState<string[]>([]);
  const [locationQuery, setLocationQuery] = useState('');
  const [lastModified, setLastModified] = useState<LastModifiedValue>('any');
  const [sort, setSort] = useState<LpSort | null>(null);
  const [visibleModelColumns, setVisibleModelColumns] = useState(initialModelColumns);
  const [visibleItemColumns, setVisibleItemColumns] = useState(initialItemColumns);
  const [detail, setDetail] = useState<{ type: 'model' | 'item'; id: string } | null>(
    navParams.id ? { type: 'model', id: navParams.id } : null,
  );
  const [whatsNewOpen, setWhatsNewOpen] = useState(false);
  const [addModelOpen, setAddModelOpen] = useState(false);
  const [customName, setCustomName] = useState('');
  const [customProvider, setCustomProvider] = useState('');
  const [customDescription, setCustomDescription] = useState('');

  const config = TABS.find((item) => item.id === tab) ?? TABS[0];

  const toggleIn = (list: string[], value: string): string[] =>
    list.includes(value) ? list.filter((item) => item !== value) : [...list, value];

  const modelRows = useMemo(() => {
    const term = search.trim().toLowerCase();
    const location = locationQuery.trim().toLowerCase();
    const filtered = models.filter((model) => {
      if (ownedByMe && model.owner !== CURRENT_USER.email) return false;
      if (labFilter.length > 0 && !labFilter.includes(model.lab)) return false;
      if (capabilityFilter.length > 0 && !capabilityFilter.some((item) => model.capabilities.includes(item))) {
        return false;
      }
      if (providerFilter.length > 0 && !providerFilter.includes(model.provider)) return false;
      if (location && !model.location.toLowerCase().includes(location)) return false;
      if (lastModified !== 'any') {
        const option = LAST_MODIFIED_OPTIONS.find((entry) => entry.value === lastModified);
        if (option && monthsSince(model.modifiedAt) > option.months) return false;
      }
      if (!term) return true;
      return (
        model.name.toLowerCase().includes(term) ||
        model.provider.toLowerCase().includes(term) ||
        model.description.toLowerCase().includes(term) ||
        model.capabilities.some((capability) => capability.toLowerCase().includes(term))
      );
    });
    if (!sort) return filtered;
    const direction = sort.direction === 'asc' ? 1 : -1;
    const compare = (a: AiGatewayModel, b: AiGatewayModel): number => {
      switch (sort.key) {
        case 'tokens':
          return (a.totalTokens7d ?? 0) - (b.totalTokens7d ?? 0);
        case 'provider':
          return a.provider.localeCompare(b.provider);
        case 'modified':
          return new Date(a.modifiedAt).getTime() - new Date(b.modifiedAt).getTime();
        case 'capabilities':
          return a.capabilities.join(', ').localeCompare(b.capabilities.join(', '));
        default:
          return a.name.localeCompare(b.name);
      }
    };
    return [...filtered].sort((a, b) => compare(a, b) * direction);
  }, [
    models,
    search,
    ownedByMe,
    labFilter,
    capabilityFilter,
    providerFilter,
    locationQuery,
    lastModified,
    sort,
  ]);

  const itemRows = useMemo(() => {
    const list = items[tab === 'models' ? 'providers' : tab];
    const term = search.trim().toLowerCase();
    const filtered = list.filter((item) => {
      if (ownedByMe && item.owner !== CURRENT_USER.email) return false;
      if (!term) return true;
      return (
        item.name.toLowerCase().includes(term) ||
        item.description.toLowerCase().includes(term) ||
        item.owner.toLowerCase().includes(term) ||
        item.tags.some((tag) => tag.toLowerCase().includes(term))
      );
    });
    if (!sort) return filtered;
    const direction = sort.direction === 'asc' ? 1 : -1;
    const compare = (a: GatewayItem, b: GatewayItem): number => {
      switch (sort.key) {
        case 'status':
          return a.status.localeCompare(b.status);
        case 'count':
          return (a.count ?? 0) - (b.count ?? 0);
        case 'owner':
          return a.owner.localeCompare(b.owner);
        case 'itemModified':
          return new Date(a.modifiedAt).getTime() - new Date(b.modifiedAt).getTime();
        default:
          return a.name.localeCompare(b.name);
      }
    };
    return [...filtered].sort((a, b) => compare(a, b) * direction);
  }, [items, tab, search, ownedByMe, sort]);

  const modelColumns = useMemo<Array<LpColumn<AiGatewayModel>>>(() => {
    const list: Array<LpColumn<AiGatewayModel>> = [
      {
        key: 'model',
        label: 'Model',
        grow: 300,
        sortable: true,
        render: (row) => <RowLink onClick={() => setDetail({ type: 'model', id: row.id })}>{row.name}</RowLink>,
      },
    ];
    for (const column of MODEL_COLUMNS) {
      if (!visibleModelColumns[column.key]) continue;
      switch (column.key) {
        case 'capabilities':
          list.push({
            key: 'capabilities',
            label: column.label,
            grow: column.grow,
            render: (row) => (row.capabilities.length > 0 ? <TagList tags={row.capabilities} max={2} /> : <CellText>—</CellText>),
          });
          break;
        case 'tokens':
          list.push({
            key: 'tokens',
            label: column.label,
            grow: column.grow,
            align: 'end',
            render: (row) => <CellText>{row.totalTokens7d === null ? '—' : formatNumber(row.totalTokens7d)}</CellText>,
          });
          break;
        case 'provider':
          list.push({
            key: 'provider',
            label: column.label,
            grow: column.grow,
            sortable: true,
            render: (row) => <CellText>{row.provider}</CellText>,
          });
          break;
        case 'modified':
          list.push({
            key: 'modified',
            label: column.label,
            grow: column.grow,
            sortable: true,
            render: (row) => <CellText>{formatDate(row.modifiedAt)}</CellText>,
          });
          break;
        case 'location':
          list.push({
            key: 'location',
            label: column.label,
            grow: column.grow,
            render: (row) => <MetaText>{row.location}</MetaText>,
          });
          break;
      }
    }
    return list;
  }, [visibleModelColumns]);

  const itemColumns = useMemo<Array<LpColumn<GatewayItem>>>(() => {
    const list: Array<LpColumn<GatewayItem>> = [
      {
        key: 'name',
        label: 'Name',
        grow: 280,
        sortable: true,
        render: (row) => <RowLink onClick={() => setDetail({ type: 'item', id: row.id })}>{row.name}</RowLink>,
      },
    ];
    for (const column of ITEM_COLUMNS) {
      if (!visibleItemColumns[column.key]) continue;
      switch (column.key) {
        case 'description':
          list.push({
            key: 'description',
            label: column.label,
            grow: column.grow,
            render: (row) => <CellText title={row.description}>{row.description}</CellText>,
          });
          break;
        case 'status':
          list.push({
            key: 'status',
            label: column.label,
            grow: column.grow,
            sortable: true,
            render: (row) => <CellText>{row.status}</CellText>,
          });
          break;
        case 'count':
          list.push({
            key: 'count',
            label: config.countLabel,
            grow: column.grow,
            align: 'end',
            render: (row) => <CellText>{row.count === null ? '—' : formatNumber(row.count)}</CellText>,
          });
          break;
        case 'owner':
          list.push({
            key: 'owner',
            label: column.label,
            grow: column.grow,
            sortable: true,
            render: (row) => <CellText>{row.owner}</CellText>,
          });
          break;
        case 'itemModified':
          list.push({
            key: 'itemModified',
            label: column.label,
            grow: column.grow,
            sortable: true,
            render: (row) => <CellText>{formatDate(row.modifiedAt)}</CellText>,
          });
          break;
      }
    }
    return list;
  }, [visibleItemColumns, config.countLabel]);

  const columnsMenu = tab === 'models' ? (
    <Menu>
      {MODEL_COLUMNS.map((column) => (
        <MenuItem
          key={column.key}
          checkable
          checked={visibleModelColumns[column.key]}
          label={column.label}
          closeOnSelect={false}
          onSelect={() =>
            setVisibleModelColumns((prev) => ({ ...prev, [column.key]: !prev[column.key] }))
          }
        />
      ))}
    </Menu>
  ) : (
    <Menu>
      {ITEM_COLUMNS.map((column) => (
        <MenuItem
          key={column.key}
          checkable
          checked={visibleItemColumns[column.key]}
          label={column.key === 'count' ? config.countLabel : column.label}
          closeOnSelect={false}
          onSelect={() => setVisibleItemColumns((prev) => ({ ...prev, [column.key]: !prev[column.key] }))}
        />
      ))}
    </Menu>
  );

  const selectColumns = (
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
      {columnsMenu}
    </Dropdown>
  );

  const empty = (
    <LpEmpty
      title={config.emptyTitle}
      description={config.emptyDescription}
      actions={
        tab === 'models' ? (
          <Button onClick={() => setAddModelOpen(true)}>Add custom model</Button>
        ) : undefined
      }
    />
  );

  const modelDetail = detail?.type === 'model' ? (models.find((model) => model.id === detail.id) ?? null) : null;
  const itemDetail =
    detail?.type === 'item'
      ? (items[tab === 'models' ? 'providers' : tab].find((item) => item.id === detail.id) ?? null)
      : null;

  const submitCustomModel = () => {
    const name = customName.trim();
    if (!name) {
      toast.warning('Model name is required', 'Enter a name for the custom model.');
      return;
    }
    addCustomModel({ name, provider: customProvider.trim(), description: customDescription.trim() });
    setCustomName('');
    setCustomProvider('');
    setCustomDescription('');
    setAddModelOpen(false);
    toast.success('Custom model added', `${name} is now registered in the workspace.`);
  };

  return (
    <ListPage className="db-aigw">
      <PageTitle
        title={
          <>
            Unity Gateway{' '}
            <span className="db-aigw__feedback">
              <LinkButton onClick={() => toast.info('Send feedback', 'This replica does not submit feedback.')}>
                Send feedback
              </LinkButton>
            </span>
          </>
        }
        subtitle={
          <>
            Govern and access your AI.{' '}
            <a
              href="#"
              onClick={(event) => {
                event.preventDefault();
                toast.info('Unity Gateway documentation', 'This replica does not link to external documentation.');
              }}
            >
              Learn more
            </a>
          </>
        }
        actions={
          <>
            <Button onClick={() => setWhatsNewOpen(true)}>What's new</Button>
            <Dropdown
              align="end"
              trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
                <button
                  type="button"
                  className="db-lp__ghost"
                  aria-label="Govern"
                  aria-expanded={expanded}
                  aria-haspopup={haspopup}
                >
                  <span>Govern</span>
                  <Icon name="chevron-down" />
                </button>
              )}
            >
              <Menu>
                {GOVERN_ITEMS.map((item) => (
                  <MenuItem
                    key={item}
                    label={item}
                    onSelect={() => toast.info(item, 'This replica does not open the governance console.')}
                  />
                ))}
              </Menu>
            </Dropdown>
          </>
        }
      />

      <LpTabs
        ariaLabel="Unity Gateway"
        value={tab}
        onChange={(id) => setTab(id as AiGatewayTabId)}
        tabs={TABS.map((item) => ({ id: item.id, label: item.label }))}
      />

      <LpToolbar className="db-aigw__toolbar">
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
        <ChipMenu label="Labs" ariaLabel="Labs filter" active={labFilter.length > 0} multiselectable>
          {AI_GATEWAY_LABS.map((lab) => (
            <MenuItem
              key={lab}
              checkable
              checked={labFilter.includes(lab)}
              label={lab}
              closeOnSelect={false}
              onSelect={() => setLabFilter((prev) => toggleIn(prev, lab))}
            />
          ))}
        </ChipMenu>
        <ChipMenu label="Capabilities" ariaLabel="Capabilities filter" active={capabilityFilter.length > 0} multiselectable>
          {AI_GATEWAY_CAPABILITIES.map((capability) => (
            <MenuItem
              key={capability}
              checkable
              checked={capabilityFilter.includes(capability)}
              label={capability}
              closeOnSelect={false}
              onSelect={() => setCapabilityFilter((prev) => toggleIn(prev, capability))}
            />
          ))}
        </ChipMenu>
        <Chip label="Owned by me" active={ownedByMe} onClick={() => setOwnedByMe((value) => !value)} />
        <Button icon="plus" onClick={() => setAddModelOpen(true)}>
          Add custom model
        </Button>
        <span className="db-aigw__toolbar-spacer" />
        <LpSearch
          className="db-aigw__search"
          compact
          value={search}
          onChange={setSearch}
          placeholder={config.searchLabel}
          ariaLabel={config.searchLabel}
        />
        {selectColumns}
      </LpToolbar>

      <LpBody>
        {filtersOpen ? (
          <FilterPanel ariaLabel="Unity Gateway filters">
            <FilterSection title="Provider">
              <FilterCheckboxList
                options={AI_GATEWAY_PROVIDERS.map((provider) => ({ value: provider, label: provider }))}
                selected={providerFilter}
                onChange={setProviderFilter}
              />
            </FilterSection>
            <FilterSection title="Capabilities">
              <FilterCheckboxList
                options={AI_GATEWAY_CAPABILITIES.map((capability) => ({ value: capability, label: capability }))}
                selected={capabilityFilter}
                onChange={setCapabilityFilter}
              />
            </FilterSection>
            <FilterSection title="Location">
              <Input
                placeholder="Select location"
                aria-label="Select location"
                value={locationQuery}
                onChange={(event) => setLocationQuery(event.target.value)}
              />
            </FilterSection>
            <FilterSection title="Last Modified">
              <div className="db-lp__filterlist">
                <Radio
                  name="aigw-last-modified"
                  checked={lastModified === 'any'}
                  onChange={() => setLastModified('any')}
                  label="Any time"
                />
                {LAST_MODIFIED_OPTIONS.map((option) => (
                  <Radio
                    key={option.value}
                    name="aigw-last-modified"
                    checked={lastModified === option.value}
                    onChange={() => setLastModified(option.value)}
                    label={option.label}
                  />
                ))}
              </div>
            </FilterSection>
          </FilterPanel>
        ) : null}

        <LpMain>
          <SectionRow>
            <SectionTitle>{config.label}</SectionTitle>
            <LpControls>
              <LinkButton onClick={() => toast.info('Send feedback', 'This replica does not submit feedback.')}>
                Send feedback
              </LinkButton>
            </LpControls>
          </SectionRow>

          {tab === 'models' ? (
            <LpTable
              ariaLabel={config.tableLabel}
              columns={modelColumns}
              rows={modelRows}
              getRowKey={(row) => row.id}
              onRowClick={(row) => setDetail({ type: 'model', id: row.id })}
              rowActions={(row) => (
                <RowIconButton
                  icon="copy"
                  label="Copy"
                  onClick={() => {
                    void copyText(row.name);
                    toast.success('Copied', `${row.name} copied to the clipboard.`);
                  }}
                />
              )}
              sort={sort}
              onSortChange={setSort}
              empty={empty}
            />
          ) : (
            <LpTable
              ariaLabel={config.tableLabel}
              columns={itemColumns}
              rows={itemRows}
              getRowKey={(row) => row.id}
              onRowClick={(row) => setDetail({ type: 'item', id: row.id })}
              sort={sort}
              onSortChange={setSort}
              empty={empty}
            />
          )}
        </LpMain>
      </LpBody>

      <Modal open={whatsNewOpen} onClose={() => setWhatsNewOpen(false)} title="What's new" width={520}>
        <div className="db-aigw__whatsnew">
          <Tag tone="accent">Preview</Tag>
          <p>
            Unity Gateway now routes every foundation model call through a single governed endpoint. Permissions,
            rate limits and usage tracking follow the workspace.
          </p>
          <p>Agent registry entries can be promoted from the Labs tab without redeploying.</p>
        </div>
      </Modal>

      <Modal
        open={addModelOpen}
        onClose={() => setAddModelOpen(false)}
        title="Add custom model"
        width={520}
        footer={
          <>
            <Button onClick={() => setAddModelOpen(false)}>Cancel</Button>
            <Button variant="primary" onClick={submitCustomModel}>
              Add model
            </Button>
          </>
        }
      >
        <div className="db-aigw__form">
          <label className="db-aigw__field">
            <span>Name</span>
            <Input
              value={customName}
              aria-label="Model name"
              placeholder="my-custom-model"
              onChange={(event) => setCustomName(event.target.value)}
            />
          </label>
          <label className="db-aigw__field">
            <span>Provider</span>
            <Input
              value={customProvider}
              aria-label="Model provider"
              placeholder="Custom"
              onChange={(event) => setCustomProvider(event.target.value)}
            />
          </label>
          <label className="db-aigw__field">
            <span>Description</span>
            <Textarea
              value={customDescription}
              aria-label="Model description"
              placeholder="What this model is used for"
              onChange={(event) => setCustomDescription(event.target.value)}
            />
          </label>
        </div>
      </Modal>

      <Modal
        open={modelDetail !== null}
        onClose={() => setDetail(null)}
        title={modelDetail?.name}
        width={560}
        footer={<Button onClick={() => setDetail(null)}>Close</Button>}
      >
        {modelDetail ? (
          <div className="db-aigw__detail">
            <div>{modelDetail.description}</div>
            <KeyValueList
              items={[
                { label: 'Provider', value: modelDetail.provider },
                {
                  label: 'Capabilities',
                  value:
                    modelDetail.capabilities.length > 0 ? (
                      <TagList tags={modelDetail.capabilities} max={8} />
                    ) : (
                      '—'
                    ),
                },
                {
                  label: 'Total tokens (7d)',
                  value: modelDetail.totalTokens7d === null ? '—' : formatNumber(modelDetail.totalTokens7d),
                },
                { label: 'Last modified', value: formatDate(modelDetail.modifiedAt) },
                { label: 'Location', value: modelDetail.location },
                { label: 'Owner', value: modelDetail.owner },
                { label: 'Lab', value: modelDetail.lab },
                { label: 'Origin', value: modelDetail.custom ? 'Custom model' : 'Unity Gateway' },
              ]}
            />
          </div>
        ) : null}
      </Modal>

      <Modal
        open={itemDetail !== null}
        onClose={() => setDetail(null)}
        title={itemDetail?.name}
        width={560}
        footer={<Button onClick={() => setDetail(null)}>Close</Button>}
      >
        {itemDetail ? (
          <div className="db-aigw__detail">
            <div>{itemDetail.description}</div>
            <KeyValueList
              items={[
                { label: 'Status', value: itemDetail.status },
                { label: config.countLabel, value: itemDetail.count === null ? '—' : formatNumber(itemDetail.count) },
                { label: 'Owner', value: itemDetail.owner },
                { label: 'Last modified', value: formatDate(itemDetail.modifiedAt) },
                { label: 'Tags', value: <TagList tags={itemDetail.tags} max={8} /> },
              ]}
            />
          </div>
        ) : null}
      </Modal>
    </ListPage>
  );
};
