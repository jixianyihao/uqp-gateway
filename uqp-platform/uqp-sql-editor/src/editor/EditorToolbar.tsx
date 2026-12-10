import React, { useMemo, useState } from 'react';
import {
  Button,
  Combobox,
  Dropdown,
  IconButton,
  Menu,
  MenuItem,
  MenuSection,
  MenuSeparator,
  StatusIndicator,
  SubMenu,
  Textarea,
  Tooltip,
  toast,
} from '../components';
import { Icon } from '../icons/Icon';
import { formatRelativeTime } from '../lib/format';
import { useElementWidth } from '../lib/useElementWidth';
import { getCatalogs } from '../mock';
import { useAppStore } from '../store/appStore';
import type { EditorTab, WarehouseStatus } from '../store/types';
import type { EditorAction } from './MonacoEditor';

const cx = (...parts: Array<string | false | null | undefined>) => parts.filter(Boolean).join(' ');

export type DownloadFormat = 'csv' | 'json' | 'tsv';

export interface EditorToolbarProps {
  tab: EditorTab;
  runAll: boolean;
  onRunAllChange: (value: boolean) => void;
  limitEnabled: boolean;
  onLimitEnabledChange: (value: boolean) => void;
  onRun: () => void;
  onRunAll: () => void;
  onCancel: () => void;
  onRunAndDownload: (format: DownloadFormat) => void;
  onGenerate: () => void;
  onFormat: () => void;
  onEditorAction: (action: EditorAction) => void;
  onExportSql: () => void;
}

const STATUS_LABEL: Record<WarehouseStatus, string> = {
  running: 'Running',
  starting: 'Starting',
  stopping: 'Stopping',
  stopped: 'Stopped',
};

/** 工具栏窄于该值时，命名空间选择器与 Generate / Schedule / Save 收进 ⋮ 菜单。 */
const COMPACT_TOOLBAR_WIDTH = 540;
/** 再窄一档：仓库状态与 Share 也收进 ⋮ 菜单，只留 Run 与 ⋮。 */
const MINIMAL_TOOLBAR_WIDTH = 330;

export const EditorToolbar: React.FC<EditorToolbarProps> = ({
  tab,
  runAll,
  onRunAllChange,
  limitEnabled,
  onLimitEnabledChange,
  onRun,
  onRunAll,
  onCancel,
  onRunAndDownload,
  onGenerate,
  onFormat,
  onEditorAction,
  onExportSql,
}) => {
  const warehouses = useAppStore((s) => s.warehouses);
  const updateTab = useAppStore((s) => s.updateTab);
  const navigate = useAppStore((s) => s.navigate);
  const setModal = useAppStore((s) => s.setModal);
  const setCommandPaletteOpen = useAppStore((s) => s.setCommandPaletteOpen);
  const toggleLeftPanel = useAppStore((s) => s.toggleLeftPanel);
  const toggleRightPanel = useAppStore((s) => s.toggleRightPanel);
  const setRightPanel = useAppStore((s) => s.setRightPanel);
  const toggleTopNav = useAppStore((s) => s.toggleTopNav);
  const outputOpen = useAppStore((s) => s.outputOpen);
  const setOutputOpen = useAppStore((s) => s.setOutputOpen);
  const splitTabId = useAppStore((s) => s.splitTabId);
  const setSplitTab = useAppStore((s) => s.setSplitTab);
  const startWarehouse = useAppStore((s) => s.startWarehouse);
  const stopWarehouse = useAppStore((s) => s.stopWarehouse);
  const newTab = useAppStore((s) => s.newTab);
  const saveTab = useAppStore((s) => s.saveTab);
  const closeTab = useAppStore((s) => s.closeTab);
  const closeAllTabs = useAppStore((s) => s.closeAllTabs);
  const duplicateTab = useAppStore((s) => s.duplicateTab);
  const openRecentTab = useAppStore((s) => s.openRecentTab);
  const comments = useAppStore((s) => s.comments);
  const addComment = useAppStore((s) => s.addComment);
  const resolveComment = useAppStore((s) => s.resolveComment);
  const deleteComment = useAppStore((s) => s.deleteComment);

  const [commentDraft, setCommentDraft] = useState('');
  const [toolbarRef, toolbarWidth] = useElementWidth<HTMLDivElement>();
  /** 中间列放不下全部动作时，次要动作收进 ⋮ 菜单，保证入口不丢。 */
  const compact = toolbarWidth > 0 && toolbarWidth <= COMPACT_TOOLBAR_WIDTH;
  const minimal = toolbarWidth > 0 && toolbarWidth <= MINIMAL_TOOLBAR_WIDTH;
  const warehouse = warehouses.find((w) => w.id === tab.warehouseId);
  const running = tab.run.phase === 'running' || tab.run.phase === 'starting-warehouse';
  const dirty = tab.sql !== tab.savedSql;
  const commentKey = tab.queryId ?? tab.id;
  const tabComments = comments[commentKey] ?? [];
  const openComments = tabComments.filter((comment) => !comment.resolved).length;

  const namespaceOptions = useMemo(
    () =>
      getCatalogs().flatMap((catalog) =>
        catalog.schemas.map((schema) => ({
          value: `${catalog.name}.${schema.name}`,
          label: schema.name,
          group: catalog.name,
          description: schema.comment,
        })),
      ),
    [],
  );

  return (
    <div className="db-editor-toolbar" role="toolbar" aria-label="Query toolbar" ref={toolbarRef}>
      <div className="db-editor-toolbar__group">
        <div className="db-split-btn">
          <Button
            variant={running ? 'danger' : 'primary'}
            icon={running ? 'stop-filled' : 'play'}
            onClick={running ? onCancel : runAll ? onRunAll : onRun}
          >
            {running ? 'Cancel' : runAll ? 'Run all' : 'Run'}
            {!running && limitEnabled ? <span className="db-run-btn__limit">{tab.limit}</span> : null}
          </Button>
          <Dropdown
            align="start"
            menuClassName="db-run-menu"
            trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
              <Button
                variant={running ? 'danger' : 'primary'}
                className="db-btn--icon-only"
                aria-label="Run options"
                aria-expanded={expanded}
                aria-haspopup={haspopup}
              >
                <Icon name="chevron-down" />
              </Button>
            )}
          >
            <Menu>
              <MenuItem
                checkable
                checked={runAll}
                label="Run all statements"
                onSelect={() => onRunAllChange(!runAll)}
              />
              <MenuItem
                checkable
                checked={limitEnabled}
                label={`LIMIT ${tab.limit}`}
                trailingIcon="info"
                onSelect={() => onLimitEnabledChange(!limitEnabled)}
              />
              <SubMenu label="Run and download all rows" icon="download">
                <MenuItem label="CSV" onSelect={() => onRunAndDownload('csv')} />
                <MenuItem label="JSON" onSelect={() => onRunAndDownload('json')} />
                <MenuItem label="TSV" onSelect={() => onRunAndDownload('tsv')} />
              </SubMenu>
            </Menu>
          </Dropdown>
        </div>

        {compact ? null : (
          <Combobox
            size="small"
            ariaLabel="Catalog and schema"
            className="db-namespace-select"
            value={`${tab.catalog}.${tab.schema}`}
            options={namespaceOptions}
            placeholder="Select catalog"
            searchPlaceholder="Search catalogs and schemas"
            onChange={(value) => {
              const [catalog, schema] = value.split('.');
              if (catalog && schema) updateTab(tab.id, { catalog, schema });
            }}
          />
        )}
      </div>

      <div className="db-editor-toolbar__spacer" />

      <div className="db-editor-toolbar__group">
        <Dropdown
          align="end"
          trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
            <IconButton icon="more-vertical" label="More actions" aria-expanded={expanded} aria-haspopup={haspopup} />
          )}
        >
          <Menu>
            {compact ? (
              <>
                <MenuSection>Toolbar actions</MenuSection>
                <SubMenu label={`Catalog and schema · ${tab.schema}`} icon="catalog">
                  {getCatalogs().map((catalog) => (
                    <React.Fragment key={catalog.name}>
                      <MenuSection>{catalog.name}</MenuSection>
                      {catalog.schemas.map((schema) => (
                        <MenuItem
                          key={`${catalog.name}.${schema.name}`}
                          checkable
                          checked={catalog.name === tab.catalog && schema.name === tab.schema}
                          label={schema.name}
                          onSelect={() => updateTab(tab.id, { catalog: catalog.name, schema: schema.name })}
                        />
                      ))}
                    </React.Fragment>
                  ))}
                </SubMenu>
                <MenuItem icon="sparkles" label="Generate" onSelect={onGenerate} />
                <MenuItem
                  icon="calendar"
                  label="Schedule"
                  disabled={!tab.queryId}
                  onSelect={() => setModal({ type: 'schedule', tabId: tab.id })}
                />
                <MenuItem
                  icon="save"
                  label="Save"
                  shortcut="Ctrl+S"
                  disabled={Boolean(tab.queryId) && !dirty}
                  onSelect={() => saveTab(tab.id)}
                />
                <MenuSeparator />
              </>
            ) : null}
            {minimal ? (
              <>
                <SubMenu label={warehouse ? `Warehouse · ${warehouse.name}` : 'Connect a warehouse'} icon="server">
                  {warehouses.map((item) => (
                    <MenuItem
                      key={item.id}
                      checkable
                      checked={item.id === tab.warehouseId}
                      label={item.name}
                      meta={STATUS_LABEL[item.status]}
                      onSelect={() => updateTab(tab.id, { warehouseId: item.id })}
                    />
                  ))}
                  <MenuSeparator />
                  <MenuItem icon="settings" label="Manage SQL warehouses" onSelect={() => navigate('sql-warehouses')} />
                </SubMenu>
                <MenuItem icon="share" label="Share" onSelect={() => setModal({ type: 'share', tabId: tab.id })} />
                <MenuSeparator />
              </>
            ) : null}
            <MenuItem
              icon="search"
              label="Search actions"
              shortcut="Ctrl+Shift+P"
              onSelect={() => setCommandPaletteOpen(true)}
            />
            <MenuSeparator />
            <SubMenu label="File" icon="file">
              <MenuItem icon="plus" label="New query" onSelect={() => newTab()} />
              <MenuItem icon="history" label="Open recent tab" shortcut="Ctrl+E" onSelect={openRecentTab} />
              <MenuSeparator />
              <MenuItem icon="save" label="Save" shortcut="Ctrl+S" onSelect={() => saveTab(tab.id)} />
              <MenuItem icon="file-plus" label="Save as…" onSelect={() => setModal({ type: 'save-as', tabId: tab.id })} />
              <MenuItem icon="copy" label="Duplicate query" onSelect={() => duplicateTab(tab.id)} />
              <MenuItem icon="download" label="Export as .sql" onSelect={onExportSql} />
              <MenuSeparator />
              <MenuItem icon="close" label="Close tab" shortcut="Ctrl+Alt+W" onSelect={() => closeTab(tab.id)} />
              <MenuItem icon="x-circle" label="Close all tabs" onSelect={closeAllTabs} />
            </SubMenu>
            <SubMenu label="Edit" icon="edit">
              <MenuItem icon="undo" label="Undo" shortcut="Ctrl+Z" onSelect={() => onEditorAction('undo')} />
              <MenuItem icon="redo" label="Redo" shortcut="Ctrl+Shift+Z" onSelect={() => onEditorAction('redo')} />
              <MenuItem icon="text-search" label="Find" shortcut="Ctrl+F" onSelect={() => onEditorAction('find')} />
              <MenuSeparator />
              <MenuItem icon="align-left" label="Format query" onSelect={onFormat} />
              <MenuItem icon="slash" label="Toggle comment" shortcut="Ctrl+/" onSelect={() => onEditorAction('comment')} />
              <MenuItem icon="list-bullet" label="Select all" shortcut="Ctrl+A" onSelect={() => onEditorAction('selectAll')} />
            </SubMenu>
            <SubMenu label="View" icon="eye">
              <MenuItem icon="catalog" label="Catalog panel" shortcut="Ctrl+Alt+C" onSelect={() => toggleLeftPanel('catalog')} />
              <MenuItem icon="folder" label="Workspace panel" shortcut="Ctrl+Alt+E" onSelect={() => toggleLeftPanel('workspace')} />
              <MenuItem icon="sliders" label="Parameters" shortcut="Ctrl+Alt+R" onSelect={() => toggleLeftPanel('parameters')} />
              <MenuSeparator />
              <MenuItem icon="history" label="Version history" onSelect={() => toggleRightPanel('version-history')} />
              <MenuItem icon="info" label="Query details" onSelect={() => toggleRightPanel('info')} />
              <MenuItem icon="sparkles" label="Genie Code" onSelect={() => setRightPanel('genie')} />
              <MenuSeparator />
              <MenuItem
                icon="panel-bottom"
                label={outputOpen ? 'Hide output' : 'Show output'}
                onSelect={() => setOutputOpen(!outputOpen)}
              />
              <MenuItem
                icon={splitTabId ? 'close' : 'split-vertical'}
                label={splitTabId ? 'Close split view' : 'Add split view'}
                shortcut={splitTabId ? undefined : 'Ctrl+Alt+\\'}
                onSelect={() => {
                  if (splitTabId) setSplitTab(null);
                  else setSplitTab(tab.id);
                }}
              />
              <MenuItem icon="panel-top" label="Hide top navigation bar" onSelect={toggleTopNav} />
            </SubMenu>
            <SubMenu label="Help" icon="help">
              <MenuItem icon="keyboard" label="Keyboard shortcuts" onSelect={() => setModal({ type: 'keyboard-shortcuts' })} />
              <MenuItem
                icon="docs"
                label="Documentation"
                onSelect={() => toast.info('Documentation', 'This replica ships without docs.')}
              />
              <MenuItem icon="feedback" label="Send feedback" onSelect={() => setModal({ type: 'feedback' })} />
            </SubMenu>
            <MenuSeparator />
            <MenuItem icon="feedback" label="Send feedback" onSelect={() => setModal({ type: 'feedback' })} />
          </Menu>
        </Dropdown>

        {compact ? null : (
          <Button variant="ghost" icon="sparkles" onClick={onGenerate}>
            <span className="db-editor-toolbar__label">Generate</span>
          </Button>
        )}

        <Dropdown
          align="end"
          trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
            <button
              type="button"
              aria-label={warehouse ? `Warehouse: ${warehouse.name} (${STATUS_LABEL[warehouse.status]})` : 'Connect a warehouse'}
              aria-expanded={expanded}
              aria-haspopup={haspopup}
              className={cx('db-btn', 'db-status-btn', `db-status-btn--${warehouse?.status ?? 'stopped'}`)}
              style={minimal ? { display: 'none' } : undefined}
            >
              <span className="db-status-btn__dot" />
              <span className="truncate db-status-btn__name">{warehouse ? warehouse.name : 'Connect'}</span>
              <Icon name="chevron-down" />
            </button>
          )}
        >
          <Menu style={{ minWidth: 320 }}>
            <div className="db-menu__header">
              {warehouse ? (
                <>
                  <StatusIndicator status={warehouse.status} label={warehouse.name} />
                  <div className="muted" style={{ fontSize: 12, marginTop: 2 }}>
                    {warehouse.kind === 'serverless'
                      ? 'Serverless'
                      : `${warehouse.kind === 'pro' ? 'Pro' : 'Classic'} · ${warehouse.size}`}{' '}
                    · {warehouse.activeClusters}/{warehouse.maxClusters} clusters
                  </div>
                </>
              ) : (
                <div className="muted">No warehouse selected for this query.</div>
              )}
            </div>
            <MenuSection>Select warehouse</MenuSection>
            {warehouses.map((item) => (
              <MenuItem
                key={item.id}
                checkable
                checked={item.id === tab.warehouseId}
                label={item.name}
                meta={STATUS_LABEL[item.status]}
                onSelect={() => updateTab(tab.id, { warehouseId: item.id })}
              />
            ))}
            <MenuSeparator />
            <SubMenu label="Active resources" icon="bolt">
              {warehouses.filter((item) => item.status === 'running' || item.status === 'starting').length === 0 ? (
                <MenuItem label="No active resources" disabled />
              ) : (
                warehouses
                  .filter((item) => item.status === 'running' || item.status === 'starting')
                  .map((item) => (
                    <MenuItem
                      key={item.id}
                      icon="server"
                      label={item.name}
                      meta={`${item.activeClusters}/${item.maxClusters}`}
                      onSelect={() => updateTab(tab.id, { warehouseId: item.id })}
                    />
                  ))
              )}
            </SubMenu>
            <SubMenu label="More…" icon="more-horizontal">
              <MenuItem
                icon="play"
                label="Start warehouse"
                disabled={!warehouse || warehouse.status === 'running' || warehouse.status === 'starting'}
                onSelect={() => warehouse && void startWarehouse(warehouse.id)}
              />
              <MenuItem
                icon="stop"
                label="Stop warehouse"
                disabled={!warehouse || warehouse.status === 'stopped' || warehouse.status === 'stopping'}
                onSelect={() => warehouse && void stopWarehouse(warehouse.id)}
              />
              <MenuItem icon="server" label="Manage SQL warehouses" onSelect={() => navigate('sql-warehouses')} />
            </SubMenu>
            <MenuSeparator />
            <MenuItem icon="settings" label="Customize your default warehouse…" onSelect={() => navigate('sql-warehouses')} />
          </Menu>
        </Dropdown>

        {compact ? null : (
          <Tooltip content={tab.queryId ? 'Schedule this query' : 'Save the query to schedule it'}>
            <span style={{ display: 'inline-flex' }}>
              <Button variant="ghost" icon="calendar" disabled={!tab.queryId} onClick={() => setModal({ type: 'schedule', tabId: tab.id })}>
                <span className="db-editor-toolbar__label">Schedule</span>
              </Button>
            </span>
          </Tooltip>
        )}

        {compact ? null : (
          <Button variant="ghost" icon="save" disabled={Boolean(tab.queryId) && !dirty} onClick={() => saveTab(tab.id)}>
            <span className="db-editor-toolbar__label">Save</span>
          </Button>
        )}

        <Dropdown
          align="end"
          menuClassName="db-comments-menu"
          trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
            <IconButton
              icon="comment"
              label={openComments > 0 ? `Comments (${openComments} open)` : 'Comments'}
              aria-expanded={expanded}
              aria-haspopup={haspopup}
            />
          )}
        >
          <div className="db-menu" style={{ width: 360, padding: 0 }}>
            <div className="db-menu__header">
              <strong>Comments</strong>
              <span className="muted" style={{ marginLeft: 8, fontSize: 12 }}>
                {tabComments.length} total
              </span>
            </div>
            <div style={{ maxHeight: 280, overflowY: 'auto', padding: '8px 12px' }}>
              {tabComments.length === 0 ? (
                <div className="muted" style={{ padding: '12px 0' }}>
                  No comments yet. Start a thread about this query.
                </div>
              ) : (
                tabComments.map((comment) => (
                  <div key={comment.id} style={{ marginBottom: 14 }}>
                    <div className="row gap-2">
                      <strong style={{ fontSize: 12 }}>{comment.author}</strong>
                      <span className="muted" style={{ fontSize: 12 }}>
                        {formatRelativeTime(comment.createdAt)}
                      </span>
                      <span className="spacer" />
                      <button
                        type="button"
                        className="db-action db-action--small"
                        aria-label={comment.resolved ? 'Reopen comment' : 'Resolve comment'}
                        onClick={() => resolveComment(commentKey, comment.id)}
                      >
                        <Icon name={comment.resolved ? 'check-circle-filled' : 'circle'} size={14} />
                      </button>
                      <button
                        type="button"
                        className="db-action db-action--small"
                        aria-label="Delete comment"
                        onClick={() => deleteComment(commentKey, comment.id)}
                      >
                        <Icon name="trash" size={14} />
                      </button>
                    </div>
                    <div
                      style={{
                        marginTop: 2,
                        whiteSpace: 'pre-wrap',
                        overflowWrap: 'anywhere',
                        opacity: comment.resolved ? 0.55 : 1,
                        textDecoration: comment.resolved ? 'line-through' : undefined,
                      }}
                    >
                      {comment.body}
                    </div>
                  </div>
                ))
              )}
            </div>
            <div className="db-menu__footer">
              <Textarea
                value={commentDraft}
                onChange={(e) => setCommentDraft(e.target.value)}
                placeholder="Add a comment"
                style={{ minHeight: 56 }}
                aria-label="Comment text"
              />
              <div className="row" style={{ justifyContent: 'flex-end', marginTop: 8 }}>
                <Button
                  variant="primary"
                  size="small"
                  disabled={!commentDraft.trim()}
                  onClick={() => {
                    addComment(commentKey, commentDraft.trim());
                    setCommentDraft('');
                    toast.success('Comment added');
                  }}
                >
                  Comment
                </Button>
              </div>
            </div>
          </div>
        </Dropdown>

        {minimal ? null : (
          <Button variant="primary" icon="share" onClick={() => setModal({ type: 'share', tabId: tab.id })}>
            <span className="db-editor-toolbar__label">Share</span>
          </Button>
        )}
      </div>
    </div>
  );
};
