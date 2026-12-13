import React, { useMemo } from 'react';
import { toast } from '../components';
import { getNavGroups } from '../layout/nav';
import { useAppStore } from '../store/appStore';
import { PaletteOverlay, type PaletteItem } from './PaletteOverlay';

/** 命令面板（Ctrl+Shift+P）：编辑器动作、面板开关、页面跳转、数据源与已保存查询。 */
export const CommandPalette: React.FC = () => {
  const open = useAppStore((s) => s.commandPaletteOpen);
  const setOpen = useAppStore((s) => s.setCommandPaletteOpen);
  const queries = useAppStore((s) => s.queries);
  const warehouses = useAppStore((s) => s.warehouses);
  const splitTabId = useAppStore((s) => s.splitTabId);
  const topNavHidden = useAppStore((s) => s.topNavHidden);
  const outputOpen = useAppStore((s) => s.outputOpen);
  const userRole = useAppStore((s) => s.userRole);
  const capabilities = useAppStore((s) => s.capabilities);

  const items = useMemo<PaletteItem[]>(() => {
    const state = useAppStore.getState();
    const withTab = (run: (tabId: string) => void): (() => void) => () => {
      const current = useAppStore.getState();
      if (current.activeTabId) run(current.activeTabId);
      else toast.info('暂未打开查询', '请先新建或打开一个 SQL 标签页。');
    };

    const editor: PaletteItem[] = [
      {
        id: 'run',
        group: '编辑器',
        title: '执行查询',
        icon: 'play',
        shortcut: 'Ctrl+Enter',
        keywords: 'run execute 运行 执行',
        onSelect: withTab((id) => void useAppStore.getState().runTab(id)),
      },
      {
        id: 'cancel',
        group: '编辑器',
        title: '取消正在运行的查询',
        icon: 'stop',
        keywords: 'cancel stop 取消 停止',
        onSelect: withTab((id) => useAppStore.getState().cancelRun(id)),
      },
      { id: 'new', group: '编辑器', title: '新建 SQL 查询', icon: 'plus', onSelect: () => state.newTab() },
      {
        id: 'save',
        group: '编辑器',
        title: '保存查询',
        icon: 'save',
        shortcut: 'Ctrl+S',
        onSelect: withTab((id) => useAppStore.getState().saveTab(id)),
      },
      {
        id: 'save-as',
        group: '编辑器',
        title: '另存为…',
        icon: 'file-plus',
        onSelect: withTab((id) => useAppStore.getState().setModal({ type: 'save-as', tabId: id })),
      },
      {
        id: 'duplicate',
        group: '编辑器',
        title: '复制当前查询',
        icon: 'copy',
        onSelect: withTab((id) => useAppStore.getState().duplicateTab(id)),
      },
      {
        id: 'close-tab',
        group: '编辑器',
        title: '关闭当前标签页',
        icon: 'close',
        shortcut: 'Ctrl+Alt+W',
        onSelect: withTab((id) => useAppStore.getState().closeTab(id)),
      },
      { id: 'close-all', group: '编辑器', title: '关闭全部标签页', icon: 'x-circle', onSelect: () => state.closeAllTabs() },
      {
        id: 'recent-tab',
        group: '编辑器',
        title: '切换到最近标签页',
        icon: 'history',
        shortcut: 'Ctrl+E',
        onSelect: () => state.openRecentTab(),
      },
      {
        id: 'split',
        group: '编辑器',
        title: splitTabId ? '关闭分屏视图' : '开启分屏视图',
        icon: 'split-vertical',
        shortcut: splitTabId ? undefined : 'Ctrl+Alt+\\',
        onSelect: () => {
          const current = useAppStore.getState();
          if (current.splitTabId) current.setSplitTab(null);
          else {
            const other = current.tabs.find((item) => item.id !== current.activeTabId);
            if (other) current.setSplitTab(other.id);
            else current.newTab();
          }
        },
      },
    ];

    const panels: PaletteItem[] = [
      { id: 'p-catalog', group: '面板', title: '展开 / 收起数据目录', icon: 'catalog', shortcut: 'Ctrl+Alt+C', onSelect: () => state.toggleLeftPanel('catalog') },
      { id: 'p-workspace', group: '面板', title: '展开 / 收起工作区文件', icon: 'folder', shortcut: 'Ctrl+Alt+E', onSelect: () => state.toggleLeftPanel('workspace') },
      { id: 'p-params', group: '面板', title: '展开 / 收起查询参数', icon: 'sliders', shortcut: 'Ctrl+Alt+R', onSelect: () => state.toggleLeftPanel('parameters') },
      { id: 'p-history', group: '面板', title: '展开 / 收起版本历史', icon: 'history', onSelect: () => state.toggleRightPanel('version-history') },
      { id: 'p-info', group: '面板', title: '展开 / 收起查询详情', icon: 'info', onSelect: () => state.toggleRightPanel('info') },
      { id: 'p-assistant', group: '面板', title: '打开 SQL 助手', icon: 'sparkles', shortcut: 'Ctrl+I', onSelect: () => state.setRightPanel('assistant') },
      {
        id: 'p-output',
        group: '面板',
        title: outputOpen ? '隐藏输出面板' : '显示输出面板',
        icon: 'panel-bottom',
        onSelect: () => state.setOutputOpen(!outputOpen),
      },
      { id: 'p-topnav', group: '面板', title: topNavHidden ? '显示顶部导航栏' : '隐藏顶部导航栏', icon: 'panel-top', onSelect: () => state.toggleTopNav() },
      { id: 'p-sidebar', group: '面板', title: '展开 / 折叠左侧导航栏', icon: 'panel-left', shortcut: 'Ctrl+Alt+S', onSelect: () => state.toggleSidebar() },
    ];

    const navigation: PaletteItem[] = getNavGroups(userRole, capabilities).flatMap((group) =>
      group.items
        .filter((item) => item.id !== 'new')
        .map((item) => ({
          id: `nav-${item.id}`,
          group: '前往页面',
          title: item.label,
          subtitle: group.label ?? undefined,
          icon: item.icon,
          keywords: '导航 跳转 页面',
          onSelect: () => state.navigate(item.id),
        })),
    );

    const STATUS_CN: Record<string, string> = {
      running: '运行中',
      starting: '启动中',
      stopping: '停止中',
      stopped: '已停止',
    };

    const warehouseItems: PaletteItem[] = warehouses.flatMap((warehouse) => {
      const entries: PaletteItem[] = [
        {
          id: `wh-use-${warehouse.id}`,
          group: '数据源与引擎',
          title: `切换当前查询引擎为：[${warehouse.engine}] ${warehouse.name}`,
          subtitle: `cid=${warehouse.cid} · ${STATUS_CN[warehouse.status] ?? warehouse.status}`,
          icon: 'server',
          keywords: `${warehouse.engine} cid=${warehouse.cid} 引擎 数据源`,
          onSelect: withTab((id) => useAppStore.getState().updateTab(id, { warehouseId: warehouse.id })),
        },
      ];
      if (warehouse.status === 'stopped') {
        entries.push({
          id: `wh-start-${warehouse.id}`,
          group: '数据源与引擎',
          title: `启动引擎：${warehouse.name}`,
          icon: 'play',
          onSelect: () => void state.startWarehouse(warehouse.id),
        });
      }
      if (warehouse.status === 'running') {
        entries.push({
          id: `wh-stop-${warehouse.id}`,
          group: '数据源与引擎',
          title: `停止引擎：${warehouse.name}`,
          icon: 'stop',
          onSelect: () => void state.stopWarehouse(warehouse.id),
        });
      }
      return entries;
    });

    const queryItems: PaletteItem[] = queries.map((query) => ({
      id: `q-${query.id}`,
      group: '已保存查询',
      title: query.name,
      subtitle: query.owner,
      icon: 'file-code',
      keywords: `${query.description} ${query.sql.slice(0, 120)}`,
      onSelect: () => state.openQueryInTab(query.id),
    }));

    const help: PaletteItem[] = [
      { id: 'help-shortcuts', group: '帮助', title: '快捷键说明', icon: 'keyboard', onSelect: () => state.setModal({ type: 'keyboard-shortcuts' }) },
      { id: 'help-feedback', group: '帮助', title: '问题反馈', icon: 'feedback', onSelect: () => state.setModal({ type: 'feedback' }) },
    ];

    return [...editor, ...panels, ...navigation, ...warehouseItems, ...queryItems, ...help];
  }, [queries, warehouses, splitTabId, topNavHidden, outputOpen, userRole, capabilities]);

  return (
    <PaletteOverlay
      open={open}
      onClose={() => setOpen(false)}
      placeholder="输入命令、页面或查询名称…"
      items={items}
      emptyText="没有匹配的命令"
    />
  );
};
