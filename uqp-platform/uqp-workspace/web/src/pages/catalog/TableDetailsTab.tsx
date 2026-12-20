import React, { useEffect, useState } from 'react';
import { catalogApi, type TableDetailsPayload } from '../../api/lakehouse/catalog';
import { Alert, Button, EmptyState, KeyValueList, Spinner, Tag, toast } from '../../components';
import { Icon } from '../../icons/Icon';
import { copyText } from '../../lib/format';
import { safeErrMsg } from '../lakehouse/shared';

interface Props {
  cid: string;
  engine: string;
  catalog: string;
  schema: string;
  table: string;
  isHttp: boolean;
  onOpenSql: (sql: string, title: string) => void;
}

const GROUP_LABELS: Record<string, string> = {
  iceberg: 'Iceberg 湖仓属性',
  storage: '存储与格式属性',
  table: '表级扩展属性',
};

export const TableDetailsTab: React.FC<Props> = ({
  cid,
  engine,
  catalog,
  schema,
  table,
  isHttp,
  onOpenSql,
}) => {
  const [data, setData] = useState<TableDetailsPayload | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [collapsed, setCollapsed] = useState<Record<string, boolean>>({});

  useEffect(() => {
    if (!isHttp) {
      setData({
        cid,
        engine,
        catalog,
        schema,
        table,
        fqn: `${catalog}.${schema}.${table}`,
        tableType: 'MANAGED',
        format: 'PARQUET',
        iceberg: true,
        storageLocation: `s3://uqp-lakehouse/${catalog}/${schema}/${table}`,
        ddl: `CREATE TABLE ${catalog}.${schema}.${table} (...)\nWITH (\n  format = 'PARQUET'\n);`,
        permissionName: catalog,
        propertyGroups: {
          storage: { format: 'PARQUET', location: `s3://uqp-lakehouse/${catalog}/${schema}/${table}` },
          iceberg: { 'format-version': '2', 'write.format.default': 'parquet' },
        },
        properties: { format: 'PARQUET', 'format-version': '2' },
      });
      return;
    }
    let cancelled = false;
    setLoading(true);
    setError(null);
    void catalogApi
      .tableDetails(cid, engine, catalog, schema, table)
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

  if (loading) {
    return (
      <div style={{ padding: 40, textAlign: 'center' }}>
        <Spinner size={22} label="正在拉取表 DDL 与存储属性…" />
      </div>
    );
  }
  if (error) {
    return <Alert tone="error" title="无法读取表详情">{error}</Alert>;
  }
  if (!data) {
    return <EmptyState icon="info" title="暂无表详情" />;
  }

  const groups = Object.entries(data.propertyGroups ?? {});

  return (
    <div className="db-form-stack" style={{ gap: 20 }}>
      <section>
        <div className="db-page__section-title">关于此表（存储与治理标识）</div>
        <KeyValueList
          items={[
            { label: '完整表名', value: <code>{data.fqn}</code> },
            {
              label: '表类型',
              value: (
                <span className="row gap-1">
                  <Tag tone="accent">{data.tableType}</Tag>
                  {data.iceberg ? <Tag tone="teal">Apache Iceberg</Tag> : null}
                </span>
              ),
            },
            { label: '数据格式', value: data.format || '—' },
            { label: '存储位置 (Location)', value: data.storageLocation ? <code>{data.storageLocation}</code> : '由底层连接器托管' },
            { label: '权限中心映射名 (permissionName)', value: <code>{data.permissionName}</code> },
            { label: '数据源编号 (CID)', value: `${data.cid} · ${data.engine}` },
          ]}
        />
      </section>

      <section>
        <div className="db-page__section-title">表属性分组（Table Properties）</div>
        {groups.length === 0 ? (
          <div className="db-explorer__hint">底层引擎未返回额外 WITH / Iceberg 属性项。</div>
        ) : (
          groups.map(([group, pairs]) => {
            const isClosed = Boolean(collapsed[group]);
            const entries = Object.entries(pairs);
            return (
              <div key={group} className="db-cat-prop-group">
                <button
                  type="button"
                  className="db-cat-prop-group__head"
                  onClick={() => setCollapsed((m) => ({ ...m, [group]: !m[group] }))}
                >
                  <span className="row gap-1">
                    <Icon name={isClosed ? 'chevron-right' : 'chevron-down'} size={14} />
                    {GROUP_LABELS[group] ?? group}
                  </span>
                  <Tag tone="neutral">{entries.length} 项</Tag>
                </button>
                {!isClosed ? (
                  <table className="db-table" style={{ margin: 0 }}>
                    <tbody>
                      {entries.map(([k, v]) => (
                        <tr key={k}>
                          <td style={{ width: '36%', fontFamily: 'var(--db-mono)', fontSize: 12 }}>{k}</td>
                          <td style={{ fontFamily: 'var(--db-mono)', fontSize: 12, wordBreak: 'break-all' }}>{v || '—'}</td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                ) : null}
              </div>
            );
          })
        )}
      </section>

      <section>
        <div className="row" style={{ justifyContent: 'space-between', marginBottom: 8 }}>
          <div className="db-page__section-title" style={{ margin: 0 }}>建表语句（SHOW CREATE TABLE）</div>
          {data.ddl ? (
            <div className="row gap-2">
              <Button
                size="small"
                icon="copy"
                onClick={async () => {
                  const ok = await copyText(data.ddl);
                  if (ok) toast.success('已复制建表 DDL');
                }}
              >
                复制 DDL
              </Button>
              <Button size="small" variant="primary" icon="terminal" onClick={() => onOpenSql(data.ddl, `${table} DDL`)}>
                在 SQL 编辑器打开
              </Button>
            </div>
          ) : null}
        </div>
        {data.ddlError ? (
          <Alert tone="warning" title="未能获取建表语句">{data.ddlError}</Alert>
        ) : data.ddl ? (
          <pre className="db-sqlblock" style={{ margin: 0, overflowX: 'auto' }}><code>{data.ddl}</code></pre>
        ) : (
          <div className="db-explorer__hint">当前连接器未返回 DDL 文本。</div>
        )}
      </section>
    </div>
  );
};
