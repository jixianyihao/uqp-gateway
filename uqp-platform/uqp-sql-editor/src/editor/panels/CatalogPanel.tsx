import React, { useMemo, useState } from 'react';
import { IconButton, SearchInput, Tooltip, Tree, toast, type TreeNode } from '../../components';
import { Icon, type IconName } from '../../icons/Icon';
import { copyText } from '../../lib/format';
import { getCatalogTree, searchCatalog, type CatalogTreeNode, type ColumnType } from '../../mock';
import { useAppStore } from '../../store/appStore';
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
}

/** 把 mock 的 catalog 树转换成通用树节点，并把附加信息挂在节点上。 */
function toTreeNodes(nodes: CatalogTreeNode[], extras: Map<string, NodeExtras>): TreeNode[] {
  return nodes.map((node) => {
    const fqn = node.meta?.catalog && node.meta?.schema && node.meta?.table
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
  const updateTab = useAppStore((s) => s.updateTab);
  const openTablePreview = useAppStore((s) => s.openTablePreview);
  const runTab = useAppStore((s) => s.runTab);
  const navigate = useAppStore((s) => s.navigate);
  const setLeftPanel = useAppStore((s) => s.setLeftPanel);

  const [version, setVersion] = useState(0);
  const [filter, setFilter] = useState('');
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const [expanded, setExpanded] = useState<string[]>(['root/organization', 'root/shares']);

  const { nodes, extras } = useMemo(() => {
    void version;
    const map = new Map<string, NodeExtras>();
    return { nodes: toTreeNodes(getCatalogTree(), map), extras: map };
  }, [version]);

  const hits = useMemo(() => (filter.trim() ? searchCatalog(filter.trim(), 60) : []), [filter]);

  const openTable = (fqn: string) => {
    const id = openTablePreview(fqn);
    return id;
  };

  return (
    <SidePanel
      title="Catalog"
      icon="catalog"
      onClose={() => setLeftPanel(null)}
      toolbar={
        <>
          <SearchInput size="small" value={filter} onChange={setFilter} placeholder="Search tables and columns" aria-label="Search catalog" />
          <Tooltip content="Refresh catalog">
            <IconButton icon="refresh" label="Refresh catalog" size="small" onClick={() => setVersion((v) => v + 1)} />
          </Tooltip>
          <Tooltip content="Open Catalog Explorer">
            <IconButton icon="arrow-up-right" label="Open Catalog Explorer" size="small" onClick={() => navigate('catalog')} />
          </Tooltip>
        </>
      }
      footer={
        selectedId && !filter.trim() && extras.get(selectedId)?.fqn ? (
          <div className="row gap-1">
            <IconButton
              icon="play"
              label="Preview data"
              size="small"
              onClick={() => {
                const id = openTable(extras.get(selectedId)?.fqn as string);
                if (id) void runTab(id);
              }}
            />
            <IconButton
              icon="terminal"
              label="Open in SQL editor"
              size="small"
              onClick={() => openTable(extras.get(selectedId)?.fqn as string)}
            />
            <IconButton
              icon="copy"
              label="Copy table name"
              size="small"
              onClick={() => {
                const fqn = extras.get(selectedId)?.fqn as string;
                void copyText(fqn);
                toast.success('Copied', fqn);
              }}
            />
            <IconButton
              icon="arrow-up-right"
              label="Open in Catalog Explorer"
              size="small"
              onClick={() => navigate('catalog', { table: extras.get(selectedId)?.fqn as string })}
            />
            <span className="spacer" />
            <span className="muted truncate" style={{ fontSize: 12 }}>
              {extras.get(selectedId)?.fqn}
            </span>
          </div>
        ) : null
      }
    >
      {filter.trim() ? (
        hits.length === 0 ? (
          <div className="muted" style={{ padding: '12px 8px' }}>
            No objects match “{filter}”.
          </div>
        ) : (
          <div className="db-tree" role="tree" aria-label="Search results">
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
      ) : (
        <Tree
          ariaLabel="Catalog"
          nodes={nodes}
          expandedIds={expanded}
          onExpandedChange={setExpanded}
          selectedId={selectedId}
          onSelect={(node) => {
            setSelectedId(node.id);
            const info = extras.get(node.id);
            if (!info) return;
            if (info.kind === 'schema' && tab) {
              const [catalog, schema] = info.path.split('.');
              if (catalog && schema) {
                updateTab(tab.id, { catalog, schema });
                toast.info(`Default schema set to ${catalog}.${schema}`);
              }
            }
          }}
          onDoubleClick={(node) => {
            const info = extras.get(node.id);
            if (info?.fqn) openTable(info.fqn);
          }}
          renderLabel={(node) => {
            const info = extras.get(node.id);
            if (info?.kind === 'table' || info?.kind === 'view') {
              return (
                <span className="row gap-1" style={{ minWidth: 0 }}>
                  <span className="truncate">{node.label}</span>
                </span>
              );
            }
            return node.label;
          }}
        />
      )}
    </SidePanel>
  );
};
