import { renderToStaticMarkup } from 'react-dom/server';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { engineeringApi, type JobItem } from '../../api/lakehouse/engineering';
import type { ModalProps } from '../../components';
import { BindAirflowDagModal } from './BindAirflowDagModal';
import { NativeBackfillButton, NativeBackfillDialog } from './NativeBackfillModal';

vi.mock('../../components', async (importOriginal) => ({
  ...await importOriginal<typeof import('../../components')>(),
  Modal: ({ children, footer }: ModalProps) => <>{children}{footer}</>,
}));

const externalJob: Pick<
  JobItem,
  'id' | 'name' | 'canRun' | 'timezone' | 'maxConcurrentRuns' | 'jobSource' | 'externalDagId' | 'approvedApprovalId'
> = {
  id: 'job-ext-1',
  name: '销售域 DBT 日报',
  canRun: true,
  timezone: 'Asia/Shanghai',
  maxConcurrentRuns: 3,
  jobSource: 'AIRFLOW_EXTERNAL',
  externalDagId: 'corp_sales_dbt',
  approvedApprovalId: null,
};

afterEach(() => {
  vi.unstubAllGlobals();
});

describe('Airflow 3 外部 DAG 纳管与原生区间补数', () => {
  it('原生补数入口对外部 DAG 和已发布托管作业开放，对未发布草稿隐藏', () => {
    expect(renderToStaticMarkup(<NativeBackfillButton job={externalJob} />)).toContain('原生补数');
    expect(renderToStaticMarkup(<NativeBackfillButton job={{ ...externalJob, canRun: false }} />)).toContain('补数记录');
    expect(
      renderToStaticMarkup(
        <NativeBackfillButton job={{ ...externalJob, jobSource: 'WORKSPACE', approvedApprovalId: 'apr-1' }} />,
      ),
    ).toContain('原生补数');
    expect(
      renderToStaticMarkup(
        <NativeBackfillButton job={{ ...externalJob, jobSource: 'WORKSPACE', approvedApprovalId: null }} />,
      ),
    ).toBe('');
  });

  it('原生补数弹窗渲染重跑策略、并发上限与倒序开关', () => {
    const html = renderToStaticMarkup(<NativeBackfillDialog job={externalJob} onClose={vi.fn()} />);
    expect(html).toContain('POST /api/v2/backfills');
    expect(html).toContain('最大并发 (1~3)');
    expect(html).toContain('倒序补跑');
    expect(html).toContain('新建原生补数');
    expect(html).toContain('补数批次与控制');
  });

  it('外部 DAG 纳管弹窗与 API 契约正确调用后端端点', async () => {
    const html = renderToStaticMarkup(<BindAirflowDagModal open onClose={vi.fn()} onBound={vi.fn()} />);
    expect(html).toContain('查询 DAG');
    expect(html).toContain('确认纳管为工作台作业');

    const fetchMock = vi
      .fn()
      .mockResolvedValueOnce(Response.json({ dags: [{ dagId: 'corp_sales_dbt', bound: false, boundInCurrentTenant: false }] }))
      .mockResolvedValueOnce(Response.json({ id: 'job-ext-1', name: '销售域 DBT 日报', jobSource: 'AIRFLOW_EXTERNAL', externalDagId: 'corp_sales_dbt' }))
      .mockResolvedValueOnce(Response.json({ batchId: 'abf-1', status: 'PAUSED', airflowBackfillId: 42 }));
    vi.stubGlobal('fetch', fetchMock);

    const dags = await engineeringApi.listExternalAirflowDags('sales', 50);
    expect(dags).toHaveLength(1);
    expect(fetchMock.mock.calls[0][0]).toBe('/ws/api/v1/airflow/external-dags?search=sales&limit=50');

    const bound = await engineeringApi.bindExternalAirflowDag({ dagId: 'corp_sales_dbt', name: '销售域 DBT 日报' });
    expect(bound.externalDagId).toBe('corp_sales_dbt');
    expect(fetchMock.mock.calls[1][0]).toBe('/ws/api/v1/jobs/bind-airflow-dag');

    const paused = await engineeringApi.controlBackfill('job-ext-1', 'abf-1', 'pause');
    expect(paused.status).toBe('PAUSED');
    expect(fetchMock.mock.calls[2][0]).toBe('/ws/api/v1/jobs/job-ext-1/backfills/abf-1/control');
  });
});
