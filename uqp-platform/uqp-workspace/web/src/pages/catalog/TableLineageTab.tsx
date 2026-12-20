import React, { useCallback, useEffect, useMemo, useState } from 'react';
import { catalogApi, type LineageItem, type TableLineagePayload } from '../../api/lakehouse/catalog';
import {
  Alert,
  Button,
  EmptyState,
  Field,
  Input,
  Modal,
  Select,
  Spinner,
  Tag,
  Textarea,
  toast,
} from '../../components';
import { formatDateTime } from '../../lib/format';
import { useAppStore } from '../../store/appStore';
import { KpiStrip, safeErrMsg } from '../lakehouse/shared';

interface Props {
  cid: string;
  catalog: string;
  schema: string;
  table: string;
  isHttp: boolean;
  onSelectTable: (fqn: string) => void;
}

const ASSET_LABELS: Record<string, string> = {
  TABLE: '数据表',
  JOB: '调度作业',
  PIPELINE: '数据流水线',
  QUERY: '保存查询',
  NOTEBOOK: '笔记本',
  DASHBOARD: '仪表板',
  EXTERNAL: '外部系统',
};

const ASSET_COLORS: Record<string, string> = {
  TABLE: '#0d9488',
  JOB: '#2563eb',
  PIPELINE: '#7c3aed',
  QUERY: '#d97706',
  NOTEBOOK: '#0284c7',
  DASHBOARD: '#db2777',
  EXTERNAL: '#475569',
};

export const TableLineageTab: React.FC<Props> = ({ cid, catalog, schema, table, isHttp, onSelectTable }) => {
  const navigate = useAppStore((s) => s.navigate);
  const fqn = `${catalog}.${schema}.${table}`;

  const [data, setData] = useState<TableLineagePayload | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [assetFilter, setAssetFilter] = useState('ALL');
  const [dirFilter, setDirFilter] = useState('ALL');
  const [impactOpen, setImpactOpen] = useState(false);
  const [graphOpen, setGraphOpen] = useState(false);
  const [zoom, setZoom] = useState(1);

  const [extOpen, setExtOpen] = useState(false);
  const [extDir, setExtDir] = useState<'UPSTREAM' | 'DOWNSTREAM'>('DOWNSTREAM');
  const [extName, setExtName] = useState('');
  const [extSys, setExtSys] = useState('BI_REPORT');
  const [extEnt, setExtEnt] = useState('DASHBOARD');
  const [extUrl, setExtUrl] = useState('');
  const [extDesc, setExtDesc] = useState('');
  const [extSaving, setExtSaving] = useState(false);

  const load = useCallback(async () => {
    if (!isHttp) {
      setData({
        cid,
        fqn,
        items: [],
        nodes: [{ id: `table:${fqn}`, label: table, fqn, assetType: 'TABLE', direction: 'CENTER' }],
        edges: [],
        impact: { upstreamCount: 0, downstreamCount: 0, downstreamTables: 0, downstreamJobs: 0, downstreamDashboards: 0, downstreamQueries: 0 },
      });
      return;
    }
    setLoading(true);
    setError(null);
    try {
      setData(await catalogApi.tableLineage(cid, catalog, schema, table));
    } catch (err) {
      setError(safeErrMsg(err));
    } finally {
      setLoading(false);
    }
  }, [cid, catalog, schema, table, fqn, isHttp]);

  useEffect(() => {
    void load();
  }, [load]);

  const filtered = useMemo(() => {
    return (data?.items ?? []).filter((item) => {
      if (assetFilter !== 'ALL' && item.assetType !== assetFilter) return false;
      if (dirFilter !== 'ALL' && item.direction !== dirFilter) return false;
      return true;
    });
  }, [data, assetFilter, dirFilter]);

  const openAsset = (item: LineageItem) => {
    if (item.assetType === 'TABLE' && item.path) {
      onSelectTable(item.path);
    } else if (item.assetType === 'JOB') {
      navigate('jobs', { id: item.id });
    } else if (item.assetType === 'PIPELINE') {
      navigate('visual-data-prep', { id: item.id });
    } else if (item.assetType === 'QUERY') {
      navigate('queries', { id: item.id });
    } else if (item.assetType === 'NOTEBOOK') {
      navigate('notebooks', { id: item.id });
    } else if (item.assetType === 'DASHBOARD') {
      navigate('dashboards', { id: item.id });
    } else if (item.url) {
      window.open(item.url, '_blank', 'noopener,noreferrer');
    }
  };

  const submitExternal = async () => {
    if (!extName.trim() || !isHttp) return;
    setExtSaving(true);
    try {
      await catalogApi.addExternalLineage(cid, {
        tableFqn: fqn,
        direction: extDir,
        name: extName.trim(),
        systemType: extSys,
        entityType: extEnt,
        url: extUrl.trim(),
        description: extDesc.trim(),
      });
      setExtOpen(false);
      setExtName('');
      setExtUrl('');
      setExtDesc('');
      toast.success('已登记外部血缘');
      await load();
    } catch (err) {
      toast.error('登记外部血缘失败', safeErrMsg(err));
    } finally {
      setExtSaving(false);
    }
  };

  // Compute deterministic 3-column layered SVG layout for the Lineage Graph modal
  const graphLayout = useMemo(() => {
    const all = data?.nodes ?? [];
    const up = all.filter((n) => n.direction === 'UPSTREAM');
    const mid = all.filter((n) => n.direction === 'CENTER');
    const down = all.filter((n) => n.direction === 'DOWNSTREAM');
    const colX = [40, 340, 640];
    const nodeW = 210;
    const nodeH = 56;
    const gapY = 20;
    const pos = new Map<string, { x: number; y: number }>();
    const maxCount = Math.max(1, up.length, mid.length, down.length);
    const totalH = Math.max(300, maxCount * (nodeH + gapY) + 60);

    const placeCol = (list: typeof all, x: number) => {
      const colH = list.length * nodeH + Math.max(0, list.length - 1) * gapY;
      const startY = Math.max(24, (totalH - colH) / 2);
      list.forEach((n, idx) => {
        pos.set(n.id, { x, y: startY + idx * (nodeH + gapY) });
      });
    };
    placeCol(up, colX[0]);
    placeCol(mid, colX[1]);
    placeCol(down, colX[2]);
    return { pos, width: 900, height: totalH, nodeW, nodeH };
  }, [data]);

  if (loading && !data) {
    return (
      <div style={{ padding: 40, textAlign: 'center' }}>
        <Spinner size={22} label="正在解析租户内 SQL 作业、流水线与看板血缘…" />
      </div>
    );
  }
  if (error) {
    return <Alert tone="error" title="血缘解析失败">{error}</Alert>;
  }

  return (
    <div className="db-form-stack" style={{ gap: 14 }}>
      <div className="lh-filterbar" style={{ justifyContent: 'space-between', flexWrap: 'wrap' }}>
        <div className="row gap-2" style={{ flexWrap: 'wrap' }}>
          <div style={{ width: 150 }}>
            <Select
              aria-label="资产类型筛选"
              value={assetFilter}
              options={[
                { value: 'ALL', label: '全部资产类型' },
                { value: 'TABLE', label: '数据表' },
                { value: 'JOB', label: '调度作业' },
                { value: 'PIPELINE', label: '数据流水线' },
                { value: 'QUERY', label: '保存查询' },
                { value: 'NOTEBOOK', label: '笔记本' },
                { value: 'DASHBOARD', label: '仪表板' },
                { value: 'EXTERNAL', label: '外部系统' },
              ]}
              onChange={setAssetFilter}
            />
          </div>
          <div style={{ width: 140 }}>
            <Select
              aria-label="血缘方向筛选"
              value={dirFilter}
              options={[
                { value: 'ALL', label: '上下游全部' },
                { value: 'UPSTREAM', label: '仅上游来源' },
                { value: 'DOWNSTREAM', label: '仅下游消费' },
              ]}
              onChange={setDirFilter}
            />
          </div>
          <Button size="small" icon="refresh" onClick={() => void load()}>刷新</Button>
        </div>
        <div className="row gap-2">
          <Button size="small" variant={impactOpen ? 'primary' : 'default'} onClick={() => setImpactOpen((v) => !v)}>
            影响面分析
          </Button>
          {isHttp ? (
            <Button size="small" icon="plus" onClick={() => setExtOpen(true)}>
              登记外部血缘
            </Button>
          ) : null}
          <Button size="small" variant="primary" icon="workflow" onClick={() => { setZoom(1); setGraphOpen(true); }}>
            查看血缘图谱
          </Button>
        </div>
      </div>

      {impactOpen && data ? (
        <KpiStrip
          items={[
            { label: '上游来源资产', value: data.impact.upstreamCount, sub: '写入或产出该表的表/作业/入湖管道' },
            { label: '受影响下游总计', value: data.impact.downstreamCount, sub: '若变更此表结构须评估以下下游' },
            { label: '下游表 / 作业流水线', value: `${data.impact.downstreamTables} 表 · ${data.impact.downstreamJobs} 作业`, sub: '含 ETL 作业与数据准备流' },
            { label: '下游看板 / 查询笔记本', value: `${data.impact.downstreamDashboards} 看板 · ${data.impact.downstreamQueries} 查询`, sub: '仅统计当前账号可见资产' },
          ]}
        />
      ) : null}

      {filtered.length === 0 ? (
        <EmptyState
          icon="workflow"
          title="暂无血缘关系"
          description="当租户内作业、数据准备流、入湖管道、保存查询、笔记本或看板引用该表时将自动抽取血缘；也可点击「登记外部血缘」补充外部上下游系统。"
          actions={
            isHttp ? (
              <Button variant="primary" icon="plus" onClick={() => setExtOpen(true)}>
                登记外部血缘
              </Button>
            ) : undefined
          }
          compact
        />
      ) : (
        <div className="db-page__tablewrap">
          <table className="db-table">
            <thead>
              <tr>
                <th>资产名称</th>
                <th>方向</th>
                <th>资产类型</th>
                <th>负责人 / 来源系统</th>
                <th>最近活动</th>
                <th style={{ textAlign: 'right' }}>操作</th>
              </tr>
            </thead>
            <tbody>
              {filtered.map((item) => (
                <tr key={`${item.direction}-${item.nodeId}`}>
                  <td>
                    <button type="button" className="db-namecell__link" onClick={() => openAsset(item)}>
                      {item.name}
                    </button>
                    {item.path && item.assetType === 'TABLE' ? <div className="db-muted" style={{ fontSize: 11.5 }}>{item.path}</div> : null}
                  </td>
                  <td>
                    <Tag tone={item.direction === 'UPSTREAM' ? 'teal' : 'accent'}>
                      {item.direction === 'UPSTREAM' ? '上游' : '下游'}
                    </Tag>
                  </td>
                  <td><Tag>{ASSET_LABELS[item.assetType] ?? item.assetType}</Tag></td>
                  <td>{item.systemType ? `${item.systemType} · ${item.owner || ''}` : item.owner || '—'}</td>
                  <td className="db-nowrap">{item.lastActivity ? formatDateTime(item.lastActivity) : '—'}</td>
                  <td style={{ textAlign: 'right' }} className="db-nowrap">
                    <Button size="small" variant="ghost" onClick={() => openAsset(item)}>打开</Button>
                    {item.removable && isHttp ? (
                      <Button
                        size="small"
                        variant="ghost"
                        icon="trash"
                        onClick={async () => {
                          try {
                            await catalogApi.deleteExternalLineage(item.id);
                            toast.success('已删除外部血缘');
                            await load();
                          } catch (err) {
                            toast.error('删除失败', safeErrMsg(err));
                          }
                        }}
                      />
                    ) : null}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}

      {/* Interactive Lineage Graph Modal */}
      <Modal
        open={graphOpen}
        onClose={() => setGraphOpen(false)}
        title={`血缘图谱 · ${fqn}`}
        width={960}
        footer={
          <div className="row" style={{ width: '100%', justifyContent: 'space-between' }}>
            <div className="row gap-2">
              <Button size="small" icon="zoom-out" onClick={() => setZoom((z) => Math.max(0.6, +(z - 0.15).toFixed(2)))}>缩小</Button>
              <Button size="small" onClick={() => setZoom(1)}>重置 ({Math.round(zoom * 100)}%)</Button>
              <Button size="small" icon="zoom-in" onClick={() => setZoom((z) => Math.min(1.6, +(z + 0.15).toFixed(2)))}>放大</Button>
            </div>
            <div className="row gap-2">
              {isHttp ? <Button size="small" icon="plus" onClick={() => { setGraphOpen(false); setExtOpen(true); }}>登记外部血缘</Button> : null}
              <Button variant="primary" onClick={() => setGraphOpen(false)}>关闭</Button>
            </div>
          </div>
        }
      >
        <div className="db-cat-lineage-canvas">
          <svg
            width={graphLayout.width * zoom}
            height={graphLayout.height * zoom}
            viewBox={`0 0 ${graphLayout.width} ${graphLayout.height}`}
          >
            <defs>
              <marker id="uqp-lin-arrow" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
                <path d="M 0 1 L 10 5 L 0 9 z" fill="#64748b" />
              </marker>
            </defs>
            {(data?.edges ?? []).map((e, i) => {
              const p1 = graphLayout.pos.get(e.from);
              const p2 = graphLayout.pos.get(e.to);
              if (!p1 || !p2) return null;
              const x1 = p1.x + graphLayout.nodeW;
              const y1 = p1.y + graphLayout.nodeH / 2;
              const x2 = p2.x;
              const y2 = p2.y + graphLayout.nodeH / 2;
              const mx = (x1 + x2) / 2;
              return (
                <path
                  key={`${e.from}-${e.to}-${i}`}
                  d={`M ${x1} ${y1} C ${mx} ${y1}, ${mx} ${y2}, ${x2} ${y2}`}
                  fill="none"
                  stroke="#94a3b8"
                  strokeWidth={1.6}
                  markerEnd="url(#uqp-lin-arrow)"
                />
              );
            })}
            {(data?.nodes ?? []).map((n) => {
              const p = graphLayout.pos.get(n.id);
              if (!p) return null;
              const color = ASSET_COLORS[n.assetType] ?? '#475569';
              const isCenter = n.direction === 'CENTER';
              return (
                <g key={n.id} transform={`translate(${p.x}, ${p.y})`}>
                  <rect
                    width={graphLayout.nodeW}
                    height={graphLayout.nodeH}
                    rx={8}
                    fill={isCenter ? '#eff6ff' : '#ffffff'}
                    stroke={isCenter ? '#2563eb' : '#cbd5e1'}
                    strokeWidth={isCenter ? 2 : 1.2}
                  />
                  <rect width={5} height={graphLayout.nodeH} rx={2} fill={color} />
                  <text x={14} y={20} fontSize={10.5} fill={color} fontWeight={600}>
                    {ASSET_LABELS[n.assetType] ?? n.assetType}
                  </text>
                  <text x={14} y={39} fontSize={12.5} fill="#0f172a" fontWeight={isCenter ? 700 : 500}>
                    {n.label.length > 22 ? `${n.label.slice(0, 21)}…` : n.label}
                  </text>
                </g>
              );
            })}
          </svg>
        </div>
      </Modal>

      {/* External Lineage Creation Modal */}
      <Modal
        open={extOpen}
        onClose={() => setExtOpen(false)}
        title="登记外部系统血缘"
        footer={
          <>
            <Button onClick={() => setExtOpen(false)}>取消</Button>
            <Button variant="primary" loading={extSaving} disabled={!extName.trim()} onClick={() => void submitExternal()}>
              确认登记
            </Button>
          </>
        }
      >
        <div className="db-form-stack">
          <Field label="方向" required>
            <Select
              value={extDir}
              options={[
                { value: 'UPSTREAM', label: '上游数据源（写入本表）' },
                { value: 'DOWNSTREAM', label: '下游消费系统（读取本表）' },
              ]}
              onChange={(v) => setExtDir(v as 'UPSTREAM' | 'DOWNSTREAM')}
            />
          </Field>
          <Field label="外部资产名称" required>
            <Input value={extName} placeholder="例如：集团经营分析大屏 / ERP 订单主库" onChange={(e) => setExtName(e.target.value)} />
          </Field>
          <div className="db-form-grid">
            <Field label="系统类型">
              <Select
                value={extSys}
                options={[
                  { value: 'BI_REPORT', label: '内部 BI 报表平台' },
                  { value: 'BUSINESS_DB', label: '业务数据库 (MySQL/PG)' },
                  { value: 'KAFKA_STREAM', label: 'Kafka 消息流' },
                  { value: 'APP_SERVICE', label: '内部应用服务' },
                  { value: 'EXTERNAL', label: '其他外部系统' },
                ]}
                onChange={setExtSys}
              />
            </Field>
            <Field label="实体类型">
              <Input value={extEnt} placeholder="DASHBOARD / TABLE / TOPIC" onChange={(e) => setExtEnt(e.target.value)} />
            </Field>
          </div>
          <Field label="访问链接（选填）">
            <Input value={extUrl} placeholder="https://bi.corp.internal/report/1001" onChange={(e) => setExtUrl(e.target.value)} />
          </Field>
          <Field label="说明">
            <Textarea value={extDesc} placeholder="补充对接人与同步频率说明" onChange={(e) => setExtDesc(e.target.value)} />
          </Field>
        </div>
      </Modal>
    </div>
  );
};
