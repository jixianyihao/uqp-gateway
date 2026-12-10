import React, { useMemo, useState } from 'react';
import {
  Button,
  Dropdown,
  EmptyState,
  IconButton,
  KeyValueList,
  Menu,
  MenuItem,
  Modal,
  Pagination,
  SearchInput,
  Select,
  StatusIndicator,
  Tag,
  toast,
} from '../components';
import { copyText, downloadText, formatDateTime, formatDuration, formatRelativeTime } from '../lib/format';
import { useAppStore } from '../store/appStore';
import { CURRENT_USER } from '../store/seed';
import type { HistoryEntry, HistoryStatus } from '../store/types';

type TimeRange = '1h' | '24h' | '7d' | '30d' | 'all';
type SourceFilter = 'all' | HistoryEntry['source'];

const PAGE_SIZE = 15;

const TIME_RANGES: Array<{ value: TimeRange; label: string; ms: number | null }> = [
  { value: '1h', label: 'Last hour', ms: 60 * 60_000 },
  { value: '24h', label: 'Last 24 hours', ms: 24 * 60 * 60_000 },
  { value: '7d', label: 'Last 7 days', ms: 7 * 24 * 60 * 60_000 },
  { value: '30d', label: 'Last 30 days', ms: 30 * 24 * 60 * 60_000 },
  { value: 'all', label: 'All', ms: null },
];

const STATUS_OPTIONS = [
  { value: 'all', label: 'All' },
  { value: 'success', label: 'Succeeded' },
  { value: 'failed', label: 'Failed' },
  { value: 'cancelled', label: 'Cancelled' },
];

const SOURCE_OPTIONS = [
  { value: 'all', label: 'All' },
  { value: 'sql-editor', label: 'SQL editor' },
  { value: 'scheduled', label: 'Scheduled' },
  { value: 'api', label: 'API' },
];

const SOURCE_LABEL: Record<HistoryEntry['source'], string> = {
  'sql-editor': 'SQL editor',
  scheduled: 'Scheduled',
  api: 'API',
};

const SOURCE_TONE: Record<HistoryEntry['source'], 'neutral' | 'teal' | 'purple'> = {
  'sql-editor': 'neutral',
  scheduled: 'teal',
  api: 'purple',
};

/** 单行 SQL 预览：压成一行并截断。 */
function sqlPreview(sql: string, max = 120): string {
  const flat = sql.replace(/\s+/g, ' ').trim();
  return flat.length > max ? `${flat.slice(0, max - 1)}…` : flat;
}

export const QueryHistoryPage: React.FC = () => {
  const history = useAppStore((s) => s.history);
  const warehouses = useAppStore((s) => s.warehouses);
  const deleteHistory = useAppStore((s) => s.deleteHistory);
  const clearHistory = useAppStore((s) => s.clearHistory);
  const newTab = useAppStore((s) => s.newTab);

  const [search, setSearch] = useState('');
  const [timeRange, setTimeRange] = useState<TimeRange>('all');
  const [user, setUser] = useState('');
  const [warehouse, setWarehouse] = useState('');
  const [status, setStatus] = useState<'all' | HistoryStatus>('all');
  const [source, setSource] = useState<SourceFilter>('all');
  const [page, setPage] = useState(1);

  const [details, setDetails] = useState<HistoryEntry | null>(null);
  const [clearOpen, setClearOpen] = useState(false);

  const users = useMemo(() => {
    const set = new Set<string>();
    for (const entry of history) set.add(entry.user);
    return [...set].sort();
  }, [history]);

  const filtered = useMemo(() => {
    const term = search.trim().toLowerCase();
    const range = TIME_RANGES.find((item) => item.value === timeRange);
    const cutoff = range?.ms === null || range === undefined ? null : Date.now() - range.ms;

    return history.filter((entry) => {
      if (cutoff !== null && new Date(entry.startedAt).getTime() < cutoff) return false;
      if (user === 'me' && entry.user !== CURRENT_USER.email) return false;
      if (user && user !== 'me' && entry.user !== user) return false;
      if (warehouse && entry.warehouseId !== warehouse) return false;
      if (status !== 'all' && entry.status !== status) return false;
      if (source !== 'all' && entry.source !== source) return false;
      if (!term) return true;
      return entry.name.toLowerCase().includes(term) || entry.sql.toLowerCase().includes(term);
    });
  }, [history, search, timeRange, user, warehouse, status, source]);

  const pageCount = Math.max(1, Math.ceil(filtered.length / PAGE_SIZE));
  const currentPage = Math.min(page, pageCount);
  const visible = filtered.slice((currentPage - 1) * PAGE_SIZE, currentPage * PAGE_SIZE);

  const resetFilters = () => {
    setSearch('');
    setTimeRange('all');
    setUser('');
    setWarehouse('');
    setStatus('all');
    setSource('all');
    setPage(1);
  };

  const warehouseName = (id: string | null): string => {
    if (!id) return '—';
    return warehouses.find((item) => item.id === id)?.name ?? '—';
  };

  const openInEditor = (entry: HistoryEntry) => {
    newTab({
      title: entry.name,
      sql: entry.sql,
      savedSql: entry.sql,
      catalog: entry.catalog,
      schema: entry.schema,
      warehouseId: entry.warehouseId,
    });
    setDetails(null);
    toast.info('Opened in SQL editor', entry.name);
  };

  const handleDelete = (entry: HistoryEntry) => {
    deleteHistory(entry.id);
    if (details?.id === entry.id) setDetails(null);
    toast.success('History entry deleted', entry.name);
  };

  const handleClear = () => {
    clearHistory();
    setClearOpen(false);
    setPage(1);
    toast.success('Query history cleared');
  };

  return (
    <div className="db-page">
      <div className="db-page__header">
        <div>
          <div className="db-page__title">Query History</div>
          <div className="db-page__subtitle">
            {history.length} {history.length === 1 ? 'run' : 'runs'} recorded in this session
          </div>
        </div>
        <div className="db-page__actions">
          <Button
            icon="refresh"
            onClick={() => {
              setPage(1);
              toast.info('History refreshed', `${filtered.length} entries match the current filters.`);
            }}
          >
            Refresh
          </Button>
          <Button variant="danger" icon="trash" disabled={history.length === 0} onClick={() => setClearOpen(true)}>
            Clear history
          </Button>
        </div>
      </div>

      <div className="db-page__toolbar">
        <div className="db-filterbar">
          <div style={{ width: 240 }}>
            <SearchInput
              value={search}
              onChange={(value) => {
                setSearch(value);
                setPage(1);
              }}
              placeholder="Search name or SQL"
              aria-label="Search query history"
            />
          </div>
          <div style={{ width: 150 }}>
            <Select
              size="small"
              aria-label="Time range"
              value={timeRange}
              onChange={(value) => {
                setTimeRange(value as TimeRange);
                setPage(1);
              }}
              options={TIME_RANGES.map((item) => ({ value: item.value, label: item.label }))}
            />
          </div>
          <div style={{ width: 170 }}>
            <Select
              size="small"
              aria-label="Filter by user"
              value={user}
              onChange={(value) => {
                setUser(value);
                setPage(1);
              }}
              options={[
                { value: '', label: 'All users' },
                { value: 'me', label: 'Me' },
                ...users.filter((name) => name !== CURRENT_USER.email).map((name) => ({ value: name, label: name })),
              ]}
            />
          </div>
          <div style={{ width: 190 }}>
            <Select
              size="small"
              aria-label="Filter by warehouse"
              value={warehouse}
              onChange={(value) => {
                setWarehouse(value);
                setPage(1);
              }}
              options={[
                { value: '', label: 'All warehouses' },
                ...warehouses.map((item) => ({ value: item.id, label: item.name })),
              ]}
            />
          </div>
          <div style={{ width: 140 }}>
            <Select
              size="small"
              aria-label="Filter by status"
              value={status}
              onChange={(value) => {
                setStatus(value as 'all' | HistoryStatus);
                setPage(1);
              }}
              options={STATUS_OPTIONS}
            />
          </div>
          <div style={{ width: 140 }}>
            <Select
              size="small"
              aria-label="Filter by source"
              value={source}
              onChange={(value) => {
                setSource(value as SourceFilter);
                setPage(1);
              }}
              options={SOURCE_OPTIONS}
            />
          </div>
        </div>
      </div>

      <div className="db-page__body">
        {filtered.length === 0 ? (
          <EmptyState
            icon="search-empty"
            title="Try adjusting your filters"
            description="No query history matches the current search and filters. Widen the time range or clear the filters to see more runs."
            actions={
              <Button icon="filter-x" onClick={resetFilters}>
                Reset filters
              </Button>
            }
          />
        ) : (
          <>
            <div className="db-table-scroll db-table-scroll--wide">
              <table className="db-table">
                <thead>
                  <tr>
                    <th>Name</th>
                    <th>Started</th>
                    <th>Duration</th>
                    <th>User</th>
                    <th>Warehouse</th>
                    <th>Status</th>
                    <th>Source</th>
                    <th className="db-rowactions">
                      <span className="sr-only">Actions</span>
                    </th>
                  </tr>
                </thead>
                <tbody>
                  {visible.map((entry) => (
                    <tr
                      key={entry.id}
                      onClick={() => setDetails(entry)}
                      style={{ cursor: 'pointer' }}
                      tabIndex={0}
                      onKeyDown={(event) => {
                        if (event.key === 'Enter' || event.key === ' ') {
                          event.preventDefault();
                          setDetails(entry);
                        }
                      }}
                    >
                      <td>
                        <div className="db-namecell__text">
                          <span className="strong">{entry.name}</span>
                          <span className="db-sqlpreview" title={entry.sql}>
                            {sqlPreview(entry.sql)}
                          </span>
                        </div>
                      </td>
                      <td className="db-muted db-nowrap" title={formatDateTime(entry.startedAt)}>
                        {formatRelativeTime(entry.startedAt)}
                      </td>
                      <td className="db-muted db-nowrap">{formatDuration(entry.durationMs)}</td>
                      <td className="db-muted db-nowrap">{entry.user}</td>
                      <td className="db-muted db-nowrap">{warehouseName(entry.warehouseId)}</td>
                      <td>
                        <StatusIndicator status={entry.status} />
                      </td>
                      <td>
                        <Tag tone={SOURCE_TONE[entry.source]}>{SOURCE_LABEL[entry.source]}</Tag>
                      </td>
                      <td className="db-rowactions" onClick={(event) => event.stopPropagation()}>
                        <Dropdown
                          align="end"
                          trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
                            <IconButton
                              icon="more-vertical"
                              label={`Actions for ${entry.name}`}
                              size="small"
                              noTooltip
                              aria-expanded={expanded}
                              aria-haspopup={haspopup}
                            />
                          )}
                        >
                          <Menu>
                            <MenuItem icon="eye" label="View details" onSelect={() => setDetails(entry)} />
                            <MenuItem icon="terminal" label="Open in SQL editor" onSelect={() => openInEditor(entry)} />
                            <MenuItem icon="trash" label="Delete" danger onSelect={() => handleDelete(entry)} />
                          </Menu>
                        </Dropdown>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>

            <div style={{ display: 'flex', justifyContent: 'flex-end', paddingTop: 12 }}>
              <Pagination page={currentPage} pageCount={pageCount} onChange={setPage} />
            </div>
          </>
        )}
      </div>

      {/* 运行详情 */}
      <Modal
        open={details !== null}
        onClose={() => setDetails(null)}
        title={details ? `Query · ${details.name}` : 'Query details'}
        width={720}
        footer={
          <>
            <Button icon="terminal" onClick={() => details && openInEditor(details)}>
              Open in SQL editor
            </Button>
            <Button onClick={() => setDetails(null)}>Close</Button>
          </>
        }
      >
        {details ? (
          <>
            <KeyValueList
              items={[
                { label: 'Status', value: <StatusIndicator status={details.status} /> },
                { label: 'Started', value: formatDateTime(details.startedAt) },
                { label: 'Duration', value: formatDuration(details.durationMs) },
                { label: 'User', value: details.user },
                { label: 'Warehouse', value: warehouseName(details.warehouseId) },
                { label: 'Catalog', value: `${details.catalog}.${details.schema}` },
                { label: 'Rows', value: details.rowCount.toLocaleString() },
                { label: 'Statements', value: details.statementCount },
                { label: 'Source', value: SOURCE_LABEL[details.source] },
              ]}
            />

            {details.errorMessage ? (
              <pre className="db-runerror" style={{ marginTop: 16 }}>
                {details.errorMessage}
              </pre>
            ) : null}

            <div className="db-page__section">
              <div style={{ display: 'flex', alignItems: 'center', gap: 8, marginBottom: 8 }}>
                <div className="db-section-title">SQL</div>
                <div className="spacer" />
                <Button
                  size="small"
                  icon="copy"
                  onClick={async () => {
                    const ok = await copyText(details.sql);
                    toast.info(ok ? 'SQL copied' : 'Copy failed', ok ? undefined : 'Clipboard access was denied.');
                  }}
                >
                  Copy
                </Button>
                <Button
                  size="small"
                  icon="download"
                  onClick={() => {
                    downloadText(`${details.name}.sql`, details.sql, 'text/plain;charset=utf-8');
                    toast.success('Download started', `${details.name}.sql`);
                  }}
                >
                  Download .sql
                </Button>
              </div>
              <pre className="db-sqlblock">{details.sql}</pre>
            </div>
          </>
        ) : null}
      </Modal>

      {/* 清空确认 */}
      <Modal
        open={clearOpen}
        onClose={() => setClearOpen(false)}
        title="Clear query history"
        width={440}
        footer={
          <>
            <Button onClick={() => setClearOpen(false)}>Cancel</Button>
            <Button variant="danger" onClick={handleClear}>
              Clear history
            </Button>
          </>
        }
      >
        <div>
          Remove all {history.length} {history.length === 1 ? 'entry' : 'entries'} from the query history? This
          cannot be undone.
        </div>
      </Modal>
    </div>
  );
};
