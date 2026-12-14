import React, { useCallback, useEffect, useMemo, useState } from 'react';
import { lakehouseApi, type AlertEventItem, type AlertItem } from '../api/lakehouseApi';
import {
  Button,
  EmptyState,
  Field,
  Input,
  Modal,
  SearchInput,
  Select,
  Spinner,
  Switch,
  Tabs,
  Tag,
  Textarea,
  toast,
} from '../components';
import { formatDateTime, formatDuration } from '../lib/format';
import { useAppStore } from '../store/appStore';
import {
  DatasourcePicker,
  FavoriteStarButton,
  FilterChip,
  KpiStrip,
  RunStatusTag,
  safeErrMsg,
  useDefaultDatasource,
} from './lakehouse/shared';

const OP_LABEL: Record<string, string> = {
  GT: '大于 (>)',
  GTE: '大于等于 (>=)',
  LT: '小于 (<)',
  LTE: '小于等于 (<=)',
  EQ: '等于 (=)',
  NEQ: '不等于 (!=)',
  ROW_COUNT_GT: '返回行数大于',
};

export const AlertsPage: React.FC = () => {
  const navParams = useAppStore((s) => s.navParams);
  const setNavParam = useAppStore((s) => s.setNavParam);
  const defaultDs = useDefaultDatasource();

  const [tab, setTab] = useState<'rules' | 'events'>('rules');
  const [alerts, setAlerts] = useState<AlertItem[]>([]);
  const [events, setEvents] = useState<AlertEventItem[]>([]);
  const [loading, setLoading] = useState(true);
  const [search, setSearch] = useState('');
  const [onlyTriggered, setOnlyTriggered] = useState(false);
  const [onlyFavorite, setOnlyFavorite] = useState(false);
  const [evaluatingId, setEvaluatingId] = useState<string | null>(null);

  const [modalOpen, setModalOpen] = useState(false);
  const [editingId, setEditingId] = useState<string | null>(null);
  const [name, setName] = useState('');
  const [desc, setDesc] = useState('');
  const [sql, setSql] = useState('SELECT COUNT(*) AS cnt FROM tpch.tiny.orders WHERE orderstatus = \'F\'');
  const [ds, setDs] = useState(defaultDs);
  const [valueColumn, setValueColumn] = useState('cnt');
  const [operator, setOperator] = useState<AlertItem['operator']>('GT');
  const [threshold, setThreshold] = useState('100');
  const [severity, setSeverity] = useState<AlertItem['severity']>('WARNING');
  const [cron, setCron] = useState('0 */1 * * *');
  const [webhookUrl, setWebhookUrl] = useState('');
  const [enabled, setEnabled] = useState(true);

  const loadAll = useCallback(async () => {
    setLoading(true);
    try {
      const [a, e] = await Promise.all([lakehouseApi.listAlerts(), lakehouseApi.listAllAlertEvents(100)]);
      setAlerts(a.map((alert) => ({ ...alert, state: 'UNKNOWN', lastValue: null })));
      setEvents(e);
    } catch (err) {
      toast.error('加载告警数据失败', safeErrMsg(err));
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    void loadAll();
  }, [loadAll]);

  useEffect(() => {
    if (navParams.filter === 'create') {
      setEditingId(null);
      setDs(defaultDs);
      setModalOpen(true);
      setNavParam('filter', undefined);
    }
  }, [navParams.filter, defaultDs, setNavParam]);

  const filtered = useMemo(() => {
    const q = search.trim().toLowerCase();
    return alerts.filter((a) => {
      if (onlyTriggered && a.state !== 'TRIGGERED') return false;
      if (onlyFavorite && !a.favorite) return false;
      if (!q) return true;
      return a.name.toLowerCase().includes(q) || a.sql.toLowerCase().includes(q) || a.owner.toLowerCase().includes(q);
    });
  }, [alerts, search, onlyTriggered, onlyFavorite]);

  const openEdit = (a: AlertItem) => {
    setEditingId(a.id);
    setName(a.name);
    setDesc(a.description);
    setSql(a.sql);
    setDs({ cid: a.cid, engine: a.engine, catalog: a.catalog });
    setValueColumn(a.valueColumn);
    setOperator(a.operator);
    setThreshold(String(a.threshold));
    setSeverity(a.severity);
    setCron(a.scheduleCron);
    setWebhookUrl(a.webhookUrl);
    setEnabled(a.enabled);
    setModalOpen(true);
  };

  const saveAlert = async () => {
    if (!name.trim() || !sql.trim()) return;
    const body = {
      name: name.trim(),
      description: desc.trim(),
      sql: sql.trim(),
      cid: ds.cid,
      engine: ds.engine,
      catalog: ds.catalog,
      schema: '',
      valueColumn: valueColumn.trim(),
      operator,
      threshold: Number(threshold) || 0,
      severity,
      scheduleCron: cron.trim(),
      webhookUrl: webhookUrl.trim(),
      enabled,
    };
    try {
      if (editingId) {
        await lakehouseApi.updateAlert(editingId, body);
        toast.success('已更新告警规则', name);
      } else {
        await lakehouseApi.createAlert(body);
        toast.success('已创建 SQL 告警规则', name);
      }
      setModalOpen(false);
      await loadAll();
    } catch (err) {
      toast.error('保存告警失败', safeErrMsg(err));
    }
  };

  const runEvaluate = async (a: AlertItem) => {
    setEvaluatingId(a.id);
    setAlerts((prev) => prev.map((item) => item.id === a.id ? { ...item, state: 'UNKNOWN', lastValue: null } : item));
    try {
      const res = await lakehouseApi.evaluateAlert(a.id);
      setAlerts((prev) => prev.map((item) => item.id === a.id
        ? { ...item, ...res.alert, state: res.state, lastValue: res.observedValue }
        : item));
      if (res.state === 'TRIGGERED') {
        toast.warning('本次检测已触发告警');
      } else if (res.state === 'OK') {
        toast.success('本次检测正常');
      } else {
        toast.error('本次检测异常，请检查指标和数据权限');
      }
      setEvents(await lakehouseApi.listAllAlertEvents(100));
    } catch (err) {
      toast.error('执行检测失败', safeErrMsg(err));
    } finally {
      setEvaluatingId(null);
    }
  };

  return (
    <div className="db-page">
      <header className="db-page__header">
        <div className="db-page__title-group">
          <h1 className="db-page__title">SQL 监控告警</h1>
          <p className="db-page__subtitle">点击「立即检测」按你的数据权限查看指标。观测值仅在当前页面显示，历史记录只显示检测操作。</p>
        </div>
        <div className="db-page__actions">
          <Button icon="refresh" onClick={() => void loadAll()}>
            刷新
          </Button>
          <Button
            variant="primary"
            icon="plus"
            onClick={() => {
              setEditingId(null);
              setName('');
              setDesc('');
              setDs(defaultDs);
              setModalOpen(true);
            }}
          >
            新建告警规则
          </Button>
        </div>
      </header>

      <div className="db-page__body">
        <KpiStrip
          items={[
            { label: '告警规则总数', value: alerts.length },
            { label: '本页检测触发', value: alerts.filter((a) => a.state === 'TRIGGERED').length },
            { label: '本页检测正常', value: alerts.filter((a) => a.state === 'OK').length },
            { label: '近期检测次数', value: events.length },
          ]}
        />

        <div className="db-tabsline" style={{ marginBottom: 14 }}>
          <Tabs
            value={tab}
            onChange={(id) => setTab(id as 'rules' | 'events')}
            tabs={[
              { id: 'rules', label: `告警规则（${alerts.length}）` },
              { id: 'events', label: `检测记录（${events.length}）` },
            ]}
          />
        </div>

        {loading ? (
          <div style={{ padding: 48, textAlign: 'center' }}>
            <Spinner size={24} label="正在加载告警…" />
          </div>
        ) : tab === 'rules' ? (
          <>
            <div className="lh-filterbar">
              <div style={{ width: 280 }}>
                <SearchInput value={search} placeholder="搜索告警名称或 SQL…" onChange={setSearch} />
              </div>
              <FilterChip active={onlyTriggered} onClick={() => setOnlyTriggered((v) => !v)}>
                仅看已触发
              </FilterChip>
              <FilterChip active={onlyFavorite} onClick={() => setOnlyFavorite((v) => !v)}>
                仅看收藏
              </FilterChip>
            </div>
            {filtered.length === 0 ? (
              <EmptyState
                icon="nav-alerts"
                title="暂无 SQL 告警规则"
                description="为关键业务指标配置 SQL 告警规则，支持一键实时拉取网关指标并记录触发审计。"
                actions={
                  <Button variant="primary" icon="plus" onClick={() => setModalOpen(true)}>
                    新建告警规则
                  </Button>
                }
              />
            ) : (
              <div className="db-table-scroll">
                <table className="db-table">
                  <thead>
                    <tr>
                      <th>告警名称</th>
                      <th>状态</th>
                      <th>判断条件</th>
                      <th>本次观测值</th>
                      <th>级别</th>
                      <th>引擎</th>
                      <th>最近检测</th>
                      <th style={{ textAlign: 'right' }}>操作</th>
                    </tr>
                  </thead>
                  <tbody>
                    {filtered.map((a) => (
                      <tr key={a.id}>
                        <td>
                          <div className="db-namecell">
                            {a.canEdit ? <FavoriteStarButton
                              active={a.favorite}
                              onClick={async () => {
                                await lakehouseApi.updateAlert(a.id, { favorite: !a.favorite });
                                await loadAll();
                              }}
                            /> : null}
                            <div className="db-namecell__text">
                              {a.canEdit
                                ? <button type="button" className="db-namecell__link" onClick={() => openEdit(a)}>{a.name}</button>
                                : <strong>{a.name}</strong>}
                              <span className="db-sqlpreview">{a.sql}</span>
                            </div>
                          </div>
                        </td>
                        <td>
                          {a.state === 'UNKNOWN' ? <Tag>待检测</Tag> : <RunStatusTag status={a.state} />}
                        </td>
                        <td className="db-nowrap">
                          {a.valueColumn || '首列'} {OP_LABEL[a.operator] ?? a.operator} {a.threshold}
                        </td>
                        <td>
                          <strong>{a.lastValue ?? '-'}</strong>
                        </td>
                        <td>
                          <RunStatusTag status={a.severity} />
                        </td>
                        <td>
                          <Tag>{a.engine}</Tag>
                        </td>
                        <td className="db-nowrap">{a.lastCheckedAt ? formatDateTime(a.lastCheckedAt) : '未检测'}</td>
                        <td style={{ textAlign: 'right' }} className="db-nowrap">
                          <Button
                            size="small"
                            variant="primary"
                            icon="play"
                            loading={evaluatingId === a.id}
                            disabled={evaluatingId !== null}
                            onClick={() => void runEvaluate(a)}
                          >
                            立即检测
                          </Button>{' '}
                          {a.canEdit ? <Button size="small" variant="ghost" icon="edit" onClick={() => openEdit(a)} /> : null}{' '}
                          {a.canDelete ? <Button
                            size="small"
                            variant="ghost"
                            icon="trash"
                            onClick={async () => {
                              await lakehouseApi.deleteAlert(a.id);
                              toast.success('已删除告警规则', a.name);
                              await loadAll();
                            }}
                          /> : null}
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            )}
          </>
        ) : events.length === 0 ? (
          <EmptyState icon="history" title="暂无告警检测记录" description="在告警规则列表点击「立即检测」即可产生实时检测流水。" />
        ) : (
          <div className="db-table-scroll">
            <table className="db-table">
              <thead>
                <tr>
                  <th>检测时间</th>
                  <th>告警 ID</th>
                  <th>耗时</th>
                  <th>触发人</th>
                </tr>
              </thead>
              <tbody>
                {events.map((ev) => (
                  <tr key={ev.id}>
                    <td className="db-nowrap">{formatDateTime(ev.createdAt)}</td>
                    <td className="db-nowrap">{ev.alertId}</td>
                    <td className="db-nowrap">{formatDuration(ev.durationMs)}</td>
                    <td>{ev.triggeredBy}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </div>

      <Modal
        open={modalOpen}
        onClose={() => setModalOpen(false)}
        title={editingId ? '编辑 SQL 告警规则' : '新建 SQL 告警规则'}
        width={640}
        footer={
          <>
            <Button onClick={() => setModalOpen(false)}>取消</Button>
            <Button variant="primary" disabled={!name.trim() || !sql.trim()} onClick={() => void saveAlert()}>
              保存规则
            </Button>
          </>
        }
      >
        <div className="db-form-stack">
          <Field label="告警名称" required>
            <Input value={name} placeholder="例如：异常订单数超阈值告警" onChange={(e) => setName(e.target.value)} />
          </Field>
          <Field label="数据源" required>
            <DatasourcePicker value={`${ds.cid}::${ds.catalog}`} onChange={setDs} />
          </Field>
          <Field label="监控指标 SQL（只读）" required>
            <Textarea
              value={sql}
              style={{ fontFamily: 'var(--db-mono)', minHeight: 96 }}
              onChange={(e) => setSql(e.target.value)}
            />
          </Field>
          <div className="db-form-grid">
            <Field label="指标列名（留空默认取首列）">
              <Input value={valueColumn} placeholder="例如：cnt" onChange={(e) => setValueColumn(e.target.value)} />
            </Field>
            <Field label="比较条件">
              <Select
                aria-label="比较条件"
                value={operator}
                options={Object.entries(OP_LABEL).map(([v, label]) => ({ value: v, label }))}
                onChange={(v) => setOperator(v as AlertItem['operator'])}
              />
            </Field>
          </div>
          <div className="db-form-grid">
            <Field label="触发阈值">
              <Input type="number" value={threshold} onChange={(e) => setThreshold(e.target.value)} />
            </Field>
            <Field label="告警级别">
              <Select
                aria-label="告警级别"
                value={severity}
                options={[
                  { value: 'INFO', label: '提示 (INFO)' },
                  { value: 'WARNING', label: '警告 (WARNING)' },
                  { value: 'CRITICAL', label: '严重 (CRITICAL)' },
                ]}
                onChange={(v) => setSeverity(v as AlertItem['severity'])}
              />
            </Field>
          </div>
          <div className="db-form-grid">
            <Field label="调度 Cron 表达式">
              <Input value={cron} placeholder="0 */1 * * *" onChange={(e) => setCron(e.target.value)} />
            </Field>
            <Field label="Webhook 回调地址（选填）">
              <Input value={webhookUrl} placeholder="https://oapi.corp.internal/webhook/..." onChange={(e) => setWebhookUrl(e.target.value)} />
            </Field>
          </div>
          <Switch checked={enabled} onChange={setEnabled} label="启用该告警规则" />
        </div>
      </Modal>
    </div>
  );
};
