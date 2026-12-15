import React, { useEffect, useMemo, useState } from 'react';
import { lakehouseApi, type AiEndpointItem, type GenieSpaceItem } from '../api/lakehouseApi';
import {
  Button,
  EmptyState,
  Field,
  Input,
  Modal,
  SearchInput,
  Select,
  Spinner,
  Tag,
  Textarea,
  toast,
} from '../components';
import { GenieConversation } from './lakehouse/GenieConversation';
import { GenieQuickStart } from './lakehouse/GenieQuickStart';
import { metricCards, resolvedTables } from './lakehouse/genieThread';
import { formatDateTime } from '../lib/format';
import { useAppStore } from '../store/appStore';
import {
  CertificationBadges,
  DatasourcePicker,
  FavoriteStarButton,
  FilterChip,
  safeErrMsg,
  useDefaultDatasource,
} from './lakehouse/shared';

export const GeniePage: React.FC = () => {
  const navParams = useAppStore((s) => s.navParams);
  const setNavParam = useAppStore((s) => s.setNavParam);
  const defaultDs = useDefaultDatasource();
  const tenant = useAppStore(s => s.tenantId);
  const [selectedId, setSelectedId] = useState('');
  const [draft, setDraft] = useState('');
  const [loadError, setLoadError] = useState(false);
  const [revision, setRevision] = useState(0);
  const refresh = () => {
    setLoading(true);
    setRevision(n => n + 1);
  };

  const [spaces, setSpaces] = useState<GenieSpaceItem[]>([]);
  const [aiEndpoints, setAiEndpoints] = useState<AiEndpointItem[]>([]);
  const [loading, setLoading] = useState(true);
  const [search, setSearch] = useState('');
  const [onlyFavorite, setOnlyFavorite] = useState(false);

  const [activeSpace, setActiveSpace] = useState<GenieSpaceItem | null>(null);

  const [createOpen, setCreateOpen] = useState(false);
  const [name, setName] = useState('');
  const [desc, setDesc] = useState('');
  const [domain, setDomain] = useState('');
  const [ds, setDs] = useState(defaultDs);
  const [schema, setSchema] = useState('');
  const [tablesText, setTablesText] = useState('');
  const [instructions, setInstructions] = useState('');
  const [samplesText, setSamplesText] = useState('');
  const [aiEndpointId, setAiEndpointId] = useState('builtin-uqp-sql');

  const openSpace = (id: string) => setNavParam('id', id);

  useEffect(() => {
    let active = true;
    setActiveSpace(null);
    if (!navParams.id) {
      setLoading(true);
      setLoadError(false);
      void lakehouseApi.listGenieSpaces()
        .then(list => {
          if (active) setSpaces(list.filter(s => s.tenantId === tenant));
        })
        .catch(err => {
          if (!active) return;
          setSpaces([]);
          setLoadError(true);
          toast.error('加载专家列表失败', safeErrMsg(err));
        })
        .finally(() => {
          if (active) setLoading(false);
        });
      return () => { active = false; };
    }
    void lakehouseApi
      .getGenieSpace(navParams.id)
      .then((space) => {
        if (!active) return;
        if (space.id !== navParams.id || space.tenantId !== tenant) throw new Error('专家已变更，请重新选择');
        setActiveSpace({ ...space, messages: [] });
      })
      .catch((err) => {
        if (!active) return;
        toast.error('打开专家失败', safeErrMsg(err));
        setNavParam('id', undefined);
      });
    return () => {
      active = false;
    };
  }, [navParams.id, revision, setNavParam, tenant]);

  useEffect(() => {
    if (!createOpen) return;
    let active = true;
    void lakehouseApi
      .listAiEndpoints()
      .then((list) => {
        if (active) setAiEndpoints(list);
      })
      .catch(() => {
        if (active) setAiEndpoints([]);
      });
    return () => {
      active = false;
    };
  }, [createOpen]);

  const valid = !!name.trim() && !!ds.cid && tablesText.split(/[,，\n]/).some((t) => t.trim());
  const createSpace = async () => {
    if (!valid) return;
    try {
      const created = await lakehouseApi.createGenieSpace({
        name: name.trim(),
        description: desc.trim(),
        domain: domain.trim(),
        cid: ds.cid,
        engine: ds.engine,
        catalog: ds.catalog,
        schema: schema.trim(),
        tables: tablesText
          .split(/[,，\n]/)
          .map((s) => s.trim())
          .filter(Boolean),
        instructions: instructions.trim(),
        sampleQuestions: samplesText
          .split('\n')
          .map((s) => s.trim())
          .filter(Boolean),
        aiEndpointId,
      });
      setCreateOpen(false);
      setName('');
      setDesc('');
      setTablesText('');
      setInstructions('');
      setSamplesText('');
      setDomain('');
      setSchema('');
      setAiEndpointId('builtin-uqp-sql');
      toast.success('已创建专家', created.name);
      setNavParam('id', created.id);
    } catch (err) {
      toast.error('创建专家失败', safeErrMsg(err));
    }
  };

  const available = useMemo(() => spaces
    .filter(s => !s.deprecated && s.cid?.trim())
    .map(s => ({ ...s, tables: resolvedTables(s) }))
    .filter(s => s.tables.length > 0), [spaces]);
  const quickSpace = available.find(s => s.id === selectedId) ?? available.find(s => s.certified) ?? available[0];

  const filtered = useMemo(() => {
    const q = search.trim().toLowerCase();
    return spaces.filter((s) => {
      if (onlyFavorite && !s.favorite) return false;
      if (!q) return true;
      return [
        s.name, s.description, s.owner, s.domain, ...(s.tables ?? []), ...(s.sampleQuestions ?? []),
        ...metricCards(resolvedTables(s)).flatMap(c => [c.title, c.question]),
      ].some(text => text?.toLowerCase().includes(q));
    });
  }, [spaces, search, onlyFavorite]);

  if (navParams.id) {
    return activeSpace?.id === navParams.id ? (
      <GenieConversation key={activeSpace.id} space={activeSpace} onBack={() => setNavParam('id', undefined)} />
    ) : (
      <Spinner label="正在读取专家详情…" />
    );
  }

  const landing = (ask?: (question: string) => void) => (
    <div className="db-page genie-home">
      <header className="db-page__header">
        <div className="db-page__title-group">
          <h1 className="db-page__title">智能问数</h1>
          <p className="db-page__subtitle">选择专家，用业务问题查数据，继续追问、查看图表或保存 SQL。</p>
        </div>
        <div className="db-page__actions">
          <Button icon="refresh" onClick={refresh}>
            刷新
          </Button>
          <Button
            icon="plus"
            onClick={() => {
              setDs(defaultDs);
              setCreateOpen(true);
            }}
          >
            新建专家
          </Button>
        </div>
      </header>

      <div className="db-page__body">
        {ask && quickSpace && (
          <GenieQuickStart
            space={quickSpace} spaces={available} onSelect={setSelectedId}
            draft={draft} onDraft={setDraft}
            onAsk={question => {
              setSelectedId(quickSpace.id);
              if (question === draft.trim()) setDraft('');
              ask(question);
            }}
          />
        )}
        <div className="lh-filterbar">
          <h2>专家列表</h2>
          <div className="genie-home__search">
            <SearchInput value={search} placeholder="搜索专家、表名、指标或负责人…" onChange={setSearch} />
          </div>
          <FilterChip active={onlyFavorite} onClick={() => setOnlyFavorite((v) => !v)}>
            仅看收藏
          </FilterChip>
        </div>

        {loading ? (
          <div style={{ padding: 48, textAlign: 'center' }}>
            <Spinner size={24} label="正在加载专家列表…" />
          </div>
        ) : loadError ? (
          <EmptyState icon="nav-assistant" title="专家列表加载失败" description="请刷新后重试。" />
        ) : !filtered.length && spaces.length > 0 ? (
          <EmptyState icon="nav-assistant" title="没有匹配的专家"
            actions={<Button onClick={() => { setSearch(''); setOnlyFavorite(false); }}>清除筛选</Button>} />
        ) : filtered.length === 0 ? (
          <EmptyState
            icon="nav-assistant"
            title="暂无可用专家"
            description="请负责人将专家共享给你，或新建专家并绑定可读的数据表。"
            actions={
              <Button variant="primary" icon="plus" onClick={() => setCreateOpen(true)}>
                新建专家
              </Button>
            }
          />
        ) : (
          <div className="lh-card-grid">
            {filtered.map((sp) => (
              <div key={sp.id} className="lh-card">
                <div className="lh-card__head">
                  <div className="row gap-1">
                    {sp.canEdit ? (
                      <FavoriteStarButton
                        active={sp.favorite}
                        onClick={async () => {
                          await lakehouseApi.updateGenieSpace(sp.id, { favorite: !sp.favorite });
                          refresh();
                        }}
                      />
                    ) : null}
                    <button
                      type="button"
                      className="db-namecell__link lh-card__title"
                      onClick={() => void openSpace(sp.id)}
                    >
                      {sp.name}
                    </button>
                  </div>
                  <Tag tone="accent">{sp.engine}</Tag>
                </div>
                <div className="lh-card__desc">{sp.description || '这位专家可以根据绑定的数据表回答你的问题。'}</div>
                <CertificationBadges domain={sp.domain} certified={sp.certified} deprecated={sp.deprecated} />
                <div className="lh-card__foot">
                  <span>
                    {(sp.tables ?? []).length} 张表 · {formatDateTime(sp.updatedAt)}
                  </span>
                  <div className="row gap-1">
                    <Button size="small" variant="primary" onClick={() => void openSpace(sp.id)}>
                      向专家提问
                    </Button>
                    {sp.canDelete ? (
                      <Button
                        size="small"
                        variant="ghost"
                        icon="trash"
                        aria-label={`删除专家 ${sp.name}`}
                        onClick={async () => {
                          await lakehouseApi.deleteGenieSpace(sp.id);
                          toast.success('已删除专家', sp.name);
                          refresh();
                        }}
                      />
                    ) : null}
                  </div>
                </div>
              </div>
            ))}
          </div>
        )}
      </div>

      <Modal
        open={createOpen}
        onClose={() => setCreateOpen(false)}
        title="新建专家"
        width={640}
        footer={
          <>
            <Button onClick={() => setCreateOpen(false)}>取消</Button>
            <Button variant="primary" disabled={!valid} onClick={() => void createSpace()}>
              创建并开始问数
            </Button>
          </>
        }
      >
        <div className="db-form-stack">
          <div className="db-form-grid">
            <Field label="专家名称" required>
              <Input value={name} placeholder="终端维测分析" onChange={(e) => setName(e.target.value)} />
            </Field>
            <Field label="业务领域">
              <Input value={domain} onChange={(e) => setDomain(e.target.value)} />
            </Field>
          </div>
          <Field label="专家说明">
            <Input
              value={desc}
              placeholder="说明面向的业务团队与核心数据表"
              onChange={(e) => setDesc(e.target.value)}
            />
          </Field>
          <Field label="绑定数据源">
            <DatasourcePicker value={`${ds.cid}::${ds.catalog}`} onChange={setDs} />
          </Field>
          <div className="db-form-grid">
            <Field label="默认 Schema">
              <Input value={schema} placeholder="terminal_ops" onChange={(e) => setSchema(e.target.value)} />
            </Field>
            <Field label="问题解析方式">
              <Select
                aria-label="问题解析方式"
                value={aiEndpointId}
                options={[
                  { value: 'builtin-uqp-sql', label: '内置指标和表结构' },
                  ...aiEndpoints.map((ep) => ({ value: ep.id, label: `${ep.name}（${ep.modelName}）` })),
                ]}
                onChange={setAiEndpointId}
              />
            </Field>
          </div>
          <Field label="绑定数据表（逗号或换行分隔）" hint="专家会根据绑定表推荐起始问题，使用者仍需具备读表权限。">
            <Textarea
              rows={3}
              aria-label="绑定数据表"
              placeholder={'datalake.terminal_ops.device_activation\ndatalake.terminal_ops.fold_fingerprint\ndatalake.terminal_ops.app_weekly'}
              value={tablesText}
              onChange={(e) => setTablesText(e.target.value)}
            />
          </Field>
          <Field label="业务口径与安全指令">
            <Textarea value={instructions} onChange={(e) => setInstructions(e.target.value)} />
          </Field>
          <Field label="专家常用问题（每行一条）">
            <Textarea
              placeholder="昨天折叠屏指纹解锁率是多少？"
              value={samplesText}
              onChange={(e) => setSamplesText(e.target.value)}
            />
          </Field>
        </div>
      </Modal>
    </div>
  );

  if (loading || !quickSpace) return landing();
  return <GenieConversation key={revision} space={quickSpace} onBack={refresh} renderStart={landing} />;
};
