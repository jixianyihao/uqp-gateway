import React, { useMemo } from 'react';
import { toast } from '../components';
import { NAV_GROUPS } from '../layout/nav';
import { getCatalogs } from '../mock';
import { useAppStore } from '../store/appStore';
import { PaletteOverlay, type PaletteItem } from './PaletteOverlay';

const HIT_ICON = {
  catalog: 'catalog',
  schema: 'schema',
  table: 'table',
  view: 'view',
  column: 'column',
} as const;

/** 全局搜索（Ctrl+P）：catalog 对象、已保存查询、工作区文件、仓库、最近访问、页面。 */
export const GlobalSearch: React.FC = () => {
  const open = useAppStore((s) => s.globalSearchOpen);
  const setOpen = useAppStore((s) => s.setGlobalSearchOpen);
  const queries = useAppStore((s) => s.queries);
  const files = useAppStore((s) => s.files);
  const warehouses = useAppStore((s) => s.warehouses);
  const recents = useAppStore((s) => s.recents);

  const items = useMemo<PaletteItem[]>(() => {
    const state = useAppStore.getState();

    const recentItems: PaletteItem[] = recents.slice(0, 8).map((recent) => ({
      id: `recent-${recent.id}`,
      group: 'Recent',
      title: recent.name,
      subtitle: recent.path,
      icon: recent.kind === 'query' ? 'file-code' : recent.kind === 'table' ? 'table' : recent.kind === 'notebook' ? 'notebook' : 'dashboard',
      onSelect: () => {
        if (recent.kind === 'query') state.openQueryInTab(recent.refId);
        else if (recent.kind === 'table') state.navigate('catalog', { table: recent.refId });
        else toast.info(recent.name, 'Notebooks and dashboards are not part of this mock.');
      },
    }));

    const catalogItems: PaletteItem[] = getCatalogs()
      .flatMap((catalog) =>
        catalog.schemas.flatMap((schema) =>
          schema.tables.map((table) => ({
            fqn: `${catalog.name}.${schema.name}.${table.name}`,
            name: table.name,
            namespace: `${catalog.name}.${schema.name}`,
            kind: table.kind,
            comment: table.comment,
          })),
        ),
      )
      .slice(0, 14)
      .map((entry) => ({
        id: `cat-${entry.fqn}`,
        group: 'Tables',
        title: entry.name,
        subtitle: entry.namespace,
        icon: HIT_ICON[entry.kind],
        keywords: `${entry.fqn} ${entry.comment ?? ''}`,
        onSelect: () => state.navigate('catalog', { table: entry.fqn }),
      }));

    const queryItems: PaletteItem[] = queries.map((query) => ({
      id: `query-${query.id}`,
      group: 'Queries',
      title: query.name,
      subtitle: query.owner,
      icon: 'file-code',
      keywords: query.description,
      onSelect: () => state.openQueryInTab(query.id),
    }));

    const fileItems: PaletteItem[] = files
      .filter((file) => file.type !== 'folder')
      .map((file) => ({
        id: `file-${file.id}`,
        group: 'Workspace files',
        title: file.name,
        subtitle: file.path,
        icon: file.type === 'query' ? 'file-code' : file.type === 'notebook' ? 'notebook' : file.type === 'dashboard' ? 'dashboard' : 'file',
        keywords: file.owner,
        onSelect: () => {
          if (file.type === 'query' && file.queryId) state.openQueryInTab(file.queryId);
          else state.navigate('workspace', { folder: file.parentId ?? undefined });
        },
      }));

    const warehouseItems: PaletteItem[] = warehouses.map((warehouse) => ({
      id: `warehouse-${warehouse.id}`,
      group: 'SQL warehouses',
      title: warehouse.name,
      subtitle: warehouse.status,
      icon: 'server',
      keywords: warehouse.description,
      onSelect: () => state.navigate('sql-warehouses'),
    }));

    const pageItems: PaletteItem[] = NAV_GROUPS.flatMap((group) =>
      group.items
        .filter((item) => item.id !== 'new')
        .map((item) => ({
          id: `page-${item.id}`,
          group: 'Pages',
          title: item.label,
          subtitle: group.label ?? undefined,
          icon: item.icon,
          onSelect: () => state.navigate(item.id),
        })),
    );

    return [...recentItems, ...catalogItems, ...queryItems, ...fileItems, ...warehouseItems, ...pageItems];
  }, [queries, files, warehouses, recents]);

  return (
    <PaletteOverlay
      open={open}
      onClose={() => setOpen(false)}
      placeholder="Search tables, queries, files and pages"
      items={items}
      emptyText="No matches"
    />
  );
};
