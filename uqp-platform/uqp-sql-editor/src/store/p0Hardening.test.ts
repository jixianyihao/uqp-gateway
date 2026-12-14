import { describe, expect, it } from 'vitest';
import backendSrc from '../api/backend.ts?raw';
import { mockWorkspaceBackend as disabledMock } from '../api/mockBackendDisabled';
import catalogExplorerSrc from '../pages/CatalogExplorerPage.tsx?raw';
import governancePortalSrc from '../pages/GovernancePortalPage.tsx?raw';
import { detectParameters } from './appStore';
import { findWarehouse, warehouseIdOf } from './savedQueries';
import type { Warehouse } from './types';

const governanceSources = import.meta.glob('../governance/**/*.{ts,tsx}', {
  query: '?raw',
  import: 'default',
  eager: true,
}) as Record<string, string>;

describe('P0/P1 production hardening invariants', () => {
  it('governance source contains zero bare #/... links missing gov- prefix', () => {
    const violations: string[] = [];
    const bareHref = /href\s*=\s*(?:["']#\/(?!gov-)|\{\s*`#\/(?!gov-))/g;
    for (const [file, text] of Object.entries(governanceSources)) {
      if (file.endsWith('/lib/url.ts')) continue;
      const lines = text.split(/\r?\n/);
      lines.forEach((line, idx) => {
        if (bareHref.test(line)) {
          violations.push(`${file}:${idx + 1}: ${line.trim()}`);
        }
        bareHref.lastIndex = 0;
      });
    }
    expect(Object.keys(governanceSources).length).toBeGreaterThan(20);
    expect(violations).toEqual([]);
  });

  it('warehouseIdOf and findWarehouse match exact cid-catalog and legacy cid IDs', () => {
    const warehouses: Warehouse[] = [
      {
        id: warehouseIdOf('10', 'tpch'),
        cid: '10',
        engine: 'TRINO',
        name: 'Trino TPCH',
        kind: 'Trino',
        size: 'trino',
        status: 'running',
        autoStopMinutes: 0,
        minClusters: 1,
        maxClusters: 1,
        activeClusters: 1,
        owner: 'uqp',
        createdAt: '',
        lastStartedAt: null,
        tags: { catalog: 'tpch' },
        description: '',
      },
      {
        id: warehouseIdOf('10', 'memory'),
        cid: '10',
        engine: 'TRINO',
        name: 'Trino Memory',
        kind: 'Trino',
        size: 'trino',
        status: 'running',
        autoStopMinutes: 0,
        minClusters: 1,
        maxClusters: 1,
        activeClusters: 1,
        owner: 'uqp',
        createdAt: '',
        lastStartedAt: null,
        tags: { catalog: 'memory' },
        description: '',
      },
    ];
    expect(warehouseIdOf('10', 'tpch')).toBe('cid-10-tpch');
    expect(findWarehouse(warehouses, 'cid-10-memory')?.name).toBe('Trino Memory');
    expect(findWarehouse(warehouses, 'cid-10', 'memory')?.name).toBe('Trino Memory');
    expect(findWarehouse(warehouses, 'cid-10', 'tpch')?.name).toBe('Trino TPCH');
  });

  it('detectParameters detects ${name}, quoted ${name}, :name, and {{name}} while ignoring comments and identifiers', () => {
    const sql = [
      '-- ignore ${commented} and :commented2',
      'SELECT "col_${ident}"',
      "FROM orders WHERE region = '${region}' AND amount > ${min_amt} AND status = :status AND day = {{day}}",
    ].join('\n');
    expect(detectParameters(sql)).toEqual(['region', 'min_amt', 'status', 'day']);
  });

  it('production mock stub disables mock backend and CatalogExplorerPage drops Databricks sample tables', () => {
    expect(disabledMock).toBeNull();
    expect(backendSrc).not.toContain("get('mock')");
    expect(catalogExplorerSrc).not.toContain('nyctaxi');
    expect(catalogExplorerSrc).not.toContain('bakehouse');
  });

  it('GovernancePortalPage 403 fallback isolates standalone Console plane from sql-editor', () => {
    expect(governancePortalSrc).toContain('capabilities.workspace && !isConsolePlane()');
    expect(governancePortalSrc).toContain('gov-overview');
  });
});
