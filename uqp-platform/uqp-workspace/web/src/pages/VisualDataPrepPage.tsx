import React, { useCallback, useEffect, useMemo, useState } from 'react';
import { engineeringApi, type PrepFlowItem } from '../api/lakehouse/engineering';
import { Button, EmptyState, Field, Input, Modal, SearchInput, Spinner, Tag, toast } from '../components';
import { formatDateTime } from '../lib/format';
import { useAppStore } from '../store/appStore';
import { PrepWorkbench } from './lakehouse/PrepWorkbench';
import {
  CertificationBadges,
  DatasourcePicker,
  FavoriteStarButton,
  FilterChip,
  KpiStrip,
  safeErrMsg,
  useDefaultDatasource,
} from './lakehouse/shared';

export const VisualDataPrepPage: React.FC = () => {
  const navParams = useAppStore((s) => s.navParams);
  const setNavParam = useAppStore((s) => s.setNavParam);
  const defaultDs = useDefaultDatasource();

  const [flows, setFlows] = useState<PrepFlowItem[]>([]);
  const [loading, setLoading] = useState(true);
  const [search, setSearch] = useState('');
  const [onlyFavorite, setOnlyFavorite] = useState(false);
  const [editing, setEditing] = useState<PrepFlowItem | null>(null);

  const [createOpen, setCreateOpen] = useState(false);
  const [newName, setNewName] = useState('');
  const [newDesc, setNewDesc] = useState('');
  const [newDs, setNewDs] = useState(defaultDs);
  const [newSchema, setNewSchema] = useState('tiny');
  const [newTable, setNewTable] = useState('orders');

  const loadList = useCallback(async () => {
    setLoading(true);
    try {
      setFlows(await engineeringApi.listPrepFlows());
    } catch (err) {
      toast.error('加载数据准备流失败', safeErrMsg(err));
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    void loadList();
  }, [loadList]);

  useEffect(() => {
    if (navParams.filter === 'create') {
      setNewDs(defaultDs);
      setCreateOpen(true);
      setNavParam('filter', undefined);
    }
  }, [navParams.filter, defaultDs, setNavParam]);

  const createFlow = async () => {
    if (!newName.trim()) return;
    try {
      const created = await engineeringApi.createPrepFlow({
        name: newName.trim(),
        description: newDesc.trim(),
        sourceCid: newDs.cid,
        sourceEngine: newDs.engine,
        sourceCatalog: newDs.catalog,
        sourceSchema: newSchema.trim(),
        sourceTable: newTable.trim(),
        steps: [{ type: 'LIMIT', limit: 50 }],
      });
      setCreateOpen(false);
      setNewName('');
      setNewDesc('');
      toast.success('已创建可视化数据准备流', created.name);
      await loadList();
      setEditing(created);
    } catch (err) {
      toast.error('创建失败', safeErrMsg(err));
    }
  };

  const filtered = useMemo(() => {
    const q = search.trim().toLowerCase();
    return flows.filter((f) => {
      if (onlyFavorite && !f.favorite) return false;
      if (!q) return true;
      return f.name.toLowerCase().includes(q) || f.sourceTable.toLowerCase().includes(q) || f.owner.toLowerCase().includes(q);
    });
  }, [flows, search, onlyFavorite]);

  if (editing) {
    return (
      <PrepWorkbench
        initialFlow={editing}
        onBack={() => {
          setEditing(null);
          void loadList();
        }}
      />
    );
  }

  return (
    <div className="db-page">
      <header className="db-page__header">
        <div className="db-page__title-group">
          <h1 className="db-page__title">可视化数据准备</h1>
          <p className="db-page__subtitle">无需手写复杂嵌套 SQL，通过可视化步骤编排数据清洗、过滤与聚合，自动编译为只读 SQL 并一键预览或转定时作业。</p>
        </div>
        <div className="db-page__actions">
          <Button icon="refresh" onClick={() => void loadList()}>
            刷新
          </Button>
          <Button
            variant="primary"
            icon="plus"
            onClick={() => {
              setNewDs(defaultDs);
              setCreateOpen(true);
            }}
          >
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
                {filtered.map((f) => (
                  <tr key={f.id}>
                    <td>
                      <div className="db-namecell">
                        <FavoriteStarButton
                          active={f.favorite}
                          onClick={async () => {
                            await engineeringApi.updatePrepFlow(f.id, { favorite: !f.favorite });
                            await loadList();
                          }}
                        />
                        <button type="button" className="db-namecell__link" onClick={() => setEditing(f)}>
                          {f.name}
                        </button>
                      </div>
                    </td>
                    <td className="db-nowrap">
                      <Tag>{f.sourceEngine}</Tag>{' '}
                      <code>{[f.sourceCatalog, f.sourceSchema, f.sourceTable].filter(Boolean).join('.')}</code>
                    </td>
                    <td>{f.steps?.length ?? 0} 步</td>
                    <td>
                      <CertificationBadges domain={f.domain} certified={f.certified} deprecated={f.deprecated} />
                    </td>
                    <td>{f.owner}</td>
                    <td className="db-nowrap">{formatDateTime(f.updatedAt)}</td>
                    <td style={{ textAlign: 'right' }} className="db-nowrap">
                      <Button size="small" variant="primary" onClick={() => setEditing(f)}>
                        进入编排
                      </Button>{' '}
                      <Button
                        size="small"
                        variant="ghost"
                        icon="trash"
                        onClick={async () => {
                          await engineeringApi.deletePrepFlow(f.id);
                          toast.success('已删除准备流', f.name);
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
        title="新建可视化数据准备流"
        footer={
          <>
            <Button onClick={() => setCreateOpen(false)}>取消</Button>
            <Button variant="primary" disabled={!newName.trim() || !newTable.trim()} onClick={() => void createFlow()}>
              创建并编排
            </Button>
          </>
        }
      >
        <div className="db-form-stack">
          <Field label="流程名称" required>
            <Input value={newName} placeholder="例如：高价值订单清洗聚合流" onChange={(e) => setNewName(e.target.value)} />
          </Field>
          <Field label="描述">
            <Input value={newDesc} placeholder="清洗目标与输出说明" onChange={(e) => setNewDesc(e.target.value)} />
          </Field>
          <Field label="源数据源">
            <DatasourcePicker value={`${newDs.cid}::${newDs.catalog}`} onChange={setNewDs} />
          </Field>
          <div className="db-form-grid">
            <Field label="源 Schema" required>
              <Input value={newSchema} placeholder="例如：tiny" onChange={(e) => setNewSchema(e.target.value)} />
            </Field>
            <Field label="源表名" required>
              <Input value={newTable} placeholder="例如：orders" onChange={(e) => setNewTable(e.target.value)} />
            </Field>
          </div>
        </div>
      </Modal>
    </div>
  );
};
