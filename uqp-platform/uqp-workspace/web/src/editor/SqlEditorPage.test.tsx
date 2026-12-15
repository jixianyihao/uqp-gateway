import { renderToStaticMarkup } from 'react-dom/server';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { getWorkspaceBackend, setWorkspaceBackend } from '../api/backend';
import { httpWorkspaceBackend } from '../api/httpBackend';
import type { QueryResult } from '../api/WorkspaceBackend';
import { useAppStore } from '../store/appStore';
import type { EditorToolbarProps } from './EditorToolbar';
import { SqlEditorPage } from './SqlEditorPage';

const editor = vi.hoisted(() => ({ getText: vi.fn(), toolbar: vi.fn() }));
vi.mock('./MonacoEditor', () => ({
  MonacoEditor: ({ ref }: { ref: { current: unknown } }) => {
    ref.current = { getText: editor.getText };
    return null;
  },
}));
vi.mock('./EditorToolbar', () => ({
  EditorToolbar: ({ onRunAndDownload }: EditorToolbarProps) => {
    editor.toolbar(onRunAndDownload);
    return null;
  },
}));
vi.mock('./TabBar', () => ({ TabBar: () => null }));
vi.mock('./panels/CatalogPanel', () => ({ CatalogPanel: () => null }));
vi.mock('./OutputPanel', () => ({ OutputPanel: () => null }));

const original = useAppStore.getState();
const backend = getWorkspaceBackend();
const tab = original.tabs[0];
const latest = () => useAppStore.getState().tabs[0];
const result: QueryResult = {
  executionId: 'exec-original', statementIndex: 0, statementText: 'SELECT 1', durationMs: 1,
  columns: [{ name: 'n', type: 'int' }], rows: [[1]], rowCount: 1, truncated: false,
};

afterEach(() => {
  vi.restoreAllMocks();
  vi.clearAllMocks();
  vi.unstubAllGlobals();
  setWorkspaceBackend(backend);
  useAppStore.setState(original, true);
});

describe('SQL 编辑器运行结果归属', () => {
  it('运行并导出只下载本次成功回执，空 SQL 和部分失败都不会下载旧结果', async () => {
    setWorkspaceBackend(httpWorkspaceBackend);
    vi.spyOn(httpWorkspaceBackend, 'listHistory').mockResolvedValue([]);
    const execute = vi.spyOn(httpWorkspaceBackend, 'executeQuery').mockResolvedValue({ results: [result] });
    const download = vi.fn(async () => Response.json({}, { status: 403 }));
    vi.stubGlobal('fetch', download);
    renderToStaticMarkup(<SqlEditorPage />);
    const runAndDownload = editor.toolbar.mock.calls[0][0];
    editor.getText.mockReturnValue('SELECT 1');
    await runAndDownload('csv');
    expect(download).toHaveBeenCalledExactlyOnceWith(httpWorkspaceBackend.downloadUrl('exec-original', 'csv'),
      { credentials: 'same-origin' });
    editor.getText.mockReturnValue('   ');
    await runAndDownload('json');
    expect(execute).toHaveBeenCalledOnce();
    expect(download).toHaveBeenCalledOnce();
    execute.mockResolvedValue({ results: [result],
      error: { code: 'FAILED', message: '第二条失败', line: 2, column: 1, statementIndex: 1 } });
    editor.getText.mockReturnValue('SELECT 1; INVALID');
    await runAndDownload('tsv');
    expect(latest().run.phase).toBe('error');
    expect(download).toHaveBeenCalledOnce();
  });

  it.each([{ schema: 'other' }, { catalog: 'other' }, { warehouseId: null }])(
    '切换目标 %o 后清空结果和执行上下文，编辑文本或重复选择同一目标不清空',
    async (patch) => {
      vi.spyOn(backend, 'executeQuery').mockResolvedValue({ results: [result] });
      expect(await original.runTab(tab.id, { sql: 'SELECT 1' })).toBe(result);
      original.updateTab(tab.id, { sql: 'SELECT 2', schema: tab.schema, warehouseId: tab.warehouseId });
      expect(latest().run.results[0]).toBe(result);
      original.updateTab(tab.id, patch);
      expect(latest()).toMatchObject({ ...patch, sql: 'SELECT 2', run: { phase: 'idle', results: [], executedSql: '', error: null } });
    },
  );

  it('执行期间不切换目标，旧回执不能附到新库，重复运行不返回可下载结果', async () => {
    vi.spyOn(backend, 'executeQuery').mockResolvedValue({ results: [result] });
    const pending = original.runTab(tab.id, { sql: 'SELECT 1' });
    const duplicate = original.runTab(tab.id, { sql: 'SELECT 2' });
    original.updateTab(tab.id, { schema: 'other' });
    expect(latest().schema).toBe(tab.schema);
    expect(await duplicate).toBeUndefined();
    expect(await pending).toBe(result);
    expect(useAppStore.getState().history[0].schema).toBe(tab.schema);
    original.updateTab(tab.id, { schema: 'other' });
    expect(latest()).toMatchObject({ schema: 'other', run: { phase: 'idle', results: [] } });
  });

  it('更换数据源后不保留旧库的表变更审批错误', () => {
    original.setTabRun(tab.id, {
      phase: 'error', executedSql: 'DROP TABLE sales',
      error: { code: 'DDL_APPROVAL_REQUIRED', message: '需要审批', line: 1, column: 1, statementIndex: 0 },
    });
    const other = { ...original.warehouses[0], id: 'cid-10-other', tags: { catalog: 'other' } };
    useAppStore.setState({ warehouses: [...original.warehouses, other] });
    original.updateTab(tab.id, { warehouseId: other.id });
    expect(latest()).toMatchObject({
      warehouseId: other.id, catalog: 'other', schema: '',
      run: { phase: 'idle', executedSql: '', error: null },
    });
  });

  it('取消后到达的成功响应不能触发下载', async () => {
    vi.spyOn(backend, 'executeQuery').mockResolvedValue({ results: [result] });
    const pending = original.runTab(tab.id, { sql: 'SELECT 1' });
    original.cancelRun(tab.id);
    expect(await pending).toBeUndefined();
  });
});
