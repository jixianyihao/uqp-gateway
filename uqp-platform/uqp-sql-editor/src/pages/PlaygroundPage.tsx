import React, { useCallback, useEffect, useState } from 'react';
import {
  lakehouseApi,
  type AiEndpointItem,
  type PlaygroundMessage,
  type PlaygroundSessionItem,
} from '../api/lakehouseApi';
import { Button, EmptyState, Field, Input, Select, Spinner, Tag, Textarea, toast } from '../components';
import { formatDateTime } from '../lib/format';
import { useAppStore } from '../store/appStore';
import { safeErrMsg } from './lakehouse/shared';

export const PlaygroundPage: React.FC = () => {
  const navigate = useAppStore((s) => s.navigate);
  const [endpoints, setEndpoints] = useState<AiEndpointItem[]>([]);
  const [sessions, setSessions] = useState<PlaygroundSessionItem[]>([]);
  const [loading, setLoading] = useState(true);

  const [sessionId, setSessionId] = useState<string>('');
  const [title, setTitle] = useState('新对话实验');
  const [endpointId, setEndpointId] = useState('builtin-uqp-sql');
  const [systemPrompt, setSystemPrompt] = useState('你是企业湖仓数据分析与架构助手，请使用清晰简洁的中文回答。');
  const [temperature, setTemperature] = useState('0.2');
  const [maxTokens, setMaxTokens] = useState('1024');
  const [messages, setMessages] = useState<PlaygroundMessage[]>([]);
  const [input, setInput] = useState('');
  const [sending, setSending] = useState(false);

  const loadAll = useCallback(async () => {
    setLoading(true);
    try {
      const [eps, sess] = await Promise.all([
        lakehouseApi.listAiEndpoints(),
        lakehouseApi.listPlaygroundSessions(),
      ]);
      setEndpoints(eps.filter((e) => e.enabled));
      setSessions(sess);
    } catch (err) {
      toast.error('加载演练场数据失败', safeErrMsg(err));
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    void loadAll();
  }, [loadAll]);

  const loadSession = (s: PlaygroundSessionItem) => {
    setSessionId(s.id);
    setTitle(s.title);
    setEndpointId(s.endpointId || 'builtin-uqp-sql');
    setSystemPrompt(s.systemPrompt || '');
    setTemperature(String(s.temperature ?? 0.2));
    setMaxTokens(String(s.maxTokens ?? 1024));
    setMessages(s.messages ?? []);
  };

  const resetSession = () => {
    setSessionId('');
    setTitle('新对话实验');
    setMessages([]);
  };

  const sendMessage = async () => {
    const content = input.trim();
    if (!content || sending) return;
    const nextMsgs: PlaygroundMessage[] = [...messages, { role: 'user', content }];
    setMessages(nextMsgs);
    setInput('');
    setSending(true);
    try {
      const res = await lakehouseApi.aiChat({
        endpointId,
        source: 'PLAYGROUND',
        systemPrompt,
        messages: nextMsgs.map((m) => ({ role: m.role, content: m.content })),
        temperature: Number(temperature) || 0.2,
        maxTokens: Number(maxTokens) || 1024,
      });
      const finalMsgs: PlaygroundMessage[] = [
        ...nextMsgs,
        {
          role: 'assistant',
          content: res.content,
          latencyMs: res.latencyMs,
          tokens: res.promptTokens + res.completionTokens,
        },
      ];
      setMessages(finalMsgs);
      const nextTitle = sessionId ? title : content.slice(0, 24);
      const saved = await lakehouseApi.savePlaygroundSession({
        id: sessionId || undefined,
        title: nextTitle,
        endpointId,
        systemPrompt,
        temperature: Number(temperature) || 0.2,
        maxTokens: Number(maxTokens) || 1024,
        messages: finalMsgs,
      });
      setSessionId(saved.id);
      setTitle(saved.title);
      setSessions(await lakehouseApi.listPlaygroundSessions());
    } catch (err) {
      toast.error('调用模型失败', safeErrMsg(err));
    } finally {
      setSending(false);
    }
  };

  return (
    <div className="db-page">
      <header className="db-page__header">
        <div className="db-page__title-group">
          <h1 className="db-page__title">大模型演练场</h1>
          <p className="db-page__subtitle">在线调试 System Prompt、温度与最大 Token 参数，对比内置助手与 AI 网关已注册的企业大模型并自动持久化会话历史。</p>
        </div>
        <div className="db-page__actions">
          <Button icon="nav-ai-gateway" onClick={() => navigate('ai-gateway')}>
            管理 AI 网关模型
          </Button>
          <Button variant="primary" icon="plus" onClick={resetSession}>
            新建会话
          </Button>
        </div>
      </header>

      <div className="db-page__body">
        {loading ? (
          <div style={{ padding: 48, textAlign: 'center' }}>
            <Spinner size={24} label="正在加载演练场…" />
          </div>
        ) : (
          <div className="lh-split">
            <div className="lh-pane">
              <div className="lh-pane__head">
                <span>模型参数与历史会话</span>
              </div>
              <div className="lh-pane__body" style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
                <Field label="推理模型端点">
                  <Select
                    aria-label="推理模型端点"
                    value={endpointId}
                    options={[
                      { value: 'builtin-uqp-sql', label: '内置 UQP 湖仓 SQL 诊断助手' },
                      ...endpoints.map((ep) => ({ value: ep.id, label: `${ep.name}（${ep.modelName}）` })),
                    ]}
                    onChange={setEndpointId}
                  />
                </Field>
                <Field label="系统提示词 (System Prompt)">
                  <Textarea value={systemPrompt} style={{ minHeight: 74 }} onChange={(e) => setSystemPrompt(e.target.value)} />
                </Field>
                <div className="db-form-grid">
                  <Field label="温度 (0~2)">
                    <Input type="number" step="0.1" value={temperature} onChange={(e) => setTemperature(e.target.value)} />
                  </Field>
                  <Field label="最大 Token">
                    <Input type="number" value={maxTokens} onChange={(e) => setMaxTokens(e.target.value)} />
                  </Field>
                </div>

                <div style={{ fontWeight: 600, fontSize: 12.5, marginTop: 4 }}>已保存会话（{sessions.length}）</div>
                <div style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
                  {sessions.map((s) => (
                    <div
                      key={s.id}
                      className="lh-step-card"
                      style={{
                        cursor: 'pointer',
                        borderColor: s.id === sessionId ? 'var(--db-accent-border)' : undefined,
                        marginBottom: 0,
                      }}
                      onClick={() => loadSession(s)}
                    >
                      <div style={{ minWidth: 0 }}>
                        <div style={{ fontSize: 12.5, fontWeight: 600 }} className="truncate">
                          {s.title}
                        </div>
                        <div className="muted" style={{ fontSize: 11 }}>
                          {s.messages?.length ?? 0} 条消息 · {formatDateTime(s.updatedAt)}
                        </div>
                      </div>
                      <Button
                        size="small"
                        variant="ghost"
                        icon="trash"
                        onClick={async (e) => {
                          e.stopPropagation();
                          await lakehouseApi.deletePlaygroundSession(s.id);
                          if (s.id === sessionId) resetSession();
                          setSessions(await lakehouseApi.listPlaygroundSessions());
                        }}
                      />
                    </div>
                  ))}
                </div>
              </div>
            </div>

            <div className="lh-pane">
              <div className="lh-pane__head">
                <span>{title}</span>
                <Tag tone="accent">{endpointId === 'builtin-uqp-sql' ? '内置助手' : 'AI 网关代理'}</Tag>
              </div>
              <div className="lh-pane__body" style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
                <div style={{ flex: 1, overflowY: 'auto' }}>
                  {messages.length === 0 ? (
                    <EmptyState
                      icon="nav-playground"
                      title="开始模型演练对话"
                      description="在下方输入 Prompt 测试 SQL 生成、报错诊断或业务指标总结，会话自动落库保存。"
                    />
                  ) : (
                    messages.map((m, idx) => (
                      <div key={idx} className={m.role === 'user' ? 'lh-chat-msg lh-chat-msg--user' : 'lh-chat-msg'}>
                        <div className="row" style={{ justifyContent: 'space-between', marginBottom: 4 }}>
                          <strong style={{ fontSize: 12 }}>{m.role === 'user' ? '我' : '模型回复'}</strong>
                          {m.latencyMs ? (
                            <span className="muted" style={{ fontSize: 11 }}>
                              耗时 {m.latencyMs} ms · {m.tokens ?? 0} tokens
                            </span>
                          ) : null}
                        </div>
                        <div style={{ whiteSpace: 'pre-wrap', lineHeight: 1.6 }}>{m.content}</div>
                      </div>
                    ))
                  )}
                </div>

                <div className="row gap-2" style={{ paddingTop: 10, borderTop: '1px solid var(--db-border-subtle)' }}>
                  <Input
                    value={input}
                    placeholder="输入提示词，按 Enter 发送…"
                    onChange={(e) => setInput(e.target.value)}
                    onKeyDown={(e) => {
                      if (e.key === 'Enter' && input.trim()) void sendMessage();
                    }}
                  />
                  <Button variant="primary" icon="send" loading={sending} disabled={!input.trim()} onClick={() => void sendMessage()}>
                    发送
                  </Button>
                </div>
              </div>
            </div>
          </div>
        )}
      </div>
    </div>
  );
};
