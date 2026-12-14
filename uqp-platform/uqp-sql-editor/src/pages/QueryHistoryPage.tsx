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
import { findWarehouse } from '../store/savedQueries';
import { useAppStore } from '../store/appStore';
import type { HistoryEntry, HistoryStatus } from '../store/types';

type TimeRange = '1h' | '24h' | '7d' | '30d' | 'all';
type SourceFilter = 'all' | HistoryEntry['source'];

const PAGE_SIZE = 15;

const TIME_RANGES: Array<{ value: TimeRange; label: string; ms: number | null }> = [
  { value: '1h', label: '最近 1 小时', ms: 60 * 60_000 },
  { value: '24h', label: '最近 24 小时', ms: 24 * 60 * 60_000 },
  { value: '7d', label: '最近 7 天', ms: 7 * 24 * 60 * 60_000 },
  { value: '30d', label: '最近 30 天', ms: 30 * 24 * 60 * 60_000 },
  { value: 'all', label: '全部时间', ms: null },
];

const STATUS_OPTIONS = [
  { value: 'all', label: '全部状态' },
  { value: 'success', label: '成功' },
  { value: 'failed', label: '失败' },
  { value: 'cancelled', label: '已取消' },
];

const SOURCE_OPTIONS = [
  { value: 'all', label: '全部来源' },
  { value: 'sql-editor', label: 'SQL 编辑器' },
  { value: 'scheduled', label: '定时调度' },
  { value: 'api', label: 'CLI / API' },
];

const SOURCE_LABEL: Record<HistoryEntry['source'], string> = {
  'sql-editor': 'SQL 编辑器',
  scheduled: '定时调度',
  api: 'CLI / API',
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
  const userAccount = useAppStore((s) => s.userAccount);
  const deleteHistory = useAppStore((s) => s.deleteHistory);
  const clearHistory = useAppStore((s) => s.clearHistory);
  const refreshHistory = useAppStore((s) => s.refreshHistory);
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
      if (user === 'me' && userAccount && entry.user !== userAccount) return false;
      if (user && user !== 'me' && entry.user !== user) return false;
      if (warehouse) {
        const entryWh = findWarehouse(warehouses, entry.warehouseId, entry.catalog);
        if ((entryWh?.id ?? entry.warehouseId) !== warehouse) return false;
      }
      if (status !== 'all' && entry.status !== status) return false;
      if (source !== 'all' && entry.source !== source) return false;
      if (!term) return true;
      return entry.name.toLowerCase().includes(term) || entry.sql.toLowerCase().includes(term);
    });
  }, [history, warehouses, userAccount, search, timeRange, user, warehouse, status, source]);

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

  const warehouseName = (id: string | null, catalog?: string | null): string => {
    const wh = findWarehouse(warehouses, id, catalog);
    return wh?.name ?? '—';
  };

  const openInEditor = (entry: HistoryEntry) => {
    const wh = findWarehouse(warehouses, entry.warehouseId, entry.catalog);
    newTab({
      title: entry.name,
      sql: entry.sql,
      savedSql: entry.sql,
      catalog: entry.catalog || wh?.tags.catalog || '',
      schema: entry.schema,
      warehouseId: wh?.id ?? entry.warehouseId,
    });
    setDetails(null);
    toast.info('已在 SQL 编辑器中打开', entry.name);
  };

  const handleDelete = (entry: HistoryEntry) => {
    deleteHistory(entry.id);
    if (details?.id === entry.id) setDetails(null);
    toast.success('已删除历史记录', entry.name);
  };

  const handleClear = () => {
    clearHistory();
    setClearOpen(false);
    setPage(1);
    toast.success('已清空查询历史');
  };

  return (
    <div className="db-page">
      <div className="db-page__header">
        <div>
          <div className="db-page__title">查询历史</div>
          <div className="db-page__subtitle">当前租户共记录 {history.length} 条执行历史（含工作台与 CLI / 调度）</div>
        </div>
        <div className="db-page__actions">
          <Button
            icon="refresh"
            onClick={() => {
              setPage(1);
              void refreshHistory()
                .then(() => toast.info('已刷新历史记录', '已从服务端同步最新执行历史。'))
                .catch((err: unknown) => toast.error('刷新失败', err instanceof Error ? err.message : '请稍后重试'));
            }}
          >
            刷新
          </Button>
          <Button variant="danger" icon="trash" disabled={history.length === 0} onClick={() => setClearOpen(true)}>
            清空历史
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
              placeholder="搜索查询名称或 SQL 文本…"
              aria-label="搜索查询历史"
            />
          </div>
          <div style={{ width: 150 }}>
            <Select
              size="small"
              aria-label="时间范围"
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
              aria-label="按执行账号筛选"
              value={user}
              onChange={(value) => {
                setUser(value);
                setPage(1);
              }}
              options={[
                { value: '', label: '全部账号' },
                { value: 'me', label: '仅看本人' },
                ...users.filter((name) => name !== userAccount).map((name) => ({ value: name, label: name })),
              ]}
            />
          </div>
          <div style={{ width: 210 }}>
            <Select
              size="small"
              aria-label="按数据源引擎筛选"
              value={warehouse}
              onChange={(value) => {
                setWarehouse(value);
                setPage(1);
              }}
              options={[
                { value: '', label: '全部数据源引擎' },
                ...warehouses.map((item) => ({ value: item.id, label: `[${item.engine}] ${item.name}` })),
              ]}
            />
          </div>
          <div style={{ width: 130 }}>
            <Select
              size="small"
              aria-label="按执行状态筛选"
              value={status}
              onChange={(value) => {
                setStatus(value as 'all' | HistoryStatus);
                setPage(1);
              }}
              options={STATUS_OPTIONS}
            />
          </div>
          <div style={{ width: 130 }}>
            <Select
              size="small"
              aria-label="按来源筛选"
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
            title="暂无符合条件的执行记录"
            description="请放宽时间范围或重置筛选条件以查看更多查询历史。"
            actions={
              <Button icon="filter-x" onClick={resetFilters}>
                重置筛选
              </Button>
            }
          />
        ) : (
          <>
            <div className="db-table-scroll db-table-scroll--wide">
              <table className="db-table">
                <thead>
                  <tr>
                    <th>查询名称与 SQL</th>
                    <th>开始时间</th>
                    <th>执行耗时</th>
                    <th>执行账号</th>
                    <th>数据源引擎</th>
                    <th>状态</th>
                    <th>来源</th>
                    <th className="db-rowactions">
                      <span className="sr-only">操作</span>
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
                        if (event.key !== 'Enter' && event.key !== ' ') return;
                        const target = event.target as HTMLElement | null;
                        if (
                          target &&
                          target !== event.currentTarget &&
                          target.closest('button, a, input, select, textarea, [role="button"], [role="menuitem"]')
                        ) {
                          return;
                        }
                        event.preventDefault();
                        setDetails(entry);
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
                      <td className="db-muted db-nowrap">{warehouseName(entry.warehouseId, entry.catalog)}</td>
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
                              label={`${entry.name} 的操作菜单`}
                              size="small"
                              noTooltip
                              aria-expanded={expanded}
                              aria-haspopup={haspopup}
                            />
                          )}
                        >
                          <Menu>
                            <MenuItem icon="eye" label="查看详情" onSelect={() => setDetails(entry)} />
                            <MenuItem icon="terminal" label="在 SQL 编辑器中打开" onSelect={() => openInEditor(entry)} />
                            <MenuItem icon="trash" label="删除记录" danger onSelect={() => handleDelete(entry)} />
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
        title={details ? `执行详情 · ${details.name}` : '执行详情'}
        width={720}
        footer={
          <>
            <Button icon="terminal" onClick={() => details && openInEditor(details)}>
              在 SQL 编辑器中打开
            </Button>
            <Button onClick={() => setDetails(null)}>关闭</Button>
          </>
        }
      >
        {details ? (
          <>
            <KeyValueList
              items={[
                { label: '执行状态', value: <StatusIndicator status={details.status} /> },
                { label: '开始时间（东八区）', value: formatDateTime(details.startedAt) },
                { label: '执行耗时', value: formatDuration(details.durationMs) },
                { label: '执行账号', value: details.user },
                { label: '所属租户', value: details.tenantId },
                { label: '数据源引擎', value: warehouseName(details.warehouseId, details.catalog) },
                { label: '目录与默认库', value: `${details.catalog}.${details.schema}` },
                { label: '返回行数', value: details.rowCount.toLocaleString('zh-CN') },
                { label: '语句数', value: details.statementCount },
                { label: '触发来源', value: SOURCE_LABEL[details.source] },
              ]}
            />

            {details.errorMessage ? (
              <pre className="db-runerror" style={{ marginTop: 16 }}>
                {details.errorMessage}
              </pre>
            ) : null}

            <div className="db-page__section">
              <div style={{ display: 'flex', alignItems: 'center', gap: 8, marginBottom: 8 }}>
                <div className="db-section-title">执行 SQL</div>
                <div className="spacer" />
                <Button
                  size="small"
                  icon="copy"
                  onClick={async () => {
                    const ok = await copyText(details.sql);
                    toast.info(ok ? '已复制 SQL' : '复制失败', ok ? undefined : '当前浏览器不允许访问剪贴板。');
                  }}
                >
                  复制
                </Button>
                <Button
                  size="small"
                  icon="download"
                  onClick={() => {
                    downloadText(`${details.name}.sql`, details.sql, 'text/plain;charset=utf-8');
                    toast.success('已开始下载', `${details.name}.sql`);
                  }}
                >
                  导出 .sql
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
        title="清空查询历史"
        width={440}
        footer={
          <>
            <Button onClick={() => setClearOpen(false)}>取消</Button>
            <Button variant="danger" onClick={handleClear}>
              确认清空
            </Button>
          </>
        }
      >
        <div>确定清空当前列表中的全部 {history.length} 条历史记录吗？此操作无法撤销。</div>
      </Modal>
    </div>
  );
};
