import React, { useCallback, useEffect, useMemo, useState } from 'react';
import { lakehouseApi, type MlExperimentItem, type MlRunItem } from '../api/lakehouseApi';
import {
  Button,
  EmptyState,
  Field,
  Input,
  Modal,
  SearchInput,
  Select,
  Spinner,
  Tabs,
  Tag,
  Textarea,
  toast,
} from '../components';
import { formatDateTime, formatDuration } from '../lib/format';
import { useAppStore } from '../store/appStore';
import {
  FavoriteStarButton,
  FilterChip,
  KpiStrip,
  PageBackHeader,
  RunStatusTag,
  safeErrMsg,
} from './lakehouse/shared';

const EXP_TYPE_LABEL: Record<string, string> = {
  ML: '机器学习',
  AGENT: '智能体评测',
  FORECASTING: '时序预测',
};

export const ExperimentsPage: React.FC = () => {
  const navigate = useAppStore((s) => s.navigate);
  const [experiments, setExperiments] = useState<MlExperimentItem[]>([]);
  const [loading, setLoading] = useState(true);
  const [tab, setTab] = useState<'ALL' | 'ML' | 'AGENT' | 'FORECASTING'>('ALL');
  const [search, setSearch] = useState('');
  const [onlyFavorite, setOnlyFavorite] = useState(false);

  const [activeExp, setActiveExp] = useState<MlExperimentItem | null>(null);
  const [createOpen, setCreateOpen] = useState(false);
  const [name, setName] = useState('');
  const [expType, setExpType] = useState<'ML' | 'AGENT' | 'FORECASTING'>('ML');
  const [desc, setDesc] = useState('');

  const [runOpen, setRunOpen] = useState(false);
  const [runName, setRunName] = useState('xgb-lr0.05-d6');
  const [paramsJson, setParamsJson] = useState('{\n  "learning_rate": 0.05,\n  "max_depth": 6,\n  "n_estimators": 300\n}');
  const [metricsJson, setMetricsJson] = useState('{\n  "auc": 0.934,\n  "f1": 0.882,\n  "rmse": 0.142\n}');
  const [durationMs, setDurationMs] = useState('18400');

  const loadList = useCallback(async () => {
    setLoading(true);
    try {
      setExperiments(await lakehouseApi.listExperiments());
    } catch (err) {
      toast.error('加载实验列表失败', safeErrMsg(err));
    } finally {
      setLoading(false);
    }
  }, []);

  const openExperiment = async (id: string) => {
    try {
      setActiveExp(await lakehouseApi.getExperiment(id));
    } catch (err) {
      toast.error('加载实验详情失败', safeErrMsg(err));
    }
  };

  useEffect(() => {
    void loadList();
  }, [loadList]);

  const filtered = useMemo(() => {
    const q = search.trim().toLowerCase();
    return experiments.filter((e) => {
      if (tab !== 'ALL' && e.expType !== tab) return false;
      if (onlyFavorite && !e.favorite) return false;
      if (!q) return true;
      return e.name.toLowerCase().includes(q) || e.description.toLowerCase().includes(q) || e.owner.toLowerCase().includes(q);
    });
  }, [experiments, tab, onlyFavorite, search]);

  const createExp = async () => {
    if (!name.trim()) return;
    try {
      const created = await lakehouseApi.createExperiment({
        name: name.trim(),
        expType,
        description: desc.trim(),
      });
      setCreateOpen(false);
      setName('');
      setDesc('');
      toast.success('已创建追踪实验', created.name);
      await loadList();
      setActiveExp(created);
    } catch (err) {
      toast.error('创建实验失败', safeErrMsg(err));
    }
  };

  const logRun = async () => {
    if (!activeExp) return;
    let params: Record<string, unknown>;
    let metrics: Record<string, number>;
    try {
      params = JSON.parse(paramsJson) as Record<string, unknown>;
      metrics = JSON.parse(metricsJson) as Record<string, number>;
    } catch {
      toast.error('JSON 格式无效', '请检查超参数与评估指标是否为合法 JSON 对象');
      return;
    }
    try {
      const updated = await lakehouseApi.logMlRun(activeExp.id, {
        runName: runName.trim(),
        status: 'FINISHED',
        params,
        metrics,
        durationMs: Number(durationMs) || 0,
      });
      setActiveExp(updated);
      setRunOpen(false);
      toast.success('已记录一次训练 Run', runName);
    } catch (err) {
      toast.error('记录 Run 失败', safeErrMsg(err));
    }
  };

  const promoteRunToModel = async (r: MlRunItem) => {
    if (!activeExp) return;
    const modelName = `${activeExp.name.replace(/\s+/g, '_')}_model_${Date.now().toString(36).slice(-4)}`;
    try {
      const mdl = await lakehouseApi.createModel({
        name: modelName,
        description: `由实验 [${activeExp.name}] 的 Run [${r.runName}] 晋升注册`,
        framework: activeExp.expType === 'AGENT' ? 'AgentEval' : 'XGBoost/PyTorch',
        sourceRunId: r.id,
        metrics: r.metrics,
        stage: 'STAGING',
        aliases: ['champion'],
      });
      toast.success('已晋升至模型注册表', `${mdl.name} v1（预发布）`);
      navigate('models', { id: mdl.id });
    } catch (err) {
      toast.error('晋升模型失败', safeErrMsg(err));
    }
  };

  if (activeExp) {
    const runs = activeExp.runs ?? [];
    const primaryMetricKey = Object.keys(runs[0]?.metrics ?? {})[0] ?? '';
    const maxMetric = Math.max(
      0.001,
      ...runs.map((r) => Number(r.metrics?.[primaryMetricKey] ?? 0)),
    );
    return (
      <div className="db-page">
        <PageBackHeader
          title={`实验追踪 · ${activeExp.name}`}
          subtitle={`${EXP_TYPE_LABEL[activeExp.expType] ?? activeExp.expType} · 产物路径 ${activeExp.artifactLocation} · 负责人 ${activeExp.owner}`}
          onBack={() => {
            setActiveExp(null);
            void loadList();
          }}
          actions={
            <Button variant="primary" icon="plus" onClick={() => setRunOpen(true)}>
              记录新训练 Run
            </Button>
          }
        />

        <div className="db-page__body">
          {primaryMetricKey && runs.length > 0 ? (
            <div className="lh-histogram-box">
              <strong style={{ fontSize: 13 }}>核心指标对比：{primaryMetricKey}</strong>
              <div style={{ display: 'flex', flexDirection: 'column', gap: 6, marginTop: 10 }}>
                {runs.slice(0, 8).map((r) => {
                  const val = Number(r.metrics?.[primaryMetricKey] ?? 0);
                  const pct = Math.max(4, Math.min(100, Math.round((val / maxMetric) * 100)));
                  return (
                    <div key={r.id} className="row gap-2">
                      <span style={{ width: 160, fontSize: 12 }} className="truncate">
                        {r.runName}
                      </span>
                      <div style={{ flex: 1, height: 14, background: 'var(--db-surface-subtle)', borderRadius: 4, overflow: 'hidden' }}>
                        <div style={{ width: `${pct}%`, height: '100%', background: '#2272b4' }} />
                      </div>
                      <strong style={{ width: 70, textAlign: 'right', fontSize: 12 }}>{val}</strong>
                    </div>
                  );
                })}
              </div>
            </div>
          ) : null}

          {runs.length === 0 ? (
            <EmptyState
              icon="nav-experiments"
              title="该实验尚未记录训练 Run"
              description="点击「记录新训练 Run」写入超参数（params）与评估指标（metrics），并支持一键晋升至模型注册表。"
              actions={
                <Button variant="primary" icon="plus" onClick={() => setRunOpen(true)}>
                  记录第一次 Run
                </Button>
              }
            />
          ) : (
            <div className="db-table-scroll">
              <table className="db-table">
                <thead>
                  <tr>
                    <th>Run 名称</th>
                    <th>状态</th>
                    <th>超参数 (Params)</th>
                    <th>评估指标 (Metrics)</th>
                    <th>训练耗时</th>
                    <th>时间</th>
                    <th style={{ textAlign: 'right' }}>操作</th>
                  </tr>
                </thead>
                <tbody>
                  {runs.map((r) => (
                    <tr key={r.id}>
                      <td>
                        <strong>{r.runName}</strong>
                        <div className="muted" style={{ fontSize: 11 }}>{r.id}</div>
                      </td>
                      <td>
                        <RunStatusTag status={r.status} />
                      </td>
                      <td>
                        <div className="row gap-1" style={{ flexWrap: 'wrap' }}>
                          {Object.entries(r.params ?? {}).map(([k, v]) => (
                            <Tag key={k}>
                              {k}={String(v)}
                            </Tag>
                          ))}
                        </div>
                      </td>
                      <td>
                        <div className="row gap-1" style={{ flexWrap: 'wrap' }}>
                          {Object.entries(r.metrics ?? {}).map(([k, v]) => (
                            <Tag key={k} tone="accent">
                              {k}: {String(v)}
                            </Tag>
                          ))}
                        </div>
                      </td>
                      <td className="db-nowrap">{formatDuration(r.durationMs)}</td>
                      <td className="db-nowrap">{formatDateTime(r.startedAt)}</td>
                      <td style={{ textAlign: 'right' }} className="db-nowrap">
                        <Button size="small" variant="primary" onClick={() => void promoteRunToModel(r)}>
                          晋升注册为模型
                        </Button>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </div>

        <Modal
          open={runOpen}
          onClose={() => setRunOpen(false)}
          title="记录新的训练 Run"
          width={600}
          footer={
            <>
              <Button onClick={() => setRunOpen(false)}>取消</Button>
              <Button variant="primary" disabled={!runName.trim()} onClick={() => void logRun()}>
                写入实验记录
              </Button>
            </>
          }
        >
          <div className="db-form-stack">
            <div className="db-form-grid">
              <Field label="Run 名称" required>
                <Input value={runName} onChange={(e) => setRunName(e.target.value)} />
              </Field>
              <Field label="训练耗时 (ms)">
                <Input type="number" value={durationMs} onChange={(e) => setDurationMs(e.target.value)} />
              </Field>
            </div>
            <Field label="超参数 JSON (Params)">
              <Textarea value={paramsJson} style={{ fontFamily: 'var(--db-mono)', minHeight: 88 }} onChange={(e) => setParamsJson(e.target.value)} />
            </Field>
            <Field label="评估指标 JSON (Metrics)">
              <Textarea value={metricsJson} style={{ fontFamily: 'var(--db-mono)', minHeight: 88 }} onChange={(e) => setMetricsJson(e.target.value)} />
            </Field>
          </div>
        </Modal>
      </div>
    );
  }

  return (
    <div className="db-page">
      <header className="db-page__header">
        <div className="db-page__title-group">
          <h1 className="db-page__title">机器学习实验追踪</h1>
          <p className="db-page__subtitle">统一管理机器学习、智能体评测与时序预测实验，持久化每次训练 Run 的超参数、指标对比并一键晋升至模型注册表。</p>
        </div>
        <div className="db-page__actions">
          <Button icon="refresh" onClick={() => void loadList()}>
            刷新
          </Button>
          <Button variant="primary" icon="plus" onClick={() => setCreateOpen(true)}>
            新建实验
          </Button>
        </div>
      </header>

      <div className="db-page__body">
        <KpiStrip
          items={[
            { label: '实验总数', value: experiments.length },
            { label: '累计训练 Run', value: experiments.reduce((s, e) => s + (e.runCount ?? 0), 0) },
          ]}
        />

        <div className="db-tabsline" style={{ marginBottom: 14 }}>
          <Tabs
            value={tab}
            onChange={(id) => setTab(id as typeof tab)}
            tabs={[
              { id: 'ALL', label: `全部（${experiments.length}）` },
              { id: 'ML', label: `机器学习（${experiments.filter((e) => e.expType === 'ML').length}）` },
              { id: 'AGENT', label: `智能体评测（${experiments.filter((e) => e.expType === 'AGENT').length}）` },
              { id: 'FORECASTING', label: `时序预测（${experiments.filter((e) => e.expType === 'FORECASTING').length}）` },
            ]}
          />
        </div>

        <div className="lh-filterbar">
          <div style={{ width: 280 }}>
            <SearchInput value={search} placeholder="搜索实验名称或负责人…" onChange={setSearch} />
          </div>
          <FilterChip active={onlyFavorite} onClick={() => setOnlyFavorite((v) => !v)}>
            仅看收藏
          </FilterChip>
        </div>

        {loading ? (
          <div style={{ padding: 48, textAlign: 'center' }}>
            <Spinner size={24} label="正在加载实验…" />
          </div>
        ) : filtered.length === 0 ? (
          <EmptyState
            icon="nav-experiments"
            title="暂无追踪实验"
            description="创建实验并记录多次训练 Run 的指标对比，选中最优模型一键晋升注册。"
            actions={
              <Button variant="primary" icon="plus" onClick={() => setCreateOpen(true)}>
                新建实验
              </Button>
            }
          />
        ) : (
          <div className="db-table-scroll">
            <table className="db-table">
              <thead>
                <tr>
                  <th>实验名称</th>
                  <th>类型</th>
                  <th>Run 数</th>
                  <th>产物存储路径</th>
                  <th>负责人</th>
                  <th>更新时间</th>
                  <th style={{ textAlign: 'right' }}>操作</th>
                </tr>
              </thead>
              <tbody>
                {filtered.map((e) => (
                  <tr key={e.id}>
                    <td>
                      <div className="db-namecell">
                        <FavoriteStarButton
                          active={e.favorite}
                          onClick={async () => {
                            await lakehouseApi.updateExperiment(e.id, { favorite: !e.favorite });
                            await loadList();
                          }}
                        />
                        <button type="button" className="db-namecell__link" onClick={() => void openExperiment(e.id)}>
                          {e.name}
                        </button>
                      </div>
                    </td>
                    <td><Tag tone="accent">{EXP_TYPE_LABEL[e.expType] ?? e.expType}</Tag></td>
                    <td>{e.runCount ?? 0}</td>
                    <td><code>{e.artifactLocation}</code></td>
                    <td>{e.owner}</td>
                    <td className="db-nowrap">{formatDateTime(e.updatedAt)}</td>
                    <td style={{ textAlign: 'right' }} className="db-nowrap">
                      <Button size="small" variant="primary" onClick={() => void openExperiment(e.id)}>
                        查看 Runs
                      </Button>{' '}
                      <Button
                        size="small"
                        variant="ghost"
                        icon="trash"
                        onClick={async () => {
                          await lakehouseApi.deleteExperiment(e.id);
                          toast.success('已删除实验', e.name);
                          await loadList();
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
        title="新建机器学习追踪实验"
        footer={
          <>
            <Button onClick={() => setCreateOpen(false)}>取消</Button>
            <Button variant="primary" disabled={!name.trim()} onClick={() => void createExp()}>
              创建实验
            </Button>
          </>
        }
      >
        <div className="db-form-stack">
          <Field label="实验名称" required>
            <Input value={name} placeholder="例如：高价值客户流失预测实验" onChange={(e) => setName(e.target.value)} />
          </Field>
          <Field label="实验类型">
            <Select
              aria-label="实验类型"
              value={expType}
              options={[
                { value: 'ML', label: '机器学习 (ML)' },
                { value: 'AGENT', label: '智能体评测 (AGENT)' },
                { value: 'FORECASTING', label: '时序预测 (FORECASTING)' },
              ]}
              onChange={(v) => setExpType(v as typeof expType)}
            />
          </Field>
          <Field label="描述">
            <Textarea value={desc} placeholder="数据集、特征口径与目标指标说明" onChange={(e) => setDesc(e.target.value)} />
          </Field>
        </div>
      </Modal>
    </div>
  );
};
