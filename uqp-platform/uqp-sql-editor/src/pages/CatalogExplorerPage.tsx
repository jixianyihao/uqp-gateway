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
import { getWorkspaceBackend } from '../api/backend';
import type { CatalogSearchHit, CatalogTreeNode, ColumnMeta, QueryResult, TableMeta } from '../api/WorkspaceBackend';
import { Icon, type IconName } from '../icons/Icon';
import { copyText, formatDateTime, formatNumber } from '../lib/format';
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
  const tenantId = useAppStore((s) => s.tenantId);
  const [catalog, schema, table] = fqn.split('.');
  const [meta, setMeta] = useState<TableMeta | null>(null);
  useEffect(() => {
    let cancelled = false;
    void getWorkspaceBackend()
      .findTable(tenantId, catalog, schema, table)
      .then((found) => {
        if (!cancelled) setMeta(found);
      });
    return () => {
      cancelled = true;
    };
  }, [tenantId, catalog, schema, table]);
  return (
    <button type="button" className="db-explorer-card" onClick={() => onSelect(fqn)}>
      <span className="db-explorer-card__title">
        <Icon name={meta?.kind === 'view' ? 'view' : 'table'} />
        {table}
      </span>
      <span className="db-explorer-card__meta">
        {catalog}.{schema} · {meta ? `${formatNumber(meta.rowCount)} 行` : '加载中…'}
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
          placeholder="搜索字段名或类型…"
          aria-label="搜索字段"
        />
      </div>
      <div className="db-page__tablewrap">
        <table className="db-table">
          <thead>
            <tr>
              <th scope="col">字段名</th>
              <th scope="col">数据类型</th>
              <th scope="col">允许为空</th>
              <th scope="col">备注</th>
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
                <td>{column.nullable ? '是' : '否'}</td>
                <td>{column.comment ?? '—'}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      {filtered.length === 0 ? (
        <EmptyState icon="search-empty" title="未找到字段" description="没有匹配当前搜索条件的字段。" compact />
      ) : null}
    </div>
  );
};

/**
 * Catalog Explorer：左边是目录树，右边是选中表的详情。
 * 选中的表保存在 store 的 navParams.table 里，所以离开页面再回来仍然是同一张表。
 */
export const CatalogExplorerPage: React.FC = () => {
  const tenantId = useAppStore((s) => s.tenantId);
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
  const [roots, setRoots] = useState<CatalogTreeNode[]>([]);
  const [searchHits, setSearchHits] = useState<CatalogSearchHit[]>([]);
  const [selectedMeta, setSelectedMeta] = useState<TableMeta | undefined>(undefined);
  const [preview, setPreview] = useState<QueryResult | null>(null);

  useEffect(() => {
    let cancelled = false;
    void getWorkspaceBackend()
      .getCatalogTree(tenantId)
      .then((tree) => {
        if (!cancelled) setRoots(tree);
      });
    return () => {
      cancelled = true;
    };
  }, [tenantId, treeVersion]);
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

  useEffect(() => {
    const trimmed = search.trim();
    if (!trimmed) {
      setSearchHits([]);
      return;
    }
    let cancelled = false;
    void getWorkspaceBackend()
      .searchCatalog(tenantId, trimmed, 50)
      .then((hits) => {
        if (!cancelled) setSearchHits(hits);
      });
    return () => {
      cancelled = true;
    };
  }, [tenantId, search]);

  const onSearchHit = (hit: CatalogSearchHit) => {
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
    toast.info(hit.name, '请在左侧目录树中展开浏览下级对象。');
  };

  const selectedFqn = navTable ?? '';
  useEffect(() => {
    if (!selectedFqn) {
      setSelectedMeta(undefined);
      return;
    }
    const parts = selectedFqn.split('.');
    if (parts.length !== 3) {
      setSelectedMeta(undefined);
      return;
    }
    let cancelled = false;
    void getWorkspaceBackend()
      .findTable(tenantId, parts[0], parts[1], parts[2])
      .then((meta) => {
        if (!cancelled) setSelectedMeta(meta ?? undefined);
      });
    return () => {
      cancelled = true;
    };
  }, [tenantId, selectedFqn, treeVersion]);
  const isFavorite = favoriteTables.includes(selectedFqn);

  useEffect(() => {
    if (!selectedMeta) {
      setPreview(null);
      return;
    }
    let cancelled = false;
    void getWorkspaceBackend()
      .previewTable(tenantId, selectedMeta.catalog, selectedMeta.schema, selectedMeta.name, 50)
      .then((res) => {
        if (!cancelled) setPreview(res);
      });
    return () => {
      cancelled = true;
    };
  }, [tenantId, selectedMeta, previewVersion]);

  const copyPath = async () => {
    const ok = await copyText(selectedFqn);
    if (ok) toast.success('已复制完整表名', selectedFqn);
    else toast.error('复制失败', '当前浏览器不允许访问剪贴板。');
  };

  const refresh = () => {
    setPreviewVersion((value) => value + 1);
    setTreeVersion((value) => value + 1);
    toast.success('已刷新表元信息', '已重新加载字段结构与样例数据。');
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
            placeholder="搜索目录、库、表或字段…"
            aria-label="搜索数据目录"
          />
        </div>
        <div className="db-explorer__tree-body">
          {search.trim() ? (
            searchHits.length === 0 ? (
              <EmptyState
                icon="search-empty"
                title="没有匹配结果"
                description={`数据目录中未找到包含「${search.trim()}」的对象。`}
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
              ariaLabel="数据目录树"
              emptyText="暂无数据目录"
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
                <div className="db-page__section-title">常用样例表</div>
                <div className="db-explorer__cardlist">
                  {SUGGESTED_TABLES.map((fqn) => (
                    <TableCard key={fqn} fqn={fqn} onSelect={selectTable} />
                  ))}
                </div>
              </section>
              <section className="db-explorer__group">
                <div className="db-page__section-title">我的收藏表</div>
                <div className="db-explorer__cardlist">
                  {favoriteTables.length === 0 ? (
                    <div className="db-explorer__hint">
                      在表详情页点击星标即可将常用表固定在此处。
                    </div>
                  ) : (
                    favoriteTables.map((fqn) => (
                      <TableCard key={fqn} fqn={fqn} onSelect={selectTable} />
                    ))
                  )}
                </div>
              </section>
              <section className="db-explorer__group">
                <div className="db-page__section-title">最近浏览</div>
                <div className="db-explorer__cardlist">
                  {recentTables.length === 0 ? (
                    <div className="db-explorer__hint">最近打开过的数据表将显示在这里。</div>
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
              title="未找到该数据表"
              description={`当前目录中不存在表 ${selectedFqn}，可能已被删除或无访问权限。`}
              actions={
                <Button onClick={() => setNavParam('table', undefined)}>返回目录总览</Button>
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
                    {selectedMeta.kind === 'view' ? '视图' : '数据表'}
                  </Tag>
                  <Tag tone="neutral" icon="database">
                    {selectedMeta.format.toUpperCase()}
                  </Tag>
                  <Tag tone="neutral" icon="list-numbered">
                    {formatNumber(selectedMeta.rowCount)} 行
                  </Tag>
                </div>
              </div>
              <div className="db-page__actions">
                <IconButton
                  icon={isFavorite ? 'star-filled' : 'star'}
                  label={isFavorite ? '取消收藏' : '收藏数据表'}
                  active={isFavorite}
                  onClick={() => toggleFavoriteTable(selectedFqn)}
                />
                <Button icon="copy" onClick={() => void copyPath()}>
                  复制表名
                </Button>
                <IconButton icon="refresh" label="刷新表元信息" onClick={refresh} />
                <Button
                  variant="primary"
                  icon="terminal"
                  onClick={() => openTablePreview(selectedFqn)}
                >
                  在 SQL 编辑器中查询
                </Button>
              </div>
            </header>

            <div className="db-explorer__tabs">
              <Tabs
                tabs={[
                  { id: 'overview', label: '概览' },
                  { id: 'columns', label: '字段结构', badge: selectedMeta.columns.length },
                  { id: 'sample', label: '样例数据' },
                ]}
                value={tab}
                onChange={setTab}
                ariaLabel="数据表详情页签"
              />
            </div>

            <div className="db-explorer__body">
              {tab === 'overview' ? (
                <>
                  <section className="db-explorer__section">
                    <div className="db-page__section-title">基本信息</div>
                    <KeyValueList
                      items={[
                        { label: '表注释', value: selectedMeta.comment ?? '—' },
                        { label: '负责人', value: selectedMeta.owner },
                        { label: '创建时间', value: formatDateTime(selectedMeta.createdAt) },
                        { label: '更新时间', value: formatDateTime(selectedMeta.updatedAt) },
                        { label: '存储格式', value: selectedMeta.format.toUpperCase() },
                        { label: '预估行数', value: formatNumber(selectedMeta.rowCount) },
                        {
                          label: '标签',
                          value:
                            Object.keys(selectedMeta.tags).length === 0
                              ? '—'
                              : Object.entries(selectedMeta.tags)
                                  .map(([key, value]) => `${key}: ${value}`)
                                  .join('，'),
                        },
                      ]}
                    />
                  </section>
                  <section className="db-explorer__section">
                    <div className="db-page__section-title">字段结构</div>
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
                          ariaLabel={`${selectedMeta.name} 样例数据`}
                        />
                      </div>
                      <div className="db-explorer__footer">
                        当前展示前 {formatNumber(preview.rows.length)} 行（总计约 {formatNumber(selectedMeta.rowCount)} 行）
                      </div>
                    </>
                  ) : (
                    <EmptyState
                      icon="warning"
                      title="暂无样例数据"
                      description="未能读取该表的样例数据，请检查权限或稍后重试。"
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
