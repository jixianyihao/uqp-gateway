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
import { useSavedQueryRefresh } from '../lib/useSavedQueryRefresh';
import { useAppStore } from '../store/appStore';
import type { WorkspaceFile, WorkspaceFileType } from '../store/types';

const cx = (...parts: Array<string | false | null | undefined>) => parts.filter(Boolean).join(' ');

const TYPE_LABEL: Record<WorkspaceFileType, string> = {
  folder: '文件夹',
  query: 'SQL 查询',
  notebook: '笔记本',
  dashboard: '看板',
  file: '文件',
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
  const refreshQueries = useSavedQueryRefresh();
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
    toast.info('暂未开放', `${TYPE_LABEL[file.type]}类型文件将在后续阶段支持直接打开。`);
  };

  const onRowClick = (event: React.MouseEvent<HTMLTableRowElement>, file: WorkspaceFile) => {
    if ((event.target as HTMLElement).closest('button')) return;
    openFile(file);
  };

  const onRowKeyDown = (event: React.KeyboardEvent<HTMLTableRowElement>, file: WorkspaceFile) => {
    if (event.key !== 'Enter' && event.key !== ' ') return;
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
    if (folder) toast.success('已创建文件夹', folder.path);
  };

  const submitRename = () => {
    const name = renameValue.trim();
    if (!renameTarget || !name) return;
    renameFile(renameTarget.id, name);
    setRenameTarget(null);
    setRenameValue('');
    toast.success('已重命名', name);
  };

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
    toast.success('已移动', `${moveTarget.name} → ${target?.path ?? '/'}`);
  };

  const submitDelete = () => {
    if (!deleteTarget) return;
    deleteFile(deleteTarget.id);
    setDeleteTarget(null);
    toast.success('已删除', deleteTarget.name);
  };

  const isEmpty = visible.length === 0;

  return (
    <div className="db-page">
      <header className="db-page__header">
        <div className="db-page__heading">
          <div className="db-page__title">工作区文件</div>
          <nav aria-label="目录路径" className="db-breadcrumb db-workspace__path">
            <button
              type="button"
              className={cx('db-breadcrumb__item', 'db-breadcrumb__item--link')}
              onClick={() => setNavParam('folder', undefined)}
            >
              <Icon name="folder" size={14} />
              根目录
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
          <Button icon="refresh" onClick={() => void refreshQueries()}>
            刷新查询
          </Button>
          <Button icon="folder-plus" onClick={() => setNewFolderOpen(true)}>
            新建文件夹
          </Button>
          <Button variant="primary" icon="plus" onClick={() => newTab()}>
            新建查询
          </Button>
        </div>
      </header>

      <div className="db-page__toolbar">
        <div className="db-page__search">
          <SearchInput
            value={query}
            onChange={setQuery}
            placeholder={navFolder ? '搜索当前目录…' : '搜索工作区全部文件…'}
            aria-label="搜索工作区文件"
          />
        </div>
      </div>

      <div className="db-page__body">
        {isEmpty ? (
          <EmptyState
            icon="folder"
            title={query ? '没有匹配项' : '当前目录为空'}
            description={
              query
                ? `工作区中未找到包含「${query.trim()}」的文件或文件夹。`
                : '可以新建文件夹或 SQL 查询来组织本租户的数据分析资产。'
            }
            actions={
              <div className="db-rowactions">
                <Button icon="folder-plus" onClick={() => setNewFolderOpen(true)}>
                  新建文件夹
                </Button>
                <Button variant="primary" icon="plus" onClick={() => newTab()}>
                  新建查询
                </Button>
              </div>
            }
          />
        ) : (
          <div className="db-page__tablewrap">
            <table className="db-table">
              <thead>
                <tr>
                  <th scope="col">名称</th>
                  <th scope="col">类型</th>
                  <th scope="col">负责人</th>
                  <th scope="col">更新时间</th>
                  <th scope="col">大小</th>
                  <th scope="col">
                    <span className="sr-only">操作</span>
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
                    <td>{file.source === 'bd-cli' ? 'SQL 查询 · bd-cli' : TYPE_LABEL[file.type]}</td>
                    <td>{file.owner}</td>
                    <td title={formatDateTime(file.updatedAt)}>{formatRelativeTime(file.updatedAt)}</td>
                    <td>{file.type === 'folder' ? '—' : formatBytes(file.size)}</td>
                    <td className="db-table__actions">
                      <Dropdown
                        align="end"
                        trigger={({ 'aria-expanded': open, 'aria-haspopup': hasPopup }) => (
                          <IconButton
                            icon="more-vertical"
                            label={`${file.name} 的操作菜单`}
                            aria-expanded={open}
                            aria-haspopup={hasPopup}
                          />
                        )}
                      >
                        <Menu>
                          <MenuItem icon="external-link" label="打开" onSelect={() => openFile(file)} />
                          <MenuItem
                            icon="edit"
                            label="重命名"
                            onSelect={() => {
                              setRenameTarget(file);
                              setRenameValue(file.name);
                            }}
                          />
                          <MenuItem
                            icon="folder"
                            label="移动到…"
                            onSelect={() => {
                              setMoveTarget(file);
                              setMoveParentId(file.parentId);
                            }}
                          />
                          <MenuSeparator />
                          <MenuItem
                            icon="trash"
                            label="删除"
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
        title="新建文件夹"
        footer={
          <>
            <Button onClick={() => setNewFolderOpen(false)}>取消</Button>
            <Button variant="primary" onClick={submitNewFolder} disabled={!newFolderName.trim()}>
              创建
            </Button>
          </>
        }
      >
        <Field label="文件夹名称" required>
          <Input
            value={newFolderName}
            onChange={(event) => setNewFolderName(event.target.value)}
            placeholder="例如：月度营收分析"
            aria-label="文件夹名称"
          />
        </Field>
      </Modal>

      {/* ---------------- 重命名 ---------------- */}
      <Modal
        open={Boolean(renameTarget)}
        onClose={() => setRenameTarget(null)}
        title="重命名"
        footer={
          <>
            <Button onClick={() => setRenameTarget(null)}>取消</Button>
            <Button variant="primary" onClick={submitRename} disabled={!renameValue.trim()}>
              确定
            </Button>
          </>
        }
      >
        <Field label="新名称" required>
          <Input
            value={renameValue}
            onChange={(event) => setRenameValue(event.target.value)}
            aria-label="新名称"
          />
        </Field>
      </Modal>

      {/* ---------------- 移动 ---------------- */}
      <Modal
        open={Boolean(moveTarget)}
        onClose={() => setMoveTarget(null)}
        title={moveTarget ? `移动「${moveTarget.name}」` : '移动'}
        footer={
          <>
            <Button onClick={() => setMoveTarget(null)}>取消</Button>
            <Button variant="primary" onClick={submitMove} disabled={!moveTarget}>
              确定移动
            </Button>
          </>
        }
      >
        <div className="db-folderpicker" role="radiogroup" aria-label="目标文件夹">
          <div className="db-folderpicker__item">
            <Radio
              checked={moveParentId === null}
              onChange={() => setMoveParentId(null)}
              label="工作区根目录"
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
          <div className="db-page__hint">当前没有其他可移入的目标文件夹。</div>
        ) : null}
      </Modal>

      {/* ---------------- 删除 ---------------- */}
      <Modal
        open={Boolean(deleteTarget)}
        onClose={() => setDeleteTarget(null)}
        title="删除确认"
        footer={
          <>
            <Button onClick={() => setDeleteTarget(null)}>取消</Button>
            <Button variant="danger" onClick={submitDelete}>
              确认删除
            </Button>
          </>
        }
      >
        <Alert tone="warning" title={`确定删除「${deleteTarget?.name ?? ''}」吗？`}>
          {deleteTarget?.type === 'folder'
            ? '删除文件夹将同时删除其下的所有子目录与已保存查询，此操作无法撤销。'
            : '该文件将从工作区永久移除，此操作无法撤销。'}
        </Alert>
      </Modal>
    </div>
  );
};
