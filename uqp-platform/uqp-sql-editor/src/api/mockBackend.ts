import {
  completeSql as mockCompleteSql,
  findTable as mockFindTable,
  getCatalogTree as mockGetCatalogTree,
  getCatalogs as mockGetCatalogs,
  previewTable as mockPreviewTable,
  runQuery as mockRunQuery,
  splitStatements,
  searchCatalog as mockSearchCatalog,
} from '../mock';
import { CURRENT_USER, DEFAULT_CAPABILITIES, SEED_TENANTS } from '../store/seed';
import type { SavedQuery } from '../store/types';
import type {
  BootstrapPayload,
  CatalogMeta,
  CatalogSearchHit,
  CatalogTreeNode,
  CompletionItem,
  QuotaSummary,
  QueryResult,
  RunOutcome,
  RunQueryRequest,
  TableMeta,
  WorkspaceBackend,
} from './WorkspaceBackend';

const WRITE_SQL_RE = /^\s*(?:--[^\n]*\n|\/\*[\s\S]*?\*\/\s*)*(INSERT|UPDATE|DELETE|CREATE|DROP|ALTER|TRUNCATE|MERGE|GRANT|REVOKE)\b/i;

/**
 * 离线演示/开发模式下的异步后端适配器：将本地 src/mock/* 封装为统一 WorkspaceBackend 契约，
 * 并模拟 UQP 网关的只读保护（X-Uqp-Read-Only）与非 Trino 单语句安全限制。
 */
export class MockWorkspaceBackend implements WorkspaceBackend {
  readonly mode = 'mock' as const;

  async getBootstrap(): Promise<BootstrapPayload> {
    return {
      account: CURRENT_USER.account,
      displayName: CURRENT_USER.name,
      email: CURRENT_USER.email,
      tenantId: CURRENT_USER.tenantId,
      role: CURRENT_USER.role,
      tenants: SEED_TENANTS,
      capabilities: DEFAULT_CAPABILITIES,
    };
  }

  async getCatalogs(_tenantId: string): Promise<CatalogMeta[]> {
    return mockGetCatalogs();
  }

  async getCatalogTree(_tenantId: string): Promise<CatalogTreeNode[]> {
    return mockGetCatalogTree();
  }

  async findTable(_tenantId: string, catalog: string, schema: string, table: string): Promise<TableMeta | null> {
    return mockFindTable(catalog, schema, table) ?? null;
  }

  async previewTable(
    _tenantId: string,
    catalog: string,
    schema: string,
    table: string,
    limit = 50,
  ): Promise<QueryResult | null> {
    try {
      return mockPreviewTable(catalog, schema, table, limit);
    } catch {
      return null;
    }
  }

  async searchCatalog(_tenantId: string, query: string, limit = 50): Promise<CatalogSearchHit[]> {
    return mockSearchCatalog(query, limit);
  }

  async completeSql(
    sql: string,
    cursorOffset: number,
    context: { tenantId: string; defaultCatalog: string; defaultSchema: string },
  ): Promise<CompletionItem[]> {
    return mockCompleteSql(sql, cursorOffset, {
      defaultCatalog: context.defaultCatalog,
      defaultSchema: context.defaultSchema,
    });
  }

  runSavedQuery(query: SavedQuery, parameters: Record<string, string>, signal?: AbortSignal): Promise<RunOutcome> {
    return this.executeQuery({
      sql: query.sql,
      tenantId: query.tenantId,
      defaultCatalog: query.catalog,
      defaultSchema: query.schema,
      readOnly: true,
      parameters,
      signal,
    });
  }

  async executeQuery(request: RunQueryRequest): Promise<RunOutcome> {
    const statements = splitStatements(request.sql);

    if (request.engine && request.engine !== 'TRINO' && statements.length > 1) {
      return {
        results: [],
        error: {
          code: 'MULTI_STATEMENT',
          message: `引擎 ${request.engine} 一次仅允许执行 1 条 SQL（当前提交了 ${statements.length} 条）。`,
          statementIndex: 1,
          line: 1,
          column: 1,
          httpStatus: 400,
        },
      };
    }

    if (request.readOnly) {
      const writeIdx = statements.findIndex((stmt) => WRITE_SQL_RE.test(stmt));
      if (writeIdx >= 0) {
        return {
          results: [],
          error: {
            code: 'READ_ONLY_MODE',
            message: '已开启只读保护模式（X-Uqp-Read-Only），写操作语句已被网关拒绝。',
            statementIndex: writeIdx,
            line: 1,
            column: 1,
            httpStatus: 400,
          },
        };
      }
    }

    return mockRunQuery(request.sql, {
      limit: request.limit,
      parameters: request.parameters,
      defaultCatalog: request.defaultCatalog,
      defaultSchema: request.defaultSchema,
      signal: request.signal,
      delayMs: request.delayMs,
    });
  }

  async getQuotaSummary(tenantId: string): Promise<QuotaSummary> {
    const tenant = SEED_TENANTS.find((t) => t.id === tenantId) ?? SEED_TENANTS[0];
    return {
      tenantId: tenant.id,
      tenantName: tenant.name,
      dedicatedGateway: Boolean(tenant.dedicatedGateway),
      dedicatedEndpoint: tenant.dedicatedEndpoint,
      trinoCpu1dUsedSec: tenant.id === 'flagship' ? 4200 : 1260,
      trinoCpu1dLimitSec: tenant.id === 'flagship' ? 36000 : 14400,
      trinoCpu7dUsedSec: tenant.id === 'flagship' ? 21800 : 6420,
      trinoCpu7dLimitSec: tenant.id === 'flagship' ? 180000 : 72000,
      sparkUsedSec: tenant.id === 'iot' ? 5100 : 1850,
      sparkLimitSec: tenant.id === 'iot' ? 28800 : 14400,
      activeConcurrency: 2,
      concurrencyLimit: tenant.id === 'flagship' ? 24 : 12,
    };
  }
}

export const mockWorkspaceBackend = new MockWorkspaceBackend();
