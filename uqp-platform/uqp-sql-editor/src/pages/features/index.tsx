import React, { useMemo, useRef, useState } from 'react';
import {
  Button,
  Checkbox,
  Combobox,
  Drawer,
  Dropdown,
  IconButton,
  KeyValueList,
  Menu,
  MenuItem,
  Modal,
  Popover,
  Radio,
  Select,
  Textarea,
  toast,
} from '../../components';
import { Icon } from '../../icons/Icon';
import { copyText, formatRelativeTime } from '../../lib/format';
import { useAppStore } from '../../store/appStore';
import { CURRENT_USER } from '../../store/seed';
import {
  CellText,
  Chip,
  LinkButton,
  ListPage,
  LpBody,
  LpControls,
  LpEmpty,
  LpMain,
  LpSearch,
  LpTable,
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
  FEATURE_CATALOGS,
  FEATURE_TAGS,
  useFeaturesStore,
  type FeatureKind,
  type FeatureSource,
  type FeatureTableRow,
} from './store';
import '../../styles/pages-features.css';

type KindFilter = FeatureKind | 'all';
type SourceFilter = FeatureSource | 'all';

const SORT_OPTIONS: Array<{ value: string; label: string; aria: string }> = [
  { value: 'relevance', label: 'Sort by: Relevance', aria: 'Relevance' },
  { value: 'last-written', label: 'Sort by: Last written', aria: 'Last written' },
  { value: 'name', label: 'Sort by: Table name', aria: 'Table name' },
  { value: 'owner', label: 'Sort by: Owner', aria: 'Owner' },
];

const PERMISSION_OPTIONS = [
  { value: 'read', label: 'Read' },
  { value: 'write', label: 'Write' },
  { value: 'manage', label: 'Manage' },
];

/** Relevance：在线存储数、标签数与最近写入时间的加权和（自行设计）。 */
const relevanceScore = (row: FeatureTableRow): number =>
  row.onlineStores.length * 3 +
  row.tags.length +
  Math.max(0, 30 - (Date.now() - new Date(row.lastWritten).getTime()) / (24 * 3600_000)) / 30;

interface FilterListboxProps {
  label: string;
  ariaLabel: string;
  options: string[];
  selected: string[];
  onChange: (next: string[]) => void;
}

/** 工具行里的多选列表框（参考里是 listbox，aria-label 为 `Open … dropdown`）。 */
const FilterListbox: React.FC<FilterListboxProps> = ({ label, ariaLabel, options, selected, onChange }) => {
  const [open, setOpen] = useState(false);
  const anchorRef = useRef<HTMLButtonElement | null>(null);

  const toggle = (option: string) =>
    onChange(selected.includes(option) ? selected.filter((item) => item !== option) : [...selected, option]);

  return (
    <>
      <button
        ref={anchorRef}
        type="button"
        className={selected.length > 0 ? 'db-chip db-chip--menu db-chip--active' : 'db-chip db-chip--menu'}
        aria-label={ariaLabel}
        aria-haspopup="listbox"
        aria-expanded={open}
        onClick={() => setOpen((value) => !value)}
      >
        <span>{label}</span>
        {selected.length > 0 ? <span className="db-lp__chipcount">{selected.length}</span> : null}
        <Icon name="chevron-down" />
      </button>
      <Popover open={open} anchor={anchorRef.current} side="bottom" align="start" onClose={() => setOpen(false)}>
        <div className="db-feat__listbox" role="listbox" aria-multiselectable="true" aria-label={ariaLabel}>
          {options.map((option) => (
            <div
              key={option}
              role="option"
              aria-selected={selected.includes(option)}
              className="db-feat__option"
              onClick={() => toggle(option)}
            >
              <span className="db-feat__option-check">
                {selected.includes(option) ? <Icon name="check" size={12} strokeWidth={2} /> : null}
              </span>
              <span className="db-feat__option-label">{option}</span>
            </div>
          ))}
        </div>
      </Popover>
    </>
  );
};

/**
 * Features（`/feature-store`）。
 *
 * 结构按 `.refs/features.md` 对齐：H2「Features」+ `Send feedback`、头部 `Permissions`
 * 按钮（没有选中表时 disabled）、可关闭提示条、`Feature tables | Feature Views` 与
 * `Unity Catalog | Hive Metastore` 两组单选、`Catalogs` / `Tag` 列表框、`Owned by me`、
 * `Filter by feature table, feature or description...` 搜索框 + `Search` 按钮、
 * `Sort by: Relevance` 排序框，以及
 * `Table name | Owner | Online stores | Last written | Tags | Comment` 表格。
 *
 * 行内 ⋮ 菜单、权限弹窗、详情抽屉、提示条文案都是自行设计的（参考里未采集）。
 */
export const FeaturesPage: React.FC = () => {
  const tables = useFeaturesStore((state) => state.tables);
  const updateComment = useFeaturesStore((state) => state.updateComment);
  const deleteTable = useFeaturesStore((state) => state.deleteTable);
  const navParams = useAppStore((state) => state.navParams);

  const [kind, setKind] = useState<KindFilter>('feature-table');
  const [source, setSource] = useState<SourceFilter>('unity-catalog');
  const [catalogFilter, setCatalogFilter] = useState<string[]>([]);
  const [tagFilter, setTagFilter] = useState<string[]>([]);
  const [ownedByMe, setOwnedByMe] = useState(navParams.filter === 'owned-by-me');
  const [searchDraft, setSearchDraft] = useState(navParams.q ?? '');
  const [search, setSearch] = useState(navParams.q ?? '');
  const [sort, setSort] = useState<LpSort | null>({ key: 'relevance', direction: 'desc' });
  const [selected, setSelected] = useState<string[]>([]);
  const [alertVisible, setAlertVisible] = useState(true);
  const [detailId, setDetailId] = useState<string | null>(navParams.id ?? null);
  const [permissionsOpen, setPermissionsOpen] = useState(false);
  const [permissions, setPermissions] = useState<Record<string, string>>({});
  const [commentTarget, setCommentTarget] = useState<string | null>(null);
  const [commentDraft, setCommentDraft] = useState('');
  const [pendingDelete, setPendingDelete] = useState<string | null>(null);

  const rows = useMemo(() => {
    const term = searchDraft.trim().toLowerCase();
    const filtered = tables.filter((table) => {
      if (kind !== 'all' && table.kind !== kind) return false;
      if (source !== 'all' && table.source !== source) return false;
      if (catalogFilter.length > 0 && !catalogFilter.includes(table.catalog)) return false;
      if (tagFilter.length > 0 && !tagFilter.some((tag) => table.tags.includes(tag))) return false;
      if (ownedByMe && table.owner !== CURRENT_USER.email) return false;
      if (!term) return true;
      return (
        table.name.toLowerCase().includes(term) ||
        table.comment.toLowerCase().includes(term) ||
        table.features.some((feature) => feature.toLowerCase().includes(term)) ||
        table.owner.toLowerCase().includes(term)
      );
    });

    if (!sort) return filtered;
    const direction = sort.direction === 'asc' ? 1 : -1;
    const compare = (a: FeatureTableRow, b: FeatureTableRow): number => {
      switch (sort.key) {
        case 'last-written':
          return new Date(a.lastWritten).getTime() - new Date(b.lastWritten).getTime();
        case 'name':
          return a.name.localeCompare(b.name);
        case 'owner':
          return a.owner.localeCompare(b.owner);
        default:
          return relevanceScore(a) - relevanceScore(b);
      }
    };
    return [...filtered].sort((a, b) => compare(a, b) * direction);
  }, [tables, kind, source, catalogFilter, tagFilter, ownedByMe, searchDraft, sort]);

  const columns = useMemo<Array<LpColumn<FeatureTableRow>>>(() => {
    const list: Array<LpColumn<FeatureTableRow>> = [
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
        label: 'Table name',
        grow: 320,
        sortable: true,
        render: (row) => <RowLink onClick={() => setDetailId(row.id)}>{row.name}</RowLink>,
      },
      {
        key: 'owner',
        label: 'Owner',
        grow: 200,
        sortable: true,
        render: (row) => <CellText>{row.owner}</CellText>,
      },
      {
        key: 'onlineStores',
        label: 'Online stores',
        grow: 220,
        render: (row) =>
          row.onlineStores.length > 0 ? <TagList tags={row.onlineStores} max={1} /> : <CellText>—</CellText>,
      },
      {
        key: 'lastWritten',
        label: 'Last written',
        grow: 160,
        sortable: true,
        render: (row) => <CellText>{formatRelativeTime(row.lastWritten)}</CellText>,
      },
      {
        key: 'tags',
        label: 'Tags',
        grow: 180,
        render: (row) => (row.tags.length > 0 ? <TagList tags={row.tags} max={2} /> : <CellText>—</CellText>),
      },
      {
        key: 'comment',
        label: 'Comment',
        grow: 300,
        render: (row) => <CellText title={row.comment}>{row.comment}</CellText>,
      },
    ];
    return list;
  }, [rows, selected]);

  const rowMenu = (row: FeatureTableRow) => (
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
        <MenuItem label="View features" onSelect={() => setDetailId(row.id)} />
        <MenuItem
          label="Copy table name"
          onSelect={() => {
            void copyText(row.name);
            toast.success('Copied', `${row.name} copied to the clipboard.`);
          }}
        />
        <MenuItem
          label="Edit comment"
          onSelect={() => {
            setCommentDraft(row.comment);
            setCommentTarget(row.id);
          }}
        />
        <MenuItem label="Delete feature table" danger onSelect={() => setPendingDelete(row.id)} />
      </Menu>
    </Dropdown>
  );

  const empty = (
    <LpEmpty
      title={kind === 'feature-view' ? 'No feature views available' : 'No feature tables available'}
      description={
        kind === 'feature-view' ? (
          'There are no feature views available to be used as feature views. Create a feature view on top of a feature table.'
        ) : (
          <>
            There are no tables available to be used as feature tables. Add a primary key to a table to use it as a feature
            table.{' '}
            <a
              href="#"
              onClick={(event) => {
                event.preventDefault();
                toast.info('Feature tables documentation', 'This replica does not link to external documentation.');
              }}
            >
              Learn more about feature tables and Feature Engineering in Unity Catalog.
            </a>
          </>
        )
      }
    />
  );

  const detail = detailId ? (tables.find((table) => table.id === detailId) ?? null) : null;
  const pending = pendingDelete ? (tables.find((table) => table.id === pendingDelete) ?? null) : null;
  const selectedTables = tables.filter((table) => selected.includes(table.id));
  const sortOption = SORT_OPTIONS.find((option) => option.value === sort?.key) ?? SORT_OPTIONS[0];

  const applySearch = () => {
    setSearch(searchDraft.trim());
    toast.info(
      'Search applied',
      searchDraft.trim() ? `Filtering feature tables by "${searchDraft.trim()}".` : 'Showing all feature tables.',
    );
  };

  return (
    <ListPage className="db-feat">
      <PageTitle
        title={
          <>
            Features{' '}
            <span className="db-feat__feedback">
              <LinkButton onClick={() => toast.info('Send feedback', 'This replica does not submit feedback.')}>
                Send feedback
              </LinkButton>
            </span>
          </>
        }
        actions={
          <Button
            data-testid="permissions-button"
            disabled={selected.length === 0}
            onClick={() => setPermissionsOpen(true)}
          >
            Permissions
          </Button>
        }
      />

      {alertVisible ? (
        <div className="db-lp__banner db-feat__alert" role="status">
          <div className="db-lp__banner-body">
            Feature tables require a primary key in Unity Catalog. Online stores can only be published for tables that
            have one.
          </div>
          <IconButton
            className="db-lp__banner-close"
            icon="close"
            label="Close alert"
            size="small"
            noTooltip
            onClick={() => setAlertVisible(false)}
          />
        </div>
      ) : null}

      <LpToolbar className="db-feat__toolbar">
        <div className="db-feat__group" role="radiogroup" aria-label="Feature type">
          <Radio
            name="feat-kind"
            checked={kind === 'feature-table'}
            onChange={() => setKind('feature-table')}
            label="Feature tables"
          />
          <Radio
            name="feat-kind"
            checked={kind === 'feature-view'}
            onChange={() => setKind('feature-view')}
            label="Feature Views"
          />
        </div>
        <div className="db-feat__group" role="radiogroup" aria-label="Data source">
          <Radio
            name="feat-source"
            checked={source === 'unity-catalog'}
            onChange={() => setSource('unity-catalog')}
            label="Unity Catalog"
          />
          <Radio
            name="feat-source"
            checked={source === 'hive-metastore'}
            onChange={() => setSource('hive-metastore')}
            label="Hive Metastore"
          />
        </div>
      </LpToolbar>

      <LpToolbar className="db-feat__toolbar">
        <FilterListbox
          label="Catalogs"
          ariaLabel="Open catalog dropdown"
          options={FEATURE_CATALOGS}
          selected={catalogFilter}
          onChange={setCatalogFilter}
        />
        <FilterListbox
          label="Tag"
          ariaLabel="Open tag dropdown"
          options={FEATURE_TAGS}
          selected={tagFilter}
          onChange={setTagFilter}
        />
        <Chip label="Owned by me" active={ownedByMe} onClick={() => setOwnedByMe((value) => !value)} />
        <LpSearch
          className="db-feat__search"
          compact
          value={searchDraft}
          onChange={setSearchDraft}
          placeholder="Filter by feature table, feature or description..."
          ariaLabel="Filter by feature table, feature or description..."
        />
        <button
          type="button"
          className="db-lp__iconbtn db-feat__searchbtn"
          aria-label="Search"
          onClick={applySearch}
        >
          <Icon name="search" size={16} />
        </button>
        <span className="db-feat__toolbar-spacer" />
        {search ? (
          <Chip
            icon="search"
            label={`Search: ${search}`}
            ariaLabel="Clear applied search"
            onClick={() => {
              setSearch('');
              setSearchDraft('');
            }}
          />
        ) : null}
        <Combobox
          className="db-feat__sort"
          ariaLabel={`Dialog Combobox, selected option: ${sortOption.aria}`}
          value={sort?.key ?? 'relevance'}
          options={SORT_OPTIONS.map((option) => ({ value: option.value, label: option.label }))}
          searchable={false}
          onChange={(value) => setSort({ key: value, direction: 'desc' })}
        />
      </LpToolbar>

      <LpBody>
        <LpMain>
          <SectionRow>
            <SectionTitle count={rows.length > 0 ? rows.length : undefined}>
              {kind === 'feature-view' ? 'Feature views' : 'Feature tables'}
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
            ariaLabel={kind === 'feature-view' ? 'Feature views' : 'Feature tables'}
            columns={columns}
            rows={rows}
            getRowKey={(row) => row.id}
            onRowClick={(row) => setDetailId(row.id)}
            rowActions={rowMenu}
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
          <div className="db-feat__detail">
            <div>{detail.comment}</div>
            <KeyValueList
              items={[
                { label: 'Owner', value: detail.owner },
                { label: 'Catalog', value: detail.catalog },
                {
                  label: 'Type',
                  value: detail.kind === 'feature-view' ? 'Feature View' : 'Feature table',
                },
                {
                  label: 'Data source',
                  value: detail.source === 'unity-catalog' ? 'Unity Catalog' : 'Hive Metastore',
                },
                {
                  label: 'Online stores',
                  value: detail.onlineStores.length > 0 ? <TagList tags={detail.onlineStores} max={8} /> : '—',
                },
                { label: 'Last written', value: formatRelativeTime(detail.lastWritten) },
                { label: 'Tags', value: <TagList tags={detail.tags} max={8} /> },
                { label: 'Features', value: <TagList tags={detail.features} max={12} /> },
              ]}
            />
          </div>
        ) : null}
      </Drawer>

      <Modal
        open={permissionsOpen}
        onClose={() => setPermissionsOpen(false)}
        title="Permissions"
        width={560}
        footer={
          <>
            <Button onClick={() => setPermissionsOpen(false)}>Cancel</Button>
            <Button
              variant="primary"
              onClick={() => {
                setPermissionsOpen(false);
                toast.success('Permissions updated', `${selectedTables.length} feature tables updated.`);
              }}
            >
              Save
            </Button>
          </>
        }
      >
        <div className="db-feat__permissions">
          {selectedTables.map((table) => (
            <div key={table.id} className="db-feat__permission-row">
              <span className="db-feat__permission-name">{table.name}</span>
              <Select
                size="small"
                aria-label={`Permission for ${table.name}`}
                options={PERMISSION_OPTIONS}
                value={permissions[table.id] ?? 'read'}
                onChange={(value) => setPermissions((prev) => ({ ...prev, [table.id]: value }))}
              />
            </div>
          ))}
        </div>
      </Modal>

      <Modal
        open={commentTarget !== null}
        onClose={() => setCommentTarget(null)}
        title="Edit comment"
        width={520}
        footer={
          <>
            <Button onClick={() => setCommentTarget(null)}>Cancel</Button>
            <Button
              variant="primary"
              onClick={() => {
                if (commentTarget) {
                  updateComment(commentTarget, commentDraft.trim());
                  toast.success('Comment updated');
                }
                setCommentTarget(null);
              }}
            >
              Save
            </Button>
          </>
        }
      >
        <div className="db-feat__form">
          <Textarea
            value={commentDraft}
            aria-label="Feature table comment"
            placeholder="Describe what this feature table contains"
            onChange={(event) => setCommentDraft(event.target.value)}
          />
        </div>
      </Modal>

      <Modal
        open={pending !== null}
        onClose={() => setPendingDelete(null)}
        title="Delete feature table"
        width={480}
        footer={
          <>
            <Button onClick={() => setPendingDelete(null)}>Cancel</Button>
            <Button
              variant="danger"
              onClick={() => {
                if (pending) {
                  deleteTable(pending.id);
                  setSelected((prev) => prev.filter((id) => id !== pending.id));
                  toast.success('Feature table deleted', `${pending.name} was removed.`);
                }
                setPendingDelete(null);
              }}
            >
              Delete
            </Button>
          </>
        }
      >
        <div className="db-feat__confirm">
          Delete <strong>{pending?.name}</strong>? Published online stores for this table are removed as well.
        </div>
      </Modal>
    </ListPage>
  );
};
