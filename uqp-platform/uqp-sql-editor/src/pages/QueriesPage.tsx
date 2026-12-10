import React, { useMemo, useState } from 'react';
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
  Select,
  Tag,
  toast,
} from '../components';
import { Icon } from '../icons/Icon';
import { copyText, downloadText, formatDuration, formatRelativeTime, toCsv } from '../lib/format';
import { runQuery, type QueryResult } from '../mock';
import { useAppStore } from '../store/appStore';
import { CURRENT_USER } from '../store/seed';
import type { SavedQuery } from '../store/types';

type Scope = 'all' | 'mine' | 'favorites' | 'scheduled';
type SortKey = 'updated' | 'name' | 'runs';

const PAGE_SIZE = 15;

const SCOPES: Array<{ id: Scope; label: string }> = [
  { id: 'all', label: 'All queries' },
  { id: 'mine', label: 'My queries' },
  { id: 'favorites', label: 'Favorites' },
  { id: 'scheduled', label: 'Scheduled' },
];

const SORT_OPTIONS = [
  { value: 'updated', label: 'Last updated' },
  { value: 'name', label: 'Name' },
  { value: 'runs', label: 'Runs' },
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

export const QueriesPage: React.FC = () => {
  const queries = useAppStore((s) => s.queries);
  const newTab = useAppStore((s) => s.newTab);
  const openQueryInTab = useAppStore((s) => s.openQueryInTab);
  const updateQuery = useAppStore((s) => s.updateQuery);
  const deleteQuery = useAppStore((s) => s.deleteQuery);
  const duplicateQuery = useAppStore((s) => s.duplicateQuery);
  const toggleQueryFavorite = useAppStore((s) => s.toggleQueryFavorite);

  const [scope, setScope] = useState<Scope>('all');
  const [search, setSearch] = useState('');
  const [owner, setOwner] = useState('');
  const [sort, setSort] = useState<SortKey>('updated');
  const [page, setPage] = useState(1);

  const [renameTarget, setRenameTarget] = useState<SavedQuery | null>(null);
  const [renameValue, setRenameValue] = useState('');
  const [deleteTarget, setDeleteTarget] = useState<SavedQuery | null>(null);

  const [run, setRun] = useState<RunState | null>(null);
  const [statementIndex, setStatementIndex] = useState(0);

  const owners = useMemo(() => {
    const set = new Set<string>();
    for (const query of queries) set.add(query.owner);
    return [...set].sort();
  }, [queries]);

  const filtered = useMemo(() => {
    const term = search.trim().toLowerCase();
    const list = queries.filter((query) => {
      if (scope === 'mine' && query.owner !== CURRENT_USER.email) return false;
      if (scope === 'favorites' && !query.favorite) return false;
      if (scope === 'scheduled' && !query.schedule) return false;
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
  }, [queries, scope, search, owner, sort]);

  const pageCount = Math.max(1, Math.ceil(filtered.length / PAGE_SIZE));
  const currentPage = Math.min(page, pageCount);
  const visible = filtered.slice((currentPage - 1) * PAGE_SIZE, currentPage * PAGE_SIZE);

  const resetFilters = () => {
    setScope('all');
    setSearch('');
    setOwner('');
    setSort('updated');
    setPage(1);
  };

  const handleRun = async (query: SavedQuery) => {
    setStatementIndex(0);
    setRun({ queryId: query.id, queryName: query.name, status: 'running', results: [], error: null, durationMs: 0 });

    const started = Date.now();
    try {
      const outcome = await runQuery(query.sql, {
        delayMs: 400,
        defaultCatalog: query.catalog,
        defaultSchema: query.schema,
      });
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
      setRun({
        queryId: query.id,
        queryName: query.name,
        status: 'done',
        results: [],
        error: error instanceof Error ? error.message : String(error),
        durationMs: Date.now() - started,
      });
    }
  };

  const handleDuplicate = (query: SavedQuery) => {
    const copy = duplicateQuery(query.id);
    if (copy) toast.success('Query duplicated', copy.name);
  };

  const handleToggleFavorite = (query: SavedQuery) => {
    toggleQueryFavorite(query.id);
    toast.info(query.favorite ? 'Removed from favorites' : 'Added to favorites', query.name);
  };

  const handleRenameSubmit = () => {
    if (!renameTarget) return;
    const name = renameValue.trim();
    if (!name) {
      toast.warning('Name required', 'Enter a name for the query.');
      return;
    }
    updateQuery(renameTarget.id, { name });
    toast.success('Query renamed', name);
    setRenameTarget(null);
  };

  const handleDeleteConfirm = () => {
    if (!deleteTarget) return;
    deleteQuery(deleteTarget.id);
    toast.success('Query deleted', deleteTarget.name);
    setDeleteTarget(null);
  };

  const activeResult = run?.results[statementIndex] ?? null;
  const rowCount = run?.results.reduce((sum, result) => sum + result.rowCount, 0) ?? 0;

  const handleDownloadCsv = () => {
    if (!activeResult || !run) return;
    const csv = toCsv(
      activeResult.columns.map((column) => column.name),
      activeResult.rows,
    );
    downloadText(`${run.queryName}.csv`, csv, 'text/csv;charset=utf-8');
    toast.success('Download started', `${run.queryName}.csv`);
  };

  return (
    <div className="db-page">
      <div className="db-page__header">
        <div>
          <div className="db-page__title">Queries</div>
          <div className="db-page__subtitle">Saved queries in this workspace</div>
        </div>
        <div className="db-page__actions">
          <Button variant="primary" icon="plus" onClick={() => newTab()}>
            Create query
          </Button>
        </div>
      </div>

      <div className="db-page__toolbar">
        <div style={{ width: 260 }}>
          <SearchInput
            value={search}
            onChange={(value) => {
              setSearch(value);
              setPage(1);
            }}
            placeholder="Search queries"
            aria-label="Search queries"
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
            aria-label="Filter by owner"
            value={owner}
            onChange={(value) => {
              setOwner(value);
              setPage(1);
            }}
            options={[{ value: '', label: 'All owners' }, ...owners.map((name) => ({ value: name, label: name }))]}
          />
        </div>
        <div style={{ width: 150 }}>
          <Select
            size="small"
            aria-label="Sort queries"
            value={sort}
            onChange={(value) => setSort(value as SortKey)}
            options={SORT_OPTIONS}
          />
        </div>
      </div>

      <div className="db-page__body">
        {filtered.length === 0 ? (
          <EmptyState
            icon="search-empty"
            title="No queries match your filters"
            description="Try a different search term, or clear the filters to see every query in this workspace."
            actions={
              <Button icon="filter-x" onClick={resetFilters}>
                Reset filters
              </Button>
            }
          />
        ) : (
          <>
            <div className="db-table-scroll">
              <table className="db-table">
                <thead>
                  <tr>
                    <th>Name</th>
                    <th>Description</th>
                    <th>Owner</th>
                    <th>Updated</th>
                    <th style={{ width: 80 }}>Runs</th>
                    <th>Last run</th>
                    <th>Tags</th>
                    <th className="db-rowactions">
                      <span className="sr-only">Actions</span>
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
                            label={
                              query.favorite
                                ? `Remove ${query.name} from favorites`
                                : `Add ${query.name} to favorites`
                            }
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
                      <td className="db-rowactions">
                        <Dropdown
                          align="end"
                          trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
                            <IconButton
                              icon="more-vertical"
                              label={`Actions for ${query.name}`}
                              size="small"
                              noTooltip
                              aria-expanded={expanded}
                              aria-haspopup={haspopup}
                            />
                          )}
                        >
                          <Menu>
                            <MenuItem icon="terminal" label="Open in SQL editor" onSelect={() => openQueryInTab(query.id)} />
                            <MenuItem
                              icon="play"
                              label="Run now"
                              onSelect={() => {
                                void handleRun(query);
                              }}
                            />
                            <MenuItem
                              icon="edit"
                              label="Rename"
                              onSelect={() => {
                                setRenameTarget(query);
                                setRenameValue(query.name);
                              }}
                            />
                            <MenuItem icon="copy" label="Duplicate" onSelect={() => handleDuplicate(query)} />
                            <MenuItem
                              icon={query.favorite ? 'star' : 'star-filled'}
                              label={query.favorite ? 'Remove from favorites' : 'Add to favorites'}
                              onSelect={() => handleToggleFavorite(query)}
                            />
                            <MenuSeparator />
                            <MenuItem icon="trash" label="Delete" danger onSelect={() => setDeleteTarget(query)} />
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

      {/* 运行结果 */}
      <Modal
        open={run !== null}
        onClose={() => setRun(null)}
        title={run ? `Results · ${run.queryName}` : 'Results'}
        width={880}
        footer={
          <>
            <div className="db-runmeta">
              {run?.status === 'running' ? (
                <span>Running…</span>
              ) : (
                <>
                  <span>Duration {formatDuration(run?.durationMs ?? 0)}</span>
                  <span>
                    {rowCount.toLocaleString()} {rowCount === 1 ? 'row' : 'rows'}
                  </span>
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
              Open in SQL editor
            </Button>
            <Button
              icon="download"
              disabled={!activeResult || activeResult.rows.length === 0}
              onClick={handleDownloadCsv}
            >
              Download CSV
            </Button>
          </>
        }
      >
        {run && !run.error && run.results.length > 1 ? (
          <div className="db-statements" role="tablist" aria-label="Statements">
            {run.results.map((_result, index) => (
              <button
                key={index}
                type="button"
                role="tab"
                aria-selected={index === statementIndex}
                className={index === statementIndex ? 'db-statement db-statement--active' : 'db-statement'}
                onClick={() => setStatementIndex(index)}
              >
                Statement {index + 1}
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
                  toast.info(ok ? 'Error copied' : 'Copy failed', ok ? undefined : 'Clipboard access was denied.');
                }}
              >
                Copy error
              </Button>
            </div>
          </>
        ) : activeResult ? (
          <div className="db-rungrid">
            <DataGrid
              columns={activeResult.columns.map((column) => ({ name: column.name, type: column.type }))}
              rows={activeResult.rows}
              aria-label="Query results"
              emptyText="No rows returned"
            />
          </div>
        ) : (
          <div className="db-empty db-empty--compact">
            <Icon name="loader" size={24} className="db-spinner" />
            <div className="db-empty__desc">Running query…</div>
          </div>
        )}
      </Modal>

      {/* 重命名 */}
      <Modal
        open={renameTarget !== null}
        onClose={() => setRenameTarget(null)}
        title="Rename query"
        width={440}
        footer={
          <>
            <Button onClick={() => setRenameTarget(null)}>Cancel</Button>
            <Button variant="primary" onClick={handleRenameSubmit}>
              Save
            </Button>
          </>
        }
      >
        <Field label="Name" required hint="The name is shown in the queries list and the editor tab.">
          <Input
            value={renameValue}
            aria-label="Query name"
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
        title="Delete query"
        width={440}
        footer={
          <>
            <Button onClick={() => setDeleteTarget(null)}>Cancel</Button>
            <Button variant="danger" onClick={handleDeleteConfirm}>
              Delete
            </Button>
          </>
        }
      >
        <div>
          Delete <strong>{deleteTarget?.name}</strong>? It is also removed from the workspace and from any open editor
          tabs. This cannot be undone.
        </div>
      </Modal>
    </div>
  );
};
