import React, { useCallback, useEffect, useMemo, useState } from 'react';
import { lakehouseApi, type AiEndpointItem, type AiUsageItem } from '../api/lakehouseApi';
import {
  Button,
  EmptyState,
  Field,
  Input,
  Modal,
  SearchInput,
  Select,
  Spinner,
  Switch,
  Tabs,
  Tag,
  toast,
} from '../components';
import { formatDateTime, formatDuration, formatNumber } from '../lib/format';
import { KpiStrip, RunStatusTag, safeErrMsg } from './lakehouse/shared';

const PROVIDERS = [
  { value: 'OPENAI_COMPATIBLE', label: 'OpenAI 兼容接口（vLLM / DeepSeek / Qwen / Ollama）' },
  { value: 'DEEPSEEK', label: 'DeepSeek 企业模型服务' },
  { value: 'QWEN', label: '通义千问 (DashScope)' },
  { value: 'AZURE_OPENAI', label: 'Azure OpenAI' },
  { value: 'ANTHROPIC_COMPAT', label: 'Anthropic 代理网关' },
];

export const AiGatewayPage: React.FC = () => {
  const [tab, setTab] = useState<'endpoints' | 'providers' | 'usage'>('endpoints');
  const [endpoints, setEndpoints] = useState<AiEndpointItem[]>([]);
  const [usage, setUsage] = useState<AiUsageItem[]>([]);
  const [loading, setLoading] = useState(true);
  const [search, setSearch] = useState('');
  const [probingId, setProbingId] = useState<string | null>(null);

  const [modalOpen, setModalOpen] = useState(false);
  const [editingId, setEditingId] = useState<string | null>(null);
  const [name, setName] = useState('');
  const [provider, setProvider] = useState('OPENAI_COMPATIBLE');
  const [taskType, setTaskType] = useState('CHAT');
  const [baseUrl, setBaseUrl] = useState('');
  const [modelName, setModelName] = useState('');
  const [apiKey, setApiKey] = useState('');
  const [rpm, setRpm] = useState('60');
  const [enabled, setEnabled] = useState(true);

  const loadAll = useCallback(async () => {
    setLoading(true);
    try {
      const [eps, logs] = await Promise.all([lakehouseApi.listAiEndpoints(), lakehouseApi.listAiUsage(100)]);
      setEndpoints(eps);
      setUsage(logs);
    } catch (err) {
      toast.error('加载 AI 网关失败', safeErrMsg(err));
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    void loadAll();
  }, [loadAll]);

  const filtered = useMemo(() => {
    const q = search.trim().toLowerCase();
    if (!q) return endpoints;
    return endpoints.filter(
      (e) => e.name.toLowerCase().includes(q) || e.modelName.toLowerCase().includes(q) || e.provider.toLowerCase().includes(q),
    );
  }, [endpoints, search]);

  const providerSummary = useMemo(() => {
    const map = new Map<string, { count: number; tokens7d: number; calls7d: number }>();
    for (const e of endpoints) {
      const cur = map.get(e.provider) ?? { count: 0, tokens7d: 0, calls7d: 0 };
      cur.count += 1;
      cur.tokens7d += e.tokens7d || 0;
      cur.calls7d += e.calls7d || 0;
      map.set(e.provider, cur);
    }
    return [...map.entries()];
  }, [endpoints]);

  const saveEndpoint = async () => {
    if (!name.trim() || !baseUrl.trim() || !modelName.trim()) return;
    const body: Record<string, unknown> = {
      name: name.trim(),
      provider,
      taskType,
      baseUrl: baseUrl.trim(),
      modelName: modelName.trim(),
      rateLimitRpm: Number(rpm) || 60,
      enabled,
    };
    if (apiKey.trim()) body.apiKey = apiKey.trim();
    try {
      if (editingId) {
        await lakehouseApi.updateAiEndpoint(editingId, body);
        toast.success('已更新 AI 模型端点', name);
      } else {
        await lakehouseApi.createAiEndpoint(body);
        toast.success('已注册 AI 模型端点', 'API 密钥已使用 AES-256-GCM 加密存储');
      }
      setModalOpen(false);
      setApiKey('');
      await loadAll();
    } catch (err) {
      toast.error('保存端点失败', safeErrMsg(err));
    }
  };

  const probe = async (ep: AiEndpointItem) => {
    setProbingId(ep.id);
    try {
      const res = await lakehouseApi.probeAiEndpoint(ep.id);
      if (res.status === 'HEALTHY') {
        toast.success(`端点连通正常：${ep.name}`, `延迟 ${res.latencyMs} ms`);
      } else {
        toast.warning(`探测返回：${res.status}`, res.message);
      }
      await loadAll();
    } catch (err) {
      toast.error('探测失败', safeErrMsg(err));
    } finally {
      setProbingId(null);
    }
  };

  const totalTokens7d = endpoints.reduce((s, e) => s + (e.tokens7d || 0), 0);
  const totalCalls = usage.length;

  return (
    <div className="db-page">
      <header className="db-page__header">
        <div className="db-page__title-group">
          <h1 className="db-page__title">AI 网关</h1>
          <p className="db-page__subtitle">统一纳管企业私有与外部 OpenAI 兼容大模型端点，API 密钥全程 AES-256-GCM 加密且永不回显，自动审计 Token 消耗与调用延迟。</p>
        </div>
        <div className="db-page__actions">
          <Button icon="refresh" onClick={() => void loadAll()}>
            刷新
          </Button>
          <Button
            variant="primary"
            icon="plus"
            onClick={() => {
              setEditingId(null);
              setName('');
              setBaseUrl('https://api.openai.com/v1');
              setModelName('gpt-4o-mini');
              setApiKey('');
              setEnabled(true);
              setModalOpen(true);
            }}
          >
            注册模型端点
          </Button>
        </div>
      </header>

      <div className="db-page__body">
        <KpiStrip
          items={[
            { label: '已注册外部端点', value: endpoints.length, sub: '另含内置 SQL 诊断助手' },
            { label: '已启用端点', value: endpoints.filter((e) => e.enabled).length },
            { label: '近 7 日消耗 Token', value: formatNumber(totalTokens7d) },
            { label: '近期审计调用数', value: totalCalls },
          ]}
        />

        <div className="db-tabsline" style={{ marginBottom: 14 }}>
          <Tabs
            value={tab}
            onChange={(id) => setTab(id as typeof tab)}
            tabs={[
              { id: 'endpoints', label: `模型端点（${endpoints.length}）` },
              { id: 'providers', label: `提供方概览（${providerSummary.length}）` },
              { id: 'usage', label: `调用用量与审计日志（${usage.length}）` },
            ]}
          />
        </div>

        {loading ? (
          <div style={{ padding: 48, textAlign: 'center' }}>
            <Spinner size={24} label="正在加载 AI 网关…" />
          </div>
        ) : tab === 'endpoints' ? (
          <>
            <div className="lh-filterbar">
              <div style={{ width: 280 }}>
                <SearchInput value={search} placeholder="搜索端点名、模型名或提供方…" onChange={setSearch} />
              </div>
            </div>
            {filtered.length === 0 ? (
              <EmptyState
                icon="nav-ai-gateway"
                title="暂未注册外部 LLM 端点"
                description="注册企业内网 vLLM / Ollama / DeepSeek / Qwen 或外部 OpenAI 兼容服务后，可在演练场、SQL 助手、智能问数与智能体中直接选用。"
                actions={
                  <Button variant="primary" icon="plus" onClick={() => setModalOpen(true)}>
                    注册第一个模型端点
                  </Button>
                }
              />
            ) : (
              <div className="db-table-scroll">
                <table className="db-table">
                  <thead>
                    <tr>
                      <th>端点名称</th>
                      <th>提供方</th>
                      <th>模型名</th>
                      <th>API 密钥</th>
                      <th>限流 (RPM)</th>
                      <th>连通性状态</th>
                      <th>近 7 日调用 / Token</th>
                      <th style={{ textAlign: 'right' }}>操作</th>
                    </tr>
                  </thead>
                  <tbody>
                    {filtered.map((ep) => (
                      <tr key={ep.id}>
                        <td>
                          <strong>{ep.name}</strong>
                          <div className="muted" style={{ fontSize: 11.5 }}>{ep.baseUrl}</div>
                        </td>
                        <td><Tag>{ep.provider}</Tag></td>
                        <td><code>{ep.modelName}</code></td>
                        <td>
                          {ep.hasApiKey ? (
                            <Tag tone="success">已加密 ({ep.apiKeyHint || '****'})</Tag>
                          ) : (
                            <Tag>无密钥</Tag>
                          )}
                        </td>
                        <td>{ep.rateLimitRpm}</td>
                        <td>
                          <RunStatusTag status={ep.lastProbeStatus ?? 'UNKNOWN'} />
                          {ep.lastProbeMs ? <span className="muted" style={{ fontSize: 11, marginLeft: 4 }}>{ep.lastProbeMs}ms</span> : null}
                        </td>
                        <td className="db-nowrap">
                          {ep.calls7d} 次 / {formatNumber(ep.tokens7d)}
                        </td>
                        <td style={{ textAlign: 'right' }} className="db-nowrap">
                          <Button
                            size="small"
                            variant="primary"
                            loading={probingId === ep.id}
                            onClick={() => void probe(ep)}
                          >
                            连通探测
                          </Button>{' '}
                          <Button
                            size="small"
                            variant="ghost"
                            icon="edit"
                            onClick={() => {
                              setEditingId(ep.id);
                              setName(ep.name);
                              setProvider(ep.provider);
                              setTaskType(ep.taskType);
                              setBaseUrl(ep.baseUrl);
                              setModelName(ep.modelName);
                              setApiKey('');
                              setRpm(String(ep.rateLimitRpm));
                              setEnabled(ep.enabled);
                              setModalOpen(true);
                            }}
                          />{' '}
                          <Button
                            size="small"
                            variant="ghost"
                            icon="trash"
                            onClick={async () => {
                              await lakehouseApi.deleteAiEndpoint(ep.id);
                              toast.success('已删除模型端点', ep.name);
                              await loadAll();
                            }}
                          />
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            )}
          </>
        ) : tab === 'providers' ? (
          providerSummary.length === 0 ? (
            <EmptyState icon="nav-ai-gateway" title="暂无提供方统计" description="注册模型端点后将自动按提供方聚合用量。" />
          ) : (
            <div className="lh-card-grid">
              {providerSummary.map(([prov, stats]) => (
                <div key={prov} className="lh-card">
                  <div className="lh-card__head">
                    <span className="lh-card__title">{prov}</span>
                    <Tag tone="accent">{stats.count} 个端点</Tag>
                  </div>
                  <div className="muted">近 7 日累计调用 {stats.calls7d} 次 · 消耗 {formatNumber(stats.tokens7d)} Tokens</div>
                </div>
              ))}
            </div>
          )
        ) : usage.length === 0 ? (
          <EmptyState icon="history" title="暂无 AI 调用审计日志" description="在 SQL 助手、大模型演练场或智能体发起对话后，所有真实 Token 与延迟都会记录于此。" />
        ) : (
          <div className="db-table-scroll">
            <table className="db-table">
              <thead>
                <tr>
                  <th>调用时间</th>
                  <th>端点名称</th>
                  <th>来源模块</th>
                  <th>账号</th>
                  <th>HTTP 状态</th>
                  <th>输入 / 输出 Token</th>
                  <th>延迟</th>
                  <th>错误信息</th>
                </tr>
              </thead>
              <tbody>
                {usage.map((u) => (
                  <tr key={u.id}>
                    <td className="db-nowrap">{formatDateTime(u.createdAt)}</td>
                    <td>{u.endpointName || u.endpointId}</td>
                    <td><Tag>{u.source}</Tag></td>
                    <td>{u.account}</td>
                    <td>
                      <Tag tone={u.statusCode >= 200 && u.statusCode < 300 ? 'success' : 'danger'}>
                        HTTP {u.statusCode}
                      </Tag>
                    </td>
                    <td className="db-nowrap">
                      {u.promptTokens} / {u.completionTokens}
                    </td>
                    <td className="db-nowrap">{formatDuration(u.latencyMs)}</td>
                    <td>{u.errorMessage || '-'}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </div>

      <Modal
        open={modalOpen}
        onClose={() => setModalOpen(false)}
        title={editingId ? '编辑 AI 模型端点' : '注册 AI 模型端点'}
        width={600}
        footer={
          <>
            <Button onClick={() => setModalOpen(false)}>取消</Button>
            <Button variant="primary" disabled={!name.trim() || !baseUrl.trim() || !modelName.trim()} onClick={() => void saveEndpoint()}>
              安全加密并保存
            </Button>
          </>
        }
      >
        <div className="db-form-stack">
          <Field label="端点显示名称" required>
            <Input value={name} placeholder="例如：企业内网 DeepSeek-V3" onChange={(e) => setName(e.target.value)} />
          </Field>
          <div className="db-form-grid">
            <Field label="提供方">
              <Select aria-label="提供方" value={provider} options={PROVIDERS} onChange={setProvider} />
            </Field>
            <Field label="任务类型">
              <Select
                aria-label="任务类型"
                value={taskType}
                options={[
                  { value: 'CHAT', label: '对话补全 (CHAT)' },
                  { value: 'EMBEDDING', label: '向量嵌入 (EMBEDDING)' },
                ]}
                onChange={setTaskType}
              />
            </Field>
          </div>
          <Field label="OpenAI 兼容服务 Base URL" required hint="例如 http://vllm-svc:8000/v1 或 https://api.deepseek.com/v1（已启用 SSRF 安全校验）">
            <Input value={baseUrl} onChange={(e) => setBaseUrl(e.target.value)} />
          </Field>
          <div className="db-form-grid">
            <Field label="上游模型标识 (model)" required>
              <Input value={modelName} placeholder="deepseek-chat / qwen2.5-72b" onChange={(e) => setModelName(e.target.value)} />
            </Field>
            <Field label="每分钟限流 (RPM)">
              <Input type="number" value={rpm} onChange={(e) => setRpm(e.target.value)} />
            </Field>
          </div>
          <Field label="API 密钥（AES-256-GCM 加密存储）" hint={editingId ? '留空表示保持原有密钥不变' : '内网免密 vLLM 可留空'}>
            <Input type="password" value={apiKey} placeholder="sk-..." onChange={(e) => setApiKey(e.target.value)} />
          </Field>
          <Switch checked={enabled} onChange={setEnabled} label="启用该模型端点" />
        </div>
      </Modal>
    </div>
  );
};
