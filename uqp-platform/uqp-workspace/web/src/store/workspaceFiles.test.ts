import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { getWorkspaceBackend, setWorkspaceBackend } from '../api/backend';
import { httpWorkspaceBackend } from '../api/httpBackend';
import { toast } from '../components/Toast';
import { buildNodes } from '../editor/panels/WorkspacePanel';
import { useAppStore } from './appStore';
import { SEED_QUERIES } from './seed';
import { folderIndex, folderTrail, withFilePaths, type FolderRow } from './workspaceFiles';

const backend = getWorkspaceBackend();
const original = useAppStore.getState();
const state = useAppStore.getState;
const file = (id: string) => state().files.find((item) => item.id === id);
const folder = (id: string, parentId: string | null, name: string): FolderRow => ({
  id, name, parentId, tenantId: 'demo', owner: 'alice', type: 'folder', updatedAt: '2026-01-01T00:00:00Z',
});
// The HTTP response is sorted by name, not by parentage. Two folders can have the same name.
const folders = [folder('child', 'root', '二级'), folder('root', null, '共享'), folder('other', null, '共享')];
const nested = { ...SEED_QUERIES[0], id: 'nested', name: '深层查询', folderId: 'child', tenantId: 'demo' };
const direct = { ...nested, id: 'direct', name: '直属查询', folderId: 'root' };

beforeEach(async () => {
  setWorkspaceBackend(httpWorkspaceBackend);
  vi.stubGlobal('fetch', vi.fn(async (url: string) => {
    if (url.endsWith('/bootstrap')) return Response.json({ account: 'alice', tenantId: 'demo' });
    if (url.endsWith('/folders')) return Response.json({ folders });
    if (url.endsWith('/queries')) return Response.json({ queries: [direct, nested] });
    return Response.json({});
  }));
  await original.bootstrapFromServer();
});

afterEach(() => {
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
  setWorkspaceBackend(backend);
  useAppStore.setState(original, true);
});

describe('Workspace folder and query paths', () => {
  it('hydrates pathless folders, searches by ancestry and refreshes without changing unsaved tabs', async () => {
    expect(file('child')).toMatchObject({ path: '/共享/二级', size: null, queryId: null });
    expect(file('qf-nested')?.path).toBe('/共享/二级/深层查询');
    expect(buildNodes(state().files, null, '深层')).toMatchObject([
      { id: 'root', children: [{ id: 'child', children: [{ id: 'qf-nested' }] }] },
    ]);
    const id = state().openQueryInTab(nested.id)!;
    state().updateTab(id, { sql: 'SELECT unsaved' });
    const tabs = state().tabs;
    await state().refreshSavedQueries();
    expect(file('qf-nested')?.path).toBe('/共享/二级/深层查询');
    vi.spyOn(httpWorkspaceBackend, 'listFolders').mockResolvedValue([folders[0], folder('root', null, '已改名')]);
    await state().refreshSavedQueries(true);
    expect(file('qf-nested')?.path).toBe('/已改名/二级/深层查询');
    expect(file('other')).toBeUndefined();
    expect(state().tabs).toBe(tabs);
  });

  it('renames and moves by ID, refusing descendant moves before sending a request', async () => {
    const update = vi.spyOn(httpWorkspaceBackend, 'updateFolder').mockResolvedValue();
    vi.spyOn(toast, 'error').mockReturnValue('');
    expect(await state().moveFile('root', 'child')).toBe(false);
    expect(await state().moveFile('root', 'root')).toBe(false);
    expect(await state().moveFile('root', 'unknown')).toBe(false);
    expect(update).not.toHaveBeenCalled();
    await state().renameFile('root', '改名');
    expect(file('qf-nested')?.path).toBe('/改名/二级/深层查询');
    expect(file('other')?.path).toBe('/共享');
    await state().moveFile('root', 'other');
    expect(update).toHaveBeenLastCalledWith('root', { parentId: 'other' });
    expect(file('qf-nested')?.path).toBe('/共享/改名/二级/深层查询');
    const queryUpdate = vi.spyOn(httpWorkspaceBackend, 'updateQuery').mockResolvedValue({ ...nested, folderId: null });
    await state().moveFile('qf-nested', null);
    expect(queryUpdate).toHaveBeenCalledWith('nested', { folderId: null });
    expect(file('qf-nested')).toMatchObject({ parentId: null, path: '/深层查询' });
    expect(state().queries.find((query) => query.id === 'nested')?.folderId).toBeNull();
  });

  it('promotes only direct children on deletion and preserves open queries, recents and drafts', async () => {
    const remove = vi.spyOn(httpWorkspaceBackend, 'deleteFolder').mockResolvedValue();
    const removeQuery = vi.spyOn(httpWorkspaceBackend, 'deleteQuery');
    const id = state().openQueryInTab(direct.id)!;
    state().updateTab(id, { sql: 'SELECT unsaved' });
    const { tabs, recents } = state();
    expect(await state().deleteFile('root')).toBe(true);
    expect(remove).toHaveBeenCalledWith('root');
    expect(removeQuery).not.toHaveBeenCalled();
    expect(file('root')).toBeUndefined();
    expect(file('child')).toMatchObject({ parentId: null, path: '/二级' });
    expect(file('qf-direct')).toMatchObject({ parentId: null, path: '/直属查询' });
    expect(file('qf-nested')).toMatchObject({ parentId: 'child', path: '/二级/深层查询' });
    expect(state().queries).toEqual([{ ...direct, folderId: null }, nested]);
    expect(state().tabs).toBe(tabs);
    expect(state().recents).toBe(recents);
  });

  it('keeps the tree intact on rejection and ignores a refresh that predates a move', async () => {
    vi.spyOn(toast, 'error').mockReturnValue('');
    vi.spyOn(httpWorkspaceBackend, 'deleteFolder').mockRejectedValue(new Error('无权限'));
    const before = state();
    expect(await before.deleteFile('root')).toBe(false);
    expect(state()).toBe(before);
    let release!: (value: FolderRow[]) => void;
    const delayed = new Promise<FolderRow[]>((resolve) => { release = resolve; });
    vi.spyOn(httpWorkspaceBackend, 'listFolders').mockReturnValue(delayed);
    const pending = state().refreshSavedQueries(true);
    await state().moveFile('child', null);
    release(folders);
    await pending;
    expect(file('qf-nested')?.path).toBe('/二级/深层查询');
  });

  it('uses confirmed IDs for new folders and retains nested paths after copying a query', async () => {
    vi.spyOn(httpWorkspaceBackend, 'createFolder').mockResolvedValue(folder('new', 'child', '三级'));
    expect(await state().createFolder('child', '三级')).toMatchObject({ id: 'new', path: '/共享/二级/三级' });
    vi.spyOn(httpWorkspaceBackend, 'createQuery').mockResolvedValue({ ...nested, id: 'copy', name: '副本' });
    state().duplicateQuery(nested.id);
    await vi.waitFor(() => expect(file('qf-copy')?.path).toBe('/共享/二级/副本'));
  });

  it('keeps orphaned and cyclic folders reachable without changing the HTTP rows', () => {
    const rows = [folder('a', 'b', 'A'), folder('b', 'a', 'B'), folder('c', 'missing', 'C')];
    const files = withFilePaths(rows);
    expect(files.map((f) => f.path)).toEqual(['/B/A', '/B', '/C']);
    expect(folderTrail(folderIndex(files), 'a').map((f) => f.id)).toEqual(['b', 'a']);
    expect(rows[1].parentId).toBe('a');
  });
});
