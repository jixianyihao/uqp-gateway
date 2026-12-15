import React, { useCallback, useEffect, useMemo, useState } from 'react';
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
import { starterQuestions } from './lakehouse/genieThread';
import { formatDateTime } from '../lib/format';
import { useAppStore } from '../store/appStore';
import {
  CertificationBadges,
  DatasourcePicker,
  FavoriteStarButton,
  FilterChip,
  KpiStrip,
  safeErrMsg,
  useDefaultDatasource,
} from './lakehouse/shared';

export const GeniePage: React.FC = () => {
  const navParams = useAppStore((s) => s.navParams);
  const setNavParam = useAppStore((s) => s.setNavParam);
  const defaultDs = useDefaultDatasource();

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

  const loadList = useCallback(async () => {
    setLoading(true);
    try {
      const s = await lakehouseApi.listGenieSpaces();
      setSpaces(s);
    } catch (err) {
      toast.error('加载智能问数空间失败', safeErrMsg(err));
    } finally {
      setLoading(false);
    }
  }, []);

  const openSpace = (id: string) => setNavParam('id', id);

  useEffect(() => {
    let active = true;
    setActiveSpace(null);
    if (!navParams.id) {
      void loadList();
      return;
    }
    void lakehouseApi
      .getGenieSpace(navParams.id)
      .then((space) => {
        if (!active) return;
        if (space.id !== navParams.id) throw new Error('空间已变更，请重新选择');
        setActiveSpace({ ...space, messages: [] });
      })
      .catch((err) => {
        if (!active) return;
        toast.error('打开问数空间失败', safeErrMsg(err));
        setNavParam('id', undefined);
      });
    return () => {
      active = false;
    };
  }, [navParams.id, loadList, setNavParam]);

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
      toast.success('已创建智能问数空间', created.name);
      setNavParam('id', created.id);
    } catch (err) {
      toast.error('创建问数空间失败', safeErrMsg(err));
    }
  };

  const filtered = useMemo(() => {
    const q = search.trim().toLowerCase();
    return spaces.filter((s) => {
      if (onlyFavorite && !s.favorite) return false;
      if (!q) return true;
      return (
        s.name.toLowerCase().includes(q) || s.description.toLowerCase().includes(q) || s.owner.toLowerCase().includes(q)
      );
    });
  }, [spaces, search, onlyFavorite]);

  if (navParams.id) {
    return activeSpace?.id === navParams.id ? (
      <GenieConversation key={activeSpace.id} space={activeSpace} onBack={() => setNavParam('id', undefined)} />
    ) : (
      <Spinner label="正在读取问数空间…" />
    );
  }

  return (
    <div className="db-page">
      <header className="db-page__header">
        <div className="db-page__title-group">
          <h1 className="db-page__title">智能问数空间</h1>
          <p className="db-page__subtitle">选择业务空间，用自己的表权限提问。可追问日期和分组，核对结果口径及 SQL。</p>
        </div>
        <div className="db-page__actions">
          <Button icon="refresh" onClick={() => void loadList()}>
            刷新
          </Button>
          <Button
            variant="primary"
            icon="plus"
            onClick={() => {
              setDs(defaultDs);
              setCreateOpen(true);
            }}
          >
            新建问数空间
          </Button>
        </div>
      </header>

      <div className="db-page__body">
        <KpiStrip
          items={[
            { label: '问数空间总数', value: spaces.length },
            { label: '可用起始问题', value: spaces.reduce((s, sp) => s + starterQuestions(sp.tables ?? [], sp.sampleQuestions ?? []).length, 0) },
          ]}
        />

        <div className="lh-filterbar">
          <div style={{ width: 280 }}>
            <SearchInput value={search} placeholder="搜索问数空间名称或说明…" onChange={setSearch} />
          </div>
          <FilterChip active={onlyFavorite} onClick={() => setOnlyFavorite((v) => !v)}>
            仅看收藏
          </FilterChip>
        </div>

        {loading ? (
          <div style={{ padding: 48, textAlign: 'center' }}>
            <Spinner size={24} label="正在加载智能问数空间…" />
          </div>
        ) : filtered.length === 0 ? (
          <EmptyState
            icon="nav-assistant"
            title="暂无智能问数空间"
            description="创建一个绑定真实数据源表的问数空间，即可通过自然语言直接查询并返回实时图表。"
            actions={
              <Button variant="primary" icon="plus" onClick={() => setCreateOpen(true)}>
                新建问数空间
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
                          await loadList();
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
                <div className="lh-card__desc">{sp.description || '绑定授权数据表的受控自然语言问数空间'}</div>
                <CertificationBadges domain={sp.domain} certified={sp.certified} deprecated={sp.deprecated} />
                <div className="lh-card__foot">
                  <span>
                    {(sp.tables ?? []).length} 张表 · {formatDateTime(sp.updatedAt)}
                  </span>
                  <div className="row gap-1">
                    <Button size="small" variant="primary" onClick={() => void openSpace(sp.id)}>
                      进入问数
                    </Button>
                    {sp.canDelete ? (
                      <Button
                        size="small"
                        variant="ghost"
                        icon="trash"
                        onClick={async () => {
                          await lakehouseApi.deleteGenieSpace(sp.id);
                          toast.success('已删除问数空间', sp.name);
                          await loadList();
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
        title="新建智能问数空间"
        width={640}
        footer={
          <>
            <Button onClick={() => setCreateOpen(false)}>取消</Button>
            <Button variant="primary" disabled={!valid} onClick={() => void createSpace()}>
              创建并进入问数
            </Button>
          </>
        }
      >
        <div className="db-form-stack">
          <div className="db-form-grid">
            <Field label="空间名称" required>
              <Input value={name} placeholder="终端维测分析" onChange={(e) => setName(e.target.value)} />
            </Field>
            <Field label="业务领域">
              <Input value={domain} onChange={(e) => setDomain(e.target.value)} />
            </Field>
          </div>
          <Field label="空间说明">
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
          <Field label="绑定数据表（逗号或换行分隔）" hint="空间会根据绑定表推荐起始问题，使用者仍需具备读表权限。">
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
          <Field label="预设示例问题（每行一条）">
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
};
