import { renderToStaticMarkup } from 'react-dom/server';
import { describe, expect, it, vi } from 'vitest';
import { useAppStore } from '../store/appStore';
import { ApprovalsTable } from './ChangesPage';
import { OverridesTable } from './OverridesPage';
import { openPoolDialog } from './ProtectionPage';

describe('Spark 容量登记与运行上限', () => {
  it('编辑已有资源池时保留登记值并说明实际并发上限', () => {
    openPoolDialog({ name: 'pool-a', maxConcurrency: 17 }, vi.fn());
    try {
      const dialog = useAppStore.getState().layers.at(-1);
      if (dialog?.kind !== 'modal') throw new Error('未打开编辑弹窗');
      const html = renderToStaticMarkup(dialog.render({
        id: dialog.id, close: vi.fn(), requestClose: vi.fn(), markDirty: vi.fn(), markClean: vi.fn(), setTitle: vi.fn(),
      }));
      expect(html).toContain('value="17"');
      expect(html).toContain('租户常驻配额和 Workspace 配置上限中的较小值');
    } finally {
      useAppStore.setState(useAppStore.getInitialState(), true);
    }
  });

  it.each(['spark', 'trino'])('区分 %s 租户临时提额的登记与生效状态', (engine) => {
    const grant = { id: 1, tenant: 'sales', engine, extraConcurrency: 3, active: true };
    const approval = { id: 2, tenant: 'sales', kind: 'TENANT_EXTRA_CONCURRENCY', payload: grant, status: 'APPROVED' };
    const grants = renderToStaticMarkup(<OverridesTable list={[grant]} reload={vi.fn()} />);
    const approvals = renderToStaticMarkup(<ApprovalsTable list={[approval]} reload={vi.fn()} />);
    expect(grants).toContain('增加 3 个共享并发');
    expect(grants.includes('Spark 临时提额仅作登记')).toBe(engine === 'spark');
    expect(approvals.includes('Spark 临时提额仅作登记')).toBe(engine === 'spark');
    expect(approvals).toContain(engine === 'spark' ? '已登记' : '已生效');
  });

  it('混合提额保留两类引擎的数值，仅标注 Spark 登记范围', () => {
    const row = { resourceGroup: 'sales', trinoMaxConcurrency: 8, sparkMaxConcurrency: 5, active: true };
    const html = renderToStaticMarkup(<OverridesTable list={[row]} reload={vi.fn()} />);
    expect(html).toContain('Trino 全组并发：改为 8');
    expect(html).toContain('Spark 全组并发：改为 5');
    expect(html).toContain('不改变 Workspace 的实际并发上限');
  });
});
