import React, { useEffect, useMemo, useState } from 'react';
import { getWorkspaceBackend } from '../api/backend';
import type { QuotaSummary } from '../api/WorkspaceBackend';
import {
  Button,
  EmptyState,
  KeyValueList,
  Modal,
  SearchInput,
  Spinner,
  Tag,
  toast,
} from '../components';
import { Icon } from '../icons/Icon';
import { copyText } from '../lib/format';
import { useAppStore } from '../store/appStore';
import type { EngineType, Warehouse } from '../store/types';

const ENGINE_TONE: Record<EngineType, 'accent' | 'success' | 'warning' | 'neutral'> = {
  TRINO: 'accent',
  SPARK: 'warning',
  MYSQL: 'success',
  DORIS: 'success',
  CLICKHOUSE: 'neutral',
};

const ENGINE_LABEL: Record<EngineType, string> = {
  TRINO: 'Trino 联邦分析',
  SPARK: 'Spark SQL',
  MYSQL: 'MySQL',
  DORIS: 'Apache Doris',
  CLICKHOUSE: 'ClickHouse',
};

function formatQuotaSeconds(sec: number | null | undefined): string {
  if (!sec || sec <= 0) return '不限';
  if (sec < 60) return `${sec} 秒`;
  if (sec < 3600) return `${(sec / 60).toFixed(1)} 分钟`;
  return `${(sec / 3600).toFixed(1)} 小时`;
}

function formatUsedSeconds(sec: number | null | undefined): string {
  const n = Number(sec ?? 0);
  if (!Number.isFinite(n) || n <= 0) return '0 秒';
  if (n < 60) return `${Math.round(n)} 秒`;
  if (n < 3600) return `${(n / 60).toFixed(1)} 分钟`;
  return `${(n / 3600).toFixed(1)} 小时`;
}

/**
 * 数据源与配额页：面向企业内部数据分析师与管理员展示当前租户的真实允许数据源（cid / 引擎 / 目录）、
 * 实时配额与并发水位，以及 bd-cli / JDBC 连接命令。数据源的增删改与密文凭证由平台治理「数据源管理」统一纳管。
 */
export const WarehousesPage: React.FC = () => {
  const warehouses = useAppStore((s) => s.warehouses);
  const defaultWarehouseId = useAppStore((s) => s.defaultWarehouseId);
  const setDefaultWarehouse = useAppStore((s) => s.setDefaultWarehouse);
  const tenantId = useAppStore((s) => s.tenantId);
  const tenants = useAppStore((s) => s.tenants);
  const userRole = useAppStore((s) => s.userRole);
  const capabilities = useAppStore((s) => s.capabilities);
  const gatewayPublicUrl = useAppStore((s) => s.gatewayPublicUrl);
  const consolePublicUrl = useAppStore((s) => s.consolePublicUrl);
  const navigate = useAppStore((s) => s.navigate);
  const newTab = useAppStore((s) => s.newTab);
  const refreshWorkspaceData = useAppStore((s) => s.refreshWorkspaceData);

  const [search, setSearch] = useState('');
  const [engineFilter, setEngineFilter] = useState<string>('ALL');
  const [detailTarget, setDetailTarget] = useState<Warehouse | null>(null);
  const [quota, setQuota] = useState<QuotaSummary | null>(null);
  const [quotaLoading, setQuotaLoading] = useState(true);
  const [refreshTick, setRefreshTick] = useState(0);

  const currentTenant = tenants.find((item) => item.id === tenantId);

  useEffect(() => {
    let cancelled = false;
    setQuotaLoading(true);
    getWorkspaceBackend()
      .getQuotaSummary(tenantId)
      .then((q) => {
        if (!cancelled) {
          setQuota(q);
          setQuotaLoading(false);
        }
      })
      .catch(() => {
        if (!cancelled) setQuotaLoading(false);
      });
    return () => {
      cancelled = true;
    };
  }, [tenantId, refreshTick]);

  const filtered = useMemo(() => {
    const q = search.trim().toLowerCase();
    return warehouses.filter((w) => {
      if (engineFilter !== 'ALL' && w.engine !== engineFilter) return false;
      if (!q) return true;
      return (
        w.name.toLowerCase().includes(q) ||
        w.cid.toLowerCase().includes(q) ||
        w.engine.toLowerCase().includes(q) ||
        w.description.toLowerCase().includes(q)
      );
    });
  }, [warehouses, search, engineFilter]);

  const openQueryForDatasource = (ds: Warehouse) => {
    const catalog = ds.tags?.catalog || '';
    const sampleSql =
      ds.engine === 'TRINO' && catalog
        ? `-- 数据源：${ds.name}（cid=${ds.cid} · ${ds.engine}）\nSHOW SCHEMAS FROM "${catalog}";\n`
        : `-- 数据源：${ds.name}（cid=${ds.cid} · ${ds.engine}）\nSHOW DATABASES;\n`;
    newTab({
      title: `${ds.name} 查询`,
      sql: sampleSql,
      savedSql: sampleSql,
      warehouseId: ds.id,
      catalog,
      schema: '',
      readOnly: true,
    });
  };

  const copyCommand = async (label: string, text: string) => {
    const ok = await copyText(text);
    if (ok) toast.success(`已复制${label}`, text);
    else toast.error('复制失败', '当前浏览器不允许访问剪贴板。');
  };

  const gatewayEndpoint = quota?.dedicatedEndpoint || gatewayPublicUrl || 'https://uqp-gateway.internal:8443';

  return (
    <div className="db-page">
      <div className="db-page__header" style={{ justifyContent: 'space-between' }}>
        <div>
          <h1 className="db-page__title">数据源与引擎</h1>
          <div className="db-page__subtitle">
            当前租户：{quota?.tenantName ?? currentTenant?.name ?? tenantId}（{tenantId}）
            {quota?.dedicatedGateway || currentTenant?.dedicatedGateway ? (
              <>
                {' '}
                <Tag tone="accent">独占分析网关</Tag>
              </>
            ) : (
              <>
                {' '}
                <Tag tone="neutral">共享分析网关</Tag>
              </>
            )}
          </div>
        </div>
        <div className="row gap-2">
          <Button
            icon="refresh"
            onClick={() => {
              setRefreshTick((n) => n + 1);
              void refreshWorkspaceData();
              toast.info('已刷新数据源与配额状态');
            }}
          >
            刷新状态
          </Button>
          {userRole === 'platform_admin' && capabilities.governance ? (
            <Button variant="primary" icon="settings" onClick={() => navigate('gov-datasources')}>
              平台数据源管理
            </Button>
          ) : userRole === 'tenant_admin' && capabilities.governance ? (
            <Button variant="primary" icon="sliders" onClick={() => navigate('gov-my-resources')}>
              租户资源与配额
            </Button>
          ) : (userRole === 'platform_admin' || userRole === 'tenant_admin') && consolePublicUrl ? (
            <Button
              variant="primary"
              icon="settings"
              onClick={() => window.open(consolePublicUrl, '_blank', 'noopener,noreferrer')}
            >
              前往独立控制台
            </Button>
          ) : null}
        </div>
      </div>

      <div className="db-page__body">
        {/* 实时配额与隔离状态总览卡片 */}
        <div
          style={{
            display: 'grid',
            gridTemplateColumns: 'repeat(auto-fit, minmax(180px, 1fr))',
            gap: 12,
            marginBottom: 16,
          }}
        >
          <div className="db-card" style={{ padding: 14, border: '1px solid var(--db-border)', borderRadius: 8, background: 'var(--db-bg-surface)' }}>
            <div className="muted" style={{ fontSize: 12 }}>归属租户与默认资源组</div>
            <div style={{ fontSize: 16, fontWeight: 600, marginTop: 4 }}>
              {quota?.tenantName ?? currentTenant?.name ?? tenantId}
            </div>
            <div className="muted" style={{ fontSize: 12, marginTop: 4 }}>
              资源组：{quota?.resourceGroup ?? currentTenant?.defaultResourceGroup ?? 'default'}
            </div>
          </div>

          <div className="db-card" style={{ padding: 14, border: '1px solid var(--db-border)', borderRadius: 8, background: 'var(--db-bg-surface)' }}>
            <div className="muted" style={{ fontSize: 12 }}>实时并发占位 / 上限</div>
            <div style={{ fontSize: 16, fontWeight: 600, marginTop: 4 }}>
              {quotaLoading ? <Spinner size={14} /> : `${quota?.activeConcurrency ?? 0} / ${quota?.concurrencyLimit || currentTenant?.trinoQuota || '不限'}`}
            </div>
            <div className="muted" style={{ fontSize: 12, marginTop: 4 }}>
              Trino 配额 {quota?.trinoQuota ?? currentTenant?.trinoQuota ?? 0} · Spark 配额 {quota?.sparkQuota ?? currentTenant?.sparkQuota ?? 0}
            </div>
          </div>

          <div className="db-card" style={{ padding: 14, border: '1px solid var(--db-border)', borderRadius: 8, background: 'var(--db-bg-surface)' }}>
            <div className="muted" style={{ fontSize: 12 }}>Trino 日/周 CPU 额度</div>
            <div style={{ fontSize: 16, fontWeight: 600, marginTop: 4 }}>
              {quotaLoading ? <Spinner size={14} /> : `${formatUsedSeconds(quota?.trinoCpu1dUsedSec)} / ${formatQuotaSeconds(quota?.trinoCpu1dLimitSec)}`}
            </div>
            <div className="muted" style={{ fontSize: 12, marginTop: 4 }}>
              7 日上限：{formatQuotaSeconds(quota?.trinoCpu7dLimitSec)}
            </div>
          </div>

          <div className="db-card" style={{ padding: 14, border: '1px solid var(--db-border)', borderRadius: 8, background: 'var(--db-bg-surface)' }}>
            <div className="muted" style={{ fontSize: 12 }}>分析网关入口</div>
            <div className="truncate" style={{ fontSize: 13.5, fontWeight: 600, marginTop: 6 }} title={gatewayEndpoint}>
              {quota?.dedicatedGateway ? '独占网关' : '共享分析网关'}
            </div>
            <div className="muted truncate" style={{ fontSize: 12, marginTop: 4 }} title={gatewayEndpoint}>
              {gatewayEndpoint}
            </div>
          </div>
        </div>

        {/* 筛选条 */}
        <div className="row gap-2" style={{ marginBottom: 12, flexWrap: 'wrap' }}>
          <div style={{ width: 280 }}>
            <SearchInput value={search} onChange={setSearch} placeholder="按名称、编号或引擎搜索数据源…" aria-label="搜索数据源" />
          </div>
          {(['ALL', 'TRINO', 'SPARK', 'MYSQL', 'DORIS', 'CLICKHOUSE'] as const).map((eng) => (
            <Button
              key={eng}
              size="small"
              variant={engineFilter === eng ? 'primary' : 'default'}
              onClick={() => setEngineFilter(eng)}
            >
              {eng === 'ALL' ? `全部 (${warehouses.length})` : eng}
            </Button>
          ))}
        </div>

        {/* 数据源清单 */}
        {filtered.length === 0 ? (
          <EmptyState
            icon="database"
            title="暂无匹配数据源"
            description="当前租户下没有匹配筛选条件的启用数据源；如需接入新数据源请联系平台管理员在「数据源管理」中登记。"
          />
        ) : (
          <div className="db-page__tablewrap">
            <table className="db-table">
              <thead>
                <tr>
                  <th scope="col">数据源名称</th>
                  <th scope="col">数据源编号</th>
                  <th scope="col">查询引擎</th>
                  <th scope="col">数据目录 / 方言</th>
                  <th scope="col">状态</th>
                  <th scope="col" style={{ textAlign: 'right' }}>操作</th>
                </tr>
              </thead>
              <tbody>
                {filtered.map((ds) => {
                  const isDefault = ds.id === defaultWarehouseId;
                  return (
                    <tr key={ds.id}>
                      <td>
                        <div className="row gap-2">
                          <Icon name="database" />
                          <span style={{ fontWeight: 500 }}>{ds.name}</span>
                          {isDefault ? <Tag tone="accent">默认</Tag> : null}
                        </div>
                        <div className="muted" style={{ fontSize: 12, marginTop: 2 }}>{ds.description}</div>
                      </td>
                      <td><code>{ds.cid}</code></td>
                      <td>
                        <Tag tone={ENGINE_TONE[ds.engine]}>{ENGINE_LABEL[ds.engine] ?? ds.engine}</Tag>
                      </td>
                      <td>
                        <code>{ds.tags?.catalog || '—'}</code>
                        <span className="muted"> · {ds.size}</span>
                      </td>
                      <td>
                        <Tag tone="success">已启用</Tag>
                      </td>
                      <td style={{ textAlign: 'right', whiteSpace: 'nowrap' }}>
                        <div className="row gap-1" style={{ justifyContent: 'flex-end' }}>
                          <Button size="small" variant="primary" icon="play" onClick={() => openQueryForDatasource(ds)}>
                            去查询
                          </Button>
                          {!isDefault ? (
                            <Button
                              size="small"
                              onClick={() => {
                                setDefaultWarehouse(ds.id);
                                toast.success('已设为默认数据源', ds.name);
                              }}
                            >
                              设为默认
                            </Button>
                          ) : null}
                          <Button size="small" variant="ghost" icon="code" onClick={() => setDetailTarget(ds)}>
                            连接方式
                          </Button>
                        </div>
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
        )}
      </div>

      {detailTarget ? (
        <Modal
          open
          onClose={() => setDetailTarget(null)}
          title={`连接方式 · ${detailTarget.name}`}
          footer={<Button onClick={() => setDetailTarget(null)}>关闭</Button>}
        >
          <div className="db-form-stack">
            <KeyValueList
              items={[
                { label: '数据源编号', value: detailTarget.cid },
                { label: '引擎 / 方言', value: `${detailTarget.engine} (${detailTarget.size})` },
                { label: '数据目录', value: detailTarget.tags?.catalog || `c${detailTarget.cid}` },
                { label: '分析网关地址', value: gatewayEndpoint },
              ]}
            />
            <div>
              <div style={{ fontWeight: 600, fontSize: 12.5, marginBottom: 6 }}>bd-cli 命令行查询示例</div>
              <pre
                style={{
                  background: 'var(--db-bg-subtle)',
                  padding: 10,
                  borderRadius: 6,
                  fontSize: 12,
                  overflowX: 'auto',
                  margin: 0,
                }}
              >{`bd-cli --cid ${detailTarget.cid} --read-only --execute "SELECT 1"`}</pre>
              <div style={{ marginTop: 6 }}>
                <Button
                  size="small"
                  icon="copy"
                  onClick={() =>
                    void copyCommand('bd-cli 命令', `bd-cli --cid ${detailTarget.cid} --read-only --execute "SELECT 1"`)
                  }
                >
                  复制 bd-cli 命令
                </Button>
              </div>
            </div>
            <div>
              <div style={{ fontWeight: 600, fontSize: 12.5, marginBottom: 6 }}>Trino JDBC 连接串示例</div>
              <pre
                style={{
                  background: 'var(--db-bg-subtle)',
                  padding: 10,
                  borderRadius: 6,
                  fontSize: 12,
                  overflowX: 'auto',
                  margin: 0,
                }}
              >{`jdbc:trino://${gatewayEndpoint.replace(/^https?:\/\//, '')}/${detailTarget.tags?.catalog || `c${detailTarget.cid}`}?SSL=true`}</pre>
              <div style={{ marginTop: 6 }}>
                <Button
                  size="small"
                  icon="copy"
                  onClick={() =>
                    void copyCommand(
                      'JDBC 连接串',
                      `jdbc:trino://${gatewayEndpoint.replace(/^https?:\/\//, '')}/${detailTarget.tags?.catalog || `c${detailTarget.cid}`}?SSL=true`,
                    )
                  }
                >
                  复制 JDBC 连接串
                </Button>
              </div>
            </div>
          </div>
        </Modal>
      ) : null}
    </div>
  );
};

export default WarehousesPage;
