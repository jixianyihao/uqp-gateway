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
import { folderIndex, folderTrail } from '../store/workspaceFiles';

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
  const refreshQueries = useSavedQueryRefresh(undefined, true);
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

  const folders = useMemo(() => folderIndex(files), [files]);
  const currentFolder = navFolder ? folders.get(navFolder) : undefined;

  // 目录被删掉之后回到根目录，避免停留在一个不存在的文件夹里。
  useEffect(() => {
    if (navFolder && !currentFolder) setNavParam('folder', undefined);
  }, [currentFolder, navFolder, setNavParam]);

  const trail = useMemo(() => folderTrail(folders, navFolder), [folders, navFolder]);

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

  const submitNewFolder = async () => {
    const name = newFolderName.trim();
    if (!name) return;
    setNewFolderOpen(false);
    setNewFolderName('');
    const folder = await createFolder(navFolder ?? null, name);
    if (folder) toast.success('已创建文件夹', folder.path);
  };

  const submitRename = async () => {
    const name = renameValue.trim();
    if (!renameTarget || !name) return;
    setRenameTarget(null);
    setRenameValue('');
    if (await renameFile(renameTarget.id, name)) toast.success('已重命名', name);
  };

  const folderOptions = useMemo(() => {
    if (!moveTarget) return [];
    return Array.from(folders.values())
      .map((file) => ({ file, chain: folderTrail(folders, file.id) }))
      .filter(({ chain }) => !chain.some((item) => item.id === moveTarget.id))
      .map(({ file, chain }) => ({ file, depth: chain.length - 1 }))
      .sort((a, b) => a.file.path.localeCompare(b.file.path));
  }, [folders, moveTarget]);

  const submitMove = async () => {
    if (!moveTarget) return;
    const target = moveParentId ? folders.get(moveParentId) : undefined;
    setMoveTarget(null);
    if (!await moveFile(moveTarget.id, moveParentId)) return;
    toast.success('已移动', `${moveTarget.name} → ${target?.path ?? '/'}`);
  };

  const submitDelete = async () => {
    if (!deleteTarget) return;
    setDeleteTarget(null);
    if (await deleteFile(deleteTarget.id)) toast.success('已删除', deleteTarget.name);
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
            刷新目录和查询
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
            <Button variant="primary" onClick={submitMove} disabled={!moveTarget || moveTarget.parentId === moveParentId}>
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
            ? '只删除当前文件夹。直属子文件夹和查询将移至工作区根目录，子文件夹中的内容保留。'
            : '该文件将从工作区永久移除，此操作无法撤销。'}
        </Alert>
      </Modal>
    </div>
  );
};
