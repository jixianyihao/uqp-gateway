import React, { useCallback, useEffect, useState } from 'react';
import {
  lakehouseApi,
  type RegisteredModelItem,
  type ServingEndpointItem,
  type ServingLogItem,
} from '../api/lakehouseApi';
import {
  Alert,
  Button,
  Drawer,
  EmptyState,
  Field,
  Input,
  Modal,
  Select,
  Spinner,
  Tag,
  Textarea,
  toast,
} from '../components';
import { formatDateTime, formatDuration } from '../lib/format';
import { useAppStore } from '../store/appStore';
import { KpiStrip, RunStatusTag, safeErrMsg } from './lakehouse/shared';

export const ServingPage: React.FC = () => {
  const navParams = useAppStore((s) => s.navParams);
  const setNavParam = useAppStore((s) => s.setNavParam);

  const [endpoints, setEndpoints] = useState<ServingEndpointItem[]>([]);
  const [models, setModels] = useState<RegisteredModelItem[]>([]);
  const [loading, setLoading] = useState(true);

  const [createOpen, setCreateOpen] = useState(false);
  const [name, setName] = useState('');
  const [desc, setDesc] = useState('');
  const [modelName, setModelName] = useState('');
  const [modelVersion, setModelVersion] = useState('1');
  const [targetUrl, setTargetUrl] = useState('');
  const [trafficPct, setTrafficPct] = useState('100');
  const [authHeader, setAuthHeader] = useState('');

  const [testTarget, setTestTarget] = useState<ServingEndpointItem | null>(null);
  const [payloadText, setPayloadText] = useState('{\n  "inputs": [{"acctbal": 5200.0, "mktsegment": "BUILDING"}]\n}');
  const [invoking, setInvoking] = useState(false);
  const [invokeResp, setInvokeResp] = useState<{ statusCode: number; latencyMs: number; responseBody: string; error?: string } | null>(null);
  const [logs, setLogs] = useState<ServingLogItem[]>([]);

  const loadAll = useCallback(async () => {
    setLoading(true);
    try {
      const [eps, mdls] = await Promise.all([lakehouseApi.listServingEndpoints(), lakehouseApi.listModels()]);
      setEndpoints(eps);
      setModels(mdls);
    } catch (err) {
      toast.error('加载在线推理服务失败', safeErrMsg(err));
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    void loadAll();
  }, [loadAll]);

  useEffect(() => {
    if (navParams.filter === 'create') {
      if (navParams.q) {
        const [mn, mv] = navParams.q.split(':v');
        setModelName(mn || '');
        setModelVersion(mv || '1');
        setName(`${mn || 'model'}-serving`);
      }
      setCreateOpen(true);
      setNavParam('filter', undefined);
      setNavParam('q', undefined);
    }
  }, [navParams.filter, navParams.q, setNavParam]);

  const createEndpoint = async () => {
    if (!name.trim() || !targetUrl.trim()) return;
    try {
      await lakehouseApi.createServingEndpoint({
        name: name.trim(),
        description: desc.trim(),
        modelName: modelName.trim(),
        modelVersion: Number(modelVersion) || 1,
        targetUrl: targetUrl.trim(),
        trafficPct: Number(trafficPct) || 100,
        authHeader: authHeader.trim(),
      });
      setCreateOpen(false);
      setName('');
      setDesc('');
      setAuthHeader('');
      toast.success('已注册模型在线推理端点');
      await loadAll();
    } catch (err) {
      toast.error('注册推理端点失败', safeErrMsg(err));
    }
  };

  const openTestDrawer = async (ep: ServingEndpointItem) => {
    setTestTarget(ep);
    setInvokeResp(null);
    try {
      setLogs(await lakehouseApi.listServingLogs(ep.id, 30));
    } catch {
      setLogs([]);
    }
  };

  const invoke = async () => {
    if (!testTarget) return;
    let payload: Record<string, unknown>;
    try {
      payload = JSON.parse(payloadText) as Record<string, unknown>;
    } catch {
      toast.error('请求体必须是合法 JSON');
      return;
    }
    setInvoking(true);
    try {
      const res = await lakehouseApi.invokeServingEndpoint(testTarget.id, payload);
      setInvokeResp(res);
      setTestTarget(res.endpoint);
      setLogs(await lakehouseApi.listServingLogs(testTarget.id, 30));
      await loadAll();
    } catch (err) {
      toast.error('在线推理调用失败', safeErrMsg(err));
    } finally {
      setInvoking(false);
    }
  };

  return (
    <div className="db-page">
      <header className="db-page__header">
        <div className="db-page__title-group">
          <h1 className="db-page__title">在线推理服务</h1>
          <p className="db-page__subtitle">纳管 Triton / vLLM / BentoML / TorchServe 等企业在线模型推理端点，支持加密鉴权头、灰度流量配置与实时 JSON 推理压测审计。</p>
        </div>
        <div className="db-page__actions">
          <Button icon="refresh" onClick={() => void loadAll()}>
            刷新
          </Button>
          <Button variant="primary" icon="plus" onClick={() => setCreateOpen(true)}>
            新建推理端点
          </Button>
        </div>
      </header>

      <div className="db-page__body">
        <KpiStrip
          items={[
            { label: '在线推理端点', value: endpoints.length },
            { label: '就绪可用', value: endpoints.filter((e) => e.status === 'READY').length },
            { label: '累计真实推理调用', value: endpoints.reduce((s, e) => s + (e.requestCount || 0), 0) },
          ]}
        />

        {loading ? (
          <div style={{ padding: 48, textAlign: 'center' }}>
            <Spinner size={24} label="正在加载推理服务…" />
          </div>
        ) : endpoints.length === 0 ? (
          <EmptyState
            icon="nav-serving"
            title="暂无在线推理端点"
            description="注册推理服务 HTTP/HTTPS 地址并绑定模型版本，即可在此在线发送 JSON Payload 实时测试并记录延迟与审计日志。"
            actions={
              <Button variant="primary" icon="plus" onClick={() => setCreateOpen(true)}>
                新建推理端点
              </Button>
            }
          />
        ) : (
          <div className="db-table-scroll">
            <table className="db-table">
              <thead>
                <tr>
                  <th>端点名称</th>
                  <th>绑定模型版本</th>
                  <th>目标地址</th>
                  <th>流量占比</th>
                  <th>状态</th>
                  <th>累计调用 / 平均延迟</th>
                  <th>最近调用</th>
                  <th style={{ textAlign: 'right' }}>操作</th>
                </tr>
              </thead>
              <tbody>
                {endpoints.map((ep) => (
                  <tr key={ep.id}>
                    <td>
                      <strong>{ep.name}</strong>
                      {ep.description ? <div className="muted" style={{ fontSize: 12 }}>{ep.description}</div> : null}
                    </td>
                    <td>
                      {ep.modelName ? (
                        <Tag tone="accent">
                          {ep.modelName} {ep.modelVersion ? `v${ep.modelVersion}` : ''}
                        </Tag>
                      ) : (
                        '-'
                      )}
                    </td>
                    <td><code>{ep.targetUrl}</code></td>
                    <td>{ep.trafficPct}%</td>
                    <td><RunStatusTag status={ep.status} /></td>
                    <td className="db-nowrap">
                      {ep.requestCount} 次 · {formatDuration(ep.avgLatencyMs)}
                    </td>
                    <td className="db-nowrap">{ep.lastInvokedAt ? formatDateTime(ep.lastInvokedAt) : '未调用'}</td>
                    <td style={{ textAlign: 'right' }} className="db-nowrap">
                      <Button size="small" variant="primary" icon="play" onClick={() => void openTestDrawer(ep)}>
                        在线测试
                      </Button>{' '}
                      <Button
                        size="small"
                        variant="ghost"
                        icon="trash"
                        onClick={async () => {
                          await lakehouseApi.deleteServingEndpoint(ep.id);
                          toast.success('已删除推理端点', ep.name);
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
      </div>

      <Modal
        open={createOpen}
        onClose={() => setCreateOpen(false)}
        title="新建模型在线推理端点"
        width={600}
        footer={
          <>
            <Button onClick={() => setCreateOpen(false)}>取消</Button>
            <Button variant="primary" disabled={!name.trim() || !targetUrl.trim()} onClick={() => void createEndpoint()}>
              保存推理端点
            </Button>
          </>
        }
      >
        <div className="db-form-stack">
          <Field label="推理端点名称" required>
            <Input value={name} placeholder="例如：churn-predict-prod" onChange={(e) => setName(e.target.value)} />
          </Field>
          <div className="db-form-grid">
            <Field label="绑定注册模型">
              {models.length > 0 ? (
                <Select
                  aria-label="绑定模型"
                  value={modelName}
                  options={[{ value: '', label: '手动输入/不绑定' }, ...models.map((m) => ({ value: m.name, label: m.name }))]}
                  onChange={setModelName}
                />
              ) : (
                <Input value={modelName} placeholder="模型名称" onChange={(e) => setModelName(e.target.value)} />
              )}
            </Field>
            <Field label="版本号">
              <Input type="number" value={modelVersion} onChange={(e) => setModelVersion(e.target.value)} />
            </Field>
          </div>
          <Field label="推理目标 HTTP/HTTPS 地址 (targetUrl)" required hint="支持 K8s 内部服务与外部推理网关，启用 SSRF 安全校验">
            <Input value={targetUrl} placeholder="http://model-server.uqp.svc:8080/invocations" onChange={(e) => setTargetUrl(e.target.value)} />
          </Field>
          <div className="db-form-grid">
            <Field label="流量权重 (%)">
              <Input type="number" value={trafficPct} onChange={(e) => setTrafficPct(e.target.value)} />
            </Field>
            <Field label="鉴权 Header（选填，AES 加密）">
              <Input type="password" value={authHeader} placeholder="Bearer ..." onChange={(e) => setAuthHeader(e.target.value)} />
            </Field>
          </div>
          <Field label="描述">
            <Input value={desc} onChange={(e) => setDesc(e.target.value)} />
          </Field>
        </div>
      </Modal>

      <Drawer open={Boolean(testTarget)} onClose={() => setTestTarget(null)} title={testTarget ? `在线推理调试 · ${testTarget.name}` : ''} width={640}>
        {testTarget ? (
          <div className="db-form-stack">
            <div className="muted" style={{ fontSize: 12 }}>
              目标地址：<code>{testTarget.targetUrl}</code>
            </div>
            <Field label="请求 JSON Payload">
              <Textarea value={payloadText} style={{ fontFamily: 'var(--db-mono)', minHeight: 110 }} onChange={(e) => setPayloadText(e.target.value)} />
            </Field>
            <div className="row" style={{ justifyContent: 'flex-end' }}>
              <Button variant="primary" icon="send" loading={invoking} onClick={() => void invoke()}>
                发送真实推理请求
              </Button>
            </div>

            {invokeResp ? (
              <div className="db-drawersection">
                <div className="row gap-2" style={{ marginBottom: 6 }}>
                  <Tag tone={invokeResp.statusCode >= 200 && invokeResp.statusCode < 300 ? 'success' : 'danger'}>
                    HTTP {invokeResp.statusCode}
                  </Tag>
                  <span className="muted" style={{ fontSize: 12 }}>耗时 {formatDuration(invokeResp.latencyMs)}</span>
                </div>
                {invokeResp.error ? <Alert tone="error" title="调用异常">{invokeResp.error}</Alert> : null}
                {invokeResp.responseBody ? <pre className="db-sqlblock">{invokeResp.responseBody}</pre> : null}
              </div>
            ) : null}

            <div className="db-drawersection">
              <div className="db-drawersection__title">历史调用审计日志（最近 {logs.length} 条）</div>
              {logs.length === 0 ? (
                <div className="muted" style={{ fontSize: 12 }}>暂无调用记录。</div>
              ) : (
                logs.map((l) => (
                  <div key={l.id} className="lh-step-card" style={{ flexDirection: 'column', alignItems: 'stretch' }}>
                    <div className="row" style={{ justifyContent: 'space-between' }}>
                      <Tag tone={l.statusCode >= 200 && l.statusCode < 300 ? 'success' : 'danger'}>HTTP {l.statusCode}</Tag>
                      <span className="muted" style={{ fontSize: 11.5 }}>
                        {l.account} · {formatDuration(l.latencyMs)} · {formatDateTime(l.createdAt)}
                      </span>
                    </div>
                    {l.errorMessage ? (
                      <div style={{ color: 'var(--db-danger-text)', fontSize: 12, marginTop: 4 }}>{l.errorMessage}</div>
                    ) : null}
                  </div>
                ))
              )}
            </div>
          </div>
        ) : null}
      </Drawer>
    </div>
  );
};
