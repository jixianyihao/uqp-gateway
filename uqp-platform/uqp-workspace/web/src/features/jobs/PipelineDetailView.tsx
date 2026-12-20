import React, { useState } from 'react';
import { engineeringApi, type UnifiedPipelineItem } from '../../api/lakehouse/engineering';
import {
  Breadcrumb,
  Button,
  KeyValueList,
  Tabs,
  Tag,
  toast,
} from '../../components';
import { copyText, formatDateTime } from '../../lib/format';
import { useAppStore } from '../../store/appStore';
import { safeErrMsg } from '../../pages/lakehouse/shared';

interface Props {
  pipeline: UnifiedPipelineItem;
  onBack: () => void;
  onRefresh: () => void;
}

export const PipelineDetailView: React.FC<Props> = ({ pipeline, onBack, onRefresh }) => {
  const navigate = useAppStore((s) => s.navigate);
  const [tab, setTab] = useState<'graph' | 'spec' | 'governance'>('graph');
  const [busy, setBusy] = useState(false);
  const [airflowCode, setAirflowCode] = useState<string | null>(null);

  const isEtl = pipeline.pipelineType === 'ETL';

  const steps = pipeline.steps ?? [];
  const qualityCount = steps.filter((s) => s.type === 'QUALITY').length;

  // Build deterministic linear pipeline DAG nodes: Source -> Transform / Quality -> Target
  const dagNodes = [
    { id: 'src', kind: isEtl ? '源数据表' : '外部数据源', label: pipeline.sourceSummary || '未指定源', color: '#0d9488' },
    ...(isEtl
      ? steps.slice(0, 6).map((s, idx) => ({
          id: `step-${idx}`,
          kind: s.type === 'QUALITY' ? '数据质量规则' : `转换步骤 #${idx + 1}`,
          label: s.type === 'QUALITY' ? `${s.ruleKey || '规则'} (${s.action || 'KEEP'})` : s.type,
          color: s.type === 'QUALITY' ? '#d97706' : '#2563eb',
        }))
      : [
          {
            id: 'ingest',
            kind: '连接器管道',
            label: pipeline.connectorType || 'INGESTION',
            color: '#7c3aed',
          },
        ]),
    {
      id: 'dst',
      kind: isEtl ? '物化 / 下游产出' : '目标湖仓表',
      label: pipeline.targetSummary || (isEtl ? '由关联作业写表' : '未指定目标表'),
      color: '#1b8a4b',
    },
  ];

  const triggerProbe = async () => {
    if (isEtl) {
      navigate('visual-data-prep', { id: pipeline.id });
      return;
    }
    setBusy(true);
    try {
      await engineeringApi.probeIngestionPipeline(pipeline.id);
      toast.success('源端探活成功', pipeline.name);
      onRefresh();
    } catch (err) {
      toast.error('源端探活失败', safeErrMsg(err));
    } finally {
      setBusy(false);
    }
  };

  const triggerRun = async () => {
    if (isEtl) {
      navigate('visual-data-prep', { id: pipeline.id });
      return;
    }
    setBusy(true);
    try {
      await engineeringApi.triggerIngestionPipeline(pipeline.id);
      toast.success('已提交数据入湖执行', pipeline.name);
      onRefresh();
    } catch (err) {
      toast.error('触发入湖失败', safeErrMsg(err));
    } finally {
      setBusy(false);
    }
  };

  const syncAirflowStatus = async () => {
    if (isEtl) return;
    setBusy(true);
    try {
      const updated = await engineeringApi.syncIngestionPipelineStatus(pipeline.id);
      toast.success('已同步 Airflow 3 运行状态', `${updated.name} · ${updated.status}`);
      onRefresh();
    } catch (err) {
      toast.error('同步 Airflow 状态失败', safeErrMsg(err));
    } finally {
      setBusy(false);
    }
  };

  const loadAirflowDagCode = async () => {
    if (isEtl) return;
    setBusy(true);
    try {
      const res = await engineeringApi.exportPipelineCode(pipeline.id, 'airflow');
      setAirflowCode(res.code);
      setTab('spec');
      toast.success('已生成 Airflow 3.4.1 Asset DAG', res.filename);
    } catch (err) {
      toast.error('导出 Airflow 3 DAG 失败', safeErrMsg(err));
    } finally {
      setBusy(false);
    }
  };

  const nodeW = 190;
  const nodeH = 62;
  const gap = 54;
  const svgW = Math.max(660, dagNodes.length * nodeW + Math.max(0, dagNodes.length - 1) * gap + 48);

  return (
    <div className="db-page">
      <header className="db-page__header" style={{ flexWrap: 'wrap', gap: 10 }}>
        <div className="db-page__title-group">
          <Breadcrumb
            items={[
              { label: '作业与流水线', icon: 'workflow', onClick: onBack },
              { label: pipeline.name, icon: isEtl ? 'workflow' : 'data-ingestion' },
            ]}
          />
          <div className="row gap-2" style={{ alignItems: 'center', marginTop: 4 }}>
            <h1 className="db-page__title" style={{ margin: 0 }}>{pipeline.name}</h1>
            <Tag tone={isEtl ? 'accent' : 'teal'}>{isEtl ? 'ETL 流水线 (数据准备)' : '数据入湖管道'}</Tag>
            <Tag tone="neutral">{pipeline.status}</Tag>
          </div>
        </div>
        <div className="db-page__actions" style={{ flexWrap: 'wrap' }}>
          <Button icon="arrow-left" onClick={onBack}>返回列表</Button>
          <Button
            icon="edit"
            onClick={() => navigate(isEtl ? 'visual-data-prep' : 'data-ingestion', { id: pipeline.id })}
          >
            在编辑器中打开
          </Button>
          <Button icon="check-circle" loading={busy} onClick={() => void triggerProbe()}>
            {isEtl ? '试运行预览 (Dry Run)' : '源端探活'}
          </Button>
          {!isEtl && (pipeline.lastAirflowRunId || pipeline.status === 'RUNNING') ? (
            <Button icon="refresh" loading={busy} onClick={() => void syncAirflowStatus()}>
              同步 Airflow 状态
            </Button>
          ) : null}
          {!isEtl ? (
            <Button icon="code" loading={busy} onClick={() => void loadAirflowDagCode()}>
              Airflow 3 DAG
            </Button>
          ) : null}
          <Button variant="primary" icon="play" loading={busy} onClick={() => void triggerRun()}>
            {isEtl ? '运行与生成作业' : '立即触发入湖'}
          </Button>
        </div>
      </header>

      <div style={{ padding: '0 20px', borderBottom: '1px solid var(--db-border-base)' }}>
        <Tabs
          tabs={[
            { id: 'graph', label: '流水线图谱与产出 (Graph & Tables)' },
            { id: 'spec', label: '编译 SQL 与配置定义' },
            { id: 'governance', label: '治理与调度信息' },
          ]}
          value={tab}
          onChange={(v) => setTab(v as 'graph' | 'spec' | 'governance')}
          ariaLabel="流水线详情页签"
        />
      </div>

      <div className="db-page__body">
        <div className="db-job-detail-layout">
          <div className="db-form-stack" style={{ gap: 16 }}>
            {tab === 'graph' ? (
              <>
                <div className="db-dag-canvas-wrap" style={{ minHeight: 200 }}>
                  <div className="db-dag-toolbar">
                    <strong style={{ fontSize: 13 }}>数据流拓扑 DAG（{dagNodes.length} 个阶段）</strong>
                    <div className="row gap-2">
                      {qualityCount > 0 ? <Tag tone="warning">含 {qualityCount} 条质量规则</Tag> : null}
                      <Tag tone="neutral">{pipeline.scheduleCron || '手动 / 作业编排触发'}</Tag>
                    </div>
                  </div>
                  <div style={{ overflow: 'auto', padding: 16 }}>
                    <svg width={svgW} height={130} viewBox={`0 0 ${svgW} 130`}>
                      <defs>
                        <marker id="uqp-pipe-arrow" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
                          <path d="M 0 1 L 10 5 L 0 9 z" fill="#64748b" />
                        </marker>
                      </defs>
                      {dagNodes.map((n, idx) => {
                        const x = 24 + idx * (nodeW + gap);
                        const y = 32;
                        return (
                          <g key={n.id}>
                            {idx > 0 ? (
                              <line
                                x1={x - gap}
                                y1={y + nodeH / 2}
                                x2={x}
                                y2={y + nodeH / 2}
                                stroke="#94a3b8"
                                strokeWidth={1.8}
                                markerEnd="url(#uqp-pipe-arrow)"
                              />
                            ) : null}
                            <g transform={`translate(${x}, ${y})`}>
                              <rect width={nodeW} height={nodeH} rx={8} fill="#ffffff" stroke="#cbd5e1" strokeWidth={1.2} />
                              <rect width={5} height={nodeH} rx={2} fill={n.color} />
                              <text x={14} y={22} fontSize={10.5} fill={n.color} fontWeight={600}>{n.kind}</text>
                              <text x={14} y={44} fontSize={12} fill="#0f172a" fontWeight={600}>
                                {n.label.length > 20 ? `${n.label.slice(0, 19)}…` : n.label}
                              </text>
                            </g>
                          </g>
                        );
                      })}
                    </svg>
                  </div>
                </div>

                <div className="lh-card" style={{ padding: 14 }}>
                  <div className="db-page__section-title" style={{ marginTop: 0 }}>数据资产与转换明细</div>
                  <KeyValueList
                    items={[
                      { label: '来源', value: pipeline.sourceSummary || '—' },
                      { label: '目标产出', value: pipeline.targetSummary || '通过「可视化数据准备」绑定调度作业写入目标表' },
                      { label: '转换 / 质量步骤数', value: isEtl ? `${pipeline.stepCount ?? steps.length} 步（质量规则 ${qualityCount} 条）` : `连接器：${pipeline.connectorType || '—'}` },
                      { label: '说明', value: pipeline.description || '—' },
                    ]}
                  />
                </div>
              </>
            ) : null}

            {tab === 'spec' ? (
              <div className="lh-card" style={{ padding: 14 }}>
                <div className="row" style={{ justifyContent: 'space-between', marginBottom: 8 }}>
                  <strong>{isEtl ? '已编译 ETL SQL' : (airflowCode ? 'Airflow 3.4.1 Asset DAG (Python)' : '管道 JSON 规格')}</strong>
                  <Button
                    size="small"
                    icon="copy"
                    onClick={async () => {
                      const text = isEtl ? pipeline.compiledSql || '' : (airflowCode ?? JSON.stringify(pipeline, null, 2));
                      if (await copyText(text)) toast.success('已复制流水线定义');
                    }}
                  >
                    复制
                  </Button>
                </div>
                <pre className="db-sqlblock" style={{ margin: 0, maxHeight: 380, overflow: 'auto' }}>
                  <code>{isEtl ? pipeline.compiledSql || '-- 暂无已编译 SQL' : (airflowCode ?? JSON.stringify(pipeline, null, 2))}</code>
                </pre>
              </div>
            ) : null}

            {tab === 'governance' ? (
              <div className="lh-card" style={{ padding: 14 }}>
                <KeyValueList
                  items={[
                    { label: '流水线 ID', value: <code>{pipeline.id}</code> },
                    { label: '负责人', value: pipeline.owner },
                    { label: '审批单号', value: pipeline.approvedApprovalId ? <code>{pipeline.approvedApprovalId}</code> : '无需或未提审' },
                    { label: '绑定服务主体', value: pipeline.servicePrincipalId || '—' },
                    ...(pipeline.lastAirflowDagId ? [{ label: 'Airflow DAG', value: <code>{pipeline.lastAirflowDagId}</code> }] : []),
                    ...(pipeline.lastAirflowRunId ? [{ label: 'Airflow Run ID', value: <code>{pipeline.lastAirflowRunId}</code> }] : []),
                    { label: '最近运行时间', value: pipeline.lastRunAt ? formatDateTime(pipeline.lastRunAt) : '—' },
                    { label: '更新时间', value: formatDateTime(pipeline.updatedAt) },
                  ]}
                />
              </div>
            ) : null}
          </div>

          <aside className="db-cat-aside" aria-label="流水线详情">
            <div className="db-cat-aside__section">
              <div className="db-cat-aside__title">流水线详情 (Pipeline details)</div>
              <div className="db-cat-kv"><span className="db-cat-kv__label">Pipeline ID</span><span className="db-cat-kv__val"><code>{pipeline.id}</code></span></div>
              <div className="db-cat-kv"><span className="db-cat-kv__label">类型</span><span className="db-cat-kv__val">{isEtl ? 'ETL 流水线' : '入湖管道'}</span></div>
              <div className="db-cat-kv"><span className="db-cat-kv__label">状态</span><span className="db-cat-kv__val"><Tag tone="success">{pipeline.status}</Tag></span></div>
              <div className="db-cat-kv"><span className="db-cat-kv__label">负责人</span><span className="db-cat-kv__val">{pipeline.owner}</span></div>
              <div className="db-cat-kv"><span className="db-cat-kv__label">调度计划</span><span className="db-cat-kv__val">{pipeline.scheduleCron || '手动'}</span></div>
              <div className="db-cat-kv"><span className="db-cat-kv__label">更新时间</span><span className="db-cat-kv__val">{formatDateTime(pipeline.updatedAt)}</span></div>
            </div>
          </aside>
        </div>
      </div>
    </div>
  );
};
