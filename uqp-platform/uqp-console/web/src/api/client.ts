import { sentence, toast, useAppStore, type SessionInfo } from '../store/appStore';

export class ApiError extends Error {
  status: number;
  code: string;
  field: string | null;
  data: Record<string, unknown> | null;
  handled: boolean;

  constructor(
    status: number,
    code: string,
    message: string,
    field?: string | null,
    data?: Record<string, unknown> | null,
  ) {
    super(message);
    this.name = 'ApiError';
    this.status = status;
    this.code = code;
    this.field = field || null;
    this.data = data || null;
    this.handled = false;
  }
}

export const CODE_MESSAGES: Record<string, string> = {
  BAD_REQUEST: '填写的内容有误，请检查后重试。',
  VALIDATION_FAILED: '部分字段填写有误，请按提示修改。',
  LOGIN_REQUIRED: '登录已过期，请重新登录。',
  BAD_TOKEN: '该 Token 无效或已过期，请到统一登录重新获取。',
  NOT_ADMIN: '当前账号不是控制台管理员，请联系平台管理员授权或更换账号登录。',
  PLATFORM_ADMIN_ONLY: '仅平台管理员可执行此操作。',
  NOT_YOUR_TENANT: '该资源属于其他租户，当前账号无权操作。',
  NAME_TAKEN: '该名称已存在（全平台唯一），请更换。',
  ALREADY_EXISTS: '记录已存在，无需重复添加。',
  MEMBER_TAKEN: '该部门或人员已归属其他租户。',
  NO_DEFAULT_GROUP: '该租户尚未配置默认资源组，请先创建。',
  DEFAULT_GROUP: '默认资源组不可删除或迁移。',
  STANDARD_ONLY: '租户管理员仅可签发普通 Token。',
  ENVIRONMENT_TAKEN: '该环境标识（environment）已被其他 Trino Engine 占用。',
  ENVIRONMENT_CHANGED: '新地址对应另一个 Trino Engine，请作为新实例添加。',
  TRINO_UNREACHABLE: '无法连接该 Trino Engine，请检查地址后重试。',
  BACKSTOP_NOT_APPLIED: '保护上限已保存，但尚未写入 Trino Engine，请稍后点击“重新写入”。',
  BACKSTOP_INVALID: '保护上限配置无效，未能保存。',
  BACKSTOP_BUSY: '该 Trino Engine 的保护上限正在保存中，请稍后再试。',
  NOT_RESTORABLE: '该条变更记录不支持回滚。',
  PROTECTED: '控制台内置账号不可停用，也不可修改负载类型。',
  NOT_FOUND: '目标记录不存在或已被删除，请刷新后重试。',
  IN_USE: '当前仍在使用中，不可删除。',
  ALREADY_REVIEWED: '该审批申请已处理，不能重复操作。',
  POOL_DATASOURCE_DENIED: '该数据源未授权给目标租户，请检查数据源的授权范围。',
  PRIORITY_TAKEN: '该优先级已被另一条规则占用，请更换数字。',
  ACCOUNT_DISABLED: '该服务账号已停用，请先启用后再签发 Token。',
  CONFLICT: '与现有配置冲突，请刷新后重试。',
  GATEWAY_ERROR: '网关响应异常，请稍后重试。',
  INTERNAL_ERROR: '控制台服务异常，请稍后重试。',
  FORBIDDEN: '没有权限执行此操作。',
  NETWORK: '无法连接控制台，请检查网络后重试。',
  TIMEOUT: '控制台响应超时，请稍后重试。',
};

const GATEWAY_MESSAGES: Record<string, string> = {
  USAGE_UNAVAILABLE: '用量数据暂不可用，请稍后再试。',
  SOURCE_NOT_ALLOWED: '查询网关拒绝了控制台来源网段，请在“系统运维 → 入口允许网段”中添加控制台网段。',
  ADMIN_ONLY: '网关仅允许控制台内置服务账号执行该操作。',
  REVOKED: '控制台内置服务账号已被停用或吊销，请在“账号管理”中检查 svc_uqp_console。',
  TOKEN_EXPIRED: '网关校验控制台签名已过期，请检查控制台服务器时间。',
  MISSING_TOKEN: '网关未收到控制台签名，请检查控制台签名配置。',
};

function codeForStatus(status: number): string {
  if (status === 401) return 'LOGIN_REQUIRED';
  if (status === 403) return 'FORBIDDEN';
  if (status === 404) return 'NOT_FOUND';
  if (status === 409) return 'CONFLICT';
  if (status === 502) return 'GATEWAY_ERROR';
  if (status >= 500) return 'INTERNAL_ERROR';
  return 'BAD_REQUEST';
}

function messageFor(path: string, status: number, code: string, data: Record<string, unknown> | null): string {
  if (GATEWAY_MESSAGES[code]) return GATEWAY_MESSAGES[code];
  if (code === 'BAD_TOKEN' && path !== '/api/v1/session') {
    return '网关不认控制台的签名，请检查控制台的签名密钥和网关上的公钥是否一致。';
  }
  const msg = data && typeof data.message === 'string' ? data.message.trim() : '';
  return msg || CODE_MESSAGES[code] || CODE_MESSAGES[codeForStatus(status)];
}

const CANCEL_UNKNOWN = '终止结果未确认。请在“全部租户”下查看操作记录，核对 Trino 查询状态和并发占位后再决定是否重新提交。';

export async function request<T = Record<string, unknown>>(
  method: 'GET' | 'POST' | 'PUT' | 'DELETE',
  path: string,
  body?: unknown,
  opts: { auth?: boolean; timeout?: number } = {},
): Promise<T> {
  const { auth = true, timeout = 30000 } = opts;
  const cancelQuery = method === 'POST' && path === '/api/v1/queries/cancel';
  const account = useAppStore.getState().account;
  const headers: Record<string, string> = { Accept: 'application/json', 'X-Requested-With': 'UQP-Console' };
  const init: RequestInit = { method, headers, credentials: 'same-origin', cache: 'no-store' };
  if (body !== undefined) {
    headers['Content-Type'] = 'application/json';
    init.body = JSON.stringify(body);
  }
  const ctrl = new AbortController();
  const timer = setTimeout(() => ctrl.abort(), timeout);
  init.signal = ctrl.signal;
  let res: Response;
  let text = '';
  try {
    res = await fetch(path, init);
    text = await res.text();
  } catch (e) {
    const code = e instanceof Error && e.name === 'AbortError' ? 'TIMEOUT' : 'NETWORK';
    if (cancelQuery) throw new ApiError(0, code, CANCEL_UNKNOWN);
    if (method === 'POST' && (path === '/api/v1/usage/reset' || path === '/api/v1/slots/release')) {
      throw new ApiError(0, code, '操作结果未确认，请查看操作记录并核对当前用量或并发状态后再决定是否重新提交。');
    }
    throw new ApiError(0, code, CODE_MESSAGES[code]);
  } finally {
    clearTimeout(timer);
  }
  let data: Record<string, unknown> | null = null;
  if (text) {
    try {
      data = JSON.parse(text) as Record<string, unknown>;
    } catch {
      data = null;
    }
  }
  if (cancelQuery && ((res.ok && data?.backendCanceled !== true) || (res.status >= 500 && !data?.code))) {
    throw new ApiError(res.status, 'CANCEL_UNCONFIRMED', CANCEL_UNKNOWN, null, data);
  }
  if (res.ok) return (data ?? {}) as T;

  const code = (data && typeof data.code === 'string' && data.code) || codeForStatus(res.status);
  const field = data && typeof data.field === 'string' ? data.field : null;
  const err = new ApiError(res.status, code, messageFor(path, res.status, code, data), field, data);
  const st = useAppStore.getState();
  if (auth && account && st.account === account && st.authStatus === 'ready') {
    if (res.status === 401 && (code === 'LOGIN_REQUIRED' || !(data && data.code))) {
      err.handled = true;
      st.showLogin(CODE_MESSAGES.LOGIN_REQUIRED);
    } else if (res.status === 403 && code === 'NOT_ADMIN') {
      err.handled = true;
      st.showNotAdmin();
    }
  }
  throw err;
}

export const api = {
  get: <T = any>(path: string): Promise<T> => request<T>('GET', path),
  post: <T = any>(path: string, body?: unknown): Promise<T> => request<T>('POST', path, body),
  put: <T = any>(path: string, body?: unknown): Promise<T> => request<T>('PUT', path, body),
  del: <T = any>(path: string): Promise<T> => request<T>('DELETE', path),
};

export function reportError(err: unknown, hints?: Record<string, string>): void {
  if (err && typeof err === 'object' && 'handled' in err && (err as ApiError).handled) return;
  let msg = (err instanceof Error && err.message) || '操作未完成，请重试。';
  if (!(err instanceof ApiError)) {
    console.error(err);
    msg = '操作未完成，请刷新页面后重试。';
  }
  const code = err instanceof ApiError ? err.code : '';
  const extra = hints && code && hints[code];
  toast(extra ? `${sentence(msg)}${extra}` : msg, { kind: 'error' });
}

export function loginErrorText(err: unknown): string {
  if (err instanceof ApiError) {
    if (err.code === 'NOT_ADMIN') return CODE_MESSAGES.NOT_ADMIN;
    if (err.code === 'BAD_TOKEN' || err.status === 401) return CODE_MESSAGES.BAD_TOKEN;
    return err.message;
  }
  return '登录失败，请稍后重试。';
}

export interface AuthConfig {
  oidcEnabled: boolean;
  allowTokenLogin: boolean;
}

export async function loadAuthConfig(): Promise<AuthConfig> {
  const config = await request<AuthConfig>('GET', '/api/v1/auth/config', undefined, { auth: false });
  if (typeof config.oidcEnabled !== 'boolean' || typeof config.allowTokenLogin !== 'boolean') {
    throw new ApiError(502, 'INVALID_AUTH_CONFIG', '无法读取控制台登录方式。');
  }
  return config;
}

export async function loadSession(token?: string): Promise<SessionInfo> {
  const session = token === undefined
    ? await request<SessionInfo>('GET', '/api/v1/session', undefined, { auth: false })
    : await request<SessionInfo>('POST', '/api/v1/session', { token }, { auth: false });
  if (!session.account || typeof session.account !== 'string') {
    throw new ApiError(502, 'INVALID_SESSION', '控制台返回的会话无效，请刷新重试。');
  }
  return session;
}

export async function refreshSession(): Promise<void> {
  const { account } = useAppStore.getState();
  if (!account) return;
  try {
    const s = await loadSession();
    const st = useAppStore.getState();
    if (st.authStatus === 'ready' && st.account === account && s.account === account) st.setSession(s);
  } catch {
    // 会话已失效时由下次受保护请求统一处理。
  }
}

export async function refreshPendingBadge(): Promise<void> {
  const { account } = useAppStore.getState();
  if (!account) return;
  try {
    const res = await request<{ approvals?: unknown[] }>('GET', '/api/v1/approvals?status=ACTIONABLE', undefined, {
      auth: false,
      timeout: 8000,
    });
    const list = Array.isArray(res?.approvals) ? res.approvals : [];
    const st = useAppStore.getState();
    if (st.authStatus === 'ready' && st.account === account) st.setPendingBadge(list.length);
  } catch {
    // 静默忽略
  }
}

export async function logout(): Promise<void> {
  try {
    await request('DELETE', '/api/v1/session', undefined, { auth: false });
  } catch (err) {
    reportError(err);
    return;
  }
  useAppStore.getState().showLogin('');
  toast('已退出');
}
