import React, { useEffect, useMemo, useState } from 'react';
import { catalogApi, type TableHistoryEvent, type TableHistoryPayload } from '../../api/lakehouse/catalog';
import { Alert, Button, EmptyState, SearchInput, Select, Spinner, Tag } from '../../components';
import { Icon } from '../../icons/Icon';
import { formatDateTime } from '../../lib/format';
import { FilterChip, safeErrMsg } from '../lakehouse/shared';

interface Props {
  cid: string;
  engine: string;
  catalog: string;
  schema: string;
  table: string;
  isHttp: boolean;
  onOpenSql: (sql: string, title: string) => void;
}

const OP_TONES: Record<string, 'success' | 'accent' | 'warning' | 'danger' | 'neutral'> = {
  APPEND: 'success',
  OVERWRITE: 'warning',
  REPLACE: 'accent',
  DELETE: 'danger',
  TABLE_DDL: 'accent',
  DATA_INGESTION: 'teal' as 'accent',
  ETL_RELEASE: 'accent',
};

export const TableHistoryTab: React.FC<Props> = ({
  cid,
  engine,
  catalog,
  schema,
  table,
  isHttp,
  onOpenSql,
}) => {
  const [data, setData] = useState<TableHistoryPayload | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [sourceFilter, setSourceFilter] = useState<'ALL' | 'ICEBERG_SNAPSHOT' | 'GOVERNANCE_APPROVAL'>('ALL');
  const [opFilter, setOpFilter] = useState('');
  const [search, setSearch] = useState('');
  const [expandedId, setExpandedId] = useState<string | null>(null);

  useEffect(() => {
    if (!isHttp) {
      setData({
        cid,
        fqn: `${catalog}.${schema}.${table}`,
        snapshotsSupported: true,
        snapshotCount: 1,
        governanceCount: 0,
        events: [
          {
            id: 'snap-demo-1',
            source: 'ICEBERG_SNAPSHOT',
            version: '748291003412',
            parentVersion: '748291003001',
            timestamp: new Date().toISOString(),
            operation: 'APPEND',
            user: 'Iceberg Engine',
            metrics: { 'added-records': '1500', 'added-data-files': '2', 'total-records': '150000' },
            timeTravelSql: `SELECT *\nFROM "${catalog}"."${schema}"."${table}" FOR VERSION AS OF 748291003412\nLIMIT 100;\n`,
          },
        ],
      });
      return;
    }
    let cancelled = false;
    setLoading(true);
    setError(null);
    void catalogApi
      .tableHistory(cid, engine, catalog, schema, table)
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

  const operations = useMemo(() => {
    const set = new Set<string>();
    for (const ev of data?.events ?? []) {
      if (ev.operation) set.add(ev.operation);
    }
    return [...set];
  }, [data]);

  const filtered = useMemo(() => {
    const q = search.trim().toLowerCase();
    return (data?.events ?? []).filter((ev) => {
      if (sourceFilter !== 'ALL' && ev.source !== sourceFilter) return false;
      if (opFilter && ev.operation !== opFilter) return false;
      if (!q) return true;
      return (
        ev.version.toLowerCase().includes(q) ||
        ev.operation.toLowerCase().includes(q) ||
        (ev.user ?? '').toLowerCase().includes(q) ||
        (ev.title ?? '').toLowerCase().includes(q)
      );
    });
  }, [data, sourceFilter, opFilter, search]);

  if (loading) {
    return (
      <div style={{ padding: 40, textAlign: 'center' }}>
        <Spinner size={22} label="正在加载表快照版本与变更审批历史…" />
      </div>
    );
  }
  if (error) {
    return <Alert tone="error" title="读取表历史失败">{error}</Alert>;
  }
  if (!data) {
    return <EmptyState icon="history" title="暂无历史记录" />;
  }

  const formatMetricsSummary = (ev: TableHistoryEvent) => {
    if (ev.source === 'ICEBERG_SNAPSHOT' && ev.metrics) {
      const keys = ['added-records', 'deleted-records', 'total-records', 'added-data-files', 'total-data-files'];
      const parts = keys.filter((k) => ev.metrics?.[k] !== undefined).map((k) => `${k}=${String(ev.metrics?.[k])}`);
      return parts.length ? parts.join(' · ') : `${Object.keys(ev.metrics).length} 项指标`;
    }
    return ev.title || ev.targetSummary || '—';
  };

  return (
    <div className="db-form-stack" style={{ gap: 14 }}>
      {data.snapshotsHint ? <Alert tone="info" title="快照元表说明">{data.snapshotsHint}</Alert> : null}

      <div className="lh-filterbar" style={{ justifyContent: 'space-between', flexWrap: 'wrap' }}>
        <div className="row gap-2" style={{ flexWrap: 'wrap' }}>
          <FilterChip active={sourceFilter === 'ALL'} onClick={() => setSourceFilter('ALL')}>
            全部记录（{data.events.length}）
          </FilterChip>
          <FilterChip active={sourceFilter === 'ICEBERG_SNAPSHOT'} onClick={() => setSourceFilter('ICEBERG_SNAPSHOT')}>
            Iceberg 快照（{data.snapshotCount}）
          </FilterChip>
          <FilterChip active={sourceFilter === 'GOVERNANCE_APPROVAL'} onClick={() => setSourceFilter('GOVERNANCE_APPROVAL')}>
            变更与审批历史（{data.governanceCount}）
          </FilterChip>
        </div>
        <div className="row gap-2">
          <div style={{ width: 160 }}>
            <Select
              aria-label="按操作类型筛选"
              value={opFilter}
              options={[{ value: '', label: '全部操作类型' }, ...operations.map((o) => ({ value: o, label: o }))]}
              onChange={setOpFilter}
            />
          </div>
          <div style={{ width: 220 }}>
            <SearchInput value={search} onChange={setSearch} placeholder="搜索版本号、操作人或说明…" />
          </div>
        </div>
      </div>

      {filtered.length === 0 ? (
        <EmptyState
          icon="history"
          title="暂无历史版本或变更记录"
          description="Iceberg 湖仓表的提交快照（$snapshots）以及工作台内的 DDL 审批与入湖变更历史将统一记录于此。"
          compact
        />
      ) : (
        <div className="db-page__tablewrap">
          <table className="db-table">
            <thead>
              <tr>
                <th style={{ width: 32 }} />
                <th>版本 / 单号</th>
                <th>来源</th>
                <th>提交时间</th>
                <th>操作类型</th>
                <th>执行人 / 审批人</th>
                <th>操作指标与摘要</th>
                <th style={{ textAlign: 'right' }}>操作</th>
              </tr>
            </thead>
            <tbody>
              {filtered.map((ev) => {
                const isOpen = expandedId === ev.id;
                const tone = OP_TONES[ev.operation] ?? 'neutral';
                return (
                  <React.Fragment key={ev.id}>
                    <tr>
                      <td>
                        <button
                          type="button"
                          aria-label={isOpen ? '收起详情' : '展开详情'}
                          style={{ border: 'none', background: 'transparent', cursor: 'pointer', padding: 2 }}
                          onClick={() => setExpandedId(isOpen ? null : ev.id)}
                        >
                          <Icon name={isOpen ? 'chevron-down' : 'chevron-right'} size={14} />
                        </button>
                      </td>
                      <td><code>{ev.version}</code></td>
                      <td>
                        <Tag tone={ev.source === 'ICEBERG_SNAPSHOT' ? 'teal' : 'accent'}>
                          {ev.source === 'ICEBERG_SNAPSHOT' ? '引擎快照' : '平台审批'}
                        </Tag>
                      </td>
                      <td className="db-nowrap">{ev.timestamp ? formatDateTime(ev.timestamp) : '—'}</td>
                      <td>
                        <Tag tone={tone}>{ev.operation}</Tag>
                        {ev.status ? <Tag tone={ev.status === 'EXECUTED' || ev.status === 'APPROVED' ? 'success' : 'neutral'}> {ev.status}</Tag> : null}
                      </td>
                      <td>
                        {ev.user || '—'}
                        {ev.approver ? <span className="muted">（批：{ev.approver}）</span> : null}
                      </td>
                      <td style={{ maxWidth: 320, whiteSpace: 'normal', fontSize: 12.5 }}>{formatMetricsSummary(ev)}</td>
                      <td style={{ textAlign: 'right' }} className="db-nowrap">
                        {ev.timeTravelSql ? (
                          <Button
                            size="small"
                            variant="primary"
                            icon="history"
                            onClick={() => onOpenSql(ev.timeTravelSql!, `${table} @ ${ev.version}`)}
                          >
                            时间旅行查询
                          </Button>
                        ) : ev.sql ? (
                          <Button
                            size="small"
                            variant="ghost"
                            icon="terminal"
                            onClick={() => onOpenSql(ev.sql!, `${table} 变更SQL`)}
                          >
                            查看 SQL
                          </Button>
                        ) : (
                          <Button size="small" variant="ghost" onClick={() => setExpandedId(isOpen ? null : ev.id)}>
                            {isOpen ? '收起' : '详情'}
                          </Button>
                        )}
                      </td>
                    </tr>
                    {isOpen ? (
                      <tr>
                        <td colSpan={8} style={{ background: 'var(--db-surface-subtle, rgba(0,0,0,0.02))', padding: 12 }}>
                          {ev.source === 'ICEBERG_SNAPSHOT' ? (
                            <div className="db-form-stack" style={{ gap: 8 }}>
                              <div className="row gap-3" style={{ fontSize: 12 }}>
                                <span>父快照版本：<code>{ev.parentVersion || '无（初始快照）'}</code></span>
                              </div>
                              {ev.metrics && Object.keys(ev.metrics).length > 0 ? (
                                <pre className="db-sqlblock" style={{ margin: 0, maxHeight: 200, overflow: 'auto' }}>
                                  <code>{JSON.stringify(ev.metrics, null, 2)}</code>
                                </pre>
                              ) : null}
                            </div>
                          ) : (
                            <div className="db-form-stack" style={{ gap: 8 }}>
                              <div style={{ fontSize: 12.5 }}>
                                <strong>{ev.title}</strong> · 风险级别：{ev.riskLevel || '—'} · 摘要：{ev.targetSummary || '—'}
                              </div>
                              {ev.sql ? (
                                <pre className="db-sqlblock" style={{ margin: 0, maxHeight: 200, overflow: 'auto' }}>
                                  <code>{ev.sql}</code>
                                </pre>
                              ) : null}
                            </div>
                          )}
                        </td>
                      </tr>
                    ) : null}
                  </React.Fragment>
                );
              })}
            </tbody>
          </table>
        </div>
      )}
    </div>
  );
};
