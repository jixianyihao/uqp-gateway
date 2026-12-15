import { renderToStaticMarkup } from 'react-dom/server';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { analyticsApi, type GenieMessageItem } from '../../api/lakehouse/analytics';
import type { ModalProps } from '../../components';
import { GenieQuerySave, prepareQuerySave, submitQuerySave } from './GenieQuerySave';
import type { Turn } from './genieThread';

vi.mock('../../components', async (original) => ({
  ...await original<typeof import('../../components')>(),
  Modal: ({ title, children, footer }: ModalProps) => <section>{title}{children}{footer}</section>,
}));

const account = 'mei';
const space = { id: 's/8', tenantId: 'sales' };
const answer: GenieMessageItem = {
  id: 'msg', spaceId: space.id, account, question: '再按 channel 呢？', answerText: '按渠道统计',
  generatedSql: 'SELECT channel, COUNT(*) AS total_rows FROM lakehouse.sales.orders GROUP BY channel',
  queryFingerprint: 'a0'.repeat(32), engineMode: 'SCHEMA_ENGINE', status: 'SUCCEEDED', durationMs: 12, createdAt: '',
  analysis: { context: { metric: 'count', groupBy: ['channel'], from: '2026-12-01', to: '2026-12-07' } },
  result: { rows: [['private', 6]], rowCount: 1, columns: [], truncated: true },
};
const turn: Turn = {
  id: 2, question: answer.question, response: answer,
  context: { metric: 'count', groupBy: ['region'], from: '2026-12-01', to: '2026-12-07' },
};
const name = '上周渠道订单数';
const receipt = { id: 'qry-ab12345678cf', owner: account, name, created: true };
const request = () => prepareQuerySave(turn, space, account, '  ' + name + '  ')!;
const current = () => true;
const render = (open: boolean, message: GenieMessageItem = answer, busy = false) =>
  renderToStaticMarkup(<GenieQuerySave turn={{ ...turn, response: message }} space={space} account={account}
    open={open} busy={busy} onOpen={vi.fn()} onClose={vi.fn()} onAccessLost={vi.fn()} />);

afterEach(() => vi.unstubAllGlobals());

describe('保存问数为个人查询', () => {
  it('仅打开时显示生成的 SQL、名称和权限说明，要独立确认，不展示结果行也不发请求', () => {
    const fetch = vi.fn();
    vi.stubGlobal('fetch', fetch);
    const closed = render(false);
    expect(closed).toContain('保存为个人查询');
    expect(closed).not.toContain('确认保存');
    expect(closed).not.toContain(answer.generatedSql);
    expect(render(false, answer, true)).toContain('disabled');
    const dialog = render(true);
    for (const text of [answer.generatedSql, '查询名称', '记录数', '不自动共享', '不会再次执行',
      '租户管理员仍可按权限查看', '确认保存', '取消']) expect(dialog).toContain(text);
    expect(dialog).not.toContain('private');
    expect(fetch).not.toHaveBeenCalled();
  });

  it('只有当前用户、问数空间、问题的受控成功回答带有效指纹时才可保存', () => {
    for (const change of [
      { account: 'other' }, { spaceId: 'other' }, { question: 'other' }, { generatedSql: ' ' },
      { queryFingerprint: undefined }, { queryFingerprint: 'a'.repeat(63) }, { queryFingerprint: 'F'.repeat(64) },
      { engineMode: 'LLM_GATEWAY' }, { status: 'NEEDS_CLARIFICATION' }, { status: 'FAILED' }, { errorMessage: '失败' },
    ]) {
      const response = { ...answer, ...change };
      expect(render(true, response)).toBe('');
      expect(prepareQuerySave({ ...turn, response }, space, account, name)).toBeUndefined();
    }
    expect(prepareQuerySave(turn, space, account, '    ')).toBeUndefined();
    expect(prepareQuerySave(turn, space, account, 'a\u0085b')).toBeUndefined();
    expect(prepareQuerySave(turn, space, account, 'a'.repeat(101))).toBeUndefined();
    expect(prepareQuerySave(turn, space, account, ' ' + '字'.repeat(100))).toBeDefined();
    expect(prepareQuerySave(turn, space, account, '📊'.repeat(100))).toBeDefined();
  });

  it('仅提交请求字段和该轮输入条件，不发送 SQL、返回行或推断出的新指标', async () => {
    const fetch = vi.fn()
      .mockResolvedValueOnce(Response.json(receipt))
      .mockResolvedValueOnce(Response.json(receipt));
    vi.stubGlobal('fetch', fetch);
    const payload = { ...request(), sql: 'never send', result: answer.result };
    await analyticsApi.saveGenieQuery(space.id, payload);
    expect(fetch.mock.calls[0][0]).toBe('/ws/api/v1/genie/spaces/s%2F8/queries');
    expect(fetch.mock.calls[0][1].method).toBe('POST');
    expect(JSON.parse(fetch.mock.calls[0][1].body)).toEqual({
      expectedAccount: account, expectedTenantId: space.tenantId, question: turn.question, context: turn.context, name,
      queryFingerprint: answer.queryFingerprint, requestKey: expect.stringMatching(/^[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}$/),
    });
    const first = prepareQuerySave({ ...turn, context: undefined }, space, account, name)!;
    await analyticsApi.saveGenieQuery(space.id, first);
    expect(JSON.parse(fetch.mock.calls[1][1].body)).not.toHaveProperty('context');
    expect(first.requestKey).not.toBe(payload.requestKey);
  });

  it('丢回执后可原样重试，接受已创建回执，不自动重发', async () => {
    const replay = { ...receipt, created: false };
    const fetch = vi.fn()
      .mockRejectedValueOnce(new Error('connection lost'))
      .mockResolvedValueOnce(Response.json(replay));
    vi.stubGlobal('fetch', fetch);
    const plan = request();
    expect(await submitQuerySave(space.id, plan, current)).toEqual({ status: 'unknown' });
    expect(fetch).toHaveBeenCalledTimes(1);
    expect(await submitQuerySave(space.id, plan, current)).toEqual({ status: 'saved', receipt: replay });
    expect(fetch.mock.calls[0][1].body).toBe(fetch.mock.calls[1][1].body);
  });

  it('错误、缺失或伪造的查询标识和名称不视为成功，不信任其他账号的回执', async () => {
    for (const change of [
      { id: undefined }, { id: 'qry-abc' }, { id: 'qry-0123456789AB' }, { id: 'qry-0123456789abc' },
      { id: 'qry-0123456789af/other' }, { name: '另一个名称' }, { owner: '' }, { created: 'true' },
    ]) {
      vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json({ ...receipt, ...change })));
      expect(await submitQuerySave(space.id, request(), current)).toEqual({ status: 'unknown' });
    }
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json({ ...receipt, owner: 'other' })));
    expect(await submitQuerySave(space.id, request(), current)).toEqual({ status: 'denied' });
  });

  it('区分身份失效、条件冲突、未确认保存和过期会话', async () => {
    for (const [status, result] of [[401, 'denied'], [403, 'denied'], [404, 'denied'],
      [409, 'rejected'], [408, 'unknown'], [500, 'unknown']] as const) {
      vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json({}, { status })));
      expect(await submitQuerySave(space.id, request(), current)).toMatchObject({ status: result });
    }
    const fetch = vi.fn().mockResolvedValueOnce(Response.json(receipt));
    vi.stubGlobal('fetch', fetch);
    let active = true;
    const pending = submitQuerySave(space.id, request(), () => active);
    active = false;
    expect(await pending).toEqual({ status: 'stale' });
    expect(await submitQuerySave(space.id, request(), () => active)).toEqual({ status: 'stale' });
    expect(fetch).toHaveBeenCalledTimes(1);
  });
});
