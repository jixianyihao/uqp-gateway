/**
 * Playground（`/ml/playground`）的 mock 数据与本地状态。
 *
 * 结构按 `.refs/playground.md` 对齐：模型选择默认 `GPT OSS 120B`，工具目录在 `system.ai` 下，
 * 示例工具 `get_distance_between_locations`，示例提示词 `"Calculate the 15th Fibonacci number"`。
 *
 * 助手回复是纯 mock 规则生成的（不含任何网络请求），`buildAssistantReply` 里的规则
 * 只覆盖参考页里出现的示例，其余输入走通用回复。
 */

import { create } from 'zustand';

/* ------------------------------------------------------------------ 模型 */

export interface PlaygroundModel {
  id: string;
  name: string;
}

export const PLAYGROUND_MODELS: PlaygroundModel[] = [
  { id: 'databricks-gpt-oss-120b', name: 'GPT OSS 120B' },
  { id: 'databricks-dbrx-instruct', name: 'DBRX Instruct' },
  { id: 'databricks-llama-3-3-70b-instruct', name: 'Llama 3.3 70B Instruct' },
  { id: 'databricks-claude-sonnet-4-5', name: 'Claude Sonnet 4.5' },
  { id: 'databricks-gemini-2-5-pro', name: 'Gemini 2.5 Pro' },
  { id: 'databricks-qwen3-235b', name: 'Qwen3 235B' },
];

/** 参考页实测的默认模型。 */
export const DEFAULT_MODEL_ID = 'databricks-gpt-oss-120b';

export const modelName = (id: string): string =>
  PLAYGROUND_MODELS.find((model) => model.id === id)?.name ?? id;

/* ------------------------------------------------------------------ 工具 */

export interface PlaygroundTool {
  id: string;
  title: string;
  description: string;
  /** 目录自带工具（`system.ai.*`）还是用户自建工具。 */
  builtin: boolean;
}

export const TOOL_CATALOG: PlaygroundTool[] = [
  {
    id: 'system.ai.python_exec',
    title: 'Python execution',
    description: 'Execute Python code in a sandboxed Databricks environment.',
    builtin: true,
  },
  {
    id: 'system.ai.web_search',
    title: 'Web search',
    description: 'Search the web and return the most relevant pages.',
    builtin: true,
  },
  {
    id: 'system.ai.sql_query',
    title: 'SQL query',
    description: 'Run SQL queries against Unity Catalog tables.',
    builtin: true,
  },
  {
    id: 'system.ai.vector_search',
    title: 'Vector search',
    description: 'Look up relevant documents in a vector index.',
    builtin: true,
  },
  {
    id: 'get_distance_between_locations',
    title: 'Get distance between locations',
    description: 'Return the distance in miles between two locations.',
    builtin: true,
  },
];

/* ------------------------------------------------------------------ 端点 */

export interface PlaygroundEndpoint {
  id: string;
  name: string;
  model: string;
  createdAt: string;
}

const INITIAL_ENDPOINTS: PlaygroundEndpoint[] = [
  {
    id: 'ep-1',
    name: 'databricks-gpt-oss-120b',
    model: DEFAULT_MODEL_ID,
    createdAt: new Date(Date.now() - 6 * 3600_000).toISOString(),
  },
];

/* ------------------------------------------------------------------ 对话 */

export interface PlaygroundMessage {
  id: string;
  role: 'user' | 'assistant';
  content: string;
  createdAt: string;
}

/** 参考页「Start with an example」里的示例与提示词。 */
export interface PlaygroundExample {
  id: string;
  icon: 'function' | 'file-text';
  title: string;
  description: string;
  /** 点击 `Try` 时填进输入框的提示词。 */
  prompt: string;
  tool?: string;
}

export const PLAYGROUND_EXAMPLES: PlaygroundExample[] = [
  {
    id: 'function-calling',
    icon: 'function',
    title: 'Function calling',
    description: 'What is the distance in miles between San Francisco and New York?',
    prompt: 'What is the distance in miles between San Francisco and New York?',
    tool: 'get_distance_between_locations',
  },
  {
    id: 'summarization',
    icon: 'file-text',
    title: 'Summarization',
    description: 'You will be provided with a document and asked to summarize it.',
    prompt: 'Summarize the document I provide.',
  },
  {
    id: 'document-qa',
    icon: 'file-text',
    title: 'Document Q&A',
    description: 'You will be provided with a document and asked a question about it.',
    prompt: 'Answer my question about the document I provide.',
  },
];

/** 参考页「Prototype an Agent」示例条里的提示词与工具。 */
export const PROTOTYPE_PROMPT = 'Calculate the 15th Fibonacci number';
export const PROTOTYPE_TOOL = 'system.ai.python_exec';

/* ------------------------------------------------------------------ 回复规则 */

/** 纯 mock：按输入关键词生成一条助手回复。 */
export function buildAssistantReply(prompt: string, model: string, tools: string[]): string {
  const text = prompt.trim();
  const lower = text.toLowerCase();
  const name = modelName(model);
  const toolNote =
    tools.length > 0
      ? `Tools available for this run: ${tools.join(', ')}.`
      : 'No tools are enabled for this run.';

  if (lower.includes('fibonacci')) {
    return [
      'The 15th Fibonacci number is 610.',
      '',
      `I evaluated the sequence with the \`${PROTOTYPE_TOOL}\` tool:`,
      '',
      'def fib(n):',
      '    a, b = 0, 1',
      '    for _ in range(n):',
      '        a, b = b, a + b',
      '    return a',
      '',
      'fib(15) -> 610',
      '',
      `Answered with ${name}. ${toolNote}`,
    ].join('\n');
  }

  if (lower.includes('distance')) {
    return [
      'The distance between San Francisco and New York is about 2,569 miles (4,135 km).',
      '',
      'The `get_distance_between_locations` tool returned the great-circle distance between the two coordinates.',
      '',
      `Answered with ${name}. ${toolNote}`,
    ].join('\n');
  }

  if (lower.includes('summar')) {
    return [
      'Here is a summary of the document you provided:',
      '',
      '- The document introduces a Databricks workspace and its main product areas.',
      '- It walks through creating a serving endpoint and querying it from the playground.',
      '- It ends with the recommended next steps for monitoring and governance.',
      '',
      `Answered with ${name}. ${toolNote}`,
    ].join('\n');
  }

  if (lower.includes('document') && (lower.includes('question') || lower.includes('answer'))) {
    return [
      'Based on the document you provided, the answer is as follows:',
      '',
      '- The document describes the end-to-end flow of the platform, from ingestion to serving.',
      '- Each step links to the section of the documentation that covers it in more detail.',
      '',
      `Answered with ${name}. ${toolNote}`,
    ].join('\n');
  }

  return [
    `You said: "${text}"`,
    '',
    `${name} is ready. Describe what the agent should do, or pick a tool to make it act on your behalf.`,
    '',
    toolNote,
  ].join('\n');
}

/* ------------------------------------------------------------------ 代码片段 */

export type CodeLanguage = 'python' | 'javascript' | 'curl';

export const CODE_LANGUAGES: Array<{ id: CodeLanguage; label: string }> = [
  { id: 'python', label: 'Python' },
  { id: 'javascript', label: 'JavaScript' },
  { id: 'curl', label: 'cURL' },
];

/** `Get code` 菜单里的代码片段。 */
export function buildCodeSnippet(
  language: CodeLanguage,
  endpointName: string,
  tools: string[],
  systemPrompt: string,
): string {
  const toolsJson = JSON.stringify(
    tools.map((tool) => ({ type: 'function', function: { name: tool } })),
    null,
    2,
  );
  const messages = JSON.stringify(
    [
      ...(systemPrompt.trim() ? [{ role: 'system', content: systemPrompt.trim() }] : []),
      { role: 'user', content: 'Hello' },
    ],
    null,
    2,
  );

  if (language === 'python') {
    return [
      'from databricks.sdk import WorkspaceClient',
      'from openai import OpenAI',
      '',
      'ws = WorkspaceClient()',
      'client = OpenAI(',
      '    api_key=ws.config.authenticate,',
      `    base_url=f"{ws.config.host}/serving-endpoints/${endpointName}/invocations",`,
      ')',
      '',
      'response = client.chat.completions.create(',
      `    model="${endpointName}",`,
      `    messages=${messages},`,
      ...(tools.length > 0 ? [`    tools=${toolsJson},`] : []),
      ')',
      'print(response.choices[0].message.content)',
    ].join('\n');
  }

  if (language === 'javascript') {
    return [
      "import { OpenAI } from 'openai';",
      '',
      'const client = new OpenAI({',
      '  apiKey: process.env.DATABRICKS_TOKEN,',
      `  baseURL: \`${'${process.env.DATABRICKS_HOST}'}/serving-endpoints/${endpointName}/invocations\`,`,
      '});',
      '',
      'const response = await client.chat.completions.create({',
      `  model: '${endpointName}',`,
      `  messages: ${messages},`,
      ...(tools.length > 0 ? [`  tools: ${toolsJson},`] : []),
      '});',
      'console.log(response.choices[0].message.content);',
    ].join('\n');
  }

  return [
    `curl -X POST "\${DATABRICKS_HOST}/serving-endpoints/${endpointName}/invocations" \\`,
    '  -H "Authorization: Bearer ${DATABRICKS_TOKEN}" \\',
    '  -H "Content-Type: application/json" \\',
    `  -d '${messages.replace(/'/g, "'\\''")}'`,
  ].join('\n');
}

/* ------------------------------------------------------------------ Store */

export interface PlaygroundState {
  endpoints: PlaygroundEndpoint[];
  activeEndpointId: string;
  model: string;
  /** 已启用的工具 id。 */
  tools: string[];
  customTools: PlaygroundTool[];
  messages: PlaygroundMessage[];
  draft: string;
  systemPrompt: string;
  systemPromptOpen: boolean;
  /** 正在流式输出的助手消息 id。 */
  streamingId: string | null;
  /** 流式输出中的完整文本（分片由页面按时间推进）。 */
  pendingReply: string | null;
  /** 自增序号，用来生成稳定的消息 id。 */
  seq: number;

  setDraft: (value: string) => void;
  setModel: (model: string) => void;
  toggleTool: (id: string) => void;
  addCustomTool: (tool: { id: string; title: string; description: string }) => void;
  setActiveEndpoint: (id: string) => void;
  addEndpoint: (name: string, model: string) => void;
  removeEndpoint: () => void;
  clearHistory: () => void;
  send: () => void;
  appendStream: (chunk: string) => void;
  finishStream: () => void;
  setSystemPrompt: (value: string) => void;
  toggleSystemPrompt: () => void;
}

export const usePlaygroundStore = create<PlaygroundState>((set, get) => ({
  endpoints: INITIAL_ENDPOINTS,
  activeEndpointId: INITIAL_ENDPOINTS[0].id,
  model: DEFAULT_MODEL_ID,
  tools: [PROTOTYPE_TOOL],
  customTools: [],
  messages: [],
  draft: '',
  systemPrompt: '',
  systemPromptOpen: false,
  streamingId: null,
  pendingReply: null,
  seq: 0,

  setDraft: (value) => set({ draft: value }),
  setModel: (model) => set({ model }),

  toggleTool: (id) =>
    set((state) => ({
      tools: state.tools.includes(id) ? state.tools.filter((tool) => tool !== id) : [...state.tools, id],
    })),

  addCustomTool: (tool) =>
    set((state) => ({
      customTools: [...state.customTools, { ...tool, builtin: false }],
      tools: state.tools.includes(tool.id) ? state.tools : [...state.tools, tool.id],
    })),

  setActiveEndpoint: (id) => set({ activeEndpointId: id }),

  addEndpoint: (name, model) =>
    set((state) => {
      const seq = state.seq + 1;
      const endpoint: PlaygroundEndpoint = {
        id: `ep-${seq}`,
        name,
        model,
        createdAt: new Date().toISOString(),
      };
      return {
        seq,
        endpoints: [...state.endpoints, endpoint],
        activeEndpointId: endpoint.id,
        model,
      };
    }),

  removeEndpoint: () =>
    set((state) => {
      if (state.endpoints.length <= 1) return {};
      const endpoints = state.endpoints.filter((endpoint) => endpoint.id !== state.activeEndpointId);
      return {
        endpoints,
        activeEndpointId: endpoints[0].id,
        model: endpoints[0].model,
      };
    }),

  clearHistory: () => set({ messages: [], streamingId: null, pendingReply: null }),

  send: () => {
    const { draft, model, tools, seq } = get();
    const text = draft.trim();
    if (!text) return;
    const now = new Date().toISOString();
    const userMessage: PlaygroundMessage = {
      id: `msg-${seq + 1}`,
      role: 'user',
      content: text,
      createdAt: now,
    };
    const assistantMessage: PlaygroundMessage = {
      id: `msg-${seq + 2}`,
      role: 'assistant',
      content: '',
      createdAt: now,
    };
    set({
      seq: seq + 2,
      draft: '',
      messages: [...get().messages, userMessage, assistantMessage],
      streamingId: assistantMessage.id,
      pendingReply: buildAssistantReply(text, model, tools),
    });
  },

  appendStream: (chunk) =>
    set((state) => ({
      messages: state.messages.map((message) =>
        message.id === state.streamingId ? { ...message, content: message.content + chunk } : message,
      ),
    })),

  finishStream: () => set({ streamingId: null, pendingReply: null }),

  setSystemPrompt: (value) => set({ systemPrompt: value }),
  toggleSystemPrompt: () => set((state) => ({ systemPromptOpen: !state.systemPromptOpen })),
}));
