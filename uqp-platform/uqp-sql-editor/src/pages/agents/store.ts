/**
 * Agents（`/ml/agents`）的 mock 数据与本地状态。
 *
 * `.refs/agents.md` 记录了原版页面的头部、引导区、筛选与搜索，但**没有采集到列表的列结构与行内菜单**
 * （原工作区无数据）。下面的表结构、行数据是按原版形态自行设计的，不是原版实测值。
 */

import { create } from 'zustand';

/* ------------------------------------------------------------------ 类型 */

export type AgentType = 'build' | 'document-intelligence';
export type AgentStatus = 'running' | 'stopped' | 'failed' | 'draft';

export const AGENT_TYPES: Array<{ value: AgentType; label: string }> = [
  { value: 'build', label: 'Build an agent' },
  { value: 'document-intelligence', label: 'Document Intelligence agent' },
];

export const AGENT_STATUSES: Array<{ value: AgentStatus; label: string }> = [
  { value: 'running', label: 'Running' },
  { value: 'stopped', label: 'Stopped' },
  { value: 'failed', label: 'Failed' },
  { value: 'draft', label: 'Draft' },
];

export const agentTypeLabel = (value: AgentType): string =>
  AGENT_TYPES.find((type) => type.value === value)?.label ?? value;

export const agentStatusLabel = (value: AgentStatus): string =>
  AGENT_STATUSES.find((status) => status.value === value)?.label ?? value;

export interface AgentRow {
  id: string;
  name: string;
  type: AgentType;
  status: AgentStatus;
  owner: string;
  createdAt: string;
  updatedAt: string;
  description: string;
  tools: string[];
}

interface SeedAgent {
  name: string;
  type: AgentType;
  status: AgentStatus;
  owner: string;
  ageDays: number;
  description: string;
  tools: string[];
}

const SEED_AGENTS: SeedAgent[] = [
  {
    name: 'support-triage-agent',
    type: 'build',
    status: 'running',
    owner: 'you@example.com',
    ageDays: 1,
    description: 'Classifies inbound support tickets and drafts the first reply.',
    tools: ['system.ai.web_search', 'system.ai.sql_query'],
  },
  {
    name: 'invoice-extractor',
    type: 'document-intelligence',
    status: 'running',
    owner: 'you@example.com',
    ageDays: 2,
    description: 'Extracts line items, totals and tax from supplier invoices.',
    tools: ['system.ai.vector_search'],
  },
  {
    name: 'contract-review-agent',
    type: 'build',
    status: 'stopped',
    owner: 'legal-ops@example.com',
    ageDays: 4,
    description: 'Flags non-standard clauses in vendor contracts.',
    tools: ['system.ai.vector_search', 'system.ai.python_exec'],
  },
  {
    name: 'receipt-classifier',
    type: 'document-intelligence',
    status: 'failed',
    owner: 'you@example.com',
    ageDays: 6,
    description: 'Sorts scanned receipts into expense categories.',
    tools: ['system.ai.vector_search'],
  },
  {
    name: 'knowledge-base-qa',
    type: 'build',
    status: 'running',
    owner: 'ml-platform@example.com',
    ageDays: 9,
    description: 'Answers product questions from the internal knowledge base.',
    tools: ['system.ai.vector_search', 'system.ai.web_search'],
  },
  {
    name: 'shipment-audit-agent',
    type: 'build',
    status: 'draft',
    owner: 'you@example.com',
    ageDays: 12,
    description: 'Compares shipment manifests against warehouse records.',
    tools: ['system.ai.sql_query'],
  },
  {
    name: 'policy-document-qa',
    type: 'document-intelligence',
    status: 'stopped',
    owner: 'compliance@example.com',
    ageDays: 18,
    description: 'Answers questions about internal policy documents.',
    tools: ['system.ai.vector_search'],
  },
  {
    name: 'sql-agent',
    type: 'build',
    status: 'running',
    owner: 'you@example.com',
    ageDays: 23,
    description: 'Writes and explains SQL queries against Unity Catalog tables.',
    tools: ['system.ai.sql_query', 'system.ai.python_exec'],
  },
  {
    name: 'resume-screener',
    type: 'document-intelligence',
    status: 'draft',
    owner: 'you@example.com',
    ageDays: 31,
    description: 'Parses resumes and ranks candidates against a job description.',
    tools: ['system.ai.vector_search'],
  },
  {
    name: 'forecast-explainer',
    type: 'build',
    status: 'stopped',
    owner: 'analytics@example.com',
    ageDays: 44,
    description: 'Summarizes forecast runs and explains the drivers of a change.',
    tools: ['system.ai.sql_query', 'system.ai.python_exec'],
  },
];

const daysAgoIso = (days: number): string => new Date(Date.now() - days * 24 * 3600_000).toISOString();

const buildAgents = (): AgentRow[] =>
  SEED_AGENTS.map((agent, index) => ({
    id: `agent-${index + 1}`,
    name: agent.name,
    type: agent.type,
    status: agent.status,
    owner: agent.owner,
    createdAt: daysAgoIso(agent.ageDays),
    updatedAt: daysAgoIso(Math.max(0, agent.ageDays - 1)),
    description: agent.description,
    tools: agent.tools,
  }));

export interface AgentsState {
  agents: AgentRow[];
  removeAgent: (id: string) => void;
}

export const useAgentsStore = create<AgentsState>((set) => ({
  agents: buildAgents(),
  removeAgent: (id) => set((state) => ({ agents: state.agents.filter((agent) => agent.id !== id) })),
}));

/* ------------------------------------------------------------------ 引导区文案 */

/** `AI Assistant` 标签页的提示词（`.refs/agents.md` 实测原文）。 */
export const AI_ASSISTANT_PROMPT_INTRO =
  'Set up and deploy a Databricks agent with the Agent Bricks CLI. Install the CLI ' +
  '(`pip install databricks-agentbricks`) and run `agentbricks login --profile <profile>`, then:';

export const AI_ASSISTANT_PROMPT_STEPS: string[] = [
  'Scaffold: `agentbricks init my-agent && cd my-agent`.',
  'Run locally: `agentbricks dev`; add tools with `agentbricks tools add mcp system.ai.web_search`.',
  'Deploy: `agentbricks deploy my-agent` (auto-creates Session/Memory stores + deploys to the Databricks agent runtime).',
];

/** `CLI` 标签页的提示词（原版未采集，按同一套 CLI 命令自行设计）。 */
export const CLI_PROMPT_LINES: string[] = [
  'agentbricks login --profile <profile>',
  'agentbricks init my-agent && cd my-agent',
  'agentbricks dev',
  'agentbricks tools add mcp system.ai.web_search',
  'agentbricks deploy my-agent',
];
