import { renderToStaticMarkup } from 'react-dom/server';
import { describe, expect, it, vi } from 'vitest';
import type { ModalProps } from '../../components';
import type { BenchmarkSuite } from './genieBenchmark';
import { GenieBenchmarkPanel } from './GenieBenchmarkPanel';

vi.mock('../../components', async (importOriginal) => ({
  ...await importOriginal<typeof import('../../components')>(),
  Modal: ({ children, footer, title }: ModalProps) => <>{title}{children}{footer}</>,
}));

const question = {
  id: 'q1', question: '按版本呢？',
  context: { metric: 'fingerprint_rate' as const, groupBy: ['model'] },
  expected: {
    table: 'datalake.terminal_ops.fold_fingerprint', metric: 'fingerprint_rate' as const, groupBy: ['model', 'os_build'],
    from: '2026-12-07', to: '2026-12-13',
  },
  sqlHash: 'a'.repeat(64), resultHash: 'b'.repeat(64),
};
const suite: BenchmarkSuite = {
  version: 1,
  scope: 'private_scope',
  cases: [question, { ...question, id: 'q2', question: '整体呢？' }, { ...question, id: 'q3', question: '按天呢？' }],
  history: [
    {
      label: '当前版本', at: '2026-12-14T09:00:00.000Z', results: [
        { id: 'q1', status: 'MATCH', durationMs: 148 },
        { id: 'q2', status: 'DATA_CHANGED', durationMs: 1500 },
      ],
    },
    {
      label: '周报初稿', at: '2026-12-13T09:00:00.000Z', results: [
        { id: 'q2', status: 'DATA_CHANGED', durationMs: 170 },
        { id: 'q1', status: 'LOGIC_CHANGED', durationMs: 162 },
        { id: 'q3', status: 'CLARIFY', durationMs: 7 },
      ],
    },
    { label: '早期版本', at: '2026-12-12T09:00:00.000Z', results: [{ id: 'q1', status: 'TRUNCATED', durationMs: 9 }] },
  ],
};

function draw(data = suite, busy = false, running = busy) {
  const callbacks = {
    onRun: vi.fn(), onStop: vi.fn(), onImport: vi.fn(), onExport: vi.fn(), onClose: vi.fn(), onRemove: vi.fn(),
  };
  const html = renderToStaticMarkup(<GenieBenchmarkPanel suite={data} busy={busy} running={running}
    progress={busy ? 2 : 0} {...callbacks} />);
  for (const fn of Object.values(callbacks)) expect(fn).not.toHaveBeenCalled();
  return html;
}

describe('问数基准评测面板', () => {
  it('没有基准时引导用户从回答或本地文件开始，不自动执行或导入', () => {
    const html = draw({ ...suite, cases: [], history: [] });
    for (const text of ['0/20 题', '设为基准', '导入 JSON', '导出 JSON', '问题文本、表名', '不含 SQL 原文或结果行']) {
      expect(html).toContain(text);
    }
    expect(html).not.toContain('评测版本</');
    expect(html).toMatch(/<button[^>]+disabled[^>]*>[^<]*(?:<[^>]+>)*开始评测/);
  });
  it('核对两版共同作答的题目，不把停止后未评测的题目记成口径变化', () => {
    const html = draw();
    for (const text of ['3/20 题', '所选评测版本', '对照评测版本', '早期版本', '当前版本', '周报初稿',
      '两版都评测了 2 题', '1 题状态变化', '1 题恢复一致', '待核对 1', '未评测', '需澄清', '148 毫秒']) {
      expect(html).toContain(text);
    }
  });
  it('展示追问前提和期望口径，剔除 SQL、结果行、作用域等非展示字段', () => {
    const item = { ...question, generatedSql: 'SECRET_SQL', rows: [['SECRET_ROW']] };
    const html = draw({ ...suite, cases: [item], history: [] });
    for (const text of ['按版本呢？', '追问前提', '期望口径', '机型、系统版本', question.expected.table,
      question.sqlHash, question.resultHash, '基准 SQL 摘要', '聚合结果摘要', '移除本题']) expect(html).toContain(text);
    for (const text of ['SECRET_SQL', 'SECRET_ROW', suite.scope]) expect(html).not.toContain(text);
  });
  it('运行中说明停止语义并锁定题目、标签和文件入口', () => {
    const html = draw(suite, true);
    expect(html).toContain('已完成 2/3 题');
    expect(html).toContain('停止后续问题');
    expect(html).toContain('停止后当前查询会继续完成');
    expect(html).not.toContain('开始评测');
    expect(html).toMatch(/<input[^>]*aria-label="评测版本名称"[^>]*disabled/);
    expect(html).toMatch(/<input[^>]*type="file"[^>]*disabled/);
    const controls = html.match(/<button[^>]*>[\s\S]*?<\/button>/g) ?? [];
    const disabled = controls.filter((control) => /导入 JSON|导出 JSON|移除本题|关闭/.test(control));
    expect(disabled.length).toBeGreaterThanOrEqual(4);
    expect(disabled.every((control) => control.includes('disabled'))).toBe(true);
  });
  it('校验导入文件时保持只读，不展示运行中的停止按钮', () => {
    const html = draw(suite, true, false);
    expect(html).toContain('正在核对评测文件');
    expect(html).not.toContain('停止后续问题');
    expect(html).not.toContain('评测进度');
  });
  it('未获得可比数据时分开标识结果截断与暂时不可用', () => {
    const html = draw({ ...suite, history: [{ ...suite.history[0], results: [
      { id: 'q1', status: 'UNAVAILABLE', durationMs: 0 }, { id: 'q2', status: 'TRUNCATED', durationMs: 12 },
    ] }] });
    expect(html).toContain('不可用');
    expect(html).toContain('结果截断');
    expect(html).toContain('待核对 3');
    expect(html).not.toContain('对照评测版本');
  });
});
