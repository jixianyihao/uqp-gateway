import React, { useCallback, useEffect, useMemo, useState } from 'react';
import {
  analyticsApi,
  type JupyterExecResult,
  type JupyterStatus,
  type NotebookItem,
} from '../api/lakehouse/analytics';
import {
  Alert,
  Button,
  EmptyState,
  Field,
  Input,
  Modal,
  SearchInput,
  Spinner,
  Tag,
  Textarea,
  toast,
} from '../components';
import { formatDateTime } from '../lib/format';
import { useAppStore } from '../store/appStore';
import { NotebookEditor } from './lakehouse/NotebookEditor';
import { DatasourcePicker, FilterChip, KpiStrip, safeErrMsg, useDefaultDatasource } from './lakehouse/shared';

const PYSPARK_SAMPLE = `import os
from pyspark.sql.connect.session import SparkSession
from pyspark.sql.connect.client import DefaultChannelBuilder

token = open("/etc/uqp/scs-token/token").read().strip() if os.path.isfile("/etc/uqp/scs-token/token") else ""
cb = DefaultChannelBuilder(os.environ.get("UQP_SPARK_CONNECT_URL", "sc://uqp-spark-connect.uqp.svc.cluster.local:15002"))
if token:
    cb.metadata = lambda: [("authorization", f"Bearer {token}")]
spark = SparkSession.builder.channelBuilder(cb).getOrCreate()
df = spark.sql("SELECT region, COUNT(*) AS cnt, ROUND(SUM(revenue), 2) AS total_rev FROM default.spark_sales GROUP BY region ORDER BY total_rev DESC")
rows = df.collect()
for r in rows:
    print(f"区域={r['region']} | 记录数={r['cnt']} | 总营收={r['total_rev']}")
`;

const PYTHON_SAMPLE = `import sys, platform, datetime
print("Python 版本:", sys.version.split()[0])
print("运行容器:", platform.node())
print("当前 UTC 时间:", datetime.datetime.now(datetime.timezone.utc).isoformat())
`;

export const NotebooksPage: React.FC = () => {
  const navParams = useAppStore((s) => s.navParams);
  const setNavParam = useAppStore((s) => s.setNavParam);
  const defaultDs = useDefaultDatasource();

  const [modeTab, setModeTab] = useState<'sql' | 'jupyter'>('sql');
  const [notebooks, setNotebooks] = useState<NotebookItem[]>([]);
  const [loading, setLoading] = useState(true);
  const [search, setSearch] = useState('');
  const [activeNb, setActiveNb] = useState<NotebookItem | null>(null);

  const [jpStatus, setJpStatus] = useState<JupyterStatus | null>(null);
  const [jpLoading, setJpLoading] = useState(false);
  const [jpBusy, setJpBusy] = useState(false);
  const [jpCode, setJpCode] = useState(PYSPARK_SAMPLE);
  const [jpExec, setJpExec] = useState<JupyterExecResult | null>(null);

  const [createOpen, setCreateOpen] = useState(false);
  const [newName, setNewName] = useState('');
  const [newDesc, setNewDesc] = useState('');
  const [newDs, setNewDs] = useState(defaultDs);
  const [newSchema, setNewSchema] = useState('tiny');

  const loadList = useCallback(async () => {
    setLoading(true);
    try {
      setNotebooks(await analyticsApi.listNotebooks());
    } catch (err) {
      toast.error('加载笔记本列表失败', safeErrMsg(err));
    } finally {
      setLoading(false);
    }
  }, []);

  const loadJupyter = useCallback(async () => {
    setJpLoading(true);
    try {
      setJpStatus(await analyticsApi.jupyterStatus());
    } catch (err) {
      toast.error('获取真实 Jupyter 实例状态失败', safeErrMsg(err));
    } finally {
      setJpLoading(false);
    }
  }, []);

  const openNotebook = (id: string) => setNavParam('id', id);

  useEffect(() => {
    if (!navParams.id) {
      void loadList();
      void loadJupyter();
      return;
    }
    void analyticsApi.getNotebook(navParams.id).then(setActiveNb).catch((err) => {
      toast.error('打开笔记本失败', safeErrMsg(err));
      void loadList();
    });
  }, [loadList, loadJupyter, navParams.id]);

  useEffect(() => {
    if (navParams.filter === 'create') {
      setNewDs(defaultDs);
      setCreateOpen(true);
      setNavParam('filter', undefined);
    }
    if (navParams.tab === 'jupyter') {
      setModeTab('jupyter');
    }
  }, [navParams.filter, navParams.tab, defaultDs, setNavParam]);

  const filtered = useMemo(() => {
    const q = search.trim().toLowerCase();
    if (!q) return notebooks;
    return notebooks.filter(
      (n) =>
        n.name.toLowerCase().includes(q) ||
        n.description.toLowerCase().includes(q) ||
        n.owner.toLowerCase().includes(q),
    );
  }, [notebooks, search]);

  const createNotebook = async () => {
    if (!newName.trim()) return;
    try {
      const created = await analyticsApi.createNotebook({
        name: newName.trim(),
        description: newDesc.trim(),
        defaultCid: newDs.cid,
        defaultEngine: newDs.engine,
        defaultCatalog: newDs.catalog,
        defaultSchema: newSchema.trim(),
      });
      setCreateOpen(false);
      setNewName('');
      setNewDesc('');
      toast.success('已创建交互式笔记本', created.name);
      setNavParam('id', created.id);
    } catch (err) {
      toast.error('创建笔记本失败', safeErrMsg(err));
    }
  };

  const runJupyterCode = async () => {
    if (!jpCode.trim()) return;
    setJpBusy(true);
    try {
      const res = await analyticsApi.jupyterExecute(jpCode);
      setJpExec(res);
      if (res.status === 'SUCCEEDED') {
        toast.success('Jupyter 内核执行完成', `耗时 ${res.durationMs} ms`);
      } else {
        toast.error('Jupyter 内核执行报错', res.error || '请查看输出');
      }
      void loadJupyter();
    } catch (err) {
      toast.error('执行 Jupyter 代码失败', safeErrMsg(err));
    } finally {
      setJpBusy(false);
    }
  };

  if (activeNb) {
    return (
      <NotebookEditor
        notebook={activeNb}
        onUpdated={setActiveNb}
        onBack={() => setNavParam('id', undefined)}
      />
    );
  }

  return (
    <div className="db-page">
      <header className="db-page__header">
        <div className="db-page__title-group">
          <h1 className="db-page__title">交互式笔记本与 Jupyter 实例</h1>
          <p className="db-page__subtitle">
            支持轻量 Trino SQL + Markdown 协同笔记本，以及真实容器化 JupyterLab 4（内置 PySpark 4.0.5 与 Trino 客户端）交互开发。
          </p>
        </div>
        <div className="db-page__actions">
          <Button
            icon="refresh"
            onClick={() => {
              void loadList();
              void loadJupyter();
            }}
          >
            刷新
          </Button>
          {modeTab === 'sql' ? (
            <Button
              variant="primary"
              icon="plus"
              onClick={() => {
                setNewDs(defaultDs);
                setCreateOpen(true);
              }}
            >
              新建 SQL 笔记本
            </Button>
          ) : jpStatus?.publicUrl ? (
            <Button
              variant="primary"
              icon="arrow-up-right"
              onClick={() => window.open(jpStatus.publicUrl, '_blank', 'noopener,noreferrer')}
            >
              新窗口打开完整 JupyterLab
            </Button>
          ) : null}
        </div>
      </header>

      <div className="db-page__body">
        <KpiStrip
          items={[
            { label: '轻量 SQL 笔记本', value: notebooks.length, sub: 'Trino 联邦分析 · 租户隔离' },
            { label: '累计 SQL 单元', value: notebooks.reduce((s, n) => s + (n.cellCount ?? 0), 0), sub: 'SQL / Markdown 混合单元' },
            {
              label: '真实 Jupyter 实例',
              value: jpStatus?.healthy ? '运行中' : jpStatus?.enabled ? jpStatus.state : '未配置',
              sub: jpStatus?.healthy
                ? `活跃内核 ${jpStatus.kernels?.length ?? 0} 个 · 工作文件 ${jpStatus.files?.length ?? 0} 个`
                : 'JupyterLab 4 + PySpark 4.0.5',
            },
          ]}
        />

        <div className="lh-filterbar" style={{ justifyContent: 'space-between' }}>
          <div className="row gap-2">
            <FilterChip active={modeTab === 'sql'} onClick={() => setModeTab('sql')}>
              轻量 Trino SQL 笔记本（{notebooks.length}）
            </FilterChip>
            <FilterChip active={modeTab === 'jupyter'} onClick={() => setModeTab('jupyter')}>
              我的 Jupyter 实例（Python / PySpark）
              {jpStatus?.healthy ? ' · 在线' : ''}
            </FilterChip>
          </div>
          {modeTab === 'sql' ? (
            <div style={{ width: 320 }}>
              <SearchInput value={search} placeholder="搜索笔记本名称、说明或作者…" onChange={setSearch} />
            </div>
          ) : null}
        </div>

        {modeTab === 'jupyter' ? (
          <div className="db-form-stack" style={{ gap: 16 }}>
            {jpLoading && !jpStatus ? (
              <div style={{ padding: 48, textAlign: 'center' }}>
                <Spinner size={24} label="正在连接真实 Jupyter 实例…" />
              </div>
            ) : !jpStatus?.enabled ? (
              <EmptyState
                icon="notebook"
                title="尚未配置真实 Jupyter 服务"
                description="请平台管理员在工作台部署参数中配置 UQP_JUPYTER_URL 与 UQP_JUPYTER_TOKEN。"
              />
            ) : (
              <>
                <div className="lh-card" style={{ padding: 16 }}>
                  <div className="row" style={{ justifyContent: 'space-between', flexWrap: 'wrap', gap: 10 }}>
                    <div className="row gap-2">
                      <strong>真实容器化 JupyterLab 4 实例</strong>
                      <Tag tone={jpStatus.healthy ? 'success' : 'danger'}>
                        {jpStatus.healthy ? '运行中（健康）' : jpStatus.state}
                      </Tag>
                      <Tag>PySpark 4.0.5 (Spark Connect)</Tag>
                      <Tag>Trino Python Client</Tag>
                    </div>
                    <div className="row gap-2">
                      <Button
                        size="small"
                        loading={jpBusy}
                        onClick={async () => {
                          setJpBusy(true);
                          try {
                            setJpStatus(await analyticsApi.jupyterStart());
                            toast.success('已就绪 Python 3 / PySpark 内核');
                          } catch (err) {
                            toast.error('启动 Jupyter 内核失败', safeErrMsg(err));
                          } finally {
                            setJpBusy(false);
                          }
                        }}
                      >
                        启动/唤醒内核
                      </Button>
                      <Button
                        size="small"
                        variant="ghost"
                        loading={jpBusy}
                        onClick={async () => {
                          setJpBusy(true);
                          try {
                            setJpStatus(await analyticsApi.jupyterStop());
                            toast.success('已释放空闲内核进程');
                          } catch (err) {
                            toast.error('停止内核失败', safeErrMsg(err));
                          } finally {
                            setJpBusy(false);
                          }
                        }}
                      >
                        释放内核
                      </Button>
                      {jpStatus.publicUrl ? (
                        <Button
                          size="small"
                          variant="primary"
                          icon="arrow-up-right"
                          onClick={() => window.open(jpStatus.publicUrl, '_blank', 'noopener,noreferrer')}
                        >
                          打开完整 JupyterLab
                        </Button>
                      ) : null}
                    </div>
                  </div>
                  {jpStatus.error ? (
                    <div style={{ marginTop: 10 }}>
                      <Alert tone="error" title="实例连接异常">
                        {jpStatus.error}
                      </Alert>
                    </div>
                  ) : null}
                  <div className="row gap-3" style={{ marginTop: 12, fontSize: 12.5, flexWrap: 'wrap' }}>
                    <span className="muted">
                      活跃内核：
                      {(jpStatus.kernels ?? []).length > 0
                        ? (jpStatus.kernels ?? []).map((k) => `${k.name}(${k.executionState})`).join('、')
                        : '暂无活跃内核（点击执行或启动将自动拉起）'}
                    </span>
                    <span className="muted">
                      工作区文件：
                      {(jpStatus.files ?? []).length > 0
                        ? (jpStatus.files ?? []).map((f) => f.name).join('、')
                        : '默认空目录'}
                    </span>
                  </div>
                </div>

                <div className="lh-card" style={{ padding: 16 }}>
                  <div className="row" style={{ justifyContent: 'space-between', marginBottom: 10, flexWrap: 'wrap', gap: 8 }}>
                    <strong>Python / PySpark 实时内核演练（直连真实 Jupyter Kernel WebSocket）</strong>
                    <div className="row gap-2">
                      <Button size="small" variant="ghost" onClick={() => setJpCode(PYSPARK_SAMPLE)}>
                        加载 PySpark ETL 示例
                      </Button>
                      <Button size="small" variant="ghost" onClick={() => setJpCode(PYTHON_SAMPLE)}>
                        加载 Python 环境探针
                      </Button>
                      <Button size="small" variant="primary" icon="play" loading={jpBusy} onClick={() => void runJupyterCode()}>
                        在真实内核中运行
                      </Button>
                    </div>
                  </div>
                  <Textarea
                    value={jpCode}
                    style={{ fontFamily: 'var(--db-mono)', minHeight: 160, fontSize: 12.5 }}
                    onChange={(e) => setJpCode(e.target.value)}
                  />
                  {jpExec ? (
                    <div style={{ marginTop: 12 }}>
                      <div className="row gap-2" style={{ marginBottom: 6 }}>
                        <Tag tone={jpExec.status === 'SUCCEEDED' ? 'success' : 'danger'}>
                          {jpExec.status === 'SUCCEEDED' ? '执行成功' : '执行报错'}
                        </Tag>
                        <span className="muted" style={{ fontSize: 12 }}>
                          Kernel ID: {jpExec.kernelId} · 耗时 {jpExec.durationMs} ms
                        </span>
                      </div>
                      <pre
                        style={{
                          margin: 0,
                          padding: 12,
                          borderRadius: 6,
                          background: '#0f172a',
                          color: '#e2e8f0',
                          fontSize: 12,
                          overflowX: 'auto',
                          whiteSpace: 'pre-wrap',
                        }}
                      >
                        {[jpExec.stdout, ...(jpExec.results ?? []), jpExec.stderr, jpExec.error]
                          .filter(Boolean)
                          .join('\n') || '（无标准输出）'}
                      </pre>
                    </div>
                  ) : null}
                </div>
              </>
            )}
          </div>
        ) : loading ? (
          <div style={{ padding: 48, textAlign: 'center' }}>
            <Spinner size={24} label="正在加载笔记本…" />
          </div>
        ) : filtered.length === 0 ? (
          <EmptyState
            icon="notebook"
            title="暂无交互式笔记本"
            description="创建多单元 SQL 笔记本，将文档说明、实时探索查询与可视化图表整合在同一画布中。"
            actions={
              <Button variant="primary" icon="plus" onClick={() => setCreateOpen(true)}>
                新建笔记本
              </Button>
            }
          />
        ) : (
          <div className="lh-card-grid">
            {filtered.map((nb) => (
              <div key={nb.id} className="lh-card">
                <div className="lh-card__head">
                  <button type="button" className="db-namecell__link lh-card__title" onClick={() => void openNotebook(nb.id)}>
                    {nb.name}
                  </button>
                  <Tag tone="accent">{nb.defaultEngine}</Tag>
                </div>
                <div className="lh-card__desc">{nb.description || '多单元湖仓探索笔记本'}</div>
                <div className="lh-card__foot">
                  <span>
                    {nb.cellCount ?? 0} 个单元 · {nb.owner} · {formatDateTime(nb.updatedAt)}
                  </span>
                  <div className="row gap-1">
                    <Button size="small" variant="primary" onClick={() => void openNotebook(nb.id)}>
                      打开
                    </Button>
                    {nb.canDelete ? <Button
                      size="small"
                      variant="ghost"
                      icon="trash"
                      onClick={async () => {
                        await analyticsApi.deleteNotebook(nb.id);
                        toast.success('已删除笔记本', nb.name);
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
        title="新建交互式笔记本"
        footer={
          <>
            <Button onClick={() => setCreateOpen(false)}>取消</Button>
            <Button variant="primary" disabled={!newName.trim()} onClick={() => void createNotebook()}>
              创建并打开
            </Button>
          </>
        }
      >
        <div className="db-form-stack">
          <Field label="笔记本名称" required>
            <Input value={newName} placeholder="例如：核心营收周报探索" onChange={(e) => setNewName(e.target.value)} />
          </Field>
          <Field label="说明">
            <Textarea value={newDesc} placeholder="分析目标与数据口径说明" onChange={(e) => setNewDesc(e.target.value)} />
          </Field>
          <Field label="默认执行数据源">
            <DatasourcePicker value={`${newDs.cid}::${newDs.catalog}`} onChange={setNewDs} />
          </Field>
          <Field label="默认 Schema（选填）">
            <Input value={newSchema} placeholder="例如：tiny" onChange={(e) => setNewSchema(e.target.value)} />
          </Field>
        </div>
      </Modal>
    </div>
  );
};
