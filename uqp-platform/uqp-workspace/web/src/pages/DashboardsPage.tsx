import React, { useCallback, useEffect, useMemo, useState } from 'react';
import { analyticsApi, type DashboardItem } from '../api/lakehouse/analytics';
import { hubApi, type DomainItem } from '../api/lakehouse/hub';
import { Button, EmptyState, Field, Input, Modal, SearchInput, Select, Spinner, Tag, Textarea, toast } from '../components';
import { formatDateTime } from '../lib/format';
import { useAppStore } from '../store/appStore';
import { DashboardCanvas } from './lakehouse/DashboardCanvas';
import { clearWidget } from './lakehouse/analysisResults';
import {
  CertificationBadges,
  FavoriteStarButton,
  FilterChip,
  KpiStrip,
  safeErrMsg,
} from './lakehouse/shared';

export const DashboardsPage: React.FC = () => {
  const navParams = useAppStore((s) => s.navParams);
  const setNavParam = useAppStore((s) => s.setNavParam);

  const [dashboards, setDashboards] = useState<DashboardItem[]>([]);
  const [domains, setDomains] = useState<DomainItem[]>([]);
  const [loading, setLoading] = useState(true);
  const [search, setSearch] = useState('');
  const [domainFilter, setDomainFilter] = useState('');
  const [onlyCertified, setOnlyCertified] = useState(false);
  const [onlyFavorite, setOnlyFavorite] = useState(false);
  const [onlyPublished, setOnlyPublished] = useState(false);
  const [hideDeprecated, setHideDeprecated] = useState(false);
  const [activeDash, setActiveDash] = useState<DashboardItem | null>(null);

  const [createOpen, setCreateOpen] = useState(false);
  const [newName, setNewName] = useState('');
  const [newDesc, setNewDesc] = useState('');
  const [newDomain, setNewDomain] = useState('');

  const loadList = useCallback(async () => {
    setLoading(true);
    try {
      const [list, doms] = await Promise.all([analyticsApi.listDashboards(), hubApi.listDomains()]);
      setDashboards(list);
      setDomains(doms);
    } catch (err) {
      toast.error('加载仪表板失败', safeErrMsg(err));
    } finally {
      setLoading(false);
    }
  }, []);

  const openDashboard = (id: string) => setNavParam('id', id);

  useEffect(() => {
    if (!navParams.id) {
      void loadList();
      return;
    }
    void analyticsApi.getDashboard(navParams.id).then((dashboard) => {
      setActiveDash({ ...dashboard, widgets: dashboard.widgets?.map(clearWidget) });
    }).catch((err) => {
      toast.error('打开仪表板失败', safeErrMsg(err));
      void loadList();
    });
  }, [loadList, navParams.id]);

  useEffect(() => {
    if (navParams.filter === 'create') {
      setCreateOpen(true);
      setNavParam('filter', undefined);
    }
  }, [navParams.filter, setNavParam]);

  const filtered = useMemo(() => {
    const q = search.trim().toLowerCase();
    return dashboards.filter((d) => {
      if (domainFilter && d.domain !== domainFilter) return false;
      if (onlyCertified && !d.certified) return false;
      if (onlyFavorite && !d.favorite) return false;
      if (onlyPublished && !d.published) return false;
      if (hideDeprecated && d.deprecated) return false;
      if (!q) return true;
      return d.name.toLowerCase().includes(q) || d.description.toLowerCase().includes(q) || d.owner.toLowerCase().includes(q);
    });
  }, [dashboards, search, domainFilter, onlyCertified, onlyFavorite, onlyPublished, hideDeprecated]);

  const createDashboard = async () => {
    if (!newName.trim()) return;
    try {
      const created = await analyticsApi.createDashboard({
        name: newName.trim(),
        description: newDesc.trim(),
        domain: newDomain.trim(),
      });
      setCreateOpen(false);
      setNewName('');
      setNewDesc('');
      toast.success('已创建 BI 仪表板', created.name);
      setNavParam('id', created.id);
    } catch (err) {
      toast.error('创建仪表板失败', safeErrMsg(err));
    }
  };

  const toggleDashMeta = async (d: DashboardItem, patch: Record<string, unknown>) => {
    try {
      const updated = await analyticsApi.updateDashboard(d.id, patch);
      setDashboards((prev) => prev.map((x) => (x.id === d.id ? { ...x, ...updated } : x)));
    } catch (err) {
      toast.error('更新失败', safeErrMsg(err));
    }
  };

  if (activeDash) {
    return (
      <DashboardCanvas
        dashboard={activeDash}
        onUpdated={setActiveDash}
        onBack={() => setNavParam('id', undefined)}
      />
    );
  }

  return (
    <div className="db-page">
      <header className="db-page__header">
        <div className="db-page__title-group">
          <h1 className="db-page__title">BI 仪表板</h1>
          <p className="db-page__subtitle">企业级自助分析仪表板，支持 12 列自由拼装、官方认证治理与一键实时查询 UQP 网关。</p>
        </div>
        <div className="db-page__actions">
          <Button icon="refresh" onClick={() => void loadList()}>
            刷新
          </Button>
          <Button variant="primary" icon="plus" onClick={() => setCreateOpen(true)}>
            新建仪表板
          </Button>
        </div>
      </header>

      <div className="db-page__body">
        <KpiStrip
          items={[
            { label: '仪表板总数', value: dashboards.length },
            { label: '已发布看板', value: dashboards.filter((d) => d.published).length },
            { label: '官方认证', value: dashboards.filter((d) => d.certified).length },
            { label: '我的收藏', value: dashboards.filter((d) => d.favorite).length },
          ]}
        />

        <div className="lh-filterbar">
          <div style={{ width: 280 }}>
            <SearchInput value={search} placeholder="搜索仪表板名称、说明或负责人…" onChange={setSearch} />
          </div>
          {domains.length > 0 ? (
            <div style={{ width: 160 }}>
              <Select
                aria-label="按业务领域筛选"
                value={domainFilter}
                options={[{ value: '', label: '全部业务领域' }, ...domains.map((d) => ({ value: d.name, label: d.name }))]}
                onChange={setDomainFilter}
              />
            </div>
          ) : null}
          <FilterChip active={onlyCertified} onClick={() => setOnlyCertified((v) => !v)}>
            官方认证
          </FilterChip>
          <FilterChip active={onlyPublished} onClick={() => setOnlyPublished((v) => !v)}>
            已发布
          </FilterChip>
          <FilterChip active={onlyFavorite} onClick={() => setOnlyFavorite((v) => !v)}>
            仅看收藏
          </FilterChip>
          <FilterChip active={hideDeprecated} onClick={() => setHideDeprecated((v) => !v)}>
            隐藏已弃用
          </FilterChip>
        </div>

        {loading ? (
          <div style={{ padding: 48, textAlign: 'center' }}>
            <Spinner size={24} label="正在加载仪表板…" />
          </div>
        ) : filtered.length === 0 ? (
          <EmptyState
            icon="nav-dashboards"
            title="暂无仪表板"
            description="点击「新建仪表板」快速组装看板，或前往「数据与模板集市」一键安装开箱即用的经营分析看板模板。"
            actions={
              <Button variant="primary" icon="plus" onClick={() => setCreateOpen(true)}>
                新建仪表板
              </Button>
            }
          />
        ) : (
          <div className="db-table-scroll">
            <table className="db-table">
              <thead>
                <tr>
                  <th>名称</th>
                  <th>治理标签</th>
                  <th>组件数</th>
                  <th>发布状态</th>
                  <th>负责人</th>
                  <th>更新时间</th>
                  <th style={{ textAlign: 'right' }}>操作</th>
                </tr>
              </thead>
              <tbody>
                {filtered.map((d) => (
                  <tr key={d.id}>
                    <td>
                      <div className="db-namecell">
                        {d.canEdit ? <FavoriteStarButton active={d.favorite} onClick={() => void toggleDashMeta(d, { favorite: !d.favorite })} /> : null}
                        <div className="db-namecell__text">
                          <button type="button" className="db-namecell__link" onClick={() => void openDashboard(d.id)}>
                            {d.name}
                          </button>
                          {d.description ? <span className="db-muted" style={{ fontSize: 12 }}>{d.description}</span> : null}
                        </div>
                      </div>
                    </td>
                    <td>
                      <CertificationBadges domain={d.domain} certified={d.certified} deprecated={d.deprecated} />
                    </td>
                    <td>{d.widgetCount ?? 0} 个</td>
                    <td>
                      <Tag tone={d.published ? 'success' : 'neutral'}>{d.published ? '已发布' : '草稿'}</Tag>
                    </td>
                    <td>{d.owner}</td>
                    <td className="db-nowrap">{formatDateTime(d.updatedAt)}</td>
                    <td style={{ textAlign: 'right' }} className="db-nowrap">
                      <Button size="small" variant="primary" onClick={() => void openDashboard(d.id)}>
                        打开画布
                      </Button>{' '}
                      {d.canEdit ? <Button size="small" variant="ghost" onClick={() => void toggleDashMeta(d, { certified: !d.certified })}>
                        {d.certified ? '取消认证' : '认证'}
                      </Button> : null}{' '}
                      {d.canDelete ? <Button
                        size="small"
                        variant="ghost"
                        icon="trash"
                        onClick={async () => {
                          await analyticsApi.deleteDashboard(d.id);
                          toast.success('已删除仪表板', d.name);
                          await loadList();
                        }}
                      /> : null}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </div>

      <Modal
        open={createOpen}
        onClose={() => setCreateOpen(false)}
        title="新建 BI 仪表板"
        footer={
          <>
            <Button onClick={() => setCreateOpen(false)}>取消</Button>
            <Button variant="primary" disabled={!newName.trim()} onClick={() => void createDashboard()}>
              创建并进入画布
            </Button>
          </>
        }
      >
        <div className="db-form-stack">
          <Field label="仪表板名称" required>
            <Input value={newName} placeholder="例如：业务营收与订单实时看板" onChange={(e) => setNewName(e.target.value)} />
          </Field>
          <Field label="业务领域（选填）">
            <Input value={newDomain} placeholder="例如：核心营收、供应链、研发效能" onChange={(e) => setNewDomain(e.target.value)} />
          </Field>
          <Field label="描述">
            <Textarea value={newDesc} placeholder="看板受众与刷新频率说明" onChange={(e) => setNewDesc(e.target.value)} />
          </Field>
        </div>
      </Modal>
    </div>
  );
};
