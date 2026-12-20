import React, { useEffect, useMemo, useState } from 'react';
import { catalogApi, type TablePermissionsPayload } from '../../api/lakehouse/catalog';
import { Alert, Button, EmptyState, SearchInput, Spinner, Tag, toast } from '../../components';
import { copyText } from '../../lib/format';
import { KpiStrip, safeErrMsg } from '../lakehouse/shared';

interface Props {
  cid: string;
  engine: string;
  catalog: string;
  schema: string;
  table: string;
  isHttp: boolean;
}

export const TablePermissionsTab: React.FC<Props> = ({ cid, engine, catalog, schema, table, isHttp }) => {
  const [data, setData] = useState<TablePermissionsPayload | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [search, setSearch] = useState('');
  const [onlyMatched, setOnlyMatched] = useState(false);

  useEffect(() => {
    if (!isHttp) {
      setData({
        cid,
        fqn: `${catalog}.${schema}.${table}`,
        permissionName: catalog,
        account: 'demo_user',
        canRead: true,
        canWrite: false,
        authzConfigured: true,
        userRoles: ['bi_analyst', 'sales_reader'],
        grants: [
          { principal: 'sales_reader', principalType: 'DATA_ROLE', privilege: 'SELECT (READ)', object: `${catalog}.${schema}.${table}`, matched: true },
          { principal: 'etl_writer', principalType: 'DATA_ROLE', privilege: 'MODIFY (WRITE)', object: `${catalog}.${schema}.${table}`, matched: false },
        ],
      });
      return;
    }
    let cancelled = false;
    setLoading(true);
    setError(null);
    void catalogApi
      .tablePermissions(cid, engine, catalog, schema, table)
      .then((res) => {
        if (!cancelled) setData(res);
      })
      .catch((err) => {
        if (!cancelled) setError(safeErrMsg(err));
      })
      .finally(() => {
        if (!cancelled) setLoading(false);
      });
    return () => {
      cancelled = true;
    };
  }, [cid, engine, catalog, schema, table, isHttp]);

  const filtered = useMemo(() => {
    const q = search.trim().toLowerCase();
    return (data?.grants ?? []).filter((g) => {
      if (onlyMatched && !g.matched) return false;
      if (!q) return true;
      return g.principal.toLowerCase().includes(q) || g.privilege.toLowerCase().includes(q);
    });
  }, [data, search, onlyMatched]);

  if (loading) {
    return (
      <div style={{ padding: 40, textAlign: 'center' }}>
        <Spinner size={22} label="正在向网关与企业权限中心实时核对表级授权…" />
      </div>
    );
  }
  if (error) {
    return <Alert tone="error" title="查询表级权限失败">{error}</Alert>;
  }
  if (!data) {
    return <EmptyState icon="shield" title="暂无权限信息" />;
  }

  const copyRequestTicket = async () => {
    const text = [
      `【UQP 表级权限申请单】`,
      `申请人账号：${data.account}`,
      `目标表：${data.fqn}`,
      `权限中心标识 (permissionName)：${data.permissionName}`,
      `Schema / Table：${schema} / ${table}`,
      `当前状态：读权=${data.canRead ? '已有' : '缺权'}，写权=${data.canWrite ? '已有' : '缺权'}`,
      `建议申请数据角色：${(data.grants.map((g) => `${g.principal}(${g.privilege})`).join('、')) || '请联系数据管理员核实'}`,
    ].join('\n');
    const ok = await copyText(text);
    if (ok) toast.success('已复制权限申请单摘要', '可直接粘贴提交至企业权限中心审批');
  };

  return (
    <div className="db-form-stack" style={{ gap: 16 }}>
      <KpiStrip
        items={[
          {
            label: '本人只读权限 (SELECT)',
            value: data.canRead ? '已授权' : '无权限',
            sub: data.canRead ? '允许查询与样例预览' : data.readReason || '需在企业权限中心申请读角色',
          },
          {
            label: '本人写入权限 (MODIFY)',
            value: data.canWrite ? '已授权' : '无权限',
            sub: data.canWrite ? '允许经审批执行 DDL / ETL 写表' : data.writeReason || '写权不隐含读权，须单独授写角色',
          },
          {
            label: '权限中心映射名',
            value: data.permissionName,
            sub: `本人已持有数据角色 ${data.userRoles.length} 个`,
          },
        ]}
      />

      {data.note ? <Alert tone="info" title="权限数据源说明">{data.note}</Alert> : null}

      <div className="row" style={{ justifyContent: 'space-between', flexWrap: 'wrap', gap: 8 }}>
        <div className="row gap-2" style={{ flexWrap: 'wrap' }}>
          <div style={{ width: 260 }}>
            <SearchInput value={search} onChange={setSearch} placeholder="按数据角色或权限类型筛选…" />
          </div>
          <label className="row gap-1" style={{ fontSize: 12.5, cursor: 'pointer' }}>
            <input type="checkbox" checked={onlyMatched} onChange={(e) => setOnlyMatched(e.target.checked)} />
            仅看本人命中的角色
          </label>
        </div>
        <Button size="small" variant="primary" icon="copy" onClick={() => void copyRequestTicket()}>
          复制权限申请单信息
        </Button>
      </div>

      {filtered.length === 0 ? (
        <EmptyState
          icon="shield"
          title="暂无可展示的角色授权列表"
          description="表级权限以企业权限中心（UQP_AUTHZ_URL）为唯一真相源；工作台仅只读呈现与引导申请，严禁绕过企业权限中心。"
          compact
        />
      ) : (
        <div className="db-page__tablewrap">
          <table className="db-table">
            <thead>
              <tr>
                <th>授权主体（数据角色）</th>
                <th>主体类型</th>
                <th>权限类型</th>
                <th>作用对象</th>
                <th>本人是否命中</th>
              </tr>
            </thead>
            <tbody>
              {filtered.map((g, idx) => (
                <tr key={`${g.principal}-${g.privilege}-${idx}`}>
                  <td><strong>{g.principal}</strong></td>
                  <td><Tag>{g.principalType}</Tag></td>
                  <td>
                    <Tag tone={g.privilege.includes('WRITE') ? 'warning' : 'teal'}>{g.privilege}</Tag>
                  </td>
                  <td><code>{g.object}</code></td>
                  <td>
                    {g.matched ? <Tag tone="success">已命中</Tag> : <Tag tone="neutral">未持有</Tag>}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </div>
  );
};
