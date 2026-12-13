import React, { useCallback, useEffect, useState } from 'react';
import { lakehouseApi, type AgentItem, type AiEndpointItem } from '../api/lakehouseApi';
import {
  Button,
  Checkbox,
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
import {
  DatasourcePicker,
  KpiStrip,
  RunStatusTag,
  safeErrMsg,
  useDefaultDatasource,
} from './lakehouse/shared';

const AVAILABLE_TOOLS = [
  { id: 'catalog_probe', label: '数据目录探测 (catalog_probe)', desc: '实时查询当前租户已授权的数据源与目录列表' },
  { id: 'uqp_sql_query', label: '受控只读 SQL 执行 (uqp_sql_query)', desc: '经 UQP 网关安全执行只读 SQL 并返回结果行数' },
  { id: 'alert_check', label: 'SQL 告警巡检 (alert_check)', desc: '实时巡检当前租户所有监控告警触发状态' },
];

export const AgentsPage: React.FC = () => {
  const defaultDs = useDefaultDatasource();
  const [agents, setAgents] = useState<AgentItem[]>([]);
  const [endpoints, setEndpoints] = useState<AiEndpointItem[]>([]);
  const [loading, setLoading] = useState(true);

  const [createOpen, setCreateOpen] = useState(false);
  const [name, setName] = useState('');
  const [desc, setDesc] = useState('');
  const [endpointId, setEndpointId] = useState('builtin-uqp-sql');
  const [sysPrompt, setSysPrompt] = useState('你是企业湖仓数据巡检与分析智能体，严格执行只读操作并输出简洁中文报告。');
  const [selectedTools, setSelectedTools] = useState<string[]>(['catalog_probe', 'uqp_sql_query', 'alert_check']);
  const [ds, setDs] = useState(defaultDs);

  const [runAgentTarget, setRunAgentTarget] = useState<AgentItem | null>(null);
  const [runInput, setRunInput] = useState('巡检当前租户的数据源目录与告警状态，并执行 ```sql\nSELECT COUNT(*) AS orders_cnt FROM tpch.tiny.orders\n```');
  const [running, setRunning] = useState(false);
  const [runOutput, setRunOutput] = useState<{
    answer: string;
    toolTrace: Array<Record<string, unknown>>;
    durationMs: number;
  } | null>(null);

  const loadAll = useCallback(async () => {
    setLoading(true);
    try {
      const [a, eps] = await Promise.all([lakehouseApi.listAgents(), lakehouseApi.listAiEndpoints()]);
      setAgents(a);
      setEndpoints(eps);
    } catch (err) {
      toast.error('加载智能体列表失败', safeErrMsg(err));
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    void loadAll();
  }, [loadAll]);

  const createAgent = async () => {
    if (!name.trim()) return;
    try {
      await lakehouseApi.createAgent({
        name: name.trim(),
        description: desc.trim(),
        endpointId,
        systemPrompt: sysPrompt.trim(),
        tools: selectedTools,
        defaultCid: ds.cid,
        defaultEngine: ds.engine,
        defaultCatalog: ds.catalog,
      });
      setCreateOpen(false);
      setName('');
      setDesc('');
      toast.success('已创建湖仓智能体');
      await loadAll();
    } catch (err) {
      toast.error('创建智能体失败', safeErrMsg(err));
    }
  };

  const executeAgent = async () => {
    if (!runAgentTarget || !runInput.trim()) return;
    setRunning(true);
    try {
      const res = await lakehouseApi.runAgent(runAgentTarget.id, runInput.trim());
      setRunOutput(res);
      toast.success('智能体执行完成', `耗时 ${formatDuration(res.durationMs)}`);
      await loadAll();
    } catch (err) {
      toast.error('试运行失败', safeErrMsg(err));
    } finally {
      setRunning(false);
    }
  };

  return (
    <div className="db-page">
      <header className="db-page__header">
        <div className="db-page__title-group">
          <h1 className="db-page__title">智能体中心</h1>
          <p className="db-page__subtitle">编排绑定真实 UQP 工具链（目录探测、受控只读 SQL、告警巡检）与 AI 网关模型的企业智能体，支持在线沙盒试运行与链路追踪。</p>
        </div>
        <div className="db-page__actions">
          <Button icon="refresh" onClick={() => void loadAll()}>
            刷新
          </Button>
          <Button
            variant="primary"
            icon="plus"
            onClick={() => {
              setDs(defaultDs);
              setCreateOpen(true);
            }}
          >
            新建智能体
          </Button>
        </div>
      </header>

      <div className="db-page__body">
        <KpiStrip
          items={[
            { label: '已部署智能体', value: agents.length },
            { label: '累计真实执行次数', value: agents.reduce((s, a) => s + (a.runCount || 0), 0) },
            { label: '内置湖仓工具数', value: AVAILABLE_TOOLS.length },
          ]}
        />

        {loading ? (
          <div style={{ padding: 48, textAlign: 'center' }}>
            <Spinner size={24} label="正在加载智能体…" />
          </div>
        ) : agents.length === 0 ? (
          <EmptyState
            icon="nav-agents"
            title="暂无企业智能体"
            description="创建一个绑定 UQP 目录探测、只读 SQL 与告警巡检工具的智能体，即可在沙盒中一键触发真实工具调用。"
            actions={
              <Button variant="primary" icon="plus" onClick={() => setCreateOpen(true)}>
                新建智能体
              </Button>
            }
          />
        ) : (
          <div className="lh-card-grid">
            {agents.map((a) => (
              <div key={a.id} className="lh-card">
                <div className="lh-card__head">
                  <span className="lh-card__title">{a.name}</span>
                  <RunStatusTag status={a.status} />
                </div>
                <div className="lh-card__desc">{a.description || a.systemPrompt}</div>
                <div className="row gap-1" style={{ flexWrap: 'wrap' }}>
                  {(a.tools ?? []).map((t) => (
                    <Tag key={t} tone="accent">
                      {t}
                    </Tag>
                  ))}
                </div>
                <div className="lh-card__foot">
                  <span>
                    已运行 {a.runCount} 次 · {a.owner} · {formatDateTime(a.updatedAt)}
                  </span>
                  <div className="row gap-1">
                    <Button
                      size="small"
                      variant="primary"
                      icon="play"
                      onClick={() => {
                        setRunAgentTarget(a);
                        setRunOutput(null);
                      }}
                    >
                      在线试运行
                    </Button>
                    <Button
                      size="small"
                      variant="ghost"
                      icon="trash"
                      onClick={async () => {
                        await lakehouseApi.deleteAgent(a.id);
                        toast.success('已删除智能体', a.name);
                        await loadAll();
                      }}
                    />
                  </div>
                </div>
              </div>
            ))}
          </div>
        )}
      </div>

      <Modal
        open={createOpen}
        onClose={() => setCreateOpen(false)}
        title="新建湖仓智能体"
        width={620}
        footer={
          <>
            <Button onClick={() => setCreateOpen(false)}>取消</Button>
            <Button variant="primary" disabled={!name.trim()} onClick={() => void createAgent()}>
              创建智能体
            </Button>
          </>
        }
      >
        <div className="db-form-stack">
          <Field label="智能体名称" required>
            <Input value={name} placeholder="例如：数仓每日质量巡检助手" onChange={(e) => setName(e.target.value)} />
          </Field>
          <Field label="功能说明">
            <Input value={desc} placeholder="简述该智能体的适用场景与权限范围" onChange={(e) => setDesc(e.target.value)} />
          </Field>
          <Field label="绑定推理模型">
            <Select
              aria-label="绑定模型"
              value={endpointId}
              options={[
                { value: 'builtin-uqp-sql', label: '内置确定性工具汇总引擎（零配置）' },
                ...endpoints.map((ep) => ({ value: ep.id, label: `${ep.name}（${ep.modelName}）` })),
              ]}
              onChange={setEndpointId}
            />
          </Field>
          <Field label="默认执行数据源">
            <DatasourcePicker value={`${ds.cid}::${ds.catalog}`} onChange={setDs} />
          </Field>
          <Field label="授权工具集">
            <div className="db-form-stack" style={{ gap: 6 }}>
              {AVAILABLE_TOOLS.map((t) => (
                <Checkbox
                  key={t.id}
                  checked={selectedTools.includes(t.id)}
                  onChange={(checked) =>
                    setSelectedTools((prev) => (checked ? [...prev, t.id] : prev.filter((x) => x !== t.id)))
                  }
                  label={`${t.label} — ${t.desc}`}
                />
              ))}
            </div>
          </Field>
          <Field label="系统提示词 (System Prompt)">
            <Textarea value={sysPrompt} onChange={(e) => setSysPrompt(e.target.value)} />
          </Field>
        </div>
      </Modal>

      <Drawer
        open={Boolean(runAgentTarget)}
        onClose={() => setRunAgentTarget(null)}
        title={runAgentTarget ? `智能体试运行沙盒 · ${runAgentTarget.name}` : ''}
        width={620}
      >
        {runAgentTarget ? (
          <div className="db-form-stack">
            <Field label="输入执行任务指令（可在指令中附带 ```sql ... ``` 只读查询）">
              <Textarea value={runInput} style={{ minHeight: 100 }} onChange={(e) => setRunInput(e.target.value)} />
            </Field>
            <div className="row" style={{ justifyContent: 'flex-end' }}>
              <Button variant="primary" icon="play" loading={running} onClick={() => void executeAgent()}>
                运行工具链
              </Button>
            </div>

            {runOutput ? (
              <>
                <div className="db-drawersection">
                  <div className="db-drawersection__title">工具调用链路（总耗时 {formatDuration(runOutput.durationMs)}）</div>
                  {runOutput.toolTrace.map((tr, idx) => (
                    <div key={idx} className="lh-step-card" style={{ flexDirection: 'column', alignItems: 'stretch' }}>
                      <div className="row" style={{ justifyContent: 'space-between' }}>
                        <strong>{String(tr.tool ?? '')}</strong>
                        <RunStatusTag status={String(tr.status ?? 'UNKNOWN')} />
                      </div>
                      <div className="muted" style={{ fontSize: 12, marginTop: 4 }}>
                        {String(tr.summary ?? '')}
                      </div>
                    </div>
                  ))}
                </div>
                <div className="db-drawersection">
                  <div className="db-drawersection__title">智能体输出报告</div>
                  <div className="lh-chat-msg" style={{ whiteSpace: 'pre-wrap' }}>
                    {runOutput.answer}
                  </div>
                </div>
              </>
            ) : null}
          </div>
        ) : null}
      </Drawer>
    </div>
  );
};
