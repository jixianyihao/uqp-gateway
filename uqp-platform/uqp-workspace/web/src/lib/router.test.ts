import { describe, expect, it } from 'vitest';
import { buildRouteHash, parseRouteHash, queryReturnPath } from './router';

describe('hash router', () => {
  it('keeps only the saved query location across OIDC login', () => {
    expect(queryReturnPath('#/queries?id=qry-cli&run=true&q=unused')).toBe('/#/queries?id=qry-cli');
    expect(queryReturnPath('#/sql-editor?id=qry-web')).toBe('/#/sql-editor?id=qry-web');
    expect(queryReturnPath('#/catalog?table=samples.tpch.orders')).toBe('/');
    expect(queryReturnPath('#/unknown?id=qry-cli')).toBe('/');
  });

  it('parses deep-link routes and query parameters', () => {
    expect(parseRouteHash('#/sql-editor?id=q-tpch-revenue&tab=sql')).toEqual({
      route: 'sql-editor',
      params: { id: 'q-tpch-revenue', tab: 'sql' },
    });
    expect(parseRouteHash('#/catalog?table=samples.tpch.orders')).toEqual({
      route: 'catalog',
      params: { table: 'samples.tpch.orders' },
    });
    expect(parseRouteHash('#/workspace?folder=f-analytics&q=revenue')).toEqual({
      route: 'workspace',
      params: { folder: 'f-analytics', q: 'revenue' },
    });
  });

  it('falls back to sql-editor on empty or unknown routes', () => {
    expect(parseRouteHash('')).toEqual({ route: 'sql-editor', params: {} });
    expect(parseRouteHash('#/unknown-legacy-page')).toEqual({ route: 'sql-editor', params: {} });
    expect(parseRouteHash('#/gov-tenants?id=q1&tab=edit')).toEqual({ route: 'sql-editor', params: {} });
    expect(queryReturnPath('#/gov-tenants?id=q1')).toBe('/');
  });

  it('round-trips buildRouteHash and parseRouteHash cleanly', () => {
    const hash = buildRouteHash('query-history', { id: 'h-4', filter: 'failed' });
    expect(hash).toBe('#/query-history?id=h-4&filter=failed');
    expect(parseRouteHash(hash)).toEqual({
      route: 'query-history',
      params: { id: 'h-4', filter: 'failed' },
    });
  });
});
