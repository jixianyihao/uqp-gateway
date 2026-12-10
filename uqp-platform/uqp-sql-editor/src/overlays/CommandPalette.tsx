import React, { useMemo } from 'react';
import { toast } from '../components';
import { NAV_GROUPS } from '../layout/nav';
import { useAppStore } from '../store/appStore';
import { PaletteOverlay, type PaletteItem } from './PaletteOverlay';

/** 命令面板（Ctrl+Shift+P）：编辑器动作、面板开关、导航、仓库、已保存查询。 */
export const CommandPalette: React.FC = () => {
  const open = useAppStore((s) => s.commandPaletteOpen);
  const setOpen = useAppStore((s) => s.setCommandPaletteOpen);
  const queries = useAppStore((s) => s.queries);
  const warehouses = useAppStore((s) => s.warehouses);
  const tabs = useAppStore((s) => s.tabs);
  const activeTabId = useAppStore((s) => s.activeTabId);
  const splitTabId = useAppStore((s) => s.splitTabId);
  const topNavHidden = useAppStore((s) => s.topNavHidden);

  const items = useMemo<PaletteItem[]>(() => {
    const state = useAppStore.getState();
    const activeTab = state.tabs.find((item) => item.id === state.activeTabId);
    const running = activeTab?.run.phase === 'running' || activeTab?.run.phase === 'starting-warehouse';
    const withTab = (run: (tabId: string) => void): (() => void) => () => {
      if (state.activeTabId) run(state.activeTabId);
      else toast.info('No query open', 'Create a query first.');
    };

    const editor: PaletteItem[] = [
      {
        id: 'run',
        group: 'Editor',
        title: 'Run query',
        icon: 'play',
        shortcut: 'Ctrl+Enter',
        keywords: 'execute',
        onSelect: withTab((id) => void state.runTab(id)),
      },
      {
        id: 'cancel',
        group: 'Editor',
        title: 'Cancel running query',
        icon: 'stop',
        keywords: 'stop abort',
        onSelect: withTab((id) => state.cancelRun(id)),
      },
      { id: 'new', group: 'Editor', title: 'New query', icon: 'plus', onSelect: () => state.newTab() },
      {
        id: 'save',
        group: 'Editor',
        title: 'Save query',
        icon: 'save',
        shortcut: 'Ctrl+S',
        onSelect: withTab((id) => state.saveTab(id)),
      },
      {
        id: 'save-as',
        group: 'Editor',
        title: 'Save query as…',
        icon: 'file-plus',
        onSelect: withTab((id) => state.setModal({ type: 'save-as', tabId: id })),
      },
      {
        id: 'duplicate',
        group: 'Editor',
        title: 'Duplicate query',
        icon: 'copy',
        onSelect: withTab((id) => state.duplicateTab(id)),
      },
      {
        id: 'close-tab',
        group: 'Editor',
        title: 'Close tab',
        icon: 'close',
        shortcut: 'Ctrl+Alt+W',
        onSelect: withTab((id) => state.closeTab(id)),
      },
      { id: 'close-all', group: 'Editor', title: 'Close all tabs', icon: 'x-circle', onSelect: () => state.closeAllTabs() },
      {
        id: 'recent-tab',
        group: 'Editor',
        title: 'Switch to recent tab',
        icon: 'history',
        shortcut: 'Ctrl+E',
        onSelect: () => state.openRecentTab(),
      },
      {
        id: 'split',
        group: 'Editor',
        title: splitTabId ? 'Close split view' : 'Add split view',
        icon: 'split-vertical',
        shortcut: splitTabId ? undefined : 'Ctrl+Alt+\\',
        onSelect: () => {
          if (state.splitTabId) state.setSplitTab(null);
          else {
            const other = state.tabs.find((item) => item.id !== state.activeTabId);
            if (other) state.setSplitTab(other.id);
            else state.newTab();
          }
        },
      },
    ];
    if (running) editor.splice(1, 1);

    const panels: PaletteItem[] = [
      { id: 'p-catalog', group: 'Panels', title: 'Toggle Catalog panel', icon: 'catalog', shortcut: 'Ctrl+Alt+C', onSelect: () => state.toggleLeftPanel('catalog') },
      { id: 'p-workspace', group: 'Panels', title: 'Toggle Workspace panel', icon: 'folder', shortcut: 'Ctrl+Alt+E', onSelect: () => state.toggleLeftPanel('workspace') },
      { id: 'p-params', group: 'Panels', title: 'Toggle Parameters panel', icon: 'sliders', shortcut: 'Ctrl+Alt+R', onSelect: () => state.toggleLeftPanel('parameters') },
      { id: 'p-history', group: 'Panels', title: 'Toggle Version history', icon: 'history', onSelect: () => state.toggleRightPanel('version-history') },
      { id: 'p-info', group: 'Panels', title: 'Toggle Query details', icon: 'info', onSelect: () => state.toggleRightPanel('info') },
      { id: 'p-genie', group: 'Panels', title: 'Open Genie Code', icon: 'sparkles', shortcut: 'Ctrl+I', onSelect: () => state.setRightPanel('genie') },
      {
        id: 'p-output',
        group: 'Panels',
        title: state.outputOpen ? 'Hide output' : 'Show output',
        icon: 'panel-bottom',
        onSelect: () => state.setOutputOpen(!state.outputOpen),
      },
      { id: 'p-topnav', group: 'Panels', title: topNavHidden ? 'Show top navigation bar' : 'Hide top navigation bar', icon: 'panel-top', onSelect: () => state.toggleTopNav() },
      { id: 'p-sidebar', group: 'Panels', title: 'Toggle navigation', icon: 'panel-left', shortcut: 'Ctrl+Alt+S', onSelect: () => state.toggleSidebar() },
    ];

    const navigation: PaletteItem[] = NAV_GROUPS.flatMap((group) =>
      group.items
        .filter((item) => item.id !== 'new')
        .map((item) => ({
          id: `nav-${item.id}`,
          group: 'Go to',
          title: item.label,
          subtitle: group.label ?? undefined,
          icon: item.icon,
          keywords: 'navigate open page',
          onSelect: () => state.navigate(item.id),
        })),
    );

    const warehouseItems: PaletteItem[] = warehouses.flatMap((warehouse) => {
      const entries: PaletteItem[] = [
        {
          id: `wh-use-${warehouse.id}`,
          group: 'Warehouses',
          title: `Use ${warehouse.name} for this query`,
          subtitle: warehouse.status,
          icon: 'server',
          keywords: 'warehouse compute select',
          onSelect: withTab((id) => state.updateTab(id, { warehouseId: warehouse.id })),
        },
      ];
      if (warehouse.status === 'stopped') {
        entries.push({
          id: `wh-start-${warehouse.id}`,
          group: 'Warehouses',
          title: `Start ${warehouse.name}`,
          icon: 'play',
          onSelect: () => void state.startWarehouse(warehouse.id),
        });
      }
      if (warehouse.status === 'running') {
        entries.push({
          id: `wh-stop-${warehouse.id}`,
          group: 'Warehouses',
          title: `Stop ${warehouse.name}`,
          icon: 'stop',
          onSelect: () => void state.stopWarehouse(warehouse.id),
        });
      }
      return entries;
    });

    const queryItems: PaletteItem[] = queries.map((query) => ({
      id: `q-${query.id}`,
      group: 'Queries',
      title: query.name,
      subtitle: query.owner,
      icon: 'file-code',
      keywords: `${query.description} ${query.sql.slice(0, 120)} open query`,
      onSelect: () => state.openQueryInTab(query.id),
    }));

    const help: PaletteItem[] = [
      { id: 'help-shortcuts', group: 'Help', title: 'Keyboard shortcuts', icon: 'keyboard', onSelect: () => state.setModal({ type: 'keyboard-shortcuts' }) },
      { id: 'help-feedback', group: 'Help', title: 'Send feedback', icon: 'feedback', onSelect: () => state.setModal({ type: 'feedback' }) },
    ];

    return [...editor, ...panels, ...navigation, ...warehouseItems, ...queryItems, ...help];
  }, [queries, warehouses, tabs, activeTabId, splitTabId, topNavHidden, setOpen]);

  return (
    <PaletteOverlay
      open={open}
      onClose={() => setOpen(false)}
      placeholder="Search actions"
      items={items}
      emptyText="No matching actions"
    />
  );
};
