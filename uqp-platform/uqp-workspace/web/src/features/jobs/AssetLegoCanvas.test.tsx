import { renderToStaticMarkup } from 'react-dom/server';
import { describe, expect, it, vi } from 'vitest';
import type { JobItem, UnifiedPipelineItem } from '../../api/lakehouse/engineering';
import { AssetLegoCanvas, buildAssetLegoGraph } from './AssetLegoCanvas';

const makeJob = (id: string, name: string, triggerConfig: JobItem['triggerConfig']): JobItem => ({
  id,
  tenantId: 'sales',
  name,
  description: '',
  owner: 'alice',
  canEdit: true,
  canRun: true,
  canDelete: true,
  canManageAcl: true,
  canBindProject: true,
  canViewLogs: true,
  scheduleCron: '',
  timezone: 'Asia/Shanghai',
  enabled: true,
  favorite: false,
  maxRetries: 1,
  timeoutSec: 300,
  tags: [],
  tasks: [],
  triggerConfig,
  createdAt: '2026-12-19T00:00:00Z',
  updatedAt: '2026-12-19T00:00:00Z',
});

describe('Airflow 3 积木式资产编排拓扑', () => {
  it('将入湖管道、表资产与上下游作业按拓扑层级从左到右拼接', () => {
    const pipelines: UnifiedPipelineItem[] = [
      {
        id: 'ing-1',
        name: '订单 MySQL 入湖',
        description: '',
        pipelineType: 'INGESTION',
        connectorType: 'MYSQL_SYNC',
        owner: 'alice',
        status: 'HEALTHY',
        sourceSummary: 'MYSQL_SYNC',
        targetSummary: 'iceberg.ods.orders',
        updatedAt: '2026-12-19T00:00:00Z',
      },
    ];
    const jobs: JobItem[] = [
      makeJob('job-dwd', 'DWD 订单清洗', {
        type: 'TABLE_UPDATE',
        assetInputs: ['iceberg.ods.orders'],
        assetLogic: 'ALL',
        assetOutputs: ['iceberg.dwd.order_fact'],
      }),
      makeJob('job-ads', 'ADS 销售日报', {
        type: 'CRON_OR_TABLE_UPDATE',
        assetInputs: ['iceberg.dwd.order_fact'],
        assetLogic: 'ALL',
        assetOutputs: ['iceberg.ads.sales_kpi'],
      }),
    ];

    const graph = buildAssetLegoGraph(jobs, pipelines);
    expect(graph.ingestionCount).toBe(1);
    expect(graph.assetJobCount).toBe(2);
    expect(graph.tableCount).toBe(3);
    expect(graph.edges).toHaveLength(5);

    const layerById = new Map(graph.nodes.map((n) => [n.id, n.layer]));
    expect(layerById.get('ing:ing-1')).toBe(0);
    expect(layerById.get('table:iceberg.ods.orders')).toBe(1);
    expect(layerById.get('job:job-dwd')).toBe(2);
    expect(layerById.get('table:iceberg.dwd.order_fact')).toBe(3);
    expect(layerById.get('job:job-ads')).toBe(4);
    expect(layerById.get('table:iceberg.ads.sales_kpi')).toBe(5);

    const html = renderToStaticMarkup(
      <AssetLegoCanvas
        jobs={jobs}
        pipelines={pipelines}
        onOpenJob={vi.fn()}
        onOpenPipeline={vi.fn()}
        onOpenCatalogTable={vi.fn()}
        onCreateJob={vi.fn()}
      />,
    );
    expect(html).toContain('Airflow 3.4.1 积木式资产编排拓扑');
    expect(html).toContain('订单 MySQL 入湖');
    expect(html).toContain('DWD 订单清洗');
    expect(html).toContain('ADS 销售日报');
  });
});
