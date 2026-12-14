import { describe, expect, it } from 'vitest';
import backendSrc from '../api/backend.ts?raw';
import { mockWorkspaceBackend as disabledMock } from '../api/mockBackendDisabled';
import catalogExplorerSrc from '../pages/CatalogExplorerPage.tsx?raw';
import { detectParameters } from './appStore';
import { findWarehouse, warehouseIdOf } from './savedQueries';
import type { Warehouse } from './types';

describe('P0/P1 production hardening invariants', () => {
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
});
