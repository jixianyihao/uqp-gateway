import { type MouseEvent } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api/client';
import { Btn } from '../components/Primitives';
import { confirmAction } from '../store/appStore';
import { ManageAccountSheet, updateServiceAccount } from './ServiceAccountsPage';

vi.mock('../api/client', () => ({ api: { get: vi.fn(), post: vi.fn(), put: vi.fn() } }));
vi.mock('../store/appStore', async (original) => ({
  ...(await original<typeof import('../store/appStore')>()),
  confirmAction: vi.fn(),
  toast: vi.fn(),
}));
vi.mock('../components/Primitives', async (original) => {
  const actual = await original<typeof import('../components/Primitives')>();
  return { ...actual, Btn: vi.fn(actual.Btn) };
});

const sheet = {
  id: 'test',
  close: vi.fn(),
  requestClose: vi.fn(),
  markDirty: vi.fn(),
  markClean: vi.fn(),
  setTitle: vi.fn(),
};
const reload = vi.fn();

function renderSheet(workload: string, status = 'ACTIVE', account = 'svc_old') {
  const acc = { account, tenant: 'dept_a', workload, status, ownerId: 'data-team' };
  return renderToStaticMarkup(<ManageAccountSheet acc={acc} firstTab="tokens" sheet={sheet} reload={reload} />);
}

beforeEach(() => vi.clearAllMocks());

it.each([
  ['svc_job', 'dept_a'],
  ['svc_uqp_console', 'public'],
])('编辑 %s 时提交打开面板时的租户归属', async (account, tenant) => {
  await updateServiceAccount({ account, tenant }, { ownerId: 'new-owner' });
  expect(api.put).toHaveBeenCalledExactlyOnceWith('/api/v1/service-accounts', {
    account,
    tenant,
    ownerId: 'new-owner',
  });
});

describe('历史服务账号', () => {
  it.each(['ACTIVE', 'DISABLED', 'INACTIVE'])('%s 保留账号与已有 Token 查看入口，不展示编辑表单和签发入口', (status) => {
    const html = renderSheet('SERVING', status);
    expect(html).toContain('data-team');
    expect(html).toContain('历史账号仅可查看和吊销已有 Token');
    expect(html).not.toContain('<form');
    expect(html).not.toContain('签发 Token');
    expect(html.includes('停用账号')).toBe(status === 'ACTIVE');
    expect(api.post).not.toHaveBeenCalled();
  });

  it.each([false, true])('停用必须确认，只提交当前账号及其归属和停用状态，确认结果 %s', async (confirmed) => {
    renderSheet('SERVING');
    const disable = vi.mocked(Btn).mock.calls.find(([props]) => props.children === '停用账号')?.[0];
    expect(disable?.onClick).toBeDefined();
    vi.mocked(confirmAction).mockResolvedValueOnce(confirmed);
    disable!.onClick!({} as MouseEvent<HTMLButtonElement>);
    expect(confirmAction).toHaveBeenCalledWith(expect.objectContaining({ danger: true, confirmText: '停用' }));
    expect(api.put).not.toHaveBeenCalled();
    if (confirmed) {
      await vi.waitFor(() => expect(reload).toHaveBeenCalledOnce());
      expect(api.put).toHaveBeenCalledExactlyOnceWith('/api/v1/service-accounts', {
        account: 'svc_old',
        tenant: 'dept_a',
        status: 'DISABLED',
      });
      expect(sheet.close).toHaveBeenCalledOnce();
    } else {
      await Promise.resolve();
      expect(api.put).not.toHaveBeenCalled();
      expect(reload).not.toHaveBeenCalled();
      expect(sheet.close).not.toHaveBeenCalled();
    }
    expect(api.post).not.toHaveBeenCalled();
  });

  it.each(['AGENT', 'ETL'])('保留 %s 服务账号编辑与签发能力', (workload) => {
    const html = renderSheet(workload);
    expect(html).toContain('<form');
    expect(html).toContain('>签发 Token<');
    expect(html).not.toContain('value="SERVING"');
    expect(html).not.toContain('停用账号');
  });

  it('内置控制台账号只允许修改责任信息', () => {
    const html = renderSheet('CONSOLE', 'ACTIVE', 'svc_uqp_console');
    expect(html).toContain('控制台自用，不能停用');
    expect(html).not.toContain('>签发 Token<');
    expect(html).not.toContain('停用账号');
  });
});
