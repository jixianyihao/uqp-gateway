import React, { useCallback, useEffect, useMemo, useState } from 'react';
import { lakehouseApi, type ModelVersionItem, type RegisteredModelItem } from '../api/lakehouseApi';
import {
  Button,
  Drawer,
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
import {
  CertificationBadges,
  FavoriteStarButton,
  FilterChip,
  KpiStrip,
  RunStatusTag,
  safeErrMsg,
} from './lakehouse/shared';

export const ModelsPage: React.FC = () => {
  const navParams = useAppStore((s) => s.navParams);
  const setNavParam = useAppStore((s) => s.setNavParam);
  const navigate = useAppStore((s) => s.navigate);

  const [models, setModels] = useState<RegisteredModelItem[]>([]);
  const [loading, setLoading] = useState(true);
  const [scopeTab, setScopeTab] = useState<'ALL' | 'CATALOG' | 'WORKSPACE'>('ALL');
  const [search, setSearch] = useState('');
  const [onlyCertified, setOnlyCertified] = useState(false);
  const [onlyFavorite, setOnlyFavorite] = useState(false);

  const [detail, setDetail] = useState<RegisteredModelItem | null>(null);
  const [createOpen, setCreateOpen] = useState(false);
  const [name, setName] = useState('');
  const [desc, setDesc] = useState('');
  const [domain, setDomain] = useState('智能风控');
  const [framework, setFramework] = useState('PyTorch');
  const [scope, setScope] = useState<'CATALOG' | 'WORKSPACE'>('CATALOG');
  const [aliasesText, setAliasesText] = useState('champion');

  const [verOpen, setVerOpen] = useState(false);
  const [verDesc, setVerDesc] = useState('迭代优化特征组合与超参数');
  const [verUri, setVerUri] = useState('');

  const loadList = useCallback(async () => {
    setLoading(true);
    try {
      setModels(await lakehouseApi.listModels());
    } catch (err) {
      toast.error('加载模型注册表失败', safeErrMsg(err));
    } finally {
      setLoading(false);
    }
  }, []);

  const openModel = useCallback(async (id: string) => {
    try {
      setDetail(await lakehouseApi.getModel(id));
      setNavParam('id', id);
    } catch (err) {
      toast.error('加载模型详情失败', safeErrMsg(err));
    }
  }, [setNavParam]);

  useEffect(() => {
    void loadList();
  }, [loadList]);

  useEffect(() => {
    if (navParams.id && (!detail || detail.id !== navParams.id)) {
      void openModel(navParams.id);
    }
  }, [navParams.id, detail, openModel]);

  const filtered = useMemo(() => {
    const q = search.trim().toLowerCase();
    return models.filter((m) => {
      if (scopeTab !== 'ALL' && m.registryScope !== scopeTab) return false;
      if (onlyCertified && !m.certified) return false;
      if (onlyFavorite && !m.favorite) return false;
      if (!q) return true;
      return m.name.toLowerCase().includes(q) || m.description.toLowerCase().includes(q) || m.framework.toLowerCase().includes(q);
    });
  }, [models, scopeTab, onlyCertified, onlyFavorite, search]);

  const createModel = async () => {
    if (!name.trim()) return;
    try {
      const created = await lakehouseApi.createModel({
        name: name.trim(),
        description: desc.trim(),
        domain: domain.trim(),
        framework,
        registryScope: scope,
        aliases: aliasesText
          .split(/[,，]/)
          .map((s) => s.trim())
          .filter(Boolean),
      });
      setCreateOpen(false);
      setName('');
      setDesc('');
      toast.success('已注册新模型', `${created.name} v1`);
      await loadList();
      setDetail(created);
    } catch (err) {
      toast.error('注册模型失败', safeErrMsg(err));
    }
  };

  const addVersion = async () => {
    if (!detail) return;
    try {
      const updated = await lakehouseApi.addModelVersion(detail.id, {
        description: verDesc.trim(),
        artifactUri: verUri.trim() || `s3://uqp-models/${detail.tenantId}/${detail.name}/v${detail.latestVersion + 1}`,
        stage: 'DEVELOPMENT',
      });
      setDetail(updated);
      setVerOpen(false);
      toast.success('已发布新模型版本', `v${updated.latestVersion}`);
      await loadList();
    } catch (err) {
      toast.error('发布版本失败', safeErrMsg(err));
    }
  };

  const changeStage = async (v: ModelVersionItem, stage: string) => {
    if (!detail) return;
    try {
      const updated = await lakehouseApi.transitionModelStage(detail.id, v.id, stage);
      setDetail(updated);
      toast.success(`版本 v${v.versionNum} 阶段已变更`, stage);
    } catch (err) {
      toast.error('阶段变更失败', safeErrMsg(err));
    }
  };

  return (
    <div className="db-page">
      <header className="db-page__header">
        <div className="db-page__title-group">
          <h1 className="db-page__title">模型注册表</h1>
          <p className="db-page__subtitle">企业级统一模型治理注册中心，支持多版本追踪、别名（champion/challenger）、阶段流转（开发→预发布→生产→归档）与一键部署上线。</p>
        </div>
        <div className="db-page__actions">
          <Button icon="refresh" onClick={() => void loadList()}>
            刷新
          </Button>
          <Button variant="primary" icon="plus" onClick={() => setCreateOpen(true)}>
            注册新模型
          </Button>
        </div>
      </header>

      <div className="db-page__body">
        <KpiStrip
          items={[
            { label: '注册模型总数', value: models.length },
            { label: '统一目录治理模型', value: models.filter((m) => m.registryScope === 'CATALOG').length },
            { label: '官方认证模型', value: models.filter((m) => m.certified).length },
          ]}
        />

        <div className="db-tabsline" style={{ marginBottom: 14 }}>
          <Tabs
            value={scopeTab}
            onChange={(id) => setScopeTab(id as typeof scopeTab)}
            tabs={[
              { id: 'ALL', label: `全部模型（${models.length}）` },
              { id: 'CATALOG', label: `统一目录模型（${models.filter((m) => m.registryScope === 'CATALOG').length}）` },
              { id: 'WORKSPACE', label: `工作区注册表（${models.filter((m) => m.registryScope === 'WORKSPACE').length}）` },
            ]}
          />
        </div>

        <div className="lh-filterbar">
          <div style={{ width: 280 }}>
            <SearchInput value={search} placeholder="搜索模型名称、框架或描述…" onChange={setSearch} />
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
            <Spinner size={24} label="正在加载模型注册表…" />
          </div>
        ) : filtered.length === 0 ? (
          <EmptyState
            icon="nav-models"
            title="暂无已注册模型"
            description="点击「注册新模型」或从「实验追踪」中一键晋升最优训练 Run。"
            actions={
              <Button variant="primary" icon="plus" onClick={() => setCreateOpen(true)}>
                注册第一个模型
              </Button>
            }
          />
        ) : (
          <div className="db-table-scroll">
            <table className="db-table">
              <thead>
                <tr>
                  <th>模型名称</th>
                  <th>框架</th>
                  <th>最新版本</th>
                  <th>别名</th>
                  <th>治理标签</th>
                  <th>负责人</th>
                  <th>更新时间</th>
                  <th style={{ textAlign: 'right' }}>操作</th>
                </tr>
              </thead>
              <tbody>
                {filtered.map((m) => (
                  <tr key={m.id}>
                    <td>
                      <div className="db-namecell">
                        <FavoriteStarButton
                          active={m.favorite}
                          onClick={async () => {
                            await lakehouseApi.updateModel(m.id, { favorite: !m.favorite });
                            await loadList();
                          }}
                        />
                        <button type="button" className="db-namecell__link" onClick={() => void openModel(m.id)}>
                          {m.name}
                        </button>
                      </div>
                    </td>
                    <td><Tag tone="accent">{m.framework}</Tag></td>
                    <td><strong>v{m.latestVersion}</strong></td>
                    <td>
                      <div className="row gap-1">
                        {(m.aliases ?? []).map((a) => (
                          <Tag key={a} tone="success">@{a}</Tag>
                        ))}
                      </div>
                    </td>
                    <td><CertificationBadges domain={m.domain} certified={m.certified} deprecated={m.deprecated} /></td>
                    <td>{m.owner}</td>
                    <td className="db-nowrap">{formatDateTime(m.updatedAt)}</td>
                    <td style={{ textAlign: 'right' }} className="db-nowrap">
                      <Button size="small" variant="primary" onClick={() => void openModel(m.id)}>
                        版本管理
                      </Button>{' '}
                      <Button
                        size="small"
                        variant="ghost"
                        icon="trash"
                        onClick={async () => {
                          await lakehouseApi.deleteModel(m.id);
                          toast.success('已删除模型', m.name);
                          await loadList();
                        }}
                      />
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
        title="注册新机器学习模型"
        footer={
          <>
            <Button onClick={() => setCreateOpen(false)}>取消</Button>
            <Button variant="primary" disabled={!name.trim()} onClick={() => void createModel()}>
              注册模型
            </Button>
          </>
        }
      >
        <div className="db-form-stack">
          <Field label="模型名称" required>
            <Input value={name} placeholder="例如：order_churn_xgb_v1" onChange={(e) => setName(e.target.value)} />
          </Field>
          <div className="db-form-grid">
            <Field label="训练框架">
              <Select
                aria-label="训练框架"
                value={framework}
                options={['PyTorch', 'XGBoost', 'LightGBM', 'Scikit-Learn', 'ONNX', 'Transformers'].map((f) => ({ value: f, label: f }))}
                onChange={setFramework}
              />
            </Field>
            <Field label="注册作用域">
              <Select
                aria-label="注册作用域"
                value={scope}
                options={[
                  { value: 'CATALOG', label: '统一目录治理模型' },
                  { value: 'WORKSPACE', label: '工作区注册表' },
                ]}
                onChange={(v) => setScope(v as 'CATALOG' | 'WORKSPACE')}
              />
            </Field>
          </div>
          <div className="db-form-grid">
            <Field label="业务领域">
              <Input value={domain} onChange={(e) => setDomain(e.target.value)} />
            </Field>
            <Field label="模型别名（逗号分隔）">
              <Input value={aliasesText} placeholder="champion, prod" onChange={(e) => setAliasesText(e.target.value)} />
            </Field>
          </div>
          <Field label="描述">
            <Textarea value={desc} onChange={(e) => setDesc(e.target.value)} />
          </Field>
        </div>
      </Modal>

      <Drawer
        open={Boolean(detail)}
        onClose={() => {
          setDetail(null);
          setNavParam('id', undefined);
        }}
        title={detail ? `模型版本与生命周期 · ${detail.name}` : ''}
        width={660}
      >
        {detail ? (
          <div className="db-form-stack">
            <div className="row" style={{ justifyContent: 'space-between' }}>
              <CertificationBadges domain={detail.domain} certified={detail.certified} deprecated={detail.deprecated} />
              <div className="row gap-2">
                <Button
                  size="small"
                  onClick={async () => {
                    const updated = await lakehouseApi.updateModel(detail.id, { certified: !detail.certified });
                    setDetail({ ...detail, ...updated });
                    await loadList();
                  }}
                >
                  {detail.certified ? '取消认证' : '标记官方认证'}
                </Button>
                <Button size="small" variant="primary" icon="plus" onClick={() => setVerOpen(true)}>
                  发布新版本
                </Button>
              </div>
            </div>
            <div className="muted" style={{ fontSize: 12.5 }}>{detail.description || '无描述'}</div>

            <div className="db-drawersection">
              <div className="db-drawersection__title">版本列表（共 {detail.versions?.length ?? 0} 个版本）</div>
              {(detail.versions ?? []).map((v) => (
                <div key={v.id} className="lh-step-card" style={{ flexDirection: 'column', alignItems: 'stretch' }}>
                  <div className="row" style={{ justifyContent: 'space-between' }}>
                    <div className="row gap-2">
                      <strong>v{v.versionNum}</strong>
                      <RunStatusTag status={v.stage} />
                    </div>
                    <div className="row gap-1">
                      <Select
                        aria-label={`版本 v${v.versionNum} 阶段`}
                        value={v.stage}
                        options={[
                          { value: 'DEVELOPMENT', label: '开发中' },
                          { value: 'STAGING', label: '预发布' },
                          { value: 'PRODUCTION', label: '生产上线' },
                          { value: 'ARCHIVED', label: '已归档' },
                        ]}
                        onChange={(next) => void changeStage(v, next)}
                      />
                      <Button
                        size="small"
                        variant="primary"
                        onClick={() => navigate('serving', { filter: 'create', q: `${detail.name}:v${v.versionNum}` })}
                      >
                        部署上线
                      </Button>
                    </div>
                  </div>
                  <div className="muted" style={{ fontSize: 12, marginTop: 4 }}>
                    {v.description} · 产物 <code>{v.artifactUri}</code> · {v.createdBy} · {formatDateTime(v.createdAt)}
                  </div>
                </div>
              ))}
            </div>
          </div>
        ) : null}
      </Drawer>

      <Modal
        open={verOpen}
        onClose={() => setVerOpen(false)}
        title="发布新模型版本"
        footer={
          <>
            <Button onClick={() => setVerOpen(false)}>取消</Button>
            <Button variant="primary" onClick={() => void addVersion()}>
              确认发布
            </Button>
          </>
        }
      >
        <div className="db-form-stack">
          <Field label="版本变更说明">
            <Input value={verDesc} onChange={(e) => setVerDesc(e.target.value)} />
          </Field>
          <Field label="模型产物 URI（选填）">
            <Input value={verUri} placeholder="s3://uqp-models/..." onChange={(e) => setVerUri(e.target.value)} />
          </Field>
        </div>
      </Modal>
    </div>
  );
};
