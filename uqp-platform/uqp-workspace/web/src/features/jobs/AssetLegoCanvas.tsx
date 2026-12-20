import React, { useMemo, useState } from 'react';
import type { JobItem, UnifiedPipelineItem } from '../../api/lakehouse/engineering';
import { Button, EmptyState, Tag } from '../../components';

export interface LegoNode {
  id: string;
  kind: 'INGESTION' | 'TABLE' | 'JOB';
  label: string;
  subtitle: string;
  badge?: string;
  status?: string | null;
  refId: string;
  layer: number;
}

export interface LegoEdge {
  from: string;
  to: string;
  label: string;
}

export interface LegoGraph {
  nodes: LegoNode[];
  edges: LegoEdge[];
  tableCount: number;
  assetJobCount: number;
  ingestionCount: number;
}

/**
 * Builds a deterministic left-to-right Airflow 3 Asset LEGO topology graph across
 * Ingestion Pipelines -> Lakehouse Table Assets -> ETL Jobs -> Downstream Table Assets.
 */
export function buildAssetLegoGraph(jobs: JobItem[], pipelines: UnifiedPipelineItem[]): LegoGraph {
  const nodeMap = new Map<string, Omit<LegoNode, 'layer'>>();
  const edges: LegoEdge[] = [];
  const edgeKeys = new Set<string>();

  const addEdge = (from: string, to: string, label: string) => {
    const key = `${from}->${to}`;
    if (edgeKeys.has(key)) return;
    edgeKeys.add(key);
    edges.push({ from, to, label });
  };

  const ensureTable = (rawFqn: string) => {
    const fqn = rawFqn.trim().toLowerCase();
    const id = `table:${fqn}`;
    if (!nodeMap.has(id)) {
      const parts = fqn.split('.');
      nodeMap.set(id, {
        id,
        kind: 'TABLE',
        label: parts[parts.length - 1] || fqn,
        subtitle: fqn,
        badge: 'Airflow 3 Asset',
        refId: fqn,
      });
    }
    return id;
  };

  let ingestionCount = 0;
  for (const pipe of pipelines) {
    if (pipe.pipelineType !== 'INGESTION' || !pipe.targetSummary?.trim()) continue;
    const pNode = `ing:${pipe.id}`;
    ingestionCount += 1;
    nodeMap.set(pNode, {
      id: pNode,
      kind: 'INGESTION',
      label: pipe.name,
      subtitle: pipe.connectorType || 'INGESTION',
      badge: pipe.scheduleCron ? `Cron ${pipe.scheduleCron}` : '按需入湖',
      status: pipe.status,
      refId: pipe.id,
    });
    const tNode = ensureTable(pipe.targetSummary);
    addEdge(pNode, tNode, 'outlets');
  }

  let assetJobCount = 0;
  for (const job of jobs) {
    const tc = job.triggerConfig;
    const inputs = (tc?.assetInputs ?? []).map((s) => s.trim().toLowerCase()).filter(Boolean);
    const outputs = (tc?.assetOutputs ?? []).map((s) => s.trim().toLowerCase()).filter(Boolean);
    if (inputs.length === 0 && outputs.length === 0) continue;
    assetJobCount += 1;
    const jNode = `job:${job.id}`;
    const logic = tc?.assetLogic === 'ANY' ? 'ANY (|)' : 'ALL (&)';
    const modeBadge = tc?.type === 'CRON_OR_TABLE_UPDATE'
      ? `表更新+Cron · ${logic}`
      : inputs.length > 0
        ? `表更新 · ${logic}`
        : job.scheduleCron?.trim()
          ? `Cron ${job.scheduleCron.trim()}`
          : '手动触发';
    nodeMap.set(jNode, {
      id: jNode,
      kind: 'JOB',
      label: job.name,
      subtitle: job.approvedApprovalId ? '已发布生产' : '草稿',
      badge: modeBadge,
      status: job.lastRunStatus,
      refId: job.id,
    });
    for (const inp of inputs) {
      const tNode = ensureTable(inp);
      addEdge(tNode, jNode, inputs.length > 1 ? (tc?.assetLogic === 'ANY' ? 'OR' : 'AND') : 'Asset');
    }
    for (const out of outputs) {
      const tNode = ensureTable(out);
      addEdge(jNode, tNode, 'outlets');
    }
  }

  // Assign deterministic longest-path columns so blocks flow left-to-right cleanly
  const inDegree = new Map<string, number>();
  const children = new Map<string, string[]>();
  for (const id of nodeMap.keys()) {
    inDegree.set(id, 0);
    children.set(id, []);
  }
  for (const e of edges) {
    inDegree.set(e.to, (inDegree.get(e.to) ?? 0) + 1);
    children.get(e.from)?.push(e.to);
  }
  const layerMap = new Map<string, number>();
  const queue: string[] = [...nodeMap.keys()].filter((id) => (inDegree.get(id) ?? 0) === 0);
  queue.sort();
  for (const id of queue) layerMap.set(id, 0);
  const visited = new Set<string>();
  while (queue.length > 0) {
    const cur = queue.shift()!;
    visited.add(cur);
    const curLayer = layerMap.get(cur) ?? 0;
    for (const next of children.get(cur) ?? []) {
      layerMap.set(next, Math.max(layerMap.get(next) ?? 0, curLayer + 1));
      const deg = (inDegree.get(next) ?? 1) - 1;
      inDegree.set(next, deg);
      if (deg === 0) queue.push(next);
    }
  }
  for (const id of nodeMap.keys()) {
    if (!visited.has(id)) layerMap.set(id, layerMap.get(id) ?? 0);
  }

  const nodes: LegoNode[] = [...nodeMap.values()].map((n) => ({
    ...n,
    layer: layerMap.get(n.id) ?? 0,
  }));
  nodes.sort((a, b) => a.layer - b.layer || a.kind.localeCompare(b.kind) || a.label.localeCompare(b.label));
  const tableCount = nodes.filter((n) => n.kind === 'TABLE').length;
  return { nodes, edges, tableCount, assetJobCount, ingestionCount };
}

interface Props {
  jobs: JobItem[];
  pipelines: UnifiedPipelineItem[];
  onOpenJob: (jobId: string) => void;
  onOpenPipeline: (pipeline: UnifiedPipelineItem) => void;
  onOpenCatalogTable: (fqn: string) => void;
  onCreateJob: () => void;
}

const NODE_W = 228;
const NODE_H = 74;
const COL_GAP = 84;
const ROW_GAP = 24;
const PAD = 28;

export const AssetLegoCanvas: React.FC<Props> = ({
  jobs,
  pipelines,
  onOpenJob,
  onOpenPipeline,
  onOpenCatalogTable,
  onCreateJob,
}) => {
  const graph = useMemo(() => buildAssetLegoGraph(jobs, pipelines), [jobs, pipelines]);
  const [focusId, setFocusId] = useState<string | null>(null);

  const pipelineById = useMemo(() => new Map(pipelines.map((p) => [p.id, p])), [pipelines]);

  // Compute highlighted lineage set (all upstream + downstream nodes of focused node)
  const highlighted = useMemo(() => {
    if (!focusId) return null;
    const set = new Set<string>([focusId]);
    const walk = (dir: 'up' | 'down') => {
      const q = [focusId];
      while (q.length > 0) {
        const cur = q.shift()!;
        for (const e of graph.edges) {
          const next = dir === 'up' ? (e.to === cur ? e.from : null) : (e.from === cur ? e.to : null);
          if (next && !set.has(next)) {
            set.add(next);
            q.push(next);
          }
        }
      }
    };
    walk('up');
    walk('down');
    return set;
  }, [focusId, graph.edges]);

  const layout = useMemo(() => {
    const byLayer = new Map<number, LegoNode[]>();
    for (const n of graph.nodes) {
      const list = byLayer.get(n.layer) ?? [];
      list.push(n);
      byLayer.set(n.layer, list);
    }
    const maxLayer = Math.max(0, ...byLayer.keys());
    const maxRows = Math.max(1, ...[...byLayer.values()].map((l) => l.length));
    const pos = new Map<string, { x: number; y: number }>();
    for (let layer = 0; layer <= maxLayer; layer++) {
      const col = byLayer.get(layer) ?? [];
      col.forEach((n, idx) => {
        pos.set(n.id, {
          x: PAD + layer * (NODE_W + COL_GAP),
          y: PAD + idx * (NODE_H + ROW_GAP),
        });
      });
    }
    const width = Math.max(760, PAD * 2 + (maxLayer + 1) * NODE_W + maxLayer * COL_GAP);
    const height = Math.max(260, PAD * 2 + maxRows * NODE_H + (maxRows - 1) * ROW_GAP);
    return { pos, width, height };
  }, [graph.nodes]);

  if (graph.nodes.length === 0) {
    return (
      <EmptyState
        icon="workflow"
        title="尚未拼接 Airflow 3 表资产积木链路"
        description="打开任意作业详情，在右侧「调度与触发器」中声明「产出表资产（Output Assets）」或选择「上游表更新触发（Airflow 3 Asset）」，即可在此以积木拓扑图自动串接全链路。"
        actions={
          <Button variant="primary" icon="plus" onClick={onCreateJob}>
            新建作业并配置表资产触发
          </Button>
        }
      />
    );
  }

  return (
    <div className="db-dag-canvas-wrap" style={{ minHeight: 320 }}>
      <div className="db-dag-toolbar" style={{ flexWrap: 'wrap', gap: 8 }}>
        <div className="row gap-2" style={{ alignItems: 'center', flexWrap: 'wrap' }}>
          <strong style={{ fontSize: 13 }}>Airflow 3.4.1 积木式资产编排拓扑</strong>
          <Tag tone="teal">入湖管道 {graph.ingestionCount}</Tag>
          <Tag tone="warning">表资产 {graph.tableCount}</Tag>
          <Tag tone="accent">联动作业 {graph.assetJobCount}</Tag>
          <Tag tone="neutral">资产连线 {graph.edges.length}</Tag>
        </div>
        <div className="row gap-2" style={{ alignItems: 'center' }}>
          {focusId ? (
            <Button size="small" variant="ghost" onClick={() => setFocusId(null)}>
              清除高亮
            </Button>
          ) : (
            <span className="db-muted" style={{ fontSize: 12 }}>单击积木高亮上下游 · 双击打开详情</span>
          )}
        </div>
      </div>

      <div style={{ overflow: 'auto', background: 'var(--db-bg-subtle)' }}>
        <svg width={layout.width} height={layout.height} viewBox={`0 0 ${layout.width} ${layout.height}`}>
          <defs>
            <marker id="uqp-lego-arrow" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
              <path d="M 0 1 L 10 5 L 0 9 z" fill="#64748b" />
            </marker>
            <marker id="uqp-lego-arrow-hi" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
              <path d="M 0 1 L 10 5 L 0 9 z" fill="#2563eb" />
            </marker>
          </defs>

          {graph.edges.map((e) => {
            const p1 = layout.pos.get(e.from);
            const p2 = layout.pos.get(e.to);
            if (!p1 || !p2) return null;
            const x1 = p1.x + NODE_W;
            const y1 = p1.y + NODE_H / 2;
            const x2 = p2.x;
            const y2 = p2.y + NODE_H / 2;
            const mx = (x1 + x2) / 2;
            const isHi = !highlighted || (highlighted.has(e.from) && highlighted.has(e.to));
            return (
              <g key={`${e.from}->${e.to}`} opacity={isHi ? 1 : 0.22}>
                <path
                  d={`M ${x1} ${y1} C ${mx} ${y1}, ${mx} ${y2}, ${x2} ${y2}`}
                  fill="none"
                  stroke={highlighted && isHi ? '#2563eb' : '#94a3b8'}
                  strokeWidth={highlighted && isHi ? 2.4 : 1.7}
                  markerEnd={highlighted && isHi ? 'url(#uqp-lego-arrow-hi)' : 'url(#uqp-lego-arrow)'}
                />
                <text x={mx} y={(y1 + y2) / 2 - 5} textAnchor="middle" fontSize={10} fill="#475569" fontWeight={600}>
                  {e.label}
                </text>
              </g>
            );
          })}

          {graph.nodes.map((n) => {
            const p = layout.pos.get(n.id);
            if (!p) return null;
            const accent = n.kind === 'INGESTION' ? '#0d9488' : n.kind === 'TABLE' ? '#d97706' : '#2563eb';
            const kindText = n.kind === 'INGESTION' ? '入湖积木' : n.kind === 'TABLE' ? '表资产 Asset' : 'ETL 作业积木';
            const isSelected = focusId === n.id;
            const isDimmed = highlighted !== null && !highlighted.has(n.id);
            const openTarget = () => {
              if (n.kind === 'JOB') onOpenJob(n.refId);
              else if (n.kind === 'INGESTION') {
                const pipe = pipelineById.get(n.refId);
                if (pipe) onOpenPipeline(pipe);
              } else {
                onOpenCatalogTable(n.refId);
              }
            };
            return (
              <g
                key={n.id}
                transform={`translate(${p.x}, ${p.y})`}
                style={{ cursor: 'pointer' }}
                opacity={isDimmed ? 0.28 : 1}
                onClick={() => setFocusId((prev) => (prev === n.id ? null : n.id))}
                onDoubleClick={openTarget}
              >
                <rect
                  width={NODE_W}
                  height={NODE_H}
                  rx={n.kind === 'TABLE' ? 18 : 8}
                  fill="#ffffff"
                  stroke={isSelected ? '#2563eb' : '#cbd5e1'}
                  strokeWidth={isSelected ? 2.2 : 1.2}
                />
                <rect width={6} height={NODE_H} rx={3} fill={accent} />
                <text x={14} y={20} fontSize={10} fill={accent} fontWeight={700}>{kindText}</text>
                {n.badge ? (
                  <text x={NODE_W - 10} y={20} textAnchor="end" fontSize={9.5} fill="#64748b">
                    {n.badge.length > 18 ? `${n.badge.slice(0, 17)}…` : n.badge}
                  </text>
                ) : null}
                <text x={14} y={42} fontSize={12.5} fill="#0f172a" fontWeight={600}>
                  {n.label.length > 22 ? `${n.label.slice(0, 21)}…` : n.label}
                </text>
                <text x={14} y={60} fontSize={10.5} fill="#64748b">
                  {n.subtitle.length > 28 ? `${n.subtitle.slice(0, 27)}…` : n.subtitle}
                </text>
              </g>
            );
          })}
        </svg>
      </div>
    </div>
  );
};
