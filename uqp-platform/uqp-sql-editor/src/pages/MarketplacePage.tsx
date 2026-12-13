import React, { useCallback, useEffect, useMemo, useState } from 'react';
import {
  lakehouseApi,
  type MarketplaceInstallItem,
  type MarketplaceListingItem,
} from '../api/lakehouseApi';
import {
  Button,
  EmptyState,
  Field,
  Input,
  Modal,
  SearchInput,
  Select,
  Spinner,
  Tabs,
  Tag,
  Textarea,
  toast,
} from '../components';
import { formatDateTime } from '../lib/format';
import { useAppStore } from '../store/appStore';
import { FilterChip, KpiStrip, safeErrMsg } from './lakehouse/shared';

const KIND_LABEL: Record<string, string> = {
  QUERY_PACK: 'SQL 分析包',
  DASHBOARD_TEMPLATE: 'BI 仪表板模板',
  NOTEBOOK_TEMPLATE: '交互式笔记本模板',
};

export const MarketplacePage: React.FC = () => {
  const navigate = useAppStore((s) => s.navigate);
  const refreshWorkspaceData = useAppStore((s) => s.refreshWorkspaceData);

  const [tab, setTab] = useState<'catalog' | 'installs'>('catalog');
  const [listings, setListings] = useState<MarketplaceListingItem[]>([]);
  const [installs, setInstalls] = useState<MarketplaceInstallItem[]>([]);
  const [loading, setLoading] = useState(true);
  const [search, setSearch] = useState('');
  const [catFilter, setCatFilter] = useState('');
  const [kindFilter, setKindFilter] = useState('');
  const [installingId, setInstallingId] = useState<string | null>(null);

  const [pubOpen, setPubOpen] = useState(false);
  const [title, setTitle] = useState('');
  const [summary, setSummary] = useState('');
  const [category, setCategory] = useState('经营分析');
  const [engine, setEngine] = useState('TRINO');
  const [sqlBody, setSqlBody] = useState('SELECT orderpriority, COUNT(*) AS cnt, ROUND(SUM(totalprice), 2) AS total_amount FROM tpch.tiny.orders GROUP BY orderpriority ORDER BY total_amount DESC');

  const loadAll = useCallback(async () => {
    setLoading(true);
    try {
      const [l, ins] = await Promise.all([
        lakehouseApi.listMarketplaceListings(),
        lakehouseApi.listMarketplaceInstalls(),
      ]);
      setListings(l);
      setInstalls(ins);
    } catch (err) {
      toast.error('加载数据集市失败', safeErrMsg(err));
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    void loadAll();
  }, [loadAll]);

  const categories = useMemo(() => [...new Set(listings.map((l) => l.category).filter(Boolean))], [listings]);

  const filtered = useMemo(() => {
    const q = search.trim().toLowerCase();
    return listings.filter((l) => {
      if (catFilter && l.category !== catFilter) return false;
      if (kindFilter && l.assetKind !== kindFilter) return false;
      if (!q) return true;
      return (
        l.title.toLowerCase().includes(q) ||
        l.summary.toLowerCase().includes(q) ||
        l.provider.toLowerCase().includes(q)
      );
    });
  }, [listings, search, catFilter, kindFilter]);

  const installListing = async (l: MarketplaceListingItem) => {
    setInstallingId(l.id);
    try {
      const res = await lakehouseApi.installMarketplaceListing(l.id);
      toast.success(`已安装到当前租户：${l.title}`, '已自动绑定当前租户真实数据源，正在为您打开…');
      await loadAll();
      if (res.installedAssetKind === 'DASHBOARD_TEMPLATE') {
        navigate('dashboards', { id: res.installedAssetId });
      } else if (res.installedAssetKind === 'NOTEBOOK_TEMPLATE') {
        navigate('notebooks', { id: res.installedAssetId });
      } else {
        await refreshWorkspaceData();
        navigate('queries');
      }
    } catch (err) {
      toast.error('一键安装失败', safeErrMsg(err));
    } finally {
      setInstallingId(null);
    }
  };

  const publishListing = async () => {
    if (!title.trim()) return;
    try {
      await lakehouseApi.publishMarketplaceListing({
        title: title.trim(),
        summary: summary.trim(),
        category: category.trim(),
        assetKind: 'QUERY_PACK',
        engine,
        tags: [category.trim(), engine],
        payload: { queryName: title.trim(), sql: sqlBody.trim() },
      });
      setPubOpen(false);
      setTitle('');
      setSummary('');
      toast.success('已发布数据产品到租户集市');
      await loadAll();
    } catch (err) {
      toast.error('发布失败', safeErrMsg(err));
    }
  };

  return (
    <div className="db-page">
      <header className="db-page__header">
        <div className="db-page__title-group">
          <h1 className="db-page__title">数据与模板集市</h1>
          <p className="db-page__subtitle">企业内部共享的数据产品、SQL 分析包、BI 仪表板模板与笔记本模板。一键安装后自动绑定当前租户真实数据源并可直接运行。</p>
        </div>
        <div className="db-page__actions">
          <Button icon="refresh" onClick={() => void loadAll()}>
            刷新
          </Button>
          <Button variant="primary" icon="plus" onClick={() => setPubOpen(true)}>
            发布数据产品
          </Button>
        </div>
      </header>

      <div className="db-page__body">
        <KpiStrip
          items={[
            { label: '可安装产品数', value: listings.length },
            { label: '平台官方内置模板', value: listings.filter((l) => l.builtIn).length },
            { label: '本租户已安装次数', value: installs.length },
          ]}
        />

        <div className="db-tabsline" style={{ marginBottom: 14 }}>
          <Tabs
            value={tab}
            onChange={(id) => setTab(id as 'catalog' | 'installs')}
            tabs={[
              { id: 'catalog', label: `集市产品目录（${listings.length}）` },
              { id: 'installs', label: `本租户安装记录（${installs.length}）` },
            ]}
          />
        </div>

        {loading ? (
          <div style={{ padding: 48, textAlign: 'center' }}>
            <Spinner size={24} label="正在加载数据集市…" />
          </div>
        ) : tab === 'catalog' ? (
          <>
            <div className="lh-filterbar">
              <div style={{ width: 280 }}>
                <SearchInput value={search} placeholder="搜索模板名称、说明或提供方…" onChange={setSearch} />
              </div>
              <FilterChip active={kindFilter === ''} onClick={() => setKindFilter('')}>
                全部形态
              </FilterChip>
              <FilterChip active={kindFilter === 'DASHBOARD_TEMPLATE'} onClick={() => setKindFilter('DASHBOARD_TEMPLATE')}>
                BI 仪表板模板
              </FilterChip>
              <FilterChip active={kindFilter === 'NOTEBOOK_TEMPLATE'} onClick={() => setKindFilter('NOTEBOOK_TEMPLATE')}>
                笔记本模板
              </FilterChip>
              <FilterChip active={kindFilter === 'QUERY_PACK'} onClick={() => setKindFilter('QUERY_PACK')}>
                SQL 分析包
              </FilterChip>
              {categories.map((cat) => (
                <FilterChip key={cat} active={catFilter === cat} onClick={() => setCatFilter(catFilter === cat ? '' : cat)}>
                  {cat}
                </FilterChip>
              ))}
            </div>

            {filtered.length === 0 ? (
              <EmptyState icon="nav-marketplace" title="暂无匹配的集市产品" description="请调整筛选条件或发布新的企业数据产品。" />
            ) : (
              <div className="lh-card-grid">
                {filtered.map((l) => (
                  <div key={l.id} className="lh-card">
                    <div className="lh-card__head">
                      <span className="lh-card__title">{l.title}</span>
                      <Tag tone={l.builtIn ? 'success' : 'accent'}>{l.builtIn ? '官方内置' : '租户发布'}</Tag>
                    </div>
                    <div className="row gap-1" style={{ flexWrap: 'wrap' }}>
                      <Tag tone="accent">{KIND_LABEL[l.assetKind] ?? l.assetKind}</Tag>
                      <Tag>{l.category}</Tag>
                      <Tag>{l.engine}</Tag>
                    </div>
                    <div className="lh-card__desc">{l.summary}</div>
                    <div className="lh-card__foot">
                      <span>
                        {l.provider} · 已安装 {l.installCount} 次
                      </span>
                      <Button
                        size="small"
                        variant="primary"
                        icon="download"
                        loading={installingId === l.id}
                        onClick={() => void installListing(l)}
                      >
                        一键安装
                      </Button>
                    </div>
                  </div>
                ))}
              </div>
            )}
          </>
        ) : installs.length === 0 ? (
          <EmptyState icon="history" title="暂无安装记录" description="在产品目录中点击「一键安装」，即可将官方仪表板/笔记本/SQL 包克隆到您的租户工作区。" />
        ) : (
          <div className="db-table-scroll">
            <table className="db-table">
              <thead>
                <tr>
                  <th>安装时间</th>
                  <th>产品标题</th>
                  <th>分类</th>
                  <th>形态</th>
                  <th>安装人</th>
                  <th>落库资产 ID</th>
                  <th style={{ textAlign: 'right' }}>操作</th>
                </tr>
              </thead>
              <tbody>
                {installs.map((ins) => (
                  <tr key={ins.id}>
                    <td className="db-nowrap">{formatDateTime(ins.installedAt)}</td>
                    <td><strong>{ins.listingTitle}</strong></td>
                    <td><Tag>{ins.category}</Tag></td>
                    <td><Tag tone="accent">{KIND_LABEL[ins.installedAssetKind] ?? ins.installedAssetKind}</Tag></td>
                    <td>{ins.account}</td>
                    <td><code>{ins.installedAssetId}</code></td>
                    <td style={{ textAlign: 'right' }}>
                      <Button
                        size="small"
                        onClick={() => {
                          if (ins.installedAssetKind === 'DASHBOARD_TEMPLATE') navigate('dashboards', { id: ins.installedAssetId });
                          else if (ins.installedAssetKind === 'NOTEBOOK_TEMPLATE') navigate('notebooks', { id: ins.installedAssetId });
                          else navigate('queries');
                        }}
                      >
                        打开资产
                      </Button>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </div>

      <Modal
        open={pubOpen}
        onClose={() => setPubOpen(false)}
        title="发布企业数据产品（SQL 分析包）"
        width={620}
        footer={
          <>
            <Button onClick={() => setPubOpen(false)}>取消</Button>
            <Button variant="primary" disabled={!title.trim() || !sqlBody.trim()} onClick={() => void publishListing()}>
              确认发布
            </Button>
          </>
        }
      >
        <div className="db-form-stack">
          <Field label="产品标题" required>
            <Input value={title} placeholder="例如：核心客户复购留存 SQL 分析包" onChange={(e) => setTitle(e.target.value)} />
          </Field>
          <div className="db-form-grid">
            <Field label="业务分类">
              <Input value={category} onChange={(e) => setCategory(e.target.value)} />
            </Field>
            <Field label="推荐执行引擎">
              <Select
                aria-label="推荐引擎"
                value={engine}
                options={['TRINO', 'SPARK', 'MYSQL', 'DORIS', 'CLICKHOUSE'].map((e) => ({ value: e, label: e }))}
                onChange={setEngine}
              />
            </Field>
          </div>
          <Field label="产品摘要">
            <Input value={summary} placeholder="简述该数据产品的统计口径与业务价值" onChange={(e) => setSummary(e.target.value)} />
          </Field>
          <Field label="封装 SQL 模板" required>
            <Textarea
              value={sqlBody}
              style={{ fontFamily: 'var(--db-mono)', minHeight: 110 }}
              onChange={(e) => setSqlBody(e.target.value)}
            />
          </Field>
        </div>
      </Modal>
    </div>
  );
};
