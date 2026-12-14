import { describe, expect, it } from 'vitest';
import { describeGatewayError } from './gatewayErrors';

describe('UQP gateway error Chinese guidance mapping', () => {
  it('maps 429 concurrency errors as retryable with quota route', () => {
    const g = describeGatewayError({
      code: 'CONCURRENCY_GROUP',
      message: 'group slots full',
      statementIndex: 0,
      line: 1,
      column: 1,
      retryAfterSeconds: 8,
    });
    expect(g.retryable).toBe(true);
    expect(g.title).toContain('资源组并发已满');
    expect(g.suggestion).toContain('8 秒');
    expect(g.actionRoute).toBe('sql-warehouses');
  });

  it('maps cumulative CPU/Spark 429 errors as non-retryable with Asia/Shanghai resetAt and workspace quota link', () => {
    const g = describeGatewayError({
      code: 'CPU_1D',
      message: 'daily cpu quota exceeded',
      statementIndex: 0,
      line: 1,
      column: 1,
      resetAt: '2026-04-15T16:00:00Z',
    });
    expect(g.retryable).toBe(false);
    expect(g.title).toContain('累计计算配额已用尽');
    expect(g.suggestion).toContain('2026-04-16 00:00:00');
    expect(g.actionRoute).toBe('sql-warehouses');
  });

  it('maps READ_ONLY_MODE with toggle hint and TABLE_DENIED with denied tables', () => {
    const ro = describeGatewayError({
      code: 'READ_ONLY_MODE',
      message: 'write blocked',
      statementIndex: 0,
      line: 1,
      column: 1,
    });
    expect(ro.canToggleReadOnly).toBe(true);
    expect(ro.title).toContain('只读保护模式');

    const denied = describeGatewayError({
      code: 'TABLE_DENIED',
      message: 'access denied',
      statementIndex: 0,
      line: 1,
      column: 1,
      deniedTables: ['dw.dwd_order_pay'],
    });
    expect(denied.retryable).toBe(false);
    expect(denied.detail).toContain('dw.dwd_order_pay');
  });

  it('maps USE_DEDICATED_GATEWAY with endpointUrl and 503 dependency outages as retryable', () => {
    const ded = describeGatewayError({
      code: 'USE_DEDICATED_GATEWAY',
      message: 'dedicated tenant',
      statementIndex: 0,
      line: 0,
      column: 0,
      endpointUrl: 'https://flagship-gw.internal:8443',
    });
    expect(ded.detail).toContain('https://flagship-gw.internal:8443');

    const outage = describeGatewayError({
      code: 'PARSER_UNAVAILABLE',
      message: 'parser timeout',
      statementIndex: 0,
      line: 0,
      column: 0,
    });
    expect(outage.retryable).toBe(true);
    expect(outage.title).toContain('503');
  });

  it('maps production data governance approval gate errors cleanly', () => {
    const ddl = describeGatewayError({ code: 'DDL_APPROVAL_REQUIRED', message: 'need ddl approval', statementIndex: 0, line: 1, column: 1 });
    expect(ddl.title).toContain('表变更需经审批');
    expect(ddl.suggestion).toContain('Iceberg');

    const exp = describeGatewayError({ code: 'EXPORT_APPROVAL_REQUIRED', message: 'too many rows', statementIndex: 0, line: 0, column: 0 });
    expect(exp.actionRoute).toBe('approvals');

    const etl = describeGatewayError({ code: 'ETL_APPROVAL_REQUIRED', message: 'etl not approved', statementIndex: 0, line: 0, column: 0 });
    expect(etl.actionRoute).toBe('approvals');

    const sod = describeGatewayError({ code: 'SELF_APPROVAL_DENIED', message: 'sod', statementIndex: 0, line: 0, column: 0 });
    expect(sod.title).toContain('职责分离');

    const tam = describeGatewayError({ code: 'PAYLOAD_MISMATCH', message: 'sha mismatch', statementIndex: 0, line: 0, column: 0 });
    expect(tam.title).toContain('防篡改');
  });
});
