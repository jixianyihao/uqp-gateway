import React, { useMemo, useRef, useState } from 'react';
import {
  Button,
  Checkbox,
  Drawer,
  Dropdown,
  Input,
  KeyValueList,
  Menu,
  MenuItem,
  Modal,
  Popover,
  Radio,
  Textarea,
  toast,
} from '../../components';
import { Icon } from '../../icons/Icon';
import { copyText, formatDate, formatRelativeTime } from '../../lib/format';
import { useAppStore } from '../../store/appStore';
import { CURRENT_USER } from '../../store/seed';
import {
  CellText,
  FavoriteButton,
  GhostMenu,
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
  RowLink,
  SectionRow,
  SectionTitle,
  TagList,
  type LpColumn,
  type LpSort,
} from '../shared';
import {
  EXPERIMENT_TAGS,
  EXPERIMENT_TYPES,
  useExperimentsStore,
  type ExperimentRow,
  type ExperimentTabId,
  type ExperimentType,
} from './store';
import '../../styles/pages-experiments.css';

type OptionalColumnKey = 'type' | 'description' | 'createdBy' | 'modified';
type OwnerScope = 'all' | 'owned-by-me';
type LastModifiedValue = 'any' | '7-days' | '30-days';

const OPTIONAL_COLUMNS: Array<{ key: OptionalColumnKey; label: string; grow: number }> = [
  { key: 'type', label: 'Type', grow: 160 },
  { key: 'description', label: 'Description', grow: 360 },
  { key: 'createdBy', label: 'Created by', grow: 200 },
  { key: 'modified', label: 'Last modified', grow: 180 },
];

const SORT_OPTIONS: Array<{ key: string; label: string }> = [
  { key: 'recent', label: 'Recent' },
  { key: 'name', label: 'Name' },
  { key: 'modified', label: 'Last modified' },
  { key: 'createdBy', label: 'Created by' },
];

const LAST_MODIFIED_OPTIONS: Array<{ value: LastModifiedValue; label: string; days: number }> = [
  { value: '7-days', label: 'Within 7 days', days: 7 },
  { value: '30-days', label: 'Within 30 days', days: 30 },
];

const initialColumns = (): Record<OptionalColumnKey, boolean> => ({
  type: true,
  description: true,
  createdBy: true,
  modified: true,
});

const daysSince = (iso: string): number => (Date.now() - new Date(iso).getTime()) / (24 * 3600_000);

/**
 * Experiments（`/ml/experiments`）。
 *
 * 结构按 `.refs/experiments.md` 对齐：H2「Experiments」、`All | Agents | Machine learning |
 * Forecasting`（带 Preview 徽标）四个标签页、可关闭的 MLflow 横幅、
 * `Recent` 排序 / `Owned by me` 与 `All` 单选 / `Filters` 弹层 / `Select columns` 菜单 /
 * `Filter experiments` 输入框 / 分裂按钮 `Create experiment` 的工具行，
 * 以及 `Name | Type | Description | Created by | Last modified` 表格（含 `Select all` 复选框）。
 *
 * 行内 ⋮ 菜单、创建菜单项、筛选弹层内容、详情抽屉都是自行设计的（参考里未采集）。
 */
export const ExperimentsPage: React.FC = () => {
  const experiments = useExperimentsStore((state) => state.experiments);
  const toggleFavorite = useExperimentsStore((state) => state.toggleFavorite);
  const deleteExperiment = useExperimentsStore((state) => state.deleteExperiment);
  const createExperiment = useExperimentsStore((state) => state.createExperiment);
  const navParams = useAppStore((state) => state.navParams);

  const [tab, setTab] = useState<ExperimentTabId>('all');
  const [search, setSearch] = useState(navParams.q ?? '');
  const [bannerVisible, setBannerVisible] = useState(true);
  const [ownerScope, setOwnerScope] = useState<OwnerScope>(
    navParams.filter === 'owned-by-me' ? 'owned-by-me' : 'all',
  );
  const [filtersOpen, setFiltersOpen] = useState(false);
  const [createdByQuery, setCreatedByQuery] = useState('');
  const [lastModified, setLastModified] = useState<LastModifiedValue>('any');
  const [tagFilter, setTagFilter] = useState<string[]>([]);
  const [sort, setSort] = useState<LpSort | null>({ key: 'recent', direction: 'desc' });
  const [visibleColumns, setVisibleColumns] = useState<Record<OptionalColumnKey, boolean>>(initialColumns);
  const [selected, setSelected] = useState<string[]>([]);
  const [detailId, setDetailId] = useState<string | null>(navParams.id ?? null);
  const [createOpen, setCreateOpen] = useState(false);
  const [createType, setCreateType] = useState<ExperimentType>('Agents');
  const [createName, setCreateName] = useState('');
  const [createDescription, setCreateDescription] = useState('');
  const [pendingDelete, setPendingDelete] = useState<string | null>(null);

  const filtersRef = useRef<HTMLButtonElement | null>(null);

  const toggleColumn = (key: OptionalColumnKey) =>
    setVisibleColumns((prev) => ({ ...prev, [key]: !prev[key] }));

  const rows = useMemo(() => {
    const term = search.trim().toLowerCase();
    const createdBy = createdByQuery.trim().toLowerCase();
    const filtered = experiments.filter((experiment) => {
      if (tab === 'agents' && experiment.type !== 'Agents') return false;
      if (tab === 'machine-learning' && experiment.type !== 'Machine learning') return false;
      if (tab === 'forecasting' && experiment.type !== 'Forecasting') return false;
      if (ownerScope === 'owned-by-me' && experiment.createdBy !== CURRENT_USER.email) return false;
      if (createdBy && !experiment.createdBy.toLowerCase().includes(createdBy)) return false;
      if (tagFilter.length > 0 && !tagFilter.some((tag) => experiment.tags.includes(tag))) return false;
      if (lastModified !== 'any') {
        const option = LAST_MODIFIED_OPTIONS.find((entry) => entry.value === lastModified);
        if (option && daysSince(experiment.modifiedAt) > option.days) return false;
      }
      if (!term) return true;
      return (
        experiment.name.toLowerCase().includes(term) ||
        experiment.type.toLowerCase().includes(term) ||
        experiment.description.toLowerCase().includes(term) ||
        experiment.createdBy.toLowerCase().includes(term) ||
        experiment.tags.some((tag) => tag.toLowerCase().includes(term))
      );
    });

    if (!sort) return filtered;
    const direction = sort.direction === 'asc' ? 1 : -1;
    const compare = (a: ExperimentRow, b: ExperimentRow): number => {
      switch (sort.key) {
        case 'name':
          return a.name.localeCompare(b.name);
        case 'modified':
          return new Date(a.modifiedAt).getTime() - new Date(b.modifiedAt).getTime();
        case 'createdBy':
          return a.createdBy.localeCompare(b.createdBy);
        case 'type':
          return a.type.localeCompare(b.type);
        default:
          return new Date(a.modifiedAt).getTime() - new Date(b.modifiedAt).getTime();
      }
    };
    return [...filtered].sort((a, b) => compare(a, b) * direction);
  }, [experiments, tab, search, ownerScope, createdByQuery, tagFilter, lastModified, sort]);

  const columns = useMemo<Array<LpColumn<ExperimentRow>>>(() => {
    const list: Array<LpColumn<ExperimentRow>> = [
      {
        key: 'select',
        label: '',
        width: 40,
        header: (
          <Checkbox
            ariaLabel="Select all"
            checked={rows.length > 0 && rows.every((row) => selected.includes(row.id))}
            indeterminate={rows.some((row) => selected.includes(row.id)) && rows.length > 0 && !rows.every((row) => selected.includes(row.id))}
            onChange={(checked) => setSelected(checked ? rows.map((row) => row.id) : [])}
          />
        ),
        render: (row) => (
          <Checkbox
            ariaLabel={`Select ${row.name}`}
            checked={selected.includes(row.id)}
            onChange={(checked) =>
              setSelected((prev) => (checked ? [...prev, row.id] : prev.filter((id) => id !== row.id)))
            }
          />
        ),
      },
      {
        key: 'name',
        label: 'Name',
        grow: 260,
        sortable: true,
        render: (row) => <RowLink onClick={() => setDetailId(row.id)}>{row.name}</RowLink>,
      },
    ];
    for (const column of OPTIONAL_COLUMNS) {
      if (!visibleColumns[column.key]) continue;
      switch (column.key) {
        case 'type':
          list.push({
            key: 'type',
            label: column.label,
            grow: column.grow,
            sortable: true,
            render: (row) => <CellText>{row.type}</CellText>,
          });
          break;
        case 'description':
          list.push({
            key: 'description',
            label: column.label,
            grow: column.grow,
            render: (row) => <CellText title={row.description}>{row.description}</CellText>,
          });
          break;
        case 'createdBy':
          list.push({
            key: 'createdBy',
            label: column.label,
            grow: column.grow,
            sortable: true,
            render: (row) => <CellText>{row.createdBy}</CellText>,
          });
          break;
        case 'modified':
          list.push({
            key: 'modified',
            label: column.label,
            grow: column.grow,
            sortable: true,
            render: (row) => <CellText>{formatRelativeTime(row.modifiedAt)}</CellText>,
          });
          break;
      }
    }
    return list;
  }, [visibleColumns, rows, selected]);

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

  const createMenu = (
    <Menu>
      <MenuItem
        label="Blank experiment"
        onSelect={() => {
          setCreateType('Agents');
          setCreateOpen(true);
        }}
      />
      <MenuItem
        label="Machine learning experiment"
        onSelect={() => {
          setCreateType('Machine learning');
          setCreateOpen(true);
        }}
      />
      <MenuItem
        label="Forecasting experiment"
        onSelect={() => {
          setCreateType('Forecasting');
          setCreateOpen(true);
        }}
      />
    </Menu>
  );

  const rowMenu = (row: ExperimentRow) => (
    <Dropdown
      align="end"
      trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
        <button
          type="button"
          className="db-lp__iconbtn"
          aria-label={`More actions for ${row.name}`}
          aria-expanded={expanded}
          aria-haspopup={haspopup}
        >
          <Icon name="more-vertical" size={16} />
        </button>
      )}
    >
      <Menu>
        <MenuItem
          label="Open in MLflow"
          onSelect={() => toast.info('Open in MLflow', 'This replica does not open MLflow.')}
        />
        <MenuItem
          label="Copy experiment name"
          onSelect={() => {
            void copyText(row.name);
            toast.success('Copied', `${row.name} copied to the clipboard.`);
          }}
        />
        <MenuItem
          label={row.favorite ? 'Remove from favorites' : 'Add to favorites'}
          onSelect={() => toggleFavorite(row.id)}
        />
        <MenuItem label="Delete experiment" danger onSelect={() => setPendingDelete(row.id)} />
      </Menu>
    </Dropdown>
  );

  const empty =
    experiments.length === 0 ? (
      <LpEmpty
        title="No experiments yet"
        description={
          <>
            There are no experiments created yet.{' '}
            <a
              href="#"
              onClick={(event) => {
                event.preventDefault();
                toast.info('Experiments documentation', 'This replica does not link to external documentation.');
              }}
            >
              Learn more about experiments.
            </a>
          </>
        }
        actions={<Button onClick={() => setCreateOpen(true)}>Create experiment</Button>}
      />
    ) : (
      <LpEmpty
        title="No experiments match your filters"
        description="Try using a different keyword or clearing the filters."
      />
    );

  const detail = detailId ? (experiments.find((experiment) => experiment.id === detailId) ?? null) : null;
  const pending = pendingDelete ? (experiments.find((experiment) => experiment.id === pendingDelete) ?? null) : null;

  const submitCreate = () => {
    const name = createName.trim();
    if (!name) {
      toast.warning('Experiment name is required', 'Enter a name for the new experiment.');
      return;
    }
    createExperiment({ name, type: createType, description: createDescription.trim() });
    setCreateName('');
    setCreateDescription('');
    setCreateOpen(false);
    toast.success('Experiment created', `${name} is ready to use.`);
  };

  return (
    <ListPage className="db-exp">
      <PageTitle
        title="Experiments"
        actions={
          <LinkButton onClick={() => toast.info('Send feedback', 'This replica does not submit feedback.')}>
            Send feedback
          </LinkButton>
        }
      />

      {bannerVisible ? (
        <div className="db-lp__banner db-exp__banner" role="status">
          <div className="db-lp__banner-body">
            <h3 className="db-exp__banner-title">Build better agents with MLflow</h3>
            <p>Use MLflow Tracing and Evaluation to understand, improve, and monitor your agents.</p>
          </div>
          <div className="db-lp__banner-actions">
            <Button
              variant="primary"
              onClick={() => toast.info('Explore MLflow', 'This replica does not link to external documentation.')}
            >
              Explore MLflow
            </Button>
          </div>
          <button
            type="button"
            className="db-lp__iconbtn db-lp__banner-close"
            aria-label="Dismiss MLflow introduction"
            onClick={() => setBannerVisible(false)}
          >
            <Icon name="close" size={14} />
          </button>
        </div>
      ) : null}

      <LpTabs
        ariaLabel="Experiments"
        value={tab}
        onChange={(id) => setTab(id as ExperimentTabId)}
        tabs={[
          { id: 'all', label: 'All' },
          { id: 'agents', label: 'Agents' },
          { id: 'machine-learning', label: 'Machine learning' },
          { id: 'forecasting', label: 'Forecasting', badge: 'Preview' },
        ]}
      />

      <LpToolbar className="db-exp__toolbar">
        <GhostMenu
          label={SORT_OPTIONS.find((option) => option.key === sort?.key)?.label ?? 'Recent'}
          ariaLabel="Sort experiments"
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
        <div className="db-exp__scope" role="radiogroup" aria-label="Experiment owner">
          <Radio
            name="exp-owner-scope"
            checked={ownerScope === 'owned-by-me'}
            onChange={() => setOwnerScope('owned-by-me')}
            label="Owned by me"
          />
          <Radio
            name="exp-owner-scope"
            checked={ownerScope === 'all'}
            onChange={() => setOwnerScope('all')}
            label="All"
          />
        </div>
        <button
          ref={filtersRef}
          type="button"
          className={
            filtersOpen || createdByQuery || tagFilter.length > 0 || lastModified !== 'any'
              ? 'db-chip db-chip--menu db-chip--active'
              : 'db-chip db-chip--menu'
          }
          aria-label="Filters"
          aria-haspopup="dialog"
          aria-expanded={filtersOpen}
          onClick={() => setFiltersOpen((value) => !value)}
        >
          <Icon name="filter" />
          <span>Filters</span>
          <Icon name="chevron-down" />
        </button>
        {selectColumns}
        <LpSearch
          className="db-exp__search"
          compact
          value={search}
          onChange={setSearch}
          placeholder="Filter experiments"
          ariaLabel="Filter experiments"
        />
        <span className="db-exp__toolbar-spacer" />
        <div className="db-exp__split">
          <Dropdown
            align="end"
            trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
              <button
                type="button"
                className="db-btn db-btn--primary"
                aria-label="Create experiment"
                aria-haspopup={haspopup}
                aria-expanded={expanded}
              >
                Create experiment
              </button>
            )}
          >
            {createMenu}
          </Dropdown>
          <Dropdown
            align="end"
            trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
              <button
                type="button"
                className="db-btn db-btn--primary db-btn--icon-only"
                aria-label="More create options"
                aria-haspopup={haspopup}
                aria-expanded={expanded}
              >
                <Icon name="chevron-down" />
              </button>
            )}
          >
            {createMenu}
          </Dropdown>
        </div>
      </LpToolbar>

      <Popover
        open={filtersOpen}
        anchor={filtersRef.current}
        side="bottom"
        align="start"
        role="dialog"
        aria-label="Experiment filters"
        onClose={() => setFiltersOpen(false)}
      >
        <div className="db-exp__filters">
          <div className="db-exp__filters-title">Filters</div>
          <label className="db-exp__filters-field">
            <span>Created by</span>
            <Input
              size="small"
              aria-label="Created by"
              placeholder="Filter by creator"
              value={createdByQuery}
              onChange={(event) => setCreatedByQuery(event.target.value)}
            />
          </label>
          <div className="db-exp__filters-field">
            <span>Last modified</span>
            <div className="db-lp__filterlist">
              <Radio
                name="exp-last-modified"
                checked={lastModified === 'any'}
                onChange={() => setLastModified('any')}
                label="Any time"
              />
              {LAST_MODIFIED_OPTIONS.map((option) => (
                <Radio
                  key={option.value}
                  name="exp-last-modified"
                  checked={lastModified === option.value}
                  onChange={() => setLastModified(option.value)}
                  label={option.label}
                />
              ))}
            </div>
          </div>
          <div className="db-exp__filters-field">
            <span>Tags</span>
            <div className="db-lp__filterlist">
              {EXPERIMENT_TAGS.map((tag) => (
                <Checkbox
                  key={tag}
                  checked={tagFilter.includes(tag)}
                  label={tag}
                  onChange={(checked) =>
                    setTagFilter((prev) =>
                      checked ? [...prev, tag] : prev.filter((item) => item !== tag),
                    )
                  }
                />
              ))}
            </div>
          </div>
          <div className="db-exp__filters-actions">
            <Button
              size="small"
              onClick={() => {
                setCreatedByQuery('');
                setTagFilter([]);
                setLastModified('any');
              }}
            >
              Clear filters
            </Button>
            <Button size="small" variant="primary" onClick={() => setFiltersOpen(false)}>
              Apply
            </Button>
          </div>
        </div>
      </Popover>

      <LpBody>
        <LpMain>
          <SectionRow>
            <SectionTitle count={rows.length > 0 ? rows.length : undefined}>
              {tab === 'all' ? 'All experiments' : tab === 'agents' ? 'Agent experiments' : tab === 'machine-learning' ? 'Machine learning experiments' : 'Forecasting experiments'}
            </SectionTitle>
            <LpControls>
              {selected.length > 0 ? (
                <>
                  <MetaText>{selected.length} selected</MetaText>
                  <LinkButton onClick={() => setSelected([])}>Clear selection</LinkButton>
                </>
              ) : null}
              <LinkButton onClick={() => toast.info('Send feedback', 'This replica does not submit feedback.')}>
                Send feedback
              </LinkButton>
            </LpControls>
          </SectionRow>

          <LpTable
            ariaLabel="Experiments"
            columns={columns}
            rows={rows}
            getRowKey={(row) => row.id}
            onRowClick={(row) => setDetailId(row.id)}
            rowActions={(row) => (
              <>
                <FavoriteButton active={row.favorite} onToggle={() => toggleFavorite(row.id)} />
                {rowMenu(row)}
              </>
            )}
            sort={sort}
            onSortChange={setSort}
            empty={empty}
          />
        </LpMain>
      </LpBody>

      <Drawer
        open={detail !== null}
        onClose={() => setDetailId(null)}
        title={detail?.name}
        width={480}
        footer={<Button onClick={() => setDetailId(null)}>Close</Button>}
      >
        {detail ? (
          <div className="db-exp__detail">
            <div>{detail.description}</div>
            <KeyValueList
              items={[
                { label: 'Type', value: detail.type },
                { label: 'Created by', value: detail.createdBy },
                { label: 'Created', value: formatDate(detail.createdAt) },
                { label: 'Last modified', value: formatRelativeTime(detail.modifiedAt) },
                { label: 'Tags', value: <TagList tags={detail.tags} max={8} /> },
              ]}
            />
          </div>
        ) : null}
      </Drawer>

      <Modal
        open={createOpen}
        onClose={() => setCreateOpen(false)}
        title="Create experiment"
        width={520}
        footer={
          <>
            <Button onClick={() => setCreateOpen(false)}>Cancel</Button>
            <Button variant="primary" onClick={submitCreate}>
              Create
            </Button>
          </>
        }
      >
        <div className="db-exp__form">
          <label className="db-exp__field">
            <span>Name</span>
            <Input
              value={createName}
              aria-label="Experiment name"
              placeholder="my-experiment"
              onChange={(event) => setCreateName(event.target.value)}
            />
          </label>
          <div className="db-exp__field">
            <span>Type</span>
            <div className="db-lp__filterlist">
              {EXPERIMENT_TYPES.map((type) => (
                <Radio
                  key={type}
                  name="exp-create-type"
                  checked={createType === type}
                  onChange={() => setCreateType(type)}
                  label={type}
                />
              ))}
            </div>
          </div>
          <label className="db-exp__field">
            <span>Description</span>
            <Textarea
              value={createDescription}
              aria-label="Experiment description"
              placeholder="What this experiment measures"
              onChange={(event) => setCreateDescription(event.target.value)}
            />
          </label>
        </div>
      </Modal>

      <Modal
        open={pending !== null}
        onClose={() => setPendingDelete(null)}
        title="Delete experiment"
        width={480}
        footer={
          <>
            <Button onClick={() => setPendingDelete(null)}>Cancel</Button>
            <Button
              variant="danger"
              onClick={() => {
                if (pending) {
                  deleteExperiment(pending.id);
                  setSelected((prev) => prev.filter((id) => id !== pending.id));
                  toast.success('Experiment deleted', `${pending.name} was removed.`);
                }
                setPendingDelete(null);
              }}
            >
              Delete
            </Button>
          </>
        }
      >
        <div className="db-exp__confirm">
          Delete <strong>{pending?.name}</strong>? Runs and traces of this experiment are removed as well.
        </div>
      </Modal>
    </ListPage>
  );
};
