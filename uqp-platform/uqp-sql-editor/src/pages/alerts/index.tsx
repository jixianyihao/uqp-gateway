import React, { useMemo, useState } from 'react';
import { Button, Input, KeyValueList, MenuItem, Modal, Radio, Tag, toast } from '../../components';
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
  ListPage,
  LpBody,
  LpEmpty,
  LpMain,
  LpSearch,
  LpTable,
  LpToolbar,
  LpTabs,
  PageTitle,
  RowLink,
  type LpColumn,
} from '../shared';
import {
  ALERT_STATUS_OPTIONS,
  useAlertsStore,
  type AlertRow,
  type AlertStatusFilter,
} from './store';
import '../../styles/pages-alerts.css';

type TabId = 'alerts' | 'legacy';
type LastModifiedValue = 'within-24-hours' | 'within-7-days' | 'within-30-days';

const LAST_MODIFIED_OPTIONS: Array<{ value: LastModifiedValue; label: string; hours: number }> = [
  { value: 'within-24-hours', label: 'Within 24 hours', hours: 24 },
  { value: 'within-7-days', label: 'Within 7 days', hours: 24 * 7 },
  { value: 'within-30-days', label: 'Within 30 days', hours: 24 * 30 },
];

const STATUS_TONE: Record<AlertRow['status'], 'success' | 'neutral' | 'accent'> = {
  Active: 'success',
  Paused: 'neutral',
  Triggered: 'accent',
};

const hoursSince = (iso: string): number => (Date.now() - new Date(iso).getTime()) / 3600_000;

/**
 * Alerts（`/sql/alerts-v2`）。
 *
 * 结构按 `.refs/alerts.md` 对齐：标题 + `Create alert`、`Alerts` / `Legacy alerts` 标签页、
 * `Search alerts...` 搜索框、Owned by me / Modified this week / Favorited / Status 过滤片、
 * 左侧筛选面板（Location / Status / Last Modified），以及原版采集到的空态。
 *
 * 原版该工作区没有告警数据，表格列、行内控件与详情没有采集到：下面的表结构与详情
 * 弹窗是按原版形态自行设计的。
 */
export const AlertsPage: React.FC = () => {
  const alerts = useAlertsStore((state) => state.alerts);
  const toggleFavorite = useAlertsStore((state) => state.toggleFavorite);
  const navParams = useAppStore((state) => state.navParams);

  const [tab, setTab] = useState<TabId>('alerts');
  const [search, setSearch] = useState(navParams.q ?? '');
  const [filtersOpen, setFiltersOpen] = useState(false);
  const [ownedByMe, setOwnedByMe] = useState(navParams.filter === 'owned-by-me');
  const [modifiedThisWeek, setModifiedThisWeek] = useState(navParams.filter === 'modified-this-week');
  const [statusFilter, setStatusFilter] = useState<AlertStatusFilter[]>(
    navParams.filter === 'favorited' ? ['favorited'] : [],
  );
  const [locationQuery, setLocationQuery] = useState('');
  const [lastModified, setLastModified] = useState<LastModifiedValue | null>(null);
  const [detailId, setDetailId] = useState<string | null>(navParams.id ?? null);

  const toggleStatus = (value: AlertStatusFilter) =>
    setStatusFilter((prev) => (prev.includes(value) ? prev.filter((item) => item !== value) : [...prev, value]));

  const rows = useMemo(() => {
    const term = search.trim().toLowerCase();
    const location = locationQuery.trim().toLowerCase();
    return alerts.filter((alert) => {
      if (alert.legacy !== (tab === 'legacy')) return false;
      if (ownedByMe && alert.owner !== CURRENT_USER.email) return false;
      if (modifiedThisWeek && hoursSince(alert.modifiedAt) > 24 * 7) return false;
      if (statusFilter.length > 0) {
        const matches = statusFilter.some((value) =>
          value === 'favorited' ? alert.favorite : alert.sharedWithMe,
        );
        if (!matches) return false;
      }
      if (lastModified) {
        const hours = LAST_MODIFIED_OPTIONS.find((option) => option.value === lastModified)?.hours ?? 0;
        if (hoursSince(alert.modifiedAt) > hours) return false;
      }
      if (location && !alert.location.toLowerCase().includes(location)) return false;
      if (!term) return true;
      return (
        alert.name.toLowerCase().includes(term) ||
        alert.owner.toLowerCase().includes(term) ||
        alert.condition.toLowerCase().includes(term) ||
        alert.query.toLowerCase().includes(term)
      );
    });
  }, [alerts, tab, search, ownedByMe, modifiedThisWeek, statusFilter, lastModified, locationQuery]);

  const columns = useMemo<Array<LpColumn<AlertRow>>>(
    () => [
      {
        key: 'name',
        label: 'Name',
        grow: 240,
        render: (row) => <RowLink onClick={() => setDetailId(row.id)}>{row.name}</RowLink>,
      },
      {
        key: 'query',
        label: 'Query',
        grow: 340,
        render: (row) => <CellText title={row.query}>{row.query}</CellText>,
      },
      {
        key: 'condition',
        label: 'Condition',
        grow: 260,
        render: (row) => <CellText title={row.condition}>{row.condition}</CellText>,
      },
      {
        key: 'status',
        label: 'Status',
        grow: 130,
        render: (row) => (
          <Tag tone={STATUS_TONE[row.status]} title={row.status}>
            {row.status}
          </Tag>
        ),
      },
      {
        key: 'owner',
        label: 'Owner',
        grow: 200,
        render: (row) => <CellText>{row.owner}</CellText>,
      },
      {
        key: 'last-triggered',
        label: 'Last triggered',
        grow: 150,
        render: (row) => <CellText>{row.lastTriggeredAt ? formatRelativeTime(row.lastTriggeredAt) : 'Never'}</CellText>,
      },
    ],
    [],
  );

  const rowActions = (row: AlertRow) => (
    <FavoriteButton active={row.favorite} onToggle={() => toggleFavorite(row.id)} />
  );

  const empty = (
    <LpEmpty
      title="No results matched your search"
      description="Try using a different keyword or adjusting your filters"
    />
  );

  const detail = detailId ? (alerts.find((alert) => alert.id === detailId) ?? null) : null;

  return (
    <ListPage className="db-alerts">
      <PageTitle
        title="Alerts"
        actions={
          <Button variant="link" onClick={() => toast.info('Create alert', 'This replica does not create alerts.')}>
            Create alert
          </Button>
        }
      />

      <LpTabs
        ariaLabel="Alerts"
        value={tab}
        onChange={(id) => setTab(id as TabId)}
        tabs={[
          { id: 'alerts', label: 'Alerts' },
          { id: 'legacy', label: 'Legacy alerts' },
        ]}
      />

      <LpSearch value={search} onChange={setSearch} placeholder="Search alerts..." ariaLabel="Search alerts..." />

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
        <ChipMenu
          label="Status"
          ariaLabel={statusFilter.length === 0 ? 'Status, no option selected' : `Status, ${statusFilter.length} selected`}
          active={statusFilter.length > 0}
          multiselectable
        >
          {ALERT_STATUS_OPTIONS.map((option) => (
            <MenuItem
              key={option.value}
              checkable
              checked={statusFilter.includes(option.value)}
              label={option.label}
              closeOnSelect={false}
              onSelect={() => toggleStatus(option.value)}
            />
          ))}
        </ChipMenu>
      </LpToolbar>

      <LpBody>
        {filtersOpen ? (
          <FilterPanel ariaLabel="Alert filters">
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
                options={ALERT_STATUS_OPTIONS.map((option) => ({ value: option.value, label: option.label }))}
                selected={statusFilter}
                onChange={(next) => setStatusFilter(next as AlertStatusFilter[])}
              />
            </FilterSection>
            <FilterSection title="Last Modified">
              <div className="db-lp__filterlist">
                {LAST_MODIFIED_OPTIONS.map((option) => (
                  <Radio
                    key={option.value}
                    name="alerts-last-modified"
                    checked={lastModified === option.value}
                    onChange={() => setLastModified((prev) => (prev === option.value ? null : option.value))}
                    label={option.label}
                  />
                ))}
              </div>
            </FilterSection>
          </FilterPanel>
        ) : null}

        <LpMain>
          <LpTable
            ariaLabel={tab === 'alerts' ? 'Alerts' : 'Legacy alerts'}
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
          <div style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
            <div>{detail.condition}</div>
            <KeyValueList
              items={[
                { label: 'Status', value: <Tag tone={STATUS_TONE[detail.status]}>{detail.status}</Tag> },
                { label: 'Owner', value: detail.owner },
                { label: 'Schedule', value: detail.schedule },
                { label: 'Location', value: detail.location },
                { label: 'Last triggered', value: detail.lastTriggeredAt ? formatRelativeTime(detail.lastTriggeredAt) : 'Never' },
                { label: 'Modified', value: formatRelativeTime(detail.modifiedAt) },
                { label: 'Query', value: <code className="db-alerts-code">{detail.query}</code> },
              ]}
            />
          </div>
        ) : null}
      </Modal>
    </ListPage>
  );
};
