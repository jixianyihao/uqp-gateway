import React, { useEffect, useState } from 'react';
import { catalogApi, type TableInsightsPayload } from '../../api/lakehouse/catalog';
import { Alert, Button, EmptyState, Spinner, Tag } from '../../components';
import { formatDateTime, formatDuration } from '../../lib/format';
import { useAppStore } from '../../store/appStore';
import { safeErrMsg } from '../lakehouse/shared';

interface Props {
  cid: string;
  catalog: string;
  schema: string;
  table: string;
  isHttp: boolean;
  onSelectTable: (fqn: string) => void;
  onOpenSql: (sql: string, title: string) => void;
}

export const TableInsightsTab: React.FC<Props> = ({
  cid,
  catalog,
  schema,
  table,
  isHttp,
  onSelectTable,
  onOpenSql,
}) => {
  const navigate = useAppStore((s) => s.navigate);
  const [data, setData] = useState<TableInsightsPayload | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    if (!isHttp) {
      const today = new Date();
      const dailyUsage = Array.from({ length: 30 }, (_, i) => {
        const d = new Date(today.getTime() - (29 - i) * 86400000);
        return { date: d.toISOString().slice(0, 10), count: i % 5 === 0 ? 3 : i % 3 === 0 ? 1 : 0 };
      });
      setData({
        cid,
        fqn: `${catalog}.${schema}.${table}`,
        totalQueries30d: 14,
        dailyUsage,
        frequentUsers: [{ account: 'demo_analyst', queryCount: 9, lastRunAt: today.toISOString() }],
        frequentDashboards: [],
        frequentNotebooks: [],
        frequentJoinedTables: [],
        frequentQueries: [],
      });
      return;
    }
    let cancelled = false;
    setLoading(true);
    setError(null);
    void catalogApi
      .tableInsights(cid, catalog, schema, table)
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
  }, [cid, catalog, schema, table, isHttp]);

  if (loading) {
    return (
      <div style={{ padding: 40, textAlign: 'center' }}>
        <Spinner size={22} label="正在聚合近 30 天表访问热度与高频查询…" />
      </div>
    );
  }
  if (error) {
    return <Alert tone="error" title="加载表洞察失败">{error}</Alert>;
  }
  if (!data) {
    return <EmptyState icon="chart-bar" title="暂无表洞察数据" />;
  }

  const maxCount = Math.max(1, ...data.dailyUsage.map((d) => d.count));

  return (
    <div className="db-form-stack" style={{ gap: 18 }}>
      <div className="lh-card" style={{ padding: 14 }}>
        <div className="row" style={{ justifyContent: 'space-between', marginBottom: 10 }}>
          <strong style={{ fontSize: 13 }}>近 30 天表查询访问趋势</strong>
          <Tag tone="accent">累计 {data.totalQueries30d} 次查询</Tag>
        </div>
        <svg width="100%" height={116} viewBox="0 0 600 116" preserveAspectRatio="none">
          {data.dailyUsage.map((pt, idx) => {
            const h = pt.count > 0 ? Math.max(8, Math.round((pt.count / maxCount) * 86)) : 2;
            const x = idx * 20 + 3;
            const y = 96 - h;
            return (
              <g key={pt.date}>
                <title>{`${pt.date}：${pt.count} 次查询`}</title>
                <rect x={x} y={y} width={14} height={h} rx={2} fill={pt.count > 0 ? '#2272b4' : '#e2e8f0'} />
              </g>
            );
          })}
          <line x1={0} y1={98} x2={600} y2={98} stroke="var(--db-border-base)" strokeWidth={1} />
          <text x={4} y={112} fontSize={10} fill="#64748b">{data.dailyUsage[0]?.date ?? ''}</text>
          <text x={530} y={112} fontSize={10} fill="#64748b">{data.dailyUsage[data.dailyUsage.length - 1]?.date ?? ''}</text>
        </svg>
      </div>

      <div className="db-cat-insights-grid">
        <div className="lh-card" style={{ padding: 14 }}>
          <div className="db-page__section-title" style={{ marginTop: 0 }}>高频访问用户（30 天）</div>
          {data.frequentUsers.length === 0 ? (
            <div className="db-explorer__hint">近 30 天暂无用户查询记录</div>
          ) : (
            <div className="db-form-stack" style={{ gap: 8 }}>
              {data.frequentUsers.map((u) => (
                <div key={u.account} className="row" style={{ justifyContent: 'space-between', fontSize: 12.5 }}>
                  <strong>{u.account}</strong>
                  <Tag tone="neutral">{u.queryCount} 次</Tag>
                </div>
              ))}
            </div>
          )}
        </div>

        <div className="lh-card" style={{ padding: 14 }}>
          <div className="db-page__section-title" style={{ marginTop: 0 }}>关联仪表板</div>
          {data.frequentDashboards.length === 0 ? (
            <div className="db-explorer__hint">暂无引用该表的可见仪表板</div>
          ) : (
            <div className="db-form-stack" style={{ gap: 8 }}>
              {data.frequentDashboards.map((d) => (
                <button
                  key={d.id}
                  type="button"
                  className="db-namecell__link"
                  style={{ textAlign: 'left', fontSize: 12.5 }}
                  onClick={() => navigate('dashboards', { id: d.id })}
                >
                  {d.name} <span className="muted">· {d.owner}</span>
                </button>
              ))}
            </div>
          )}
        </div>

        <div className="lh-card" style={{ padding: 14 }}>
          <div className="db-page__section-title" style={{ marginTop: 0 }}>关联笔记本</div>
          {data.frequentNotebooks.length === 0 ? (
            <div className="db-explorer__hint">暂无引用该表的可见笔记本</div>
          ) : (
            <div className="db-form-stack" style={{ gap: 8 }}>
              {data.frequentNotebooks.map((n) => (
                <button
                  key={n.id}
                  type="button"
                  className="db-namecell__link"
                  style={{ textAlign: 'left', fontSize: 12.5 }}
                  onClick={() => navigate('notebooks', { id: n.id })}
                >
                  {n.name} <span className="muted">· {n.owner}</span>
                </button>
              ))}
            </div>
          )}
        </div>

        <div className="lh-card" style={{ padding: 14 }}>
          <div className="db-page__section-title" style={{ marginTop: 0 }}>常联合查询表（JOIN）</div>
          {data.frequentJoinedTables.length === 0 ? (
            <div className="db-explorer__hint">近 30 天未发现多表 JOIN 关联</div>
          ) : (
            <div className="db-form-stack" style={{ gap: 8 }}>
              {data.frequentJoinedTables.map((t) => (
                <div key={t.tableFqn} className="row" style={{ justifyContent: 'space-between', fontSize: 12.5 }}>
                  <button type="button" className="db-namecell__link" onClick={() => onSelectTable(t.tableFqn)}>
                    {t.name}
                  </button>
                  <Tag tone="teal">{t.joinCount} 次</Tag>
                </div>
              ))}
            </div>
          )}
        </div>
      </div>

      <section>
        <div className="db-page__section-title">高频查询（近 30 天）</div>
        {data.frequentQueries.length === 0 ? (
          <EmptyState icon="terminal" title="暂无高频查询" description="成员在 SQL 编辑器运行涉及该表的查询后将自动汇聚于此。" compact />
        ) : (
          <div className="db-page__tablewrap">
            <table className="db-table">
              <thead>
                <tr>
                  <th>查询名称 / SQL 预览</th>
                  <th>执行次数</th>
                  <th>平均耗时</th>
                  <th>最近执行人</th>
                  <th>最近执行时间</th>
                  <th style={{ textAlign: 'right' }}>操作</th>
                </tr>
              </thead>
              <tbody>
                {data.frequentQueries.map((q, idx) => (
                  <tr key={q.queryId || `q-${idx}`}>
                    <td style={{ maxWidth: 420 }}>
                      <strong>{q.name}</strong>
                      <div className="db-muted" style={{ fontFamily: 'var(--db-mono)', fontSize: 11.5, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>
                        {q.sql.replace(/\s+/g, ' ').slice(0, 120)}
                      </div>
                    </td>
                    <td><Tag tone="accent">{q.runCount} 次</Tag></td>
                    <td className="db-nowrap">{formatDuration(q.avgDurationMs)}</td>
                    <td>{q.lastAccount || '—'}</td>
                    <td className="db-nowrap">{q.lastRunAt ? formatDateTime(q.lastRunAt) : '—'}</td>
                    <td style={{ textAlign: 'right' }}>
                      <Button size="small" variant="ghost" icon="terminal" onClick={() => onOpenSql(q.sql, q.name)}>
                        打开查询
                      </Button>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </section>
    </div>
  );
};
