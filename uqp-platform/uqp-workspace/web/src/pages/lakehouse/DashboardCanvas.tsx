import React, { useState } from 'react';
import {
  analyticsApi,
  type DashboardItem,
  type DashboardWidget,
  type WidgetType,
} from '../../api/lakehouse/analytics';
import { toQueryResult } from '../../api/lakehouse/http';
import type { ColumnType } from '../../api/WorkspaceBackend';
import {
  Alert,
  Button,
  DataGrid,
  EmptyState,
  Field,
  Input,
  Modal,
  Select,
  Switch,
  Tag,
  Textarea,
  toast,
} from '../../components';
import { ResultChart } from '../../editor/ResultChart';
import { formatCell, formatDateTime, formatNumber } from '../../lib/format';
import { useAppStore } from '../../store/appStore';
import type { ChartType } from '../../store/types';
import { clearWidget, mergeWidgetRun } from './analysisResults';
import { DatasourcePicker, PageBackHeader, safeErrMsg, useDefaultDatasource } from './shared';

const WIDGET_TYPE_LABELS: Record<WidgetType, string> = {
  KPI: 'KPI 指标卡',
  BAR: '柱状图',
  LINE: '折线图',
  AREA: '面积图',
  PIE: '饼图',
  SCATTER: '散点图',
  TABLE: '明细表格',
  TEXT: '文本说明卡片',
};

function renderWidgetBody(w: DashboardWidget) {
  if (w.widgetType === 'TEXT') {
    return <div className="lh-md-preview">{w.markdown || '在此展示业务看板说明'}</div>;
  }
  if (w.lastError) {
    return (
      <Alert tone="error" title="刷新失败">
        {w.lastError}
      </Alert>
    );
  }
  const qr = toQueryResult(w.lastResult, w.sql);
  if (!qr) {
    return <div className="muted" style={{ margin: 'auto' }}>点击刷新，按你的数据权限查看结果</div>;
  }
  if (w.widgetType === 'KPI') {
    const firstVal = qr.rows[0]?.[0];
    const colLabel = qr.columns[0]?.name ?? '指标值';
    return (
      <div style={{ display: 'flex', flexDirection: 'column', gap: 6, margin: 'auto 0' }}>
        <div className="muted" style={{ fontSize: 12 }}>{colLabel}</div>
        <div className="lh-kpi-big">
          {typeof firstVal === 'number' ? formatNumber(firstVal) : String(firstVal ?? '-')}
        </div>
        {qr.columns.length > 1 && qr.rows[0] ? (
          <div className="muted" style={{ fontSize: 12 }}>
            {qr.columns.slice(1, 3).map((c, idx) => `${c.name}: ${String(qr.rows[0][idx + 1] ?? '-')}`).join(' · ')}
          </div>
        ) : null}
      </div>
    );
  }
  if (w.widgetType === 'TABLE') {
    return (
      <div style={{ flex: 1, minHeight: 190 }}>
        <DataGrid
          ariaLabel={w.title}
          columns={qr.columns}
          rows={qr.rows}
          formatCell={(v, col) => formatCell(v, (col.type ?? 'string') as ColumnType)}
        />
      </div>
    );
  }
  const chartType = w.widgetType.toLowerCase() as ChartType;
  const numIdx = qr.columns.findIndex((c) => /int|double|decimal|float|numeric|bigint/i.test(c.type));
  const xIdx = qr.columns.findIndex((c) => !/int|double|decimal|float|numeric|bigint/i.test(c.type));
  return (
    <div style={{ height: 220, overflow: 'hidden' }}>
      <ResultChart
        result={qr}
        config={{ type: chartType, x: xIdx >= 0 ? xIdx : 0, y: numIdx >= 0 ? [numIdx] : [0], group: null }}
        onConfigChange={() => undefined}
      />
    </div>
  );
}

export interface DashboardCanvasProps {
  dashboard: DashboardItem;
  onUpdated: (dash: DashboardItem) => void;
  onBack: () => void;
}

export const DashboardCanvas: React.FC<DashboardCanvasProps> = ({ dashboard, onUpdated, onBack }) => {
  const savedQueries = useAppStore((s) => s.queries);
  const defaultDs = useDefaultDatasource();

  const [presentMode, setPresentMode] = useState(false);
  const [refreshingAll, setRefreshingAll] = useState(false);
  const [refreshingWid, setRefreshingWid] = useState<string | null>(null);
  const [widgetModalOpen, setWidgetModalOpen] = useState(false);
  const [wTitle, setWTitle] = useState('');
  const [wType, setWType] = useState<WidgetType>('BAR');
  const [wSpan, setWSpan] = useState('6');
  const [wQueryId, setWQueryId] = useState('');
  const [wSql, setWSql] = useState(
    'SELECT orderpriority, COUNT(*) AS order_cnt, ROUND(SUM(totalprice), 2) AS revenue FROM tpch.tiny.orders GROUP BY orderpriority ORDER BY revenue DESC',
  );
  const [wMarkdown, setWMarkdown] = useState('');
  const [wDs, setWDs] = useState(defaultDs);

  const widgets = dashboard.widgets ?? [];
  const busy = refreshingAll || refreshingWid !== null;
  const editable = dashboard.canEdit && !presentMode && !busy;

  const togglePublished = async (published: boolean) => {
    try {
      onUpdated(await analyticsApi.updateDashboard(dashboard.id, { published }));
    } catch (err) {
      toast.error('更新状态失败', safeErrMsg(err));
    }
  };

  const addWidget = async () => {
    if (!wTitle.trim()) return;
    try {
      const updated = await analyticsApi.addDashboardWidget(dashboard.id, {
        title: wTitle.trim(),
        widgetType: wType,
        colSpan: Number(wSpan) || 6,
        queryId: wQueryId || null,
        sql: wType === 'TEXT' || wQueryId ? '' : wSql,
        markdown: wType === 'TEXT' ? wMarkdown : '',
        cid: wDs.cid,
        engine: wDs.engine,
        catalog: wDs.catalog,
        schema: '',
      });
      onUpdated(updated);
      setWidgetModalOpen(false);
      setWTitle('');
      toast.success('已添加可视化组件', '点击「全部实时刷新」拉取网关实时数据');
    } catch (err) {
      toast.error('添加组件失败', safeErrMsg(err));
    }
  };

  const refreshAll = async () => {
    if (busy) return;
    setRefreshingAll(true);
    onUpdated({ ...dashboard, widgets: widgets.map(clearWidget) });
    try {
      const updated = await analyticsApi.refreshDashboard(dashboard.id);
      onUpdated(updated);
      if (updated.widgets?.some((widget) => widget.lastError)) toast.warning('部分组件未能刷新，请查看组件提示');
      else toast.success('仪表板已按你的权限刷新');
    } catch (err) {
      toast.error('刷新失败', safeErrMsg(err));
    } finally {
      setRefreshingAll(false);
    }
  };

  const refreshOne = async (wid: string) => {
    if (busy) return;
    setRefreshingWid(wid);
    onUpdated({ ...dashboard, widgets: widgets.map((w) => w.id === wid ? clearWidget(w) : w) });
    try {
      const response = await analyticsApi.refreshDashboardWidget(dashboard.id, wid);
      onUpdated(mergeWidgetRun(dashboard, response, wid));
    } catch (err) {
      toast.error('组件刷新失败', safeErrMsg(err));
    } finally {
      setRefreshingWid(null);
    }
  };

  const deleteWidget = async (wid: string) => {
    try {
      await analyticsApi.deleteDashboardWidget(dashboard.id, wid);
      onUpdated(await analyticsApi.getDashboard(dashboard.id));
      toast.success('已移除组件');
    } catch (err) {
      toast.error('删除组件失败', safeErrMsg(err));
    }
  };

  return (
    <div className="db-page">
      <PageBackHeader
        title={dashboard.name}
        subtitle={`${dashboard.description || '实时湖仓 BI 仪表板'} · ${dashboard.published ? '已发布' : '草稿'} · 更新于 ${formatDateTime(dashboard.updatedAt)}`}
        onBack={onBack}
        actions={
          <>
            {editable ? <Switch checked={dashboard.published} onChange={(v) => void togglePublished(v)} label="已发布" /> : null}
            <Button icon={presentMode ? 'minimize' : 'maximize'} onClick={() => setPresentMode((v) => !v)}>
              {presentMode ? '退出演示' : '演示模式'}
            </Button>
            {editable ? (
              <Button
                icon="plus"
                onClick={() => {
                  setWDs(defaultDs);
                  setWidgetModalOpen(true);
                }}
              >
                添加组件
              </Button>
            ) : null}
            <Button variant="primary" icon="refresh" disabled={busy || !widgets.length} loading={refreshingAll} onClick={() => void refreshAll()}>
              全部实时刷新
            </Button>
          </>
        }
      />

      <div className="db-page__body">
        {widgets.length === 0 ? (
          <EmptyState
            icon="nav-dashboards"
            title="画布尚无图表组件"
            description={editable ? '添加组件，绑定只读 SQL 或已保存查询。' : '负责人添加组件后，即可按你的权限刷新数据。'}
            actions={editable ? (
              <Button
                variant="primary"
                icon="plus"
                onClick={() => {
                  setWDs(defaultDs);
                  setWidgetModalOpen(true);
                }}
              >
                添加第一个图表组件
              </Button>
            ) : null}
          />
        ) : (
          <div className="lh-dash-grid">
            {widgets.map((w) => (
              <div
                key={w.id}
                className="lh-widget"
                style={{ gridColumn: `span ${Math.max(3, Math.min(12, w.colSpan || 6))}` }}
              >
                <div className="lh-widget__head">
                  <div className="row gap-2">
                    <strong>{w.title}</strong>
                    <Tag>{WIDGET_TYPE_LABELS[w.widgetType] ?? w.widgetType}</Tag>
                  </div>
                  <div className="row gap-1">
                    {w.lastRefreshedAt ? (
                      <span className="muted" style={{ fontSize: 11 }}>
                        {formatDateTime(w.lastRefreshedAt)}
                      </span>
                    ) : null}
                    {w.widgetType !== 'TEXT' ? (
                      <Button
                        size="small"
                        variant="ghost"
                        icon="refresh"
                        aria-label={`刷新${w.title}`}
                        disabled={busy}
                        loading={refreshingWid === w.id}
                        onClick={() => void refreshOne(w.id)}
                      />
                    ) : null}
                    {editable ? (
                      <Button size="small" variant="ghost" icon="trash" onClick={() => void deleteWidget(w.id)} />
                    ) : null}
                  </div>
                </div>
                <div className="lh-widget__body">{renderWidgetBody(w)}</div>
              </div>
            ))}
          </div>
        )}
      </div>

      <Modal
        open={widgetModalOpen}
        onClose={() => setWidgetModalOpen(false)}
        title="添加 BI 图表组件"
        width={640}
        footer={
          <>
            <Button onClick={() => setWidgetModalOpen(false)}>取消</Button>
            <Button variant="primary" disabled={!wTitle.trim()} onClick={() => void addWidget()}>
              添加到画布
            </Button>
          </>
        }
      >
        <div className="db-form-stack">
          <div className="db-form-grid">
            <Field label="组件标题" required>
              <Input value={wTitle} placeholder="例如：各优先级订单营收" onChange={(e) => setWTitle(e.target.value)} />
            </Field>
            <Field label="可视化类型">
              <Select
                aria-label="组件类型"
                value={wType}
                options={(Object.keys(WIDGET_TYPE_LABELS) as WidgetType[]).map((k) => ({
                  value: k,
                  label: WIDGET_TYPE_LABELS[k],
                }))}
                onChange={(v) => setWType(v as WidgetType)}
              />
            </Field>
          </div>
          <Field label="画布栅格宽度（12 列）">
            <Select
              aria-label="栅格宽度"
              value={wSpan}
              options={[
                { value: '4', label: '1/3 宽（4 列 · 适合 KPI 卡）' },
                { value: '6', label: '半宽（6 列 · 适合双列图表）' },
                { value: '8', label: '2/3 宽（8 列）' },
                { value: '12', label: '整行全宽（12 列 · 适合明细表）' },
              ]}
              onChange={setWSpan}
            />
          </Field>
          {wType === 'TEXT' ? (
            <Field label="说明文本">
              <Textarea value={wMarkdown} placeholder="支持多行业务口径与数据更新说明…" onChange={(e) => setWMarkdown(e.target.value)} />
            </Field>
          ) : (
            <>
              {!wQueryId ? <Field label="数据源">
                <DatasourcePicker value={`${wDs.cid}::${wDs.catalog}`} onChange={setWDs} />
              </Field> : null}
              {savedQueries.length > 0 ? (
                <Field label="关联已保存查询（选填）">
                  <Select
                    aria-label="导入已保存查询"
                    value={wQueryId}
                    options={[
                      { value: '', label: '手动编写 SQL' },
                      ...savedQueries.map((q) => ({ value: q.id, label: q.name })),
                    ]}
                    onChange={setWQueryId}
                  />
                </Field>
              ) : null}
              {wQueryId ? <p className="muted">刷新时使用关联查询的当前版本和数据源，查看者需要该查询及底表的读取权限。</p> : <Field label="组件只读 SQL" required>
                <Textarea
                  value={wSql}
                  style={{ fontFamily: 'var(--db-mono)', minHeight: 110 }}
                  onChange={(e) => setWSql(e.target.value)}
                />
              </Field>}
            </>
          )}
        </div>
      </Modal>
    </div>
  );
};
