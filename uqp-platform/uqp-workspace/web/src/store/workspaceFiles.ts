import type { WorkspaceFile } from './types';

/** The folders API supplies identity and parent links, but no display path or query metadata. */
export type FolderRow = Pick<WorkspaceFile, 'id' | 'tenantId' | 'name' | 'parentId' | 'owner' | 'updatedAt'>
  & { type: 'folder' };

/** Resolve each parent chain by ID, independent of response order or duplicate folder names. */
export function withFilePaths(rows: readonly (WorkspaceFile | FolderRow)[]): WorkspaceFile[] {
  const files: WorkspaceFile[] = rows.map((row) => row.type === 'folder'
    ? { ...row, path: '', size: null, queryId: null }
    : { ...row, path: '' });
  const folders = folderIndex(files);
  for (const file of files) {
    if (file.path) continue;
    const chain: WorkspaceFile[] = [];
    const seen = new Set<string>();
    let cursor: WorkspaceFile = file;
    while (!cursor.path) {
      chain.push(cursor);
      seen.add(cursor.id);
      const parent = cursor.parentId ? folders.get(cursor.parentId) : undefined;
      // A missing parent or a legacy cycle must not hide the subtree or hang the browser.
      if (!parent || seen.has(parent.id)) {
        cursor.parentId = null;
        break;
      }
      cursor = parent;
    }
    let path = cursor.path;
    for (const item of chain.reverse()) {
      path += '/' + item.name;
      item.path = path;
    }
  }
  return files;
}

export function folderTrail(folders: Map<string, WorkspaceFile>, id?: string | null): WorkspaceFile[] {
  const trail: WorkspaceFile[] = [];
  const seen = new Set<string>();
  let folder = id ? folders.get(id) : undefined;
  while (folder && !seen.has(folder.id)) {
    seen.add(folder.id);
    trail.push(folder);
    folder = folder.parentId ? folders.get(folder.parentId) : undefined;
  }
  return trail.reverse();
}

export function folderIndex(files: WorkspaceFile[]) {
  return new Map(files.filter((file) => file.type === 'folder').map((file) => [file.id, file]));
}
