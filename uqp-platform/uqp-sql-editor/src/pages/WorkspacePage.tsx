import React, { useEffect, useMemo, useState } from 'react';
import {
  Alert,
  Button,
  Dropdown,
  EmptyState,
  Field,
  IconButton,
  Input,
  Menu,
  MenuItem,
  MenuSeparator,
  Modal,
  Radio,
  SearchInput,
  toast,
} from '../components';
import { Icon, type IconName } from '../icons/Icon';
import { formatBytes, formatDateTime, formatRelativeTime } from '../lib/format';
import { useAppStore } from '../store/appStore';
import type { WorkspaceFile, WorkspaceFileType } from '../store/types';

const cx = (...parts: Array<string | false | null | undefined>) => parts.filter(Boolean).join(' ');

const TYPE_LABEL: Record<WorkspaceFileType, string> = {
  folder: 'Folder',
  query: 'Query',
  notebook: 'Notebook',
  dashboard: 'Dashboard',
  file: 'File',
};

const FILE_ICON: Record<WorkspaceFileType, IconName> = {
  folder: 'folder',
  query: 'file-code',
  notebook: 'notebook',
  dashboard: 'dashboard',
  file: 'file',
};

/**
 * Workspace：工作区文件浏览器。
 * 当前目录保存在 store 的 navParams.folder 里，根目录用 undefined 表示。
 */
export const WorkspacePage: React.FC = () => {
  const files = useAppStore((s) => s.files);
  const navFolder = useAppStore((s) => s.navParams.folder);
  const setNavParam = useAppStore((s) => s.setNavParam);
  const createFolder = useAppStore((s) => s.createFolder);
  const renameFile = useAppStore((s) => s.renameFile);
  const moveFile = useAppStore((s) => s.moveFile);
  const deleteFile = useAppStore((s) => s.deleteFile);
  const openQueryInTab = useAppStore((s) => s.openQueryInTab);
  const newTab = useAppStore((s) => s.newTab);

  const [query, setQuery] = useState('');
  const [newFolderOpen, setNewFolderOpen] = useState(false);
  const [newFolderName, setNewFolderName] = useState('');
  const [renameTarget, setRenameTarget] = useState<WorkspaceFile | null>(null);
  const [renameValue, setRenameValue] = useState('');
  const [moveTarget, setMoveTarget] = useState<WorkspaceFile | null>(null);
  const [moveParentId, setMoveParentId] = useState<string | null>(null);
  const [deleteTarget, setDeleteTarget] = useState<WorkspaceFile | null>(null);

  const currentFolder = useMemo(
    () => (navFolder ? files.find((file) => file.id === navFolder) : undefined),
    [files, navFolder],
  );

  // 目录被删掉之后回到根目录，避免停留在一个不存在的文件夹里。
  useEffect(() => {
    if (navFolder && !currentFolder) setNavParam('folder', undefined);
  }, [currentFolder, navFolder, setNavParam]);

  const trail = useMemo(() => {
    const chain: WorkspaceFile[] = [];
    let cursor = currentFolder;
    while (cursor) {
      chain.unshift(cursor);
      cursor = cursor.parentId ? files.find((file) => file.id === cursor?.parentId) : undefined;
    }
    return chain;
  }, [currentFolder, files]);

  const children = useMemo(
    () => files.filter((file) => file.parentId === (navFolder ?? null)),
    [files, navFolder],
  );

  const visible = useMemo(() => {
    const needle = query.trim().toLowerCase();
    const source = needle && !navFolder ? files : children;
    const filtered = needle
      ? source.filter((file) => file.name.toLowerCase().includes(needle))
      : source;
    return [...filtered].sort((a, b) => {
      if (a.type === 'folder' && b.type !== 'folder') return -1;
      if (b.type === 'folder' && a.type !== 'folder') return 1;
      return a.name.localeCompare(b.name);
    });
  }, [children, files, navFolder, query]);

  const openFile = (file: WorkspaceFile) => {
    if (file.type === 'folder') {
      setNavParam('folder', file.id);
      return;
    }
    if (file.type === 'query' && file.queryId) {
      openQueryInTab(file.queryId);
      return;
    }
    toast.info('Not available in this mock', `${file.type} files cannot be opened in this replica.`);
  };

  const onRowClick = (event: React.MouseEvent<HTMLTableRowElement>, file: WorkspaceFile) => {
    // 行内按钮（更多操作）自己处理点击。
    if ((event.target as HTMLElement).closest('button')) return;
    openFile(file);
  };

  const onRowKeyDown = (event: React.KeyboardEvent<HTMLTableRowElement>, file: WorkspaceFile) => {
    if (event.key !== 'Enter' && event.key !== ' ') return;
    // 行内按钮自己响应键盘事件。
    if ((event.target as HTMLElement).closest('button')) return;
    event.preventDefault();
    openFile(file);
  };

  const submitNewFolder = () => {
    const name = newFolderName.trim();
    if (!name) return;
    const folder = createFolder(navFolder ?? null, name);
    setNewFolderOpen(false);
    setNewFolderName('');
    if (folder) toast.success('Folder created', folder.path);
  };

  const submitRename = () => {
    const name = renameValue.trim();
    if (!renameTarget || !name) return;
    renameFile(renameTarget.id, name);
    setRenameTarget(null);
    setRenameValue('');
    toast.success('Renamed', name);
  };

  /** 移动目标里可以选择的目录（排除自身与自己的子目录）。 */
  const folderOptions = useMemo(() => {
    const excluded = new Set<string>();
    if (moveTarget?.type === 'folder') {
      excluded.add(moveTarget.id);
      for (const file of files) {
        if (file.path.startsWith(`${moveTarget.path}/`)) excluded.add(file.id);
      }
    }
    const depthOf = (file: WorkspaceFile): number => {
      let depth = 0;
      let parentId = file.parentId;
      while (parentId) {
        const parent = files.find((candidate) => candidate.id === parentId);
        if (!parent) break;
        depth += 1;
        parentId = parent.parentId;
      }
      return depth;
    };
    return files
      .filter((file) => file.type === 'folder' && !excluded.has(file.id))
      .map((file) => ({ file, depth: depthOf(file) }))
      .sort((a, b) => a.file.path.localeCompare(b.file.path));
  }, [files, moveTarget]);

  const submitMove = () => {
    if (!moveTarget) return;
    moveFile(moveTarget.id, moveParentId);
    const target = moveParentId ? files.find((file) => file.id === moveParentId) : undefined;
    setMoveTarget(null);
    toast.success('Moved', `${moveTarget.name} → ${target?.path ?? '/'}`);
  };

  const submitDelete = () => {
    if (!deleteTarget) return;
    deleteFile(deleteTarget.id);
    setDeleteTarget(null);
    toast.success('Deleted', deleteTarget.name);
  };

  const isEmpty = visible.length === 0;

  return (
    <div className="db-page">
      <header className="db-page__header">
        <div className="db-page__heading">
          <div className="db-page__title">Workspace</div>
          <nav aria-label="Folder path" className="db-breadcrumb db-workspace__path">
            <button
              type="button"
              className={cx('db-breadcrumb__item', 'db-breadcrumb__item--link')}
              onClick={() => setNavParam('folder', undefined)}
            >
              <Icon name="folder" size={14} />
              Workspace
            </button>
            {trail.map((folder) => (
              <React.Fragment key={folder.id}>
                <Icon name="chevron-right" size={12} />
                <button
                  type="button"
                  className={cx('db-breadcrumb__item', 'db-breadcrumb__item--link')}
                  onClick={() => setNavParam('folder', folder.id)}
                >
                  <Icon name="folder-open" size={14} />
                  {folder.name}
                </button>
              </React.Fragment>
            ))}
          </nav>
        </div>
        <div className="db-page__actions">
          <Button icon="folder-plus" onClick={() => setNewFolderOpen(true)}>
            New folder
          </Button>
          <Button variant="primary" icon="plus" onClick={() => newTab()}>
            Create query
          </Button>
        </div>
      </header>

      <div className="db-page__toolbar">
        <div className="db-page__search">
          <SearchInput
            value={query}
            onChange={setQuery}
            placeholder={navFolder ? 'Search this folder' : 'Search all files'}
            aria-label="Search workspace files"
          />
        </div>
      </div>

      <div className="db-page__body">
        {isEmpty ? (
          <EmptyState
            icon="folder"
            title={query ? 'No matches' : 'This folder is empty'}
            description={
              query
                ? `No file in the workspace matches “${query.trim()}”.`
                : 'Create a folder or a query to get started.'
            }
            actions={
              <div className="db-rowactions">
                <Button icon="folder-plus" onClick={() => setNewFolderOpen(true)}>
                  New folder
                </Button>
                <Button variant="primary" icon="plus" onClick={() => newTab()}>
                  Create query
                </Button>
              </div>
            }
          />
        ) : (
          <div className="db-page__tablewrap">
            <table className="db-table">
              <thead>
                <tr>
                  <th scope="col">Name</th>
                  <th scope="col">Type</th>
                  <th scope="col">Owner</th>
                  <th scope="col">Last modified</th>
                  <th scope="col">Size</th>
                  <th scope="col">
                    <span className="sr-only">Actions</span>
                  </th>
                </tr>
              </thead>
              <tbody>
                {visible.map((file) => (
                  <tr
                    key={file.id}
                    tabIndex={0}
                    className="db-table__row--clickable"
                    onClick={(event) => onRowClick(event, file)}
                    onKeyDown={(event) => onRowKeyDown(event, file)}
                  >
                    <td>
                      <span className="db-plaincell">
                        <Icon name={file.type === 'folder' ? 'folder' : FILE_ICON[file.type]} />
                        {file.name}
                      </span>
                    </td>
                    <td>{TYPE_LABEL[file.type]}</td>
                    <td>{file.owner}</td>
                    <td title={formatDateTime(file.updatedAt)}>{formatRelativeTime(file.updatedAt)}</td>
                    <td>{file.type === 'folder' ? '—' : formatBytes(file.size)}</td>
                    <td className="db-table__actions">
                      <Dropdown
                        align="end"
                        trigger={({ 'aria-expanded': open, 'aria-haspopup': hasPopup }) => (
                          <IconButton
                            icon="more-vertical"
                            label={`Actions for ${file.name}`}
                            aria-expanded={open}
                            aria-haspopup={hasPopup}
                          />
                        )}
                      >
                        <Menu>
                          <MenuItem icon="external-link" label="Open" onSelect={() => openFile(file)} />
                          <MenuItem
                            icon="edit"
                            label="Rename"
                            onSelect={() => {
                              setRenameTarget(file);
                              setRenameValue(file.name);
                            }}
                          />
                          <MenuItem
                            icon="folder"
                            label="Move to…"
                            onSelect={() => {
                              setMoveTarget(file);
                              setMoveParentId(file.parentId);
                            }}
                          />
                          <MenuSeparator />
                          <MenuItem
                            icon="trash"
                            label="Delete"
                            danger
                            onSelect={() => setDeleteTarget(file)}
                          />
                        </Menu>
                      </Dropdown>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </div>

      {/* ---------------- 新建文件夹 ---------------- */}
      <Modal
        open={newFolderOpen}
        onClose={() => setNewFolderOpen(false)}
        title="New folder"
        footer={
          <>
            <Button onClick={() => setNewFolderOpen(false)}>Cancel</Button>
            <Button variant="primary" onClick={submitNewFolder} disabled={!newFolderName.trim()}>
              Create
            </Button>
          </>
        }
      >
        <Field label="Folder name" required>
          <Input
            value={newFolderName}
            onChange={(event) => setNewFolderName(event.target.value)}
            placeholder="My folder"
            aria-label="Folder name"
          />
        </Field>
      </Modal>

      {/* ---------------- 重命名 ---------------- */}
      <Modal
        open={Boolean(renameTarget)}
        onClose={() => setRenameTarget(null)}
        title="Rename"
        footer={
          <>
            <Button onClick={() => setRenameTarget(null)}>Cancel</Button>
            <Button variant="primary" onClick={submitRename} disabled={!renameValue.trim()}>
              Rename
            </Button>
          </>
        }
      >
        <Field label="New name" required>
          <Input
            value={renameValue}
            onChange={(event) => setRenameValue(event.target.value)}
            aria-label="New name"
          />
        </Field>
      </Modal>

      {/* ---------------- 移动 ---------------- */}
      <Modal
        open={Boolean(moveTarget)}
        onClose={() => setMoveTarget(null)}
        title={moveTarget ? `Move “${moveTarget.name}”` : 'Move'}
        footer={
          <>
            <Button onClick={() => setMoveTarget(null)}>Cancel</Button>
            <Button variant="primary" onClick={submitMove} disabled={!moveTarget}>
              Move
            </Button>
          </>
        }
      >
        <div className="db-folderpicker" role="radiogroup" aria-label="Destination folder">
          <div className="db-folderpicker__item">
            <Radio
              checked={moveParentId === null}
              onChange={() => setMoveParentId(null)}
              label="Workspace root"
            />
          </div>
          {folderOptions.map(({ file, depth }) => (
            <div
              key={file.id}
              className="db-folderpicker__item"
              style={{ paddingLeft: 12 + depth * 16 }}
            >
              <Radio
                checked={moveParentId === file.id}
                onChange={() => setMoveParentId(file.id)}
                label={file.name}
              />
            </div>
          ))}
        </div>
        {folderOptions.length === 0 ? (
          <div className="db-page__hint">There is no other folder to move this item into.</div>
        ) : null}
      </Modal>

      {/* ---------------- 删除 ---------------- */}
      <Modal
        open={Boolean(deleteTarget)}
        onClose={() => setDeleteTarget(null)}
        title="Delete"
        footer={
          <>
            <Button onClick={() => setDeleteTarget(null)}>Cancel</Button>
            <Button variant="danger" onClick={submitDelete}>
              Delete
            </Button>
          </>
        }
      >
        <Alert tone="warning" title={`Delete “${deleteTarget?.name ?? ''}”?`}>
          {deleteTarget?.type === 'folder'
            ? 'Everything inside this folder is deleted as well, including saved queries. This cannot be undone.'
            : 'This item is removed from the workspace. This cannot be undone.'}
        </Alert>
      </Modal>
    </div>
  );
};
