import React, { useCallback, useEffect, useMemo, useState } from 'react';
import {
  Breadcrumb,
  Button,
  DataGrid,
  EmptyState,
  IconButton,
  KeyValueList,
  SearchInput,
  Tabs,
  Tag,
  toast,
  Tree,
  type TreeNode,
} from '../components';
import { Icon, type IconName } from '../icons/Icon';
import { copyText, formatDateTime, formatNumber } from '../lib/format';
import { findTable, getCatalogTree, previewTable, searchCatalog } from '../mock';
import type { CatalogTreeNode, ColumnMeta } from '../mock';
import { useAppStore } from '../store/appStore';

/** 目录树里每种节点的图标。 */
const KIND_ICON: Record<CatalogTreeNode['kind'], IconName> = {
  root: 'catalog',
  catalog: 'database',
  schema: 'schema',
  tableGroup: 'table',
  table: 'table',
  view: 'view',
  column: 'column',
  empty: 'info',
};

/** 左侧推荐区里固定展示的样例表。 */
const SUGGESTED_TABLES = [
  'samples.tpch.customer',
  'samples.tpch.orders',
  'samples.tpch.lineitem',
  'samples.nyctaxi.trips',
  'samples.bakehouse.sales_transactions',
  'samples.bakehouse.sales_franchises',
];

interface TreeModel {
  nodes: TreeNode[];
  /** 树节点 id → 原始目录节点。 */
  index: Map<string, CatalogTreeNode>;
}

/** 把 mock 的目录树转成 Tree 组件需要的结构，同时保留原始节点以便回查。 */
const buildTreeModel = (roots: CatalogTreeNode[]): TreeModel => {
  const index = new Map<string, CatalogTreeNode>();
  const convert = (node: CatalogTreeNode): TreeNode => {
    index.set(node.id, node);
    const children = node.children?.map(convert);
    let meta: string | undefined;
    if (node.kind === 'column') {
      meta = node.meta?.type?.toUpperCase();
    } else if ((node.kind === 'table' || node.kind === 'view') && node.meta?.rowCount !== undefined) {
      meta = formatNumber(node.meta.rowCount);
    }
    return {
      id: node.id,
      label: node.label,
      icon: KIND_ICON[node.kind],
      meta,
      children: children?.length ? children : undefined,
    };
  };
  return { nodes: roots.map(convert), index };
};

/** 找到某个节点的所有祖先 id（从根到直接父节点）。 */
const findAncestorIds = (nodes: CatalogTreeNode[], targetId: string): string[] => {
  const walk = (list: CatalogTreeNode[], trail: string[]): string[] | null => {
    for (const node of list) {
      if (node.id === targetId) return trail;
      if (node.children) {
        const found = walk(node.children, [...trail, node.id]);
        if (found) return found;
      }
    }
    return null;
  };
  return walk(nodes, []) ?? [];
};

interface TableCardProps {
  fqn: string;
  onSelect: (fqn: string) => void;
}

/** 一张表的摘要卡片。 */
const TableCard: React.FC<TableCardProps> = ({ fqn, onSelect }) => {
  const [catalog, schema, table] = fqn.split('.');
  const meta = findTable(catalog, schema, table);
  return (
    <button type="button" className="db-explorer-card" onClick={() => onSelect(fqn)}>
      <span className="db-explorer-card__title">
        <Icon name={meta?.kind === 'view' ? 'view' : 'table'} />
        {table}
      </span>
      <span className="db-explorer-card__meta">
        {catalog}.{schema} · {meta ? `${formatNumber(meta.rowCount)} rows` : 'unknown table'}
      </span>
    </button>
  );
};

interface ColumnsTableProps {
  columns: ColumnMeta[];
}

/** 可搜索的列清单。 */
const ColumnsTable: React.FC<ColumnsTableProps> = ({ columns }) => {
  const [query, setQuery] = useState('');
  const needle = query.trim().toLowerCase();
  const filtered = needle
    ? columns.filter(
        (column) =>
          column.name.toLowerCase().includes(needle) || column.type.toLowerCase().includes(needle),
      )
    : columns;

  return (
    <div className="db-explorer__columns">
      <div className="db-explorer__columns-toolbar">
        <SearchInput
          value={query}
          onChange={setQuery}
          placeholder="Search columns"
          aria-label="Search columns"
        />
      </div>
      <div className="db-page__tablewrap">
        <table className="db-table">
          <thead>
            <tr>
              <th scope="col">Name</th>
              <th scope="col">Type</th>
              <th scope="col">Nullable</th>
              <th scope="col">Comment</th>
            </tr>
          </thead>
          <tbody>
            {filtered.map((column) => (
              <tr key={column.name}>
                <td>
                  <span className="db-plaincell">
                    <Icon name="column" />
                    {column.name}
                  </span>
                </td>
                <td>{column.type.toUpperCase()}</td>
                <td>{column.nullable ? 'Yes' : 'No'}</td>
                <td>{column.comment ?? '—'}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      {filtered.length === 0 ? (
        <EmptyState icon="search-empty" title="No columns" description="No column matches the search." compact />
      ) : null}
    </div>
  );
};

/**
 * Catalog Explorer：左边是目录树，右边是选中表的详情。
 * 选中的表保存在 store 的 navParams.table 里，所以离开页面再回来仍然是同一张表。
 */
export const CatalogExplorerPage: React.FC = () => {
  const navTable = useAppStore((s) => s.navParams.table);
  const setNavParam = useAppStore((s) => s.setNavParam);
  const addRecent = useAppStore((s) => s.addRecent);
  const favoriteTables = useAppStore((s) => s.favoriteTables);
  const toggleFavoriteTable = useAppStore((s) => s.toggleFavoriteTable);
  const recents = useAppStore((s) => s.recents);
  const openTablePreview = useAppStore((s) => s.openTablePreview);

  const [search, setSearch] = useState('');
  const [expanded, setExpanded] = useState<string[]>([]);
  const [tab, setTab] = useState('overview');
  const [treeVersion, setTreeVersion] = useState(0);
  const [previewVersion, setPreviewVersion] = useState(0);

  const roots = useMemo(() => getCatalogTree(), [treeVersion]);
  const model = useMemo(() => buildTreeModel(roots), [roots]);

  // 首次进入时展开两个根分组，让目录树不至于只有一行。
  useEffect(() => {
    setExpanded((prev) => {
      const next = new Set(prev);
      for (const root of roots) next.add(root.id);
      return next.size === prev.length ? prev : [...next];
    });
  }, [roots]);

  const selectTable = useCallback(
    (fqn: string) => {
      const [catalog, schema, table] = fqn.split('.');
      if (!catalog || !schema || !table) return;
      setNavParam('table', fqn);
      addRecent({ kind: 'table', refId: fqn, name: table, path: `${catalog}.${schema}` });
    },
    [addRecent, setNavParam],
  );

  // 选中的表变了，把它的祖先节点展开，树里才能看到高亮行。
  useEffect(() => {
    if (!navTable) return;
    const targetId = navTable.replace(/\./g, '/');
    const ancestors = findAncestorIds(roots, targetId);
    if (!ancestors.length) return;
    setExpanded((prev) => {
      const next = new Set(prev);
      for (const id of ancestors) next.add(id);
      return next.size === prev.length ? prev : [...next];
    });
  }, [navTable, roots]);

  const expandNode = useCallback(
    (id: string) => {
      const ancestors = findAncestorIds(roots, id);
      setExpanded((prev) => {
        const next = new Set(prev);
        for (const ancestor of ancestors) next.add(ancestor);
        next.add(id);
        return next.size === prev.length ? prev : [...next];
      });
    },
    [roots],
  );

  const onTreeSelect = useCallback(
    (node: TreeNode) => {
      const source = model.index.get(node.id);
      if (!source) return;
      if (source.kind === 'table' || source.kind === 'view') {
        selectTable(source.path);
        return;
      }
      if (source.kind === 'column' && source.meta?.table) {
        selectTable(`${source.meta.catalog}.${source.meta.schema}.${source.meta.table}`);
      }
    },
    [model, selectTable],
  );

  const searchHits = useMemo(() => (search.trim() ? searchCatalog(search.trim(), 50) : []), [search]);

  const onSearchHit = (hit: ReturnType<typeof searchCatalog>[number]) => {
    if (hit.kind === 'table' || hit.kind === 'view') {
      selectTable(hit.path);
      setSearch('');
      return;
    }
    if (hit.kind === 'column' && hit.table) {
      selectTable(`${hit.catalog}.${hit.schema ?? ''}.${hit.table}`);
      setSearch('');
      return;
    }
    toast.info(hit.name, `Use the tree to browse ${hit.kind}s.`);
  };

  const selectedFqn = navTable ?? '';
  const selectedMeta = useMemo(() => {
    if (!selectedFqn) return undefined;
    const parts = selectedFqn.split('.');
    return parts.length === 3 ? findTable(parts[0], parts[1], parts[2]) : undefined;
  }, [selectedFqn, treeVersion]);
  const isFavorite = favoriteTables.includes(selectedFqn);

  const preview = useMemo(() => {
    if (!selectedMeta) return null;
    try {
      return previewTable(selectedMeta.catalog, selectedMeta.schema, selectedMeta.name, 50);
    } catch {
      return null;
    }
  }, [selectedMeta, previewVersion]);

  const copyPath = async () => {
    const ok = await copyText(selectedFqn);
    if (ok) toast.success('Path copied', selectedFqn);
    else toast.error('Could not copy', 'The clipboard is not available in this browser.');
  };

  const refresh = () => {
    setPreviewVersion((value) => value + 1);
    setTreeVersion((value) => value + 1);
    toast.success('Table refreshed', 'The metadata and sample data were reloaded.');
  };

  const recentTables = recents.filter((item) => item.kind === 'table');

  return (
    <div className="db-explorer">
      {/* ---------------- 左侧目录树 ---------------- */}
      <div className="db-explorer__tree">
        <div className="db-explorer__tree-search">
          <SearchInput
            value={search}
            onChange={setSearch}
            placeholder="Search catalogs"
            aria-label="Search catalogs"
          />
        </div>
        <div className="db-explorer__tree-body">
          {search.trim() ? (
            searchHits.length === 0 ? (
              <EmptyState
                icon="search-empty"
                title="No results"
                description={`Nothing in the catalog matches “${search.trim()}”.`}
                compact
              />
            ) : (
              <div className="db-list">
                {searchHits.map((hit) => (
                  <button
                    key={`${hit.kind}-${hit.path}`}
                    type="button"
                    className="db-list__item db-explorer__hit"
                    onClick={() => onSearchHit(hit)}
                  >
                    <Icon
                      name={
                        hit.kind === 'table'
                          ? 'table'
                          : hit.kind === 'view'
                            ? 'view'
                            : hit.kind === 'column'
                              ? 'column'
                              : hit.kind === 'schema'
                                ? 'schema'
                                : 'database'
                      }
                    />
                    <span className="db-list__item-title">{hit.name}</span>
                    <span className="db-list__item-desc">{hit.path}</span>
                  </button>
                ))}
              </div>
            )
          ) : (
            <Tree
              nodes={model.nodes}
              expandedIds={expanded}
              onExpandedChange={setExpanded}
              selectedId={
                selectedMeta ? `${selectedMeta.catalog}/${selectedMeta.schema}/${selectedMeta.name}` : null
              }
              onSelect={onTreeSelect}
              ariaLabel="Catalog tree"
              emptyText="No catalogs"
            />
          )}
        </div>
      </div>

      {/* ---------------- 右侧详情 ---------------- */}
      <div className="db-explorer__detail">
        {!selectedFqn ? (
          <div className="db-explorer__body">
            <div className="db-explorer__cards">
              <section className="db-explorer__group">
                <div className="db-page__section-title">Suggested</div>
                <div className="db-explorer__cardlist">
                  {SUGGESTED_TABLES.map((fqn) => (
                    <TableCard key={fqn} fqn={fqn} onSelect={selectTable} />
                  ))}
                </div>
              </section>
              <section className="db-explorer__group">
                <div className="db-page__section-title">Favorites</div>
                <div className="db-explorer__cardlist">
                  {favoriteTables.length === 0 ? (
                    <div className="db-explorer__hint">
                      Star a table to keep it here.
                    </div>
                  ) : (
                    favoriteTables.map((fqn) => (
                      <TableCard key={fqn} fqn={fqn} onSelect={selectTable} />
                    ))
                  )}
                </div>
              </section>
              <section className="db-explorer__group">
                <div className="db-page__section-title">Recents</div>
                <div className="db-explorer__cardlist">
                  {recentTables.length === 0 ? (
                    <div className="db-explorer__hint">Tables you open appear here.</div>
                  ) : (
                    recentTables.map((item) => (
                      <TableCard key={item.refId} fqn={item.refId} onSelect={selectTable} />
                    ))
                  )}
                </div>
              </section>
            </div>
          </div>
        ) : !selectedMeta ? (
          <div className="db-explorer__body">
            <EmptyState
              icon="warning"
              title="Table not found"
              description={`${selectedFqn} does not exist in the catalog any more.`}
              actions={
                <Button onClick={() => setNavParam('table', undefined)}>Clear selection</Button>
              }
            />
          </div>
        ) : (
          <>
            <header className="db-explorer__header">
              <div className="db-explorer__heading">
                <Breadcrumb
                  items={[
                    {
                      label: selectedMeta.catalog,
                      icon: 'database',
                      onClick: () => expandNode(selectedMeta.catalog),
                    },
                    { label: selectedMeta.schema, icon: 'schema' },
                    {
                      label: selectedMeta.name,
                      icon: selectedMeta.kind === 'view' ? 'view' : 'table',
                    },
                  ]}
                />
                <div className="db-explorer__titlerow">
                  <span className="db-explorer__title">{selectedMeta.name}</span>
                  <Tag tone={selectedMeta.kind === 'view' ? 'purple' : 'teal'}>
                    {selectedMeta.kind === 'view' ? 'View' : 'Table'}
                  </Tag>
                  <Tag tone="neutral" icon="database">
                    {selectedMeta.format.toUpperCase()}
                  </Tag>
                  <Tag tone="neutral" icon="list-numbered">
                    {formatNumber(selectedMeta.rowCount)} rows
                  </Tag>
                </div>
              </div>
              <div className="db-page__actions">
                <IconButton
                  icon={isFavorite ? 'star-filled' : 'star'}
                  label={isFavorite ? 'Remove from favorites' : 'Add to favorites'}
                  active={isFavorite}
                  onClick={() => toggleFavoriteTable(selectedFqn)}
                />
                <Button icon="copy" onClick={() => void copyPath()}>
                  Copy path
                </Button>
                <IconButton icon="refresh" label="Refresh" onClick={refresh} />
                <Button
                  variant="primary"
                  icon="terminal"
                  onClick={() => openTablePreview(selectedFqn)}
                >
                  Open in SQL editor
                </Button>
              </div>
            </header>

            <div className="db-explorer__tabs">
              <Tabs
                tabs={[
                  { id: 'overview', label: 'Overview' },
                  { id: 'columns', label: 'Columns', badge: selectedMeta.columns.length },
                  { id: 'sample', label: 'Sample Data' },
                ]}
                value={tab}
                onChange={setTab}
                ariaLabel="Table details"
              />
            </div>

            <div className="db-explorer__body">
              {tab === 'overview' ? (
                <>
                  <section className="db-explorer__section">
                    <div className="db-page__section-title">About this table</div>
                    <KeyValueList
                      items={[
                        { label: 'Comment', value: selectedMeta.comment ?? '—' },
                        { label: 'Owner', value: selectedMeta.owner },
                        { label: 'Created', value: formatDateTime(selectedMeta.createdAt) },
                        { label: 'Updated', value: formatDateTime(selectedMeta.updatedAt) },
                        { label: 'Format', value: selectedMeta.format.toUpperCase() },
                        { label: 'Row count', value: formatNumber(selectedMeta.rowCount) },
                        {
                          label: 'Tags',
                          value:
                            Object.keys(selectedMeta.tags).length === 0
                              ? '—'
                              : Object.entries(selectedMeta.tags)
                                  .map(([key, value]) => `${key}: ${value}`)
                                  .join(', '),
                        },
                      ]}
                    />
                  </section>
                  <section className="db-explorer__section">
                    <div className="db-page__section-title">Columns</div>
                    <ColumnsTable columns={selectedMeta.columns} />
                  </section>
                </>
              ) : null}

              {tab === 'columns' ? (
                <section className="db-explorer__section">
                  <ColumnsTable columns={selectedMeta.columns} />
                </section>
              ) : null}

              {tab === 'sample' ? (
                <section className="db-explorer__section">
                  {preview ? (
                    <>
                      <div className="db-sample-grid">
                        <DataGrid
                          columns={preview.columns.map((column) => ({
                            name: column.name,
                            type: column.type,
                          }))}
                          rows={preview.rows}
                          ariaLabel={`Sample data of ${selectedMeta.name}`}
                        />
                      </div>
                      <div className="db-explorer__footer">
                        Showing {formatNumber(preview.rows.length)} of{' '}
                        {formatNumber(selectedMeta.rowCount)} rows
                      </div>
                    </>
                  ) : (
                    <EmptyState
                      icon="warning"
                      title="No sample data"
                      description="The preview could not be read for this table."
                    />
                  )}
                </section>
              ) : null}
            </div>
          </>
        )}
      </div>
    </div>
  );
};
