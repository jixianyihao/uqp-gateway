import React, { useCallback, useEffect, useMemo, useState } from 'react';
import {
  lakehouseApi,
  toQueryResult,
  type AiEndpointItem,
  type GenieSpaceItem,
} from '../api/lakehouseApi';
import {
  Alert,
  Button,
  DataGrid,
  EmptyState,
  Field,
  Input,
  Modal,
  SearchInput,
  Segmented,
  Select,
  Spinner,
  Tag,
  Textarea,
  toast,
} from '../components';
import { ResultChart } from '../editor/ResultChart';
import { formatCell, formatDateTime, formatDuration } from '../lib/format';
import { useAppStore } from '../store/appStore';
import {
  CertificationBadges,
  DatasourcePicker,
  FavoriteStarButton,
  FilterChip,
  KpiStrip,
  PageBackHeader,
  RunStatusTag,
  openSqlInEditor,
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
  const [question, setQuestion] = useState('');
  const [asking, setAsking] = useState(false);
  const [msgView, setMsgView] = useState<Record<string, 'grid' | 'chart'>>({});

  const [createOpen, setCreateOpen] = useState(false);
  const [name, setName] = useState('');
  const [desc, setDesc] = useState('');
  const [domain, setDomain] = useState('核心营收');
  const [ds, setDs] = useState(defaultDs);
  const [schema, setSchema] = useState('tiny');
  const [tablesText, setTablesText] = useState('orders, customer, nation');
  const [instructions, setInstructions] = useState('金额口径以 orders.totalprice 为准，仅允许执行只读聚合与明细查询。');
  const [samplesText, setSamplesText] = useState('统计 orders 表总行数\n按优先级分组统计订单数和总金额\n查看 customer 表前 20 条明细');
  const [aiEndpointId, setAiEndpointId] = useState('builtin-uqp-sql');

  const loadList = useCallback(async () => {
    setLoading(true);
    try {
      const [s, eps] = await Promise.all([lakehouseApi.listGenieSpaces(), lakehouseApi.listAiEndpoints()]);
      setSpaces(s);
      setAiEndpoints(eps);
    } catch (err) {
      toast.error('加载智能问数空间失败', safeErrMsg(err));
    } finally {
      setLoading(false);
    }
  }, []);

  const openSpace = (id: string) => setNavParam('id', id);

  useEffect(() => {
    if (!navParams.id) {
      void loadList();
      return;
    }
    void lakehouseApi.getGenieSpace(navParams.id).then((space) => {
      setActiveSpace({ ...space, messages: [] });
    }).catch((err) => {
      toast.error('打开问数空间失败', safeErrMsg(err));
      void loadList();
    });
  }, [navParams.id, loadList]);

  const createSpace = async () => {
    if (!name.trim()) return;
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
      toast.success('已创建智能问数空间', created.name);
      setNavParam('id', created.id);
    } catch (err) {
      toast.error('创建问数空间失败', safeErrMsg(err));
    }
  };

  const ask = async (qText: string) => {
    const q = qText.trim();
    if (!activeSpace || !q || asking) return;
    setAsking(true);
    setQuestion('');
    try {
      const reply = await lakehouseApi.askGenie(activeSpace.id, q);
      setActiveSpace((space) => space && space.id === reply.spaceId
        ? { ...space, messages: [...(space.messages ?? []), reply] }
        : space);
    } catch (err) {
      toast.error('问数执行失败', safeErrMsg(err));
    } finally {
      setAsking(false);
    }
  };

  const filtered = useMemo(() => {
    const q = search.trim().toLowerCase();
    return spaces.filter((s) => {
      if (onlyFavorite && !s.favorite) return false;
      if (!q) return true;
      return s.name.toLowerCase().includes(q) || s.description.toLowerCase().includes(q) || s.owner.toLowerCase().includes(q);
    });
  }, [spaces, search, onlyFavorite]);

  if (activeSpace) {
    const msgs = activeSpace.messages ?? [];
    return (
      <div className="db-page">
        <PageBackHeader
          title={`智能问数 · ${activeSpace.name}`}
          subtitle={`只读问数 · ${activeSpace.engine} · ${activeSpace.catalog}.${activeSpace.schema} · 按你的数据权限查询，对话仅在本页显示`}
          onBack={() => setNavParam('id', undefined)}
        />

        <div className="db-page__body">
          <div className="lh-split">
            <div className="lh-pane">
              <div className="lh-pane__head">
                <span>空间上下文与示例提问</span>
              </div>
              <div className="lh-pane__body">
                <div style={{ marginBottom: 12 }}>
                  <div style={{ fontSize: 12, fontWeight: 600, marginBottom: 6 }}>空间配置的数据表</div>
                  <div className="row gap-1" style={{ flexWrap: 'wrap' }}>
                    {(activeSpace.tables ?? []).map((t) => (
                      <Tag key={t} tone="accent">
                        {t}
                      </Tag>
                    ))}
                  </div>
                </div>
                {activeSpace.instructions ? (
                  <div style={{ marginBottom: 14 }}>
                    <div style={{ fontSize: 12, fontWeight: 600, marginBottom: 4 }}>业务统计口径</div>
                    <div className="muted" style={{ fontSize: 12, lineHeight: 1.55 }}>
                      {activeSpace.instructions}
                    </div>
                  </div>
                ) : null}
                <div>
                  <div style={{ fontSize: 12, fontWeight: 600, marginBottom: 6 }}>快捷示例提问（点击即查）</div>
                  <div style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
                    {(activeSpace.sampleQuestions?.length
                      ? activeSpace.sampleQuestions
                      : ['统计总行数', '查看前 20 条明细', '查看表字段结构']
                    ).map((sq) => (
                      <Button key={sq} size="small" variant="default" onClick={() => void ask(sq)}>
                        {sq}
                      </Button>
                    ))}
                  </div>
                </div>
              </div>
            </div>

            <div className="lh-pane">
              <div className="lh-pane__head">
                <span>自然语言分析对话（强制只读 + 个人表权限校验）</span>
                <Tag tone="success">实时直连 UQP 网关</Tag>
              </div>
              <div className="lh-pane__body" style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
                <div style={{ flex: 1, overflowY: 'auto' }}>
                  {msgs.length === 0 ? (
                    <EmptyState
                      icon="nav-assistant"
                      title="开始自然语言问数"
                      description="输入中文业务问题或点击左侧示例，系统将结合真实表结构生成只读 SQL 并通过您的个人权限下发网关执行。"
                    />
                  ) : (
                    msgs.map((m) => {
                      const qr = toQueryResult(m.result, m.generatedSql);
                      const view = msgView[m.id] ?? 'grid';
                      const numIdx = qr ? qr.columns.findIndex((c) => /int|double|decimal|float|numeric|bigint/i.test(c.type)) : -1;
                      const xIdx = qr ? qr.columns.findIndex((c) => !/int|double|decimal|float|numeric|bigint/i.test(c.type)) : 0;
                      return (
                        <div key={m.id} style={{ marginBottom: 16 }}>
                          <div className="lh-chat-msg lh-chat-msg--user">
                            <strong>{m.account}：</strong>
                            {m.question}
                          </div>
                          <div className="lh-chat-msg">
                            <div className="row" style={{ justifyContent: 'space-between', marginBottom: 6 }}>
                              <div className="row gap-2">
                                <RunStatusTag status={m.status} />
                                <Tag>{m.engineMode === 'LLM_GATEWAY' ? '大模型生成' : 'Schema 引擎生成'}</Tag>
                                <span className="muted" style={{ fontSize: 12 }}>
                                  耗时 {formatDuration(m.durationMs)}
                                </span>
                              </div>
                              {m.generatedSql ? (
                                <Button
                                  size="small"
                                  variant="ghost"
                                  icon="terminal"
                                  onClick={() =>
                                    openSqlInEditor(`问数 · ${m.question.slice(0, 18)}`, m.generatedSql, {
                                      cid: activeSpace.cid,
                                      engine: activeSpace.engine,
                                      catalog: activeSpace.catalog,
                                      schema: activeSpace.schema,
                                    })
                                  }
                                >
                                  在 SQL 编辑器打开
                                </Button>
                              ) : null}
                            </div>
                            <div style={{ marginBottom: 8 }}>{m.answerText}</div>
                            {m.generatedSql ? (
                              <pre className="db-sqlblock" style={{ marginBottom: 10 }}>
                                {m.generatedSql}
                              </pre>
                            ) : null}
                            {m.errorMessage ? (
                              <Alert tone="error" title="网关执行拦截/报错">
                                {m.errorMessage}
                              </Alert>
                            ) : qr ? (
                              <div>
                                <div className="row" style={{ justifyContent: 'flex-end', marginBottom: 6 }}>
                                  <Segmented
                                    ariaLabel="问数结果视图"
                                    options={[
                                      { value: 'grid', label: '表格', icon: 'table' },
                                      { value: 'chart', label: '图表', icon: 'chart-bar' },
                                    ]}
                                    value={view}
                                    onChange={(v) => setMsgView((prev) => ({ ...prev, [m.id]: v as 'grid' | 'chart' }))}
                                  />
                                </div>
                                {view === 'chart' ? (
                                  <div style={{ height: 240 }}>
                                    <ResultChart
                                      result={qr}
                                      config={{ type: 'bar', x: xIdx >= 0 ? xIdx : 0, y: numIdx >= 0 ? [numIdx] : [0], group: null }}
                                      onConfigChange={() => undefined}
                                    />
                                  </div>
                                ) : (
                                  <div style={{ height: Math.min(260, Math.max(110, qr.rows.length * 32 + 44)), border: '1px solid var(--db-border-base)', borderRadius: 4, overflow: 'hidden' }}>
                                    <DataGrid
                                      ariaLabel="问数结果"
                                      columns={qr.columns}
                                      rows={qr.rows}
                                      formatCell={(v, col) => formatCell(v, (col.type ?? 'string') as import('../api/WorkspaceBackend').ColumnType)}
                                    />
                                  </div>
                                )}
                              </div>
                            ) : null}
                          </div>
                        </div>
                      );
                    })
                  )}
                </div>

                <div className="row gap-2" style={{ paddingTop: 10, borderTop: '1px solid var(--db-border-subtle)' }}>
                  <Input
                    value={question}
                    placeholder="输入您的中文业务问题，例如：按优先级分组统计订单数和总金额…"
                    onChange={(e) => setQuestion(e.target.value)}
                    onKeyDown={(e) => {
                      if (e.key === 'Enter' && question.trim()) void ask(question);
                    }}
                  />
                  <Button variant="primary" icon="send" loading={asking} disabled={!question.trim()} onClick={() => void ask(question)}>
                    提问并执行
                  </Button>
                </div>
              </div>
            </div>
          </div>
        </div>
      </div>
    );
  }

  return (
    <div className="db-page">
      <header className="db-page__header">
        <div className="db-page__title-group">
          <h1 className="db-page__title">智能问数空间</h1>
          <p className="db-page__subtitle">面向业务与分析师的受控自然语言问数（NL2SQL）：绑定授权表与业务口径，自动生成只读 SQL 并经 UQP 网关安全执行。</p>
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
            { label: '可用示例问题', value: spaces.reduce((s, sp) => s + (sp.sampleQuestions?.length ?? 0), 0) },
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
                    {sp.canEdit ? <FavoriteStarButton
                      active={sp.favorite}
                      onClick={async () => {
                        await lakehouseApi.updateGenieSpace(sp.id, { favorite: !sp.favorite });
                        await loadList();
                      }}
                    /> : null}
                    <button type="button" className="db-namecell__link lh-card__title" onClick={() => void openSpace(sp.id)}>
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
                    {sp.canDelete ? <Button
                      size="small"
                      variant="ghost"
                      icon="trash"
                      onClick={async () => {
                        await lakehouseApi.deleteGenieSpace(sp.id);
                        toast.success('已删除问数空间', sp.name);
                        await loadList();
                      }}
                    /> : null}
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
            <Button variant="primary" disabled={!name.trim()} onClick={() => void createSpace()}>
              创建并进入问数
            </Button>
          </>
        }
      >
        <div className="db-form-stack">
          <div className="db-form-grid">
            <Field label="空间名称" required>
              <Input value={name} placeholder="例如：核心营收订单问数助手" onChange={(e) => setName(e.target.value)} />
            </Field>
            <Field label="业务领域">
              <Input value={domain} onChange={(e) => setDomain(e.target.value)} />
            </Field>
          </div>
          <Field label="空间说明">
            <Input value={desc} placeholder="说明面向的业务团队与核心数据表" onChange={(e) => setDesc(e.target.value)} />
          </Field>
          <Field label="绑定数据源">
            <DatasourcePicker value={`${ds.cid}::${ds.catalog}`} onChange={setDs} />
          </Field>
          <div className="db-form-grid">
            <Field label="默认 Schema">
              <Input value={schema} placeholder="tiny" onChange={(e) => setSchema(e.target.value)} />
            </Field>
            <Field label="NL2SQL 模型引擎">
              <Select
                aria-label="问数模型"
                value={aiEndpointId}
                options={[
                  { value: 'builtin-uqp-sql', label: '内置 Schema 确定性引擎（零配置）' },
                  ...aiEndpoints.map((ep) => ({ value: ep.id, label: `${ep.name}（${ep.modelName}）` })),
                ]}
                onChange={setAiEndpointId}
              />
            </Field>
          </div>
          <Field label="授权表清单（逗号分隔）">
            <Input value={tablesText} onChange={(e) => setTablesText(e.target.value)} />
          </Field>
          <Field label="业务口径与安全指令">
            <Textarea value={instructions} onChange={(e) => setInstructions(e.target.value)} />
          </Field>
          <Field label="预设示例问题（每行一条）">
            <Textarea value={samplesText} onChange={(e) => setSamplesText(e.target.value)} />
          </Field>
        </div>
      </Modal>
    </div>
  );
};
