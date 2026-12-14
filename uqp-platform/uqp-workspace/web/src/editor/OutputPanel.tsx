import React, { useMemo, useState } from 'react';
import {
  Button,
  DataGrid,
  Dropdown,
  Field,
  IconButton,
  Input,
  Menu,
  MenuItem,
  Modal,
  Segmented,
  Select,
  Spinner,
  Textarea,
  toast,
} from '../components';
import { getWorkspaceBackend } from '../api/backend';
import { lakehouseApi, type DashboardItem, type WidgetType } from '../api/lakehouseApi';
import { describeGatewayError } from '../api/gatewayErrors';
import type { ColumnType, QueryError } from '../api/WorkspaceBackend';
import { Icon } from '../icons/Icon';
import { copyText, downloadText, formatCell, formatDuration, formatNumber, toCsv, toJson, toTsv } from '../lib/format';
import { useAppStore } from '../store/appStore';
import type { EditorTab } from '../store/types';
import type { DownloadFormat } from './EditorToolbar';
import { ResultChart } from './ResultChart';

const cx = (...parts: Array<string | false | null | undefined>) => parts.filter(Boolean).join(' ');

export interface OutputPanelProps {
  tab: EditorTab;
  collapsed: boolean;
  onToggleCollapse: () => void;
  onClose: () => void;
  onRun: () => void;
}

export const OutputPanel: React.FC<OutputPanelProps> = ({ tab, collapsed, onToggleCollapse, onClose, onRun }) => {
  const setTabRun = useAppStore((s) => s.setTabRun);
  const updateTab = useAppStore((s) => s.updateTab);
  const navigate = useAppStore((s) => s.navigate);
  const warehouses = useAppStore((s) => s.warehouses);
  const capabilities = useAppStore((s) => s.capabilities);
  const { run } = tab;
  const [busy, setBusy] = useState(false);
  const [pinModalOpen, setPinModalOpen] = useState(false);
  const [dashboards, setDashboards] = useState<DashboardItem[]>([]);
  const [selectedDashId, setSelectedDashId] = useState('');
  const [newDashName, setNewDashName] = useState('');
  const [widgetTitle, setWidgetTitle] = useState('');
  const [widgetType, setWidgetType] = useState<WidgetType>('BAR');
  const [alertModalOpen, setAlertModalOpen] = useState(false);
  const [alertName, setAlertName] = useState('');
  const [alertThreshold, setAlertThreshold] = useState('0');
  const [alertOperator, setAlertOperator] = useState<'GT' | 'GTE' | 'LT' | 'LTE' | 'EQ' | 'ROW_COUNT_GT'>('GT');
  const [ddlModalOpen, setDdlModalOpen] = useState(false);
  const [ddlReason, setDdlReason] = useState('');
  const [exportModal, setExportModal] = useState<{ executionId: string; format: DownloadFormat; rowCount: number; limit: number } | null>(null);
  const [exportReason, setExportReason] = useState('');

  const submitDdlApproval = async () => {
    const wh = warehouses.find((w) => w.id === tab.warehouseId);
    const sqlText = (run.executedSql || tab.sql).trim();
    if (!sqlText) return;
    setBusy(true);
    try {
      const created = await lakehouseApi.submitApproval({
        kind: 'TABLE_DDL',
        title: `表变更申请 · ${tab.title || 'SQL 语句'}`,
        reason: ddlReason.trim() || '生产表结构/属性变更申请',
        payload: {
          engine: wh?.engine ?? 'TRINO',
          cid: wh?.cid ?? '',
          catalog: tab.catalog,
          schema: tab.schema,
          sql: sqlText,
        },
      });
      setDdlModalOpen(false);
      setDdlReason('');
      toast.success('已提交表变更审批', `单号 ${created.id}，获批后可一键凭票执行`);
      navigate('approvals', { tab: 'mine' });
    } catch (err) {
      toast.error('提交表变更审批失败', err instanceof Error ? err.message : '请稍后重试');
    } finally {
      setBusy(false);
    }
  };

  const submitExportApproval = async () => {
    if (!exportModal) return;
    setBusy(true);
    try {
      const created = await lakehouseApi.submitApproval({
        kind: 'DATA_EXPORT',
        title: `数据出湖申请 · ${tab.title || exportModal.executionId}`,
        reason: exportReason.trim() || `导出 ${exportModal.rowCount} 行查询结果`,
        payload: {
          statementId: exportModal.executionId,
          format: exportModal.format,
        },
      });
      setExportModal(null);
      setExportReason('');
      toast.success('已提交数据出湖审批', `单号 ${created.id}，获批后可在「审批与主体」凭票下载`);
      navigate('approvals', { tab: 'mine' });
    } catch (err) {
      toast.error('提交出湖审批失败', err instanceof Error ? err.message : '请稍后重试');
    } finally {
      setBusy(false);
    }
  };

  const openPinModal = async () => {
    setWidgetTitle(tab.title || 'SQL 图表组件');
    setWidgetType(run.view === 'chart' ? (run.chart.type.toUpperCase() as WidgetType) : 'TABLE');
    setNewDashName('');
    setPinModalOpen(true);
    if (getWorkspaceBackend().mode === 'http') {
      try {
        const list = await lakehouseApi.listDashboards();
        setDashboards(list);
        setSelectedDashId(list[0]?.id ?? '__new__');
      } catch {
        setDashboards([]);
        setSelectedDashId('__new__');
      }
    }
  };

  const confirmPinToDashboard = async () => {
    setBusy(true);
    try {
      let targetDashId = selectedDashId;
      const wh = warehouses.find((w) => w.id === tab.warehouseId);
      if (getWorkspaceBackend().mode === 'http') {
        if (!targetDashId || targetDashId === '__new__') {
          const created = await lakehouseApi.createDashboard({
            name: newDashName.trim() || `${tab.title} 看板`,
            description: '由 SQL 编辑器一键固定创建',
          });
          targetDashId = created.id;
        }
        await lakehouseApi.addDashboardWidget(targetDashId, {
          title: widgetTitle.trim() || tab.title,
          widgetType,
          colSpan: widgetType === 'KPI' ? 4 : 6,
          queryId: tab.queryId,
          sql: run.executedSql || tab.sql,
          cid: wh?.cid ?? '',
          engine: wh?.engine ?? 'TRINO',
          catalog: tab.catalog,
          schema: tab.schema,
        });
      }
      setPinModalOpen(false);
      toast.success('已真实添加到 BI 仪表板', '可前往「仪表板」查看并实时刷新');
      navigate('dashboards', { id: targetDashId });
    } catch (err) {
      toast.error('添加至仪表板失败', err instanceof Error ? err.message : '请稍后重试');
    } finally {
      setBusy(false);
    }
  };

  const confirmCreateAlert = async () => {
    setBusy(true);
    try {
      const wh = warehouses.find((w) => w.id === tab.warehouseId);
      if (getWorkspaceBackend().mode === 'http') {
        await lakehouseApi.createAlert({
          name: alertName.trim() || `${tab.title} 监控告警`,
          sql: run.executedSql || tab.sql,
          queryId: tab.queryId,
          cid: wh?.cid ?? '',
          engine: wh?.engine ?? 'TRINO',
          catalog: tab.catalog,
          schema: tab.schema,
          valueColumn: result?.columns[0]?.name ?? '',
          operator: alertOperator,
          threshold: Number(alertThreshold) || 0,
          severity: 'WARNING',
        });
      }
      setAlertModalOpen(false);
      toast.success('已创建真实 SQL 告警规则', '可在「SQL 告警」中立即触发检测');
      navigate('alerts');
    } catch (err) {
      toast.error('创建告警失败', err instanceof Error ? err.message : '请稍后重试');
    } finally {
      setBusy(false);
    }
  };

  const renderErrorBox = (error: QueryError, compact = false) => {
    const guidance = describeGatewayError(error);
    return (
      <div className="db-output__error" style={compact ? { marginBottom: 8 } : undefined}>
        <div style={{ fontWeight: 600, marginBottom: 4 }}>
          {guidance.title} · 第 {error.statementIndex + 1} 条语句
          {error.line > 0 ? `（第 ${error.line} 行，第 ${error.column} 列）` : ''}
        </div>
        <div style={{ marginBottom: 6 }}>{guidance.detail}</div>
        <div className="muted" style={{ fontSize: 12, marginBottom: 8 }}>
          建议：{guidance.suggestion}
        </div>
        <div className="row gap-2">
          {guidance.retryable ? (
            <Button size="small" icon="play" onClick={onRun}>
              稍后重试
            </Button>
          ) : null}
          {guidance.canToggleReadOnly ? (
            <Button
              size="small"
              onClick={() => {
                updateTab(tab.id, { readOnly: false });
                toast.warning('已关闭只读保护模式', '当前标签页现允许写语句执行，请确认目标库权限。');
              }}
            >
              关闭只读保护并允许写入
            </Button>
          ) : null}
          {guidance.code === 'DDL_APPROVAL_REQUIRED' ? (
            <Button
              size="small"
              variant="primary"
              icon="shield"
              onClick={() => {
                setDdlReason('');
                setDdlModalOpen(true);
              }}
            >
              发起表变更审批
            </Button>
          ) : null}
          {guidance.actionRoute && guidance.actionLabel ? (
            <Button size="small" variant="primary" onClick={() => navigate(guidance.actionRoute!)}>
              {guidance.actionLabel}
            </Button>
          ) : null}
        </div>
      </div>
    );
  };

  const result = run.results[run.activeResult] ?? run.results[0];
  const warehouse = warehouses.find((w) => w.id === tab.warehouseId);
  const totalRows = run.results.reduce((sum, item) => sum + item.rowCount, 0);

  const exportRows = useMemo(() => {
    if (!result) return [];
    if (!run.sort) return result.rows;
    const { column, dir } = run.sort;
    const factor = dir === 'asc' ? 1 : -1;
    return [...result.rows].sort((a, b) => {
      const av = a[column];
      const bv = b[column];
      if (av === bv) return 0;
      if (av === null || av === undefined) return 1;
      if (bv === null || bv === undefined) return -1;
      if (typeof av === 'number' && typeof bv === 'number') return (av - bv) * factor;
      return String(av).localeCompare(String(bv)) * factor;
    });
  }, [result, run.sort]);

  const copyResult = async () => {
    if (!result) return;
    const ok = await copyText(toTsv(result.columns.map((column) => column.name), exportRows));
    if (ok) toast.success('已复制到剪贴板', `共 ${formatNumber(result.rowCount)} 行（TSV 格式）`);
    else toast.error('复制失败', '当前浏览器不允许访问剪贴板。');
  };

  const downloadResult = async (format: DownloadFormat) => {
    if (!result) return;
    const backend = getWorkspaceBackend();
    if (result.executionId && backend.downloadUrl) {
      const url = backend.downloadUrl(result.executionId, format);
      try {
        const resp = await fetch(url, { credentials: 'same-origin' });
        if (!resp.ok) {
          const text = await resp.text();
          let parsed: Record<string, unknown> = {};
          try {
            parsed = JSON.parse(text) as Record<string, unknown>;
          } catch {
            // ignore non-JSON
          }
          if (resp.status === 403 && parsed.code === 'EXPORT_APPROVAL_REQUIRED') {
            setExportReason('');
            setExportModal({
              executionId: result.executionId,
              format,
              rowCount: Number(parsed.rowCount ?? result.rowCount),
              limit: Number(parsed.exportFreeRowLimit ?? 1000),
            });
            return;
          }
          toast.error('服务端导出被拦截', String(parsed.message ?? `HTTP ${resp.status}`));
          return;
        }
        const blob = await resp.blob();
        const objUrl = URL.createObjectURL(blob);
        const link = document.createElement('a');
        link.href = objUrl;
        link.download = `uqp-${result.executionId}.${format}`;
        document.body.appendChild(link);
        link.click();
        link.remove();
        URL.revokeObjectURL(objUrl);
        toast.success('已完成服务端受审计导出', `${format.toUpperCase()} 格式${format === 'csv' ? '（含 UTF-8 BOM）' : ''}，导出行为已计入审计日志。`);
      } catch (err) {
        toast.error('导出失败', err instanceof Error ? err.message : '网络请求异常');
      }
      return;
    }
    const names = result.columns.map((column) => column.name);
    const base = `${tab.title.replace(/[^\u4e00-\u9fa5\w.-]+/g, '_') || '查询结果'}`;
    if (format === 'csv') downloadText(`${base}.csv`, toCsv(names, exportRows), 'text/csv;charset=utf-8');
    if (format === 'json') downloadText(`${base}.json`, toJson(names, exportRows), 'application/json;charset=utf-8');
    if (format === 'tsv') downloadText(`${base}.tsv`, toTsv(names, exportRows), 'text/tab-separated-values;charset=utf-8');
    toast.success('已开始下载', `${base}.${format}`);
  };

  const body = () => {
    if (run.phase === 'starting-warehouse') {
      return (
        <div className="db-output__state">
          <Spinner size={20} />
          <div>正在启动 {warehouse?.name ?? '数据源引擎'}…</div>
          <div className="muted">引擎就绪后将自动执行当前查询。</div>
        </div>
      );
    }
    if (run.phase === 'running') {
      return (
        <div className="db-output__state">
          <Spinner size={20} />
          <div>正在执行查询…</div>
          <div className="muted">{run.executedSql.split('\n')[0]?.slice(0, 80)}</div>
        </div>
      );
    }
    if (run.phase === 'idle') {
      return (
        <div className="db-output__state">
          <Icon name="play-circle" size={28} />
          <div>运行 SQL 后在此查看结果</div>
          <Button size="small" icon="play" onClick={onRun}>
            运行查询
          </Button>
        </div>
      );
    }
    if (run.phase === 'cancelled') {
      return (
        <div className="db-output__state">
          <Icon name="cancel-circle" size={24} />
          <div>查询已取消</div>
          <div className="muted">本次执行未返回结果集。</div>
        </div>
      );
    }
    if (run.phase === 'error' && run.error && !result) {
      return renderErrorBox(run.error, false);
    }
    if (!result) {
      return (
        <div className="db-output__state">
          <Icon name="table" size={24} />
          <div>暂无查询结果</div>
        </div>
      );
    }
    const partialErrorBanner = run.phase === 'error' && run.error ? renderErrorBox(run.error, true) : null;
    if (run.view === 'chart') {
      return (
        <>
          {partialErrorBanner}
          <ResultChart
            result={result}
            config={run.chart}
            onConfigChange={(chart) => setTabRun(tab.id, { chart })}
          />
        </>
      );
    }
    return (
      <>
        {partialErrorBanner}
        <DataGrid
          ariaLabel="查询结果表格"
          columns={result.columns}
          rows={result.rows}
          sort={run.sort}
          onSortChange={(sort) => setTabRun(tab.id, { sort, selectedRow: null })}
          selectedRow={run.selectedRow}
          onRowClick={(index) => setTabRun(tab.id, { selectedRow: run.selectedRow === index ? null : index })}
          formatCell={(value, column) => formatCell(value, (column.type ?? 'string') as ColumnType)}
          emptyText="本次查询未返回任何数据行。"
        />
      </>
    );
  };

  return (
    <section className="db-output" aria-label="查询输出">
      <div className="db-output__header">
        <span className="db-output__title">执行结果</span>
        {run.results.length > 1 ? (
          <div className="db-output__statements" role="tablist" aria-label="多语句结果切换">
            {run.results.map((item, index) => (
              <button
                key={item.statementIndex}
                type="button"
                role="tab"
                aria-selected={index === run.activeResult}
                className={cx('db-output__stmt', index === run.activeResult && 'db-output__stmt--active')}
                onClick={() => setTabRun(tab.id, { activeResult: index, selectedRow: null, sort: null })}
              >
                结果 {index + 1}
                <span className="muted">{formatNumber(item.rowCount)}</span>
              </button>
            ))}
          </div>
        ) : null}
        <div className="db-output__spacer" />
        {result && (run.phase === 'success' || run.phase === 'error') ? (
          <Segmented
            ariaLabel="结果视图切换"
            options={[
              { value: 'grid', label: '表格', icon: 'table' },
              { value: 'chart', label: '图表', icon: 'chart-bar' },
            ]}
            value={run.view}
            onChange={(view) => setTabRun(tab.id, { view: view as 'grid' | 'chart' })}
          />
        ) : null}
        <IconButton
          icon={collapsed ? 'chevron-up' : 'chevron-down'}
          label={collapsed ? '展开结果面板' : '折叠结果面板'}
          onClick={onToggleCollapse}
        />
        <IconButton icon="close" label="关闭结果面板" onClick={onClose} />
      </div>

      {collapsed ? null : (
        <>
          <div className="db-output__body">
            <div className="db-output__content">{body()}</div>
          </div>
          {(run.phase === 'success' || run.phase === 'error') && result ? (
            <div className="db-output__footer">
              <span className="db-output__footer-stat">
                <Icon name="table" size={14} />
                共 {formatNumber(result.rowCount)} 行
                {result.truncated ? ` · 已截断至 ${formatNumber(tab.limit)} 行` : ''}
                {run.results.length > 1 ? ` · 共 ${run.results.length} 条语句累计 ${formatNumber(totalRows)} 行` : ''}
              </span>
              <span className="db-output__footer-stat">
                <Icon name="clock" size={14} />
                {formatDuration(run.durationMs)}
              </span>
              <span className="db-output__footer-stat">
                <Icon name="database" size={14} />
                {tab.catalog}.{tab.schema}
              </span>
              <div className="db-output__footer-actions">
                <Dropdown
                  align="end"
                  trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
                    <Button size="small" variant="ghost" icon="download" aria-expanded={expanded} aria-haspopup={haspopup}>
                      导出
                    </Button>
                  )}
                >
                  <Menu>
                    <MenuItem icon="file-text" label="CSV（Excel 兼容）" onSelect={() => void downloadResult('csv')} />
                    <MenuItem icon="code" label="JSON" onSelect={() => void downloadResult('json')} />
                    <MenuItem icon="table" label="TSV" onSelect={() => void downloadResult('tsv')} />
                  </Menu>
                </Dropdown>
                <Button size="small" variant="ghost" icon="copy" onClick={() => void copyResult()}>
                  复制
                </Button>
                {capabilities.dashboards ? (
                  <>
                    <Button size="small" variant="ghost" icon="dashboard" loading={busy} onClick={() => void openPinModal()}>
                      加入仪表板
                    </Button>
                    <Button
                      size="small"
                      variant="ghost"
                      icon="bell"
                      onClick={() => {
                        setAlertName(`${tab.title} 阈值告警`);
                        setAlertModalOpen(true);
                      }}
                    >
                      创建告警
                    </Button>
                  </>
                ) : null}
              </div>
            </div>
          ) : null}
        </>
      )}
      <Modal
        open={pinModalOpen}
        onClose={() => setPinModalOpen(false)}
        title="将当前查询加入 BI 仪表板"
        footer={
          <>
            <Button onClick={() => setPinModalOpen(false)}>取消</Button>
            <Button variant="primary" loading={busy} onClick={() => void confirmPinToDashboard()}>
              确认加入并前往查看
            </Button>
          </>
        }
      >
        <div className="db-form-stack">
          <Field label="目标仪表板">
            <Select
              aria-label="选择目标仪表板"
              value={selectedDashId}
              options={[
                ...dashboards.map((d) => ({ value: d.id, label: d.name })),
                { value: '__new__', label: '+ 新建仪表板' },
              ]}
              onChange={setSelectedDashId}
            />
          </Field>
          {selectedDashId === '__new__' || dashboards.length === 0 ? (
            <Field label="新仪表板名称" required>
              <Input
                value={newDashName}
                placeholder="例如：核心营收实时监控看板"
                onChange={(e) => setNewDashName(e.target.value)}
              />
            </Field>
          ) : null}
          <Field label="组件标题" required>
            <Input value={widgetTitle} onChange={(e) => setWidgetTitle(e.target.value)} />
          </Field>
          <Field label="可视化类型">
            <Select
              aria-label="组件类型"
              value={widgetType}
              options={[
                { value: 'KPI', label: 'KPI 指标卡' },
                { value: 'BAR', label: '柱状图' },
                { value: 'LINE', label: '折线图' },
                { value: 'AREA', label: '面积图' },
                { value: 'PIE', label: '饼图' },
                { value: 'TABLE', label: '明细表格' },
              ]}
              onChange={(v) => setWidgetType(v as WidgetType)}
            />
          </Field>
        </div>
      </Modal>

      <Modal
        open={alertModalOpen}
        onClose={() => setAlertModalOpen(false)}
        title="基于当前 SQL 创建告警规则"
        footer={
          <>
            <Button onClick={() => setAlertModalOpen(false)}>取消</Button>
            <Button variant="primary" loading={busy} onClick={() => void confirmCreateAlert()}>
              保存告警规则
            </Button>
          </>
        }
      >
        <div className="db-form-stack">
          <Field label="告警名称" required>
            <Input value={alertName} onChange={(e) => setAlertName(e.target.value)} />
          </Field>
          <div className="db-form-grid">
            <Field label="比较条件">
              <Select
                aria-label="比较条件"
                value={alertOperator}
                options={[
                  { value: 'GT', label: '首行数值 大于 (>)' },
                  { value: 'GTE', label: '首行数值 大于等于 (>=)' },
                  { value: 'LT', label: '首行数值 小于 (<)' },
                  { value: 'LTE', label: '首行数值 小于等于 (<=)' },
                  { value: 'EQ', label: '首行数值 等于 (=)' },
                  { value: 'ROW_COUNT_GT', label: '返回总行数 大于' },
                ]}
                onChange={(v) => setAlertOperator(v as typeof alertOperator)}
              />
            </Field>
            <Field label="告警阈值">
              <Input type="number" value={alertThreshold} onChange={(e) => setAlertThreshold(e.target.value)} />
            </Field>
          </div>
        </div>
      </Modal>
      <Modal
        open={ddlModalOpen}
        onClose={() => setDdlModalOpen(false)}
        title="发起生产表变更（DDL / Iceberg）审批"
        width={620}
        footer={
          <>
            <Button onClick={() => setDdlModalOpen(false)}>取消</Button>
            <Button variant="primary" loading={busy} onClick={() => void submitDdlApproval()}>
              提交审批申请
            </Button>
          </>
        }
      >
        <div className="db-form-stack">
          <div className="muted" style={{ fontSize: 12 }}>
            提交后将对 SQL 载荷计算 SHA-256 防篡改摘要；审批通过后您可在「审批与主体」一键凭票执行（支持 Iceberg 列演进、分区演进、分支与快照回滚）。
          </div>
          <Field label="待审批 SQL 语句">
            <pre className="db-sqlblock" style={{ maxHeight: 180 }}>
              {(run.executedSql || tab.sql).trim()}
            </pre>
          </Field>
          <Field label="变更原因与回滚说明" required>
            <Textarea
              value={ddlReason}
              placeholder="例如：为订单表新增渠道字段并调整 Iceberg 分区策略，必要时可回滚至变更前快照"
              onChange={(e) => setDdlReason(e.target.value)}
            />
          </Field>
        </div>
      </Modal>

      <Modal
        open={exportModal !== null}
        onClose={() => setExportModal(null)}
        title="大批量数据出湖审批"
        footer={
          <>
            <Button onClick={() => setExportModal(null)}>取消</Button>
            <Button variant="primary" loading={busy} onClick={() => void submitExportApproval()}>
              提交出湖审批
            </Button>
          </>
        }
      >
        {exportModal ? (
          <div className="db-form-stack">
            <div className="muted" style={{ fontSize: 12 }}>
              当前查询结果共 <strong>{formatNumber(exportModal.rowCount)}</strong> 行，超过免审批直出阈值（{formatNumber(exportModal.limit)} 行）。提交审批获批后，可凭一次性票据下载 <code>{exportModal.format.toUpperCase()}</code> 文件并全程记入 OAuth2 审计日志。
            </div>
            <Field label="数据用途与出湖理由" required>
              <Textarea
                value={exportReason}
                placeholder="例如：月度财务对账留档，仅限内部加密网盘保存"
                onChange={(e) => setExportReason(e.target.value)}
              />
            </Field>
          </div>
        ) : null}
      </Modal>
    </section>
  );
};
