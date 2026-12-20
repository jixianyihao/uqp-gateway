import React, { useEffect, useState } from 'react';
import { catalogApi, type TableQualityPayload } from '../../api/lakehouse/catalog';
import { Alert, Button, EmptyState, Spinner, Tag } from '../../components';
import { formatDateTime, formatNumber } from '../../lib/format';
import { useAppStore } from '../../store/appStore';
import { KpiStrip, safeErrMsg } from '../lakehouse/shared';

interface Props {
  cid: string;
  catalog: string;
  schema: string;
  table: string;
  isHttp: boolean;
}

const OUTCOME_TAG: Record<string, { label: string; tone: 'success' | 'warning' | 'danger' | 'neutral' }> = {
  PASSED: { label: '通过', tone: 'success' },
  VIOLATIONS: { label: '存在异常行', tone: 'warning' },
  BLOCKED: { label: '已阻断', tone: 'danger' },
  UNAVAILABLE: { label: '不可用', tone: 'neutral' },
};

export const TableQualityTab: React.FC<Props> = ({ cid, catalog, schema, table, isHttp }) => {
  const navigate = useAppStore((s) => s.navigate);
  const [data, setData] = useState<TableQualityPayload | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    if (!isHttp) {
      setData({
        cid,
        fqn: `${catalog}.${schema}.${table}`,
        totalObservations: 0,
        passedCount: 0,
        violationsCount: 0,
        blockedCount: 0,
        passRate: 100,
        linkedFlows: [],
        observations: [],
      });
      return;
    }
    let cancelled = false;
    setLoading(true);
    setError(null);
    void catalogApi
      .tableQuality(cid, catalog, schema, table)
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
        <Spinner size={22} label="正在加载数据质量观测与规则记录…" />
      </div>
    );
  }
  if (error) {
    return <Alert tone="error" title="加载数据质量失败">{error}</Alert>;
  }
  if (!data) {
    return <EmptyState icon="check-circle" title="暂无质量观测数据" />;
  }

  return (
    <div className="db-form-stack" style={{ gap: 16 }}>
      <div className="row" style={{ justifyContent: 'space-between', flexWrap: 'wrap', gap: 8 }}>
        <span className="db-explorer__hint">
          数据质量直接关联工作台「可视化数据准备」规则与作业运行期沉淀的真实观测表（ws_quality_observation）。
        </span>
        <Button size="small" variant="primary" icon="plus" onClick={() => navigate('visual-data-prep')}>
          配置数据质量规则
        </Button>
      </div>

      <KpiStrip
        items={[
          { label: '规则通过率', value: data.totalObservations ? `${data.passRate}%` : '—', sub: `累计观测 ${data.totalObservations} 次` },
          { label: '通过次数', value: data.passedCount, sub: '零异常记录' },
          { label: '告警 / 阻断次数', value: `${data.violationsCount} / ${data.blockedCount}`, sub: 'KEEP / DROP / FAIL 策略' },
          { label: '关联数据准备流', value: data.linkedFlows.length, sub: '含质量规则的数据流' },
        ]}
      />

      {data.linkedFlows.length > 0 ? (
        <div className="lh-card" style={{ padding: 12 }}>
          <div className="db-page__section-title" style={{ marginTop: 0 }}>关联质量数据准备流</div>
          <div className="row gap-2" style={{ flexWrap: 'wrap' }}>
            {data.linkedFlows.map((f) => (
              <Button key={f.id} size="small" icon="workflow" onClick={() => navigate('visual-data-prep', { id: f.id })}>
                {f.name}
              </Button>
            ))}
          </div>
        </div>
      ) : null}

      {data.observations.length === 0 ? (
        <EmptyState
          icon="check-circle"
          title="该表暂无质量观测记录"
          description="前往「可视化数据准备」为该表添加非空、唯一性或范围校验规则并生成作业运行后，每次运行的真实质量指标将自动呈现在此。"
          actions={
            <Button variant="primary" icon="plus" onClick={() => navigate('visual-data-prep')}>
              前往配置质量规则
            </Button>
          }
          compact
        />
      ) : (
        <div className="db-page__tablewrap">
          <table className="db-table">
            <thead>
              <tr>
                <th>作业 / 运行 ID</th>
                <th>规则键</th>
                <th>处置策略</th>
                <th>校验结果</th>
                <th>总行数 / 异常行数</th>
                <th>记录时间</th>
              </tr>
            </thead>
            <tbody>
              {data.observations.map((o, idx) => {
                const tag = OUTCOME_TAG[o.outcome] ?? { label: o.outcome, tone: 'neutral' as const };
                return (
                  <tr key={`${o.runId}-${o.ruleKey}-${idx}`}>
                    <td>
                      <button type="button" className="db-namecell__link" onClick={() => navigate('runs', { id: o.jobId })}>
                        {o.jobName}
                      </button>
                      <div className="db-muted" style={{ fontSize: 11.5 }}>{o.runId} · {o.taskKey}</div>
                    </td>
                    <td><code>{o.ruleKey}</code></td>
                    <td><Tag>{o.policy}</Tag></td>
                    <td><Tag tone={tag.tone}>{tag.label}</Tag></td>
                    <td className="db-nowrap">
                      {o.inputCount !== null ? formatNumber(o.inputCount) : '—'} /{' '}
                      <strong style={{ color: (o.invalidCount ?? 0) > 0 ? '#c83a3a' : 'inherit' }}>
                        {o.invalidCount !== null ? formatNumber(o.invalidCount) : '—'}
                      </strong>
                    </td>
                    <td className="db-nowrap">{formatDateTime(o.recordedAt)}</td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        </div>
      )}
    </div>
  );
};
