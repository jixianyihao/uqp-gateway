import React, { useCallback, useEffect, useMemo, useState } from 'react';
import { lakehouseApi, type DiscoverFeed, type DiscoverItem } from '../api/lakehouseApi';
import {
  Button,
  EmptyState,
  Field,
  Input,
  Modal,
  SearchInput,
  Spinner,
  Tabs,
  Tag,
  toast,
} from '../components';
import { formatDateTime } from '../lib/format';
import { useAppStore } from '../store/appStore';
import type { RouteId } from '../store/types';
import { CertificationBadges, FilterChip, KpiStrip, safeErrMsg } from './lakehouse/shared';

const KIND_LABEL: Record<DiscoverItem['kind'], string> = {
  query: '已保存查询',
  notebook: '交互式笔记本',
  dashboard: 'BI 仪表板',
  prep: '数据准备流',
  genie: '智能问数空间',
  feature: '特征表',
  model: '注册模型',
};

export const DiscoverPage: React.FC = () => {
  const navigate = useAppStore((s) => s.navigate);
  const openQueryInTab = useAppStore((s) => s.openQueryInTab);

  const [feed, setFeed] = useState<DiscoverFeed | null>(null);
  const [loading, setLoading] = useState(true);
  const [search, setSearch] = useState('');
  const [kindTab, setKindTab] = useState<string>('all');
  const [domainFilter, setDomainFilter] = useState('');
  const [onlyCertified, setOnlyCertified] = useState(false);
  const [onlyFavorite, setOnlyFavorite] = useState(false);

  const [domModalOpen, setDomModalOpen] = useState(false);
  const [domName, setDomName] = useState('');
  const [domDesc, setDomDesc] = useState('');

  const load = useCallback(async () => {
    setLoading(true);
    try {
      setFeed(await lakehouseApi.getDiscoverFeed());
    } catch (err) {
      toast.error('加载资产发现视图失败', safeErrMsg(err));
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    void load();
  }, [load]);

  const items = useMemo(() => feed?.items ?? [], [feed]);
  const domains = useMemo(() => feed?.domains ?? [], [feed]);
  const catalogs = useMemo(() => feed?.catalogs ?? [], [feed]);

  const filtered = useMemo(() => {
    const q = search.trim().toLowerCase();
    return items.filter((it) => {
      if (kindTab !== 'all' && it.kind !== kindTab) return false;
      if (domainFilter && it.domain !== domainFilter) return false;
      if (onlyCertified && !it.certified) return false;
      if (onlyFavorite && !it.favorite) return false;
      if (!q) return true;
      return (
        it.name.toLowerCase().includes(q) ||
        it.description.toLowerCase().includes(q) ||
        it.owner.toLowerCase().includes(q) ||
        (it.tags ?? []).some((t) => String(t).toLowerCase().includes(q))
      );
    });
  }, [items, kindTab, domainFilter, onlyCertified, onlyFavorite, search]);

  const openAsset = (it: DiscoverItem) => {
    if (it.kind === 'query') {
      const opened = openQueryInTab(it.id);
      if (!opened) navigate('queries', { id: it.id });
      return;
    }
    navigate(it.route as RouteId, { id: it.id });
  };

  const createDomain = async () => {
    if (!domName.trim()) return;
    try {
      await lakehouseApi.createDomain({ name: domName.trim(), description: domDesc.trim() });
      setDomModalOpen(false);
      setDomName('');
      setDomDesc('');
      toast.success('已新建业务领域');
      await load();
    } catch (err) {
      toast.error('创建领域失败', safeErrMsg(err));
    }
  };

  return (
    <div className="db-page">
      <header className="db-page__header">
        <div className="db-page__title-group">
          <h1 className="db-page__title">资产发现中心</h1>
          <p className="db-page__subtitle">统一检索当前租户下的全部真实数据目录、查询、笔记本、BI 仪表板、数据准备流、问数空间、特征表与模型资产。</p>
        </div>
        <div className="db-page__actions">
          <Button icon="plus" onClick={() => setDomModalOpen(true)}>
            新建业务领域
          </Button>
          <Button variant="primary" icon="refresh" onClick={() => void load()}>
            刷新
          </Button>
        </div>
      </header>

      <div className="db-page__body">
        <KpiStrip
          items={[
            { label: '已索引租户资产', value: items.length },
            { label: '业务领域数', value: domains.length },
            { label: '官方认证资产', value: items.filter((i) => i.certified).length },
            { label: '在线数据目录', value: catalogs.length },
          ]}
        />

        {domains.length > 0 ? (
          <div className="lh-domain-strip">
            <FilterChip active={domainFilter === ''} onClick={() => setDomainFilter('')}>
              全部领域
            </FilterChip>
            {domains.map((d) => (
              <FilterChip key={d.id} active={domainFilter === d.name} onClick={() => setDomainFilter(d.name)}>
                {d.name}
              </FilterChip>
            ))}
          </div>
        ) : null}

        <div className="db-tabsline" style={{ marginBottom: 14 }}>
          <Tabs
            value={kindTab}
            onChange={setKindTab}
            tabs={[
              { id: 'all', label: `全部资产（${items.length}）` },
              { id: 'dashboard', label: `仪表板（${items.filter((i) => i.kind === 'dashboard').length}）` },
              { id: 'query', label: `SQL 查询（${items.filter((i) => i.kind === 'query').length}）` },
              { id: 'notebook', label: `笔记本（${items.filter((i) => i.kind === 'notebook').length}）` },
              { id: 'genie', label: `智能问数（${items.filter((i) => i.kind === 'genie').length}）` },
              { id: 'prep', label: `数据准备（${items.filter((i) => i.kind === 'prep').length}）` },
              { id: 'feature', label: `特征表（${items.filter((i) => i.kind === 'feature').length}）` },
              { id: 'model', label: `模型（${items.filter((i) => i.kind === 'model').length}）` },
            ]}
          />
        </div>

        <div className="lh-filterbar">
          <div style={{ width: 320 }}>
            <SearchInput value={search} placeholder="搜索资产名称、描述、标签或负责人…" onChange={setSearch} />
          </div>
          <FilterChip active={onlyCertified} onClick={() => setOnlyCertified((v) => !v)}>
            官方认证
          </FilterChip>
          <FilterChip active={onlyFavorite} onClick={() => setOnlyFavorite((v) => !v)}>
            仅看收藏
          </FilterChip>
        </div>

        {loading ? (
          <div style={{ padding: 48, textAlign: 'center' }}>
            <Spinner size={24} label="正在汇总租户资产…" />
          </div>
        ) : filtered.length === 0 ? (
          <EmptyState
            icon="nav-discover"
            title="未找到匹配的资产"
            description="您可以前往「数据与模板集市」一键安装官方分析模板，或在各模块新建查询、仪表板与模型。"
            actions={
              <Button variant="primary" onClick={() => navigate('marketplace')}>
                逛逛数据与模板集市
              </Button>
            }
          />
        ) : (
          <div className="lh-card-grid">
            {filtered.map((it) => (
              <div key={`${it.kind}-${it.id}`} className="lh-card">
                <div className="lh-card__head">
                  <button type="button" className="db-namecell__link lh-card__title" onClick={() => openAsset(it)}>
                    {it.name}
                  </button>
                  <Tag tone="accent">{KIND_LABEL[it.kind] ?? it.kind}</Tag>
                </div>
                <div className="lh-card__desc">{it.description || '企业级湖仓数据资产'}</div>
                <CertificationBadges domain={it.domain} certified={it.certified} deprecated={it.deprecated} />
                <div className="lh-card__foot">
                  <span>
                    {it.owner} · {formatDateTime(it.updatedAt)}
                  </span>
                  <Button size="small" onClick={() => openAsset(it)}>
                    立即打开
                  </Button>
                </div>
              </div>
            ))}
          </div>
        )}
      </div>

      <Modal
        open={domModalOpen}
        onClose={() => setDomModalOpen(false)}
        title="新建业务领域"
        footer={
          <>
            <Button onClick={() => setDomModalOpen(false)}>取消</Button>
            <Button variant="primary" disabled={!domName.trim()} onClick={() => void createDomain()}>
              保存领域
            </Button>
          </>
        }
      >
        <div className="db-form-stack">
          <Field label="领域名称" required>
            <Input value={domName} placeholder="例如：核心营收、供应链、风控合规" onChange={(e) => setDomName(e.target.value)} />
          </Field>
          <Field label="领域描述">
            <Input value={domDesc} placeholder="该业务域覆盖的核心指标与数据边界" onChange={(e) => setDomDesc(e.target.value)} />
          </Field>
        </div>
      </Modal>
    </div>
  );
};
