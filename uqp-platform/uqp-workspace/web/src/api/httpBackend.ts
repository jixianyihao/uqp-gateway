import type { Comment, EngineType, HistoryEntry, RecentItem, SavedQuery, TenantInfo } from '../store/types';
import { savedQueryParameters } from '../store/savedQueries';
import type { FolderRow } from '../store/workspaceFiles';
import { isSqlSource, isTrinoQuery } from './WorkspaceBackend';
import type {
  AclEntry,
  BootstrapPayload,
  CatalogMeta,
  CatalogSearchHit,
  CatalogTreeNode,
  ColumnMeta,
  ColumnType,
  CompletionItem,
  DatasourceEntry,
  QueryError,
  QueryResult,
  QuotaSummary,
  RunOutcome,
  RunQueryRequest,
  TableMeta,
  WorkspaceBackend,
} from './WorkspaceBackend';

export class WorkspaceHttpError extends Error {
  readonly status: number;
  readonly code: string;
  readonly data: Record<string, unknown> | null;

  constructor(status: number, code: string, message: string, data?: Record<string, unknown> | null) {
    super(message);
    this.name = 'WorkspaceHttpError';
    this.status = status;
    this.code = code;
    this.data = data ?? null;
  }
}

async function wsRequest<T = Record<string, unknown>>(
  method: 'GET' | 'POST' | 'PUT' | 'DELETE',
  path: string,
  body?: unknown,
): Promise<T> {
  const headers: Record<string, string> = { Accept: 'application/json' };
  const init: RequestInit = { method, headers, credentials: 'same-origin', cache: 'no-store' };
  // 拒绝会话重定向，避免浏览器向另一个地址重发登录凭证。
  if (path === '/ws/api/v1/session') init.redirect = 'error';
  if (body !== undefined) {
    headers['Content-Type'] = 'application/json';
    init.body = JSON.stringify(body);
  }
  const resp = await fetch(path, init);
  const text = await resp.text();
  let parsed: Record<string, unknown> | null = null;
  if (text) {
    try {
      parsed = JSON.parse(text) as Record<string, unknown>;
    } catch {
      parsed = null;
    }
  }
  if (!resp.ok) {
    const code = typeof parsed?.code === 'string' ? parsed.code : `HTTP_${resp.status}`;
    const msg = typeof parsed?.message === 'string' ? parsed.message : `请求失败（HTTP ${resp.status}）`;
    throw new WorkspaceHttpError(resp.status, code, msg, parsed);
  }
  return (parsed ?? {}) as T;
}

const enc = encodeURIComponent;

function normalizeBootstrap(raw: Record<string, unknown>): BootstrapPayload {
  const tenantId = raw.tenantId;
  if (typeof tenantId !== 'string' || !tenantId.trim()) {
    throw new WorkspaceHttpError(503, 'AUTHZ_UNAVAILABLE', '暂时无法确认当前租户，请稍后重试。');
  }
  const tenantName = String(raw.tenantName ?? tenantId);
  const vipTier = (raw.vipTier as TenantInfo['vipTier']) ?? 'NONE';
  const dedicatedGateway = Boolean(raw.dedicatedGateway);
  const dedicatedEndpoint = typeof raw.dedicatedEndpoint === 'string' ? raw.dedicatedEndpoint : undefined;
  const trinoQuota = Number(raw.trinoQuota ?? 0);
  const sparkQuota = Number(raw.sparkQuota ?? 0);
  const defaultResourceGroup = typeof raw.defaultResourceGroup === 'string' ? raw.defaultResourceGroup : 'default';
  const role = raw.role === 'platform_admin' || raw.role === 'tenant_admin' ? raw.role : 'member';
  const capsRaw = (raw.capabilities as Record<string, unknown>) ?? {};
  if (typeof raw.account !== 'string' || !raw.account.trim() || capsRaw.workspace === false) {
    throw new WorkspaceHttpError(403, 'WORKSPACE_UNAVAILABLE', '当前账号无法访问工作台。');
  }

  return {
    account: raw.account,
    displayName: String(raw.displayName ?? raw.account ?? ''),
    deptPath: Array.isArray(raw.deptPath) ? (raw.deptPath as string[]) : [],
    tenantId,
    tenantName,
    vipTier,
    trinoQuota,
    sparkQuota,
    defaultResourceGroup,
    dedicatedGateway,
    dedicatedEndpoint,
    role,
    adminTenants: Array.isArray(raw.adminTenants) ? (raw.adminTenants as string[]) : [],
    tenants: [
      {
        id: tenantId,
        name: tenantName,
        vipTier,
        dedicatedGateway,
        dedicatedEndpoint,
        defaultResourceGroup,
        trinoQuota,
        sparkQuota,
      },
    ],
    capabilities: {
      dashboards: Boolean(capsRaw.dashboards ?? true),
      notebooks: Boolean(capsRaw.notebooks ?? true),
      jobs: Boolean(capsRaw.jobs ?? true),
      lakehouseFull: Boolean(capsRaw.lakehouseFull ?? true),
    },
    gatewayPublicUrl: typeof raw.gatewayPublicUrl === 'string' ? raw.gatewayPublicUrl : '',
    consolePublicUrl: typeof raw.consolePublicUrl === 'string' ? raw.consolePublicUrl : '',
  };
}

const SQL_KEYWORDS = [
  'SELECT', 'FROM', 'WHERE', 'GROUP BY', 'ORDER BY', 'HAVING', 'LIMIT', 'JOIN', 'LEFT JOIN',
  'INNER JOIN', 'UNION ALL', 'WITH', 'AS', 'CASE WHEN', 'COUNT(*)', 'SUM(', 'AVG(', 'MAX(', 'MIN(',
  'SHOW SCHEMAS', 'SHOW TABLES', 'DESCRIBE', 'DISTINCT', 'BETWEEN', 'IN', 'IS NULL', 'IS NOT NULL',
];

/**
 * 生产环境真实 HTTP 工作区后端，直连同源 uqp-workspace 服务（/ws/api/v1/**）。
 */
export class HttpWorkspaceBackend implements WorkspaceBackend {
  readonly mode = 'http' as const;
  private cachedDatasources: DatasourceEntry[] = [];
  private cachedSchemas = new Map<string, string[]>();

  async login(ssoToken: string): Promise<BootstrapPayload> {
    await wsRequest('POST', '/ws/api/v1/session', { token: ssoToken });
    // 登录只建立会话，工作台的能力开关和公开地址由 bootstrap 提供。
    return this.getBootstrap();
  }

  async logout(): Promise<void> {
    await wsRequest('DELETE', '/ws/api/v1/session');
  }

  async getBootstrap(): Promise<BootstrapPayload> {
    const raw = await wsRequest<Record<string, unknown>>('GET', '/ws/api/v1/bootstrap');
    return normalizeBootstrap(raw);
  }

  async listDatasources(scope: 'sql' | 'workspace' = 'sql'): Promise<DatasourceEntry[]> {
    const res = await wsRequest<{ catalogs?: DatasourceEntry[] }>('GET', '/ws/api/v1/catalogs');
    const sources = Array.isArray(res.catalogs) ? res.catalogs : [];
    // 目录树、自动补全和表预览复用 SQL 缓存。只有工作区初始化还需要 Spark 作业与准备流的数据源。
    this.cachedDatasources = sources.filter(isSqlSource);
    return scope === 'workspace' ? sources : this.cachedDatasources;
  }

  async listSchemas(cid: string, engine: EngineType, catalog: string): Promise<string[]> {
    const res = await wsRequest<{ schemas?: string[] }>(
      'GET',
      `/ws/api/v1/catalogs/${enc(cid)}/schemas?engine=${enc(engine)}&catalog=${enc(catalog)}`,
    );
    const list = Array.isArray(res.schemas) ? res.schemas : [];
    this.cachedSchemas.set(`${cid}:${catalog}`, list);
    return list;
  }

  async listTables(cid: string, engine: EngineType, catalog: string, schema: string): Promise<string[]> {
    const res = await wsRequest<{ tables?: string[] }>(
      'GET',
      `/ws/api/v1/catalogs/${enc(cid)}/tables?engine=${enc(engine)}&catalog=${enc(catalog)}&schema=${enc(schema)}`,
    );
    return Array.isArray(res.tables) ? res.tables : [];
  }

  async listColumns(
    cid: string,
    engine: EngineType,
    catalog: string,
    schema: string,
    table: string,
  ): Promise<ColumnMeta[]> {
    const res = await wsRequest<{ columns?: Array<Record<string, unknown>> }>(
      'GET',
      `/ws/api/v1/catalogs/${enc(cid)}/columns?engine=${enc(engine)}&catalog=${enc(catalog)}&schema=${enc(schema)}&table=${enc(table)}`,
    );
    return (res.columns ?? []).map((c) => ({
      name: String(c.name ?? ''),
      type: (String(c.type ?? 'string') as ColumnType) || 'string',
      nullable: Boolean(c.nullable ?? true),
      comment: typeof c.comment === 'string' && c.comment ? c.comment : undefined,
    }));
  }

  async previewTableByCid(
    cid: string,
    engine: EngineType,
    catalog: string,
    schema: string,
    table: string,
    limit = 50,
  ): Promise<QueryResult> {
    const res = await wsRequest<QueryResult>(
      'GET',
      `/ws/api/v1/catalogs/${enc(cid)}/preview?engine=${enc(engine)}&catalog=${enc(catalog)}&schema=${enc(schema)}&table=${enc(table)}&limit=${limit}`,
    );
    return res;
  }

  downloadUrl(executionId: string, format: 'csv' | 'json' | 'tsv'): string {
    return `/ws/api/v1/statements/${enc(executionId)}/download?format=${enc(format)}`;
  }

  async getCatalogs(_tenantId: string): Promise<CatalogMeta[]> {
    const dsList = this.cachedDatasources.length > 0 ? this.cachedDatasources : await this.listDatasources();
    return dsList.map((ds) => {
      const schemaNames = this.cachedSchemas.get(`${ds.cid}:${ds.catalog}`) ?? [];
      return {
        name: ds.catalog,
        cid: ds.cid,
        engine: ds.engine,
        dialect: ds.dialect,
        comment: `${ds.name}（cid=${ds.cid} · ${ds.engine}）`,
        owner: 'uqp',
        schemas: schemaNames.map((s) => ({
          catalog: ds.catalog,
          name: s,
          owner: 'uqp',
          tables: [],
        })),
      };
    });
  }

  async getCatalogTree(_tenantId: string): Promise<CatalogTreeNode[]> {
    const dsList = await this.listDatasources();
    return [
      {
        id: 'root/organization',
        label: '本租户可用数据源',
        kind: 'root',
        path: 'organization',
        children: dsList.map((ds) => ({
          id: `ds/${ds.cid}/${ds.catalog}`,
          label: `${ds.name} (${ds.catalog}) [${ds.engine}]`,
          kind: 'catalog' as const,
          path: ds.catalog,
          meta: { catalog: ds.catalog },
          children: [],
        })),
      },
    ];
  }

  async findTable(_tenantId: string, catalog: string, schema: string, table: string): Promise<TableMeta | null> {
    const dsList = this.cachedDatasources.length > 0 ? this.cachedDatasources : await this.listDatasources();
    const ds = dsList.find((d) => d.catalog === catalog);
    if (!ds) return null;
    const cols = await this.listColumns(ds.cid, ds.engine, ds.catalog, schema, table);
    return {
      catalog,
      schema,
      name: table,
      kind: 'table',
      owner: ds.name,
      columns: cols,
      rowCount: 0,
      format: (ds.engine.toLowerCase() as TableMeta['format']) || 'hive',
      createdAt: '',
      updatedAt: '',
      tags: { cid: ds.cid, engine: ds.engine },
    };
  }

  async previewTable(
    _tenantId: string,
    catalog: string,
    schema: string,
    table: string,
    limit = 50,
  ): Promise<QueryResult | null> {
    const dsList = this.cachedDatasources.length > 0 ? this.cachedDatasources : await this.listDatasources();
    const ds = dsList.find((d) => d.catalog === catalog);
    if (!ds) return null;
    return this.previewTableByCid(ds.cid, ds.engine, ds.catalog, schema, table, limit);
  }

  async searchCatalog(_tenantId: string, query: string, limit = 50): Promise<CatalogSearchHit[]> {
    const q = query.trim().toLowerCase();
    if (!q) return [];
    const dsList = this.cachedDatasources.length > 0 ? this.cachedDatasources : await this.listDatasources();
    return dsList
      .filter((d) => d.name.toLowerCase().includes(q) || d.catalog.toLowerCase().includes(q) || d.cid.includes(q))
      .slice(0, limit)
      .map((d) => ({
        kind: 'catalog' as const,
        name: `${d.name} (${d.catalog})`,
        path: d.catalog,
        catalog: d.catalog,
      }));
  }

  async completeSql(
    sql: string,
    cursorOffset: number,
    context: { tenantId: string; defaultCatalog: string; defaultSchema: string },
  ): Promise<CompletionItem[]> {
    const prefix = sql.slice(0, cursorOffset).match(/[A-Za-z0-9_]*$/)?.[0]?.toLowerCase() ?? '';
    const out: CompletionItem[] = [];
    for (const kw of SQL_KEYWORDS) {
      if (!prefix || kw.toLowerCase().startsWith(prefix)) {
        out.push({ label: kw, kind: 'keyword', detail: 'SQL 关键字', insertText: kw, sortText: `1-${kw}` });
      }
    }
    for (const ds of this.cachedDatasources) {
      if (!prefix || ds.catalog.toLowerCase().includes(prefix)) {
        out.push({
          label: ds.catalog,
          kind: 'catalog',
          detail: `${ds.engine} · cid=${ds.cid}`,
          insertText: ds.catalog,
          sortText: `0-${ds.catalog}`,
        });
      }
    }
    const schemas = this.cachedSchemas.get(`${this.cachedDatasources.find((d) => d.catalog === context.defaultCatalog)?.cid ?? ''}:${context.defaultCatalog}`) ?? [];
    for (const sch of schemas) {
      if (!prefix || sch.toLowerCase().includes(prefix)) {
        out.push({
          label: sch,
          kind: 'schema',
          detail: context.defaultCatalog,
          insertText: sch,
          sortText: `0-${sch}`,
        });
      }
    }
    return out;
  }

  async executeQuery(request: RunQueryRequest): Promise<RunOutcome> {
    if (request.engine !== undefined && request.engine !== 'TRINO') {
      throw new Error('SQL 编辑器仅通过 Trino 执行，请重新选择 Trino 数据源。');
    }
    const payload: Record<string, unknown> = {
      sql: request.sql,
      cid: request.cid,
      engine: 'TRINO',
      catalog: request.defaultCatalog ?? '',
      schema: request.defaultSchema ?? '',
      queryId: request.queryId ?? null,
      queryName: request.queryName ?? '',
      readOnly: Boolean(request.readOnly),
      limit: request.limit ?? 1000,
    };
    if (request.parameters && Object.keys(request.parameters).length > 0) {
      const usedParams = new Set(savedQueryParameters(request.sql));
      if (usedParams.size > 0) {
        const stringParams: Record<string, string> = {};
        for (const [k, v] of Object.entries(request.parameters)) {
          if (usedParams.has(k) && v !== null && v !== undefined && String(v) !== '') {
            stringParams[k] = String(v);
          }
        }
        if (Object.keys(stringParams).length > 0) {
          payload.parameters = stringParams;
        }
      }
    }
    const submitted = await wsRequest<Record<string, unknown>>('POST', '/ws/api/v1/statements', payload);
    return this.awaitStatement(submitted, request.signal, request.sql);
  }

  // 已保存查询由服务端按权限取回 SQL 和数据源，前端只提交查询编号和参数值。
  async runSavedQuery(
    query: Pick<SavedQuery, 'id' | 'engine'>,
    parameters: Record<string, string>,
    signal?: AbortSignal,
  ): Promise<RunOutcome> {
    if (!isTrinoQuery(query)) throw new Error('只读运行仅支持 Trino 查询。');
    const submitted = await wsRequest<Record<string, unknown>>('POST', `/ws/api/v1/queries/${enc(query.id)}/run`, {
      limit: 1000,
      parameters,
    });
    return this.awaitStatement(submitted, signal);
  }

  private async awaitStatement(
    submitted: Record<string, unknown>,
    signal?: AbortSignal,
    statementText = '',
  ): Promise<RunOutcome> {
    const execId = String(submitted.id ?? '');
    if (!execId) {
      throw new Error('服务端未返回有效的查询执行编号');
    }

    const onAbort = () => {
      void wsRequest('DELETE', `/ws/api/v1/statements/${enc(execId)}`).catch(() => undefined);
    };
    signal?.addEventListener('abort', onAbort, { once: true });

    try {
      let current = submitted;
      while (current.status === 'RUNNING') {
        if (signal?.aborted) {
          await wsRequest('DELETE', `/ws/api/v1/statements/${enc(execId)}`).catch(() => undefined);
          return {
            results: [],
            error: { code: 'CANCELLED', message: '查询已被用户取消并释放网关并发占位。', statementIndex: 0, line: 0, column: 0 },
          };
        }
        await new Promise((resolve) => globalThis.setTimeout(resolve, 250));
        current = await wsRequest<Record<string, unknown>>('GET', `/ws/api/v1/statements/${enc(execId)}`);
      }

      if (current.status === 'CANCELLED') {
        return {
          results: [],
          error: { code: 'CANCELLED', message: '查询已被用户取消并释放网关并发占位。', statementIndex: 0, line: 0, column: 0 },
        };
      }
      if (current.status === 'FAILED' && current.error && typeof current.error === 'object') {
        const err = current.error as Record<string, unknown>;
        const queryError: QueryError = {
          code: String(err.code ?? 'EXECUTION_ERROR'),
          message: String(err.message ?? '查询执行失败'),
          statementIndex: 0,
          line: Number(err.line ?? 0),
          column: Number(err.column ?? 0),
          retryAfterSeconds: typeof err.retryAfterSeconds === 'number' ? err.retryAfterSeconds : undefined,
          resetAt: typeof err.resetAt === 'string' ? err.resetAt : undefined,
          endpointUrl: typeof err.endpointUrl === 'string' ? err.endpointUrl : undefined,
          deniedTables: Array.isArray(err.deniedTables) ? (err.deniedTables as string[]) : undefined,
          httpStatus: typeof err.httpStatus === 'number' ? err.httpStatus : undefined,
        };
        return { results: [], error: queryError };
      }

      const rawCols = Array.isArray(current.columns) ? (current.columns as Array<{ name: string; type: string }>) : [];
      const rawRows = Array.isArray(current.rows) ? (current.rows as unknown[][]) : [];
      const result: QueryResult = {
        columns: rawCols.map((c) => ({ name: c.name, type: (c.type as ColumnType) || 'string' })),
        rows: rawRows,
        rowCount: Number(current.rowCount ?? rawRows.length),
        truncated: Boolean(current.truncated),
        durationMs: Number(current.durationMs ?? 0),
        statementIndex: 0,
        statementText,
        executionId: execId,
      };
      return { results: [result] };
    } finally {
      signal?.removeEventListener('abort', onAbort);
    }
  }

  async getQuotaSummary(_tenantId: string): Promise<QuotaSummary> {
    const raw = await wsRequest<Record<string, unknown>>('GET', '/ws/api/v1/quota');
    const live = (raw.liveUsage as Record<string, unknown> | undefined) ?? {};
    const trinoConc = Number(live.trinoGroupConcurrency ?? live.trinoConcurrency ?? live.concurrency ?? 0);
    const sparkConc = Number(live.sparkConcurrency ?? 0);
    return {
      tenantId: String(raw.tenantId ?? _tenantId),
      tenantName: String(raw.tenantName ?? _tenantId),
      dedicatedGateway: Boolean(raw.dedicatedGateway),
      dedicatedEndpoint: typeof raw.dedicatedEndpoint === 'string' ? raw.dedicatedEndpoint : null,
      resourceGroup: typeof raw.resourceGroup === 'string' ? raw.resourceGroup : null,
      trinoQuota: Number(raw.trinoQuota ?? 0),
      sparkQuota: Number(raw.sparkQuota ?? 0),
      trinoCpu1dUsedSec: Math.round(Number(live.cpu1dMs ?? 0) / 1000),
      trinoCpu1dLimitSec: Number(raw.cpu1dLimitSec ?? 0),
      trinoCpu7dUsedSec: Math.round(Number(live.cpu7dMs ?? 0) / 1000),
      trinoCpu7dLimitSec: Number(raw.cpu7dLimitSec ?? 0),
      sparkUsedSec: Math.round(Number(live.spark1dMs ?? 0) / 1000),
      sparkLimitSec: Number(raw.spark1dLimitSec ?? 0),
      activeConcurrency: trinoConc + sparkConc,
      concurrencyLimit: Number(raw.trinoMaxConcurrency ?? raw.maxConcurrency ?? raw.trinoQuota ?? 0),
      liveUsageAvailable: Boolean(raw.liveUsageAvailable),
      liveUsage: live,
    };
  }

  /* ---- Persistent PG CRUD ---- */
  async listFolders(): Promise<FolderRow[]> {
    const res = await wsRequest<{ folders?: FolderRow[] }>('GET', '/ws/api/v1/folders');
    if (!Array.isArray(res.folders)) throw new Error('服务端未返回有效的文件夹列表');
    return res.folders;
  }
  async createFolder(parentId: string | null, name: string): Promise<FolderRow> {
    return wsRequest<FolderRow>('POST', '/ws/api/v1/folders', { parentId, name });
  }
  async updateFolder(id: string, patch: { name?: string; parentId?: string | null }): Promise<void> {
    await wsRequest('PUT', `/ws/api/v1/folders/${enc(id)}`, patch);
  }
  async deleteFolder(id: string): Promise<void> {
    await wsRequest('DELETE', `/ws/api/v1/folders/${enc(id)}`);
  }

  async listQueries(): Promise<SavedQuery[]> {
    const res = await wsRequest<{ queries?: SavedQuery[] }>('GET', '/ws/api/v1/queries');
    if (!Array.isArray(res.queries)) throw new Error('服务端未返回有效的查询列表');
    return res.queries;
  }
  async createQuery(input: Record<string, unknown>): Promise<SavedQuery> {
    return wsRequest<SavedQuery>('POST', '/ws/api/v1/queries', input);
  }
  async updateQuery(id: string, patch: Record<string, unknown>): Promise<SavedQuery> {
    return wsRequest<SavedQuery>('PUT', `/ws/api/v1/queries/${enc(id)}`, patch);
  }
  async deleteQuery(id: string): Promise<void> {
    await wsRequest('DELETE', `/ws/api/v1/queries/${enc(id)}`);
  }

  async listComments(queryId: string): Promise<Comment[]> {
    const res = await wsRequest<{ comments?: Comment[] }>('GET', `/ws/api/v1/queries/${enc(queryId)}/comments`);
    return res.comments ?? [];
  }
  async addComment(queryId: string, body: string): Promise<Comment> {
    return wsRequest<Comment>('POST', `/ws/api/v1/queries/${enc(queryId)}/comments`, { body });
  }
  async toggleCommentResolved(queryId: string, commentId: string): Promise<void> {
    await wsRequest('PUT', `/ws/api/v1/queries/${enc(queryId)}/comments/${enc(commentId)}/resolve`);
  }
  async deleteComment(queryId: string, commentId: string): Promise<void> {
    await wsRequest('DELETE', `/ws/api/v1/queries/${enc(queryId)}/comments/${enc(commentId)}`);
  }

  async listQueryAcl(queryId: string): Promise<AclEntry[]> {
    const res = await wsRequest<{ entries?: AclEntry[] }>('GET', `/ws/api/v1/queries/${enc(queryId)}/acl`);
    // Saving replaces the entire ACL. Only an explicit empty list means that nobody has been granted access.
    if (!Array.isArray(res.entries) || res.entries.some((entry) =>
      !entry || !['USER', 'TENANT'].includes(entry.granteeKind)
      || typeof entry.granteeId !== 'string' || !entry.granteeId.trim()
      || !['VIEW', 'EDIT'].includes(entry.permission))) {
      throw new Error('无法核对查询共享权限，请重新加载');
    }
    return res.entries;
  }
  async replaceQueryAcl(queryId: string, entries: AclEntry[]): Promise<AclEntry[]> {
    const res = await wsRequest<{ entries?: AclEntry[] }>('PUT', `/ws/api/v1/queries/${enc(queryId)}/acl`, { entries });
    return res.entries ?? [];
  }

  async toggleFavorite(kind: 'query' | 'table', targetId: string): Promise<boolean> {
    const res = await wsRequest<{ favorite?: boolean }>('POST', '/ws/api/v1/favorites/toggle', { kind, targetId });
    return Boolean(res.favorite);
  }
  async listFavoriteTables(): Promise<string[]> {
    const res = await wsRequest<{ tables?: string[] }>('GET', '/ws/api/v1/favorites/tables');
    return res.tables ?? [];
  }
  async listRecents(): Promise<RecentItem[]> {
    const res = await wsRequest<{ recents?: RecentItem[] }>('GET', '/ws/api/v1/recents');
    return res.recents ?? [];
  }
  async recordRecent(item: { kind: string; refId: string; name: string; path: string }): Promise<void> {
    await wsRequest('POST', '/ws/api/v1/recents', item);
  }
  async listHistory(limit = 150): Promise<HistoryEntry[]> {
    const res = await wsRequest<{ history?: HistoryEntry[] }>('GET', `/ws/api/v1/history?limit=${limit}`);
    return res.history ?? [];
  }
  async deleteHistory(id: string): Promise<void> {
    await wsRequest('DELETE', `/ws/api/v1/history/${enc(id)}`);
  }
}

export const httpWorkspaceBackend = new HttpWorkspaceBackend();
