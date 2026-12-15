import { renderToStaticMarkup } from 'react-dom/server';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { ButtonProps, DropdownProps, MenuItemProps } from '../components';
import * as widthHook from '../lib/useElementWidth';
import * as store from '../store/appStore';
import { EditorToolbar } from './EditorToolbar';

const actions = vi.hoisted(() => ({ button: vi.fn(), menu: vi.fn() }));

// Render dropdown content inline so both toolbar layouts can be exercised without a browser.
vi.mock('../components', async (importOriginal) => {
  const ui = await importOriginal<typeof import('../components')>();
  return {
    ...ui,
    Dropdown: ({ children }: DropdownProps) => children,
    Button: (props: ButtonProps) => {
      if (props['aria-label'] === '智能问数') actions.button(props.onClick);
      return <ui.Button {...props} />;
    },
    MenuItem: (props: MenuItemProps) => {
      if (props.label === '智能问数') actions.menu(props.onSelect);
      return <ui.MenuItem {...props} />;
    },
  };
});

const app = store.useAppStore;
const initial = app.getState();
const draft = { ...initial.tabs[0], sql: 'SELECT model FROM datalake.ods.device_activation', savedSql: '' };
const run = vi.fn();

function render(width: number, lakehouseFull: boolean) {
  app.setState({
    tabs: [draft], activeTabId: draft.id, route: 'sql-editor', navParams: { id: 'old-query' },
    capabilities: { ...initial.capabilities, lakehouseFull },
  });
  vi.spyOn(store, 'useAppStore').mockImplementation(select => select(app.getState()));
  vi.spyOn(widthHook, 'useElementWidth').mockReturnValue([{ current: null }, width]);
  return renderToStaticMarkup(
    <EditorToolbar tab={draft} runAll limitEnabled onRun={run} onRunAll={run} onRunAndDownload={run}
      onRunAllChange={vi.fn()} onLimitEnabledChange={vi.fn()} onCancel={vi.fn()} onGenerate={vi.fn()}
      onFormat={vi.fn()} onEditorAction={vi.fn()} onExportSql={vi.fn()} />,
  );
}

describe('智能问数入口', () => {
  afterEach(() => {
    vi.restoreAllMocks();
    vi.clearAllMocks();
    app.setState(initial, true);
  });

  it.each([1280, 760, 320])('宽度 %i 时仅提供一个入口，进入问数空间列表保留 SQL 草稿', width => {
    const html = render(width, true);
    expect(html).toContain('SQL 助手');
    if (width > 760) expect(html).toContain('选择问数空间，用自然语言分析数据');
    const [shown, hidden] = width > 760 ? [actions.button, actions.menu] : [actions.menu, actions.button];
    expect(shown).toHaveBeenCalledTimes(1);
    expect(hidden).not.toHaveBeenCalled();
    shown.mock.calls[0][0]();
    expect(app.getState()).toMatchObject({
      route: 'genie-agents', navParams: {}, activeTabId: draft.id, tabs: [draft],
    });
    expect(app.getState().navParams).toEqual({});
    expect(run).not.toHaveBeenCalled();
  });

  it.each([1280, 480])('精简工作台在宽度 %i 时不提供问数', width => {
    expect(render(width, false)).not.toContain('智能问数');
    expect(actions.button).not.toHaveBeenCalled();
    expect(actions.menu).not.toHaveBeenCalled();
  });
});
