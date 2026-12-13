// 数据源管理：数据源列表与配置（编号、名称、引擎、状态、catalog 与权限名、入口 Proxy、连接凭据）。
// 连接凭据加密存储，页面仅展示版本与状态，不回显明文。

import React, { useCallback, useEffect, useId, useRef, useState } from 'react';
import { api } from '../api/client';
import { DataTable } from '../components/DataTable';
import {
  CheckboxGroup,
  Field,
  FormSection,
  FormSheet,
  RadioGroup,
  type SelectOption,
} from '../components/FormFields';
import {
  Btn,
  Card,
  EmptyContent,
  ErrorBlock,
  KpiRow,
  LoadingBlock,
  NameCell,
  Notice,
  PageLayout,
  Status,
  Tag,
} from '../components/Primitives';
import { Tip } from '../components/Tip';
import {
  DB_ENGINES,
  ENGINE_LABEL,
  ENGINE_OPTIONS,
  KIND_LABEL,
  fmtDateTime,
  joinList,
  label,
} from '../lib/format';
import { crumbsFor } from '../lib/nav';
import { effect, openPanel, tenantName, type SheetContext } from '../store/appStore';

const CID_RE = /^[A-Za-z0-9_-]{1,64}$/;
const CATALOG_RE = /^[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}$/;

const DB_ENGINE_SET = new Set<string>(DB_ENGINES);
const isDb = (engine: unknown): boolean => DB_ENGINE_SET.has(String(engine || '').toUpperCase());

/** 引擎筛选分组：全部 / Trino / Spark / 直连数据库。 */
const ENGINE_GROUPS = [
  { id: 'all', label: '全部' },
  { id: 'trino', label: 'Trino' },
  { id: 'spark', label: 'Spark' },
  { id: 'db', label: 'MySQL / Doris / ClickHouse' },
] as const;

/** 单行截断的长标识（组名、catalog 列表），完整内容放在 title 里。 */
const TRUNC_STYLE: React.CSSProperties = {
  display: 'block',
  maxWidth: '210px',
  overflow: 'hidden',
  textOverflow: 'ellipsis',
  whiteSpace: 'nowrap',
};

interface DatasourcesData {
  list: any[];
  adapterGroups: any[];
  backends: string[];
  tenants: any[];
}

interface CatalogRow {
  uid: number;
  name: string;
  permissionName: string;
}

interface SecretDraft {
  open: boolean;
  jdbcUrl: string;
  endpoint: string;
  username: string;
  password: string;
}

function isHandledError(err: unknown): boolean {
  return Boolean(err && typeof err === 'object' && 'handled' in err && (err as { handled?: boolean }).handled);
}

function withCurrentOption(options: SelectOption[], current: string): SelectOption[] {
  if (!current || options.some((o) => String(o.value) === String(current))) return options;
  return [...options, { value: current, label: `${current}（当前值）` }];
}

function trunc(text: unknown, title?: string): React.ReactNode {
  if (text === null || text === undefined || text === '') return <span className="muted nowrap">—</span>;
  const t = String(text);
  return (
    <span className="nowrap" style={TRUNC_STYLE} title={title || t}>
      {t}
    </span>
  );
}

function engineGroup(d: any): 'trino' | 'spark' | 'db' | 'all' {
  const e = String(d.engine || '').toUpperCase();
  if (e === 'TRINO') return 'trino';
  if (e === 'SPARK') return 'spark';
  if (isDb(e)) return 'db';
  return 'all';
}

function engineBadge(engine: unknown): React.ReactNode {
  const e = String(engine || '').toUpperCase();
  const text = label(ENGINE_LABEL, engine);
  if (e === 'TRINO') return <span className="pool-type pool-type-trino">{text}</span>;
  if (e === 'SPARK') return <span className="pool-type pool-type-spark">{text}</span>;
  if (isDb(e)) return <span className="pool-type pool-type-db">{text}</span>;
  return <Tag>{text}</Tag>;
}

function summaryNames(items: any[], max = 3): string {
  const names = items.map((d) => d.name).filter(Boolean);
  if (!names.length) return '暂无';
  if (names.length <= max) return names.join(' · ');
  return `${names.slice(0, max).join(' · ')} 等 ${names.length} 个`;
}

function catalogText(d: any): React.ReactNode {
  const cats: any[] = d.catalogs || [];
  if (!cats.length) return <span className="muted nowrap">—</span>;
  const names = cats.map((c) =>
    c.permissionName && c.permissionName !== c.name ? `${c.name}（权限名 ${c.permissionName}）` : c.name,
  );
  const joined = names.join('、');
  return trunc(joined, joined);
}

function secretText(d: any): React.ReactNode {
  const engine = String(d.engine || '').toUpperCase();
  if (engine === 'TRINO') return <span className="muted nowrap">网关透传鉴权（无需配置）</span>;
  if (engine === 'SPARK') return <span className="muted">由 Spark Proxy 配置（无需在此填写）</span>;
  const byUsage: Record<string, any> = Object.fromEntries((d.secrets || []).map((s: any) => [s.usage, s]));
  const primary = byUsage.analytic;
  return primary ? (
    <span className="nowrap">{`已配置（第 ${primary.secretVersion} 版）`}</span>
  ) : (
    <span className="muted nowrap">未配置</span>
  );
}

function analyticText(d: any): React.ReactNode {
  if (!isDb(d.engine)) return <span className="muted nowrap">按资源组</span>;
  return d.adapterGroupAnalytic ? (
    trunc(d.adapterGroupAnalytic, d.adapterGroupAnalytic)
  ) : (
    <Status kind="error">未设置</Status>
  );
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
              onChange={(e) =>
                onChange(rows.map((x) => (x.uid === r.uid ? { ...x, name: e.target.value } : x)))
              }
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

/* ---------------- 连接凭据编辑器 ---------------- */

function jdbcPlaceholder(engine: string): string {
  switch (String(engine || '').toUpperCase()) {
    case 'CLICKHOUSE':
      return 'jdbc:clickhouse://主机:8123/库名';
    case 'DORIS':
      return 'jdbc:mysql://主机:9030/库名';
    case 'POSTGRESQL':
      return 'jdbc:postgresql://主机:5432/库名';
    default:
      return 'jdbc:mysql://主机:3306/库名';
  }
}

const SecretEditor: React.FC<{
  meta: any | undefined;
  engine: string;
  draft: SecretDraft;
  onChange: (next: SecretDraft) => void;
}> = ({ meta, engine, draft, onChange }) => {
  const jdbcId = useId();
  const endpointId = useId();
  const userId = useId();
  const passId = useId();
  const jdbcRef = useRef<HTMLInputElement>(null);

  const closedText = meta ? '更换' : '填写';
  // 展开后按钮变成“不更换 / 不填写”，不和面板底部的“取消”混在一起。
  const openText = meta ? '不更换' : '不填写';
  const showEndpoint = engine === 'SPARK';

  return (
    <div className="secret-block" role="group">
      <div className="secret-head">
        <span>
          {meta ? (
            <Status kind="ok">{`已配置 · 第 ${meta.secretVersion} 版 · ${fmtDateTime(meta.updatedAt)}`}</Status>
          ) : (
            <Status kind="off">未配置</Status>
          )}
        </span>
        <button
          type="button"
          className="btn btn-secondary"
          data-no-dirty="true"
          aria-expanded={draft.open}
          onClick={() => {
            const nextOpen = !draft.open;
            onChange({ ...draft, open: nextOpen });
            if (nextOpen) requestAnimationFrame(() => jdbcRef.current?.focus());
          }}
        >
          {draft.open ? openText : closedText}
        </button>
      </div>
      <div className="secret-fields" hidden={!draft.open}>
        <div>
          <label className="mini-label" htmlFor={jdbcId}>
            JDBC 地址
          </label>
          <input
            ref={jdbcRef}
            id={jdbcId}
            type="text"
            className="input input-wide"
            placeholder={jdbcPlaceholder(engine)}
            maxLength={512}
            autoComplete="off"
            spellCheck={false}
            value={draft.jdbcUrl}
            onChange={(e) => onChange({ ...draft, jdbcUrl: e.target.value })}
          />
        </div>
        <div hidden={!showEndpoint}>
          <label className="mini-label" htmlFor={endpointId}>
            服务地址
          </label>
          <input
            id={endpointId}
            type="text"
            className="input input-wide"
            placeholder="sc://主机:15002"
            maxLength={512}
            autoComplete="off"
            spellCheck={false}
            value={draft.endpoint}
            onChange={(e) => onChange({ ...draft, endpoint: e.target.value })}
          />
        </div>
        <div>
          <label className="mini-label" htmlFor={userId}>
            用户名
          </label>
          <input
            id={userId}
            type="text"
            className="input"
            maxLength={128}
            autoComplete="off"
            spellCheck={false}
            value={draft.username}
            onChange={(e) => onChange({ ...draft, username: e.target.value })}
          />
        </div>
        <div>
          <label className="mini-label" htmlFor={passId}>
            密码
          </label>
          <input
            id={passId}
            type="password"
            className="input"
            maxLength={256}
            autoComplete="new-password"
            spellCheck={false}
            value={draft.password}
            onChange={(e) => onChange({ ...draft, password: e.target.value })}
          />
        </div>
        <p className="field-hint">地址、用户名、密码都要重填</p>
      </div>
    </div>
  );
};

function validateSecret(engine: string, draft: SecretDraft): string | null {
  if (!draft.open) return null;
  const jdbcUrl = draft.jdbcUrl.trim();
  const endpoint = draft.endpoint.trim();
  const username = draft.username.trim();
  if (engine === 'SPARK') {
    if (!jdbcUrl && !endpoint) return '请至少填服务地址或 JDBC 地址。';
  } else {
    if (!jdbcUrl) return '请填 JDBC 地址。';
    if (!username) return '请填用户名。';
  }
  return null;
}

/** 加密保存的连接信息：包含 engine、jdbcUrl、endpoint、username、password。 */
function secretBody(engine: string, draft: SecretDraft): Record<string, string> {
  const out: Record<string, string> = { engine };
  const jdbcUrl = draft.jdbcUrl.trim();
  const endpoint = engine === 'SPARK' ? draft.endpoint.trim() : '';
  if (jdbcUrl) out.jdbcUrl = jdbcUrl;
  if (endpoint) out.endpoint = endpoint;
  out.username = draft.username.trim();
  out.password = draft.password;
  return out;
}

/* ---------------- 新建 / 编辑数据源面板 ---------------- */

const DataSourcePanelForm: React.FC<{
  sheet: SheetContext;
  ds: any | null;
  data: DatasourcesData;
  reload: () => void;
}> = ({ sheet, ds, data, reload }) => {
  const isNew = !ds;
  const initVal = ds || { engine: 'MYSQL', status: 'ACTIVE', catalogs: [] };

  const cidId = useId();
  const nameId = useId();
  const engineId = useId();
  const analyticId = useId();
  const servingId = useId();
  const trinoServingId = useId();

  const cids = new Set(data.list.map((d) => String(d.cid)));
  const metaByUsage: Record<string, any> = Object.fromEntries(
    ((ds && ds.secrets) || []).map((s: any) => [s.usage, s]),
  );

  const buildGroupOptions = (entry: 'analytic' | 'serving', eng: string, noneLabel: string): SelectOption[] => [
    { value: '', label: noneLabel },
    ...(data.adapterGroups || [])
      .filter(
        (g) =>
          eng !== 'TRINO' &&
          String(g.entry).toLowerCase() === entry &&
          String(g.kind).toUpperCase() === (eng === 'SPARK' ? 'SPARK' : 'DB'),
      )
      .map((g) => ({ value: g.name, label: `${g.name}（${label(KIND_LABEL, g.kind)}）` })),
  ];

  const [cid, setCid] = useState('');
  const [name, setName] = useState<string>(initVal.name || '');
  const [engine, setEngine] = useState<string>(initVal.engine || 'MYSQL');
  const [statusVal, setStatusVal] = useState<string>(initVal.status || 'ACTIVE');
  const [catalogs, setCatalogs] = useState<CatalogRow[]>(() =>
    (initVal.catalogs || []).map((c: any, i: number) => ({
      uid: i + 1,
      name: c.name || '',
      permissionName: c.permissionName || '',
    })),
  );
  const [adapterGroupAnalytic, setAdapterGroupAnalytic] = useState<string>(initVal.adapterGroupAnalytic || '');
  const [adapterGroupServing, setAdapterGroupServing] = useState<string>(initVal.adapterGroupServing || '');
  const [trinoClusterServing, setTrinoClusterServing] = useState<string>(initVal.trinoClusterServing || '');
  const [authorizedTenants, setAuthorizedTenants] = useState<string[]>(() =>
    initVal.authorizedTenants ? [...initVal.authorizedTenants] : [],
  );

  const emptyDraft = (): SecretDraft => ({ open: false, jdbcUrl: '', endpoint: '', username: '', password: '' });
  const [analyticSecret, setAnalyticSecret] = useState<SecretDraft>(emptyDraft);
  const [servingSecret, setServingSecret] = useState<SecretDraft>(emptyDraft);

  const [errors, setErrors] = useState<Record<string, string | null>>({});

  const clearErr = (k: string) => {
    if (errors[k]) setErrors((prev) => ({ ...prev, [k]: null }));
  };

  const analyticGroupOpts = withCurrentOption(
    buildGroupOptions('analytic', engine, '不指定（暂不可查）'),
    adapterGroupAnalytic,
  );
  const servingGroupOpts = withCurrentOption(
    buildGroupOptions('serving', engine, '不开放（在线入口不可查）'),
    adapterGroupServing,
  );
  const trinoServingOpts = withCurrentOption(
    [{ value: '', label: '不开放（在线入口不可查）' }, ...data.backends.map((n) => ({ value: n, label: n }))],
    trinoClusterServing,
  );
  const engineOpts = withCurrentOption(ENGINE_OPTIONS, engine);

  const handleEngineChange = (nextEngine: string) => {
    setEngine(nextEngine);
    const nextAnalytic = buildGroupOptions('analytic', nextEngine, '不指定（暂不可查）');
    if (!nextAnalytic.some((o) => o.value === adapterGroupAnalytic)) {
      setAdapterGroupAnalytic('');
    }
    const nextServing = buildGroupOptions('serving', nextEngine, '不开放（在线入口不可查）');
    if (!nextServing.some((o) => o.value === adapterGroupServing)) {
      setAdapterGroupServing('');
    }
    clearErr('engine');
  };

  return (
    <FormSheet
      sheet={sheet}
      kind="panel"
      doneText={(r) =>
        (r as { secretChanged?: boolean } | null)?.secretChanged
          ? '已保存，约 1 分钟内启用新连接凭据'
          : effect('已保存')
      }
      onValidate={() => {
        const next: Record<string, string | null> = {};
        if (isNew) {
          const trimmedCid = cid.trim();
          if (!trimmedCid) next.cid = '请填写。';
          else if (!CID_RE.test(trimmedCid)) next.cid = '只能用字母、数字、下划线和短横线。';
          else if (cids.has(trimmedCid)) next.cid = '该数据源编号已存在，请直接编辑。';
        }
        if (!name.trim()) next.name = '请填写。';
        if (!engine) next.engine = '请选择。';
        const catErr = validateCatalogs(catalogs);
        if (catErr) next.catalogs = catErr;
        if (engine !== 'TRINO' && engine !== 'SPARK') {
          const ae = validateSecret(engine, analyticSecret);
          if (ae) next.analyticSecret = ae;
          const se = validateSecret(engine, servingSecret);
          if (se) next.servingSecret = se;
        }
        setErrors(next);
        return { fieldErrors: next };
      }}
      onApiFieldError={(field, msg) => {
        const rendered = new Set<string>(['name', 'engine', 'status', 'catalogs']);
        if (isNew) rendered.add('cid');
        if (isDb(engine)) rendered.add('adapterGroupAnalytic');
        if (engine !== 'TRINO') {
          rendered.add('adapterGroupServing');
          if (engine !== 'SPARK') {
            rendered.add('analyticSecret');
            rendered.add('servingSecret');
          }
          if ((data.tenants || []).length) rendered.add('authorizedTenants');
        } else {
          rendered.add('trinoClusterServing');
        }
        if (!rendered.has(field)) return false;
        setErrors((prev) => ({ ...prev, [field]: msg }));
        return true;
      }}
      onSubmit={async () => {
        const cleanedCatalogs = catalogs
          .map((c) => ({ name: c.name.trim(), permissionName: c.permissionName.trim() }))
          .filter((c) => c.name)
          .map((c) => ({ name: c.name, permissionName: c.permissionName || c.name }));

        const body: Record<string, unknown> = {
          cid: isNew ? cid.trim() : String(ds.cid),
          name: name.trim(),
          engine,
          catalogs: cleanedCatalogs,
          // 旧 Spark 数据源可保留与引擎兼容的登记值；分析请求实际按资源池选组。
          adapterGroupAnalytic: engine === 'TRINO' ? null : adapterGroupAnalytic || null,
          adapterGroupServing: engine !== 'TRINO' ? adapterGroupServing || null : null,
          trinoClusterServing: engine === 'TRINO' ? trinoClusterServing || null : null,
          status: statusVal,
        };
        if (engine !== 'TRINO' && (data.tenants || []).length) {
          body.authorizedTenants = authorizedTenants;
        }
        // 凭据和目录一起提交，服务端在同一个事务里保存：要么都存上，要么都不存。
        // Spark Proxy 直接读取部署配置中的连接地址与 Token，不从 Console 拉取数据源凭据。
        let secretChanged = false;
        if (engine !== 'TRINO' && engine !== 'SPARK') {
          if (analyticSecret.open) {
            body.analyticSecret = secretBody(engine, analyticSecret);
            secretChanged = true;
          }
          if (servingSecret.open) {
            body.servingSecret = secretBody(engine, servingSecret);
            secretChanged = true;
          }
        }
        if (isNew) await api.post('/api/v1/datasources', body);
        else await api.put('/api/v1/datasources', body);
        reload();
        return { secretChanged };
      }}
    >
      {isNew ? (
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
            placeholder="例如 48"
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
          placeholder="例如 mysql_biz_sales"
          autoComplete="off"
          spellCheck={false}
          value={name}
          onChange={(e) => {
            setName(e.target.value);
            clearErr('name');
          }}
        />
      </Field>

      <div className="form-row">
        <Field name="engine" label="引擎" htmlFor={engineId} required error={errors.engine}>
          <select
            id={engineId}
            className="input input-short"
            value={engine}
            onChange={(e) => handleEngineChange(e.target.value)}
          >
            {engineOpts.map((o) => (
              <option key={o.value} value={o.value}>
                {o.label}
              </option>
            ))}
          </select>
        </Field>
        <Field name="status" label="状态" error={errors.status}>
          <RadioGroup
            options={[
              { value: 'ACTIVE', label: '启用' },
              { value: 'INACTIVE', label: '停用' },
            ]}
            value={statusVal}
            onChange={setStatusVal}
          />
        </Field>
      </div>

      <FormSection title="catalog" tipKey="catalog" />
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

      {isDb(engine) ? (
        <>
          <FormSection title="连接代理" />
          <Field name="adapterGroupAnalytic" label="DB Proxy" htmlFor={analyticId} error={errors.adapterGroupAnalytic}>
            <select
              id={analyticId}
              className="input"
              value={adapterGroupAnalytic}
              onChange={(e) => setAdapterGroupAnalytic(e.target.value)}
            >
              {analyticGroupOpts.map((o) => (
                <option key={o.value} value={o.value}>
                  {o.label}
                </option>
              ))}
            </select>
          </Field>
        </>
      ) : null}

      {engine !== 'TRINO' && (data.tenants || []).length ? (
        <>
          <FormSection title="租户访问授权" />
          <Field
            name="authorizedTenants"
            label="允许访问的租户"
            hint={
              engine === 'SPARK'
                ? '全不勾选表示全平台共享；当前仅作为治理记录（Spark 连接凭据由 Spark Proxy 部署配置管理）'
                : '全不勾选表示全平台共享；仅授权租户的独占 DB Proxy 可拉取连接凭据'
            }
            error={errors.authorizedTenants}
          >
            <CheckboxGroup
              options={data.tenants.map((t) => ({
                value: t.id,
                label: t.id === 'public' ? '公共租户' : `${t.name}（${t.id}）`,
              }))}
              values={authorizedTenants}
              onChange={(next) => {
                setAuthorizedTenants(next);
                sheet.markDirty();
              }}
            />
          </Field>
        </>
      ) : null}

      {engine === 'SPARK' ? (
        <>
          <FormSection title="连接凭据" tipKey="secret" />
          <Notice kind="info">
            Spark 数据源按资源组路由到对应 Spark Engine，连接地址与认证 Token 由对应 Spark Proxy（uqp-spark-adapter）部署配置管理，无需在此填写连接凭据。
          </Notice>
        </>
      ) : engine !== 'TRINO' ? (
        <>
          <FormSection title="连接凭据" tipKey="secret" />
          <Field name="analyticSecret" label="连接凭据" error={errors.analyticSecret}>
            <SecretEditor
              meta={metaByUsage.analytic}
              engine={engine}
              draft={analyticSecret}
              onChange={(next) => {
                const valueChanged =
                  next.jdbcUrl !== analyticSecret.jdbcUrl ||
                  next.endpoint !== analyticSecret.endpoint ||
                  next.username !== analyticSecret.username ||
                  next.password !== analyticSecret.password;
                setAnalyticSecret(next);
                if (valueChanged) sheet.markDirty();
                clearErr('analyticSecret');
              }}
            />
          </Field>
        </>
      ) : null}

      <details
        className="more"
        open={Boolean(errors.adapterGroupServing || errors.trinoClusterServing || errors.servingSecret)}
      >
        <summary>
          {`高级选项：独立在线入口（可选${
            adapterGroupServing || trinoClusterServing || metaByUsage.serving ? ' · 已配置' : ''
          }）`}
        </summary>
        <p className="more-hint">
          仅在使用独立在线只读入口（uqp-gateway-serving）时需要配置，不影响常规统一查询。
        </p>
        {engine !== 'TRINO' ? (
          <Field name="adapterGroupServing" label="在线入口 Proxy" htmlFor={servingId} error={errors.adapterGroupServing}>
            <select
              id={servingId}
              className="input"
              value={adapterGroupServing}
              onChange={(e) => setAdapterGroupServing(e.target.value)}
            >
              {servingGroupOpts.map((o) => (
                <option key={o.value} value={o.value}>
                  {o.label}
                </option>
              ))}
            </select>
          </Field>
        ) : (
          <Field
            name="trinoClusterServing"
            label="在线入口 Trino Engine"
            htmlFor={trinoServingId}
            error={errors.trinoClusterServing}
          >
            <select
              id={trinoServingId}
              className="input"
              value={trinoClusterServing}
              onChange={(e) => setTrinoClusterServing(e.target.value)}
            >
              {trinoServingOpts.map((o) => (
                <option key={o.value} value={o.value}>
                  {o.label}
                </option>
              ))}
            </select>
          </Field>
        )}
        {isDb(engine) ? (
          <Field name="servingSecret" label="在线只读凭据" error={errors.servingSecret}>
            <SecretEditor
              meta={metaByUsage.serving}
              engine={engine}
              draft={servingSecret}
              onChange={(next) => {
                const valueChanged =
                  next.jdbcUrl !== servingSecret.jdbcUrl ||
                  next.endpoint !== servingSecret.endpoint ||
                  next.username !== servingSecret.username ||
                  next.password !== servingSecret.password;
                setServingSecret(next);
                if (valueChanged) sheet.markDirty();
                clearErr('servingSecret');
              }}
            />
          </Field>
        ) : null}
      </details>
    </FormSheet>
  );
};

function openDataSourcePanel(ds: any | null, data: DatasourcesData, reload: () => void): void {
  const isNew = !ds;
  openPanel({
    title: isNew ? '新建数据源' : `编辑数据源 ${ds.name}`,
    subtitle: isNew
      ? null
      : `编号 ${ds.cid} · ${label(ENGINE_LABEL, ds.engine)} · 最后修改 ${fmtDateTime(ds.updatedAt)}`,
    render: (sheet) => <DataSourcePanelForm sheet={sheet} ds={ds} data={data} reload={reload} />,
  });
}

/* ---------------- 数据源主页面 ---------------- */

export default function DatasourcesPage(): React.ReactElement {
  const [data, setData] = useState<DatasourcesData | null>(null);
  const [err, setErr] = useState<unknown>(null);
  const [engineFilter, setEngineFilter] = useState<string>('all');
  const [kw, setKw] = useState<string>('');
  const aliveRef = useRef(true);

  const load = useCallback(async () => {
    try {
      const [ds, ag, tb, ts] = await Promise.all([
        api.get('/api/v1/datasources'),
        api.get('/api/v1/adapter-groups'),
        api.get('/api/v1/trino-backends').catch((e) => {
          if (isHandledError(e)) throw e;
          return null;
        }),
        api.get('/api/v1/tenants').catch((e) => {
          if (isHandledError(e)) throw e;
          return null;
        }),
      ]);
      if (!aliveRef.current) return;
      setData({
        list: ds.datasources || [],
        adapterGroups: ag.adapterGroups || [],
        backends: ((tb && tb.backends) || []).map((b: any) => b.name),
        tenants: (ts && ts.tenants) || [],
      });
      setErr(null);
    } catch (e) {
      if (!aliveRef.current || isHandledError(e)) return;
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

  const renderContent = (): React.ReactNode => {
    if (err) return <ErrorBlock err={err} retry={() => void load()} what="数据源列表" />;
    if (!data) return <LoadingBlock />;

    const list = data.list || [];
    const open = (d: any) => openDataSourcePanel(d, data, () => void load());
    const groupCount = (id: string) =>
      id === 'all' ? list.length : list.filter((d) => engineGroup(d) === id).length;

    const searchText = (d: any) =>
      [
        d.name,
        d.cid,
        label(ENGINE_LABEL, d.engine),
        d.adapterGroupAnalytic,
        d.adapterGroupServing,
        d.trinoClusterServing,
        ...(d.catalogs || []).map((x: any) => `${x.name} ${x.permissionName || ''}`),
        ...(d.authorizedTenants || []).map((id: string) => `${id} ${tenantName(id)}`),
      ]
        .filter(Boolean)
        .join(' ')
        .toLowerCase();

    const trimmedKw = kw.trim().toLowerCase();
    const rows = list.filter((d) => {
      if (engineFilter !== 'all' && engineGroup(d) !== engineFilter) return false;
      if (trimmedKw && !searchText(d).includes(trimmedKw)) return false;
      return true;
    });

    const activeCount = list.filter((d) => d.status !== 'INACTIVE').length;
    const dbList = list.filter((d) => engineGroup(d) === 'db');
    const dbCount = (eng: string) => dbList.filter((d) => String(d.engine || '').toUpperCase() === eng).length;

    return (
      <div className="pool-overview-stack">
        <KpiRow
          items={[
            {
              label: '全部数据源',
              value: `${list.length} 个`,
              sub: `启用 ${activeCount} · 停用 ${list.length - activeCount}`,
              accent: 'var(--water)',
              onClick: () => setEngineFilter('all'),
            },
            {
              label: 'Trino 引擎',
              value: `${groupCount('trino')} 个`,
              sub: summaryNames(list.filter((d) => engineGroup(d) === 'trino')),
              accent: 'var(--water)',
              onClick: () => setEngineFilter('trino'),
            },
            {
              label: 'Spark 引擎',
              value: `${groupCount('spark')} 个`,
              sub: summaryNames(list.filter((d) => engineGroup(d) === 'spark')),
              accent: 'var(--amber)',
              onClick: () => setEngineFilter('spark'),
            },
            {
              label: '直连数据库',
              value: `${groupCount('db')} 个`,
              sub: `MySQL ${dbCount('MYSQL')} · Doris ${dbCount('DORIS')} · ClickHouse ${dbCount('CLICKHOUSE')}`,
              accent: 'var(--ok)',
              onClick: () => setEngineFilter('db'),
            },
          ]}
        />

        <Card title="数据源目录" flush>
          <div className="pool-toolbar">
            <div className="pool-toolbar-group">
              <span className="pool-toolbar-label">引擎类型</span>
              <div className="pool-filter-chips" role="group" aria-label="引擎类型筛选">
                {ENGINE_GROUPS.map((g) => (
                  <button
                    key={g.id}
                    type="button"
                    className="chip-btn"
                    aria-pressed={engineFilter === g.id}
                    data-value={g.id}
                    onClick={() => setEngineFilter(g.id)}
                  >
                    {g.label}
                    <span className="chip-count">{groupCount(g.id)}</span>
                  </button>
                ))}
              </div>
            </div>
            <div className="pool-toolbar-spacer" />
            <input
              type="search"
              className="pool-search"
              placeholder="搜索名称 / 编号 / catalog / 租户"
              aria-label="按关键字筛选数据源"
              value={kw}
              onChange={(e) => setKw(e.target.value)}
            />
            <span className="pool-toolbar-count" role="status">
              {`显示 ${rows.length} / ${list.length} 个数据源`}
            </span>
          </div>

          <DataTable
            caption="数据源"
            rows={rows}
            rowKey={(d) => String(d.cid)}
            empty={
              <EmptyContent
                message="没有匹配的数据源，换个筛选条件试试。"
                action={
                  <Btn
                    kind="text"
                    onClick={() => {
                      setKw('');
                      setEngineFilter('all');
                    }}
                  >
                    清空筛选
                  </Btn>
                }
              />
            }
            columns={[
              {
                label: '数据源',
                render: (d) => (
                  <NameCell
                    name={d.name}
                    onOpen={() => open(d)}
                    ariaLabel={`编辑数据源 ${d.name}`}
                    sub={`编号 ${d.cid}`}
                    tags={[engineBadge(d.engine)]}
                  />
                ),
              },
              {
                label: '连接代理',
                render: (d) => analyticText(d),
              },
              { label: 'catalog', tip: 'catalog', priority: 2, render: catalogText },
              {
                label: '授权租户',
                priority: 3,
                render: (d) =>
                  (d.authorizedTenants || []).length ? (
                    trunc(joinList(d.authorizedTenants.map((id: string) => tenantName(id))))
                  ) : (
                    <span className="muted nowrap">全平台共享</span>
                  ),
              },
              { label: '连接凭据', tip: 'secret', priority: 3, render: secretText },
              {
                label: '状态',
                render: (d) =>
                  d.status === 'INACTIVE' ? <Status kind="off">停用</Status> : <Status kind="ok">启用</Status>,
              },
            ]}
            actions={(d) => (
              <Btn kind="text" ariaLabel={`编辑数据源 ${d.name}`} onClick={() => open(d)}>
                编辑
              </Btn>
            )}
          />
        </Card>
      </div>
    );
  };

  return (
    <PageLayout
      title="数据源管理"
      crumbs={crumbsFor('datasources')}
      actions={
        <Btn
          kind="primary"
          disabled={!data}
          onClick={() => data && openDataSourcePanel(null, data, () => void load())}
        >
          新建数据源
        </Btn>
      }
    >
      {renderContent()}
    </PageLayout>
  );
}
