import type { ReactNode } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { getWorkspaceBackend, setWorkspaceBackend } from '../api/backend';
import { httpWorkspaceBackend } from '../api/httpBackend';
import type { AclEntry } from '../api/WorkspaceBackend';
import { toast, type ModalProps } from '../components';
import * as store from '../store/appStore';
import { SEED_QUERIES } from '../store/seed';
import { Modals, QueryShareDialog } from './Modals';

const actions = vi.hoisted(() => new Map<string, () => void>());
vi.mock('../components', async (original) => ({
  ...await original<typeof import('../components')>(),
  Modal: ({ title, children, footer }: ModalProps) => <section>{title}{children}{footer}</section>,
  Button: ({ children, onClick, disabled }: { children?: ReactNode; onClick?: () => void; disabled?: boolean }) => {
    if (typeof children === 'string' && onClick && !disabled) actions.set(children, onClick);
    return <button type="button" disabled={disabled}>{children}</button>;
  },
}));

const backend = getWorkspaceBackend();
const query = { ...SEED_QUERIES[0], id: 'qry-1', name: '订单', owner: 'alice', tenantId: 'finance' };
const entries: AclEntry[] = [
  { granteeKind: 'TENANT', granteeId: 'finance', permission: 'VIEW' },
  { granteeKind: 'USER', granteeId: 'bob', permission: 'EDIT' },
];

beforeEach(() => {
  setWorkspaceBackend(httpWorkspaceBackend);
  vi.stubGlobal('window', { location: { origin: 'https://example.org', pathname: '/ws/' } });
});

afterEach(() => {
  actions.clear();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
  setWorkspaceBackend(backend);
});

describe('查询分享权限', () => {
  it('首次打开时等待服务器返回，不能用默认空授权覆盖旧成员', () => {
    const state = store.useAppStore.getState();
    const tab = { ...state.tabs[0], id: 'tab-1', queryId: query.id };
    vi.spyOn(store, 'useAppStore').mockImplementation((select) => select({
      ...state, tenantId: query.tenantId, userAccount: query.owner, tabs: [tab], queries: [query],
      modal: { type: 'share', tabId: tab.id },
    }));
    const html = renderToStaticMarkup(<Modals />);
    expect(html).toContain('正在加载共享权限');
    expect(html).not.toContain('协作者账号');
    expect(actions.has('保存并完成')).toBe(false);
  });

  it.each([{}, { entries: null }, { entries: 'invalid' }, { entries: [{}] },
    { entries: [{ ...entries[1], permission: 'UNKNOWN' }] }])('拒绝不完整的权限回执 %j', async (body) => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json(body)));
    await expect(httpWorkspaceBackend.listQueryAcl(query.id)).rejects.toThrow('无法核对查询共享权限');
  });

  it('读取失败时仍可复制链接，重试成功后保存会保留既有个人和租户授权', async () => {
    const fetch = vi.fn()
      .mockResolvedValueOnce(Response.json({}, { status: 503 }))
      .mockResolvedValueOnce(Response.json({ entries }))
      .mockResolvedValueOnce(Response.json({ entries }));
    vi.stubGlobal('fetch', fetch);
    vi.spyOn(toast, 'success').mockReturnValue('');
    const onClose = vi.fn();
    const retry = vi.fn();
    const render = (acl: AclEntry[] | 'failed') => renderToStaticMarkup(
      <QueryShareDialog query={query} tenantId={query.tenantId} acl={acl} retry={retry} onClose={onClose} />,
    );
    await expect(httpWorkspaceBackend.listQueryAcl(query.id)).rejects.toMatchObject({ status: 503 });
    expect(render('failed')).toContain('共享权限加载失败');
    expect([...actions.keys()]).toEqual(['复制链接', '取消', '重新加载']);
    actions.get('重新加载')!();
    expect(retry).toHaveBeenCalledOnce();
    const loaded = await httpWorkspaceBackend.listQueryAcl(query.id);
    expect(render(loaded)).toContain('bob');
    actions.get('保存并完成')!();
    await vi.waitFor(() => expect(onClose).toHaveBeenCalledOnce());
    expect(fetch.mock.calls.map(([, init]) => init.method)).toEqual(['GET', 'GET', 'PUT']);
    expect(JSON.parse(fetch.mock.calls[2][1].body)).toEqual({ entries });
  });

  it('明确返回空数组的私有查询仍可添加协作者', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json({ entries: [] })));
    const acl = await httpWorkspaceBackend.listQueryAcl(query.id);
    const html = renderToStaticMarkup(
      <QueryShareDialog query={query} tenantId={query.tenantId} acl={acl} retry={vi.fn()} onClose={vi.fn()} />,
    );
    expect(html).toContain('协作者账号');
    expect(actions.has('保存并完成')).toBe(true);
  });
});
