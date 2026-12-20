import { renderToStaticMarkup } from 'react-dom/server';
import { describe, expect, it, vi } from 'vitest';
import { TableHistoryTab } from './TableHistoryTab';
import { TableDetailsTab } from './TableDetailsTab';
import { TablePermissionsTab } from './TablePermissionsTab';

describe('Catalog Explorer table tabs', () => {
  it('renders History, Details, and Permissions tabs cleanly', () => {
    const histHtml = renderToStaticMarkup(
      <TableHistoryTab cid="10" engine="TRINO" catalog="samples" schema="tpch" table="customer" isHttp={false} onOpenSql={vi.fn()} />,
    );
    expect(histHtml).toContain('暂无历史记录');

    const detHtml = renderToStaticMarkup(
      <TableDetailsTab cid="10" engine="TRINO" catalog="samples" schema="tpch" table="customer" isHttp={false} onOpenSql={vi.fn()} />,
    );
    expect(detHtml).toContain('暂无表详情');

    const permHtml = renderToStaticMarkup(
      <TablePermissionsTab cid="10" engine="TRINO" catalog="samples" schema="tpch" table="customer" isHttp={false} />,
    );
    expect(permHtml).toContain('暂无权限信息');
  });
});
