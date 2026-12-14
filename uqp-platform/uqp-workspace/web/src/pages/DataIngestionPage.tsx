import React, { useCallback, useEffect, useMemo, useState } from 'react';
import { lakehouseApi, type IngestionPipelineItem, type PrincipalItem } from '../api/lakehouseApi';
import { WorkspaceHttpError } from '../api/httpBackend';
import {
  Button,
  DataGrid,
  EmptyState,
  Field,
  Input,
  Modal,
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
  DatasourcePicker,
  KpiStrip,
  RunStatusTag,
  openSqlInEditor,
  safeErrMsg,
  useDefaultDatasource,
} from './lakehouse/shared';

interface ParsedCsv {
  columns: Array<{ name: string; inferredType: 'BIGINT' | 'DOUBLE' | 'VARCHAR' }>;
  rows: string[][];
}

function parseDelimitedText(raw: string): ParsedCsv {
  const lines = raw
    .split(/\r?\n/)
    .map((l) => l.trim())
    .filter(Boolean);
  if (lines.length === 0) return { columns: [], rows: [] };
  const sep = lines[0].includes('\t') ? '\t' : ',';
  const splitLine = (line: string) => line.split(sep).map((c) => c.trim().replace(/^"|"$/g, ''));
  const headers = splitLine(lines[0]).map((h, i) => h.replace(/[^A-Za-z0-9_]/g, '_') || `col_${i + 1}`);
  const rows = lines.slice(1, 5001).map(splitLine);
  const columns = headers.map((name, idx) => {
    const vals = rows.slice(0, 200).map((r) => r[idx] ?? '').filter((v) => v !== '');
    if (vals.length > 0 && vals.every((v) => /^-?\d+$/.test(v))) return { name, inferredType: 'BIGINT' as const };
    if (vals.length > 0 && vals.every((v) => /^-?\d+(\.\d+)?$/.test(v))) return { name, inferredType: 'DOUBLE' as const };
    return { name, inferredType: 'VARCHAR' as const };
  });
  return { columns, rows };
}

const CONNECTORS = [
  { type: 'FILE_UPLOAD', name: '本地 CSV / TSV / JSON 文件', desc: '解析本地文件，自动推断 Schema 并生成建表 / VALUES SQL', badge: '即用' },
  { type: 'MYSQL_SYNC', name: 'MySQL / MariaDB 同步', desc: '对接业务关系库与 UQP MySQL 联邦目录，实时探测表行数', badge: '关系库' },
  { type: 'KAFKA_STREAM', name: 'Kafka 流式入湖', desc: '配置主题、消费组与目标湖仓表映射，统一纳管接入管道', badge: '流式' },
  { type: 'S3_OBJECT', name: '对象存储 (S3 / OBS / MinIO)', desc: '从 Parquet / ORC / CSV 对象存储路径挂载或入湖', badge: '对象存储' },
  { type: 'DORIS_CLICKHOUSE', name: 'Doris / ClickHouse 实时数仓', desc: '对接 OLAP 引擎实时表并校验写入健康度', badge: 'OLAP' },
  { type: 'JDBC_GENERIC', name: '通用企业 JDBC / Hive', desc: '对接内部 PostgreSQL / Oracle / Hive Metastore 数据源', badge: '企业内网' },
];

export const DataIngestionPage: React.FC = () => {
  const defaultDs = useDefaultDatasource();
  const navigate = useAppStore((s) => s.navigate);
  const [tab, setTab] = useState<'add' | 'pipelines'>('add');
  const [pipelines, setPipelines] = useState<IngestionPipelineItem[]>([]);
  const [servicePrincipals, setServicePrincipals] = useState<PrincipalItem[]>([]);
  const [loading, setLoading] = useState(true);
  const [probingId, setProbingId] = useState<string | null>(null);
  const [triggeringId, setTriggeringId] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);

  // Local CSV/TSV parser workbench
  const [tableName, setTableName] = useState('uploaded_sales_sample');
  const [rawText, setRawText] = useState(
    'region,channel,orders,revenue\n华东,线上旗舰,128,45200.5\n华南,企业直客,96,68100.0\n华北,渠道分销,74,31900.2',
  );

  // File upload real ingestion approval modal
  const [uploadAprOpen, setUploadAprOpen] = useState(false);
  const [uDs, setUDs] = useState(defaultDs);
  const [uSchema, setUSchema] = useState('sandbox_upload');
  const [uWriteMode, setUWriteMode] = useState<'CREATE' | 'APPEND' | 'OVERWRITE'>('CREATE');
  const [uReason, setUReason] = useState('');

  // Pipeline release approval modal
  const [pipeAprTarget, setPipeAprTarget] = useState<IngestionPipelineItem | null>(null);
  const [pipeAprSpId, setPipeAprSpId] = useState('');
  const [pipeAprReason, setPipeAprReason] = useState('');

  // Create pipeline modal
  const [modalOpen, setModalOpen] = useState(false);
  const [pName, setPName] = useState('');
  const [pDesc, setPDesc] = useState('');
  const [pConn, setPConn] = useState('MYSQL_SYNC');
  const [pDs, setPDs] = useState(defaultDs);
  const [pSchema, setPSchema] = useState('tiny');
  const [pTable, setPTable] = useState('orders');
  const [pCron, setPCron] = useState('*/30 * * * *');

  const loadPipelines = useCallback(async () => {
    setLoading(true);
    try {
      const [list, sps] = await Promise.all([
        lakehouseApi.listIngestionPipelines(),
        lakehouseApi.listPrincipals('SERVICE_PRINCIPAL').catch(() => [] as PrincipalItem[]),
      ]);
      setPipelines(list.map((p) => ({ ...p, lastRows: null, lastMessage: null })));
      setServicePrincipals(sps.filter((sp) => sp.status === 'ACTIVE'));
    } catch (err) {
      toast.error('加载数据接入管道失败', safeErrMsg(err));
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    void loadPipelines();
  }, [loadPipelines]);

  const parsed = useMemo(() => parseDelimitedText(rawText), [rawText]);

  const generatedSql = useMemo(() => {
    if (parsed.columns.length === 0) return '-- 请上传或粘贴 CSV / TSV 文本数据';
    const ddlCols = parsed.columns.map((c) => `  ${c.name} ${c.inferredType}`).join(',\n');
    const valuesRows = parsed.rows.slice(0, 20).map((r) => {
      const cells = parsed.columns.map((c, i) => {
        const v = r[i] ?? '';
        if (c.inferredType === 'VARCHAR') return `'${v.replace(/'/g, "''")}'`;
        return v || 'NULL';
      });
      return `  (${cells.join(', ')})`;
    });
    const colNames = parsed.columns.map((c) => c.name).join(', ');
    return `-- 1) 参考建表 DDL\n-- CREATE TABLE ${tableName} (\n-- ${ddlCols.replace(/\n/g, '\n-- ')}\n-- );\n\n-- 2) 可直接在 Trino / Spark 运行的只读 VALUES 探测查询\nSELECT *\nFROM (VALUES\n${valuesRows.join(',\n')}\n) AS ${tableName} (${colNames});`;
  }, [parsed, tableName]);

  const handleFileChange = (e: React.ChangeEvent<HTMLInputElement>) => {
    const file = e.target.files?.[0];
    if (!file) return;
    setTableName(file.name.replace(/\.[^.]+$/, '').replace(/[^A-Za-z0-9_]/g, '_') || 'uploaded_table');
    const reader = new FileReader();
    reader.onload = () => {
      const content = String(reader.result ?? '');
      if (file.name.toLowerCase().endsWith('.json')) {
        try {
          const arr = JSON.parse(content) as Array<Record<string, unknown>>;
          if (Array.isArray(arr) && arr.length > 0) {
            const keys = Object.keys(arr[0]);
            const lines = [keys.join(','), ...arr.slice(0, 200).map((row) => keys.map((k) => String(row[k] ?? '')).join(','))];
            setRawText(lines.join('\n'));
            toast.success('JSON 文件解析成功', `${file.name} · ${arr.length} 条记录`);
            return;
          }
        } catch {
          toast.error('JSON 格式解析失败', '请上传对象数组格式的 JSON 文件');
          return;
        }
      }
      setRawText(content);
      toast.success('文件已载入解析', file.name);
    };
    reader.readAsText(file, 'utf-8');
  };

  const createPipeline = async () => {
    if (!pName.trim()) return;
    try {
      await lakehouseApi.createIngestionPipeline({
        name: pName.trim(),
        description: pDesc.trim(),
        connectorType: pConn,
        targetCid: pDs.cid,
        targetEngine: pDs.engine,
        targetCatalog: pDs.catalog,
        targetSchema: pSchema.trim(),
        targetTable: pTable.trim(),
        scheduleCron: pCron.trim(),
      });
      setModalOpen(false);
      setPName('');
      setPDesc('');
      toast.success('已注册数据接入管道');
      setTab('pipelines');
      await loadPipelines();
    } catch (err) {
      toast.error('创建接入管道失败', safeErrMsg(err));
    }
  };

  const submitFileUploadApproval = async () => {
    if (parsed.columns.length === 0 || parsed.rows.length === 0 || !tableName.trim() || !uSchema.trim()) return;
    setSubmitting(true);
    try {
      const created = await lakehouseApi.submitApproval({
        kind: 'DATA_INGESTION',
        title: `小文件入湖 · ${uSchema.trim()}.${tableName.trim()}`,
        reason: uReason.trim() || `导入本地文件数据（${parsed.rows.length} 行，${uWriteMode}）`,
        payload: {
          mode: 'FILE_UPLOAD',
          fileName: `${tableName.trim()}.csv`,
          targetEngine: uDs.engine,
          targetCid: uDs.cid,
          targetCatalog: uDs.catalog,
          targetSchema: uSchema.trim(),
          targetTable: tableName.trim(),
          writeMode: uWriteMode,
          columns: parsed.columns.map((c) => ({ name: c.name, type: c.inferredType })),
          rows: parsed.rows,
        },
      });
      setUploadAprOpen(false);
      setUReason('');
      toast.success('已提交小文件入湖审批', `单号 ${created.id}，获批后一键执行真实写入目标表`);
      navigate('approvals', { tab: 'mine' });
    } catch (err) {
      toast.error('提交入湖审批失败', safeErrMsg(err));
    } finally {
      setSubmitting(false);
    }
  };

  const openPipelineApproval = (p: IngestionPipelineItem) => {
    setPipeAprTarget(p);
    setPipeAprSpId(p.servicePrincipalId || servicePrincipals[0]?.id || '');
    setPipeAprReason('');
  };

  const submitPipelineApproval = async () => {
    if (!pipeAprTarget || !pipeAprSpId) return;
    setSubmitting(true);
    try {
      const created = await lakehouseApi.submitApproval({
        kind: 'DATA_INGESTION',
        title: `入湖管道上线 · ${pipeAprTarget.name}`,
        reason: pipeAprReason.trim() || `申请上线同步管道 ${pipeAprTarget.name}`,
        payload: {
          mode: 'PIPELINE',
          pipelineId: pipeAprTarget.id,
          servicePrincipalId: pipeAprSpId,
        },
      });
      setPipeAprTarget(null);
      toast.success('已提交管道上线审批', `单号 ${created.id}，获批并执行后可触发同步`);
      navigate('approvals', { tab: 'mine' });
    } catch (err) {
      toast.error('提交管道上线审批失败', safeErrMsg(err));
    } finally {
      setSubmitting(false);
    }
  };

  const triggerPipeline = async (p: IngestionPipelineItem) => {
    setTriggeringId(p.id);
    try {
      await lakehouseApi.triggerIngestionPipeline(p.id);
      toast.success('已触发入湖管道同步', p.name);
      await loadPipelines();
    } catch (err) {
      if (err instanceof WorkspaceHttpError && err.code === 'INGESTION_APPROVAL_REQUIRED') {
        toast.warning('该入湖管道尚未通过上线审批', '请先绑定 OAuth2 服务主体并提交上线审批');
        openPipelineApproval(p);
      } else {
        toast.error('触发管道同步失败', safeErrMsg(err));
      }
    } finally {
      setTriggeringId(null);
    }
  };

  const probePipeline = async (p: IngestionPipelineItem) => {
    setProbingId(p.id);
    setPipelines((prev) => prev.map((item) => item.id === p.id ? { ...item, lastRows: null, lastMessage: null } : item));
    try {
      const updated = await lakehouseApi.probeIngestionPipeline(p.id);
      setPipelines((prev) => prev.map((item) => item.id === p.id ? updated : item));
      if (updated.status === 'HEALTHY') {
        toast.success('实时探测成功');
      } else {
        toast.error('实时探测异常，请查看本次探测说明');
      }
    } catch (err) {
      toast.error('探测请求失败', safeErrMsg(err));
    } finally {
      setProbingId(null);
    }
  };

  return (
    <div className="db-page">
      <header className="db-page__header">
        <div className="db-page__title-group">
          <h1 className="db-page__title">数据接入</h1>
          <p className="db-page__subtitle">统一接入本地文件与外部数据库/消息队列连接器，支持实时 Schema 推断、VALUES SQL 生成与目标表健康探测。</p>
        </div>
        <div className="db-page__actions">
          <Button
            variant="primary"
            icon="plus"
            onClick={() => {
              setPDs(defaultDs);
              setModalOpen(true);
            }}
          >
            新建接入管道
          </Button>
        </div>
      </header>

      <div className="db-page__body">
        <KpiStrip
          items={[
            { label: '已支持连接器', value: CONNECTORS.length },
            { label: '租户接入管道', value: pipelines.length },
            { label: '探测健康管道', value: pipelines.filter((p) => p.status === 'HEALTHY').length },
          ]}
        />

        <div className="db-tabsline" style={{ marginBottom: 14 }}>
          <Tabs
            value={tab}
            onChange={(id) => setTab(id as 'add' | 'pipelines')}
            tabs={[
              { id: 'add', label: '添加数据与文件解析' },
              { id: 'pipelines', label: `连接与管道（${pipelines.length}）` },
            ]}
          />
        </div>

        {tab === 'add' ? (
          <div className="db-form-stack" style={{ gap: 20 }}>
            <div className="lh-card-grid">
              {CONNECTORS.map((c) => (
                <div key={c.type} className="lh-card">
                  <div className="lh-card__head">
                    <span className="lh-card__title">{c.name}</span>
                    <Tag tone="accent">{c.badge}</Tag>
                  </div>
                  <div className="lh-card__desc">{c.desc}</div>
                  <div className="lh-card__foot">
                    <span>连接器类型：{c.type}</span>
                    {c.type === 'FILE_UPLOAD' ? (
                      <Tag tone="success">下方直接使用</Tag>
                    ) : (
                      <Button
                        size="small"
                        onClick={() => {
                          setPConn(c.type);
                          setPDs(defaultDs);
                          setModalOpen(true);
                        }}
                      >
                        配置管道
                      </Button>
                    )}
                  </div>
                </div>
              ))}
            </div>

            <div className="lh-pane">
              <div className="lh-pane__head">
                <span>本地 CSV / TSV / JSON 文件解析与入湖 SQL 工作台</span>
                <div className="row gap-2">
                  <label className="db-btn db-btn--default db-btn--small" style={{ cursor: 'pointer' }}>
                    选择本地文件 (.csv/.tsv/.json)
                    <input type="file" accept=".csv,.tsv,.json,.txt" style={{ display: 'none' }} onChange={handleFileChange} />
                  </label>
                  <Button
                    size="small"
                    icon="terminal"
                    onClick={() => openSqlInEditor(`文件导入 · ${tableName}`, generatedSql, defaultDs)}
                  >
                    在 SQL 编辑器探测
                  </Button>
                  <Button
                    size="small"
                    variant="primary"
                    icon="shield"
                    disabled={parsed.columns.length === 0 || parsed.rows.length === 0}
                    onClick={() => {
                      setUDs(defaultDs);
                      setUploadAprOpen(true);
                    }}
                  >
                    提交入湖审批
                  </Button>
                </div>
              </div>
              <div className="lh-pane__body">
                <div className="db-form-grid" style={{ marginBottom: 12 }}>
                  <Field label="目标虚拟表名">
                    <Input value={tableName} onChange={(e) => setTableName(e.target.value)} />
                  </Field>
                  <Field label="自动推断字段类型">
                    <div className="row gap-1" style={{ flexWrap: 'wrap', paddingTop: 4 }}>
                      {parsed.columns.map((c) => (
                        <Tag key={c.name} tone="accent">
                          {c.name}: {c.inferredType}
                        </Tag>
                      ))}
                    </div>
                  </Field>
                </div>
                <div className="lh-split" style={{ minHeight: 280 }}>
                  <div>
                    <div style={{ fontSize: 12, fontWeight: 600, marginBottom: 6 }}>原始文本数据（可直接粘贴或上传文件）</div>
                    <Textarea
                      value={rawText}
                      style={{ fontFamily: 'var(--db-mono)', minHeight: 210 }}
                      onChange={(e) => setRawText(e.target.value)}
                    />
                  </div>
                  <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
                    <div style={{ fontSize: 12, fontWeight: 600 }}>数据预览（{parsed.rows.length} 行）</div>
                    <div style={{ height: 150, border: '1px solid var(--db-border-base)', borderRadius: 4, overflow: 'hidden' }}>
                      <DataGrid
                        ariaLabel="导入文件预览"
                        columns={parsed.columns.map((c) => ({ name: c.name, type: c.inferredType === 'VARCHAR' ? 'string' : 'double' }))}
                        rows={parsed.rows}
                      />
                    </div>
                    <pre className="db-sqlblock" style={{ maxHeight: 150 }}>
                      {generatedSql}
                    </pre>
                  </div>
                </div>
              </div>
            </div>
          </div>
        ) : loading ? (
          <div style={{ padding: 48, textAlign: 'center' }}>
            <Spinner size={24} label="正在加载接入管道…" />
          </div>
        ) : pipelines.length === 0 ? (
          <EmptyState
            icon="nav-data-ingestion"
            title="暂无数据接入管道"
            description="点击「新建接入管道」绑定目标数据源表，即可通过 UQP 网关实时探测目标表连通性与行数。"
            actions={
              <Button variant="primary" icon="plus" onClick={() => setModalOpen(true)}>
                新建接入管道
              </Button>
            }
          />
        ) : (
          <div className="db-table-scroll">
            <table className="db-table">
              <thead>
                <tr>
                  <th>管道名称</th>
                  <th>连接器</th>
                  <th>目标湖仓表</th>
                  <th>上线审批</th>
                  <th>状态</th>
                  <th>本次探测行数</th>
                  <th>本次探测说明</th>
                  <th>最近探测时间</th>
                  <th style={{ textAlign: 'right' }}>操作</th>
                </tr>
              </thead>
              <tbody>
                {pipelines.map((p) => (
                  <tr key={p.id}>
                    <td>
                      <strong>{p.name}</strong>
                      {p.description ? <div className="muted" style={{ fontSize: 12 }}>{p.description}</div> : null}
                    </td>
                    <td>
                      <Tag>{p.connectorType}</Tag>
                    </td>
                    <td className="db-nowrap">
                      <Tag tone="accent">{p.targetEngine}</Tag>{' '}
                      <code>{[p.targetCatalog, p.targetSchema, p.targetTable].filter(Boolean).join('.')}</code>
                    </td>
                    <td className="db-nowrap">
                      {p.approvedApprovalId ? (
                        <Tag tone="success" title={p.servicePrincipalId ? `服务主体 ${p.servicePrincipalId}` : undefined}>
                          已审批上线
                        </Tag>
                      ) : (
                        <Tag tone="warning">待上线审批</Tag>
                      )}
                    </td>
                    <td>
                      <RunStatusTag status={p.status} />
                    </td>
                    <td>{p.lastRows ?? '—'}</td>
                    <td>{p.lastMessage || '-'}</td>
                    <td className="db-nowrap">{p.lastRunAt ? formatDateTime(p.lastRunAt) : '未探测'}</td>
                    <td style={{ textAlign: 'right' }} className="db-nowrap">
                      <Button
                        size="small"
                        variant="ghost"
                        icon="shield"
                        onClick={() => openPipelineApproval(p)}
                      >
                        上线审批
                      </Button>{' '}
                      <Button
                        size="small"
                        variant="primary"
                        icon="play"
                        loading={triggeringId === p.id}
                        disabled={triggeringId !== null || probingId !== null}
                        onClick={() => void triggerPipeline(p)}
                      >
                        触发同步
                      </Button>{' '}
                      <Button
                        size="small"
                        loading={probingId === p.id}
                        disabled={probingId !== null}
                        onClick={() => void probePipeline(p)}
                      >
                        实时探测
                      </Button>{' '}
                      {p.canDelete ? <Button
                        size="small"
                        variant="ghost"
                        icon="trash"
                        onClick={async () => {
                          await lakehouseApi.deleteIngestionPipeline(p.id);
                          toast.success('已删除接入管道', p.name);
                          await loadPipelines();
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
        open={modalOpen}
        onClose={() => setModalOpen(false)}
        title="新建数据接入管道"
        footer={
          <>
            <Button onClick={() => setModalOpen(false)}>取消</Button>
            <Button variant="primary" disabled={!pName.trim()} onClick={() => void createPipeline()}>
              保存管道
            </Button>
          </>
        }
      >
        <div className="db-form-stack">
          <Field label="管道名称" required>
            <Input value={pName} placeholder="例如：核心订单库准实时同步管道" onChange={(e) => setPName(e.target.value)} />
          </Field>
          <Field label="连接器类型">
            <Select
              aria-label="连接器类型"
              value={pConn}
              options={CONNECTORS.map((c) => ({ value: c.type, label: c.name }))}
              onChange={setPConn}
            />
          </Field>
          <Field label="目标数据源">
            <DatasourcePicker value={`${pDs.cid}::${pDs.catalog}`} onChange={setPDs} />
          </Field>
          <div className="db-form-grid">
            <Field label="目标 Schema">
              <Input value={pSchema} placeholder="tiny" onChange={(e) => setPSchema(e.target.value)} />
            </Field>
            <Field label="目标表名">
              <Input value={pTable} placeholder="orders" onChange={(e) => setPTable(e.target.value)} />
            </Field>
          </div>
          <Field label="同步计划 Cron（选填）">
            <Input value={pCron} onChange={(e) => setPCron(e.target.value)} />
          </Field>
          <Field label="说明">
            <Input value={pDesc} onChange={(e) => setPDesc(e.target.value)} />
          </Field>
        </div>
      </Modal>
      <Modal
        open={uploadAprOpen}
        onClose={() => setUploadAprOpen(false)}
        title="提交小文件真实入湖审批（≤ 5,000 行）"
        width={580}
        footer={
          <>
            <Button onClick={() => setUploadAprOpen(false)}>取消</Button>
            <Button
              variant="primary"
              loading={submitting}
              disabled={!tableName.trim() || !uSchema.trim() || parsed.rows.length === 0}
              onClick={() => void submitFileUploadApproval()}
            >
              提交入湖审批
            </Button>
          </>
        }
      >
        <div className="db-form-stack">
          <div className="muted" style={{ fontSize: 12 }}>
            本次共解析 <strong>{parsed.rows.length}</strong> 行、<strong>{parsed.columns.length}</strong> 列。审批通过后，工作区将按所选写入模式自动通过统一权限链执行真实 <code>CREATE TABLE / INSERT INTO</code> 入湖并记录写入行数。
          </div>
          <Field label="目标数据源引擎">
            <DatasourcePicker value={`${uDs.cid}::${uDs.catalog}`} onChange={setUDs} />
          </Field>
          <div className="db-form-grid">
            <Field label="目标 Schema" required>
              <Input value={uSchema} placeholder="例如：sales 或 sandbox_upload" onChange={(e) => setUSchema(e.target.value)} />
            </Field>
            <Field label="目标表名" required>
              <Input value={tableName} onChange={(e) => setTableName(e.target.value)} />
            </Field>
          </div>
          <Field label="写入模式">
            <Select
              aria-label="写入模式"
              value={uWriteMode}
              options={[
                { value: 'CREATE', label: 'CREATE（建表并写入）' },
                { value: 'APPEND', label: 'APPEND（追加写入已有表）' },
                { value: 'OVERWRITE', label: 'OVERWRITE（清空并覆写已有表）' },
              ]}
              onChange={(v) => setUWriteMode(v as 'CREATE' | 'APPEND' | 'OVERWRITE')}
            />
          </Field>
          <Field label="入湖业务理由" required>
            <Textarea
              value={uReason}
              placeholder="例如：补充本月线下渠道维度映射表"
              onChange={(e) => setUReason(e.target.value)}
            />
          </Field>
        </div>
      </Modal>

      <Modal
        open={pipeAprTarget !== null}
        onClose={() => setPipeAprTarget(null)}
        title={pipeAprTarget ? `入湖管道上线审批 · ${pipeAprTarget.name}` : '入湖管道上线审批'}
        footer={
          <>
            <Button onClick={() => setPipeAprTarget(null)}>取消</Button>
            <Button
              variant="primary"
              loading={submitting}
              disabled={!pipeAprSpId}
              onClick={() => void submitPipelineApproval()}
            >
              提交上线审批
            </Button>
          </>
        }
      >
        <div className="db-form-stack">
          <div className="muted" style={{ fontSize: 12 }}>
            生产批处理入湖管道须绑定有效的企业 OAuth2.0 服务主体（不随个人离职中断），审批通过后由调度器凭服务主体运行。
          </div>
          <Field label="绑定 OAuth2.0 服务主体" required>
            {servicePrincipals.length === 0 ? (
              <div className="muted" style={{ fontSize: 12 }}>
                当前租户暂无可用服务主体，请先前往「审批与主体 → OAuth2 账号主体」同步或登记服务主体。
              </div>
            ) : (
              <Select
                aria-label="绑定服务主体"
                value={pipeAprSpId}
                options={servicePrincipals.map((sp) => ({
                  value: sp.id,
                  label: `${sp.account} (${sp.oauthClientId || sp.oauthSub})`,
                }))}
                onChange={setPipeAprSpId}
              />
            )}
          </Field>
          <Field label="上线理由" required>
            <Textarea
              value={pipeAprReason}
              placeholder="例如：核心订单增量同步上线，已校验源表与目标表映射"
              onChange={(e) => setPipeAprReason(e.target.value)}
            />
          </Field>
        </div>
      </Modal>
    </div>
  );
};
