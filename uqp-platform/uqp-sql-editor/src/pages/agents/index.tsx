import React, { useMemo, useState } from 'react';
import { Button, Dropdown, IconButton, KeyValueList, Menu, MenuItem, Modal, StatusIndicator, toast } from '../../components';
import { copyText, formatRelativeTime } from '../../lib/format';
import { useAppStore } from '../../store/appStore';
import { CURRENT_USER } from '../../store/seed';
import {
  CellText,
  Chip,
  ChipMenu,
  ListPage,
  LpEmpty,
  LpMain,
  LpSearch,
  LpTable,
  PageTitle,
  RowLink,
  TagList,
  type LpColumn,
} from '../shared';
import {
  AGENT_STATUSES,
  AGENT_TYPES,
  AI_ASSISTANT_PROMPT_INTRO,
  AI_ASSISTANT_PROMPT_STEPS,
  CLI_PROMPT_LINES,
  agentStatusLabel,
  agentTypeLabel,
  useAgentsStore,
  type AgentRow,
  type AgentStatus,
  type AgentType,
} from './store';
import '../../styles/pages-agents.css';

type GuideTab = 'ai-assistant' | 'cli';

const STATUS_TONE: Record<AgentStatus, 'running' | 'stopped' | 'failed' | 'pending'> = {
  running: 'running',
  stopped: 'stopped',
  failed: 'failed',
  draft: 'pending',
};

/**
 * Agents（`/ml/agents`）。
 *
 * 结构按 `.refs/agents.md` 对齐：H1「Agents」+ `Beta` 徽标、`Agents (Legacy)` 与 `New agent` 下拉、
 * 简介、可折叠的引导区（`AI Assistant` / `CLI` 标签页 + `Copy prompt` + 提示词全文）、
 * `Type` / `Created by me` / `Status` 筛选与 `Search by name` 搜索框。
 *
 * 原版工作区没有数据，**列表的列结构与行内菜单未被采集**：下面的表格列、行数据和详情弹窗
 * 是按原版形态自行设计的。
 */
export const AgentsPage: React.FC = () => {
  const agents = useAgentsStore((state) => state.agents);
  const removeAgent = useAgentsStore((state) => state.removeAgent);
  const navParams = useAppStore((state) => state.navParams);

  const [legacy, setLegacy] = useState(false);
  const [guideOpen, setGuideOpen] = useState(true);
  const [guideTab, setGuideTab] = useState<GuideTab>('ai-assistant');
  const [promptExpanded, setPromptExpanded] = useState(false);
  const [typeFilter, setTypeFilter] = useState<AgentType | null>(null);
  const [statusFilter, setStatusFilter] = useState<AgentStatus | null>(null);
  const [createdByMe, setCreatedByMe] = useState(false);
  const [search, setSearch] = useState(navParams.q ?? '');
  const [detailId, setDetailId] = useState<string | null>(navParams.id ?? null);

  const rows = useMemo(() => {
    const term = search.trim().toLowerCase();
    return agents.filter((agent) => {
      if (typeFilter && agent.type !== typeFilter) return false;
      if (statusFilter && agent.status !== statusFilter) return false;
      if (createdByMe && agent.owner !== CURRENT_USER.email) return false;
      if (!term) return true;
      return (
        agent.name.toLowerCase().includes(term) ||
        agent.owner.toLowerCase().includes(term) ||
        agent.description.toLowerCase().includes(term)
      );
    });
  }, [agents, typeFilter, statusFilter, createdByMe, search]);

  const typeLabel = typeFilter ? agentTypeLabel(typeFilter) : 'All types';
  const statusLabel = statusFilter ? agentStatusLabel(statusFilter) : 'All statuses';

  const promptText =
    guideTab === 'ai-assistant'
      ? [AI_ASSISTANT_PROMPT_INTRO, ...AI_ASSISTANT_PROMPT_STEPS].join('\n')
      : CLI_PROMPT_LINES.join('\n');

  const copyPrompt = async () => {
    const ok = await copyText(promptText);
    if (ok) toast.success('Prompt copied to clipboard');
    else toast.error('Copy failed', 'The clipboard is not available in this browser.');
  };

  const columns = useMemo<Array<LpColumn<AgentRow>>>(
    () => [
      {
        key: 'name',
        label: 'Name',
        grow: 280,
        render: (row) => <RowLink onClick={() => setDetailId(row.id)}>{row.name}</RowLink>,
      },
      {
        key: 'type',
        label: 'Type',
        grow: 220,
        render: (row) => <CellText>{agentTypeLabel(row.type)}</CellText>,
      },
      {
        key: 'status',
        label: 'Status',
        grow: 140,
        render: (row) => <StatusIndicator status={STATUS_TONE[row.status]} label={agentStatusLabel(row.status)} />,
      },
      {
        key: 'owner',
        label: 'Created by',
        grow: 220,
        render: (row) => <CellText>{row.owner}</CellText>,
      },
      {
        key: 'created',
        label: 'Created',
        grow: 160,
        render: (row) => <CellText>{formatRelativeTime(row.createdAt)}</CellText>,
      },
    ],
    [],
  );

  const legacyColumns = useMemo<Array<LpColumn<AgentRow>>>(
    () => [
      {
        key: 'name',
        label: 'Name',
        grow: 320,
        render: (row) => <RowLink onClick={() => setDetailId(row.id)}>{row.name}</RowLink>,
      },
      {
        key: 'owner',
        label: 'Created by',
        grow: 280,
        render: (row) => <CellText>{row.owner}</CellText>,
      },
      {
        key: 'created',
        label: 'Created',
        grow: 200,
        render: (row) => <CellText>{formatRelativeTime(row.createdAt)}</CellText>,
      },
    ],
    [],
  );

  const empty = <LpEmpty title="No agents yet." description="Create an agent to get started." />;

  const detail = detailId ? (agents.find((agent) => agent.id === detailId) ?? null) : null;

  return (
    <ListPage className="db-agents">
      <PageTitle
        title="Agents"
        badge={<span className="db-agents-badge">Beta</span>}
        subtitle={
          <>
            Agent Bricks allows you to develop custom agents on Databricks infrastructure.{' '}
            <a
              href="#"
              onClick={(event) => {
                event.preventDefault();
                toast.info('Agent Bricks', 'This replica does not link to external documentation.');
              }}
            >
              Learn more
            </a>
          </>
        }
        actions={
          <>
            <button
              type="button"
              className="db-agents-legacy"
              aria-pressed={legacy}
              onClick={() => setLegacy((value) => !value)}
            >
              Agents (Legacy)
            </button>
            <Dropdown
              align="end"
              trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
                <Button variant="primary" iconRight="chevron-down" aria-haspopup={haspopup} aria-expanded={expanded}>
                  New agent
                </Button>
              )}
            >
              <Menu>
                <MenuItem
                  label="Build an agent"
                  description="Create it with the CLI and run it on Agent Bricks."
                  onSelect={() => {
                    setGuideOpen(true);
                    setGuideTab('cli');
                    toast.info('Build an agent', 'Scaffold the agent with the Agent Bricks CLI.');
                  }}
                />
                <MenuItem
                  label="Document Intelligence agent"
                  description="Extract, parse, or classify documents with a pre-built pipeline."
                  onSelect={() => {
                    setGuideOpen(true);
                    setGuideTab('ai-assistant');
                    toast.info('Document Intelligence agent', 'This replica does not create document agents.');
                  }}
                />
              </Menu>
            </Dropdown>
          </>
        }
      />

      {!legacy ? (
        <section className="db-agents-guide" aria-label="Setup guide">
          <div className="db-agents-guide__head">
            <div className="db-agents-guide__heading">
              <h3 className="db-agents-guide__title">Get started with agents</h3>
              <p className="db-agents-guide__sub">
                Ship agents as code with a single CLI. Run locally with hot-reload and automatic tracing. Deploy
                governed, monitored agents in one command.
              </p>
            </div>
            <div className="db-agents-guide__actions">
              <Button size="small" icon="copy" onClick={() => void copyPrompt()}>
                Copy prompt
              </Button>
              <IconButton
                icon={guideOpen ? 'chevron-up' : 'chevron-down'}
                label={guideOpen ? 'Collapse setup guide' : 'Expand setup guide'}
                onClick={() => setGuideOpen((value) => !value)}
              />
            </div>
          </div>

          {guideOpen ? (
            <>
              <div className="db-agents-guide__tabs" role="tablist" aria-label="Setup guide">
                {(
                  [
                    { id: 'ai-assistant', label: 'AI Assistant' },
                    { id: 'cli', label: 'CLI' },
                  ] as Array<{ id: GuideTab; label: string }>
                ).map((tab) => (
                  <button
                    key={tab.id}
                    type="button"
                    role="tab"
                    aria-selected={guideTab === tab.id}
                    className={`db-agents-guide__tab${guideTab === tab.id ? ' db-agents-guide__tab--active' : ''}`}
                    onClick={() => setGuideTab(tab.id)}
                  >
                    {tab.label}
                  </button>
                ))}
              </div>

              <div className="db-agents-guide__body">
                {guideTab === 'ai-assistant' ? (
                  <div className="db-agents-prompt">
                    <p className="db-agents-prompt__text">{AI_ASSISTANT_PROMPT_INTRO}</p>
                    <ol className="db-agents-prompt__steps">
                      {(promptExpanded ? AI_ASSISTANT_PROMPT_STEPS : AI_ASSISTANT_PROMPT_STEPS.slice(0, 2)).map(
                        (step, index) => (
                          <li key={index}>{step}</li>
                        ),
                      )}
                    </ol>
                    {!promptExpanded ? (
                      <button
                        type="button"
                        className="db-agents-prompt__more"
                        onClick={() => setPromptExpanded(true)}
                      >
                        Show more
                      </button>
                    ) : null}
                  </div>
                ) : (
                  <pre className="db-agents-prompt__code">{CLI_PROMPT_LINES.join('\n')}</pre>
                )}
              </div>
            </>
          ) : null}
        </section>
      ) : null}

      <div className="db-agents-toolbar">
        <ChipMenu label="Type" ariaLabel={`Type: ${typeLabel}`} active={typeFilter !== null}>
          <MenuItem
            checkable
            checked={typeFilter === null}
            label="All types"
            onSelect={() => setTypeFilter(null)}
          />
          {AGENT_TYPES.map((type) => (
            <MenuItem
              key={type.value}
              checkable
              checked={typeFilter === type.value}
              label={type.label}
              onSelect={() => setTypeFilter(type.value)}
            />
          ))}
        </ChipMenu>

        <Chip label="Created by me" active={createdByMe} onClick={() => setCreatedByMe((value) => !value)} />

        <ChipMenu label="Status" ariaLabel={`Status: ${statusLabel}`} active={statusFilter !== null}>
          <MenuItem
            checkable
            checked={statusFilter === null}
            label="All statuses"
            onSelect={() => setStatusFilter(null)}
          />
          {AGENT_STATUSES.map((status) => (
            <MenuItem
              key={status.value}
              checkable
              checked={statusFilter === status.value}
              label={status.label}
              onSelect={() => setStatusFilter(status.value)}
            />
          ))}
        </ChipMenu>

        <div className="db-agents-toolbar__search">
          <LpSearch
            compact
            value={search}
            onChange={setSearch}
            placeholder="Search by name"
            ariaLabel="Search agents"
          />
        </div>
      </div>

      <LpMain>
        <LpTable
          ariaLabel="Agents"
          columns={legacy ? legacyColumns : columns}
          rows={rows}
          getRowKey={(row) => row.id}
          onRowClick={(row) => setDetailId(row.id)}
          empty={empty}
        />
      </LpMain>

      <Modal
        open={detail !== null}
        onClose={() => setDetailId(null)}
        title={detail?.name}
        width={560}
        footer={
          <>
            <Button
              variant="danger"
              onClick={() => {
                if (!detail) return;
                removeAgent(detail.id);
                setDetailId(null);
                toast.info('Agent deleted', detail.name);
              }}
            >
              Delete agent
            </Button>
            <Button variant="primary" onClick={() => setDetailId(null)}>
              Close
            </Button>
          </>
        }
      >
        {detail ? (
          <div className="db-agents-detail">
            <div className="db-agents-detail__desc">{detail.description}</div>
            <KeyValueList
              items={[
                { label: 'Type', value: agentTypeLabel(detail.type) },
                { label: 'Status', value: agentStatusLabel(detail.status) },
                { label: 'Created by', value: detail.owner },
                { label: 'Created', value: formatRelativeTime(detail.createdAt) },
                { label: 'Last modified', value: formatRelativeTime(detail.updatedAt) },
                { label: 'Tools', value: <TagList tags={detail.tools} max={4} /> },
              ]}
            />
          </div>
        ) : null}
      </Modal>
    </ListPage>
  );
};
