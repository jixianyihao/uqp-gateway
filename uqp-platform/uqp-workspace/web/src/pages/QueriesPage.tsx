import React, { useEffect, useMemo, useRef, useState } from 'react';
import {
  Button,
  DataGrid,
  Dropdown,
  EmptyState,
  Field,
  IconButton,
  Input,
  Menu,
  MenuItem,
  MenuSeparator,
  Modal,
  Pagination,
  SearchInput,
  Segmented,
  Select,
  Tag,
  toast,
} from '../components';
import { getWorkspaceBackend } from '../api/backend';
import { isTrinoQuery, type QueryResult } from '../api/WorkspaceBackend';
import { scheduledQueryIds } from '../features/scheduling/querySchedules';
import { useScheduleData } from '../features/scheduling/scheduleData';
import { ResultChart } from '../editor/ResultChart';
import { Icon } from '../icons/Icon';
import { copyText, downloadText, formatDuration, formatRelativeTime, toCsv } from '../lib/format';
import { useSavedQueryRefresh } from '../lib/useSavedQueryRefresh';
import { defaultChart, useAppStore } from '../store/appStore';
import { queriesInScope, savedQueryParameters, type QueryScope } from '../store/savedQueries';
import type { SavedQuery } from '../store/types';

type SortKey = 'updated' | 'name' | 'runs';

const PAGE_SIZE = 15;

const SCOPES: Array<{ id: QueryScope; label: string }> = [
  { id: 'all', label: '全部查询' },
  { id: 'mine', label: '我创建的' },
  { id: 'bd-cli', label: '来自 bd-cli' },
  { id: 'favorites', label: '我的收藏' },
  { id: 'scheduled', label: '已配调度' },
];

const SORT_OPTIONS = [
  { value: 'updated', label: '按更新时间' },
  { value: 'name', label: '按名称' },
  { value: 'runs', label: '按运行次数' },
];

/** 运行弹窗的状态。 */
interface RunState {
  queryId: string;
  queryName: string;
  status: 'running' | 'done';
  results: QueryResult[];
  error: string | null;
  durationMs: number;
}

const QueryPreview: React.FC<{ result: QueryResult }> = ({ result }) => {
  const [view, setView] = useState('grid');
  const [chart, setChart] = useState(() => defaultChart(result));
  return (
    <>
      <div className="db-statements">
        <Segmented
          ariaLabel="查询结果视图"
          options={[
            { value: 'grid', label: '表格', icon: 'table' },
            { value: 'chart', label: '图表', icon: 'chart-bar' },
          ]}
          value={view}
          onChange={setView}
        />
        {result.truncated && <Tag tone="warning">仅展示前 {result.rows.length} 行</Tag>}
      </div>
      <div className="db-rungrid">
        {view === 'chart' ? (
          <ResultChart result={result} config={chart} onConfigChange={setChart} />
        ) : (
          <DataGrid
            columns={result.columns}
            rows={result.rows}
            ariaLabel="查询结果"
            emptyText="本次查询未返回任何数据行"
          />
        )}
      </div>
    </>
  );
};

export const QueriesPage: React.FC = () => {
  const queries = useAppStore((s) => s.queries);
  const account = useAppStore((s) => s.userAccount);
  const linkedId = useAppStore((s) => s.navParams.id);
  const setNavParam = useAppStore((s) => s.setNavParam);
  const refreshQueries = useSavedQueryRefresh(linkedId);
  const newTab = useAppStore((s) => s.newTab);
  const openQueryInTab = useAppStore((s) => s.openQueryInTab);
  const updateQuery = useAppStore((s) => s.updateQuery);
  const deleteQuery = useAppStore((s) => s.deleteQuery);
  const duplicateQuery = useAppStore((s) => s.duplicateQuery);
  const toggleQueryFavorite = useAppStore((s) => s.toggleQueryFavorite);

  const [scope, setScope] = useState<QueryScope>('all');
  const filterSchedules = getWorkspaceBackend().mode === 'http' && scope === 'scheduled' && !linkedId;
  const { data: scheduled, error: scheduleError, loading: scheduleLoading, reload: reloadSchedules } =
    useScheduleData(filterSchedules ? 'scheduled' : undefined, scheduledQueryIds);
  const [search, setSearch] = useState('');
  const [owner, setOwner] = useState('');
  const [sort, setSort] = useState<SortKey>('updated');
  const [page, setPage] = useState(1);

  const [renameTarget, setRenameTarget] = useState<SavedQuery | null>(null);
  const [renameValue, setRenameValue] = useState('');
  const [deleteTarget, setDeleteTarget] = useState<SavedQuery | null>(null);

  const [run, setRun] = useState<RunState | null>(null);
  const [prompt, setPrompt] = useState<{ query: SavedQuery; names: string[] } | null>(null);
  const [statementIndex, setStatementIndex] = useState(0);
  const running = useRef<AbortController | null>(null);
  useEffect(() => () => running.current?.abort(), []);

  const owners = useMemo(() => {
    const set = new Set<string>();
    for (const query of queries) set.add(query.owner);
    return [...set].sort();
  }, [queries]);

  const filtered = useMemo(() => {
    const scoped = filterSchedules
      ? queries.filter(query => scheduled?.has(query.id))
      : queriesInScope(queries, scope, account, linkedId);
    if (linkedId) return scoped;
    const term = search.trim().toLowerCase();
    const list = scoped.filter((query) => {
      if (owner && query.owner !== owner) return false;
      if (!term) return true;
      return (
        query.name.toLowerCase().includes(term) ||
        query.description.toLowerCase().includes(term) ||
        query.sql.toLowerCase().includes(term)
      );
    });

    const sorted = [...list];
    if (sort === 'name') sorted.sort((a, b) => a.name.localeCompare(b.name));
    else if (sort === 'runs') sorted.sort((a, b) => b.runCount - a.runCount);
    else sorted.sort((a, b) => new Date(b.updatedAt).getTime() - new Date(a.updatedAt).getTime());
    return sorted;
  }, [queries, linkedId, scope, account, search, owner, sort, filterSchedules, scheduled]);

  const pageCount = Math.max(1, Math.ceil(filtered.length / PAGE_SIZE));
  const currentPage = Math.min(page, pageCount);
  const visible = filtered.slice((currentPage - 1) * PAGE_SIZE, currentPage * PAGE_SIZE);

  const resetFilters = () => {
    if (linkedId) setNavParam('id', undefined);
    setScope('all');
    setSearch('');
    setOwner('');
    setSort('updated');
    setPage(1);
  };

  const handleRun = async (query: SavedQuery, parameters?: Record<string, string>) => {
    if (!parameters) {
      const names = savedQueryParameters(query.sql);
      if (names.length) {
        setPrompt({ query, names });
        return;
      }
    }
    const controller = new AbortController();
    running.current = controller;
    setStatementIndex(0);
    setRun({ queryId: query.id, queryName: query.name, status: 'running', results: [], error: null, durationMs: 0 });

    const started = Date.now();
    try {
      const outcome = await getWorkspaceBackend().runSavedQuery(query, parameters ?? {}, controller.signal);
      if (controller.signal.aborted) return;
      const durationMs = Date.now() - started;
      if (outcome.error) {
        setRun({
          queryId: query.id,
          queryName: query.name,
          status: 'done',
          results: outcome.results,
          error: outcome.error.message,
          durationMs,
        });
        setStatementIndex(Math.max(0, outcome.error.statementIndex));
        return;
      }
      setRun({
        queryId: query.id,
        queryName: query.name,
        status: 'done',
        results: outcome.results,
        error: null,
        durationMs,
      });
      setStatementIndex(Math.max(0, outcome.results.length - 1));
    } catch (error) {
      if (controller.signal.aborted) return;
      setRun({
        queryId: query.id,
        queryName: query.name,
        status: 'done',
        results: [],
        error: error instanceof Error ? error.message : String(error),
        durationMs: Date.now() - started,
      });
    } finally {
      if (running.current === controller) running.current = null;
    }
  };

  const handleDuplicate = (query: SavedQuery) => {
    const copy = duplicateQuery(query.id);
    if (copy) toast.success('已复制查询', copy.name);
  };

  const handleToggleFavorite = (query: SavedQuery) => {
    toggleQueryFavorite(query.id);
    toast.info(query.favorite ? '已取消收藏' : '已加入收藏', query.name);
  };

  const handleRenameSubmit = () => {
    if (!renameTarget) return;
    const name = renameValue.trim();
    if (!name) {
      toast.warning('请填写查询名称', '查询名称不能为空。');
      return;
    }
    updateQuery(renameTarget.id, { name });
    toast.success('已重命名查询', name);
    setRenameTarget(null);
  };

  const handleDeleteConfirm = () => {
    if (!deleteTarget) return;
    deleteQuery(deleteTarget.id);
    toast.success('已删除查询', deleteTarget.name);
    setDeleteTarget(null);
  };

  const activeResult = run?.results[statementIndex] ?? null;
  const rowCount = run?.results.reduce((sum, result) => sum + result.rowCount, 0) ?? 0;

  const handleDownloadCsv = async () => {
    if (!activeResult || !run) return;
    const backend = getWorkspaceBackend();
    if (activeResult.executionId && backend.downloadUrl) {
      const url = backend.downloadUrl(activeResult.executionId, 'csv');
      try {
        const resp = await fetch(url, { credentials: 'same-origin' });
        if (!resp.ok) {
          let parsed: Record<string, unknown> = {};
          try {
            parsed = (await resp.json()) as Record<string, unknown>;
          } catch {
            // ignore non-JSON
          }
          if (resp.status === 403 && parsed.code === 'EXPORT_APPROVAL_REQUIRED') {
            toast.warning(
              '数据出湖超过免审批行数阈值',
              `共 ${String(parsed.rowCount ?? activeResult.rowCount)} 行（免批阈值 ${String(parsed.exportFreeRowLimit ?? 1000)} 行），请在 SQL 编辑器结果栏提交出湖审批后凭一次性票据下载。`,
            );
            return;
          }
          toast.error('服务端导出被拦截', String(parsed.message ?? `HTTP ${resp.status}`));
          return;
        }
        const blob = await resp.blob();
        const objUrl = URL.createObjectURL(blob);
        const link = document.createElement('a');
        link.href = objUrl;
        link.download = `${run.queryName}.csv`;
        link.click();
        window.setTimeout(() => URL.revokeObjectURL(objUrl), 1000);
        toast.success('已开始下载', `${run.queryName}.csv`);
      } catch (err) {
        toast.error('下载导出文件失败', err instanceof Error ? err.message : String(err));
      }
      return;
    }
    const csv = toCsv(
      activeResult.columns.map((column) => column.name),
      activeResult.rows,
    );
    downloadText(`${run.queryName}.csv`, csv, 'text/csv;charset=utf-8');
    toast.success('已开始下载', `${run.queryName}.csv`);
  };

  return (
    <div className="db-page">
      <div className="db-page__header">
        <div>
          <div className="db-page__title">已保存查询</div>
          <div className="db-page__subtitle">当前租户工作区内共享与个人维护的 SQL 查询资产</div>
        </div>
        <div className="db-page__actions">
          <Button icon="refresh" onClick={() => { if (filterSchedules) reloadSchedules(); void refreshQueries(); }}>
            刷新查询
          </Button>
          <Button variant="primary" icon="plus" onClick={() => newTab()}>
            新建查询
          </Button>
        </div>
      </div>

      {linkedId ? (
        <div className="db-page__toolbar">
          <Button icon="arrow-left" onClick={resetFilters}>
            查看全部查询
          </Button>
          <span className="db-muted">已按链接定位，点击「只读运行」查看结果，点击查询名称继续编辑。</span>
        </div>
      ) : (
        <div className="db-page__toolbar">
          <div style={{ width: 260 }}>
            <SearchInput
              value={search}
              onChange={(value) => {
                setSearch(value);
                setPage(1);
              }}
              placeholder="搜索查询名称、说明或 SQL…"
              aria-label="搜索已保存查询"
            />
          </div>
          <div className="db-filterbar">
            {SCOPES.map((item) => (
              <button
                key={item.id}
                type="button"
                className={scope === item.id ? 'db-pill db-pill--active' : 'db-pill'}
                aria-pressed={scope === item.id}
                onClick={() => {
                  setScope(item.id);
                  setPage(1);
                }}
              >
                {item.label}
              </button>
            ))}
          </div>
          <div style={{ width: 180 }}>
            <Select
              size="small"
              aria-label="按负责人筛选"
              value={owner}
              onChange={(value) => {
                setOwner(value);
                setPage(1);
              }}
              options={[{ value: '', label: '全部负责人' }, ...owners.map((name) => ({ value: name, label: name }))]}
            />
          </div>
          <div style={{ width: 150 }}>
            <Select
              size="small"
              aria-label="排序方式"
              value={sort}
              onChange={(value) => setSort(value as SortKey)}
              options={SORT_OPTIONS}
            />
          </div>
        </div>
      )}
      <div className="db-page__body">
        {scheduleLoading ? <div role="status">正在核对已配调度的查询…</div> : scheduleError ? (
          <EmptyState title="无法读取计划" description={scheduleError}
            actions={<Button onClick={reloadSchedules}>重新加载</Button>} />
        ) : filtered.length === 0 ? (
          <EmptyState
            icon="search-empty"
            title={linkedId ? '查询不存在或当前账号无权查看' : '没有符合条件的查询'}
            description={
              linkedId
                ? '请检查登录账号和租户，或刷新查询列表。'
                : '尝试更换关键词，或清空筛选条件查看当前租户下的全部查询。'
            }
            actions={
              <Button icon="filter-x" onClick={resetFilters}>
                重置筛选
              </Button>
            }
          />
        ) : (
          <>
            <div className="db-table-scroll">
              <table className="db-table">
                <thead>
                  <tr>
                    <th>查询名称</th>
                    <th>说明</th>
                    <th>负责人</th>
                    <th>更新时间</th>
                    <th style={{ width: 88 }}>运行次数</th>
                    <th>最近运行</th>
                    <th>标签</th>
                    <th className="db-rowactions db-query-actions">
                      <span className="sr-only">操作</span>
                    </th>
                  </tr>
                </thead>
                <tbody>
                  {visible.map((query) => (
                    <tr key={query.id}>
                      <td>
                        <div className="db-namecell">
                          <IconButton
                            icon={query.favorite ? 'star-filled' : 'star'}
                            label={query.favorite ? `取消收藏 ${query.name}` : `收藏 ${query.name}`}
                            size="small"
                            noTooltip
                            className={query.favorite ? 'db-star db-star--on' : 'db-star'}
                            onClick={() => handleToggleFavorite(query)}
                          />
                          <button
                            type="button"
                            className="db-namecell__link"
                            onClick={() => openQueryInTab(query.id)}
                            title={query.name}
                          >
                            {query.name}
                          </button>
                          <Tag tone={query.source === 'bd-cli' ? 'accent' : 'neutral'}>
                            {query.source === 'bd-cli' ? 'bd-cli' : '工作台'}
                          </Tag>
                        </div>
                      </td>
                      <td className="db-muted">
                        <span
                          style={{
                            display: 'block',
                            maxWidth: 280,
                            overflow: 'hidden',
                            textOverflow: 'ellipsis',
                            whiteSpace: 'nowrap',
                          }}
                          title={query.description}
                        >
                          {query.description || '—'}
                        </span>
                      </td>
                      <td className="db-muted db-nowrap">{query.owner}</td>
                      <td className="db-muted db-nowrap">{formatRelativeTime(query.updatedAt)}</td>
                      <td className="db-muted">{query.runCount}</td>
                      <td className="db-muted db-nowrap">
                        {query.lastRunAt ? formatRelativeTime(query.lastRunAt) : '—'}
                      </td>
                      <td>
                        <div className="db-tags">
                          {query.tags.map((tag) => (
                            <Tag key={tag}>{tag}</Tag>
                          ))}
                        </div>
                      </td>
                      <td className="db-rowactions db-query-actions">
                        <Button
                          size="small"
                          icon="play"
                          variant={linkedId ? 'primary' : 'default'}
                          aria-label={`只读运行 ${query.name}`}
                          disabled={!isTrinoQuery(query)}
                          title={isTrinoQuery(query) ? undefined : `原查询使用 ${query.engine}，只读运行仅支持 Trino`}
                          onClick={() => void handleRun(query)}
                        >
                          只读运行
                        </Button>
                        <Dropdown
                          align="end"
                          trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
                            <IconButton
                              icon="more-vertical"
                              label={`${query.name} 的操作菜单`}
                              size="small"
                              noTooltip
                              aria-expanded={expanded}
                              aria-haspopup={haspopup}
                            />
                          )}
                        >
                          <Menu>
                            <MenuItem
                              icon="terminal"
                              label="在 SQL 编辑器中打开"
                              onSelect={() => openQueryInTab(query.id)}
                            />
                            <MenuItem
                              icon="edit"
                              label="重命名"
                              onSelect={() => {
                                setRenameTarget(query);
                                setRenameValue(query.name);
                              }}
                            />
                            <MenuItem icon="copy" label="复制" onSelect={() => handleDuplicate(query)} />
                            <MenuItem
                              icon={query.favorite ? 'star' : 'star-filled'}
                              label={query.favorite ? '取消收藏' : '加入收藏'}
                              onSelect={() => handleToggleFavorite(query)}
                            />
                            <MenuSeparator />
                            <MenuItem icon="trash" label="删除" danger onSelect={() => setDeleteTarget(query)} />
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

      {prompt && (
        <Modal
          open
          title={`输入查询参数 · ${prompt.query.name}`}
          onClose={() => setPrompt(null)}
          footer={
            <>
              <Button onClick={() => setPrompt(null)}>取消</Button>
              <Button variant="primary" icon="play" type="submit" form="saved-query-parameters">
                只读运行
              </Button>
            </>
          }
        >
          <form
            id="saved-query-parameters"
            className="db-form-stack"
            onSubmit={(event) => {
              event.preventDefault();
              const data = new FormData(event.currentTarget);
              const values = Object.fromEntries(prompt.names.map((name) => [name, String(data.get(name))]));
              setPrompt(null);
              void handleRun(prompt.query, values);
            }}
          >
            <span className="db-muted">单独放在一对单引号内的变量可填文本，其他变量仅可填数字。输入值无需加引号。</span>
            {prompt.names.map((name) => (
              <Field key={name} label={name} required>
                <Input name={name} aria-label={name} autoComplete="off" maxLength={1024} required />
              </Field>
            ))}
          </form>
        </Modal>
      )}

      {/* 运行结果 */}
      <Modal
        open={run !== null}
        onClose={() => {
          running.current?.abort();
          setRun(null);
        }}
        title={run ? `运行结果 · ${run.queryName}` : '运行结果'}
        width={880}
        footer={
          <>
            <div className="db-runmeta">
              {run?.status === 'running' ? (
                <span>正在执行…</span>
              ) : (
                <>
                  <span>耗时 {formatDuration(run?.durationMs ?? 0)}</span>
                  <span>共 {rowCount.toLocaleString('zh-CN')} 行</span>
                </>
              )}
            </div>
            <div className="spacer" />
            <Button
              icon="terminal"
              onClick={() => {
                if (!run) return;
                setRun(null);
                openQueryInTab(run.queryId);
              }}
            >
              在 SQL 编辑器中打开
            </Button>
            <Button
              icon="download"
              disabled={!activeResult || activeResult.rows.length === 0}
              onClick={() => void handleDownloadCsv()}
            >
              导出 CSV
            </Button>
          </>
        }
      >
        {run && !run.error && run.results.length > 1 ? (
          <div className="db-statements" role="tablist" aria-label="多语句结果">
            {run.results.map((_result, index) => (
              <button
                key={index}
                type="button"
                role="tab"
                aria-selected={index === statementIndex}
                className={index === statementIndex ? 'db-statement db-statement--active' : 'db-statement'}
                onClick={() => setStatementIndex(index)}
              >
                语句 {index + 1}
              </button>
            ))}
          </div>
        ) : null}

        {run?.error ? (
          <>
            <pre className="db-runerror">{run.error}</pre>
            <div style={{ marginTop: 12 }}>
              <Button
                size="small"
                icon="copy"
                onClick={async () => {
                  const ok = await copyText(run.error ?? '');
                  toast.info(ok ? '已复制错误信息' : '复制失败', ok ? undefined : '当前浏览器不允许访问剪贴板。');
                }}
              >
                复制错误信息
              </Button>
            </div>
          </>
        ) : activeResult ? (
          <QueryPreview key={statementIndex} result={activeResult} />
        ) : (
          <div className="db-empty db-empty--compact">
            <Icon name="loader" size={24} className="db-spinner" />
            <div className="db-empty__desc">正在执行查询…</div>
          </div>
        )}
      </Modal>

      {/* 重命名 */}
      <Modal
        open={renameTarget !== null}
        onClose={() => setRenameTarget(null)}
        title="重命名查询"
        width={440}
        footer={
          <>
            <Button onClick={() => setRenameTarget(null)}>取消</Button>
            <Button variant="primary" onClick={handleRenameSubmit}>
              保存
            </Button>
          </>
        }
      >
        <Field label="查询名称" required hint="该名称将显示在查询列表和编辑器标签页上。">
          <Input
            value={renameValue}
            aria-label="查询名称"
            onChange={(event) => setRenameValue(event.target.value)}
            onKeyDown={(event) => {
              if (event.key === 'Enter') handleRenameSubmit();
            }}
          />
        </Field>
      </Modal>

      {/* 删除确认 */}
      <Modal
        open={deleteTarget !== null}
        onClose={() => setDeleteTarget(null)}
        title="删除查询"
        width={440}
        footer={
          <>
            <Button onClick={() => setDeleteTarget(null)}>取消</Button>
            <Button variant="danger" onClick={handleDeleteConfirm}>
              确认删除
            </Button>
          </>
        }
      >
        <div>
          确定删除 <strong>{deleteTarget?.name}</strong>{' '}
          吗？该操作会同时移除工作区记录并解除已打开标签页的绑定，且无法恢复。
        </div>
      </Modal>
    </div>
  );
};
