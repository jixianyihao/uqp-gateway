import React, { useMemo, useState } from 'react';
import { Button, Checkbox, Input, KeyValueList, Menu, MenuItem, Modal, Radio, SplitButton, Tag, toast } from '../../components';
import { Icon } from '../../icons/Icon';
import { formatNumber, formatRelativeTime } from '../../lib/format';
import { useAppStore } from '../../store/appStore';
import { CURRENT_USER } from '../../store/seed';
import {
  Chip,
  ChipMenu,
  FilterCheckboxList,
  FilterPanel,
  FilterSection,
  LinkButton,
  ListPage,
  LpBody,
  LpCards,
  LpCard,
  LpEmpty,
  LpMain,
  LpSearch,
  LpToolbar,
  PageTitle,
} from '../shared';
import { DASHBOARD_DOMAINS, useDashboardsStore, type DashboardRow } from './store';
import '../../styles/pages-dashboards.css';

type StatusValue = 'certified' | 'deprecated' | 'favorited' | 'shared-with-me';
type LastModifiedValue = '24h' | '7d' | '30d';

const STATUS_OPTIONS: Array<{ value: StatusValue; label: string }> = [
  { value: 'certified', label: 'Certified' },
  { value: 'deprecated', label: 'Deprecated' },
  { value: 'favorited', label: 'Favorited' },
  { value: 'shared-with-me', label: 'Shared with me' },
];

const LAST_MODIFIED_OPTIONS: Array<{ value: LastModifiedValue; label: string; hours: number }> = [
  { value: '24h', label: 'Within 24 hours', hours: 24 },
  { value: '7d', label: 'Within 7 days', hours: 24 * 7 },
  { value: '30d', label: 'Within 30 days', hours: 24 * 30 },
];

const WEEK_MS = 24 * 7 * 3_600_000;

const toggleStatus = (list: StatusValue[], value: StatusValue): StatusValue[] =>
  list.includes(value) ? list.filter((item) => item !== value) : [...list, value];

/**
 * Dashboards（`/sql/dashboards`）。
 *
 * 结构按 `.refs/dashboards.md` 对齐：H2 + `View samples gallery` 链接、`Create dashboard`
 * 分裂按钮（含 4 项下拉菜单）、搜索框、Domain / Owned by me / Modified this week /
 * Favorited / Certified / Popular 过滤片、左侧筛选面板（Location / Status / Popular /
 * Last Modified / Domains），以及空态。
 */
export const DashboardsPage: React.FC = () => {
  const dashboards = useDashboardsStore((state) => state.dashboards);
  const createDashboard = useDashboardsStore((state) => state.createDashboard);
  const navParams = useAppStore((state) => state.navParams);

  const [search, setSearch] = useState(navParams.q ?? '');
  const [filtersOpen, setFiltersOpen] = useState(false);
  const [domainFilter, setDomainFilter] = useState<string[]>([]);
  const [ownedByMe, setOwnedByMe] = useState(navParams.filter === 'owned-by-me');
  const [modifiedThisWeek, setModifiedThisWeek] = useState(false);
  const [statusFilter, setStatusFilter] = useState<StatusValue[]>(
    navParams.filter === 'favorited'
      ? ['favorited']
      : navParams.filter === 'certified'
        ? ['certified']
        : [],
  );
  const [popularOnly, setPopularOnly] = useState(navParams.filter === 'popular');
  const [locationQuery, setLocationQuery] = useState('');
  const [lastModified, setLastModified] = useState<LastModifiedValue | null>(null);
  const [domainQuery, setDomainQuery] = useState('');
  const [detailId, setDetailId] = useState<string | null>(navParams.id ?? null);
  const [createOpen, setCreateOpen] = useState(false);
  const [newName, setNewName] = useState('');

  const domainOptions = useMemo(() => {
    const term = domainQuery.trim().toLowerCase();
    return DASHBOARD_DOMAINS.filter((domain) => !term || domain.toLowerCase().includes(term)).map((domain) => ({
      value: domain,
      label: domain,
    }));
  }, [domainQuery]);

  const rows = useMemo(() => {
    const term = search.trim().toLowerCase();
    const location = locationQuery.trim().toLowerCase();
    const windowHours = LAST_MODIFIED_OPTIONS.find((option) => option.value === lastModified)?.hours ?? null;
    const now = Date.now();
    return dashboards.filter((row) => {
      if (ownedByMe && row.owner !== CURRENT_USER.email) return false;
      if (domainFilter.length > 0 && !domainFilter.includes(row.domain)) return false;
      if (statusFilter.length > 0) {
        const matches = statusFilter.some((value) =>
          value === 'certified'
            ? row.certified
            : value === 'deprecated'
              ? row.deprecated
              : value === 'favorited'
                ? row.favorite
                : row.sharedWithMe,
        );
        if (!matches) return false;
      }
      if (popularOnly && !row.popular) return false;
      const age = now - new Date(row.modifiedAt).getTime();
      if (modifiedThisWeek && age > WEEK_MS) return false;
      if (windowHours !== null && age > windowHours * 3_600_000) return false;
      if (location && !row.location.toLowerCase().includes(location)) return false;
      if (!term) return true;
      return (
        row.name.toLowerCase().includes(term) ||
        row.description.toLowerCase().includes(term) ||
        row.owner.toLowerCase().includes(term) ||
        row.location.toLowerCase().includes(term) ||
        row.tags.some((tag) => tag.toLowerCase().includes(term))
      );
    });
  }, [dashboards, search, ownedByMe, domainFilter, statusFilter, popularOnly, modifiedThisWeek, lastModified, locationQuery]);

  const detail = detailId ? (dashboards.find((row) => row.id === detailId) ?? null) : null;

  const openCreate = () => {
    setNewName('');
    setCreateOpen(true);
  };

  const submitCreate = () => {
    const name = newName.trim();
    if (!name) return;
    createDashboard(name);
    setCreateOpen(false);
    toast.success('Dashboard created', `${name} was added to this workspace.`);
  };

  const badge = (row: DashboardRow) =>
    row.certified ? (
      <Tag tone="success">Certified</Tag>
    ) : row.deprecated ? (
      <Tag tone="warning">Deprecated</Tag>
    ) : null;

  return (
    <ListPage className="db-dashboards">
      <PageTitle
        title="Dashboards"
        actions={
          <>
            <LinkButton
              onClick={() =>
                toast.info('View samples gallery', 'This replica does not link to the samples gallery.')
              }
            >
              View samples gallery
            </LinkButton>
            <SplitButton
              label="Create dashboard"
              icon="plus"
              variant="primary"
              ariaLabel="Open dropdown"
              onClick={openCreate}
              menu={
                <Menu>
                  <MenuItem label="Create dashboard" onSelect={openCreate} />
                  <MenuItem
                    label="Import dashboard from file"
                    onSelect={() =>
                      toast.info('Import dashboard from file', 'This replica does not upload dashboard files.')
                    }
                  />
                  <MenuItem
                    label="Import from Tableau"
                    onSelect={() => toast.info('Import from Tableau', 'This replica does not connect to Tableau.')}
                  />
                  <MenuItem
                    label="Import from Power BI"
                    onSelect={() => toast.info('Import from Power BI', 'This replica does not connect to Power BI.')}
                  />
                </Menu>
              }
            />
          </>
        }
      />

      <LpSearch
        value={search}
        onChange={setSearch}
        placeholder="Search dashboards..."
        ariaLabel="Search dashboards..."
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
        <ChipMenu label="Domain" ariaLabel="Domain filter" active={domainFilter.length > 0} multiselectable>
          {DASHBOARD_DOMAINS.map((domain) => (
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
          onClick={() => setStatusFilter((prev) => toggleStatus(prev, 'favorited'))}
        />
        <Chip
          label="Certified"
          active={statusFilter.includes('certified')}
          onClick={() => setStatusFilter((prev) => toggleStatus(prev, 'certified'))}
        />
        <Chip label="Popular" active={popularOnly} onClick={() => setPopularOnly((value) => !value)} />
      </LpToolbar>

      <LpBody>
        {filtersOpen ? (
          <FilterPanel ariaLabel="Dashboard filters">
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
              <Checkbox checked={popularOnly} onChange={setPopularOnly} label="Popular" />
            </FilterSection>
            <FilterSection title="Last Modified">
              {LAST_MODIFIED_OPTIONS.map((option) => (
                <Radio
                  key={option.value}
                  name="dashboard-last-modified"
                  checked={lastModified === option.value}
                  onChange={() => setLastModified(option.value)}
                  label={option.label}
                />
              ))}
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
          {rows.length === 0 ? (
            <LpEmpty
              title="No results matched your search"
              description="Try using a different keyword or adjusting your filters"
            />
          ) : (
            <LpCards>
              {rows.map((row) => (
                <LpCard
                  key={row.id}
                  icon="dashboard"
                  title={row.name}
                  description={row.description}
                  badge={badge(row)}
                  meta={
                    <>
                      <span>{row.location}</span>
                      <span>{row.owner}</span>
                      <span>{formatRelativeTime(row.modifiedAt)}</span>
                    </>
                  }
                  onClick={() => setDetailId(row.id)}
                />
              ))}
            </LpCards>
          )}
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
              { label: 'Description', value: detail.description },
              { label: 'Location', value: detail.location },
              { label: 'Owner', value: detail.owner },
              { label: 'Last modified', value: formatRelativeTime(detail.modifiedAt) },
              { label: 'Domain', value: detail.domain },
              { label: 'Tags', value: detail.tags.join(', ') || '—' },
              {
                label: 'Status',
                value: detail.certified ? 'Certified' : detail.deprecated ? 'Deprecated' : '—',
              },
              { label: 'Views', value: formatNumber(detail.views) },
            ]}
          />
        ) : null}
      </Modal>

      <Modal
        open={createOpen}
        onClose={() => setCreateOpen(false)}
        title="Create dashboard"
        width={480}
        footer={
          <>
            <Button onClick={() => setCreateOpen(false)}>Cancel</Button>
            <Button variant="primary" disabled={!newName.trim()} onClick={submitCreate}>
              Create
            </Button>
          </>
        }
      >
        <Input
          aria-label="Dashboard name"
          placeholder="Dashboard name"
          value={newName}
          onChange={(event) => setNewName(event.target.value)}
        />
      </Modal>
    </ListPage>
  );
};
