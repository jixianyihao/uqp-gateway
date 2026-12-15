import React, { useCallback, useEffect, useMemo, useState } from 'react';
import { getWorkspaceBackend } from '../../api/backend';
import { isSqlSource } from '../../api/WorkspaceBackend';
import { httpWorkspaceBackend } from '../../api/httpBackend';
import type { CatalogSearchHit, CatalogTreeNode, ColumnMeta, ColumnType, DatasourceEntry } from '../../api/WorkspaceBackend';
import { IconButton, SearchInput, Spinner, Tooltip, Tree, toast, type TreeNode } from '../../components';
import { Icon, type IconName } from '../../icons/Icon';
import { copyText } from '../../lib/format';
import { useAppStore } from '../../store/appStore';
import { warehouseIdOf } from '../../store/savedQueries';
import type { EditorTab } from '../../store/types';
import { SidePanel } from './SidePanel';

const COLUMN_ICON: Record<ColumnType, IconName> = {
  string: 'text-type',
  int: 'hash',
  bigint: 'hash',
  double: 'hash',
  decimal: 'hash',
  boolean: 'boolean',
  date: 'calendar',
  timestamp: 'clock',
  binary: 'code',
  array: 'code',
  map: 'code',
  struct: 'code',
  null: 'circle',
  interval: 'clock',
};

const KIND_ICON: Record<string, IconName> = {
  root: 'users',
  catalog: 'catalog',
  schema: 'schema',
  tableGroup: 'table',
  table: 'table',
  view: 'view',
  column: 'column',
  empty: 'circle',
};

interface NodeExtras {
  kind: CatalogTreeNode['kind'];
  path: string;
  fqn?: string;
  ds?: DatasourceEntry;
  schema?: string;
  table?: string;
}

function toTreeNodes(nodes: CatalogTreeNode[], extras: Map<string, NodeExtras>): TreeNode[] {
  return nodes.map((node) => {
    const fqn =
      node.meta?.catalog && node.meta?.schema && node.meta?.table
        ? `${node.meta.catalog}.${node.meta.schema}.${node.meta.table}`
        : undefined;
    extras.set(node.id, { kind: node.kind, path: node.path, fqn });
    const icon =
      node.kind === 'root'
        ? node.path === 'shares'
          ? 'share'
          : 'users'
        : node.kind === 'column'
          ? COLUMN_ICON[node.meta?.type ?? 'string']
          : node.kind === 'tableGroup'
            ? undefined
            : KIND_ICON[node.kind];
    return {
      id: node.id,
      label: node.label,
      icon,
      meta: node.kind === 'column' ? node.meta?.type : undefined,
      disabled: node.kind === 'empty',
      children: node.children ? toTreeNodes(node.children, extras) : undefined,
    };
  });
}

export const CatalogPanel: React.FC<{ tab: EditorTab | null }> = ({ tab }) => {
  const tenantId = useAppStore((s) => s.tenantId);
  const datasources = useAppStore((s) => s.datasources);
  const updateTab = useAppStore((s) => s.updateTab);
  const newTab = useAppStore((s) => s.newTab);
  const openTablePreview = useAppStore((s) => s.openTablePreview);
  const runTab = useAppStore((s) => s.runTab);
  const navigate = useAppStore((s) => s.navigate);
  const setLeftPanel = useAppStore((s) => s.setLeftPanel);
  const isHttp = getWorkspaceBackend().mode === 'http';

  const [version, setVersion] = useState(0);
  const [filter, setFilter] = useState('');
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const [expanded, setExpanded] = useState<string[]>(['root/organization', 'root/shares']);

  // Mock 模式整树状态
  const [rawTree, setRawTree] = useState<CatalogTreeNode[]>([]);
  const [treeLoading, setTreeLoading] = useState(!isHttp);
  const [treeError, setTreeError] = useState<string | null>(null);
  const [hits, setHits] = useState<CatalogSearchHit[]>([]);
  const [searching, setSearching] = useState(false);

  // 生产 HTTP 模式按需懒加载状态：datasource -> schemas -> tables -> columns
  const [schemasByDs, setSchemasByDs] = useState<Record<string, string[]>>({});
  const [tablesByKey, setTablesByKey] = useState<Record<string, string[]>>({});
  const [colsByKey, setColsByKey] = useState<Record<string, ColumnMeta[]>>({});
  const [loadingNodes, setLoadingNodes] = useState<Record<string, boolean>>({});
  const [nodeErrors, setNodeErrors] = useState<Record<string, string>>({});

  useEffect(() => {
    if (isHttp) {
      setTreeLoading(false);
      return;
    }
    let cancelled = false;
    setTreeLoading(true);
    setTreeError(null);
    getWorkspaceBackend()
      .getCatalogTree(tenantId)
      .then((tree) => {
        if (!cancelled) {
          setRawTree(tree);
          setTreeLoading(false);
        }
      })
      .catch((err: unknown) => {
        if (!cancelled) {
          setTreeError(err instanceof Error ? err.message : '加载数据目录失败');
          setTreeLoading(false);
        }
      });
    return () => {
      cancelled = true;
    };
  }, [isHttp, tenantId, version]);

  useEffect(() => {
    const trimmed = filter.trim();
    if (!trimmed) {
      setHits([]);
      setSearching(false);
      return;
    }
    let cancelled = false;
    setSearching(true);
    getWorkspaceBackend()
      .searchCatalog(tenantId, trimmed, 60)
      .then((result) => {
        if (!cancelled) {
          setHits(result);
          setSearching(false);
        }
      })
      .catch(() => {
        if (!cancelled) {
          setHits([]);
          setSearching(false);
        }
      });
    return () => {
      cancelled = true;
    };
  }, [tenantId, filter]);

  const { nodes, extras } = useMemo(() => {
    const map = new Map<string, NodeExtras>();
    if (!isHttp) {
      return { nodes: toTreeNodes(rawTree, map), extras: map };
    }
    const dsNodes: TreeNode[] = datasources.filter(isSqlSource).map((ds) => {
      const dsKey = `ds:${ds.cid}:${ds.catalog}`;
      map.set(dsKey, { kind: 'catalog', path: ds.catalog, ds });
      const schemas = schemasByDs[dsKey];
      const err = nodeErrors[dsKey];
      const loading = loadingNodes[dsKey];

      let children: TreeNode[];
      if (loading) {
        children = [{ id: `${dsKey}:loading`, label: '正在加载库…', icon: 'circle', disabled: true }];
      } else if (err) {
        children = [{ id: `${dsKey}:err`, label: `加载失败：${err}`, icon: 'warning', disabled: true }];
      } else if (!schemas) {
        children = [{ id: `${dsKey}:lazy`, label: '点击展开加载 Schema…', icon: 'circle', disabled: true }];
      } else if (schemas.length === 0) {
        children = [{ id: `${dsKey}:empty`, label: '暂无可见数据库', icon: 'circle', disabled: true }];
      } else {
        children = schemas.map((sch) => {
          const schKey = `sch:${ds.cid}:${ds.catalog}:${sch}`;
          map.set(schKey, { kind: 'schema', path: `${ds.catalog}.${sch}`, ds, schema: sch });
          const tables = tablesByKey[schKey];
          const sErr = nodeErrors[schKey];
          const sLoad = loadingNodes[schKey];

          let tChildren: TreeNode[];
          if (sLoad) {
            tChildren = [{ id: `${schKey}:loading`, label: '正在加载数据表…', icon: 'circle', disabled: true }];
          } else if (sErr) {
            tChildren = [{ id: `${schKey}:err`, label: `加载失败：${sErr}`, icon: 'warning', disabled: true }];
          } else if (!tables) {
            tChildren = [{ id: `${schKey}:lazy`, label: '点击展开加载表…', icon: 'circle', disabled: true }];
          } else if (tables.length === 0) {
            tChildren = [{ id: `${schKey}:empty`, label: '暂无数据表', icon: 'circle', disabled: true }];
          } else {
            tChildren = tables.map((tbl) => {
              const tblKey = `tbl:${ds.cid}:${ds.catalog}:${sch}:${tbl}`;
              const fqn = ds.engine === 'TRINO' ? `${ds.catalog}.${sch}.${tbl}` : `${sch}.${tbl}`;
              map.set(tblKey, { kind: 'table', path: fqn, fqn, ds, schema: sch, table: tbl });
              const cols = colsByKey[tblKey];
              const cErr = nodeErrors[tblKey];
              const cLoad = loadingNodes[tblKey];

              let cChildren: TreeNode[];
              if (cLoad) {
                cChildren = [{ id: `${tblKey}:loading`, label: '正在读取字段…', icon: 'circle', disabled: true }];
              } else if (cErr) {
                cChildren = [{ id: `${tblKey}:err`, label: cErr, icon: 'shield', disabled: true }];
              } else if (!cols) {
                cChildren = [{ id: `${tblKey}:lazy`, label: '展开查看字段结构…', icon: 'circle', disabled: true }];
              } else if (cols.length === 0) {
                cChildren = [{ id: `${tblKey}:empty`, label: '无字段信息', icon: 'circle', disabled: true }];
              } else {
                cChildren = cols.map((col) => {
                  const colId = `col:${tblKey}:${col.name}`;
                  map.set(colId, { kind: 'column', path: `${fqn}.${col.name}`, ds, schema: sch, table: tbl });
                  return {
                    id: colId,
                    label: col.name,
                    icon: COLUMN_ICON[col.type] ?? 'column',
                    meta: col.type,
                  };
                });
              }
              return { id: tblKey, label: tbl, icon: 'table' as IconName, children: cChildren };
            });
          }
          return { id: schKey, label: sch, icon: 'schema' as IconName, children: tChildren };
        });
      }

      return {
        id: dsKey,
        label: `${ds.name} (${ds.catalog})`,
        icon: 'catalog' as IconName,
        meta: ds.engine,
        children,
      };
    });

    const rootNode: TreeNode = {
      id: 'root/organization',
      label: `本租户数据源 (${dsNodes.length})`,
      icon: 'database',
      children: dsNodes.length > 0 ? dsNodes : [{ id: 'root/empty', label: '暂无可用数据源', disabled: true }],
    };
    return { nodes: [rootNode], extras: map };
  }, [isHttp, rawTree, datasources, schemasByDs, tablesByKey, colsByKey, loadingNodes, nodeErrors]);

  const handleExpandedChange = useCallback(
    (nextExpanded: string[]) => {
      const added = nextExpanded.filter((id) => !expanded.includes(id));
      setExpanded(nextExpanded);
      if (!isHttp) return;

      for (const nodeId of added) {
        const info = extras.get(nodeId);
        if (!info?.ds) continue;
        const { ds } = info;
        if (info.kind === 'catalog' && !schemasByDs[nodeId] && !loadingNodes[nodeId]) {
          setLoadingNodes((m) => ({ ...m, [nodeId]: true }));
          setNodeErrors((m) => {
            const copy = { ...m };
            delete copy[nodeId];
            return copy;
          });
          void httpWorkspaceBackend
            .listSchemas(ds.cid, ds.engine, ds.catalog)
            .then((list) => setSchemasByDs((m) => ({ ...m, [nodeId]: list })))
            .catch((err: unknown) =>
              setNodeErrors((m) => ({ ...m, [nodeId]: err instanceof Error ? err.message : '读取 Schema 失败' })),
            )
            .finally(() => setLoadingNodes((m) => ({ ...m, [nodeId]: false })));
        } else if (info.kind === 'schema' && info.schema && !tablesByKey[nodeId] && !loadingNodes[nodeId]) {
          setLoadingNodes((m) => ({ ...m, [nodeId]: true }));
          void httpWorkspaceBackend
            .listTables(ds.cid, ds.engine, ds.catalog, info.schema)
            .then((list) => setTablesByKey((m) => ({ ...m, [nodeId]: list })))
            .catch((err: unknown) =>
              setNodeErrors((m) => ({ ...m, [nodeId]: err instanceof Error ? err.message : '读取数据表失败' })),
            )
            .finally(() => setLoadingNodes((m) => ({ ...m, [nodeId]: false })));
        } else if (info.kind === 'table' && info.schema && info.table && !colsByKey[nodeId] && !loadingNodes[nodeId]) {
          setLoadingNodes((m) => ({ ...m, [nodeId]: true }));
          void httpWorkspaceBackend
            .listColumns(ds.cid, ds.engine, ds.catalog, info.schema, info.table)
            .then((list) => setColsByKey((m) => ({ ...m, [nodeId]: list })))
            .catch((err: unknown) =>
              setNodeErrors((m) => ({ ...m, [nodeId]: err instanceof Error ? err.message : '读取字段失败' })),
            )
            .finally(() => setLoadingNodes((m) => ({ ...m, [nodeId]: false })));
        }
      }
    },
    [expanded, isHttp, extras, schemasByDs, tablesByKey, colsByKey, loadingNodes],
  );

  const openTableInEditor = (info: NodeExtras) => {
    if (isHttp && info.ds && info.schema && info.table) {
      const fqn = info.ds.engine === 'TRINO' ? `${info.ds.catalog}.${info.schema}.${info.table}` : `${info.schema}.${info.table}`;
      const sql = `-- 预览数据表 ${fqn}（cid=${info.ds.cid} · ${info.ds.engine}）\nSELECT *\nFROM ${fqn}\nLIMIT 100;\n`;
      return newTab({
        title: info.table,
        sql,
        savedSql: sql,
        catalog: info.ds.catalog,
        schema: info.schema,
        warehouseId: warehouseIdOf(info.ds.cid, info.ds.catalog),
        readOnly: true,
      });
    }
    if (info.fqn) return openTablePreview(info.fqn);
    return null;
  };

  const selectedInfo = selectedId ? extras.get(selectedId) : undefined;

  return (
    <SidePanel
      title="数据目录"
      icon="catalog"
      onClose={() => setLeftPanel(null)}
      toolbar={
        <>
          <SearchInput size="small" value={filter} onChange={setFilter} placeholder="搜索数据源与数据表" aria-label="搜索数据目录" />
          <Tooltip content="刷新目录">
            <IconButton
              icon="refresh"
              label="刷新目录"
              size="small"
              onClick={() => {
                setSchemasByDs({});
                setTablesByKey({});
                setColsByKey({});
                setNodeErrors({});
                setVersion((v) => v + 1);
              }}
            />
          </Tooltip>
          <Tooltip content="打开完整数据目录">
            <IconButton icon="arrow-up-right" label="打开完整数据目录" size="small" onClick={() => navigate('catalog')} />
          </Tooltip>
        </>
      }
      footer={
        selectedInfo?.fqn && !filter.trim() ? (
          <div className="row gap-1">
            <IconButton
              icon="play"
              label="预览表数据"
              size="small"
              onClick={() => {
                const id = openTableInEditor(selectedInfo);
                if (id) void runTab(id);
              }}
            />
            <IconButton
              icon="terminal"
              label="在 SQL 编辑器中打开"
              size="small"
              onClick={() => openTableInEditor(selectedInfo)}
            />
            <IconButton
              icon="copy"
              label="复制表名"
              size="small"
              onClick={() => {
                void copyText(selectedInfo.fqn!);
                toast.success('已复制表名', selectedInfo.fqn);
              }}
            />
            <span className="spacer" />
            <span className="muted truncate" style={{ fontSize: 12 }}>
              {selectedInfo.fqn}
            </span>
          </div>
        ) : null
      }
    >
      {filter.trim() ? (
        searching ? (
          <div className="muted row gap-2" style={{ padding: '12px 8px' }}>
            <Spinner size={14} /> 正在检索目录…
          </div>
        ) : hits.length === 0 ? (
          <div className="muted" style={{ padding: '12px 8px' }}>
            未找到匹配「{filter}」的数据源或表。
          </div>
        ) : (
          <div className="db-tree" role="tree" aria-label="目录搜索结果">
            {hits.map((hit) => {
              const fqn = hit.table ? `${hit.catalog}.${hit.schema}.${hit.table}` : undefined;
              const id = `${hit.kind}:${hit.path}`;
              return (
                <div
                  key={id}
                  role="treeitem"
                  tabIndex={0}
                  aria-selected={selectedId === id}
                  className={`db-tree__row${selectedId === id ? ' db-tree__row--selected' : ''}`}
                  onClick={() => {
                    setSelectedId(id);
                    if (fqn) navigate('catalog', { table: fqn });
                  }}
                  onKeyDown={(e) => {
                    if (e.key === 'Enter' && fqn) navigate('catalog', { table: fqn });
                  }}
                >
                  <span className="db-tree__toggle db-tree__toggle--leaf" />
                  <span className="db-tree__icon">
                    <Icon name={hit.kind === 'column' ? COLUMN_ICON[hit.type ?? 'string'] : KIND_ICON[hit.kind] ?? 'table'} />
                  </span>
                  <span className="db-tree__label">{hit.name}</span>
                  <span className="db-tree__meta">{hit.path}</span>
                </div>
              );
            })}
          </div>
        )
      ) : treeLoading ? (
        <div className="muted row gap-2" style={{ padding: '16px 8px' }}>
          <Spinner size={14} /> 正在加载数据目录…
        </div>
      ) : treeError ? (
        <div style={{ padding: '12px 8px', color: 'var(--db-danger)', fontSize: 12 }}>
          目录加载失败：{treeError}
        </div>
      ) : (
        <Tree
          ariaLabel="数据目录"
          nodes={nodes}
          expandedIds={expanded}
          onExpandedChange={handleExpandedChange}
          selectedId={selectedId}
          onSelect={(node) => {
            setSelectedId(node.id);
            const info = extras.get(node.id);
            if (!info) return;
            if (info.kind === 'schema' && tab) {
              if (isHttp && info.ds && info.schema) {
                updateTab(tab.id, { warehouseId: warehouseIdOf(info.ds.cid, info.ds.catalog), catalog: info.ds.catalog, schema: info.schema });
                toast.info(`已切换默认库为 ${info.ds.catalog}.${info.schema}`);
              } else {
                const [catalog, schema] = info.path.split('.');
                if (catalog && schema) {
                  updateTab(tab.id, { catalog, schema });
                  toast.info(`已切换默认库为 ${catalog}.${schema}`);
                }
              }
            }
          }}
          onDoubleClick={(node) => {
            const info = extras.get(node.id);
            if (info?.fqn) openTableInEditor(info);
          }}
        />
      )}
    </SidePanel>
  );
};
