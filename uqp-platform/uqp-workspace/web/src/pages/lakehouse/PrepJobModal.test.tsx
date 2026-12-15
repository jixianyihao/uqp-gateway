import type { ReactNode } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { PrepFlowItem, PrepQualityCheck } from '../../api/lakehouse/engineering';
import { JobEditorModal } from '../../features/jobs/JobEditorModal';
import { editTask, isQualityGraph, jobDraft, saveJobDraft } from '../../features/jobs/jobDraft';
import { loadReleaseJob, ReleaseJobSummary } from '../../features/jobs/ReleaseJobSummary';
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
  canEdit: true,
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
const checked: PrepFlowItem = {
  ...flow, sourceSchema: 'terminal_ops', sourceTable: 'fold_fingerprint',
  steps: [
    { type: 'QUALITY', ruleKey: 'has_model', action: 'KEEP', column: 'model', op: 'NOT_NULL' },
    { type: 'SELECT_COLS', columns: ['attempts', 'successes'] },
    { type: 'QUALITY', ruleKey: 'positive', action: 'DROP', column: 'attempts', op: '>', value: '0' },
    { type: 'QUALITY', ruleKey: 'valid_counts', action: 'FAIL', column: 'successes', op: '<=', otherColumn: 'attempts' },
  ],
};
const table = 'datalake.terminal_ops.fold_fingerprint';
const prepared = `SELECT attempts, successes FROM ${table} WHERE attempts > 0`;
const checks: PrepQualityCheck[] = [
  { ruleKey: 'has_model', action: 'KEEP', sql: `SELECT COUNT_IF(model IS NULL) FROM ${table}` },
  { ruleKey: 'positive', action: 'DROP', sql: `SELECT COUNT_IF(attempts <= 0) FROM ${table}` },
  {
    ruleKey: 'valid_counts', action: 'FAIL',
    sql: `SELECT COUNT(*) FROM (${prepared}) t HAVING CAST(IF(COUNT_IF(successes > attempts) = 0, '0', 'invalid') AS BIGINT) = 0`,
  },
];

function review(recipe: PrepFlowItem, qualityChecks?: PrepQualityCheck[], statement = prepared) {
  return renderToStaticMarkup(
    <PrepJobModal flow={recipe} sql={statement} qualityChecks={qualityChecks} onClose={vi.fn()} onSaved={vi.fn()} />,
  );
}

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
    expect(draft.tasks[0]).not.toHaveProperty('taskKey');
    expect(draft.tasks[0]).not.toHaveProperty('dependsOn');
    expect(draft.tasks[0]).not.toHaveProperty('qualitySource');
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

  it('reviews all quality actions, their original step numbers and dependencies before saving', () => {
    const html = review(checked, checks);
    for (const label of [
      '第 1 步 · has_model', '第 3 步 · positive', '第 4 步 · valid_counts',
      '保留并计数 · KEEP', '剔除异常行 · DROP', '异常时阻断 · FAIL',
      '起点', '上游', 'quality_has_model', 'quality_positive', 'quality_valid_counts', 'prepared_result',
      'COUNT_IF(model IS NULL)', 'COUNT_IF(attempts &lt;= 0)', 'HAVING CAST', '保存作业草稿',
      '绑定已保存的流程', checked.id, '重新生成作业',
    ]) expect(html).toContain(label);
    expect(html).not.toContain('previous_preview');
    expect(review({ ...checked, canEdit: false }, checks)).toBe('');
    expect(review({ ...checked, canEdit: undefined }, checks)).toBe('');
  });

  it('saves the exact audit statements in a read-only chain before the prepared result', async () => {
    const fetch = vi.fn().mockResolvedValue(Response.json({ id: 'job-3' }, { status: 201 }));
    vi.stubGlobal('fetch', fetch);
    await savePrepJob(prepJobDraft(checked, prepared, checks));
    expect(fetch).toHaveBeenCalledExactlyOnceWith('/ws/api/v1/jobs', expect.objectContaining({ method: 'POST' }));
    const saved = JSON.parse(fetch.mock.calls[0][1].body);
    expect(saved.tasks.at(-1)).not.toHaveProperty('qualitySource');
    for (const [i, check] of checks.entries()) {
      expect(saved.tasks[i].qualitySource).toEqual({ flowId: checked.id, ruleKey: check.ruleKey, policy: check.action });
    }
    const shared = { readOnly: true, cid: '42', engine: 'TRINO', catalog: 'datalake', schema: 'terminal_ops' };
    expect(saved).toMatchObject({
      enabled: false, scheduleCron: '',
      tasks: [
        { ...shared, taskKey: 'quality_has_model', dependsOn: [], sql: checks[0].sql },
        { ...shared, taskKey: 'quality_positive', dependsOn: ['quality_has_model'], sql: checks[1].sql },
        { ...shared, taskKey: 'quality_valid_counts', dependsOn: ['quality_positive'], sql: checks[2].sql },
        { ...shared, taskKey: 'prepared_result', dependsOn: ['quality_valid_counts'], sql: prepared },
      ],
    });
  });

  it('缺少已保存流程编号时阻止创建质量检查作业', () => {
    for (const id of ['', '  ', ' invalid', 'not/a/flow', 'a'.repeat(65)]) {
      expect(() => prepJobDraft({ ...checked, id }, prepared, checks)).toThrow('流程编号');
      expect(review({ ...checked, id }, checks)).not.toContain('保存作业草稿');
    }
  });

  it('回读和编辑保留受控任务，禁止改 SQL 和目标，允许修改任务名称和调度', async () => {
    const { tasks } = prepJobDraft(checked, prepared, checks);
    const original = {
      id: 'job-dq', tenantId: checked.tenantId, canEdit: true, canRun: true, tasks,
      name: '规则日报', updatedAt: '2026-12-14T00:00:00Z', description: '', scheduleCron: '',
      timezone: 'Asia/Shanghai', enabled: false, maxRetries: 0, timeoutSec: 300, tags: [],
    };
    const fetch = vi.fn().mockResolvedValueOnce(Response.json(original)).mockResolvedValueOnce(Response.json(original));
    vi.stubGlobal('fetch', fetch);
    const loaded = await loadReleaseJob(original.id, checked.tenantId);
    const preview = renderToStaticMarkup(<ReleaseJobSummary job={loaded} />);
    const editor = renderToStaticMarkup(
      <JobEditorModal job={loaded} onClose={vi.fn()} onSaved={vi.fn()} onError={vi.fn()} />,
    );
    expect(preview).toContain(checked.id);
    expect(preview).toContain('异常时阻断 · FAIL');
    expect(editor).toContain(checked.id);
    expect(editor).toContain('重新生成作业');
    expect(editor).toContain('保留并计数');
    expect(editor).toContain('COUNT_IF(model IS NULL)');
    expect(editor).not.toMatch(/添加下游|添加起点|执行引擎通道|启用业务日期|删除第 1 个任务|<textarea/);
    const draft = jobDraft(loaded, { cid: 'another', engine: 'SPARK', catalog: 'other' });
    const controlled = isQualityGraph(draft.tasks);
    draft.tasks = draft.tasks.map((task, i) => editTask(task, {
      name: '核对 ' + i, sql: 'SELECT 1', cid: 'other', engine: 'SPARK', taskKey: 'changed', qualitySource: undefined,
    }, controlled));
    draft.scheduleCron = '0 9 * * *';
    await saveJobDraft(loaded.id, draft);
    expect(fetch).toHaveBeenCalledTimes(2);
    expect(fetch.mock.calls[1][1].method).toBe('PUT');
    expect(JSON.parse(fetch.mock.calls[1][1].body)).toMatchObject({
      scheduleCron: draft.scheduleCron, expectedUpdatedAt: original.updatedAt,
      tasks: tasks.map((task, i) => ({ ...task, name: '核对 ' + i })),
    });
  });

  it('禁止提交断开的质量链、错误绑定和额外节点，不按旧节点名称猜测绑定', async () => {
    const fetch = vi.fn();
    vi.stubGlobal('fetch', fetch);
    const draft = prepJobDraft(checked, prepared, checks);
    const [first, second, third, result] = draft.tasks;
    for (const tasks of [
      [first], [first, { ...second, dependsOn: [] }, third, result],
      [first, { ...second, qualitySource: undefined }, third, result],
      [first, { ...second, qualitySource: { ...second.qualitySource!, flowId: 'other' } }, third, result],
      [first, second, third, { ...result, taskKey: 'other' }],
      [first, second, third, { ...result, cid: 'other' }],
      [first, second, third, result, { ...result, taskKey: 'extra', dependsOn: ['prepared_result'] }],
    ]) {
      await expect(saveJobDraft('job-dq', { ...draft, tasks })).rejects.toThrow('流程绑定');
    }
    expect(fetch).not.toHaveBeenCalled();
    const legacy = draft.tasks.map(({ qualitySource: _source, ...task }) => task);
    expect(isQualityGraph(legacy)).toBe(false);
    expect(editTask(legacy[0], { sql: 'SELECT 1', qualitySource: first.qualitySource })).toEqual({ ...legacy[0], sql: 'SELECT 1' });
  });

  it('never falls back to one task on missing, surplus, reordered or inconsistent quality evidence', () => {
    const wrong: Array<PrepQualityCheck[] | undefined> = [
      undefined, [], checks.slice(0, 2), [...checks, checks[0]], [...checks].reverse(),
      [checks[0], { ...checks[1], ruleKey: 'different' }, checks[2]],
      [checks[0], checks[1], { ...checks[2], action: 'KEEP' }],
      [checks[0], { ...checks[1], sql: ' ' }, checks[2]],
    ];
    for (const evidence of wrong) {
      expect(() => prepJobDraft(checked, prepared, evidence)).toThrow();
      expect(review(checked, evidence)).not.toContain('保存作业草稿');
    }
    expect(() => prepJobDraft(flow, sql, checks)).toThrow();
    expect(review(checked, checks, ' ')).not.toContain('保存作业草稿');
    const duplicate = { ...checked, steps: [...checked.steps, { ...checked.steps[0], ruleKey: 'HAS_MODEL' }] };
    expect(() => prepJobDraft(duplicate, prepared, [...checks, { ...checks[0], ruleKey: 'HAS_MODEL' }])).toThrow('重复');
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
