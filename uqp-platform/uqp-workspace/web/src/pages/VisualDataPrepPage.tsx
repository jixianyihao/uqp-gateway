import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { engineeringApi, type PrepFlowItem } from '../api/lakehouse/engineering';
import type { DatasourceEntry } from '../api/WorkspaceBackend';
import { Button, EmptyState, Field, Input, Modal, SearchInput, Select, Spinner, Tag, toast } from '../components';
import { formatDateTime } from '../lib/format';
import { useAppStore } from '../store/appStore';
import { PrepWorkbench } from './lakehouse/PrepWorkbench';
import {
  CertificationBadges,
  FavoriteStarButton,
  FilterChip,
  KpiStrip,
  safeErrMsg,
} from './lakehouse/shared';

const sourceKey = (ds: DatasourceEntry) => JSON.stringify([ds.cid, ds.engine, ds.catalog]);

export function newPrepForm(sources: DatasourceEntry[]) {
  const lakes = sources.filter((ds) => ds.catalog.toLowerCase() === 'datalake');
  const preferred = lakes.find((ds) => ds.engine === 'TRINO') ?? lakes[0] ?? sources[0];
  return { name: '', description: '', sourceKey: preferred ? sourceKey(preferred) : '', schema: '', table: '' };
}

type PrepForm = ReturnType<typeof newPrepForm>;

export function selectPrepSource(form: PrepForm, key: string): PrepForm {
  return key === form.sourceKey ? form : { ...form, sourceKey: key, schema: '', table: '' };
}

export function prepFlowBody(form: PrepForm, sources: DatasourceEntry[]) {
  const source = sources.find((ds) => sourceKey(ds) === form.sourceKey);
  const name = form.name.trim();
  const sourceSchema = form.schema.trim();
  const sourceTable = form.table.trim();
  if (!source?.cid || !name || !sourceSchema || !sourceTable || sourceSchema.includes('.') || sourceTable.includes('.')) {
    return null;
  }
  return {
    name, description: form.description.trim(),
    sourceCid: source.cid, sourceEngine: source.engine, sourceCatalog: source.catalog,
    sourceSchema, sourceTable, steps: [],
  };
}

function CreatePrepModal({ onClose, onCreated }: {
  onClose: () => void;
  onCreated: (flow: PrepFlowItem) => void;
}) {
  const sources = useAppStore((s) => s.datasources);
  const [form, setForm] = useState(() => newPrepForm(sources));
  const [creating, setCreating] = useState(false);
  const source = sources.find((ds) => sourceKey(ds) === form.sourceKey);
  const body = prepFlowBody(form, sources);
  const path = [source?.catalog, form.schema.trim() || 'ods', form.table.trim() || 'device_activation'].filter(Boolean).join('.');
  const create = async () => {
    if (!body || creating) return;
    setCreating(true);
    try {
      const created = await engineeringApi.createPrepFlow(body);
      toast.success('已创建可视化数据准备流', created.name);
      onCreated(created);
    } catch (err) {
      toast.error('创建失败', safeErrMsg(err));
      setCreating(false);
    }
  };

  return (
    <Modal
      open
      onClose={() => { if (!creating) onClose(); }}
      title="新建可视化数据准备流"
      footer={
        <>
          <Button disabled={creating} onClick={onClose}>取消</Button>
          <Button variant="primary" disabled={!body} loading={creating} onClick={() => void create()}>
            创建并编排
          </Button>
        </>
      }
    >
      <div className="db-form-stack">
        <Field label="流程名称" required>
          <Input aria-label="流程名称" disabled={creating} value={form.name} placeholder="终端每日激活量"
            onChange={(e) => setForm({ ...form, name: e.target.value })} />
        </Field>
        <Field label="描述">
          <Input aria-label="流程描述" disabled={creating} value={form.description} placeholder="清洗目标与输出说明"
            onChange={(e) => setForm({ ...form, description: e.target.value })} />
        </Field>
        <Field label="数据源" required error={!source && (sources.length ? '请重新选择可用的数据源' : '当前租户暂无可用数据源')}>
          <Select
            aria-label="数据源"
            disabled={creating || !sources.length}
            value={source ? form.sourceKey : ''}
            placeholder="选择数据源"
            options={sources.map((ds) => ({
              value: sourceKey(ds), label: `[${ds.engine}] ${ds.name} · ${ds.catalog} · ${ds.cid}`,
            }))}
            onChange={(key) => setForm(selectPrepSource(form, key))}
          />
        </Field>
        <div className="db-form-grid">
          <Field label="源 Schema" required error={form.schema.includes('.') && '请单独填写 Schema 名称'}>
            <Input aria-label="源 Schema" disabled={creating || !source} value={form.schema} placeholder="ods"
              onChange={(e) => setForm({ ...form, schema: e.target.value })} />
          </Field>
          <Field label="源表名" required error={form.table.includes('.') && '请单独填写表名'}>
            <Input aria-label="源表名" disabled={creating || !source} value={form.table} placeholder="device_activation"
              onChange={(e) => setForm({ ...form, table: e.target.value })} />
          </Field>
        </div>
        {source && <div className="db-field__hint">{body ? '源表' : '表名示例'} <code>{path}</code></div>}
      </div>
    </Modal>
  );
}

export const VisualDataPrepPage: React.FC = () => {
  const tenant = useAppStore((s) => s.tenantId);
  const account = useAppStore((s) => s.userAccount);
  return <PrepFlowList key={JSON.stringify([tenant, account])} />;
};

function PrepFlowList() {
  const navParams = useAppStore((s) => s.navParams);
  const setNavParam = useAppStore((s) => s.setNavParam);

  const [flows, setFlows] = useState<PrepFlowItem[]>([]);
  const [loading, setLoading] = useState(true);
  const [search, setSearch] = useState('');
  const [onlyFavorite, setOnlyFavorite] = useState(false);
  const [editing, setEditing] = useState<PrepFlowItem | null>(null);

  const [createOpen, setCreateOpen] = useState(false);

  const latestRequest = useRef<symbol | null>(null);
  const loadList = useCallback(async () => {
    const request = Symbol();
    latestRequest.current = request;
    setLoading(true);
    try {
      const items = await engineeringApi.listPrepFlows();
      if (request === latestRequest.current) setFlows(items);
    } catch (err) {
      if (request !== latestRequest.current) return;
      setFlows([]);
      toast.error('加载数据准备流失败', safeErrMsg(err));
    } finally {
      if (request === latestRequest.current) setLoading(false);
    }
  }, []);

  useEffect(() => {
    void loadList();
    return () => { latestRequest.current = null; };
  }, [loadList]);

  useEffect(() => {
    if (navParams.filter === 'create') {
      setCreateOpen(true);
      setNavParam('filter', undefined);
    }
  }, [navParams.filter, setNavParam]);

  const filtered = useMemo(() => {
    const q = search.trim().toLowerCase();
    return flows.filter((f) => {
      if (onlyFavorite && !f.favorite) return false;
      if (!q) return true;
      return f.name.toLowerCase().includes(q) || f.sourceTable.toLowerCase().includes(q) || f.owner.toLowerCase().includes(q);
    });
  }, [flows, search, onlyFavorite]);

  const createModal = createOpen && (
    <CreatePrepModal
      onClose={() => setCreateOpen(false)}
      onCreated={(flow) => {
        setCreateOpen(false);
        setEditing(flow);
      }}
    />
  );

  if (editing) {
    return (
      <>
        <PrepWorkbench
          key={editing.id}
          initialFlow={editing}
          onBack={() => {
            setEditing(null);
            void loadList();
          }}
        />
        {createModal}
      </>
    );
  }

  return (
    <div className="db-page">
      <header className="db-page__header">
        <div className="db-page__title-group">
          <h1 className="db-page__title">可视化数据准备</h1>
          <p className="db-page__subtitle">逐步筛选、派生和聚合数据，检查异常记录。核对检查规则和结果 SQL 后，可生成只读作业草稿。</p>
        </div>
        <div className="db-page__actions">
          <Button icon="refresh" onClick={() => void loadList()}>
            刷新
          </Button>
          <Button variant="primary" icon="plus" onClick={() => setCreateOpen(true)}>
            新建数据准备流
          </Button>
        </div>
      </header>

      <div className="db-page__body">
        <KpiStrip
          items={[
            { label: '数据准备流总数', value: flows.length },
            { label: '官方认证', value: flows.filter((f) => f.certified).length },
            { label: '我的收藏', value: flows.filter((f) => f.favorite).length },
          ]}
        />

        <div className="lh-filterbar">
          <div style={{ width: 280 }}>
            <SearchInput value={search} placeholder="搜索流程名称或源表名…" onChange={setSearch} />
          </div>
          <FilterChip active={onlyFavorite} onClick={() => setOnlyFavorite((v) => !v)}>
            仅看收藏
          </FilterChip>
        </div>

        {loading ? (
          <div style={{ padding: 48, textAlign: 'center' }}>
            <Spinner size={24} label="正在加载数据准备流…" />
          </div>
        ) : filtered.length === 0 ? (
          <EmptyState
            icon="nav-visual-data-prep"
            title="暂无可视化数据准备流"
            description="选择任意湖仓真实数据表，以步骤化方式构建筛选、派生与分组聚合流水线。"
            actions={
              <Button variant="primary" icon="plus" onClick={() => setCreateOpen(true)}>
                新建数据准备流
              </Button>
            }
          />
        ) : (
          <div className="db-table-scroll">
            <table className="db-table">
              <thead>
                <tr>
                  <th>流程名称</th>
                  <th>源数据表</th>
                  <th>步骤数</th>
                  <th>标签</th>
                  <th>负责人</th>
                  <th>更新时间</th>
                  <th style={{ textAlign: 'right' }}>操作</th>
                </tr>
              </thead>
              <tbody>
                {filtered.map((flow) => (
                  <PrepFlowRow key={flow.id} flow={flow} onOpen={setEditing} onReload={loadList} />
                ))}
              </tbody>
            </table>
          </div>
        )}
      </div>

      {createModal}
    </div>
  );
}

export function PrepFlowRow({ flow, onOpen, onReload }: {
  flow: PrepFlowItem;
  onOpen: (flow: PrepFlowItem) => void;
  onReload: () => Promise<void>;
}) {
  const canEdit = flow.canEdit === true;
  const canDelete = flow.canDelete === true;
  const checks = flow.steps?.filter((step) => step.type === 'QUALITY') ?? [];
  const blocking = checks.filter((step) => step.action === 'FAIL').length;
  const mutate = async (action: 'favorite' | 'delete') => {
    if (action === 'favorite' ? !canEdit : !canDelete) return;
    try {
      if (action === 'favorite') {
        await engineeringApi.updatePrepFlow(flow.id, { favorite: !flow.favorite });
      } else {
        await engineeringApi.deletePrepFlow(flow.id);
        toast.success('已删除准备流', flow.name);
      }
    } catch (err) {
      toast.error(action === 'favorite' ? '修改收藏失败' : '删除准备流失败', safeErrMsg(err));
    }
    await onReload();
  };
  return (
    <tr>
      <td>
        <div className="db-namecell">
          {canEdit && <FavoriteStarButton active={flow.favorite} onClick={() => void mutate('favorite')} />}
          <button type="button" className="db-namecell__link" onClick={() => onOpen(flow)}>
            {flow.name}
          </button>
          {!canEdit && !canDelete && <Tag>只读</Tag>}
        </div>
      </td>
      <td className="db-nowrap">
        <Tag>{flow.sourceEngine}</Tag>{' '}
        <code>{[flow.sourceCatalog, flow.sourceSchema, flow.sourceTable].filter(Boolean).join('.')}</code>
      </td>
      <td>
        {flow.steps?.length ?? 0} 步{' '}
        {checks.length > 0 && (
          <Tag tone={blocking ? 'warning' : 'neutral'}>
            {checks.length} 项质量检查{blocking ? ` · ${blocking} 项阻断` : ''}
          </Tag>
        )}
      </td>
      <td>
        <CertificationBadges domain={flow.domain} certified={flow.certified} deprecated={flow.deprecated} />
      </td>
      <td>{flow.owner}</td>
      <td className="db-nowrap">{formatDateTime(flow.updatedAt)}</td>
      <td style={{ textAlign: 'right' }} className="db-nowrap">
        <Button size="small" variant={canEdit ? 'primary' : 'default'} onClick={() => onOpen(flow)}>
          {canEdit ? '进入编排' : '查看流程'}
        </Button>
        {canDelete && (
          <Button size="small" variant="ghost" icon="trash" aria-label={`删除准备流 ${flow.name}`}
            onClick={() => void mutate('delete')} />
        )}
      </td>
    </tr>
  );
}
