import { forwardRef, useEffect, useImperativeHandle, useRef } from 'react';
import * as monaco from 'monaco-editor/editor/editor.api';
// 仅按需引入 SQL 语法高亮与编辑器核心交互特性，剔除 TypeScript/CSS/HTML/JSON 等冗余语言包与 worker。
import 'monaco-editor/languages/definitions/sql/register';
import 'monaco-editor/editor/browser/coreCommands';
import 'monaco-editor/editor/browser/widget/codeEditor/codeEditorWidget';
import 'monaco-editor/editor/contrib/bracketMatching/browser/bracketMatching';
import 'monaco-editor/editor/contrib/clipboard/browser/clipboard';
import 'monaco-editor/editor/contrib/comment/browser/comment';
import 'monaco-editor/editor/contrib/contextmenu/browser/contextmenu';
import 'monaco-editor/editor/contrib/cursorUndo/browser/cursorUndo';
import 'monaco-editor/editor/contrib/find/browser/findController';
import 'monaco-editor/editor/contrib/folding/browser/folding';
import 'monaco-editor/editor/contrib/gotoError/browser/gotoError';
import 'monaco-editor/editor/contrib/hover/browser/hoverContribution';
import 'monaco-editor/editor/contrib/indentation/browser/indentation';
import 'monaco-editor/editor/contrib/lineSelection/browser/lineSelection';
import 'monaco-editor/editor/contrib/linesOperations/browser/linesOperations';
import 'monaco-editor/editor/contrib/multicursor/browser/multicursor';
import 'monaco-editor/editor/contrib/suggest/browser/suggestController';
import 'monaco-editor/editor/contrib/wordOperations/browser/wordOperations';
import 'monaco-editor/editor/common/standaloneStrings';
import 'monaco-editor/features/codicon/register';
// monaco-editor 0.58 的 exports 映射是 "./*" -> "./esm/vs/*.js"，所以这里用去掉 esm/vs 前缀的短路径。
import editorWorker from 'monaco-editor/editor/editor.worker?worker';
import { getWorkspaceBackend } from '../api/backend';
import type { CompletionItem, QueryError } from '../api/WorkspaceBackend';
import { useAppStore } from '../store/appStore';

const cx = (...parts: Array<string | false | null | undefined>) => parts.filter(Boolean).join(' ');

// 只用到 SQL，编辑器 worker 一个就够。
(self as unknown as { MonacoEnvironment: monaco.Environment }).MonacoEnvironment = {
  getWorker: () => new editorWorker(),
};

monaco.editor.defineTheme('uqp-light', {
  base: 'vs',
  inherit: true,
  rules: [
    { token: 'keyword', foreground: '0e538b', fontStyle: 'bold' },
    { token: 'string', foreground: '277c43' },
    { token: 'number', foreground: 'be501e' },
    { token: 'comment', foreground: '8a8a8a', fontStyle: 'italic' },
    { token: 'type', foreground: '694596' },
    { token: 'operator', foreground: '161616' },
    { token: 'identifier', foreground: '161616' },
  ],
  colors: {
    'editor.background': '#ffffff',
    'editor.foreground': '#161616',
    'editorLineNumber.foreground': '#a2a2a2',
    'editorLineNumber.activeForeground': '#6f6f6f',
    'editor.lineHighlightBackground': '#f7f7f7',
    'editor.lineHighlightBorder': '#00000000',
    'editor.selectionBackground': '#cde3ff',
    'editor.inactiveSelectionBackground': '#eef4fc',
    'editorCursor.foreground': '#161616',
    'editorIndentGuide.background1': '#f0f0f0',
    'editorIndentGuide.activeBackground1': '#d8d8d8',
    'editorGutter.background': '#ffffff',
    'editorWidget.background': '#ffffff',
    'editorWidget.border': '#ebebeb',
    'editorWidget.foreground': '#161616',
    'editorSuggestWidget.background': '#ffffff',
    'editorSuggestWidget.border': '#ebebeb',
    'editorSuggestWidget.foreground': '#161616',
    'editorSuggestWidget.selectedBackground': '#eef4fc',
    'editorSuggestWidget.highlightForeground': '#2272b4',
    'editorSuggestWidget.focusHighlightForeground': '#2272b4',
    'editorSuggestWidget.detailForeground': '#6f6f6f',
    'list.activeSelectionBackground': '#eef4fc',
    'list.activeSelectionForeground': '#161616',
    'list.focusBackground': '#eef4fc',
    'list.focusForeground': '#161616',
    'list.inactiveSelectionBackground': '#f7f7f7',
    'list.inactiveSelectionForeground': '#161616',
    'list.hoverBackground': '#f7f7f7',
    'list.hoverForeground': '#161616',
    'list.highlightForeground': '#2272b4',
    'editorHoverWidget.background': '#ffffff',
    'editorHoverWidget.border': '#ebebeb',
    'editorHoverWidget.foreground': '#161616',
    'scrollbarSlider.background': '#c4c4c466',
    'scrollbarSlider.hoverBackground': '#a3a3a399',
    'scrollbarSlider.activeBackground': '#a3a3a3cc',
    'editorOverviewRuler.border': '#00000000',
  },
});

const KIND_MAP: Record<CompletionItem['kind'], monaco.languages.CompletionItemKind> = {
  keyword: monaco.languages.CompletionItemKind.Keyword,
  function: monaco.languages.CompletionItemKind.Function,
  catalog: monaco.languages.CompletionItemKind.Module,
  schema: monaco.languages.CompletionItemKind.Folder,
  table: monaco.languages.CompletionItemKind.Struct,
  view: monaco.languages.CompletionItemKind.Interface,
  column: monaco.languages.CompletionItemKind.Field,
  snippet: monaco.languages.CompletionItemKind.Snippet,
};

/** 补全用的默认 catalog/schema，由当前聚焦的编辑器更新。 */
const completionContext = { catalog: 'samples', schema: 'tpch' };

monaco.languages.registerCompletionItemProvider('sql', {
  triggerCharacters: ['.'],
  async provideCompletionItems(model, position) {
    const sql = model.getValue();
    const offset = model.getOffsetAt(position);
    const tenantId = useAppStore.getState().tenantId;
    const items = await getWorkspaceBackend().completeSql(sql, offset, {
      tenantId,
      defaultCatalog: completionContext.catalog,
      defaultSchema: completionContext.schema,
    });
    const word = model.getWordUntilPosition(position);
    const range = new monaco.Range(position.lineNumber, word.startColumn, position.lineNumber, word.endColumn);
    return {
      suggestions: items.map((item) => ({
        label: item.label,
        kind: KIND_MAP[item.kind],
        detail: item.detail,
        insertText: item.insertText,
        sortText: item.sortText,
        range,
      })),
    };
  },
});

const models = new Map<string, monaco.editor.ITextModel>();
const modelToTab = new Map<monaco.editor.ITextModel, string>();
const viewStates = new Map<string, monaco.editor.ICodeEditorViewState>();

function getModel(tabId: string, value: string): monaco.editor.ITextModel {
  let model = models.get(tabId);
  if (!model) {
    model = monaco.editor.createModel(value, 'sql');
    models.set(tabId, model);
    modelToTab.set(model, tabId);
  }
  return model;
}

/** 标签关闭后释放对应的 model。 */
export function disposeEditorModel(tabId: string): void {
  const model = models.get(tabId);
  if (!model) return;
  modelToTab.delete(model);
  models.delete(tabId);
  viewStates.delete(tabId);
  model.dispose();
}

export type EditorAction = 'undo' | 'redo' | 'find' | 'comment' | 'selectAll';

const ACTION_IDS: Record<EditorAction, string> = {
  undo: 'undo',
  redo: 'redo',
  find: 'actions.find',
  comment: 'editor.action.commentLine',
  selectAll: 'editor.action.selectAll',
};

export interface MonacoEditorHandle {
  getText: () => string;
  getSelectionText: () => string;
  getCursorOffset: () => number;
  focus: () => void;
  insertText: (text: string) => void;
  setText: (text: string) => void;
  revealLine: (line: number) => void;
  layout: () => void;
  execute: (action: EditorAction) => void;
}

export interface MonacoEditorProps {
  tabId: string;
  value: string;
  onChange: (value: string) => void;
  catalog: string;
  schema: string;
  /** Ctrl+Enter。 */
  onRun?: () => void;
  /** Ctrl+S。 */
  onSave?: () => void;
  /** Ctrl+I。 */
  onGenerate?: () => void;
  onFocus?: () => void;
  focused?: boolean;
  /** 最近一次执行失败的行列错误信息，用于在编辑器内画红色波浪线标注。 */
  errorMarker?: QueryError | null;
  className?: string;
}

const FONT_FAMILY = 'ui-monospace, "Cascadia Mono", "SF Mono", Menlo, Consolas, "DejaVu Sans Mono", monospace';

export const MonacoEditor = forwardRef<MonacoEditorHandle, MonacoEditorProps>(function MonacoEditor(
  { tabId, value, onChange, catalog, schema, onRun, onSave, onGenerate, onFocus, focused, errorMarker, className },
  ref,
) {
  const hostRef = useRef<HTMLDivElement | null>(null);
  const editorRef = useRef<monaco.editor.IStandaloneCodeEditor | null>(null);
  const valueRef = useRef(value);
  valueRef.current = value;
  const catalogRef = useRef(catalog);
  catalogRef.current = catalog;
  const schemaRef = useRef(schema);
  schemaRef.current = schema;
  const callbacks = useRef({ onChange, onRun, onSave, onGenerate, onFocus });
  callbacks.current = { onChange, onRun, onSave, onGenerate, onFocus };

  useEffect(() => {
    const host = hostRef.current;
    if (!host) return;
    const editor = monaco.editor.create(host, {
      model: getModel(tabId, valueRef.current),
      theme: 'uqp-light',
      fontSize: 13,
      lineHeight: 20,
      fontFamily: FONT_FAMILY,
      minimap: { enabled: false },
      scrollBeyondLastLine: false,
      renderLineHighlight: 'line',
      lineNumbersMinChars: 3,
      glyphMargin: false,
      folding: true,
      tabSize: 2,
      insertSpaces: true,
      wordWrap: 'off',
      automaticLayout: true,
      fixedOverflowWidgets: true,
      padding: { top: 8, bottom: 8 },
      overviewRulerLanes: 0,
      hideCursorInOverviewRuler: true,
      scrollbar: { verticalScrollbarSize: 10, horizontalScrollbarSize: 10, useShadows: false },
      suggestOnTriggerCharacters: true,
      quickSuggestions: true,
      wordBasedSuggestions: 'off',
      parameterHints: { enabled: false },
      bracketPairColorization: { enabled: false },
      occurrencesHighlight: 'off',
      selectionHighlight: false,
      // 关闭实验性的 EditContext：隐藏 textarea 在各宿主与输入法下更稳。
      editContext: false,
      ariaLabel: 'SQL 编辑器',
    });
    editorRef.current = editor;

    editor.onDidChangeModelContent(() => {
      const model = editor.getModel();
      if (model) monaco.editor.setModelMarkers(model, 'uqp-sql', []);
      const next = editor.getValue();
      if (next !== valueRef.current) {
        valueRef.current = next;
        callbacks.current.onChange(next);
      }
    });
    editor.onDidFocusEditorText(() => {
      completionContext.catalog = catalogRef.current;
      completionContext.schema = schemaRef.current;
      callbacks.current.onFocus?.();
    });
    editor.addAction({
      id: 'uqp.runQuery',
      label: '执行 SQL',
      keybindings: [monaco.KeyMod.CtrlCmd | monaco.KeyCode.Enter],
      run: () => callbacks.current.onRun?.(),
    });
    editor.addAction({
      id: 'uqp.saveQuery',
      label: '保存 SQL',
      keybindings: [monaco.KeyMod.CtrlCmd | monaco.KeyCode.KeyS],
      run: () => callbacks.current.onSave?.(),
    });
    editor.addAction({
      id: 'uqp.generateSql',
      label: '打开 SQL 助手',
      keybindings: [monaco.KeyMod.CtrlCmd | monaco.KeyCode.KeyI],
      run: () => callbacks.current.onGenerate?.(),
    });

    return () => {
      const model = editor.getModel();
      const id = model ? modelToTab.get(model) : undefined;
      if (id) viewStates.set(id, editor.saveViewState() ?? ({} as monaco.editor.ICodeEditorViewState));
      editor.setModel(null);
      editor.dispose();
      editorRef.current = null;
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  // 切换标签：换 model 并恢复视图状态
  useEffect(() => {
    const editor = editorRef.current;
    if (!editor) return;
    const current = editor.getModel();
    if (current) {
      const id = modelToTab.get(current);
      if (id) viewStates.set(id, editor.saveViewState() ?? ({} as monaco.editor.ICodeEditorViewState));
    }
    const model = getModel(tabId, valueRef.current);
    if (editor.getModel() !== model) {
      editor.setModel(model);
      const state = viewStates.get(tabId);
      if (state) editor.restoreViewState(state);
    }
    completionContext.catalog = catalog;
    completionContext.schema = schema;
  }, [tabId, catalog, schema]);

  // 外部改写（例如版本回滚、生成 SQL）时同步到 model
  useEffect(() => {
    const model = editorRef.current?.getModel();
    if (model && model.getValue() !== value) {
      valueRef.current = value;
      model.setValue(value);
    }
  }, [value]);

  // 执行报错时在对应行列渲染 Monaco 行内红线标注（支持悬停查看中文诊断）
  useEffect(() => {
    const model = editorRef.current?.getModel();
    if (!model) return;
    if (!errorMarker || errorMarker.code === 'CANCELLED' || errorMarker.line <= 0) {
      monaco.editor.setModelMarkers(model, 'uqp-sql', []);
      return;
    }
    const lineCount = model.getLineCount();
    const line = Math.max(1, Math.min(errorMarker.line, lineCount));
    const maxCol = model.getLineMaxColumn(line);
    const startCol = Math.max(1, Math.min(errorMarker.column || 1, maxCol));
    monaco.editor.setModelMarkers(model, 'uqp-sql', [
      {
        severity: monaco.MarkerSeverity.Error,
        startLineNumber: line,
        startColumn: startCol,
        endLineNumber: line,
        endColumn: Math.max(startCol + 1, maxCol),
        message: `[${errorMarker.code}] ${errorMarker.message}`,
      },
    ]);
  }, [errorMarker, tabId]);

  useImperativeHandle(
    ref,
    () => ({
      getText: () => editorRef.current?.getValue() ?? valueRef.current,
      getSelectionText: () => {
        const editor = editorRef.current;
        const selection = editor?.getSelection();
        const model = editor?.getModel();
        if (!editor || !selection || !model || selection.isEmpty()) return '';
        return model.getValueInRange(selection);
      },
      getCursorOffset: () => {
        const editor = editorRef.current;
        const model = editor?.getModel();
        const position = editor?.getPosition();
        return model && position ? model.getOffsetAt(position) : 0;
      },
      focus: () => editorRef.current?.focus(),
      insertText: (text: string) => {
        const editor = editorRef.current;
        const selection = editor?.getSelection();
        if (!editor || !selection) return;
        editor.executeEdits('uqp', [{ range: selection, text, forceMoveMarkers: true }]);
        editor.focus();
      },
      setText: (text: string) => {
        const editor = editorRef.current;
        const model = editor?.getModel();
        if (!editor || !model) return;
        editor.executeEdits('uqp', [{ range: model.getFullModelRange(), text, forceMoveMarkers: true }]);
        editor.focus();
      },
      revealLine: (line: number) => editorRef.current?.revealLineInCenter(line),
      layout: () => editorRef.current?.layout(),
      execute: (action: EditorAction) => {
        const editor = editorRef.current;
        if (!editor) return;
        editor.trigger('toolbar', ACTION_IDS[action], null);
        editor.focus();
      },
    }),
    [],
  );

  return (
    <div
      ref={hostRef}
      className={cx('db-monaco-host', focused && 'db-monaco-host--focused', className)}
      onClick={() => {
        // 宿主页面未获得窗口焦点时（例如内嵌面板），浏览器会在点击后立刻补发 blur，
        // Monaco 会认为编辑器没有焦点而吞掉键入。这里在点击后补一次显式聚焦。
        window.setTimeout(() => {
          const editor = editorRef.current;
          const active = document.activeElement;
          if (editor && !editor.hasTextFocus() && active instanceof HTMLElement && active.classList.contains('inputarea')) {
            editor.focus();
          }
        }, 0);
      }}
    />
  );
});
