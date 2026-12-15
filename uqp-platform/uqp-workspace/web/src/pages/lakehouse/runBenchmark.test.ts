import { afterEach, describe, expect, it, vi } from 'vitest';
import { analyticsApi, type GenieMessageItem } from '../../api/lakehouse/analytics';
import { WorkspaceHttpError } from '../../api/httpBackend';
import type { BenchmarkCase } from './genieBenchmark';
import { runBenchmark } from './runBenchmark';

const owner = { account: 'viewer', tenant: 'ops', spaceId: 'devices' };
const entry: BenchmarkCase = { id: 'q1', question: '上周呢？', context: { metric: 'count' }, expected: {},
  sqlHash: 'sql', resultHash: 'rows' };
const response: GenieMessageItem = { ...owner, question: entry.question, status: 'NEEDS_CLARIFICATION',
  engineMode: 'SCHEMA_ENGINE', durationMs: 17, id: 'msg', answerText: '请选择范围', generatedSql: '',
  createdAt: '2026-12-13T09:00:00Z' };
afterEach(() => vi.restoreAllMocks());

describe('逐题运行', () => {
  it('只传本人、问数空间、问题与条件，停止时保留正在处理的一题', async () => {
    let stop = false;
    const mock = vi.spyOn(analyticsApi, 'benchmarkGenie').mockImplementation(async () => {
      stop = true;
      return response;
    });
    const results = await runBenchmark([entry, entry], owner, () => true, () => stop, vi.fn());
    expect(mock).toHaveBeenCalledTimes(1);
    expect(mock).toHaveBeenCalledWith('devices', '上周呢？', entry.context, 'viewer', 'ops');
    expect(results).toEqual([{ id: 'q1', status: 'CLARIFY', durationMs: 17 }]);
  });
  it('切换身份或响应归属不符时不保存结果，也不向后执行', async () => {
    const mock = vi.spyOn(analyticsApi, 'benchmarkGenie').mockResolvedValue({ ...response, account: 'someone' });
    const progress = vi.fn();
    expect(await runBenchmark([entry, entry], owner, () => true, () => false, progress)).toBeNull();
    expect(mock).toHaveBeenCalledTimes(1);
    expect(progress).not.toHaveBeenCalled();
  });
  it('撤权时停止执行，429 不继续请求，原始错误不写进记录', async () => {
    const mock = vi.spyOn(analyticsApi, 'benchmarkGenie')
      .mockRejectedValueOnce(new WorkspaceHttpError(403, 'DENIED', 'no access'))
      .mockRejectedValueOnce(new WorkspaceHttpError(429, 'BUSY', 'sensitive text'));
    const run = () => runBenchmark([entry, entry], owner, () => true, () => false, vi.fn());
    await expect(run()).rejects.toHaveProperty('status', 403);
    expect(await run()).toEqual([{ id: entry.id, status: 'UNAVAILABLE', durationMs: expect.any(Number) }]);
    expect(mock).toHaveBeenCalledTimes(2);
  });
});
