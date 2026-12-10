import React, { useCallback, useEffect, useRef, useState } from 'react';
import { Button, EmptyState, IconButton, toast } from '../components';
import { downloadText, toCsv, toJson, toTsv } from '../lib/format';
import { useAppStore } from '../store/appStore';
import type { EditorTab } from '../store/types';
import { EditorToolbar, type DownloadFormat } from './EditorToolbar';
import { MonacoEditor, disposeEditorModel, type MonacoEditorHandle } from './MonacoEditor';
import { OutputPanel } from './OutputPanel';
import { TabBar } from './TabBar';
import { CatalogPanel } from './panels/CatalogPanel';
import { GeniePanel } from './panels/GeniePanel';
import { ParametersPanel } from './panels/ParametersPanel';
import { QueryDetailsPanel } from './panels/QueryDetailsPanel';
import { VersionHistoryPanel } from './panels/VersionHistoryPanel';
import { WorkspacePanel } from './panels/WorkspacePanel';
import { formatSql, statementAt } from './sql';

const cx = (...parts: Array<string | false | null | undefined>) => parts.filter(Boolean).join(' ');

interface OutputResizerProps {
  height: number;
  onChange: (height: number) => void;
}

/** Output 面板上边缘的拖拽条。 */
const OutputResizer: React.FC<OutputResizerProps> = ({ height, onChange }) => {
  const [dragging, setDragging] = useState(false);
  const startRef = useRef({ y: 0, height: 0 });

  useEffect(() => {
    if (!dragging) return;
    const onMove = (event: PointerEvent) => {
      const next = startRef.current.height - (event.clientY - startRef.current.y);
      onChange(Math.max(120, Math.min(window.innerHeight - 220, next)));
    };
    const onUp = () => {
      setDragging(false);
      document.body.style.cursor = '';
      document.body.style.userSelect = '';
    };
    document.body.style.cursor = 'row-resize';
    document.body.style.userSelect = 'none';
    window.addEventListener('pointermove', onMove);
    window.addEventListener('pointerup', onUp);
    return () => {
      window.removeEventListener('pointermove', onMove);
      window.removeEventListener('pointerup', onUp);
    };
  }, [dragging, onChange]);

  return (
    <div
      role="separator"
      aria-orientation="horizontal"
      aria-label="Resize output"
      tabIndex={-1}
      className={cx('db-splitter__handle', dragging && 'db-splitter__handle--dragging')}
      style={{ flex: 'none', height: 1 }}
      onPointerDown={(event) => {
        event.preventDefault();
        startRef.current = { y: event.clientY, height };
        setDragging(true);
      }}
      onDoubleClick={() => onChange(300)}
    />
  );
};

export const SqlEditorPage: React.FC = () => {
  const tabs = useAppStore((s) => s.tabs);
  const activeTabId = useAppStore((s) => s.activeTabId);
  const splitTabId = useAppStore((s) => s.splitTabId);
  const splitDirection = useAppStore((s) => s.splitDirection);
  const focusedPane = useAppStore((s) => s.focusedPane);
  const leftPanel = useAppStore((s) => s.leftPanel);
  const rightPanel = useAppStore((s) => s.rightPanel);
  const outputOpen = useAppStore((s) => s.outputOpen);
  const outputHeight = useAppStore((s) => s.outputHeight);
  const topNavHidden = useAppStore((s) => s.topNavHidden);
  const updateTab = useAppStore((s) => s.updateTab);
  const runTab = useAppStore((s) => s.runTab);
  const cancelRun = useAppStore((s) => s.cancelRun);
  const newTab = useAppStore((s) => s.newTab);
  const saveTab = useAppStore((s) => s.saveTab);
  const setFocusedPane = useAppStore((s) => s.setFocusedPane);
  const toggleLeftPanel = useAppStore((s) => s.toggleLeftPanel);
  const toggleRightPanel = useAppStore((s) => s.toggleRightPanel);
  const setRightPanel = useAppStore((s) => s.setRightPanel);
  const setOutputOpen = useAppStore((s) => s.setOutputOpen);
  const setOutputHeight = useAppStore((s) => s.setOutputHeight);
  const setCommandPaletteOpen = useAppStore((s) => s.setCommandPaletteOpen);
  const toggleTopNav = useAppStore((s) => s.toggleTopNav);

  const primaryRef = useRef<MonacoEditorHandle | null>(null);
  const secondaryRef = useRef<MonacoEditorHandle | null>(null);

  const [runAll, setRunAll] = useState(true);
  const [limitEnabled, setLimitEnabled] = useState(true);
  const [outputCollapsed, setOutputCollapsed] = useState(false);

  const primaryTab = tabs.find((tab) => tab.id === activeTabId) ?? null;
  const splitTab = splitTabId ? (tabs.find((tab) => tab.id === splitTabId) ?? null) : null;
  const focusedTab: EditorTab | null = focusedPane === 'secondary' && splitTab ? splitTab : primaryTab;
  const handleFor = (tab: EditorTab | null) =>
    tab && tab.id === splitTab?.id ? secondaryRef.current : primaryRef.current;

  // 标签关闭后释放 Monaco model
  const knownIds = useRef<Set<string>>(new Set(tabs.map((tab) => tab.id)));
  useEffect(() => {
    const ids = new Set(tabs.map((tab) => tab.id));
    for (const id of knownIds.current) {
      if (!ids.has(id)) disposeEditorModel(id);
    }
    knownIds.current = ids;
  }, [tabs]);

  const runOptions = useCallback(
    () => ({ limit: limitEnabled ? undefined : null }),
    [limitEnabled],
  );

  const runCurrent = useCallback(
    (tab: EditorTab) => {
      const handle = handleFor(tab);
      if (!handle) return;
      const selection = handle.getSelectionText().trim();
      const sql = selection || statementAt(handle.getText(), handle.getCursorOffset());
      void runTab(tab.id, { sql, ...runOptions() });
    },
    [runTab, runOptions],
  );

  const runEverything = useCallback(
    (tab: EditorTab) => {
      const handle = handleFor(tab);
      if (!handle) return;
      void runTab(tab.id, { sql: handle.getText(), ...runOptions() });
    },
    [runTab, runOptions],
  );

  const runAndDownload = useCallback(
    async (tab: EditorTab, format: DownloadFormat) => {
      const handle = handleFor(tab);
      if (!handle) return;
      await runTab(tab.id, { sql: handle.getText(), ...runOptions() });
      const latest = useAppStore.getState().tabs.find((item) => item.id === tab.id);
      const result = latest?.run.results[latest.run.activeResult];
      if (!result) {
        toast.error('Nothing to download', latest?.run.error?.message ?? 'The query did not produce a result.');
        return;
      }
      const names = result.columns.map((column) => column.name);
      const base = tab.title.replace(/[^\w.-]+/g, '_') || 'results';
      if (format === 'csv') downloadText(`${base}.csv`, toCsv(names, result.rows), 'text/csv;charset=utf-8');
      if (format === 'json') downloadText(`${base}.json`, toJson(names, result.rows), 'application/json;charset=utf-8');
      if (format === 'tsv') downloadText(`${base}.tsv`, toTsv(names, result.rows), 'text/tab-separated-values;charset=utf-8');
      toast.success('Download started', `${base}.${format} · ${result.rowCount} rows`);
    },
    [runTab, runOptions],
  );

  const format = useCallback(
    (tab: EditorTab) => {
      const handle = handleFor(tab);
      if (!handle) return;
      const formatted = formatSql(handle.getText());
      if (formatted === handle.getText()) {
        toast.info('Already formatted');
        return;
      }
      handle.setText(formatted);
      toast.success('Query formatted');
    },
    [],
  );

  const exportSql = useCallback((tab: EditorTab) => {
    const base = tab.title.replace(/[^\w.-]+/g, '_') || 'query';
    downloadText(`${base}.sql`, tab.sql, 'text/sql;charset=utf-8');
    toast.success('Download started', `${base}.sql`);
  }, []);

  const renderEditor = (tab: EditorTab, pane: 'primary' | 'secondary') => (
    <MonacoEditor
      ref={pane === 'primary' ? primaryRef : secondaryRef}
      tabId={tab.id}
      value={tab.sql}
      catalog={tab.catalog}
      schema={tab.schema}
      focused={focusedPane === pane}
      onChange={(value) => updateTab(tab.id, { sql: value })}
      onFocus={() => setFocusedPane(pane)}
      onRun={() => (runAll ? runEverything(tab) : runCurrent(tab))}
      onSave={() => saveTab(tab.id)}
      onGenerate={() => setRightPanel('genie')}
    />
  );

  return (
    <div className="db-editor">
      <div className="db-rail" role="toolbar" aria-orientation="vertical" aria-label="Left panels">
        <IconButton
          icon="folder"
          label="Workspace"
          shortcut="Ctrl+Alt+E"
          active={leftPanel === 'workspace'}
          onClick={() => toggleLeftPanel('workspace')}
        />
        <IconButton
          icon="catalog"
          label="Catalog"
          shortcut="Ctrl+Alt+C"
          active={leftPanel === 'catalog'}
          onClick={() => toggleLeftPanel('catalog')}
        />
        <IconButton
          icon="sliders"
          label="Parameters"
          shortcut="Ctrl+Alt+R"
          active={leftPanel === 'parameters'}
          onClick={() => toggleLeftPanel('parameters')}
        />
      </div>

      {leftPanel === 'workspace' ? <WorkspacePanel /> : null}
      {leftPanel === 'catalog' ? <CatalogPanel tab={focusedTab} /> : null}
      {leftPanel === 'parameters' ? <ParametersPanel tab={focusedTab} /> : null}

      <div className="db-editor__center">
        <TabBar pane="primary" />
        {focusedTab ? (
          <EditorToolbar
            tab={focusedTab}
            runAll={runAll}
            onRunAllChange={setRunAll}
            limitEnabled={limitEnabled}
            onLimitEnabledChange={setLimitEnabled}
            onRun={() => runCurrent(focusedTab)}
            onRunAll={() => runEverything(focusedTab)}
            onCancel={() => cancelRun(focusedTab.id)}
            onRunAndDownload={(format) => void runAndDownload(focusedTab, format)}
            onGenerate={() => setRightPanel('genie')}
            onFormat={() => format(focusedTab)}
            onEditorAction={(action) => handleFor(focusedTab)?.execute(action)}
            onExportSql={() => exportSql(focusedTab)}
          />
        ) : null}

        <div className={cx('db-editor__split', splitDirection === 'vertical' && 'db-editor__split--vertical')}>
          <div className="db-editor-pane" onMouseDown={() => setFocusedPane('primary')}>
            {primaryTab ? (
              renderEditor(primaryTab, 'primary')
            ) : (
              <div className="db-editor-empty">
                <EmptyState
                  icon="terminal"
                  title="No query open"
                  description="Create a new query or pick one from the Workspace panel to get started."
                  actions={
                    <Button variant="primary" icon="plus" onClick={() => newTab()}>
                      New query
                    </Button>
                  }
                />
              </div>
            )}
          </div>
          {splitTab ? (
            <div className="db-editor-pane" onMouseDown={() => setFocusedPane('secondary')}>
              <TabBar pane="secondary" />
              {renderEditor(splitTab, 'secondary')}
            </div>
          ) : null}
        </div>

        {outputOpen && focusedTab ? (
          <>
            {outputCollapsed ? null : (
              <OutputResizer height={outputHeight} onChange={setOutputHeight} />
            )}
            <div style={{ flex: 'none', height: outputCollapsed ? 'auto' : outputHeight, minHeight: 0, display: 'flex', flexDirection: 'column' }}>
              <OutputPanel
                tab={focusedTab}
                collapsed={outputCollapsed}
                onToggleCollapse={() => setOutputCollapsed((value) => !value)}
                onClose={() => setOutputOpen(false)}
                onRun={() => (runAll ? runEverything(focusedTab) : runCurrent(focusedTab))}
              />
            </div>
          </>
        ) : null}
      </div>

      {rightPanel === 'version-history' ? <VersionHistoryPanel tab={focusedTab} /> : null}
      {rightPanel === 'info' ? <QueryDetailsPanel tab={focusedTab} /> : null}
      {rightPanel === 'genie' ? (
        <GeniePanel
          tab={focusedTab}
          onInsert={(sql) => handleFor(focusedTab)?.insertText(sql)}
          onRun={(sql) => {
            const handle = handleFor(focusedTab);
            if (!handle || !focusedTab) return;
            handle.setText(sql);
            void runTab(focusedTab.id, { sql, ...runOptions() });
          }}
        />
      ) : null}

      <div className="db-rail db-rail--right" role="toolbar" aria-orientation="vertical" aria-label="Right panels">
        <IconButton
          icon="panel-top"
          label={topNavHidden ? 'Show top navigation bar' : 'Hide top navigation bar'}
          active={topNavHidden}
          onClick={toggleTopNav}
        />
        <IconButton
          icon="history"
          label="Version history"
          active={rightPanel === 'version-history'}
          onClick={() => toggleRightPanel('version-history')}
        />
        <IconButton icon="info" label="Query details" active={rightPanel === 'info'} onClick={() => toggleRightPanel('info')} />
        <IconButton icon="sparkles" label="Genie Code" active={rightPanel === 'genie'} onClick={() => toggleRightPanel('genie')} />
        <div className="db-rail__spacer" />
        <IconButton
          icon="command"
          label="Command palette"
          shortcut="Ctrl+Shift+P"
          onClick={() => setCommandPaletteOpen(true)}
        />
      </div>
    </div>
  );
};
