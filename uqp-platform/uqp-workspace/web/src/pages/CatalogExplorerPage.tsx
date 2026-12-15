import React, { useCallback, useEffect, useMemo, useState } from 'react';
import {
  Breadcrumb,
  Button,
  DataGrid,
  EmptyState,
  IconButton,
  KeyValueList,
  SearchInput,
  Spinner,
  Tabs,
  Tag,
  toast,
  Tree,
  type TreeNode,
} from '../components';
import { getWorkspaceBackend } from '../api/backend';
import { isSqlSource } from '../api/WorkspaceBackend';
import { httpWorkspaceBackend } from '../api/httpBackend';
import type {
  CatalogSearchHit,
  CatalogTreeNode,
  ColumnMeta,
  DatasourceEntry,
  QueryResult,
  TableMeta,
} from '../api/WorkspaceBackend';
import { Icon, type IconName } from '../icons/Icon';
import { copyText, formatDateTime, formatNumber } from '../lib/format';
import { useAppStore } from '../store/appStore';
import { warehouseIdOf } from '../store/savedQueries';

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

/** 仅用于本地单测/模拟模式的通用 TPCH 样例表。 */
const MOCK_SUGGESTED_TABLES = [
  'samples.tpch.customer',
  'samples.tpch.orders',
  'samples.tpch.lineitem',
];

interface LiveNodeInfo {
  kind: 'root' | 'catalog' | 'schema' | 'table';
  ds?: DatasourceEntry;
  schema?: string;
  table?: string;
  fqn?: string;
}

interface TreeModel {
  nodes: TreeNode[];
  /** 树节点 id → 原始目录节点（mock 模式）。 */
  index: Map<string, CatalogTreeNode>;
}

/** 把 mock 目录树转成 Tree 组件需要的结构，同时保留原始节点以便回查。 */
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
  const parts = fqn.split('.');
  const catalog = parts[0] ?? '';
  const schema = parts[1] ?? '';
  const table = parts[2] ?? fqn;
  const isHttp = getWorkspaceBackend().mode === 'http';
  const [meta, setMeta] = useState<TableMeta | null>(null);
  useEffect(() => {
    if (isHttp || parts.length < 3) return;
    let cancelled = false;
    void getWorkspaceBackend()
      .findTable(tenantId, catalog, schema, table)
      .then((found) => {
        if (!cancelled) setMeta(found);
      })
      .catch(() => undefined);
    return () => {
      cancelled = true;
    };
  }, [isHttp, tenantId, catalog, schema, table, parts.length]);
  return (
    <button type="button" className="db-explorer-card" onClick={() => onSelect(fqn)}>
      <span className="db-explorer-card__title">
        <Icon name={meta?.kind === 'view' ? 'view' : 'table'} />
        {table}
      </span>
      <span className="db-explorer-card__meta">
        {catalog && schema ? `${catalog}.${schema}` : fqn}
        {meta && meta.rowCount > 0 ? ` · ${formatNumber(meta.rowCount)} 行` : ''}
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
 * 完整数据目录页（Catalog Explorer）：
 * 生产 HTTP 模式下通过 /ws/api/v1/catalogs/** 实时按需懒加载 数据源 → 库(Schema) → 表(Table) → 字段结构与样例数据；
 * 选中的表保存在 store.navParams.table，支持一键带完整数据源绑定跳转到 SQL 编辑器。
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
  const newTab = useAppStore((s) => s.newTab);
  const sources = useAppStore((s) => s.datasources);
  const storeDatasources = useMemo(() => sources.filter(isSqlSource), [sources]);

  const isHttp = getWorkspaceBackend().mode === 'http';

  const [search, setSearch] = useState('');
  const [expanded, setExpanded] = useState<string[]>([]);
  const [tab, setTab] = useState('overview');
  const [treeVersion, setTreeVersion] = useState(0);
  const [previewVersion, setPreviewVersion] = useState(0);

  // Mock 模式状态
  const [roots, setRoots] = useState<CatalogTreeNode[]>([]);
  const [searchHits, setSearchHits] = useState<CatalogSearchHit[]>([]);

  // 真实 HTTP 模式按需懒加载状态
  const [liveDatasources, setLiveDatasources] = useState<DatasourceEntry[]>(storeDatasources);
  const [schemasByDs, setSchemasByDs] = useState<Record<string, string[]>>({});
  const [tablesByKey, setTablesByKey] = useState<Record<string, string[]>>({});
  const [loadingNodes, setLoadingNodes] = useState<Record<string, boolean>>({});
  const [nodeErrors, setNodeErrors] = useState<Record<string, string>>({});
  const [selectedDs, setSelectedDs] = useState<DatasourceEntry | null>(null);

  const [selectedMeta, setSelectedMeta] = useState<TableMeta | undefined>(undefined);
  const [metaLoading, setMetaLoading] = useState(false);
  const [metaError, setMetaError] = useState<string | null>(null);
  const [preview, setPreview] = useState<QueryResult | null>(null);
  const [previewLoading, setPreviewLoading] = useState(false);
  const [previewError, setPreviewError] = useState<string | null>(null);

  // 加载顶层目录
  useEffect(() => {
    let cancelled = false;
    if (isHttp) {
      void httpWorkspaceBackend
        .listDatasources()
        .then((list) => {
          if (!cancelled) {
            setLiveDatasources(list);
            setExpanded((prev) => (prev.includes('root/live') ? prev : ['root/live', ...prev]));
          }
        })
        .catch(() => {
          if (!cancelled) setLiveDatasources(storeDatasources);
        });
      return () => {
        cancelled = true;
      };
    }
    void getWorkspaceBackend()
      .getCatalogTree(tenantId)
      .then((tree) => {
        if (!cancelled) setRoots(tree);
      });
    return () => {
      cancelled = true;
    };
  }, [isHttp, tenantId, treeVersion, storeDatasources]);

  // 构造实时 HTTP 模式的目录树 + 索引
  const liveTree = useMemo(() => {
    const infoMap = new Map<string, LiveNodeInfo>();
    if (!isHttp) return { nodes: [] as TreeNode[], infoMap };
    const dsNodes: TreeNode[] = liveDatasources.map((ds) => {
      const dsKey = `${ds.cid}:${ds.catalog}`;
      const dsNodeId = `ds/${ds.cid}/${ds.catalog}`;
      infoMap.set(dsNodeId, { kind: 'catalog', ds });
      const schemas = schemasByDs[dsKey];
      const errMsg = nodeErrors[dsNodeId];
      let children: TreeNode[];
      if (loadingNodes[dsNodeId]) {
        children = [{ id: `${dsNodeId}/__loading`, label: '正在加载库列表…', icon: 'info' }];
      } else if (errMsg) {
        children = [{ id: `${dsNodeId}/__err`, label: `加载失败：${errMsg}`, icon: 'warning' }];
      } else if (schemas === undefined) {
        children = [{ id: `${dsNodeId}/__lazy`, label: '点击展开加载 Schema…', icon: 'info' }];
      } else if (schemas.length === 0) {
        children = [{ id: `${dsNodeId}/__empty`, label: '暂无可见库（Schema）', icon: 'info' }];
      } else {
        children = schemas.map((sch) => {
          const schKey = `${dsKey}:${sch}`;
          const schNodeId = `${dsNodeId}/${sch}`;
          infoMap.set(schNodeId, { kind: 'schema', ds, schema: sch });
          const tables = tablesByKey[schKey];
          const schErr = nodeErrors[schNodeId];
          let schChildren: TreeNode[];
          if (loadingNodes[schNodeId]) {
            schChildren = [{ id: `${schNodeId}/__loading`, label: '正在加载数据表…', icon: 'info' }];
          } else if (schErr) {
            schChildren = [{ id: `${schNodeId}/__err`, label: `加载失败：${schErr}`, icon: 'warning' }];
          } else if (tables === undefined) {
            schChildren = [{ id: `${schNodeId}/__lazy`, label: '点击展开加载数据表…', icon: 'info' }];
          } else if (tables.length === 0) {
            schChildren = [{ id: `${schNodeId}/__empty`, label: '该库下暂无可见数据表', icon: 'info' }];
          } else {
            schChildren = tables.map((tbl) => {
              const tblNodeId = `${schNodeId}/${tbl}`;
              const fqn = `${ds.catalog}.${sch}.${tbl}`;
              infoMap.set(tblNodeId, { kind: 'table', ds, schema: sch, table: tbl, fqn });
              return { id: tblNodeId, label: tbl, icon: 'table' as IconName };
            });
          }
          return { id: schNodeId, label: sch, icon: 'schema' as IconName, children: schChildren };
        });
      }
      return {
        id: dsNodeId,
        label: `${ds.name}（${ds.catalog}）`,
        icon: 'database' as IconName,
        meta: `${ds.engine} · #${ds.cid}`,
        children,
      };
    });
    const rootNode: TreeNode = {
      id: 'root/live',
      label: '本租户可用数据目录',
      icon: 'catalog',
      children: dsNodes.length ? dsNodes : [{ id: 'root/live/__empty', label: '暂无授权数据源', icon: 'info' }],
    };
    infoMap.set('root/live', { kind: 'root' });
    return { nodes: [rootNode], infoMap };
  }, [isHttp, liveDatasources, schemasByDs, tablesByKey, loadingNodes, nodeErrors]);

  const mockModel = useMemo(() => buildTreeModel(roots), [roots]);

  // Mock 首次进入展开根分组
  useEffect(() => {
    if (isHttp) return;
    setExpanded((prev) => {
      const next = new Set(prev);
      for (const root of roots) next.add(root.id);
      return next.size === prev.length ? prev : [...next];
    });
  }, [isHttp, roots]);

  const loadSchemasForDs = useCallback(
    (ds: DatasourceEntry) => {
      const dsKey = `${ds.cid}:${ds.catalog}`;
      const dsNodeId = `ds/${ds.cid}/${ds.catalog}`;
      if (schemasByDs[dsKey] !== undefined || loadingNodes[dsNodeId]) return;
      setLoadingNodes((m) => ({ ...m, [dsNodeId]: true }));
      setNodeErrors((m) => {
        const next = { ...m };
        delete next[dsNodeId];
        return next;
      });
      void httpWorkspaceBackend
        .listSchemas(ds.cid, ds.engine, ds.catalog)
        .then((list) => setSchemasByDs((m) => ({ ...m, [dsKey]: list })))
        .catch((err: unknown) =>
          setNodeErrors((m) => ({ ...m, [dsNodeId]: err instanceof Error ? err.message : '加载失败' })),
        )
        .finally(() => setLoadingNodes((m) => ({ ...m, [dsNodeId]: false })));
    },
    [schemasByDs, loadingNodes],
  );

  const loadTablesForSchema = useCallback(
    (ds: DatasourceEntry, schema: string) => {
      const schKey = `${ds.cid}:${ds.catalog}:${schema}`;
      const schNodeId = `ds/${ds.cid}/${ds.catalog}/${schema}`;
      if (tablesByKey[schKey] !== undefined || loadingNodes[schNodeId]) return;
      setLoadingNodes((m) => ({ ...m, [schNodeId]: true }));
      setNodeErrors((m) => {
        const next = { ...m };
        delete next[schNodeId];
        return next;
      });
      void httpWorkspaceBackend
        .listTables(ds.cid, ds.engine, ds.catalog, schema)
        .then((list) => setTablesByKey((m) => ({ ...m, [schKey]: list })))
        .catch((err: unknown) =>
          setNodeErrors((m) => ({ ...m, [schNodeId]: err instanceof Error ? err.message : '加载失败' })),
        )
        .finally(() => setLoadingNodes((m) => ({ ...m, [schNodeId]: false })));
    },
    [tablesByKey, loadingNodes],
  );

  const handleExpandedChange = useCallback(
    (next: string[]) => {
      const added = next.filter((id) => !expanded.includes(id));
      setExpanded(next);
      if (!isHttp) return;
      for (const nodeId of added) {
        const info = liveTree.infoMap.get(nodeId);
        if (!info || !info.ds) continue;
        if (info.kind === 'catalog') {
          loadSchemasForDs(info.ds);
        } else if (info.kind === 'schema' && info.schema) {
          loadTablesForSchema(info.ds, info.schema);
        }
      }
    },
    [expanded, isHttp, liveTree.infoMap, loadSchemasForDs, loadTablesForSchema],
  );

  const selectTable = useCallback(
    (fqn: string, ds?: DatasourceEntry) => {
      const parts = fqn.split('.');
      if (parts.length < 3) return;
      const [catalog, schema, table] = parts;
      if (ds) setSelectedDs(ds);
      setNavParam('table', fqn);
      addRecent({ kind: 'table', refId: fqn, name: table, path: `${catalog}.${schema}` });
    },
    [addRecent, setNavParam],
  );

  // Mock 模式下展开选中表祖先
  useEffect(() => {
    if (isHttp || !navTable) return;
    const targetId = navTable.replace(/\./g, '/');
    const ancestors = findAncestorIds(roots, targetId);
    if (!ancestors.length) return;
    setExpanded((prev) => {
      const next = new Set(prev);
      for (const id of ancestors) next.add(id);
      return next.size === prev.length ? prev : [...next];
    });
  }, [isHttp, navTable, roots]);

  const expandNode = useCallback(
    (id: string) => {
      if (isHttp) {
        setExpanded((prev) => (prev.includes(id) ? prev : [...prev, id]));
        return;
      }
      const ancestors = findAncestorIds(roots, id);
      setExpanded((prev) => {
        const next = new Set(prev);
        for (const ancestor of ancestors) next.add(ancestor);
        next.add(id);
        return next.size === prev.length ? prev : [...next];
      });
    },
    [isHttp, roots],
  );

  const onTreeSelect = useCallback(
    (node: TreeNode) => {
      if (isHttp) {
        const info = liveTree.infoMap.get(node.id);
        if (!info) return;
        if (info.kind === 'table' && info.fqn && info.ds) {
          selectTable(info.fqn, info.ds);
          return;
        }
        if (info.kind === 'catalog' && info.ds) {
          setExpanded((prev) => (prev.includes(node.id) ? prev : [...prev, node.id]));
          loadSchemasForDs(info.ds);
          return;
        }
        if (info.kind === 'schema' && info.ds && info.schema) {
          setExpanded((prev) => (prev.includes(node.id) ? prev : [...prev, node.id]));
          loadTablesForSchema(info.ds, info.schema);
        }
        return;
      }
      const source = mockModel.index.get(node.id);
      if (!source) return;
      if (source.kind === 'table' || source.kind === 'view') {
        selectTable(source.path);
        return;
      }
      if (source.kind === 'column' && source.meta?.table) {
        selectTable(`${source.meta.catalog}.${source.meta.schema}.${source.meta.table}`);
      }
    },
    [isHttp, liveTree.infoMap, mockModel, selectTable, loadSchemasForDs, loadTablesForSchema],
  );

  // 搜索：HTTP 模式检索已加载的数据源、Schema、Table；Mock 模式调 backend.searchCatalog
  const liveSearchHits = useMemo<CatalogSearchHit[]>(() => {
    if (!isHttp) return [];
    const needle = search.trim().toLowerCase();
    if (!needle) return [];
    const hits: CatalogSearchHit[] = [];
    for (const ds of liveDatasources) {
      if (
        ds.name.toLowerCase().includes(needle) ||
        ds.catalog.toLowerCase().includes(needle) ||
        ds.cid.toLowerCase().includes(needle)
      ) {
        hits.push({
          kind: 'catalog',
          name: `${ds.name}（${ds.catalog}）`,
          path: ds.catalog,
          catalog: ds.catalog,
        });
      }
      const dsKey = `${ds.cid}:${ds.catalog}`;
      for (const sch of schemasByDs[dsKey] ?? []) {
        if (sch.toLowerCase().includes(needle)) {
          hits.push({ kind: 'schema', name: sch, path: `${ds.catalog}.${sch}`, catalog: ds.catalog, schema: sch });
        }
        for (const tbl of tablesByKey[`${dsKey}:${sch}`] ?? []) {
          if (tbl.toLowerCase().includes(needle) || `${sch}.${tbl}`.toLowerCase().includes(needle)) {
            hits.push({
              kind: 'table',
              name: tbl,
              path: `${ds.catalog}.${sch}.${tbl}`,
              catalog: ds.catalog,
              schema: sch,
              table: tbl,
            });
          }
        }
      }
    }
    return hits.slice(0, 50);
  }, [isHttp, search, liveDatasources, schemasByDs, tablesByKey]);

  useEffect(() => {
    if (isHttp) return;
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
  }, [isHttp, tenantId, search]);

  const displayedHits = isHttp ? liveSearchHits : searchHits;

  const onSearchHit = (hit: CatalogSearchHit) => {
    if (hit.kind === 'table' || hit.kind === 'view') {
      const ds = liveDatasources.find((d) => d.catalog === hit.catalog);
      selectTable(hit.path, ds);
      setSearch('');
      return;
    }
    if (hit.kind === 'column' && hit.table) {
      selectTable(`${hit.catalog}.${hit.schema ?? ''}.${hit.table}`);
      setSearch('');
      return;
    }
    if (isHttp) {
      const ds = liveDatasources.find((d) => d.catalog === hit.catalog);
      if (ds) {
        const dsNodeId = `ds/${ds.cid}/${ds.catalog}`;
        setExpanded((prev) => [...new Set([...prev, 'root/live', dsNodeId])]);
        loadSchemasForDs(ds);
        if (hit.kind === 'schema' && hit.schema) {
          const schNodeId = `${dsNodeId}/${hit.schema}`;
          setExpanded((prev) => [...new Set([...prev, schNodeId])]);
          loadTablesForSchema(ds, hit.schema);
        }
        setSearch('');
        return;
      }
    }
    toast.info(hit.name, '请在左侧目录树中展开浏览下级对象。');
  };

  const selectedFqn = navTable ?? '';
  const resolvedLiveDs = useMemo(() => {
    if (!isHttp || !selectedFqn) return null;
    const catalog = selectedFqn.split('.')[0];
    if (selectedDs && selectedDs.catalog === catalog) return selectedDs;
    return liveDatasources.find((d) => d.catalog === catalog) ?? null;
  }, [isHttp, selectedFqn, selectedDs, liveDatasources]);

  // 加载表元信息与字段列表
  useEffect(() => {
    if (!selectedFqn) {
      setSelectedMeta(undefined);
      setMetaError(null);
      return;
    }
    const parts = selectedFqn.split('.');
    if (parts.length !== 3) {
      setSelectedMeta(undefined);
      setMetaError(null);
      return;
    }
    let cancelled = false;
    setMetaLoading(true);
    setMetaError(null);
    if (isHttp) {
      const ds = resolvedLiveDs;
      if (!ds) {
        setMetaLoading(false);
        setSelectedMeta(undefined);
        return;
      }
      void httpWorkspaceBackend
        .listColumns(ds.cid, ds.engine, ds.catalog, parts[1], parts[2])
        .then((cols) => {
          if (cancelled) return;
          setSelectedMeta({
            catalog: ds.catalog,
            schema: parts[1],
            name: parts[2],
            kind: 'table',
            owner: ds.name,
            columns: cols,
            rowCount: 0,
            format: (ds.engine.toLowerCase() as TableMeta['format']) || 'hive',
            createdAt: '',
            updatedAt: '',
            tags: { cid: ds.cid, engine: ds.engine },
          });
        })
        .catch((err: unknown) => {
          if (!cancelled) {
            setSelectedMeta(undefined);
            setMetaError(err instanceof Error ? err.message : '加载表结构失败，请确认您具备该表的查询权限。');
          }
        })
        .finally(() => {
          if (!cancelled) setMetaLoading(false);
        });
      return () => {
        cancelled = true;
      };
    }
    void getWorkspaceBackend()
      .findTable(tenantId, parts[0], parts[1], parts[2])
      .then((meta) => {
        if (!cancelled) setSelectedMeta(meta ?? undefined);
      })
      .finally(() => {
        if (!cancelled) setMetaLoading(false);
      });
    return () => {
      cancelled = true;
    };
  }, [isHttp, resolvedLiveDs, tenantId, selectedFqn, treeVersion]);

  const isFavorite = favoriteTables.includes(selectedFqn);

  // 仅当用户切到「样例数据」页签（或 mock 模式）时触发真实数据预览，避免仅看字段结构就发起数据扫描
  useEffect(() => {
    if (!selectedMeta) {
      setPreview(null);
      setPreviewError(null);
      return;
    }
    if (isHttp && tab !== 'sample') return;
    let cancelled = false;
    setPreviewLoading(true);
    setPreviewError(null);
    const req =
      isHttp && resolvedLiveDs
        ? httpWorkspaceBackend.previewTableByCid(
            resolvedLiveDs.cid,
            resolvedLiveDs.engine,
            resolvedLiveDs.catalog,
            selectedMeta.schema,
            selectedMeta.name,
            50,
          )
        : getWorkspaceBackend().previewTable(tenantId, selectedMeta.catalog, selectedMeta.schema, selectedMeta.name, 50);
    void req
      .then((res) => {
        if (!cancelled) setPreview(res);
      })
      .catch((err: unknown) => {
        if (!cancelled) {
          setPreview(null);
          setPreviewError(err instanceof Error ? err.message : '读取样例数据失败，请检查表级授权。');
        }
      })
      .finally(() => {
        if (!cancelled) setPreviewLoading(false);
      });
    return () => {
      cancelled = true;
    };
  }, [isHttp, resolvedLiveDs, tenantId, selectedMeta, tab, previewVersion]);

  const copyPath = async () => {
    const ok = await copyText(selectedFqn);
    if (ok) toast.success('已复制完整表名', selectedFqn);
    else toast.error('复制失败', '当前浏览器不允许访问剪贴板。');
  };

  const refresh = () => {
    setPreviewVersion((value) => value + 1);
    setTreeVersion((value) => value + 1);
    if (isHttp) {
      setSchemasByDs({});
      setTablesByKey({});
      setNodeErrors({});
    }
    toast.success('已刷新数据目录', '已重新同步元信息与表结构。');
  };

  const openSelectedInEditor = () => {
    if (isHttp && resolvedLiveDs && selectedMeta) {
      const fqn =
        resolvedLiveDs.engine === 'TRINO'
          ? `${resolvedLiveDs.catalog}.${selectedMeta.schema}.${selectedMeta.name}`
          : `${selectedMeta.schema}.${selectedMeta.name}`;
      const sql = `-- 预览数据表 ${fqn}（cid=${resolvedLiveDs.cid} · ${resolvedLiveDs.engine}）\nSELECT *\nFROM ${fqn}\nLIMIT 100;\n`;
      newTab({
        title: selectedMeta.name,
        sql,
        savedSql: sql,
        catalog: resolvedLiveDs.catalog,
        schema: selectedMeta.schema,
        warehouseId: warehouseIdOf(resolvedLiveDs.cid, resolvedLiveDs.catalog),
        readOnly: true,
      });
      return;
    }
    openTablePreview(selectedFqn);
  };

  const recentTables = recents.filter((item) => item.kind === 'table');

  const selectedTreeId = useMemo(() => {
    if (!selectedMeta) return null;
    if (isHttp && resolvedLiveDs) {
      return `ds/${resolvedLiveDs.cid}/${resolvedLiveDs.catalog}/${selectedMeta.schema}/${selectedMeta.name}`;
    }
    return `${selectedMeta.catalog}/${selectedMeta.schema}/${selectedMeta.name}`;
  }, [isHttp, resolvedLiveDs, selectedMeta]);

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
            displayedHits.length === 0 ? (
              <EmptyState
                icon="search-empty"
                title="没有匹配结果"
                description={
                  isHttp
                    ? `已展开目录中未找到「${search.trim()}」，请先展开目标数据源与 Schema 后检索。`
                    : `数据目录中未找到包含「${search.trim()}」的对象。`
                }
                compact
              />
            ) : (
              <div className="db-list">
                {displayedHits.map((hit) => (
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
              nodes={isHttp ? liveTree.nodes : mockModel.nodes}
              expandedIds={expanded}
              onExpandedChange={handleExpandedChange}
              selectedId={selectedTreeId}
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
                <div className="db-page__section-title">
                  {isHttp ? '本租户可用数据目录' : '常用样例表'}
                </div>
                <div className="db-explorer__cardlist">
                  {isHttp ? (
                    liveDatasources.length === 0 ? (
                      <div className="db-explorer__hint">
                        当前租户暂未分配在线数据目录，请联系管理员在控制台配置数据源。
                      </div>
                    ) : (
                      liveDatasources.map((ds) => {
                        const dsNodeId = `ds/${ds.cid}/${ds.catalog}`;
                        return (
                          <button
                            key={`${ds.cid}-${ds.catalog}`}
                            type="button"
                            className="db-explorer-card"
                            onClick={() => {
                              setExpanded((prev) => [...new Set([...prev, 'root/live', dsNodeId])]);
                              loadSchemasForDs(ds);
                            }}
                          >
                            <span className="db-explorer-card__title">
                              <Icon name="database" />
                              {ds.name}（{ds.catalog}）
                            </span>
                            <span className="db-explorer-card__meta">
                              {ds.engine} · 数据源编号 {ds.cid} · 点击在左侧展开 Schema
                            </span>
                          </button>
                        );
                      })
                    )
                  ) : (
                    MOCK_SUGGESTED_TABLES.map((fqn) => (
                      <TableCard key={fqn} fqn={fqn} onSelect={(f) => selectTable(f)} />
                    ))
                  )}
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
                      <TableCard key={fqn} fqn={fqn} onSelect={(f) => selectTable(f)} />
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
                      <TableCard key={item.refId} fqn={item.refId} onSelect={(f) => selectTable(f)} />
                    ))
                  )}
                </div>
              </section>
            </div>
          </div>
        ) : metaLoading ? (
          <div className="db-explorer__body" style={{ display: 'flex', justifyContent: 'center', padding: 48 }}>
            <Spinner size={24} label={`正在加载 ${selectedFqn} 表结构…`} />
          </div>
        ) : !selectedMeta ? (
          <div className="db-explorer__body">
            <EmptyState
              icon="warning"
              title="未找到该数据表或无访问权限"
              description={metaError || `当前目录中不存在表 ${selectedFqn}，可能已被删除或尚未授予查询权限。`}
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
                      onClick: () =>
                        expandNode(
                          isHttp && resolvedLiveDs
                            ? `ds/${resolvedLiveDs.cid}/${resolvedLiveDs.catalog}`
                            : selectedMeta.catalog,
                        ),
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
                  {selectedMeta.rowCount > 0 ? (
                    <Tag tone="neutral" icon="list-numbered">
                      {formatNumber(selectedMeta.rowCount)} 行
                    </Tag>
                  ) : null}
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
                <Button variant="primary" icon="terminal" onClick={openSelectedInEditor}>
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
                        { label: '所属数据源', value: selectedMeta.owner || '—' },
                        { label: '创建时间', value: selectedMeta.createdAt ? formatDateTime(selectedMeta.createdAt) : '—' },
                        { label: '更新时间', value: selectedMeta.updatedAt ? formatDateTime(selectedMeta.updatedAt) : '—' },
                        { label: '查询引擎', value: selectedMeta.format.toUpperCase() },
                        { label: '字段数', value: `${selectedMeta.columns.length} 列` },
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
                  {previewLoading ? (
                    <div style={{ display: 'flex', justifyContent: 'center', padding: 36 }}>
                      <Spinner size={22} label="正在按当前账号表权限读取前 50 行样例数据…" />
                    </div>
                  ) : preview ? (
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
                        当前展示前 {formatNumber(preview.rows.length)} 行样例数据（已实时校验当前账号表级只读权限）
                      </div>
                    </>
                  ) : (
                    <EmptyState
                      icon="warning"
                      title="暂无样例数据"
                      description={previewError || '未能读取该表的样例数据，请检查企业权限中心的表级授权或稍后重试。'}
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
