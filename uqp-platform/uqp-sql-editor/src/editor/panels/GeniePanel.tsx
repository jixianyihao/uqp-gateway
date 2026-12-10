import React, { useRef, useState } from 'react';
import { Button, Spinner, Textarea } from '../../components';
import { Icon } from '../../icons/Icon';
import { getCatalogs } from '../../mock';
import { useAppStore } from '../../store/appStore';
import { SEED_QUERIES } from '../../store/seed';
import type { EditorTab } from '../../store/types';
import { SidePanel } from './SidePanel';

interface GenieMessage {
  id: string;
  role: 'user' | 'assistant';
  text: string;
  sql?: string;
}

const SUGGESTIONS = [
  'Top customers by revenue',
  'Orders by status and priority',
  'Daily taxi trips',
  'Franchise sales performance',
  'Feature drift check',
  'Event funnel by user',
];

const seedSql = (id: string) => SEED_QUERIES.find((query) => query.id === id)?.sql ?? '';

const RULES: Array<{ match: string[]; queryId: string; text: string }> = [
  {
    match: ['customer', 'revenue', 'top'],
    queryId: 'q-top-customers',
    text: 'Ranks customers by the total value of their completed orders, joined to their nation and market segment.',
  },
  {
    match: ['order', 'status', 'priority'],
    queryId: 'q-orders-by-status',
    text: 'Groups orders by status and priority with the average and total price per bucket.',
  },
  {
    match: ['taxi', 'trip', 'fare', 'nyc'],
    queryId: 'q-taxi-daily',
    text: 'Aggregates the taxi trips per pickup day with distance and revenue.',
  },
  {
    match: ['franchise', 'sale', 'bakehouse', 'retail'],
    queryId: 'q-franchise-sales',
    text: 'Joins transactions to franchises and sums revenue per franchise.',
  },
  {
    match: ['feature', 'drift', 'ml'],
    queryId: 'q-feature-drift',
    text: 'Daily min / max / average per feature and segment, useful for drift checks.',
  },
  {
    match: ['event', 'funnel', 'user', 'plan'],
    queryId: 'q-events-funnel',
    text: 'Counts events per subscription plan and event type for active users.',
  },
  {
    match: ['tag', 'owner', 'governance', 'information_schema'],
    queryId: 'q-untagged-tables',
    text: 'Lists every table from the information schema so you can spot missing tags.',
  },
];

function firstTable(catalog: string, schema: string): string {
  const meta = getCatalogs().find((item) => item.name === catalog);
  const schemaMeta = meta?.schemas.find((item) => item.name === schema);
  return schemaMeta?.tables[0]?.name ?? 'customer';
}

function generate(prompt: string, tab: EditorTab): { text: string; sql: string } {
  const lower = prompt.toLowerCase();
  const rule = RULES.find((item) => item.match.some((keyword) => lower.includes(keyword)));
  if (rule) return { text: rule.text, sql: seedSql(rule.queryId) };
  const table = firstTable(tab.catalog, tab.schema);
  return {
    text: `I could not match that to a saved sample, so here is a starting point on ${tab.catalog}.${tab.schema}.${table}.`,
    sql: `-- ${prompt.replace(/\n/g, ' ').slice(0, 80)}\nSELECT *\nFROM ${tab.catalog}.${tab.schema}.${table}\nLIMIT 100;\n`,
  };
}

export interface GeniePanelProps {
  tab: EditorTab | null;
  onInsert: (sql: string) => void;
  onRun: (sql: string) => void;
}

export const GeniePanel: React.FC<GeniePanelProps> = ({ tab, onInsert, onRun }) => {
  const setRightPanel = useAppStore((s) => s.setRightPanel);
  const [messages, setMessages] = useState<GenieMessage[]>([]);
  const [draft, setDraft] = useState('');
  const [thinking, setThinking] = useState(false);
  const idRef = useRef(0);

  const send = (prompt: string) => {
    const text = prompt.trim();
    if (!text || !tab || thinking) return;
    const userMessage: GenieMessage = { id: `m${(idRef.current += 1)}`, role: 'user', text };
    setMessages((current) => [...current, userMessage]);
    setDraft('');
    setThinking(true);
    window.setTimeout(() => {
      const answer = generate(text, tab);
      setMessages((current) => [
        ...current,
        { id: `m${(idRef.current += 1)}`, role: 'assistant', text: answer.text, sql: answer.sql },
      ]);
      setThinking(false);
    }, 600);
  };

  return (
    <SidePanel title="Genie Code" icon="sparkles" right className="db-side-panel--genie" onClose={() => setRightPanel(null)}>
      <div className="db-genie">
        <div className="db-genie__intro">
          <div className="row gap-2" style={{ color: 'var(--db-text-base)', fontWeight: 600 }}>
            <Icon name="sparkles" />
            Ask for SQL
          </div>
          <div style={{ marginTop: 4 }}>
            Describe what you want to query. Genie drafts SQL against the sample catalog — nothing leaves the browser.
          </div>
        </div>

        {messages.length === 0 ? (
          <div>
            {SUGGESTIONS.map((suggestion) => (
              <button key={suggestion} type="button" className="db-genie__suggestion" onClick={() => send(suggestion)}>
                <Icon name="arrow-up-right" size={14} />
                <span>{suggestion}</span>
              </button>
            ))}
          </div>
        ) : null}

        <div className="db-genie__messages">
          {messages.map((message) => (
            <div key={message.id} className={`db-genie__msg${message.role === 'user' ? ' db-genie__msg--user' : ''}`}>
              <div className="db-genie__bubble">{message.text}</div>
              {message.sql ? (
                <>
                  <pre className="db-genie__sql">{message.sql}</pre>
                  <div className="row gap-1">
                    <Button size="small" icon="plus" onClick={() => onInsert(message.sql as string)}>
                      Insert into editor
                    </Button>
                    <Button size="small" variant="primary" icon="play" onClick={() => onRun(message.sql as string)}>
                      Run
                    </Button>
                  </div>
                </>
              ) : null}
            </div>
          ))}
          {thinking ? (
            <div className="db-genie__msg">
              <div className="db-genie__bubble row gap-2">
                <Spinner size={14} />
                Drafting SQL…
              </div>
            </div>
          ) : null}
        </div>

        <div className="db-genie__composer">
          <Textarea
            value={draft}
            placeholder={tab ? 'Ask Genie to write a query' : 'Open a query first'}
            disabled={!tab}
            aria-label="Ask Genie"
            style={{ minHeight: 56 }}
            onChange={(e) => setDraft(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === 'Enter' && !e.shiftKey) {
                e.preventDefault();
                send(draft);
              }
            }}
          />
          <div className="row" style={{ justifyContent: 'space-between', marginTop: 6 }}>
            <span className="muted" style={{ fontSize: 12 }}>
              Enter to send · Shift+Enter for a new line
            </span>
            <Button size="small" variant="primary" icon="send" disabled={!draft.trim() || !tab} onClick={() => send(draft)}>
              Send
            </Button>
          </div>
        </div>
      </div>
    </SidePanel>
  );
};
