import React, { useMemo, useState } from 'react';
import { Button, IconButton, Input, SearchInput, Tooltip, Tree, toast, type TreeNode } from '../../components';
import type { IconName } from '../../icons/Icon';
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
    toast.success('Folder created', name);
  };

  return (
    <SidePanel
      title="Workspace"
      icon="folder"
      onClose={() => setLeftPanel(null)}
      toolbar={
        <>
          <SearchInput size="small" value={filter} onChange={setFilter} placeholder="Search files" aria-label="Search workspace files" />
          <Tooltip content="New folder">
            <IconButton icon="folder-plus" label="New folder" size="small" onClick={() => setCreating((v) => !v)} />
          </Tooltip>
          <Tooltip content="New query">
            <IconButton icon="plus" label="New query" size="small" onClick={() => newTab()} />
          </Tooltip>
          <Tooltip content="Open Workspace">
            <IconButton icon="arrow-up-right" label="Open Workspace" size="small" onClick={() => navigate('workspace')} />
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
            placeholder="Folder name"
            aria-label="Folder name"
            onChange={(e) => setFolderName(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === 'Enter') create();
              if (e.key === 'Escape') setCreating(false);
            }}
          />
          <Button size="small" variant="primary" disabled={!folderName.trim()} onClick={create}>
            Create
          </Button>
        </div>
      ) : null}

      <Tree
        ariaLabel="Workspace files"
        nodes={nodes}
        expandedIds={expandedIds}
        onExpandedChange={setExpanded}
        selectedId={selectedId}
        emptyText={normalizedFilter ? 'No files match the search.' : 'This workspace is empty.'}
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
                  label={`Open ${file.name}`}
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
