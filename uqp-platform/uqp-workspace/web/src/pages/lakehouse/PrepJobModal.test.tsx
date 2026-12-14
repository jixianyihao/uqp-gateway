import type { ReactNode } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { PrepFlowItem } from '../../api/lakehouse/engineering';
import { PrepJobModal } from './PrepJobModal';
import { prepJobDraft, prepJobSourceError, savePrepJob } from './prepJob';

// Render the dialog body and footer in place without a browser portal.
vi.mock('../../components/Modal', () => ({
  Modal: ({ children, footer }: { children: ReactNode; footer: ReactNode }) => (
    <>
      {children}
      {footer}
    </>
  ),
  Drawer: () => null,
}));

const flow: PrepFlowItem = {
  id: 'flow-1',
  tenantId: 'quality',
  name: '指纹解锁率',
  description: '',
  owner: 'analyst',
  domain: '',
  sourceCid: '42',
  sourceEngine: 'TRINO',
  sourceCatalog: 'datalake',
  sourceSchema: 'quality',
  sourceTable: 'fingerprint',
  steps: [{ type: 'SELECT_COLS', columns: ['success_rate'] }],
  compiledSql: 'SELECT * FROM previous_preview LIMIT 200',
  certified: false,
  deprecated: false,
  favorite: false,
  createdAt: '',
  updatedAt: '',
};
const sql = 'SELECT success_rate\nFROM datalake.quality.fingerprint';
const limited = { ...flow, steps: [...flow.steps, { type: 'LIMIT' as const, limit: 15 }] };

afterEach(() => vi.unstubAllGlobals());

describe('create a job from the final prep SQL', () => {
  it('shows the source and the full read-only SQL, including an explicit LIMIT', () => {
    const html = renderToStaticMarkup(
      <PrepJobModal flow={limited} sql={sql + '\nLIMIT 15'} onClose={vi.fn()} onSaved={vi.fn()} />,
    );
    expect(html).toContain('数据源 42');
    expect(html).toContain('datalake.quality.fingerprint');
    expect(html).toContain(sql + '\nLIMIT 15');
    expect(html).toContain('第 2 步设置的 LIMIT');
    expect(html).toContain('仅手动触发');
    expect(html).toContain('不创建或写入结果表');
    expect(html).toContain('保存作业草稿');
    expect(html).not.toContain('previous_preview');
  });

  it('creates one manually triggered job with the supplied SQL and no run or release request', async () => {
    const fetch = vi.fn().mockResolvedValue(Response.json({ id: 'job-1' }, { status: 201 }));
    vi.stubGlobal('fetch', fetch);
    const draft = prepJobDraft(flow, sql);
    await expect(savePrepJob(draft)).resolves.toMatchObject({ id: 'job-1' });
    expect(fetch).toHaveBeenCalledExactlyOnceWith('/ws/api/v1/jobs', expect.objectContaining({ method: 'POST' }));
    expect(JSON.parse(fetch.mock.calls[0][1].body)).toMatchObject({
      name: '数据准备作业 · 指纹解锁率',
      enabled: false,
      scheduleCron: '',
      timezone: 'Asia/Shanghai',
      timeoutSec: 300,
      maxRetries: 1,
      tags: ['可视化数据准备'],
      tasks: [
        { name: flow.name, sql, readOnly: true, cid: '42', engine: 'TRINO', catalog: 'datalake', schema: 'quality' },
      ],
    });
  });

  it('keeps Spark, explicit LIMIT, midnight and zero retries when the user sets a schedule', async () => {
    const fetch = vi.fn().mockResolvedValue(Response.json({ id: 'job-2' }));
    vi.stubGlobal('fetch', fetch);
    const statement = 'SELECT success_rate FROM quality.fingerprint LIMIT 15';
    await savePrepJob({
      ...prepJobDraft({ ...limited, sourceEngine: 'SPARK' }, statement),
      name: '每日指纹解锁率',
      scheduleCron: '0 0 * * *',
      timezone: 'UTC',
      maxRetries: '0',
      timeoutSec: '150',
    });
    expect(JSON.parse(fetch.mock.calls[0][1].body)).toMatchObject({
      name: '每日指纹解锁率',
      scheduleCron: '0 0 * * *',
      timezone: 'UTC',
      maxRetries: 0,
      timeoutSec: 150,
      tasks: [{ engine: 'SPARK', sql: statement, readOnly: true }],
    });
  });

  it('blocks unusable sources and an empty statement even if the flow has a saved preview', async () => {
    expect(prepJobSourceError(flow, sql)).toBeNull();
    expect(prepJobSourceError({ ...flow, sourceCid: '' }, sql)).toBeTruthy();
    expect(prepJobSourceError({ ...flow, sourceTable: '' }, sql)).toBeTruthy();
    expect(prepJobSourceError({ ...flow, sourceEngine: 'MYSQL' }, sql)).toBeTruthy();
    expect(prepJobSourceError(flow, ' ')).toBeTruthy();
    const fetch = vi.fn();
    vi.stubGlobal('fetch', fetch);
    await expect(savePrepJob(prepJobDraft(flow, ''))).rejects.toThrow('SQL');
    expect(fetch).not.toHaveBeenCalled();
  });

  it('does not retry or report success after losing the creation receipt', async () => {
    const fetch = vi.fn().mockResolvedValue(Response.json({}));
    vi.stubGlobal('fetch', fetch);
    await expect(savePrepJob(prepJobDraft(flow, sql))).rejects.toThrow('作业编号');
    expect(fetch).toHaveBeenCalledTimes(1);
  });
});
