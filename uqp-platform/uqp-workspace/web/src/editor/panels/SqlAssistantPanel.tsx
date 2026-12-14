import React, { useEffect, useRef, useState } from 'react';
import { getWorkspaceBackend } from '../../api/backend';
import { lakehouseApi, type AiEndpointItem } from '../../api/lakehouseApi';
import { Button, Select, Spinner, Textarea } from '../../components';
import { Icon } from '../../icons/Icon';
import { useAppStore } from '../../store/appStore';
import type { EditorTab } from '../../store/types';
import { SidePanel } from './SidePanel';

interface AssistantMessage {
  id: string;
  role: 'user' | 'assistant';
  text: string;
  sql?: string;
  meta?: string;
}

const SUGGESTIONS = [
  '统计 tpch.tiny.orders 按订单优先级的总金额与订单数',
  '帮我优化当前编辑器里的 SQL 性能',
  '解释当前 SQL 的执行逻辑与潜在风险',
  '如何排查 403 TABLE_DENIED 与 429 并发限流',
];

function extractSqlBlock(content: string): { text: string; sql?: string } {
  const match = /```(?:sql)?\s*([\s\S]*?)```/i.exec(content);
  if (!match) return { text: content };
  const sql = match[1].trim();
  const text = content.replace(match[0], '').trim() || '已为您生成如下只读 SQL 语句：';
  return { text, sql };
}

export interface SqlAssistantPanelProps {
  tab: EditorTab | null;
  onInsert: (sql: string) => void;
  onRun: (sql: string) => void;
}

export const SqlAssistantPanel: React.FC<SqlAssistantPanelProps> = ({ tab, onInsert, onRun }) => {
  const setRightPanel = useAppStore((s) => s.setRightPanel);
  const navigate = useAppStore((s) => s.navigate);
  const [messages, setMessages] = useState<AssistantMessage[]>([]);
  const [draft, setDraft] = useState('');
  const [thinking, setThinking] = useState(false);
  const [endpoints, setEndpoints] = useState<AiEndpointItem[]>([]);
  const [endpointId, setEndpointId] = useState('builtin-uqp-sql');
  const idRef = useRef(0);

  useEffect(() => {
    if (getWorkspaceBackend().mode !== 'http') return;
    void lakehouseApi
      .listAiEndpoints()
      .then((list) => setEndpoints(list.filter((e) => e.enabled)))
      .catch(() => setEndpoints([]));
  }, []);

  const send = async (prompt: string) => {
    const text = prompt.trim();
    if (!text || !tab || thinking) return;
    const userMsg: AssistantMessage = { id: `m${(idRef.current += 1)}`, role: 'user', text };
    setMessages((cur) => [...cur, userMsg]);
    setDraft('');
    setThinking(true);
    try {
      const ctxPrompt = `当前数据源目录: ${tab.catalog || '默认'}，Schema: ${tab.schema || '未选'}，当前编辑器 SQL:\n${tab.sql.slice(0, 1200)}\n\n用户需求：${text}`;
      if (getWorkspaceBackend().mode === 'http') {
        const res = await lakehouseApi.aiChat({
          endpointId,
          source: 'SQL_ASSISTANT',
          systemPrompt: '你是企业级湖仓 SQL 助手，专注统一 Trino ANSI SQL（支持联邦挂载 MySQL / Iceberg / Doris / ClickHouse Catalog）及 Spark ETL，请用简洁中文回答并在需要时提供 ```sql ... ``` 只读代码块。',
          messages: [{ role: 'user', content: ctxPrompt }],
          temperature: 0.2,
          maxTokens: 1024,
        });
        const parsed = extractSqlBlock(res.content);
        setMessages((cur) => [
          ...cur,
          {
            id: `m${(idRef.current += 1)}`,
            role: 'assistant',
            text: parsed.text,
            sql: parsed.sql,
            meta: `${res.model} · ${res.latencyMs} ms`,
          },
        ]);
      } else {
        setMessages((cur) => [
          ...cur,
          {
            id: `m${(idRef.current += 1)}`,
            role: 'assistant',
            text: `已根据当前目录（${tab.catalog || '默认'}）生成标准只读查询草稿：`,
            sql: `SELECT *\nFROM ${tab.catalog ? `${tab.catalog}.` : ''}${tab.schema ? `${tab.schema}.` : ''}orders\nLIMIT 50;`,
            meta: '离线预览模式',
          },
        ]);
      }
    } catch (err) {
      const msg = err instanceof Error ? err.message : '调用 AI 网关失败';
      setMessages((cur) => [
        ...cur,
        { id: `m${(idRef.current += 1)}`, role: 'assistant', text: `调用失败：${msg}` },
      ]);
    } finally {
      setThinking(false);
    }
  };

  return (
    <SidePanel
      title="SQL 智能助手"
      icon="sparkles"
      right
      className="db-side-panel--assistant"
      onClose={() => setRightPanel(null)}
    >
      <div className="db-assistant">
        <div className="db-assistant__intro">
          <div className="row gap-2" style={{ color: 'var(--db-text-base)', fontWeight: 600, justifyContent: 'space-between' }}>
            <span className="row gap-1">
              <Icon name="sparkles" />
              智能起草与诊断 SQL
            </span>
            <Button size="small" variant="ghost" onClick={() => navigate('ai-gateway')}>
              配置模型
            </Button>
          </div>
          <div style={{ marginTop: 6 }}>
            <Select
              aria-label="选择 SQL 助手模型"
              value={endpointId}
              options={[
                { value: 'builtin-uqp-sql', label: '内置 UQP 湖仓 SQL 诊断助手（零配置）' },
                ...endpoints.map((ep) => ({ value: ep.id, label: `${ep.name}（${ep.modelName}）` })),
              ]}
              onChange={setEndpointId}
            />
          </div>
        </div>

        {messages.length === 0 ? (
          <div>
            {SUGGESTIONS.map((suggestion) => (
              <button
                key={suggestion}
                type="button"
                className="db-assistant__suggestion"
                onClick={() => void send(suggestion)}
              >
                <Icon name="arrow-up-right" size={14} />
                <span>{suggestion}</span>
              </button>
            ))}
          </div>
        ) : null}

        <div className="db-assistant__messages">
          {messages.map((message) => (
            <div
              key={message.id}
              className={`db-assistant__msg${message.role === 'user' ? ' db-assistant__msg--user' : ''}`}
            >
              <div className="db-assistant__bubble" style={{ whiteSpace: 'pre-wrap' }}>
                {message.text.split(/(\*\*[\s\S]+?\*\*)/g).map((part, i) =>
                  part.startsWith('**') && part.endsWith('**') ? (
                    <strong key={i}>{part.slice(2, -2)}</strong>
                  ) : (
                    <React.Fragment key={i}>{part}</React.Fragment>
                  ),
                )}
              </div>
              {message.meta ? (
                <div className="muted" style={{ fontSize: 11, marginTop: 3 }}>
                  {message.meta}
                </div>
              ) : null}
              {message.sql ? (
                <>
                  <pre className="db-assistant__sql">{message.sql}</pre>
                  <div className="row gap-1">
                    <Button size="small" icon="plus" onClick={() => onInsert(message.sql as string)}>
                      插入编辑器
                    </Button>
                    <Button size="small" variant="primary" icon="play" onClick={() => onRun(message.sql as string)}>
                      立即运行
                    </Button>
                  </div>
                </>
              ) : null}
            </div>
          ))}
          {thinking ? (
            <div className="db-assistant__msg">
              <div className="db-assistant__bubble row gap-2">
                <Spinner size={14} />
                正在分析并生成 SQL…
              </div>
            </div>
          ) : null}
        </div>

        <div className="db-assistant__composer">
          <Textarea
            value={draft}
            placeholder={tab ? '输入分析需求、优化要求或报错诊断…' : '请先打开一个查询标签页'}
            disabled={!tab}
            aria-label="向 SQL 助手提问"
            style={{ minHeight: 56 }}
            onChange={(e) => setDraft(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === 'Enter' && !e.shiftKey) {
                e.preventDefault();
                void send(draft);
              }
            }}
          />
          <div className="row" style={{ justifyContent: 'space-between', marginTop: 6 }}>
            <span className="muted" style={{ fontSize: 12 }}>
              Enter 发送 · Shift+Enter 换行
            </span>
            <Button
              size="small"
              variant="primary"
              icon="send"
              disabled={!draft.trim() || !tab || thinking}
              onClick={() => void send(draft)}
            >
              发送
            </Button>
          </div>
        </div>
      </div>
    </SidePanel>
  );
};
