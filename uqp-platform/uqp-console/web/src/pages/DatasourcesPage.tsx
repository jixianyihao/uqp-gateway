// Console 只登记 Trino 已接入的 Catalog 和权限名。历史数据源保留在只读清单中。
import React, { useCallback, useEffect, useId, useRef, useState } from 'react';
import { ApiError } from '../api/client';
import { DataTable } from '../components/DataTable';
import { Field, FormSection, FormSheet, RadioGroup } from '../components/FormFields';
import {
  Btn,
  Card,
  EmptyContent,
  ErrorBlock,
  KpiRow,
  LoadingBlock,
  NameCell,
  PageLayout,
  Status,
} from '../components/Primitives';
import { Tip } from '../components/Tip';
import { fmtDateTime } from '../lib/format';
import { crumbsFor } from '../lib/nav';
import { effect, openPanel, useAppStore, type SheetContext } from '../store/appStore';
import {
  editableSource,
  getSources,
  matchesSource,
  saveTrinoSource,
  sourceStatus,
  visibleTenants,
  type Catalog,
  type Datasource,
} from './datasources';

const CID_RE = /^[A-Za-z0-9_-]{1,64}$/;
const CATALOG_RE = /^[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}$/;

interface CatalogRow extends Catalog {
  uid: number;
  permissionName: string;
}

function statusText(d: Datasource): React.ReactNode {
  const state = sourceStatus(d);
  if (state === 'on') return <Status kind="ok">启用</Status>;
  if (state === 'off') return <Status kind="off">停用</Status>;
  return <span className="muted">—</span>;
}

function catalogText(d: Datasource): React.ReactNode {
  if (!d.catalogs?.length) return <span className="muted">未登记</span>;
  return d.catalogs.map((c) => (
    <div key={c.name} style={{ overflowWrap: 'anywhere' }}>
      {c.name}
      {c.permissionName && c.permissionName !== c.name ? (
        <span className="muted">{` · 权限名 ${c.permissionName}`}</span>
      ) : null}
    </div>
  ));
}

/* ---------------- catalog 编辑器 ---------------- */

const CatalogEditor: React.FC<{
  rows: CatalogRow[];
  onChange: (next: CatalogRow[]) => void;
}> = ({ rows, onChange }) => {
  const seqRef = useRef(rows.length + 1);
  const addBtnRef = useRef<HTMLButtonElement>(null);
  const inputRefs = useRef<Record<number, HTMLInputElement | null>>({});

  const addRow = () => {
    const uid = seqRef.current++;
    onChange([...rows, { uid, name: '', permissionName: '' }]);
    requestAnimationFrame(() => inputRefs.current[uid]?.focus());
  };

  const removeRow = (uid: number) => {
    onChange(rows.filter((r) => r.uid !== uid));
    addBtnRef.current?.focus();
  };

  return (
    <div className="catalogs" role="group" aria-label="catalog 与权限名">
      <div className="catalog-row catalog-head" hidden={rows.length === 0}>
        <span>catalog 名</span>
        <span style={{ display: 'flex', alignItems: 'center' }}>
          权限名
          <Tip helpKey="permissionName" label="权限名说明" />
        </span>
        <span />
      </div>
      <div className="catalog-rows">
        {rows.map((r) => (
          <div key={r.uid} className="catalog-row">
            <input
              ref={(el) => {
                inputRefs.current[r.uid] = el;
              }}
              type="text"
              className="input"
              aria-label="catalog 名"
              autoComplete="off"
              spellCheck={false}
              maxLength={128}
              value={r.name}
              onChange={(e) => onChange(rows.map((x) => (x.uid === r.uid ? { ...x, name: e.target.value } : x)))}
            />
            <input
              type="text"
              className="input"
              aria-label="权限名"
              placeholder="同 catalog 名"
              autoComplete="off"
              spellCheck={false}
              maxLength={128}
              value={r.permissionName}
              onChange={(e) =>
                onChange(rows.map((x) => (x.uid === r.uid ? { ...x, permissionName: e.target.value } : x)))
              }
            />
            <Btn kind="text-danger" ariaLabel="移除这一行 catalog" onClick={() => removeRow(r.uid)}>
              移除
            </Btn>
          </div>
        ))}
      </div>
      <button ref={addBtnRef} type="button" className="btn btn-secondary" onClick={addRow}>
        添加 catalog
      </button>
    </div>
  );
};

function validateCatalogs(rows: CatalogRow[]): string | null {
  const seen = new Set<string>();
  for (const r of rows) {
    const name = r.name.trim();
    const perm = r.permissionName.trim();
    if (!name && perm) return '有一行只填了权限名，请补上 catalog 名或移除这一行。';
    if (!name) continue;
    if (!CATALOG_RE.test(name)) return `catalog 名“${name}”只能用字母、数字、下划线、点和短横线。`;
    if (perm && !CATALOG_RE.test(perm)) return `权限名“${perm}”只能用字母、数字、下划线、点和短横线。`;
    const key = name.toLowerCase();
    if (seen.has(key)) return `catalog 名“${name}”重复了（不分大小写）。`;
    seen.add(key);
  }
  return null;
}

const DataSourcePanelForm: React.FC<{
  sheet: SheetContext;
  ds: Datasource | null;
  sources: Datasource[];
  reload: () => void;
}> = ({ sheet, ds, sources, reload }) => {
  const cidId = useId();
  const nameId = useId();
  const [cid, setCid] = useState(ds?.cid ?? '');
  const [name, setName] = useState(ds?.name ?? '');
  const [status, setStatus] = useState(ds?.status ?? 'ACTIVE');
  const [catalogs, setCatalogs] = useState<CatalogRow[]>(() =>
    (ds?.catalogs ?? []).map((c, i) => ({ uid: i + 1, name: c.name, permissionName: c.permissionName || '' })),
  );
  const [errors, setErrors] = useState<Record<string, string | null>>({});

  const clearErr = (field: string) => {
    if (errors[field]) setErrors((prev) => ({ ...prev, [field]: null }));
  };

  return (
    <FormSheet
      sheet={sheet}
      kind="panel"
      doneText={effect('已保存')}
      onValidate={() => {
        const next: Record<string, string | null> = {};
        if (!ds) {
          if (!cid.trim()) next.cid = '请填写数据源编号。';
          else if (!CID_RE.test(cid.trim())) next.cid = '只能用字母、数字、下划线和短横线。';
          else if (sources.some((d) => d.cid === cid.trim())) next.cid = '该编号已登记，请使用其他编号。';
        }
        if (!name.trim()) next.name = '请填写名称。';
        const error = validateCatalogs(catalogs);
        if (error) next.catalogs = error;
        setErrors(next);
        return { fieldErrors: next };
      }}
      onApiFieldError={(field, msg) => {
        const fields = ds ? ['name', 'status', 'catalogs'] : ['cid', 'name', 'status', 'catalogs'];
        if (!fields.includes(field)) return false;
        setErrors((prev) => ({ ...prev, [field]: msg }));
        return true;
      }}
      onSubmit={async () => {
        await saveTrinoSource(ds, { cid, name, status, catalogs });
        reload();
      }}
    >
      {!ds ? (
        <Field
          name="cid"
          label="数据源编号（CID）"
          htmlFor={cidId}
          required
          hint="调用方通过该编号指定数据源，创建后不可修改"
          error={errors.cid}
        >
          <input
            id={cidId}
            type="text"
            className="input input-short"
            maxLength={64}
            placeholder="例如 10"
            autoComplete="off"
            spellCheck={false}
            value={cid}
            onChange={(e) => {
              setCid(e.target.value);
              clearErr('cid');
            }}
          />
        </Field>
      ) : null}

      <Field name="name" label="名称" htmlFor={nameId} required error={errors.name}>
        <input
          id={nameId}
          type="text"
          className="input"
          maxLength={128}
          placeholder="例如 维测湖仓"
          autoComplete="off"
          spellCheck={false}
          value={name}
          onChange={(e) => {
            setName(e.target.value);
            clearErr('name');
          }}
        />
      </Field>

      <Field name="status" label="状态" error={errors.status}>
        <RadioGroup
          options={[
            { value: 'ACTIVE', label: '启用' },
            { value: 'INACTIVE', label: '停用' },
          ]}
          value={status}
          onChange={(value) => {
            setStatus(value);
            clearErr('status');
          }}
        />
      </Field>
      <FormSection title="Trino Catalog" tipKey="catalog" />
      <p className="field-hint">
        请先在 Trino 配置连接器，再填写实际的 Catalog 名称。与 Spark 共用表时，两侧应使用相同的企业权限名。
      </p>
      <Field name="catalogs" error={errors.catalogs}>
        <CatalogEditor
          rows={catalogs}
          onChange={(next) => {
            setCatalogs(next);
            sheet.markDirty();
            clearErr('catalogs');
          }}
        />
      </Field>
    </FormSheet>
  );
};

export default function DatasourcesPage(): React.ReactElement {
  const platformAdmin = useAppStore((s) => s.platformAdmin);
  const [sources, setSources] = useState<Datasource[] | null>(null);
  const [err, setErr] = useState<unknown>(null);
  const [filter, setFilter] = useState('all');
  const [kw, setKw] = useState('');
  const aliveRef = useRef(true);
  const load = useCallback(async () => {
    try {
      const rows = await getSources();
      if (!aliveRef.current) return;
      setSources(rows);
      setErr(null);
    } catch (e) {
      if (!aliveRef.current || (e instanceof ApiError && e.handled)) return;
      setErr(e);
    }
  }, []);

  useEffect(() => {
    aliveRef.current = true;
    void load();
    return () => {
      aliveRef.current = false;
    };
  }, [load]);

  const editable = (d: Datasource) => platformAdmin && editableSource(d);
  const open = (ds: Datasource | null) => {
    if (!platformAdmin || !sources || (ds && !editable(ds))) return;
    openPanel({
      title: ds ? `编辑数据源 ${ds.name}` : '新建 Trino 数据源',
      subtitle: ds ? `编号 ${ds.cid} · Trino · 最后修改 ${fmtDateTime(ds.updatedAt)}` : null,
      render: (sheet) => <DataSourcePanelForm sheet={sheet} ds={ds} sources={sources} reload={() => void load()} />,
    });
  };
  const renderContent = (): React.ReactNode => {
    if (err) return <ErrorBlock err={err} retry={() => void load()} what="数据源列表" />;
    if (!sources) return <LoadingBlock />;

    const list = sources.filter((d) => d.engine === 'TRINO');
    const legacy = sources.filter((d) => d.engine !== 'TRINO' && matchesSource(d, kw, platformAdmin));
    const active = list.filter((d) => sourceStatus(d) === 'on');
    const disabled = list.filter((d) => sourceStatus(d) === 'off');
    const catalogs = active.flatMap((d) => d.catalogs || []);
    const permissions = new Set(catalogs.map((c) => c.permissionName || c.name));
    const rows = list.filter(
      (d) => (filter === 'all' || filter === sourceStatus(d)) && matchesSource(d, kw, platformAdmin),
    );
    const tenantColumn = platformAdmin && {
      label: '目录可见租户',
      render: (d: Datasource) => <span style={{ overflowWrap: 'anywhere' }}>{visibleTenants(d) || '—'}</span>,
    };
    return (
      <div className="pool-overview-stack">
        <KpiRow
          items={[
            {
              label: 'Trino 数据源',
              value: `${list.length} 个`,
              sub: '全部登记',
              accent: 'var(--water)',
              onClick: () => setFilter('all'),
            },
            {
              label: '已启用',
              value: `${active.length} 个`,
              sub: `已停用 ${disabled.length} 个`,
              accent: 'var(--ok)',
              onClick: () => setFilter('on'),
            },
            { label: 'Catalog', value: `${catalogs.length} 个`, sub: '按启用的数据源统计' },
            { label: '权限名', value: `${permissions.size} 个`, sub: '相同权限名只计一次' },
          ]}
        />
        <Card title="Trino 数据源目录" flush>
          <div className="pool-toolbar">
            <div className="pool-filter-chips" role="group" aria-label="状态筛选">
              {[
                ['all', '全部', list.length],
                ['on', '启用', active.length],
                ['off', '停用', disabled.length],
              ].map(([key, title, count]) => (
                <button
                  type="button"
                  key={key}
                  className="chip-btn"
                  aria-pressed={filter === key}
                  onClick={() => setFilter(String(key))}
                >
                  {title}
                  <span className="chip-count">{count}</span>
                </button>
              ))}
            </div>
            <div className="pool-toolbar-spacer" />
            <input
              type="search"
              className="pool-search"
              placeholder={
                platformAdmin ? '搜索名称 / 编号 / Catalog / 权限名 / 租户' : '搜索名称 / 编号 / Catalog / 权限名'
              }
              aria-label="按关键字筛选数据源"
              value={kw}
              onChange={(e) => setKw(e.target.value)}
            />
            <span className="pool-toolbar-count" role="status">{`显示 ${rows.length} / ${list.length} 个数据源`}</span>
          </div>
          <DataTable
            caption="Trino 数据源"
            rows={rows}
            rowKey={(d) => d.cid}
            empty={
              <EmptyContent message={list.length ? '没有匹配的数据源，请调整筛选条件。' : '暂未登记 Trino 数据源。'} />
            }
            columns={[
              {
                label: '数据源',
                render: (d) => (
                  <NameCell
                    name={d.name}
                    sub={`编号 ${d.cid}`}
                    onOpen={editable(d) ? () => open(d) : undefined}
                    ariaLabel={`编辑数据源 ${d.name}`}
                  />
                ),
              },
              { label: 'Catalog 与权限名', tip: 'catalog', render: catalogText },
              tenantColumn,
              { label: '状态', render: statusText },
              { label: '最后修改', priority: 3, render: (d) => fmtDateTime(d.updatedAt) },
            ]}
            actions={
              platformAdmin
                ? (d) =>
                    editable(d) ? (
                      <Btn kind="text" ariaLabel={`编辑数据源 ${d.name}`} onClick={() => open(d)}>
                        编辑
                      </Btn>
                    ) : (
                      <span className="muted">只读</span>
                    )
                : undefined
            }
          />
        </Card>
        {legacy.length ? (
          <details className="adv-details">
            <summary>{`历史数据源登记 · ${legacy.length} 个（只读）`}</summary>
            <p className="more-hint">保留旧编号与登记状态，便于核对历史记录。这些登记不参与当前分析网关路由。</p>
            <DataTable
              caption="历史数据源登记"
              rows={legacy}
              rowKey={(d) => d.cid}
              empty={null}
              columns={[
                { label: '编号', render: (d) => d.cid },
                { label: '登记名称', render: (d) => d.name },
                tenantColumn,
                { label: '登记状态', render: statusText },
                { label: '最后修改', render: (d) => fmtDateTime(d.updatedAt) },
              ]}
            />
          </details>
        ) : null}
      </div>
    );
  };

  return (
    <PageLayout
      title="数据源管理"
      desc="分析网关按 Trino Catalog 路由查询。外部数据通过 Trino 连接器接入，Spark 作业由 Workspace 单独提交到 Spark Engine。目录可见范围不授予表读写权限。"
      crumbs={crumbsFor('datasources')}
      actions={
        platformAdmin ? (
          <Btn kind="primary" disabled={!sources || Boolean(err)} onClick={() => open(null)}>
            新建数据源
          </Btn>
        ) : undefined
      }
    >
      {renderContent()}
    </PageLayout>
  );
}
