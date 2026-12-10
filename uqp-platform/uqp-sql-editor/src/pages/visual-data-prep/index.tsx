import React, { useMemo, useState } from 'react';
import {
  Button,
  IconButton,
  Input,
  KeyValueList,
  Menu,
  MenuItem,
  Modal,
  Radio,
  SplitButton,
  Tag,
  toast,
} from '../../components';
import { Icon } from '../../icons/Icon';
import { formatRelativeTime } from '../../lib/format';
import { useAppStore } from '../../store/appStore';
import { CURRENT_USER } from '../../store/seed';
import {
  CellText,
  Chip,
  FavoriteButton,
  FilterCheckboxList,
  FilterPanel,
  FilterSection,
  ListPage,
  LpBody,
  LpEmpty,
  LpMain,
  LpSearch,
  LpTable,
  LpToolbar,
  PageTitle,
  RowLink,
  type LpColumn,
} from '../shared';
import { DESIGNER_DOMAINS, useVisualDataPrepStore, type DesignerFile } from './store';
import '../../styles/pages-visual-data-prep.css';

type StatusValue = 'certified' | 'deprecated' | 'favorited' | 'shared';
type LastModifiedValue = 'within-24-hours' | 'within-7-days' | 'within-30-days';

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

const TYPE_TONE: Record<DesignerFile['type'], 'neutral' | 'teal' | 'indigo'> = {
  'Designer file': 'teal',
  'Imported file': 'indigo',
  Recipe: 'neutral',
};

const hoursSince = (iso: string): number => (Date.now() - new Date(iso).getTime()) / 3600_000;

/**
 * Visual data prep（`/editor/designer-files`）。
 *
 * 结构按 `.refs/visual-data-prep.md` 对齐：标题 + 分裂按钮 `New`（下拉里有
 * `New visual data prep` 与 `Import file`）、可关闭的 No-code data prep 横幅、
 * `Search visual data prep files...` 搜索框、Owned by me / Modified this week / Favorited
 * 过滤片、左侧筛选面板（Location / Status / Last Modified / Domains），以及采集到的空态。
 *
 * 原版该工作区没有文件，表格列、行内控件与详情没有采集到：下面的表结构与详情弹窗
 * 是按原版形态自行设计的。
 */
export const VisualDataPrepPage: React.FC = () => {
  const files = useVisualDataPrepStore((state) => state.files);
  const toggleFavorite = useVisualDataPrepStore((state) => state.toggleFavorite);
  const navParams = useAppStore((state) => state.navParams);

  const [search, setSearch] = useState(navParams.q ?? '');
  const [filtersOpen, setFiltersOpen] = useState(false);
  const [bannerVisible, setBannerVisible] = useState(true);
  const [ownedByMe, setOwnedByMe] = useState(navParams.filter === 'owned-by-me');
  const [modifiedThisWeek, setModifiedThisWeek] = useState(navParams.filter === 'modified-this-week');
  const [statusFilter, setStatusFilter] = useState<StatusValue[]>(
    navParams.filter === 'favorited' ? ['favorited'] : [],
  );
  const [locationQuery, setLocationQuery] = useState('');
  const [domainQuery, setDomainQuery] = useState('');
  const [domainFilter, setDomainFilter] = useState<string[]>([]);
  const [lastModified, setLastModified] = useState<LastModifiedValue | null>(null);
  const [detailId, setDetailId] = useState<string | null>(navParams.id ?? null);

  const toggleStatus = (value: StatusValue) =>
    setStatusFilter((prev) => (prev.includes(value) ? prev.filter((item) => item !== value) : [...prev, value]));

  const domainOptions = useMemo(() => {
    const term = domainQuery.trim().toLowerCase();
    return DESIGNER_DOMAINS.filter((domain) => !term || domain.toLowerCase().includes(term)).map((domain) => ({
      value: domain,
      label: domain,
    }));
  }, [domainQuery]);

  const rows = useMemo(() => {
    const term = search.trim().toLowerCase();
    const location = locationQuery.trim().toLowerCase();
    return files.filter((file) => {
      if (ownedByMe && file.owner !== CURRENT_USER.email) return false;
      if (modifiedThisWeek && hoursSince(file.modifiedAt) > 24 * 7) return false;
      if (domainFilter.length > 0 && !domainFilter.includes(file.domain)) return false;
      if (statusFilter.length > 0) {
        const matches = statusFilter.some((value) =>
          value === 'certified'
            ? file.certified
            : value === 'deprecated'
              ? file.deprecated
              : value === 'favorited'
                ? file.favorite
                : file.sharedWithMe,
        );
        if (!matches) return false;
      }
      if (lastModified) {
        const hours = LAST_MODIFIED_OPTIONS.find((option) => option.value === lastModified)?.hours ?? 0;
        if (hoursSince(file.modifiedAt) > hours) return false;
      }
      if (location && !file.location.toLowerCase().includes(location)) return false;
      if (!term) return true;
      return (
        file.name.toLowerCase().includes(term) ||
        file.owner.toLowerCase().includes(term) ||
        file.source.toLowerCase().includes(term) ||
        file.type.toLowerCase().includes(term)
      );
    });
  }, [files, search, ownedByMe, modifiedThisWeek, statusFilter, domainFilter, lastModified, locationQuery]);

  const columns = useMemo<Array<LpColumn<DesignerFile>>>(
    () => [
      {
        key: 'name',
        label: 'Name',
        grow: 280,
        render: (row) => <RowLink onClick={() => setDetailId(row.id)}>{row.name}</RowLink>,
      },
      {
        key: 'type',
        label: 'Type',
        grow: 160,
        render: (row) => (
          <Tag tone={TYPE_TONE[row.type]} title={row.type}>
            {row.type}
          </Tag>
        ),
      },
      {
        key: 'source',
        label: 'Source',
        grow: 320,
        render: (row) => <CellText title={row.source}>{row.source}</CellText>,
      },
      {
        key: 'modified',
        label: 'Modified',
        grow: 140,
        render: (row) => <CellText>{formatRelativeTime(row.modifiedAt)}</CellText>,
      },
      {
        key: 'owner',
        label: 'Owner',
        grow: 220,
        render: (row) => <CellText>{row.owner}</CellText>,
      },
    ],
    [],
  );

  const rowActions = (row: DesignerFile) => (
    <FavoriteButton active={row.favorite} onToggle={() => toggleFavorite(row.id)} />
  );

  const empty = (
    <LpEmpty
      title="No results matched your search"
      description="Try using a different keyword or adjusting your filters"
    />
  );

  const detail = detailId ? (files.find((file) => file.id === detailId) ?? null) : null;

  return (
    <ListPage className="db-visual-data-prep">
      <PageTitle
        title="Visual data prep"
        actions={
          <SplitButton
            label="New"
            variant="primary"
            ariaLabel="Open dropdown"
            onClick={() => toast.info('New visual data prep', 'This replica does not create files.')}
            menu={
              <Menu>
                <MenuItem
                  label="New visual data prep"
                  onSelect={() => toast.info('New visual data prep', 'This replica does not create files.')}
                />
                <MenuItem
                  label="Import file"
                  icon="upload"
                  onSelect={() => toast.info('Import file', 'This replica does not import files.')}
                />
              </Menu>
            }
          />
        }
      />

      {bannerVisible ? (
        <div className="db-lp__banner db-visual-data-prep-banner" role="status">
          <div className="db-lp__banner-body">
            <h2 className="db-visual-data-prep-banner__title">No-code data prep</h2>
            <p>
              Lakeflow Designer is a visual no-code, AI native experience for data preparation and analytics. Explore
              data through a drag-and-drop canvas and natural language.
            </p>
          </div>
          <div className="db-lp__banner-actions">
            <Button
              variant="primary"
              onClick={() => toast.info('Get started with Designer', 'This replica does not open the Designer.')}
            >
              Get started with Designer
            </Button>
            <Button onClick={() => toast.info('Watch demo', 'This replica does not play the demo video.')}>
              Watch demo
            </Button>
          </div>
          <IconButton
            className="db-lp__banner-close"
            icon="close"
            label="Dismiss No-code data prep banner"
            size="small"
            noTooltip
            onClick={() => setBannerVisible(false)}
          />
        </div>
      ) : null}

      <LpSearch
        value={search}
        onChange={setSearch}
        placeholder="Search visual data prep files..."
        ariaLabel="Search visual data prep files..."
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
      </LpToolbar>

      <LpBody>
        {filtersOpen ? (
          <FilterPanel ariaLabel="Visual data prep filters">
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
            <FilterSection title="Last Modified">
              <div className="db-lp__filterlist">
                {LAST_MODIFIED_OPTIONS.map((option) => (
                  <Radio
                    key={option.value}
                    name="visual-data-prep-last-modified"
                    checked={lastModified === option.value}
                    onChange={() => setLastModified((prev) => (prev === option.value ? null : option.value))}
                    label={option.label}
                  />
                ))}
              </div>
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
          <LpTable
            ariaLabel="Visual data prep files"
            columns={columns}
            rows={rows}
            getRowKey={(row) => row.id}
            onRowClick={(row) => setDetailId(row.id)}
            rowActions={rowActions}
            empty={empty}
          />
        </LpMain>
      </LpBody>

      <Modal
        open={detail !== null}
        onClose={() => setDetailId(null)}
        title={detail?.name}
        width={560}
        footer={<Button onClick={() => setDetailId(null)}>Close</Button>}
      >
        {detail ? (
          <KeyValueList
            items={[
              { label: 'Type', value: <Tag tone={TYPE_TONE[detail.type]}>{detail.type}</Tag> },
              { label: 'Source', value: detail.source },
              { label: 'Owner', value: detail.owner },
              { label: 'Location', value: detail.location },
              { label: 'Domain', value: detail.domain },
              { label: 'Modified', value: formatRelativeTime(detail.modifiedAt) },
              {
                label: 'Status',
                value: detail.deprecated ? 'Deprecated' : detail.certified ? 'Certified' : '—',
              },
            ]}
          />
        ) : null}
      </Modal>
    </ListPage>
  );
};
