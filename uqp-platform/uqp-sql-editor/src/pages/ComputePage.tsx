import React, { useCallback, useEffect, useState } from 'react';
import { lakehouseApi, type ComputeOverview } from '../api/lakehouseApi';
import { Alert, Button, EmptyState, KeyValueList, Spinner, Tabs, Tag, toast } from '../components';
import { formatDateTime, formatDuration } from '../lib/format';
import { useAppStore } from '../store/appStore';
import { warehouseIdOf } from '../store/savedQueries';
import { KpiStrip, RunStatusTag, safeErrMsg } from './lakehouse/shared';

export const ComputePage: React.FC = () => {
  const navigate = useAppStore((s) => s.navigate);
  const newTab = useAppStore((s) => s.newTab);
  const tenantId = useAppStore((s) => s.tenantId);
  const userRole = useAppStore((s) => s.userRole);
  const capabilities = useAppStore((s) => s.capabilities);
  const gatewayPublicUrl = useAppStore((s) => s.gatewayPublicUrl);
  const consolePublicUrl = useAppStore((s) => s.consolePublicUrl);

  const [tab, setTab] = useState<'overview' | 'engines' | 'quota' | 'endpoints' | 'workloads'>('overview');
  const [data, setData] = useState<ComputeOverview | null>(null);
  const [loading, setLoading] = useState(true);

  const load = useCallback(async () => {
    setLoading(true);
    try {
      setData(await lakehouseApi.getComputeOverview());
    } catch (err) {
      toast.error('加载计算资源总览失败', safeErrMsg(err));
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    void load();
  }, [load]);

  const quota = (data?.quota ?? {}) as Record<string, unknown>;
  const live = (quota.liveUsage ?? {}) as Record<string, unknown>;
  const isAdmin = userRole === 'platform_admin' || userRole === 'tenant_admin';

  return (
    <div className="db-page">
      <header className="db-page__header">
        <div className="db-page__title-group">
          <h1 className="db-page__title">计算资源中心</h1>
          <p className="db-page__subtitle">查看当前租户的计算目录、配额、网关地址、已登记的推理端点和作业负载。</p>
        </div>
        <div className="db-page__actions">
          {isAdmin && capabilities.governance ? (
            <Button icon="settings" onClick={() => navigate(userRole === 'platform_admin' ? 'gov-resources' : 'gov-my-resources')}>
              管理资源池与配额
            </Button>
          ) : isAdmin && consolePublicUrl ? (
            <Button icon="settings" onClick={() => window.open(consolePublicUrl, '_blank', 'noopener,noreferrer')}>
              前往独立控制台
            </Button>
          ) : null}
          <Button variant="primary" icon="refresh" onClick={() => void load()}>
            刷新实时状态
          </Button>
        </div>
      </header>

      <div className="db-page__body">
        <KpiStrip
          items={[
            { label: '数据目录', value: data?.catalogs.length ?? 0, sub: '查看数据前需取得表权限' },
            { label: 'Trino 并发配额', value: String(quota.trinoQuota ?? '-'), sub: `当前在途 ${String(live.trinoConcurrency ?? 0)}` },
            { label: 'Spark 并发配额', value: String(quota.sparkQuota ?? '-'), sub: `当前在途 ${String(live.sparkConcurrency ?? 0)}` },
            { label: 'AI / 推理端点', value: (data?.aiEndpoints.length ?? 0) + (data?.servingEndpoints.length ?? 0) },
            { label: '近期作业运行', value: data?.recentJobRuns.length ?? 0 },
          ]}
        />

        <div className="db-tabsline" style={{ marginBottom: 14 }}>
          <Tabs
            value={tab}
            onChange={(id) => setTab(id as typeof tab)}
            tabs={[
              { id: 'overview', label: '计算与三面架构总览' },
              { id: 'engines', label: `SQL 数据源引擎（${data?.catalogs.length ?? 0}）` },
              { id: 'quota', label: '实时配额与资源组' },
              { id: 'endpoints', label: `AI 与在线推理端点（${(data?.aiEndpoints.length ?? 0) + (data?.servingEndpoints.length ?? 0)}）` },
              { id: 'workloads', label: `近期作业负载（${data?.recentJobRuns.length ?? 0}）` },
            ]}
          />
        </div>

        {loading ? (
          <div style={{ padding: 48, textAlign: 'center' }}>
            <Spinner size={24} label="正在拉取实时计算状态…" />
          </div>
        ) : !data ? (
          <EmptyState icon="nav-compute" title="暂无计算数据" description="请点击刷新重试。" />
        ) : tab === 'overview' ? (
          <div className="db-form-stack" style={{ gap: 16 }}>
            <Alert tone="info" title="三面解耦生产架构说明">
              Workspace 和 Console 可独立部署。Trino 查询使用分析网关，交互式 Spark SQL 使用工作台配置的 Spark Connect。企业 Airflow 调度的 Kubernetes Spark 作业按需申请资源。
            </Alert>
            <KeyValueList
              items={[
                { label: '当前租户', value: tenantId },
                { label: '网关接入模式', value: data.dedicatedGateway ? '租户独占查询网关' : '平台共享查询网关' },
                { label: '数据运行面地址', value: data.dedicatedEndpoint || gatewayPublicUrl || '同集群内部 HTTPS 网关' },
                { label: '管理面控制台地址', value: consolePublicUrl || '已通过同源 /api/v1 安全反代集成' },
                { label: '默认资源组', value: data.defaultResourceGroup || 'default' },
              ]}
            />
          </div>
        ) : tab === 'engines' ? (
          <div className="db-table-scroll">
            <table className="db-table">
              <thead>
                <tr>
                  <th>数据源名称</th>
                  <th>编号 (cid)</th>
                  <th>目录 (Catalog)</th>
                  <th>查询引擎</th>
                  <th>SQL 方言</th>
                  <th>状态</th>
                  <th style={{ textAlign: 'right' }}>操作</th>
                </tr>
              </thead>
              <tbody>
                {data.catalogs.map((c) => (
                  <tr key={`${c.cid}-${c.catalog}`}>
                    <td>
                      <strong>{c.name}</strong>
                    </td>
                    <td>
                      <code>{c.cid}</code>
                    </td>
                    <td>
                      <code>{c.catalog}</code>
                    </td>
                    <td>
                      <Tag tone="accent">{c.engine}</Tag>
                    </td>
                    <td>{c.dialect}</td>
                    <td>
                      <Tag tone="success">在线可用</Tag>
                    </td>
                    <td style={{ textAlign: 'right' }}>
                      <Button
                        size="small"
                        onClick={() =>
                          newTab({
                            title: `${c.name} 查询`,
                            sql: `-- 数据源：${c.name}（cid=${c.cid} · ${c.engine}）\n${c.engine === 'TRINO' && c.catalog ? `SHOW SCHEMAS FROM "${c.catalog}";\n` : 'SHOW DATABASES;\n'}`,
                            warehouseId: warehouseIdOf(c.cid, c.catalog),
                            catalog: c.catalog,
                            schema: '',
                            readOnly: true,
                          })
                        }
                      >
                        前往查询
                      </Button>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        ) : tab === 'quota' ? (
          <KeyValueList
            items={[
              { label: '租户名称', value: String(quota.tenantName ?? tenantId) },
              { label: 'Trino 并发上限', value: String(quota.trinoQuota ?? '-') },
              { label: 'Spark 并发上限', value: String(quota.sparkQuota ?? '-') },
              { label: '1 日 CPU 配额上限（秒）', value: String(quota.cpu1dLimitSec ?? '-') },
              { label: '7 日 CPU 配额上限（秒）', value: String(quota.cpu7dLimitSec ?? '-') },
              { label: '实时统计是否可达', value: quota.liveUsageAvailable ? '已连接实时计量' : '离线/未配置计量' },
              { label: '当前 Trino 在途并发', value: String(live.trinoConcurrency ?? 0) },
              { label: '当前 Spark 在途并发', value: String(live.sparkConcurrency ?? 0) },
            ]}
          />
        ) : tab === 'endpoints' ? (
          <div className="db-form-stack" style={{ gap: 16 }}>
            <div>
              <div className="row" style={{ justifyContent: 'space-between', marginBottom: 8 }}>
                <strong>AI 模型网关端点（{data.aiEndpoints.length}）</strong>
                <Button size="small" onClick={() => navigate('ai-gateway')}>
                  前往 AI 网关
                </Button>
              </div>
              {data.aiEndpoints.length === 0 ? (
                <div className="muted">暂未配置外部 LLM 端点（内置 SQL 诊断助手已开箱即用）。</div>
              ) : (
                <div className="db-table-scroll">
                  <table className="db-table">
                    <thead>
                      <tr>
                        <th>端点名称</th>
                        <th>模型</th>
                        <th>提供方</th>
                        <th>最近探测</th>
                        <th>近 7 日 Token</th>
                      </tr>
                    </thead>
                    <tbody>
                      {data.aiEndpoints.map((ep) => (
                        <tr key={ep.id}>
                          <td>{ep.name}</td>
                          <td><code>{ep.modelName}</code></td>
                          <td><Tag>{ep.provider}</Tag></td>
                          <td><RunStatusTag status={ep.lastProbeStatus ?? 'UNKNOWN'} /></td>
                          <td>{ep.tokens7d}</td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              )}
            </div>
            <div>
              <div className="row" style={{ justifyContent: 'space-between', marginBottom: 8 }}>
                <strong>ML 在线推理服务端点（{data.servingEndpoints.length}）</strong>
                <Button size="small" onClick={() => navigate('serving')}>
                  前往在线推理服务
                </Button>
              </div>
              {data.servingEndpoints.length === 0 ? (
                <div className="muted">暂未注册模型在线推理端点。</div>
              ) : (
                <div className="db-table-scroll">
                  <table className="db-table">
                    <thead>
                      <tr>
                        <th>端点名称</th>
                        <th>绑定模型</th>
                        <th>目标地址</th>
                        <th>状态</th>
                        <th>累计调用 / 平均延迟</th>
                      </tr>
                    </thead>
                    <tbody>
                      {data.servingEndpoints.map((s) => (
                        <tr key={s.id}>
                          <td>{s.name}</td>
                          <td>{s.modelName || '-'}</td>
                          <td><code>{s.targetUrl}</code></td>
                          <td><RunStatusTag status={s.status} /></td>
                          <td>{s.requestCount} 次 · {s.avgLatencyMs} ms</td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              )}
            </div>
          </div>
        ) : data.recentJobRuns.length === 0 ? (
          <EmptyState icon="nav-runs" title="近期无作业运行负载" description="在作业调度中心运行 SQL 作业后，计算负载会实时汇总于此。" />
        ) : (
          <div className="db-table-scroll">
            <table className="db-table">
              <thead>
                <tr>
                  <th>作业名称</th>
                  <th>运行 ID</th>
                  <th>状态</th>
                  <th>触发人</th>
                  <th>耗时</th>
                  <th>开始时间</th>
                </tr>
              </thead>
              <tbody>
                {data.recentJobRuns.map((r) => (
                  <tr key={r.id}>
                    <td>{r.jobName}</td>
                    <td><code>{r.id}</code></td>
                    <td><RunStatusTag status={r.status} /></td>
                    <td>{r.triggeredBy}</td>
                    <td>{formatDuration(r.durationMs)}</td>
                    <td>{formatDateTime(r.startedAt)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </div>
    </div>
  );
};
