import React, { useEffect, useRef, useState } from 'react';
import { Dropdown, Menu, MenuItem, MenuSeparator } from '../components';
import { Icon } from '../icons/Icon';
import { useAppStore } from '../store/appStore';
import type { EditorTab } from '../store/types';

const cx = (...parts: Array<string | false | null | undefined>) => parts.filter(Boolean).join(' ');

interface TabBarProps {
  pane: 'primary' | 'secondary';
}

export const TabBar: React.FC<TabBarProps> = ({ pane }) => {
  const tabs = useAppStore((s) => s.tabs);
  const activeTabId = useAppStore((s) => s.activeTabId);
  const splitTabId = useAppStore((s) => s.splitTabId);
  const setActiveTab = useAppStore((s) => s.setActiveTab);
  const closeTab = useAppStore((s) => s.closeTab);
  const closeAllTabs = useAppStore((s) => s.closeAllTabs);
  const newTab = useAppStore((s) => s.newTab);
  const moveTab = useAppStore((s) => s.moveTab);
  const setSplitTab = useAppStore((s) => s.setSplitTab);
  const setSplitDirection = useAppStore((s) => s.setSplitDirection);
  const openRecentTab = useAppStore((s) => s.openRecentTab);
  const updateTab = useAppStore((s) => s.updateTab);
  const updateQuery = useAppStore((s) => s.updateQuery);

  const selectedId = pane === 'primary' ? activeTabId : splitTabId;
  const [renamingId, setRenamingId] = useState<string | null>(null);
  const [draft, setDraft] = useState('');
  const [dragIndex, setDragIndex] = useState<number | null>(null);
  const [dropIndex, setDropIndex] = useState<number | null>(null);
  const inputRef = useRef<HTMLInputElement | null>(null);

  useEffect(() => {
    if (renamingId) inputRef.current?.select();
  }, [renamingId]);

  const startRename = (tab: EditorTab) => {
    setRenamingId(tab.id);
    setDraft(tab.title);
  };

  const commitRename = (tab: EditorTab) => {
    const name = draft.trim();
    setRenamingId(null);
    if (!name || name === tab.title) return;
    updateTab(tab.id, { title: name });
    if (tab.queryId) updateQuery(tab.queryId, { name });
  };

  const switchRelative = (delta: number) => {
    if (!tabs.length) return;
    const index = tabs.findIndex((tab) => tab.id === selectedId);
    const next = tabs[(index + delta + tabs.length) % tabs.length];
    if (next) setActiveTab(next.id, pane);
  };

  const addSplit = (direction: 'horizontal' | 'vertical') => {
    const other = tabs.find((tab) => tab.id !== activeTabId);
    if (!other) {
      newTab();
      return;
    }
    setSplitDirection(direction);
    setSplitTab(other.id);
  };

  return (
    <div className="db-tabbar" role="tablist" aria-label={pane === 'primary' ? 'Editor tabs' : 'Split view tabs'}>
      <div className="db-tabbar__tabs">
        {tabs.map((tab, index) => {
          const active = tab.id === selectedId;
          const dirty = tab.sql !== tab.savedSql;
          const dropClass =
            dropIndex === index && dragIndex !== null && dragIndex !== index
              ? dragIndex > index
                ? 'db-tabbar__tab--drop-before'
                : 'db-tabbar__tab--drop-after'
              : undefined;
          return (
            <div
              key={tab.id}
              role="tab"
              aria-selected={active}
              tabIndex={active ? 0 : -1}
              title={tab.title}
              draggable={renamingId !== tab.id}
              className={cx('db-tabbar__tab', active && 'db-tabbar__tab--active', dropClass)}
              onClick={() => setActiveTab(tab.id, pane)}
              onAuxClick={(e) => {
                if (e.button === 1) {
                  e.preventDefault();
                  closeTab(tab.id);
                }
              }}
              onDoubleClick={() => startRename(tab)}
              onKeyDown={(e) => {
                if (e.key === 'Enter' && renamingId !== tab.id) startRename(tab);
              }}
              onDragStart={() => setDragIndex(index)}
              onDragOver={(e) => {
                e.preventDefault();
                setDropIndex(index);
              }}
              onDragLeave={() => setDropIndex((current) => (current === index ? null : current))}
              onDrop={(e) => {
                e.preventDefault();
                if (dragIndex !== null && dragIndex !== index) moveTab(dragIndex, index);
                setDragIndex(null);
                setDropIndex(null);
              }}
              onDragEnd={() => {
                setDragIndex(null);
                setDropIndex(null);
              }}
            >
              <span className="db-tabbar__icon">
                <Icon name={tab.queryId ? 'file-code' : 'file'} size={14} />
              </span>
              {renamingId === tab.id ? (
                <input
                  ref={inputRef}
                  className="db-input db-input--small"
                  style={{ height: 22, padding: '0 4px' }}
                  value={draft}
                  aria-label="Rename tab"
                  onChange={(e) => setDraft(e.target.value)}
                  onClick={(e) => e.stopPropagation()}
                  onBlur={() => commitRename(tab)}
                  onKeyDown={(e) => {
                    e.stopPropagation();
                    if (e.key === 'Enter') commitRename(tab);
                    if (e.key === 'Escape') setRenamingId(null);
                  }}
                />
              ) : (
                <span className="db-tabbar__title">{tab.title}</span>
              )}
              <button
                type="button"
                aria-label={dirty ? `Close ${tab.title} (unsaved changes)` : `Close ${tab.title}`}
                className={cx('db-tabbar__close', dirty && 'db-tabbar__close--dirty')}
                onClick={(e) => {
                  e.stopPropagation();
                  closeTab(tab.id);
                }}
              >
                {dirty ? <span className="db-tabbar__dirty" /> : <Icon name="close" size={12} />}
              </button>
            </div>
          );
        })}
        <button type="button" className="db-tabbar__new" aria-label="New query" onClick={() => newTab()}>
          <Icon name="plus" />
        </button>
      </div>

      {pane === 'primary' ? (
        <div className="db-tabbar__actions">
          <Dropdown
            align="end"
            trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
              <button type="button" className="db-action" aria-label="Tab actions" aria-expanded={expanded} aria-haspopup={haspopup}>
                <Icon name="chevron-down" />
              </button>
            )}
          >
            <Menu>
              <MenuItem icon="history" label="Switch to recent tab" shortcut="Ctrl+E" onSelect={openRecentTab} />
              <MenuItem icon="chevron-left" label="Switch to left tab" onSelect={() => switchRelative(-1)} />
              <MenuItem icon="chevron-right" label="Switch to right tab" onSelect={() => switchRelative(1)} />
              <MenuSeparator />
              <MenuItem icon="close" label="Close all tabs" onSelect={closeAllTabs} />
              <MenuItem
                icon="close"
                label="Close current tab"
                shortcut="Ctrl+Alt+W"
                disabled={!activeTabId}
                onSelect={() => activeTabId && closeTab(activeTabId)}
              />
              <MenuSeparator />
              {splitTabId ? (
                <MenuItem icon="split-vertical" label="Close split view" onSelect={() => setSplitTab(null)} />
              ) : (
                <>
                  <MenuItem icon="split-vertical" label="Add split view" shortcut="Ctrl+Alt+\" onSelect={() => addSplit('horizontal')} />
                  <MenuItem icon="split-horizontal" label="Add vertical split view" onSelect={() => addSplit('vertical')} />
                </>
              )}
            </Menu>
          </Dropdown>
        </div>
      ) : null}
    </div>
  );
};
