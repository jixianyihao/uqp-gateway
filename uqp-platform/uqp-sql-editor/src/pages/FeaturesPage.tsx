import React, { useCallback, useEffect, useMemo, useState } from 'react';
import { lakehouseApi, type FeatureTableItem } from '../api/lakehouseApi';
import {
  Button,
  Drawer,
  EmptyState,
  Field,
  Input,
  KeyValueList,
  Modal,
  SearchInput,
  Spinner,
  Tag,
  Textarea,
  toast,
} from '../components';
import { formatDateTime, formatNumber } from '../lib/format';
import {
  DatasourcePicker,
  KpiStrip,
  openSqlInEditor,
  safeErrMsg,
  useDefaultDatasource,
} from './lakehouse/shared';

export const FeaturesPage: React.FC = () => {
  const defaultDs = useDefaultDatasource();
  const [features, setFeatures] = useState<FeatureTableItem[]>([]);
  const [loading, setLoading] = useState(true);
  const [search, setSearch] = useState('');
  const [profilingId, setProfilingId] = useState<string | null>(null);
  const [detail, setDetail] = useState<FeatureTableItem | null>(null);

  const [createOpen, setCreateOpen] = useState(false);
  const [name, setName] = useState('');
  const [desc, setDesc] = useState('');
  const [ds, setDs] = useState(defaultDs);
  const [schema, setSchema] = useState('tiny');
  const [tableName, setTableName] = useState('customer');
  const [primaryKeys, setPrimaryKeys] = useState('custkey');
  const [timestampCol, setTimestampCol] = useState('');
  const [featuresList, setFeaturesList] = useState('acctbal, mktsegment, nationkey');
  const [onlineStore, setOnlineStore] = useState('Redis 在线特征库');

  const loadList = useCallback(async () => {
    setLoading(true);
    try {
      setFeatures((await lakehouseApi.listFeatures()).map((ft) => ({ ...ft, lastProfile: null })));
    } catch (err) {
      toast.error('加载特征表目录失败', safeErrMsg(err));
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    void loadList();
  }, [loadList]);

  const filtered = useMemo(() => {
    const q = search.trim().toLowerCase();
    if (!q) return features;
    return features.filter(
      (f) =>
        f.name.toLowerCase().includes(q) ||
        f.tableName.toLowerCase().includes(q) ||
        f.owner.toLowerCase().includes(q),
    );
  }, [features, search]);

  const createFeature = async () => {
    if (!name.trim() || !tableName.trim()) return;
    try {
      const created = await lakehouseApi.createFeature({
        name: name.trim(),
        description: desc.trim(),
        cid: ds.cid,
        engine: ds.engine,
        catalog: ds.catalog,
        schema: schema.trim(),
        tableName: tableName.trim(),
        primaryKeys: primaryKeys
          .split(/[,，]/)
          .map((s) => s.trim())
          .filter(Boolean),
        timestampCol: timestampCol.trim(),
        features: featuresList
          .split(/[,，]/)
          .map((s) => s.trim())
          .filter(Boolean),
        onlineStore: onlineStore.trim(),
      });
      setCreateOpen(false);
      setName('');
      setDesc('');
      toast.success('已注册特征表', created.name);
      await loadList();
    } catch (err) {
      toast.error('注册特征表失败', safeErrMsg(err));
    }
  };

  const runProfile = async (ft: FeatureTableItem) => {
    setProfilingId(ft.id);
    setFeatures((prev) => prev.map((item) => item.id === ft.id ? { ...item, lastProfile: null } : item));
    try {
      const updated = await lakehouseApi.profileFeature(ft.id);
      setDetail(updated);
      setFeatures((prev) => prev.map((item) => item.id === ft.id ? updated : item));
      toast.success('实时特征画像已完成');
    } catch (err) {
      toast.error('特征画像执行失败', safeErrMsg(err));
    } finally {
      setProfilingId(null);
    }
  };

  const openFeatureJoinSql = (ft: FeatureTableItem) => {
    const fqn = [ft.catalog, ft.schema, ft.tableName].filter(Boolean).join('.');
    const cols = [...(ft.primaryKeys ?? []), ...(ft.features ?? [])];
    const selectClause = cols.length > 0 ? cols.join(', ') : '*';
    const sql = `-- 特征表 [${ft.name}] 样本抽取与特征 Join 模板\nSELECT ${selectClause}\nFROM ${fqn}\nLIMIT 100;`;
    openSqlInEditor(`特征读取 · ${ft.name}`, sql, { cid: ft.cid, engine: ft.engine, catalog: ft.catalog, schema: ft.schema });
  };

  return (
    <div className="db-page">
      <header className="db-page__header">
        <div className="db-page__title-group">
          <h1 className="db-page__title">特征库 (Feature Store)</h1>
          <p className="db-page__subtitle">将湖仓真实数据表注册为标准机器学习特征表，支持主键/时间键治理、一键直连网关计算字段完整率画像及生成特征 Join SQL。</p>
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
            注册特征表
          </Button>
        </div>
      </header>

      <div className="db-page__body">
        <KpiStrip
          items={[
            { label: '已注册特征表', value: features.length },
            { label: '本页已运行画像', value: features.filter((f) => Boolean(f.lastProfile)).length },
          ]}
        />

        <div className="lh-filterbar">
          <div style={{ width: 280 }}>
            <SearchInput value={search} placeholder="搜索特征表名、底层表名或负责人…" onChange={setSearch} />
          </div>
        </div>

        {loading ? (
          <div style={{ padding: 48, textAlign: 'center' }}>
            <Spinner size={24} label="正在加载特征库…" />
          </div>
        ) : filtered.length === 0 ? (
          <EmptyState
            icon="nav-features"
            title="暂无已注册特征表"
            description="绑定任意湖仓真实数据表（如 tpch.tiny.customer），立即执行实时特征行数与字段完整率画像。"
            actions={
              <Button variant="primary" icon="plus" onClick={() => setCreateOpen(true)}>
                注册第一张特征表
              </Button>
            }
          />
        ) : (
          <div className="db-table-scroll">
            <table className="db-table">
              <thead>
                <tr>
                  <th>特征表名称</th>
                  <th>绑定底层表</th>
                  <th>实体主键</th>
                  <th>在线存储</th>
                  <th>本次画像行数</th>
                  <th>负责人</th>
                  <th style={{ textAlign: 'right' }}>操作</th>
                </tr>
              </thead>
              <tbody>
                {filtered.map((ft) => (
                  <tr key={ft.id}>
                    <td>
                      <button type="button" className="db-namecell__link" onClick={() => setDetail(ft)}>
                        {ft.name}
                      </button>
                      {ft.description ? <div className="muted" style={{ fontSize: 12 }}>{ft.description}</div> : null}
                    </td>
                    <td className="db-nowrap">
                      <Tag tone="accent">{ft.engine}</Tag>{' '}
                      <code>{[ft.catalog, ft.schema, ft.tableName].filter(Boolean).join('.')}</code>
                    </td>
                    <td>
                      {(ft.primaryKeys ?? []).map((pk) => (
                        <Tag key={pk}>{pk}</Tag>
                      ))}
                    </td>
                    <td>{ft.onlineStore || '未启用'}</td>
                    <td className="db-nowrap">
                      {ft.lastProfile ? `${formatNumber(ft.lastProfile.totalRows)} 行` : <span className="muted">待运行</span>}
                    </td>
                    <td>{ft.owner}</td>
                    <td style={{ textAlign: 'right' }} className="db-nowrap">
                      <Button
                        size="small"
                        variant="primary"
                        icon="play"
                        loading={profilingId === ft.id}
                        disabled={profilingId !== null}
                        onClick={() => void runProfile(ft)}
                      >
                        实时特征画像
                      </Button>{' '}
                      <Button size="small" variant="ghost" icon="terminal" onClick={() => openFeatureJoinSql(ft)}>
                        特征 SQL
                      </Button>{' '}
                      {ft.canDelete ? <Button
                        size="small"
                        variant="ghost"
                        icon="trash"
                        onClick={async () => {
                          await lakehouseApi.deleteFeature(ft.id);
                          toast.success('已删除特征表', ft.name);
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
        title="注册特征表（绑定真实湖仓表）"
        width={620}
        footer={
          <>
            <Button onClick={() => setCreateOpen(false)}>取消</Button>
            <Button variant="primary" disabled={!name.trim() || !tableName.trim()} onClick={() => void createFeature()}>
              确认注册
            </Button>
          </>
        }
      >
        <div className="db-form-stack">
          <Field label="特征表名称" required>
            <Input value={name} placeholder="例如：客户消费能力特征宽表" onChange={(e) => setName(e.target.value)} />
          </Field>
          <Field label="绑定数据源">
            <DatasourcePicker value={`${ds.cid}::${ds.catalog}`} onChange={setDs} />
          </Field>
          <div className="db-form-grid">
            <Field label="底层 Schema">
              <Input value={schema} onChange={(e) => setSchema(e.target.value)} />
            </Field>
            <Field label="底层数据表名" required>
              <Input value={tableName} onChange={(e) => setTableName(e.target.value)} />
            </Field>
          </div>
          <div className="db-form-grid">
            <Field label="实体主键列（逗号分隔）">
              <Input value={primaryKeys} onChange={(e) => setPrimaryKeys(e.target.value)} />
            </Field>
            <Field label="时间戳键（选填）">
              <Input value={timestampCol} placeholder="event_ts" onChange={(e) => setTimestampCol(e.target.value)} />
            </Field>
          </div>
          <Field label="核心特征字段列表（逗号分隔）">
            <Input value={featuresList} onChange={(e) => setFeaturesList(e.target.value)} />
          </Field>
          <Field label="在线存储配置">
            <Input value={onlineStore} onChange={(e) => setOnlineStore(e.target.value)} />
          </Field>
          <Field label="描述与口径说明">
            <Textarea value={desc} onChange={(e) => setDesc(e.target.value)} />
          </Field>
        </div>
      </Modal>

      <Drawer open={Boolean(detail)} onClose={() => setDetail(null)} title={detail ? `特征画像详情 · ${detail.name}` : ''} width={640}>
        {detail ? (
          <div className="db-form-stack">
            <KeyValueList
              items={[
                { label: '底层湖仓表', value: [detail.catalog, detail.schema, detail.tableName].filter(Boolean).join('.') },
                { label: '主键列', value: (detail.primaryKeys ?? []).join(', ') || '-' },
                { label: '在线存储', value: detail.onlineStore || '未启用' },
                { label: '最近画像时间', value: detail.lastProfiledAt ? formatDateTime(detail.lastProfiledAt) : '尚未执行' },
              ]}
            />
            {detail.lastProfile ? (
              <div className="db-drawersection">
                <div className="db-drawersection__title">
                  网关实时字段画像（总记录数 {formatNumber(detail.lastProfile.totalRows)} · 抽样 {detail.lastProfile.sampleSize} 行）
                </div>
                <table className="db-table">
                  <thead>
                    <tr>
                      <th>字段名</th>
                      <th>类型</th>
                      <th>样本非空完整率</th>
                      <th>样本去重基数</th>
                    </tr>
                  </thead>
                  <tbody>
                    {(detail.lastProfile.columnStats ?? []).map((cs) => (
                      <tr key={cs.name}>
                        <td><code>{cs.name}</code></td>
                        <td><Tag>{cs.type}</Tag></td>
                        <td><strong>{cs.sampleCompletenessPct}%</strong></td>
                        <td>{cs.sampleDistinctCount}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            ) : (
              <EmptyState
                icon="play-circle"
                title="按你的数据权限计算实时画像"
                description="本次查询结果仅在当前页面显示。"
                actions={
                  <Button variant="primary" loading={profilingId === detail.id} onClick={() => void runProfile(detail)}>
                    立即执行实时画像
                  </Button>
                }
              />
            )}
          </div>
        ) : null}
      </Drawer>
    </div>
  );
};
