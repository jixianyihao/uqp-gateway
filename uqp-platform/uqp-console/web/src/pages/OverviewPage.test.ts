import { expect, it, vi } from 'vitest';
import { buildAttentionItems } from './OverviewPage';
import { openResetDialog } from './UsagePage';

vi.mock('./UsagePage', () => ({ openResetDialog: vi.fn() }));

it.each([
  ['今天', '1d'],
  ['近 7 天', '7d'],
])('%s CPU 告警打开清零弹窗时预选对应的统计周期', (when, scope) => {
  vi.mocked(openResetDialog).mockClear();
  const reload = vi.fn();
  const group = {
    name: 'rg_a',
    tenant: 'dept_a',
    effectiveLimits: { cpu1dSec: 1, cpu7dSec: 7 },
    usage: { cpu1dMs: 1000, cpu7dMs: 7000 },
  };
  const items = buildAttentionItems([group], [], [], false, reload);
  items.find((item) => item.text === `rg_a ${when} Trino CPU 已到上限`)?.action?.onClick?.();
  expect(openResetDialog).toHaveBeenCalledExactlyOnceWith({
    resourceGroup: 'rg_a',
    tenant: 'dept_a',
    scope,
    onDone: reload,
  });
  expect(reload).not.toHaveBeenCalled();
});
