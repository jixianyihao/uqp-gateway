import { describe, expect, it } from 'vitest';
import { CORE_ISO_DIMS, computeIsolationRows, isolationPatch, summarizeIsolationPills, type TenantLike } from './isolation';

const defaults = { gatewayAnalytic: 'SHARED', trino: 'SHARED', spark: 'SHARED' };
const legacy = {
  dbAnalytic: 'DEDICATED',
  dbServing: 'DEDICATED',
  gatewayServing: 'DEDICATED',
  trino: 'VIP_ELASTIC',
  spark: 'SHARED',
};

describe('租户隔离配置', () => {
  it('只提供查询网关、Trino 和 Spark 三个隔离维度', () => {
    expect(CORE_ISO_DIMS.map(({ key, kind }) => [key, kind])).toEqual([
      ['gatewayAnalytic', 'gateway'],
      ['trino', 'engine'],
      ['spark', 'engine'],
    ]);
  });

  it('新建时仅提交可见维度', () => {
    expect(isolationPatch({ ...legacy, ...defaults })).toEqual(defaults);
  });

  it('未改隔离设置时不覆盖隐藏字段或已归一化的历史模式', () => {
    expect(isolationPatch(defaults, legacy)).toEqual({});
  });

  it.each(['trino', 'spark'])('编辑 %s 只更新该维度，合并后保留其他历史配置', (key) => {
    const patch = isolationPatch({ ...defaults, [key]: 'DEDICATED', dbServing: 'SHARED' }, legacy);
    expect(patch).toEqual({ [key]: 'DEDICATED' });
    expect({ ...legacy, ...patch }).toEqual({ ...legacy, [key]: 'DEDICATED' });
  });
});

const tenant: TenantLike = {
  id: 'a',
  isolation: { gatewayAnalytic: 'DEDICATED', trino: 'DEDICATED', spark: 'DEDICATED' },
  trinoGroups: ['interactive'],
  sparkPools: ['batch'],
};
const other: TenantLike = { id: 'b', trinoGroups: ['other'], sparkPools: ['other'] };

function statuses(current: TenantLike, allTenants?: TenantLike[]) {
  return Object.fromEntries(computeIsolationRows(current, { allTenants }).map(({ key, status }) => [key, status]));
}

describe('租户隔离交付状态', () => {
  it('旧代理与在线入口不会让双引擎或查询网关被认定独占', () => {
    const previous = {
      id: 'a',
      isolation: legacy,
      dedicatedGateways: { analytic: undefined, serving: { endpointUrl: 'https://old.test' } },
      dedicatedAdapters: [{ name: 'd', kind: 'DB' }, { name: 's', kind: 'SPARK' }],
    };
    expect(statuses(previous)).toEqual({ gatewayAnalytic: 'shared', trino: 'shared', spark: 'shared' });
    expect(summarizeIsolationPills(previous).items).toEqual([]);
  });

  it.each([
    { scope: '未提供全量租户清单', allTenants: undefined },
    { scope: '清单为空', allTenants: [] },
    { scope: '清单缺少当前租户', allTenants: [other] },
  ])('$scope 时标记两类引擎的独占状态待核实', ({ allTenants }) => {
    expect(statuses(tenant, allTenants)).toEqual({
      gatewayAnalytic: 'dedicated_pending',
      trino: 'dedicated_unverified',
      spark: 'dedicated_unverified',
    });
    expect(summarizeIsolationPills(tenant, { allTenants }).items.map(({ kind }) => kind)).toEqual([
      'warn', 'warn', 'warn',
    ]);
  });

  it('路由组和计算池与其他租户共用时仍待交付', () => {
    const shared = { ...other, trinoGroups: tenant.trinoGroups, sparkPools: tenant.sparkPools };
    expect(statuses(tenant, [tenant, shared])).toMatchObject({ trino: 'dedicated_pending', spark: 'dedicated_pending' });
  });

  it('完整清单可确认独立路由组和计算池，查询网关交付另行核实', () => {
    const allTenants = [tenant, other];
    expect(statuses(tenant, allTenants)).toEqual({
      gatewayAnalytic: 'dedicated_pending',
      trino: 'dedicated_live',
      spark: 'dedicated_live',
    });
    expect(summarizeIsolationPills(tenant, { allTenants }).items.map(({ kind }) => kind)).toEqual(['warn', 'ded', 'ded']);
  });

  it('Trino 独占不代表已分配 Spark 资源池', () => {
    const noPool = { ...tenant, sparkPools: [] };
    expect(statuses(noPool, [noPool, other])).toMatchObject({ trino: 'dedicated_live', spark: 'dedicated_pending' });
  });

  it('Spark 池与其他租户共用时，独占路由组只影响 Trino', () => {
    const sharedPool = { ...other, sparkPools: tenant.sparkPools };
    expect(statuses(tenant, [tenant, sharedPool])).toMatchObject({ trino: 'dedicated_live', spark: 'dedicated_pending' });
  });

  it('已登记的独占查询网关不依赖计算池清单', () => {
    const dedicatedGateways = { analytic: { mode: 'analytic' as const, endpointUrl: 'https://gateway.test' } };
    expect(statuses({ ...tenant, dedicatedGateways }).gatewayAnalytic).toBe('dedicated_live');
  });
});
