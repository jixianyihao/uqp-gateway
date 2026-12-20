import React, { useCallback, useEffect, useMemo, useState } from 'react';
import {
  Breadcrumb,
  Button,
  DataGrid,
  Dropdown,
  EmptyState,
  IconButton,
  Input,
  Menu,
  MenuItem,
  MenuSeparator,
  SearchInput,
  Select,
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
  DatasourceEntry,
  QueryResult,
  TableMeta,
} from '../api/WorkspaceBackend';
import { catalogApi, type CatalogAnnotation } from '../api/lakehouse/catalog';
import { Icon, type IconName } from '../icons/Icon';
import { copyText, formatNumber } from '../lib/format';
import { useAppStore } from '../store/appStore';
import { warehouseIdOf } from '../store/savedQueries';
import { FilterChip } from './lakehouse/shared';
import { CatalogDetailView, SchemaDetailView } from './catalog/CatalogObjectViews';
import { TableOverviewTab } from './catalog/TableOverviewTab';
import { TableDetailsTab } from './catalog/TableDetailsTab';
import { TablePermissionsTab } from './catalog/TablePermissionsTab';
import { TableHistoryTab } from './catalog/TableHistoryTab';
import { TableLineageTab } from './catalog/TableLineageTab';
import { TableInsightsTab } from './catalog/TableInsightsTab';
import { TableQualityTab } from './catalog/TableQualityTab';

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

const MOCK_SUGGESTED_TABLES = [
  'samples.tpch.customer',
  'samples.tpch.orders',
  'samples.tpch.lineitem',
];

const VALID_TABS = new Set(['overview', 'sample', 'details', 'permissions', 'history', 'lineage', 'insights', 'quality']);

interface LiveNodeInfo {
  kind: 'root' | 'catalog' | 'schema' | 'table';
  ds?: DatasourceEntry;
  schema?: string;
  table?: string;
  fqn?: string;
}

interface TreeModel {
  nodes: TreeNode[];
  index: Map<string, CatalogTreeNode>;
}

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

const TableCard: React.FC<{ fqn: string; onSelect: (fqn: string) => void }> = ({ fqn, onSelect }) => {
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

/**
 * 完整对标 Databricks Unity Catalog 的企业数据目录工作台（Catalog Explorer）：
 * - 左侧目录树：目录 / 为你推荐双视图、聚焦模式（Focus）、全部折叠、刷新、新增数据菜单、认证与收藏过滤
 * - 三级详情视图：Catalog 详情 → Schema 详情 → Table 8 页签全量视图（概览/样例数据/详情/权限/历史/血缘/洞察/质量）
 * - 全链真实数据源：Trino Gateway + Iceberg 元表 + 企业 AuthZ + Workspace PG 治理标注/血缘/质量观测
 */
export const CatalogExplorerPage: React.FC = () => {
  const tenantId = useAppStore((s) => s.tenantId);
  const navParams = useAppStore((s) => s.navParams);
  const navTable = navParams.table;
  const setNavParam = useAppStore((s) => s.setNavParam);
  const navigate = useAppStore((s) => s.navigate);
  const addRecent = useAppStore((s) => s.addRecent);
  const favoriteTables = useAppStore((s) => s.favoriteTables);
  const toggleFavoriteTable = useAppStore((s) => s.toggleFavoriteTable);
  const recents = useAppStore((s) => s.recents);
  const openTablePreview = useAppStore((s) => s.openTablePreview);
  const newTab = useAppStore((s) => s.newTab);
  const sources = useAppStore((s) => s.datasources);
  const storeDatasources = useMemo(() => sources.filter(isSqlSource), [sources]);

  const isHttp = getWorkspaceBackend().mode === 'http';

  const [sidebarMode, setSidebarMode] = useState<'catalog' | 'foryou'>('catalog');
  const [focusScope, setFocusScope] = useState<{ ds: DatasourceEntry; schema?: string } | null>(null);
  const [onlyCertified, setOnlyCertified] = useState(false);
  const [search, setSearch] = useState('');
  const [expanded, setExpanded] = useState<string[]>([]);
  const [tab, setTab] = useState(() => (navParams.tab && VALID_TABS.has(navParams.tab) ? navParams.tab : 'overview'));
  const [treeVersion, setTreeVersion] = useState(0);
  const [previewVersion, setPreviewVersion] = useState(0);
  const [sampleLimit, setSampleLimit] = useState(50);
  const [geniePrompt, setGeniePrompt] = useState('');

  // Active non-table object selection (Catalog or Schema detail views)
  const [activeCatalogDs, setActiveCatalogDs] = useState<DatasourceEntry | null>(null);
  const [activeSchema, setActiveSchema] = useState<{ ds: DatasourceEntry; schema: string } | null>(null);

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

  // 治理标注缓存（key = `${objectKind}:${objectFqn}`）
  const [annotations, setAnnotations] = useState<Record<string, CatalogAnnotation>>({});

  const [selectedMeta, setSelectedMeta] = useState<TableMeta | undefined>(undefined);
  const [metaLoading, setMetaLoading] = useState(false);
  const [metaError, setMetaError] = useState<string | null>(null);
  const [preview, setPreview] = useState<QueryResult | null>(null);
  const [previewLoading, setPreviewLoading] = useState(false);
  const [previewError, setPreviewError] = useState<string | null>(null);

  useEffect(() => {
    if (navParams.tab && VALID_TABS.has(navParams.tab)) {
      setTab(navParams.tab);
    }
  }, [navParams.tab]);

  // 加载顶层目录与租户治理标注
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
      void catalogApi
        .listAnnotations()
        .then((list) => {
          if (cancelled) return;
          const map: Record<string, CatalogAnnotation> = {};
          for (const a of list) {
            map[`${a.objectKind}:${a.objectFqn}`] = a;
          }
          setAnnotations(map);
        })
        .catch(() => undefined);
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

  const handleAnnotationSaved = useCallback((saved: CatalogAnnotation) => {
    setAnnotations((prev) => ({ ...prev, [`${saved.objectKind}:${saved.objectFqn}`]: saved }));
  }, []);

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

  // 构造实时 HTTP 模式的目录树（支持 Focus 聚焦模式与认证过滤）
  const liveTree = useMemo(() => {
    const infoMap = new Map<string, LiveNodeInfo>();
    if (!isHttp) return { nodes: [] as TreeNode[], infoMap };
    const visibleDatasources = focusScope
      ? liveDatasources.filter((d) => d.cid === focusScope.ds.cid && d.catalog === focusScope.ds.catalog)
      : liveDatasources;

    const dsNodes: TreeNode[] = visibleDatasources.map((ds) => {
      const dsKey = `${ds.cid}:${ds.catalog}`;
      const dsNodeId = `ds/${ds.cid}/${ds.catalog}`;
      infoMap.set(dsNodeId, { kind: 'catalog', ds });
      const schemasRaw = schemasByDs[dsKey];
      const schemas =
        schemasRaw && focusScope?.schema ? schemasRaw.filter((s) => s === focusScope.schema) : schemasRaw;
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
          const tablesRaw = tablesByKey[schKey];
          const tables =
            tablesRaw && onlyCertified
              ? tablesRaw.filter((t) => annotations[`TABLE:${ds.catalog}.${sch}.${t}`]?.certification === 'CERTIFIED')
              : tablesRaw;
          const schErr = nodeErrors[schNodeId];
          let schChildren: TreeNode[];
          if (loadingNodes[schNodeId]) {
            schChildren = [{ id: `${schNodeId}/__loading`, label: '正在加载数据表…', icon: 'info' }];
          } else if (schErr) {
            schChildren = [{ id: `${schNodeId}/__err`, label: `加载失败：${schErr}`, icon: 'warning' }];
          } else if (tables === undefined) {
            schChildren = [{ id: `${schNodeId}/__lazy`, label: '点击展开加载数据表…', icon: 'info' }];
          } else if (tables.length === 0) {
            schChildren = [{ id: `${schNodeId}/__empty`, label: onlyCertified ? '暂无已认证表' : '该库下暂无可见数据表', icon: 'info' }];
          } else {
            schChildren = tables.map((tbl) => {
              const tblNodeId = `${schNodeId}/${tbl}`;
              const fqn = `${ds.catalog}.${sch}.${tbl}`;
              infoMap.set(tblNodeId, { kind: 'table', ds, schema: sch, table: tbl, fqn });
              const cert = annotations[`TABLE:${fqn}`]?.certification;
              return {
                id: tblNodeId,
                label: tbl,
                icon: 'table' as IconName,
                meta: cert === 'CERTIFIED' ? '已认证' : cert === 'DEPRECATED' ? '已废弃' : undefined,
              };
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
      label: focusScope ? `已聚焦：${focusScope.ds.catalog}${focusScope.schema ? `.${focusScope.schema}` : ''}` : '本租户可用数据目录',
      icon: 'catalog',
      children: dsNodes.length ? dsNodes : [{ id: 'root/live/__empty', label: '暂无授权数据源', icon: 'info' }],
    };
    infoMap.set('root/live', { kind: 'root' });
    return { nodes: [rootNode], infoMap };
  }, [isHttp, liveDatasources, focusScope, schemasByDs, tablesByKey, loadingNodes, nodeErrors, onlyCertified, annotations]);

  const mockModel = useMemo(() => buildTreeModel(roots), [roots]);

  useEffect(() => {
    if (isHttp) return;
    setExpanded((prev) => {
      const next = new Set(prev);
      for (const root of roots) next.add(root.id);
      return next.size === prev.length ? prev : [...next];
    });
  }, [isHttp, roots]);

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

  const selectCatalog = useCallback(
    (ds: DatasourceEntry) => {
      setNavParam('table', undefined);
      setActiveSchema(null);
      setActiveCatalogDs(ds);
      const dsNodeId = `ds/${ds.cid}/${ds.catalog}`;
      setExpanded((prev) => [...new Set([...prev, 'root/live', dsNodeId])]);
      loadSchemasForDs(ds);
    },
    [loadSchemasForDs, setNavParam],
  );

  const selectSchema = useCallback(
    (ds: DatasourceEntry, schema: string) => {
      setNavParam('table', undefined);
      setActiveCatalogDs(null);
      setActiveSchema({ ds, schema });
      const dsNodeId = `ds/${ds.cid}/${ds.catalog}`;
      const schNodeId = `${dsNodeId}/${schema}`;
      setExpanded((prev) => [...new Set([...prev, 'root/live', dsNodeId, schNodeId])]);
      loadSchemasForDs(ds);
      loadTablesForSchema(ds, schema);
    },
    [loadSchemasForDs, loadTablesForSchema, setNavParam],
  );

  const selectTable = useCallback(
    (fqn: string, ds?: DatasourceEntry) => {
      const parts = fqn.split('.');
      if (parts.length < 3) return;
      const [catalog, schema, table] = parts;
      setActiveCatalogDs(null);
      setActiveSchema(null);
      if (ds) setSelectedDs(ds);
      setNavParam('table', fqn);
      addRecent({ kind: 'table', refId: fqn, name: table, path: `${catalog}.${schema}` });
    },
    [addRecent, setNavParam],
  );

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

  const onTreeSelect = useCallback(
    (node: TreeNode) => {
      if (isHttp) {
        const info = liveTree.infoMap.get(node.id);
        if (!info) return;
        if (info.kind === 'root') {
          setNavParam('table', undefined);
          setActiveCatalogDs(null);
          setActiveSchema(null);
          return;
        }
        if (info.kind === 'table' && info.fqn && info.ds) {
          selectTable(info.fqn, info.ds);
          return;
        }
        if (info.kind === 'catalog' && info.ds) {
          selectCatalog(info.ds);
          return;
        }
        if (info.kind === 'schema' && info.ds && info.schema) {
          selectSchema(info.ds, info.schema);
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
    [isHttp, liveTree.infoMap, mockModel, selectTable, selectCatalog, selectSchema, setNavParam],
  );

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
        hits.push({ kind: 'catalog', name: `${ds.name}（${ds.catalog}）`, path: ds.catalog, catalog: ds.catalog });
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
        if (hit.kind === 'schema' && hit.schema) selectSchema(ds, hit.schema);
        else selectCatalog(ds);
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

  // 仅当用户切到「样例数据」页签（或 mock 模式）时触发真实数据预览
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
            sampleLimit,
          )
        : getWorkspaceBackend().previewTable(tenantId, selectedMeta.catalog, selectedMeta.schema, selectedMeta.name, sampleLimit);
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
  }, [isHttp, resolvedLiveDs, tenantId, selectedMeta, tab, previewVersion, sampleLimit]);

  const openSqlInEditor = useCallback(
    (sql: string, title: string, dsOverride?: DatasourceEntry | null, schemaOverride?: string) => {
      const ds = dsOverride ?? resolvedLiveDs ?? activeSchema?.ds ?? activeCatalogDs;
      if (isHttp && ds) {
        newTab({
          title,
          sql,
          savedSql: sql,
          catalog: ds.catalog,
          schema: schemaOverride ?? selectedMeta?.schema ?? activeSchema?.schema ?? '',
          warehouseId: warehouseIdOf(ds.cid, ds.catalog),
          readOnly: false,
        });
        return;
      }
      newTab({ title, sql, savedSql: sql });
    },
    [isHttp, resolvedLiveDs, activeSchema, activeCatalogDs, selectedMeta, newTab],
  );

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

  const recentTables = recents.filter((item) => item.kind === 'table');

  const selectedTreeId = useMemo(() => {
    if (selectedMeta) {
      if (isHttp && resolvedLiveDs) {
        return `ds/${resolvedLiveDs.cid}/${resolvedLiveDs.catalog}/${selectedMeta.schema}/${selectedMeta.name}`;
      }
      return `${selectedMeta.catalog}/${selectedMeta.schema}/${selectedMeta.name}`;
    }
    if (activeSchema) {
      return `ds/${activeSchema.ds.cid}/${activeSchema.ds.catalog}/${activeSchema.schema}`;
    }
    if (activeCatalogDs) {
      return `ds/${activeCatalogDs.cid}/${activeCatalogDs.catalog}`;
    }
    return null;
  }, [isHttp, resolvedLiveDs, selectedMeta, activeSchema, activeCatalogDs]);

  const tableAnnotation = selectedMeta ? annotations[`TABLE:${selectedFqn}`] ?? null : null;
  const columnAnnotations = useMemo(() => {
    const out: Record<string, CatalogAnnotation> = {};
    if (!selectedFqn) return out;
    const prefix = `COLUMN:${selectedFqn}.`;
    for (const [k, v] of Object.entries(annotations)) {
      if (k.startsWith(prefix)) {
        out[v.objectFqn] = v;
      }
    }
    return out;
  }, [annotations, selectedFqn]);

  const currentCid = resolvedLiveDs?.cid ?? activeSchema?.ds.cid ?? activeCatalogDs?.cid ?? '';
  const currentEngine = resolvedLiveDs?.engine ?? activeSchema?.ds.engine ?? activeCatalogDs?.engine ?? 'TRINO';

  return (
    <div className="db-explorer">
      {/* ---------------- 左侧目录树（Databricks Catalog Sidebar） ---------------- */}
      <div className="db-explorer__tree">
        <div className="db-cat-tree-head">
          <span className="db-cat-tree-head__title">数据目录</span>
          <div className="row gap-1">
            <IconButton
              icon="collapse"
              label="全部折叠"
              onClick={() => setExpanded(isHttp ? ['root/live'] : [])}
            />
            <IconButton icon="refresh" label="刷新目录" onClick={refresh} />
            <Dropdown
              align="end"
              trigger={(props) => <IconButton {...props} icon="plus" label="新增数据与资产" />}
            >
              <Menu>
                <MenuItem icon="upload" label="上传文件入湖" description="CSV / JSON / 对象存储建表入湖" onSelect={() => navigate('data-ingestion')} />
                <MenuItem icon="workflow" label="新建可视化数据准备" description="清洗转换与数据质量规则" onSelect={() => navigate('visual-data-prep')} />
                <MenuItem
                  icon="schema"
                  label="新建 Schema / 表 (DDL)"
                  description="打开 SQL 编辑器编写建表或变更语句"
                  onSelect={() =>
                    openSqlInEditor(
                      '-- 编写建库或建表 DDL（生产库将自动进入表变更审批）\nCREATE TABLE IF NOT EXISTS sandbox.demo_table (id BIGINT, name VARCHAR);\n',
                      '新建 DDL',
                    )
                  }
                />
                <MenuSeparator />
                <MenuItem icon="terminal" label="新建 SQL 查询" onSelect={() => navigate('sql-editor')} />
              </Menu>
            </Dropdown>
          </div>
        </div>

        <div className="db-cat-tree-switch">
          <FilterChip active={sidebarMode === 'catalog'} onClick={() => setSidebarMode('catalog')}>
            全部目录
          </FilterChip>
          <FilterChip active={sidebarMode === 'foryou'} onClick={() => setSidebarMode('foryou')}>
            为你推荐
          </FilterChip>
          {isHttp && sidebarMode === 'catalog' ? (
            <FilterChip active={onlyCertified} onClick={() => setOnlyCertified((v) => !v)}>
              已认证
            </FilterChip>
          ) : null}
        </div>

        {focusScope ? (
          <div className="db-cat-focus-bar">
            <span style={{ overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
              聚焦：{focusScope.ds.catalog}{focusScope.schema ? `.${focusScope.schema}` : ''}
            </span>
            <button
              type="button"
              style={{ border: 'none', background: 'transparent', cursor: 'pointer', color: 'var(--db-accent, #2272b4)', fontSize: 11.5 }}
              onClick={() => setFocusScope(null)}
            >
              退出
            </button>
          </div>
        ) : null}

        <div className="db-explorer__tree-search">
          <SearchInput
            value={search}
            onChange={setSearch}
            placeholder="搜索目录、库、表或字段…"
            aria-label="搜索数据目录"
          />
        </div>

        <div className="db-explorer__tree-body">
          {sidebarMode === 'foryou' ? (
            <div style={{ padding: '6px 10px' }} className="db-form-stack">
              <div>
                <div className="db-cat-aside__title" style={{ marginBottom: 6 }}>收藏的数据表（{favoriteTables.length}）</div>
                {favoriteTables.length === 0 ? (
                  <div className="db-explorer__hint">暂无收藏表，在表详情页点击星标即可固定。</div>
                ) : (
                  <div className="db-list">
                    {favoriteTables
                      .filter((f) => !search.trim() || f.toLowerCase().includes(search.trim().toLowerCase()))
                      .map((fqn) => (
                        <button key={fqn} type="button" className="db-list__item db-explorer__hit" onClick={() => selectTable(fqn)}>
                          <Icon name="star-filled" />
                          <span className="db-list__item-title">{fqn.split('.').pop()}</span>
                          <span className="db-list__item-desc">{fqn}</span>
                        </button>
                      ))}
                  </div>
                )}
              </div>
              <div style={{ marginTop: 10 }}>
                <div className="db-cat-aside__title" style={{ marginBottom: 6 }}>最近浏览（{recentTables.length}）</div>
                {recentTables.length === 0 ? (
                  <div className="db-explorer__hint">暂无最近浏览记录。</div>
                ) : (
                  <div className="db-list">
                    {recentTables
                      .filter((r) => !search.trim() || r.refId.toLowerCase().includes(search.trim().toLowerCase()))
                      .map((item) => (
                        <button key={item.refId} type="button" className="db-list__item db-explorer__hit" onClick={() => selectTable(item.refId)}>
                          <Icon name="table" />
                          <span className="db-list__item-title">{item.name}</span>
                          <span className="db-list__item-desc">{item.path}</span>
                        </button>
                      ))}
                  </div>
                )}
              </div>
            </div>
          ) : search.trim() ? (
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

      {/* ---------------- 右侧详情（总览 / Catalog 级 / Schema 级 / Table 8 页签） ---------------- */}
      <div className="db-explorer__detail">
        {!selectedFqn && activeSchema ? (
          <SchemaDetailView
            ds={activeSchema.ds}
            schema={activeSchema.schema}
            tables={tablesByKey[`${activeSchema.ds.cid}:${activeSchema.ds.catalog}:${activeSchema.schema}`]}
            loading={Boolean(loadingNodes[`ds/${activeSchema.ds.cid}/${activeSchema.ds.catalog}/${activeSchema.schema}`])}
            isHttp={isHttp}
            annotations={annotations}
            onAnnotationSaved={handleAnnotationSaved}
            onOpenCatalog={selectCatalog}
            onOpenTable={selectTable}
            onOpenSql={(sql, title) => openSqlInEditor(sql, title, activeSchema.ds, activeSchema.schema)}
            onRefresh={refresh}
          />
        ) : !selectedFqn && activeCatalogDs ? (
          <CatalogDetailView
            ds={activeCatalogDs}
            schemas={schemasByDs[`${activeCatalogDs.cid}:${activeCatalogDs.catalog}`]}
            loading={Boolean(loadingNodes[`ds/${activeCatalogDs.cid}/${activeCatalogDs.catalog}`])}
            isHttp={isHttp}
            annotations={annotations}
            onAnnotationSaved={handleAnnotationSaved}
            onOpenSchema={selectSchema}
            onOpenSql={(sql, title) => openSqlInEditor(sql, title, activeCatalogDs)}
            onRefresh={refresh}
          />
        ) : !selectedFqn ? (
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
                      liveDatasources.map((ds) => (
                        <button
                          key={`${ds.cid}-${ds.catalog}`}
                          type="button"
                          className="db-explorer-card"
                          onClick={() => selectCatalog(ds)}
                        >
                          <span className="db-explorer-card__title">
                            <Icon name="database" />
                            {ds.name}（{ds.catalog}）
                          </span>
                          <span className="db-explorer-card__meta">
                            {ds.engine} · 数据源编号 {ds.cid} · 点击查看目录详情与 Schema 清单
                          </span>
                        </button>
                      ))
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
              actions={<Button onClick={() => setNavParam('table', undefined)}>返回目录总览</Button>}
            />
          </div>
        ) : (
          <>
            <header className="db-explorer__header">
              <div className="db-explorer__heading">
                <Breadcrumb
                  items={[
                    {
                      label: '数据目录',
                      icon: 'catalog',
                      onClick: () => {
                        setNavParam('table', undefined);
                        setActiveCatalogDs(null);
                        setActiveSchema(null);
                      },
                    },
                    {
                      label: selectedMeta.catalog,
                      icon: 'database',
                      onClick: () => {
                        if (resolvedLiveDs) selectCatalog(resolvedLiveDs);
                      },
                    },
                    {
                      label: selectedMeta.schema,
                      icon: 'schema',
                      onClick: () => {
                        if (resolvedLiveDs) selectSchema(resolvedLiveDs, selectedMeta.schema);
                      },
                    },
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
                  {tableAnnotation?.certification === 'CERTIFIED' ? <Tag tone="success">已认证</Tag> : null}
                  {tableAnnotation?.certification === 'DEPRECATED' ? <Tag tone="danger">已废弃</Tag> : null}
                  {selectedMeta.rowCount > 0 ? (
                    <Tag tone="neutral" icon="list-numbered">
                      {formatNumber(selectedMeta.rowCount)} 行
                    </Tag>
                  ) : null}
                </div>
              </div>
              <div className="db-page__actions" style={{ flexWrap: 'wrap' }}>
                <IconButton
                  icon={isFavorite ? 'star-filled' : 'star'}
                  label={isFavorite ? '取消收藏' : '收藏数据表'}
                  active={isFavorite}
                  onClick={() => toggleFavoriteTable(selectedFqn)}
                />
                <IconButton
                  icon="copy"
                  label="复制完整表名"
                  onClick={async () => {
                    if (await copyText(selectedFqn)) toast.success('已复制完整表名', selectedFqn);
                  }}
                />
                <IconButton icon="refresh" label="刷新表元信息" onClick={refresh} />
                {resolvedLiveDs ? (
                  <Button
                    size="small"
                    variant="ghost"
                    onClick={() => setFocusScope({ ds: resolvedLiveDs, schema: selectedMeta.schema })}
                  >
                    聚焦此库
                  </Button>
                ) : null}
                <Dropdown
                  align="end"
                  trigger={(props) => (
                    <Button {...props} icon="more-horizontal">
                      操作
                    </Button>
                  )}
                >
                  <Menu>
                    <MenuItem icon="code" label="查看建表语句 (DDL)" onSelect={() => setTab('details')} />
                    <MenuItem icon="shield" label="查看 / 申请表权限" onSelect={() => setTab('permissions')} />
                    <MenuItem icon="history" label="查看快照与变更历史" onSelect={() => setTab('history')} />
                    <MenuSeparator />
                    <MenuItem
                      icon="edit"
                      label="发起表变更 (DDL 审批)"
                      description="沙箱库直通，生产库走审批门禁"
                      onSelect={() =>
                        openSqlInEditor(
                          `-- 对表 ${selectedFqn} 发起结构变更（如添加字段/修改注释，生产库需经过审批）\nALTER TABLE ${selectedFqn} ADD COLUMN IF NOT EXISTS remark VARCHAR;\n`,
                          `表变更 · ${selectedMeta.name}`,
                        )
                      }
                    />
                    <MenuItem icon="check-circle" label="配置数据质量规则" onSelect={() => navigate('visual-data-prep')} />
                  </Menu>
                </Dropdown>
                <Dropdown
                  align="end"
                  trigger={(props) => (
                    <Button {...props} variant="primary" icon="plus" iconRight="chevron-down">
                      创建
                    </Button>
                  )}
                >
                  <Menu>
                    <MenuItem icon="terminal" label="SQL 查询" description="在编辑器中查询该表" onSelect={openSelectedInEditor} />
                    <MenuItem icon="notebook" label="交互式笔记本" description="创建关联笔记本进行分析" onSelect={() => navigate('notebooks', { filter: 'create' })} />
                    <MenuItem icon="dashboard" label="BI 仪表板" description="基于该表创建可视化看板" onSelect={() => navigate('dashboards', { filter: 'create' })} />
                    <MenuItem icon="sparkles" label="问数空间 (Genie)" description="用自然语言向该表提问" onSelect={() => navigate('genie-agents')} />
                    <MenuSeparator />
                    <MenuItem icon="bell" label="SQL 监控告警" description="监控表行数或指标异常" onSelect={() => navigate('alerts', { filter: 'create' })} />
                    <MenuItem icon="workflow" label="可视化数据准备流" description="清洗加工并产出下游表" onSelect={() => navigate('visual-data-prep')} />
                  </Menu>
                </Dropdown>
              </div>
            </header>

            <div className="db-explorer__tabs">
              <Tabs
                tabs={[
                  { id: 'overview', label: '概览', badge: selectedMeta.columns.length },
                  { id: 'sample', label: '样例数据' },
                  { id: 'details', label: '详情' },
                  { id: 'permissions', label: '权限' },
                  { id: 'history', label: '历史' },
                  { id: 'lineage', label: '血缘' },
                  { id: 'insights', label: '洞察' },
                  { id: 'quality', label: '质量' },
                ]}
                value={tab}
                onChange={(next) => {
                  setTab(next);
                  setNavParam('tab', next);
                }}
                ariaLabel="数据表详情页签"
              />
            </div>

            <div className="db-explorer__body">
              {tab === 'overview' ? (
                <TableOverviewTab
                  cid={currentCid}
                  engine={currentEngine}
                  isHttp={isHttp}
                  meta={selectedMeta}
                  tableAnnotation={tableAnnotation}
                  columnAnnotations={columnAnnotations}
                  onAnnotationSaved={handleAnnotationSaved}
                />
              ) : null}

              {tab === 'sample' ? (
                <section className="db-explorer__section" style={{ marginTop: 0 }}>
                  <div className="lh-card" style={{ padding: 12, marginBottom: 12 }}>
                    <div className="row gap-2" style={{ flexWrap: 'wrap' }}>
                      <div style={{ flex: 1, minWidth: 220 }}>
                        <Input
                          value={geniePrompt}
                          placeholder={`对 ${selectedMeta.name} 的样例数据用自然语言提问，例如：按维度统计前 10 名…`}
                          onChange={(e) => setGeniePrompt(e.target.value)}
                          onKeyDown={(e) => {
                            if (e.key === 'Enter' && geniePrompt.trim()) {
                              navigate('genie-agents');
                            }
                          }}
                        />
                      </div>
                      <Button
                        size="small"
                        variant="primary"
                        icon="sparkles"
                        onClick={() => navigate('genie-agents')}
                      >
                        在问数空间提问
                      </Button>
                      <div style={{ width: 120 }}>
                        <Select
                          aria-label="预览行数"
                          value={String(sampleLimit)}
                          options={[
                            { value: '50', label: '前 50 行' },
                            { value: '100', label: '前 100 行' },
                            { value: '200', label: '前 200 行' },
                          ]}
                          onChange={(v) => setSampleLimit(Number(v))}
                        />
                      </div>
                      <Button size="small" icon="terminal" onClick={openSelectedInEditor}>
                        编辑器打开
                      </Button>
                    </div>
                  </div>
                  {previewLoading ? (
                    <div style={{ display: 'flex', justifyContent: 'center', padding: 36 }}>
                      <Spinner size={22} label={`正在按当前账号表权限读取前 ${sampleLimit} 行样例数据…`} />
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

              {tab === 'details' ? (
                <TableDetailsTab
                  cid={currentCid}
                  engine={currentEngine}
                  catalog={selectedMeta.catalog}
                  schema={selectedMeta.schema}
                  table={selectedMeta.name}
                  isHttp={isHttp}
                  onOpenSql={(sql, title) => openSqlInEditor(sql, title)}
                />
              ) : null}

              {tab === 'permissions' ? (
                <TablePermissionsTab
                  cid={currentCid}
                  engine={currentEngine}
                  catalog={selectedMeta.catalog}
                  schema={selectedMeta.schema}
                  table={selectedMeta.name}
                  isHttp={isHttp}
                />
              ) : null}

              {tab === 'history' ? (
                <TableHistoryTab
                  cid={currentCid}
                  engine={currentEngine}
                  catalog={selectedMeta.catalog}
                  schema={selectedMeta.schema}
                  table={selectedMeta.name}
                  isHttp={isHttp}
                  onOpenSql={(sql, title) => openSqlInEditor(sql, title)}
                />
              ) : null}

              {tab === 'lineage' ? (
                <TableLineageTab
                  cid={currentCid}
                  catalog={selectedMeta.catalog}
                  schema={selectedMeta.schema}
                  table={selectedMeta.name}
                  isHttp={isHttp}
                  onSelectTable={(fqn) => selectTable(fqn)}
                />
              ) : null}

              {tab === 'insights' ? (
                <TableInsightsTab
                  cid={currentCid}
                  catalog={selectedMeta.catalog}
                  schema={selectedMeta.schema}
                  table={selectedMeta.name}
                  isHttp={isHttp}
                  onSelectTable={(fqn) => selectTable(fqn)}
                  onOpenSql={(sql, title) => openSqlInEditor(sql, title)}
                />
              ) : null}

              {tab === 'quality' ? (
                <TableQualityTab
                  cid={currentCid}
                  catalog={selectedMeta.catalog}
                  schema={selectedMeta.schema}
                  table={selectedMeta.name}
                  isHttp={isHttp}
                />
              ) : null}
            </div>
          </>
        )}
      </div>
    </div>
  );
};
