import React, { useEffect, useMemo, useState } from 'react';
import { getWorkspaceBackend, useCatalogs } from '../api/backend';
import { ENGINE_DIALECT_GUIDES } from '../api/dialects';
import { httpWorkspaceBackend } from '../api/httpBackend';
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
import { useAppStore } from '../store/appStore';
import { findWarehouse, queryContextChanged } from '../store/savedQueries';
import type { EditorTab, WarehouseStatus } from '../store/types';
import type { EditorAction } from './MonacoEditor';
import './EditorToolbar.css';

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
  running: '运行中',
  starting: '启动中',
  stopping: '停止中',
  stopped: '已停止',
};

/** 工具栏窄于该值时，命名空间选择器与 Generate / Schedule / Save 收进 ⋮ 菜单。 */
const COMPACT_TOOLBAR_WIDTH = 760;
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
  const tenantId = useAppStore((s) => s.tenantId);
  const warehouses = useAppStore((s) => s.warehouses);
  const query = useAppStore((s) => s.queries.find((q) => q.id === tab.queryId));
  const capabilities = useAppStore((s) => s.capabilities);
  const loadQueryComments = useAppStore((s) => s.loadQueryComments);
  const { catalogs } = useCatalogs(tenantId);
  const isMock = getWorkspaceBackend().mode === 'mock';
  const [liveSchemas, setLiveSchemas] = useState<string[]>([]);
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
  const canAsk = capabilities.lakehouseFull !== false;
  const openGenie = () => navigate('genie-agents');
  const warehouse = findWarehouse(warehouses, tab.warehouseId, tab.catalog);
  const running = tab.run.phase === 'running' || tab.run.phase === 'starting-warehouse';
  const dirty = tab.sql !== tab.savedSql || (query && queryContextChanged(tab, query, warehouses));
  const commentKey = tab.queryId ?? tab.id;
  const tabComments = comments[commentKey] ?? [];
  const openComments = tabComments.filter((comment) => !comment.resolved).length;

  useEffect(() => {
    if (isMock || !warehouse) return;
    const cat = tab.catalog || warehouse.tags?.catalog || '';
    let cancelled = false;
    void httpWorkspaceBackend
      .listSchemas(warehouse.cid, warehouse.engine, cat)
      .then((list) => {
        if (!cancelled) setLiveSchemas(list);
      })
      .catch(() => {
        if (!cancelled) setLiveSchemas([]);
      });
    return () => {
      cancelled = true;
    };
  }, [isMock, warehouse, tab.catalog]);

  useEffect(() => {
    if (!isMock && tab.queryId) {
      void loadQueryComments(tab.queryId);
    }
  }, [isMock, tab.queryId, loadQueryComments]);

  const namespaceOptions = useMemo(() => {
    if (!isMock && warehouse) {
      const cat = tab.catalog || warehouse.tags?.catalog || `c${warehouse.cid}`;
      return liveSchemas.map((schema) => ({
        value: `${cat}.${schema}`,
        label: schema,
        group: `${warehouse.name} (${cat})`,
      }));
    }
    return catalogs.flatMap((catalog) =>
      catalog.schemas.map((schema) => ({
        value: `${catalog.name}.${schema.name}`,
        label: schema.name,
        group: catalog.name,
        description: schema.comment,
      })),
    );
  }, [isMock, warehouse, tab.catalog, liveSchemas, catalogs]);
  const dialectGuide = ENGINE_DIALECT_GUIDES[warehouse?.engine ?? 'TRINO'];

  return (
    <div className={cx('db-editor-toolbar', canAsk && 'db-editor-toolbar--ask')} role="toolbar" aria-label="查询工具栏" ref={toolbarRef}>
      <div className="db-editor-toolbar__group">
        <div className="db-split-btn">
          <Button
            variant={running ? 'danger' : 'primary'}
            icon={running ? 'stop-filled' : 'play'}
            onClick={running ? onCancel : runAll ? onRunAll : onRun}
          >
            {running ? '取消执行' : runAll ? '全部运行' : '运行选中'}
            {!running && limitEnabled ? <span className="db-run-btn__limit">{tab.limit}</span> : null}
          </Button>
          <Dropdown
            align="start"
            menuClassName="db-run-menu"
            trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
              <Button
                variant={running ? 'danger' : 'primary'}
                className="db-btn--icon-only"
                aria-label="运行选项"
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
                label="运行全部语句"
                onSelect={() => onRunAllChange(!runAll)}
              />
              <MenuItem
                checkable
                checked={limitEnabled}
                label={`自动限制前 ${tab.limit} 行`}
                trailingIcon="info"
                onSelect={() => onLimitEnabledChange(!limitEnabled)}
              />
              <MenuItem
                checkable
                checked={tab.readOnly}
                label="只读保护模式（禁写）"
                onSelect={() => updateTab(tab.id, { readOnly: !tab.readOnly })}
              />
              <SubMenu label="运行并导出结果" icon="download">
                <MenuItem label="CSV（Excel 兼容）" onSelect={() => onRunAndDownload('csv')} />
                <MenuItem label="JSON" onSelect={() => onRunAndDownload('json')} />
                <MenuItem label="TSV" onSelect={() => onRunAndDownload('tsv')} />
              </SubMenu>
            </Menu>
          </Dropdown>
        </div>

        {compact ? null : (
          <Combobox
            size="small"
            ariaLabel="数据目录与默认库"
            className="db-namespace-select"
            value={`${tab.catalog}.${tab.schema}`}
            options={namespaceOptions}
            placeholder="选择目录与库"
            searchPlaceholder="搜索目录或库名…"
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
            <IconButton icon="more-vertical" label="更多操作" aria-expanded={expanded} aria-haspopup={haspopup} />
          )}
        >
          <Menu>
            {compact ? (
              <>
                <MenuSection>工具栏操作</MenuSection>
                {canAsk ? <MenuItem icon="nav-assistant" label="智能问数" onSelect={openGenie} /> : null}
                <SubMenu label={`默认库 · ${tab.schema}`} icon="catalog">
                  {catalogs.map((catalog) => (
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
                <MenuItem icon="sparkles" label="SQL 助手" onSelect={onGenerate} />
                <MenuItem
                  icon="calendar"
                  label="定时调度"
                  disabled={!tab.queryId}
                  onSelect={() => setModal({ type: 'schedule', tabId: tab.id })}
                />
                <MenuItem
                  icon="save"
                  label="保存"
                  shortcut="Ctrl+S"
                  disabled={Boolean(tab.queryId) && !dirty}
                  onSelect={() => saveTab(tab.id)}
                />
                <MenuSeparator />
              </>
            ) : null}
            {minimal ? (
              <>
                <SubMenu label={warehouse ? `数据源 · ${warehouse.name}` : '选择数据源引擎'} icon="server">
                  {warehouses.map((item) => (
                    <MenuItem
                      key={item.id}
                      checkable
                      checked={item.id === tab.warehouseId}
                      label={`[${item.engine}] ${item.name}`}
                      meta={STATUS_LABEL[item.status]}
                      onSelect={() => updateTab(tab.id, { warehouseId: item.id })}
                    />
                  ))}
                  <MenuSeparator />
                  <MenuItem icon="settings" label="查看数据源与引擎" onSelect={() => navigate('sql-warehouses')} />
                </SubMenu>
                <MenuItem icon="share" label="分享" onSelect={() => setModal({ type: 'share', tabId: tab.id })} />
                <MenuSeparator />
              </>
            ) : null}
            <MenuItem
              icon="search"
              label="搜索命令"
              shortcut="Ctrl+Shift+P"
              onSelect={() => setCommandPaletteOpen(true)}
            />
            <MenuSeparator />
            <SubMenu label="文件" icon="file">
              <MenuItem icon="plus" label="新建查询" onSelect={() => newTab()} />
              <MenuItem icon="history" label="切换最近标签页" shortcut="Ctrl+E" onSelect={openRecentTab} />
              <MenuSeparator />
              <MenuItem icon="save" label="保存" shortcut="Ctrl+S" onSelect={() => saveTab(tab.id)} />
              <MenuItem icon="file-plus" label="另存为…" onSelect={() => setModal({ type: 'save-as', tabId: tab.id })} />
              <MenuItem icon="copy" label="复制当前查询" onSelect={() => duplicateTab(tab.id)} />
              <MenuItem icon="download" label="导出为 .sql 文件" onSelect={onExportSql} />
              <MenuSeparator />
              <MenuItem icon="close" label="关闭当前标签" shortcut="Ctrl+Alt+W" onSelect={() => closeTab(tab.id)} />
              <MenuItem icon="x-circle" label="关闭全部标签" onSelect={closeAllTabs} />
            </SubMenu>
            <SubMenu label="编辑" icon="edit">
              <MenuItem icon="undo" label="撤销" shortcut="Ctrl+Z" onSelect={() => onEditorAction('undo')} />
              <MenuItem icon="redo" label="重做" shortcut="Ctrl+Shift+Z" onSelect={() => onEditorAction('redo')} />
              <MenuItem icon="text-search" label="查找" shortcut="Ctrl+F" onSelect={() => onEditorAction('find')} />
              <MenuSeparator />
              <MenuItem icon="align-left" label="格式化 SQL" onSelect={onFormat} />
              <MenuItem icon="slash" label="注释 / 取消注释" shortcut="Ctrl+/" onSelect={() => onEditorAction('comment')} />
              <MenuItem icon="list-bullet" label="全选" shortcut="Ctrl+A" onSelect={() => onEditorAction('selectAll')} />
            </SubMenu>
            <SubMenu label="视图" icon="eye">
              <MenuItem icon="catalog" label="数据目录面板" shortcut="Ctrl+Alt+C" onSelect={() => toggleLeftPanel('catalog')} />
              <MenuItem icon="folder" label="工作区文件面板" shortcut="Ctrl+Alt+E" onSelect={() => toggleLeftPanel('workspace')} />
              <MenuItem icon="sliders" label="查询参数面板" shortcut="Ctrl+Alt+R" onSelect={() => toggleLeftPanel('parameters')} />
              <MenuSeparator />
              <MenuItem icon="history" label="版本历史" onSelect={() => toggleRightPanel('version-history')} />
              <MenuItem icon="info" label="查询详情" onSelect={() => toggleRightPanel('info')} />
              <MenuItem icon="sparkles" label="SQL 助手" onSelect={() => setRightPanel('assistant')} />
              <MenuSeparator />
              <MenuItem
                icon="panel-bottom"
                label={outputOpen ? '隐藏输出面板' : '显示输出面板'}
                onSelect={() => setOutputOpen(!outputOpen)}
              />
              <MenuItem
                icon={splitTabId ? 'close' : 'split-vertical'}
                label={splitTabId ? '关闭分屏视图' : '开启分屏视图'}
                shortcut={splitTabId ? undefined : 'Ctrl+Alt+\\'}
                onSelect={() => {
                  if (splitTabId) setSplitTab(null);
                  else setSplitTab(tab.id);
                }}
              />
              <MenuItem icon="panel-top" label="隐藏 / 显示顶部导航栏" onSelect={toggleTopNav} />
            </SubMenu>
            <SubMenu label="帮助" icon="help">
              <MenuItem icon="keyboard" label="快捷键说明" onSelect={() => setModal({ type: 'keyboard-shortcuts' })} />
              <MenuItem icon="feedback" label="问题反馈" onSelect={() => setModal({ type: 'feedback' })} />
            </SubMenu>
          </Menu>
        </Dropdown>

        {canAsk && !compact ? (
          <Button variant="ghost" icon="nav-assistant" aria-label="智能问数" title="进入问数空间，用自然语言分析数据" onClick={openGenie}>
            <span className="db-editor-toolbar__ask-label">智能问数</span>
          </Button>
        ) : null}

        {compact ? null : (
          <Button variant="ghost" icon="sparkles" aria-label="SQL 助手" title="SQL 助手" onClick={onGenerate}>
            <span className="db-editor-toolbar__label">SQL 助手</span>
          </Button>
        )}

        {compact ? null : (
          <Dropdown
            align="end"
            trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
              <Button variant="ghost" icon="info" aria-label="方言提示" aria-expanded={expanded} aria-haspopup={haspopup}>
                <span className="db-editor-toolbar__label">方言提示</span>
              </Button>
            )}
          >
            <Menu style={{ width: 380, padding: '10px 12px' }}>
              <div style={{ fontWeight: 600, marginBottom: 4 }}>
                {dialectGuide.label}（方言：{dialectGuide.dialect}）
              </div>
              <div className="muted" style={{ fontSize: 12, marginBottom: 8 }}>
                {dialectGuide.tableQualification}
              </div>
              <div style={{ fontSize: 12, fontWeight: 600, marginBottom: 4 }}>免占并发槽的元数据探测：</div>
              <div style={{ display: 'flex', flexDirection: 'column', gap: 2, marginBottom: 8 }}>
                {dialectGuide.metadataProbes.map((probe) => (
                  <code key={probe} style={{ fontSize: 11, color: 'var(--db-text-secondary)' }}>
                    {probe}
                  </code>
                ))}
              </div>
              <div style={{ fontSize: 12, fontWeight: 600, marginBottom: 4 }}>网关安全与语法限制：</div>
              <ul style={{ margin: 0, paddingLeft: 16, fontSize: 12, color: 'var(--db-text-secondary)', lineHeight: 1.55 }}>
                {dialectGuide.restrictions.map((rule) => (
                  <li key={rule}>{rule}</li>
                ))}
              </ul>
            </Menu>
          </Dropdown>
        )}

        <Dropdown
          align="end"
          trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
            <button
              type="button"
              aria-label={warehouse ? `数据源引擎：${warehouse.name}（${STATUS_LABEL[warehouse.status]}）` : '选择数据源引擎'}
              aria-expanded={expanded}
              aria-haspopup={haspopup}
              className={cx('db-btn', 'db-status-btn', `db-status-btn--${warehouse?.status ?? 'stopped'}`)}
              style={minimal ? { display: 'none' } : undefined}
            >
              <span className="db-status-btn__dot" />
              <span className="truncate db-status-btn__name">
                {warehouse ? warehouse.name : '选择引擎'}
              </span>
              <Icon name="chevron-down" />
            </button>
          )}
        >
          <Menu style={{ minWidth: 340 }}>
            <div className="db-menu__header">
              {warehouse ? (
                <>
                  <StatusIndicator status={warehouse.status} label={warehouse.name} />
                  <div className="muted" style={{ fontSize: 12, marginTop: 2 }}>
                    数据源编号 {warehouse.cid} · 引擎 {warehouse.engine} · 方言 {warehouse.size}
                  </div>
                </>
              ) : (
                <div className="muted">当前查询未绑定数据源引擎。</div>
              )}
            </div>
            <MenuSection>选择目标数据源与引擎</MenuSection>
            {warehouses.map((item) => (
              <MenuItem
                key={item.id}
                checkable
                checked={item.id === tab.warehouseId}
                label={item.name}
                meta={`${item.engine} · 编号 ${item.cid}`}
                onSelect={() => {
                  const nextCat = item.tags?.catalog || tab.catalog;
                  updateTab(tab.id, { warehouseId: item.id, catalog: nextCat, schema: '' });
                }}
              />
            ))}
            {isMock ? (
              <>
                <MenuSeparator />
                <SubMenu label="在线计算资源" icon="bolt">
                  {warehouses.filter((item) => item.status === 'running' || item.status === 'starting').length === 0 ? (
                    <MenuItem label="暂无在线引擎" disabled />
                  ) : (
                    warehouses
                      .filter((item) => item.status === 'running' || item.status === 'starting')
                      .map((item) => (
                        <MenuItem
                          key={item.id}
                          icon="server"
                          label={`[${item.engine}] ${item.name}`}
                          meta={`${item.activeClusters}/${item.maxClusters}`}
                          onSelect={() => updateTab(tab.id, { warehouseId: item.id })}
                        />
                      ))
                  )}
                </SubMenu>
                <SubMenu label="更多引擎操作" icon="more-horizontal">
                  <MenuItem
                    icon="play"
                    label="启动引擎"
                    disabled={!warehouse || warehouse.status === 'running' || warehouse.status === 'starting'}
                    onSelect={() => warehouse && void startWarehouse(warehouse.id)}
                  />
                  <MenuItem
                    icon="stop"
                    label="停止引擎"
                    disabled={!warehouse || warehouse.status === 'stopped' || warehouse.status === 'stopping'}
                    onSelect={() => warehouse && void stopWarehouse(warehouse.id)}
                  />
                  <MenuItem icon="server" label="查看数据源与引擎列表" onSelect={() => navigate('sql-warehouses')} />
                </SubMenu>
              </>
            ) : null}
            <MenuSeparator />
            <MenuItem icon="settings" label="查看本租户数据源与配额…" onSelect={() => navigate('sql-warehouses')} />
          </Menu>
        </Dropdown>

        {compact || !capabilities.jobs ? null : (
          <Tooltip content={tab.queryId ? '配置定时调度' : '请先保存查询再配置定时调度'}>
            <span style={{ display: 'inline-flex' }}>
              <Button variant="ghost" icon="calendar" aria-label="调度" disabled={!tab.queryId} onClick={() => setModal({ type: 'schedule', tabId: tab.id })}>
                <span className="db-editor-toolbar__label">调度</span>
              </Button>
            </span>
          </Tooltip>
        )}

        {compact ? null : (
          <Button
            variant="ghost"
            icon="save"
            aria-label="保存查询"
            disabled={Boolean(tab.queryId) && !dirty}
            onClick={() => saveTab(tab.id)}
          >
            <span className="db-editor-toolbar__label">保存</span>
          </Button>
        )}

        <Dropdown
          align="end"
          menuClassName="db-comments-menu"
          trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
            <IconButton
              icon="comment"
              label={openComments > 0 ? `批注（${openComments} 条未解决）` : '批注'}
              aria-expanded={expanded}
              aria-haspopup={haspopup}
            />
          )}
        >
          <div className="db-menu" style={{ width: 360, padding: 0 }}>
            <div className="db-menu__header">
              <strong>查询批注</strong>
              <span className="muted" style={{ marginLeft: 8, fontSize: 12 }}>
                共 {tabComments.length} 条
              </span>
            </div>
            <div style={{ maxHeight: 280, overflowY: 'auto', padding: '8px 12px' }}>
              {tabComments.length === 0 ? (
                <div className="muted" style={{ padding: '12px 0' }}>
                  暂无批注，可在下方发起协作讨论。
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
                        aria-label={comment.resolved ? '重新打开批注' : '标记为已解决'}
                        onClick={() => resolveComment(commentKey, comment.id)}
                      >
                        <Icon name={comment.resolved ? 'check-circle-filled' : 'circle'} size={14} />
                      </button>
                      <button
                        type="button"
                        className="db-action db-action--small"
                        aria-label="删除批注"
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
                placeholder="输入批注内容…"
                style={{ minHeight: 56 }}
                aria-label="批注内容"
              />
              <div className="row" style={{ justifyContent: 'flex-end', marginTop: 8 }}>
                <Button
                  variant="primary"
                  size="small"
                  disabled={!commentDraft.trim()}
                  onClick={() => {
                    addComment(commentKey, commentDraft.trim());
                    setCommentDraft('');
                    toast.success('已添加批注');
                  }}
                >
                  发布
                </Button>
              </div>
            </div>
          </div>
        </Dropdown>

        {minimal ? null : (
          <Button variant="primary" icon="share" aria-label="分享查询" onClick={() => setModal({ type: 'share', tabId: tab.id })}>
            <span className="db-editor-toolbar__label">分享</span>
          </Button>
        )}
      </div>
    </div>
  );
};
