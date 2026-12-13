import React, { useMemo } from 'react';
import { useCatalogs } from '../api/backend';
import { toast } from '../components';
import { getNavGroups } from '../layout/nav';
import { useAppStore } from '../store/appStore';
import { PaletteOverlay, type PaletteItem } from './PaletteOverlay';

const HIT_ICON = {
  catalog: 'catalog',
  schema: 'schema',
  table: 'table',
  view: 'view',
  column: 'column',
} as const;

const STATUS_CN: Record<string, string> = {
  running: '运行中',
  starting: '启动中',
  stopping: '停止中',
  stopped: '已停止',
};

/** 全局搜索（Ctrl+P）：数据表、已保存查询、工作区文件、数据源引擎、最近访问与页面。 */
export const GlobalSearch: React.FC = () => {
  const open = useAppStore((s) => s.globalSearchOpen);
  const setOpen = useAppStore((s) => s.setGlobalSearchOpen);
  const queries = useAppStore((s) => s.queries);
  const files = useAppStore((s) => s.files);
  const warehouses = useAppStore((s) => s.warehouses);
  const recents = useAppStore((s) => s.recents);
  const tenantId = useAppStore((s) => s.tenantId);
  const userRole = useAppStore((s) => s.userRole);
  const capabilities = useAppStore((s) => s.capabilities);
  const { catalogs } = useCatalogs(tenantId);

  const items = useMemo<PaletteItem[]>(() => {
    const state = useAppStore.getState();

    const recentItems: PaletteItem[] = recents.slice(0, 8).map((recent) => ({
      id: `recent-${recent.id}`,
      group: '最近访问',
      title: recent.name,
      subtitle: recent.path,
      icon: recent.kind === 'query' ? 'file-code' : recent.kind === 'table' ? 'table' : recent.kind === 'notebook' ? 'notebook' : 'dashboard',
      onSelect: () => {
        if (recent.kind === 'query') state.openQueryInTab(recent.refId);
        else if (recent.kind === 'table') state.navigate('catalog', { table: recent.refId });
        else toast.info(recent.name, '该类型资产将在后续阶段开放查看。');
      },
    }));

    const catalogItems: PaletteItem[] = catalogs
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
        group: '数据表',
        title: entry.name,
        subtitle: entry.namespace,
        icon: HIT_ICON[entry.kind],
        keywords: `${entry.fqn} ${entry.comment ?? ''}`,
        onSelect: () => state.navigate('catalog', { table: entry.fqn }),
      }));

    const queryItems: PaletteItem[] = queries.map((query) => ({
      id: `query-${query.id}`,
      group: '已保存查询',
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
        group: '工作区文件',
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
      group: '数据源与引擎',
      title: `[${warehouse.engine}] ${warehouse.name}`,
      subtitle: `cid=${warehouse.cid} · ${STATUS_CN[warehouse.status] ?? warehouse.status}`,
      icon: 'server',
      keywords: `${warehouse.description} ${warehouse.engine} cid=${warehouse.cid}`,
      onSelect: () => state.navigate('sql-warehouses'),
    }));

    const pageItems: PaletteItem[] = getNavGroups(userRole, capabilities).flatMap((group) =>
      group.items
        .filter((item) => item.id !== 'new')
        .map((item) => ({
          id: `page-${item.id}`,
          group: '功能页面',
          title: item.label,
          subtitle: group.label ?? undefined,
          icon: item.icon,
          onSelect: () => state.navigate(item.id),
        })),
    );

    return [...recentItems, ...catalogItems, ...queryItems, ...fileItems, ...warehouseItems, ...pageItems];
  }, [catalogs, queries, files, warehouses, recents, userRole, capabilities]);

  return (
    <PaletteOverlay
      open={open}
      onClose={() => setOpen(false)}
      placeholder="搜索数据表、查询、文件与功能页面…"
      items={items}
      emptyText="没有找到匹配项"
    />
  );
};
