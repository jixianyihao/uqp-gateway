import { useHotkeys } from './useHotkeys';
import { useAppStore } from '../store/appStore';

/**
 * 全局快捷键。与 Databricks SQL Editor 的键位一致。
 * 编辑器内部的 Ctrl+Enter / Ctrl+I 由 Monaco 命令处理，这里只在焦点不在编辑器时兜底。
 */
export function useGlobalHotkeys(): void {
  useHotkeys([
    {
      combo: 'mod+p',
      allowInInput: true,
      handler: () => useAppStore.getState().setGlobalSearchOpen(true),
    },
    // Ctrl+P 在部分宿主里被「打印」菜单截走，补一个 Ctrl+K 别名。
    {
      combo: 'mod+k',
      allowInInput: true,
      handler: () => useAppStore.getState().setGlobalSearchOpen(true),
    },
    {
      combo: 'mod+shift+p',
      allowInInput: true,
      handler: () => useAppStore.getState().setCommandPaletteOpen(true),
    },
    {
      combo: 'mod+alt+s',
      allowInInput: true,
      // 只派发事件，由 SideNav 监听后切换固定状态，避免重复翻转。
      handler: () => window.dispatchEvent(new Event('toggleSideNav')),
    },
    {
      combo: 'mod+alt+c',
      handler: () => {
        const state = useAppStore.getState();
        if (state.route === 'sql-editor') state.toggleLeftPanel('catalog');
      },
    },
    {
      combo: 'mod+alt+e',
      handler: () => {
        const state = useAppStore.getState();
        if (state.route === 'sql-editor') state.toggleLeftPanel('workspace');
      },
    },
    {
      combo: 'mod+alt+r',
      handler: () => {
        const state = useAppStore.getState();
        if (state.route === 'sql-editor') state.toggleLeftPanel('parameters');
      },
    },
    {
      combo: 'mod+alt+w',
      handler: () => {
        const state = useAppStore.getState();
        if (state.route === 'sql-editor' && state.activeTabId) state.closeTab(state.activeTabId);
      },
    },
    {
      combo: 'mod+alt+\\',
      handler: () => {
        const state = useAppStore.getState();
        if (state.route !== 'sql-editor') return;
        if (state.splitTabId) {
          state.setSplitTab(null);
          return;
        }
        const other = [...state.tabHistory].reverse().find((id) => id !== state.activeTabId);
        if (other) state.setSplitTab(other);
        else if (state.activeTabId) state.newTab();
      },
    },
    {
      combo: 'mod+e',
      handler: () => {
        const state = useAppStore.getState();
        if (state.route === 'sql-editor') state.openRecentTab();
      },
    },
    {
      combo: 'mod+s',
      allowInInput: true,
      handler: () => {
        const state = useAppStore.getState();
        if (state.route !== 'sql-editor') return;
        const id = state.splitTabId && state.focusedPane === 'secondary' ? state.splitTabId : state.activeTabId;
        if (id) state.saveTab(id);
      },
    },
    {
      combo: 'mod+enter',
      allowInInput: true,
      handler: () => {
        const state = useAppStore.getState();
        if (state.route !== 'sql-editor') return;
        const id = state.splitTabId && state.focusedPane === 'secondary' ? state.splitTabId : state.activeTabId;
        if (id) void state.runTab(id);
      },
    },
    {
      combo: 'mod+i',
      handler: () => {
        const state = useAppStore.getState();
        if (state.route === 'sql-editor') state.setRightPanel('genie');
      },
    },
  ]);
}
