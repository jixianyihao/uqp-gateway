import React, { useMemo, useState } from 'react';
import type { CatalogAnnotation } from '../../api/lakehouse/catalog';
import type { DatasourceEntry } from '../../api/WorkspaceBackend';
import {
  Breadcrumb,
  Button,
  EmptyState,
  KeyValueList,
  SearchInput,
  Spinner,
  Tabs,
  Tag,
  toast,
} from '../../components';
import { Icon } from '../../icons/Icon';
import { copyText } from '../../lib/format';
import { useAppStore } from '../../store/appStore';
import { CatalogAnnotationsPanel } from './CatalogAnnotationsPanel';

interface CatalogViewProps {
  ds: DatasourceEntry;
  schemas: string[] | undefined;
  loading: boolean;
  isHttp: boolean;
  annotations: Record<string, CatalogAnnotation>;
  onAnnotationSaved: (next: CatalogAnnotation) => void;
  onOpenSchema: (ds: DatasourceEntry, schema: string) => void;
  onOpenSql: (sql: string, title: string) => void;
  onRefresh: () => void;
}

export const CatalogDetailView: React.FC<CatalogViewProps> = ({
  ds,
  schemas,
  loading,
  isHttp,
  annotations,
  onAnnotationSaved,
  onOpenSchema,
  onOpenSql,
  onRefresh,
}) => {
  const [tab, setTab] = useState('overview');
  const [search, setSearch] = useState('');

  const filtered = useMemo(() => {
    const q = search.trim().toLowerCase();
    return (schemas ?? []).filter((s) => !q || s.toLowerCase().includes(q));
  }, [schemas, search]);

  const catAnn = annotations[`CATALOG:${ds.catalog}`] ?? null;

  return (
    <>
      <header className="db-explorer__header">
        <div className="db-explorer__heading">
          <Breadcrumb items={[{ label: '数据目录', icon: 'catalog' }, { label: ds.catalog, icon: 'database' }]} />
          <div className="db-explorer__titlerow">
            <span className="db-explorer__title">{ds.name}（{ds.catalog}）</span>
            <Tag tone="teal">目录 (Catalog)</Tag>
            <Tag tone="neutral">{ds.engine}</Tag>
            <Tag tone="neutral">CID #{ds.cid}</Tag>
          </div>
        </div>
        <div className="db-page__actions">
          <Button
            icon="copy"
            onClick={async () => {
              if (await copyText(ds.catalog)) toast.success('已复制目录名', ds.catalog);
            }}
          >
            复制路径
          </Button>
          <Button icon="refresh" onClick={onRefresh}>刷新</Button>
          <Button
            variant="primary"
            icon="plus"
            onClick={() =>
              onOpenSql(
                `-- 新建 Schema（生产目录需经过表变更审批，沙箱前缀直通）\nCREATE SCHEMA IF NOT EXISTS "${ds.catalog}"."sandbox_new_schema";\n`,
                `新建 Schema · ${ds.catalog}`,
              )
            }
          >
            新建 Schema
          </Button>
        </div>
      </header>

      <div className="db-explorer__tabs">
        <Tabs
          tabs={[
            { id: 'overview', label: '概览', badge: schemas?.length },
            { id: 'details', label: '详情' },
            { id: 'permissions', label: '权限说明' },
          ]}
          value={tab}
          onChange={setTab}
          ariaLabel="目录详情页签"
        />
      </div>

      <div className="db-explorer__body">
        {tab === 'overview' ? (
          <div className="db-cat-two-col">
            <div>
              <div className="row" style={{ justifyContent: 'space-between', marginBottom: 10 }}>
                <div style={{ width: 280 }}>
                  <SearchInput value={search} onChange={setSearch} placeholder="搜索库（Schema）名称…" />
                </div>
                <Tag tone="neutral">{filtered.length} 个 Schema</Tag>
              </div>
              {loading && schemas === undefined ? (
                <div style={{ padding: 40, textAlign: 'center' }}>
                  <Spinner size={22} label="正在加载 Schema 清单…" />
                </div>
              ) : filtered.length === 0 ? (
                <EmptyState icon="schema" title="暂无匹配的 Schema" compact />
              ) : (
                <div className="db-page__tablewrap">
                  <table className="db-table">
                    <thead>
                      <tr>
                        <th>Schema 名称</th>
                        <th>认证状态</th>
                        <th>业务描述</th>
                        <th>治理标签</th>
                      </tr>
                    </thead>
                    <tbody>
                      {filtered.map((sch) => {
                        const ann = annotations[`SCHEMA:${ds.catalog}.${sch}`];
                        return (
                          <tr key={sch}>
                            <td>
                              <button
                                type="button"
                                className="db-namecell__link"
                                style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}
                                onClick={() => onOpenSchema(ds, sch)}
                              >
                                <Icon name="schema" size={14} />
                                {sch}
                              </button>
                            </td>
                            <td>
                              {ann?.certification === 'CERTIFIED' ? (
                                <Tag tone="success">已认证</Tag>
                              ) : ann?.certification === 'DEPRECATED' ? (
                                <Tag tone="danger">已废弃</Tag>
                              ) : (
                                <span className="muted">—</span>
                              )}
                            </td>
                            <td style={{ color: ann?.comment ? 'var(--db-text-primary)' : 'var(--db-text-subtle)' }}>
                              {ann?.comment || '—'}
                            </td>
                            <td>
                              <div className="row gap-1" style={{ flexWrap: 'wrap' }}>
                                {Object.entries(ann?.tags ?? {}).map(([k, v]) => (
                                  <Tag key={k}>{k}: {v}</Tag>
                                ))}
                              </div>
                            </td>
                          </tr>
                        );
                      })}
                    </tbody>
                  </table>
                </div>
              )}
            </div>

            <CatalogAnnotationsPanel
              title="关于此目录"
              cid={ds.cid}
              objectKind="CATALOG"
              objectFqn={ds.catalog}
              annotation={catAnn}
              canEdit={isHttp}
              onSaved={onAnnotationSaved}
              metaRows={[
                { label: '目录名称', value: ds.catalog },
                { label: '显示名称', value: ds.name },
                { label: '数据源 CID', value: ds.cid },
                { label: '引擎通道', value: ds.engine },
                { label: '可见 Schema 数', value: `${schemas?.length ?? 0} 个` },
              ]}
            />
          </div>
        ) : null}

        {tab === 'details' ? (
          <KeyValueList
            items={[
              { label: '数据源编号 (CID)', value: ds.cid },
              { label: 'Catalog 名称', value: ds.catalog },
              { label: '数据源别名', value: ds.name },
              { label: '执行引擎', value: ds.engine },
              { label: 'SQL 方言', value: (ds.dialect || 'trino').toUpperCase() },
            ]}
          />
        ) : null}

        {tab === 'permissions' ? (
          <EmptyState
            icon="shield"
            title="目录访问范围由租户允许清单与企业权限中心共同控制"
            description="本租户可用目录由控制台（uqp-console）的租户数据源允许清单分配；库下每张表的读写权限由企业权限中心（UQP_AUTHZ_URL）细粒度判定，点击任意数据表的「权限」页签可查看该表授权明细。"
          />
        ) : null}
      </div>
    </>
  );
};

interface SchemaViewProps {
  ds: DatasourceEntry;
  schema: string;
  tables: string[] | undefined;
  loading: boolean;
  isHttp: boolean;
  annotations: Record<string, CatalogAnnotation>;
  onAnnotationSaved: (next: CatalogAnnotation) => void;
  onOpenCatalog: (ds: DatasourceEntry) => void;
  onOpenTable: (fqn: string, ds: DatasourceEntry) => void;
  onOpenSql: (sql: string, title: string) => void;
  onRefresh: () => void;
}

export const SchemaDetailView: React.FC<SchemaViewProps> = ({
  ds,
  schema,
  tables,
  loading,
  isHttp,
  annotations,
  onAnnotationSaved,
  onOpenCatalog,
  onOpenTable,
  onOpenSql,
  onRefresh,
}) => {
  const navigate = useAppStore((s) => s.navigate);
  const [tab, setTab] = useState('overview');
  const [search, setSearch] = useState('');
  const [sortAsc, setSortAsc] = useState(true);

  const schemaFqn = `${ds.catalog}.${schema}`;
  const schAnn = annotations[`SCHEMA:${schemaFqn}`] ?? null;

  const filtered = useMemo(() => {
    const q = search.trim().toLowerCase();
    const list = (tables ?? []).filter((t) => !q || t.toLowerCase().includes(q));
    return [...list].sort((a, b) => (sortAsc ? a.localeCompare(b) : b.localeCompare(a)));
  }, [tables, search, sortAsc]);

  return (
    <>
      <header className="db-explorer__header">
        <div className="db-explorer__heading">
          <Breadcrumb
            items={[
              { label: '数据目录', icon: 'catalog' },
              { label: ds.catalog, icon: 'database', onClick: () => onOpenCatalog(ds) },
              { label: schema, icon: 'schema' },
            ]}
          />
          <div className="db-explorer__titlerow">
            <span className="db-explorer__title">{schema}</span>
            <Tag tone="accent">库 (Schema)</Tag>
            <Tag tone="neutral">{ds.catalog}</Tag>
          </div>
        </div>
        <div className="db-page__actions">
          <Button
            icon="copy"
            onClick={async () => {
              if (await copyText(schemaFqn)) toast.success('已复制 Schema 路径', schemaFqn);
            }}
          >
            复制路径
          </Button>
          <Button icon="refresh" onClick={onRefresh}>刷新</Button>
          <Button icon="upload" onClick={() => navigate('data-ingestion')}>
            上传文件入湖
          </Button>
          <Button
            variant="primary"
            icon="plus"
            onClick={() =>
              onOpenSql(
                `-- 在 ${schemaFqn} 下建表（沙箱库直通，生产库须提交表变更审批）\nCREATE TABLE IF NOT EXISTS "${ds.catalog}"."${schema}"."new_table" (\n  id BIGINT,\n  name VARCHAR,\n  created_at TIMESTAMP\n);\n`,
                `建表 DDL · ${schemaFqn}`,
              )
            }
          >
            新建数据表 (DDL)
          </Button>
        </div>
      </header>

      <div className="db-explorer__tabs">
        <Tabs
          tabs={[
            { id: 'overview', label: '概览', badge: tables?.length },
            { id: 'details', label: '详情' },
            { id: 'permissions', label: '权限说明' },
          ]}
          value={tab}
          onChange={setTab}
          ariaLabel="库详情页签"
        />
      </div>

      <div className="db-explorer__body">
        {tab === 'overview' ? (
          <div className="db-cat-two-col">
            <div>
              <div className="row" style={{ justifyContent: 'space-between', marginBottom: 10 }}>
                <div style={{ width: 280 }}>
                  <SearchInput value={search} onChange={setSearch} placeholder="搜索数据表名称…" />
                </div>
                <div className="row gap-2">
                  <Button size="small" variant="ghost" icon={sortAsc ? 'sort-asc' : 'sort-desc'} onClick={() => setSortAsc((v) => !v)}>
                    {sortAsc ? '名称升序' : '名称降序'}
                  </Button>
                  <Tag tone="neutral">{filtered.length} 张表</Tag>
                </div>
              </div>
              {loading && tables === undefined ? (
                <div style={{ padding: 40, textAlign: 'center' }}>
                  <Spinner size={22} label="正在加载数据表列表…" />
                </div>
              ) : filtered.length === 0 ? (
                <EmptyState icon="table" title="该库下暂无可见数据表" compact />
              ) : (
                <div className="db-page__tablewrap">
                  <table className="db-table">
                    <thead>
                      <tr>
                        <th>表名</th>
                        <th>认证状态</th>
                        <th>业务描述</th>
                        <th>治理标签</th>
                      </tr>
                    </thead>
                    <tbody>
                      {filtered.map((tbl) => {
                        const fqn = `${schemaFqn}.${tbl}`;
                        const ann = annotations[`TABLE:${fqn}`];
                        return (
                          <tr key={tbl}>
                            <td>
                              <button
                                type="button"
                                className="db-namecell__link"
                                style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}
                                onClick={() => onOpenTable(fqn, ds)}
                              >
                                <Icon name="table" size={14} />
                                {tbl}
                              </button>
                            </td>
                            <td>
                              {ann?.certification === 'CERTIFIED' ? (
                                <Tag tone="success">已认证</Tag>
                              ) : ann?.certification === 'DEPRECATED' ? (
                                <Tag tone="danger">已废弃</Tag>
                              ) : (
                                <span className="muted">—</span>
                              )}
                            </td>
                            <td style={{ color: ann?.comment ? 'var(--db-text-primary)' : 'var(--db-text-subtle)' }}>
                              {ann?.comment || '—'}
                            </td>
                            <td>
                              <div className="row gap-1" style={{ flexWrap: 'wrap' }}>
                                {Object.entries(ann?.tags ?? {}).map(([k, v]) => (
                                  <Tag key={k}>{k}: {v}</Tag>
                                ))}
                              </div>
                            </td>
                          </tr>
                        );
                      })}
                    </tbody>
                  </table>
                </div>
              )}
            </div>

            <CatalogAnnotationsPanel
              title="关于此库"
              cid={ds.cid}
              objectKind="SCHEMA"
              objectFqn={schemaFqn}
              annotation={schAnn}
              canEdit={isHttp}
              onSaved={onAnnotationSaved}
              metaRows={[
                { label: '库名 (Schema)', value: schema },
                { label: '所属目录', value: ds.catalog },
                { label: '所属数据源', value: `${ds.name} (#${ds.cid})` },
                { label: '数据表数量', value: `${tables?.length ?? 0} 张` },
              ]}
            />
          </div>
        ) : null}

        {tab === 'details' ? (
          <KeyValueList
            items={[
              { label: '完整路径', value: <code>{schemaFqn}</code> },
              { label: '所属目录', value: ds.catalog },
              { label: '数据源编号 (CID)', value: ds.cid },
              { label: '引擎', value: ds.engine },
            ]}
          />
        ) : null}

        {tab === 'permissions' ? (
          <EmptyState
            icon="shield"
            title="表级权限在企业权限中心按表精确授权"
            description="点击上方任意数据表进入「权限」页签，可查看该表在企业权限中心绑定的读写角色清单以及您的实时有效权限。"
          />
        ) : null}
      </div>
    </>
  );
};
