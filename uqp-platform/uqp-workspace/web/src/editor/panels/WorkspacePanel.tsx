import React, { useMemo, useState } from 'react';
import { Button, IconButton, Input, SearchInput, Tooltip, Tree, toast, type TreeNode } from '../../components';
import type { IconName } from '../../icons/Icon';
import { useSavedQueryRefresh } from '../../lib/useSavedQueryRefresh';
import { useAppStore } from '../../store/appStore';
import type { WorkspaceFile } from '../../store/types';
import { SidePanel } from './SidePanel';

const TYPE_ICON: Record<WorkspaceFile['type'], IconName> = {
  folder: 'folder',
  query: 'file-code',
  notebook: 'notebook',
  dashboard: 'dashboard',
  file: 'file',
};

function buildNodes(files: WorkspaceFile[], parentId: string | null, filter: string): TreeNode[] {
  const children = files.filter((file) => file.parentId === parentId);
  const visible = filter
    ? children.filter((file) => {
        if (file.name.toLowerCase().includes(filter)) return true;
        // 保留包含匹配项的文件夹
        if (file.type !== 'folder') return false;
        return files.some((other) => other.path.startsWith(`${file.path}/`) && other.name.toLowerCase().includes(filter));
      })
    : children;
  return visible
    .sort((a, b) => {
      if (a.type === 'folder' && b.type !== 'folder') return -1;
      if (a.type !== 'folder' && b.type === 'folder') return 1;
      return a.name.localeCompare(b.name);
    })
    .map((file) => ({
      id: file.id,
      label: file.name,
      icon: TYPE_ICON[file.type],
      expandedIcon: file.type === 'folder' ? 'folder-open' : undefined,
      children: file.type === 'folder' ? buildNodes(files, file.id, filter) : undefined,
    }));
}

export const WorkspacePanel: React.FC = () => {
  useSavedQueryRefresh();
  const files = useAppStore((s) => s.files);
  const openQueryInTab = useAppStore((s) => s.openQueryInTab);
  const newTab = useAppStore((s) => s.newTab);
  const createFolder = useAppStore((s) => s.createFolder);
  const navigate = useAppStore((s) => s.navigate);
  const setLeftPanel = useAppStore((s) => s.setLeftPanel);

  const [filter, setFilter] = useState('');
  const [expanded, setExpanded] = useState<string[]>(['f-shared', 'f-users', 'f-you']);
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const [creating, setCreating] = useState(false);
  const [folderName, setFolderName] = useState('');

  const normalizedFilter = filter.trim().toLowerCase();
  const nodes = useMemo(() => buildNodes(files, null, normalizedFilter), [files, normalizedFilter]);
  const expandedIds = normalizedFilter ? files.map((file) => file.id) : expanded;

  const create = () => {
    const name = folderName.trim();
    if (!name) return;
    const selected = files.find((file) => file.id === selectedId);
    const parentId = selected?.type === 'folder' ? selected.id : (selected?.parentId ?? null);
    createFolder(parentId, name);
    setFolderName('');
    setCreating(false);
    toast.success('文件夹已创建', name);
  };

  return (
    <SidePanel
      title="工作区文件"
      icon="folder"
      onClose={() => setLeftPanel(null)}
      toolbar={
        <>
          <SearchInput size="small" value={filter} onChange={setFilter} placeholder="搜索文件与查询" aria-label="搜索工作区文件" />
          <Tooltip content="新建文件夹">
            <IconButton icon="folder-plus" label="新建文件夹" size="small" onClick={() => setCreating((v) => !v)} />
          </Tooltip>
          <Tooltip content="新建查询">
            <IconButton icon="plus" label="新建查询" size="small" onClick={() => newTab()} />
          </Tooltip>
          <Tooltip content="打开完整工作区">
            <IconButton icon="arrow-up-right" label="打开完整工作区" size="small" onClick={() => navigate('workspace')} />
          </Tooltip>
        </>
      }
    >
      {creating ? (
        <div className="row gap-1" style={{ padding: '0 0 8px' }}>
          <Input
            size="small"
            autoFocus
            value={folderName}
            placeholder="请输入文件夹名称"
            aria-label="文件夹名称"
            onChange={(e) => setFolderName(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === 'Enter') create();
              if (e.key === 'Escape') setCreating(false);
            }}
          />
          <Button size="small" variant="primary" disabled={!folderName.trim()} onClick={create}>
            创建
          </Button>
        </div>
      ) : null}

      <Tree
        ariaLabel="工作区文件"
        nodes={nodes}
        expandedIds={expandedIds}
        onExpandedChange={setExpanded}
        selectedId={selectedId}
        emptyText={normalizedFilter ? '未找到匹配的文件。' : '当前工作区暂无文件。'}
        onSelect={(node) => setSelectedId(node.id)}
        onDoubleClick={(node) => {
          const file = files.find((item) => item.id === node.id);
          if (file?.type === 'query' && file.queryId) openQueryInTab(file.queryId);
        }}
        renderLabel={(node) => {
          const file = files.find((item) => item.id === node.id);
          if (file?.type === 'query' && file.queryId) {
            return (
              <span className="row" style={{ minWidth: 0 }}>
                <span className="truncate">{node.label}</span>
                <span className="spacer" />
                <IconButton
                  icon="terminal"
                  label={`打开 ${file.name}`}
                  size="small"
                  onClick={(e) => {
                    e.stopPropagation();
                    if (file.queryId) openQueryInTab(file.queryId);
                  }}
                />
              </span>
            );
          }
          return node.label;
        }}
      />
    </SidePanel>
  );
};
