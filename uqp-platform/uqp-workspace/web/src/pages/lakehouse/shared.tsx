import React from 'react';
import { isSqlSource } from '../../api/WorkspaceBackend';
import { Button, Select, Tag, toast } from '../../components';
import { Icon } from '../../icons/Icon';
import { useAppStore } from '../../store/appStore';

export interface KpiMetric {
  label: string;
  value: string | number;
  sub?: string;
}

export const KpiStrip: React.FC<{ items: KpiMetric[] }> = ({ items }) => (
  <div className="lh-kpi-strip">
    {items.map((item) => (
      <div key={item.label} className="lh-kpi-card">
        <span className="lh-kpi-card__label">{item.label}</span>
        <span className="lh-kpi-card__value">{item.value}</span>
        {item.sub ? <span className="lh-kpi-card__sub">{item.sub}</span> : null}
      </div>
    ))}
  </div>
);

export const FilterChip: React.FC<{
  active: boolean;
  onClick: () => void;
  children: React.ReactNode;
}> = ({ active, onClick, children }) => (
  <button type="button" className={active ? 'lh-chip lh-chip--active' : 'lh-chip'} onClick={onClick}>
    {children}
  </button>
);

export const CertificationBadges: React.FC<{
  certified?: boolean;
  deprecated?: boolean;
  domain?: string;
}> = ({ certified, deprecated, domain }) => (
  <span className="row gap-1" style={{ flexWrap: 'wrap' }}>
    {domain ? <Tag tone="accent">{domain}</Tag> : null}
    {certified ? <Tag tone="success">官方认证</Tag> : null}
    {deprecated ? <Tag tone="warning">已弃用</Tag> : null}
  </span>
);

export const RunStatusTag: React.FC<{ status?: string | null }> = ({ status }) => {
  const st = (status ?? 'UNKNOWN').toUpperCase();
  switch (st) {
    case 'SUCCEEDED':
    case 'OK':
    case 'HEALTHY':
    case 'READY':
    case 'ACTIVE':
    case 'FINISHED':
    case 'PRODUCTION':
      return <Tag tone="success">{translateStatus(st)}</Tag>;
    case 'QUEUED':
    case 'RUNNING':
    case 'STAGING':
      return <Tag tone="accent">{translateStatus(st)}</Tag>;
    case 'TRIGGERED':
    case 'DEGRADED':
    case 'WARNING':
      return <Tag tone="warning">{translateStatus(st)}</Tag>;
    case 'FAILED':
    case 'ERROR':
    case 'CRITICAL':
    case 'BLOCKED':
      return <Tag tone="danger">{translateStatus(st)}</Tag>;
    default:
      return <Tag>{translateStatus(st)}</Tag>;
  }
};

export function translateStatus(st: string): string {
  const map: Record<string, string> = {
    SUCCEEDED: '成功',
    FAILED: '失败',
    RUNNING: '运行中',
    QUEUED: '排队中',
    SKIPPED: '已跳过',
    CANCELLED: '已取消',
    OK: '正常',
    TRIGGERED: '已触发告警',
    ERROR: '异常',
    UNKNOWN: '未检测',
    HEALTHY: '连通正常',
    READY: '就绪',
    DEGRADED: '降级',
    ACTIVE: '运行中',
    FINISHED: '已完成',
    DEVELOPMENT: '开发中',
    STAGING: '预发布',
    PRODUCTION: '生产上线',
    ARCHIVED: '已归档',
    BLOCKED: '安全拦截',
    INFO: '提示',
    WARNING: '警告',
    CRITICAL: '严重',
  };
  return map[st.toUpperCase()] ?? st;
}

export interface DatasourceSelection {
  cid: string;
  engine: string;
  catalog: string;
}

/** SQL 分析、问数与笔记本共用的 Trino 目录选择器。 */
export const DatasourcePicker: React.FC<{
  value: string;
  onChange: (sel: DatasourceSelection) => void;
  ariaLabel?: string;
}> = ({ value, onChange, ariaLabel = '选择数据源' }) => {
  const datasources = useAppStore((s) => s.datasources).filter(isSqlSource);
  const options = datasources.map((d) => ({
    value: `${d.cid}::${d.catalog}`,
    label: `[${d.engine}] ${d.name} (${d.catalog}) · cid=${d.cid}`,
  }));
  const current =
    options.find((o) => o.value === value || o.value.startsWith(`${value}::`))?.value ?? '';

  return (
    <Select
      aria-label={ariaLabel}
      value={current}
      placeholder={options.length ? '请选择 Trino 数据源' : '当前租户暂无可用 Trino 数据源'}
      disabled={!options.length}
      options={options}
      onChange={(next) => {
        const [cid, catalog] = next.split('::');
        const found = datasources.find((d) => d.cid === cid && d.catalog === catalog);
        if (found) {
          onChange({ cid: found.cid, engine: found.engine, catalog: found.catalog });
        }
      }}
    />
  );
};

export function useDefaultDatasource(): DatasourceSelection {
  const datasources = useAppStore((s) => s.datasources);
  const first = datasources.find(isSqlSource);
  return first
    ? { cid: first.cid, engine: first.engine, catalog: first.catalog }
    : { cid: '', engine: 'TRINO', catalog: '' };
}

export function openSqlInEditor(title: string, sql: string, ds?: Partial<DatasourceSelection & { schema?: string }>) {
  const state = useAppStore.getState();
  const matchedWh = ds?.cid
    ? state.warehouses.find((w) => isSqlSource(w) && w.cid === ds.cid && (!ds.catalog || w.tags.catalog === ds.catalog))
    : undefined;
  if ((ds?.engine && ds.engine.toUpperCase() !== 'TRINO') || (ds?.cid && !matchedWh)) {
    toast.error('无法在 SQL 编辑器中打开', '请确认原数据源为当前账号可访问的 Trino 目录。');
    return;
  }
  state.newTab({
    title,
    sql,
    savedSql: sql,
    warehouseId: matchedWh?.id ?? state.defaultWarehouseId ?? null,
    catalog: ds?.catalog ?? matchedWh?.tags?.catalog ?? '',
    schema: ds?.schema ?? '',
    readOnly: true,
  });
  state.navigate('sql-editor');
  toast.success('已在 SQL 编辑器打开', title);
}

export function safeErrMsg(err: unknown, fallback = '操作失败，请稍后重试'): string {
  if (err instanceof Error && err.message) return err.message;
  return fallback;
}

export const PageBackHeader: React.FC<{
  title: string;
  subtitle?: string;
  onBack: () => void;
  actions?: React.ReactNode;
}> = ({ title, subtitle, onBack, actions }) => (
  <header className="db-page__header">
    <div className="db-page__title-group">
      <div className="row gap-2">
        <Button size="small" variant="ghost" icon="arrow-left" onClick={onBack}>
          返回列表
        </Button>
        <h1 className="db-page__title">{title}</h1>
      </div>
      {subtitle ? <p className="db-page__subtitle">{subtitle}</p> : null}
    </div>
    {actions ? <div className="db-page__actions">{actions}</div> : null}
  </header>
);

export const FavoriteStarButton: React.FC<{ active: boolean; onClick: () => void; label?: string }> = ({
  active,
  onClick,
  label = '收藏',
}) => (
  <button
    type="button"
    className={active ? 'db-star db-star--on' : 'db-star'}
    aria-label={label}
    title={active ? '取消收藏' : '加入收藏'}
    onClick={(e) => {
      e.stopPropagation();
      onClick();
    }}
    style={{ background: 'none', border: 0, padding: 2, cursor: 'pointer', display: 'inline-flex' }}
  >
    <Icon name={active ? 'star-filled' : 'star'} size={15} />
  </button>
);
