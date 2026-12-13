// 保护上限（平台管理员），分四个页签：Spark Engine、单查询上限、直连库保护规则、DB Proxy；
// 以及查询安全红线页（QueryGuardsPage）和供资源池管理页嵌入的 SparkPoolsPanel / AdapterPoolsPanel。

import React, { useCallback, useEffect, useId, useRef, useState } from 'react';
import { api, reportError } from '../api/client';
import { DataTable } from '../components/DataTable';
import {
  ByteInput,
  DurationInput,
  Field,
  FormSection,
  FormSheet,
  NumberInput,
  RadioGroup,
  initByteState,
  initDurationState,
  parseNumText,
  readByteValue,
  readDurationSeconds,
  validateNum,
  type ByteState,
  type DurationState,
  type SelectOption,
} from '../components/FormFields';
import {
  Btn,
  Card,
  EmptyContent,
  ErrorBlock,
  Facts,
  LoadingBlock,
  NameCell,
  Notice,
  PageLayout,
  Pill,
  RowActions,
  Section,
  Status,
  Sub,
  Tabs,
  type KvPair,
} from '../components/Primitives';
import { MoreMenu, Tip } from '../components/Tip';
import {
  ADAPTER_STRATEGY_OPTIONS,
  CORE_WORKLOAD_OPTIONS,
  DB_ENGINES,
  ENGINE_LABEL,
  ENTRY_LABEL,
  KIND_LABEL,
  STRATEGY_LABEL,
  WORKLOAD_LABEL,
  WORKLOAD_OPTIONS,
  fmtBytes,
  fmtNum,
  fmtSec,
  joinList,
  label,
} from '../lib/format';
import { crumbsFor } from '../lib/nav';
import { enc, query } from '../lib/url';
import {
  confirmAction,
  effect,
  openModal,
  openPanel,
  replaceParams,
  tenantName,
  toast,
  useAppStore,
  type SheetContext,
} from '../store/appStore';

const POOL_RE = /^[a-z0-9][a-z0-9_-]{1,63}$/;
const SLUG_RE = /^[a-z0-9]{2,16}$/;
/** 网关在 Spark Proxy 未设置单实例上限时默认按 20 个计算。 */
const SPARK_INSTANCE_DEFAULT = 20;

const TABS = [
  { id: 'pools', label: 'Spark Engine' },
  { id: 'ceiling', label: '单查询上限' },
  { id: 'guards', label: '直连库保护规则' },
  { id: 'adapters', label: 'DB Proxy' },
];

const DB_ENGINE_SET = new Set<string>(DB_ENGINES);

interface GuardData {
  rules: any[];
  datasources: any[];
  tenants: any[];
}

interface CapData {
  caps: any[];
  groups: any[];
  datasources: any[];
}

function isHandledError(err: unknown): boolean {
  return Boolean(err && typeof err === 'object' && 'handled' in err && (err as { handled?: boolean }).handled);
}

function withCurrentOption(options: SelectOption[], current: string): SelectOption[] {
  if (!current || options.some((o) => String(o.value) === String(current))) return options;
  return [...options, { value: current, label: `${current}（当前值）` }];
}

function checkDuration(
  st: DurationState,
  opts: { min?: number; max?: number; required?: boolean } = {},
): string | null {
  const v = readDurationSeconds(st);
  if (v === null) return opts.required ? '请填写。' : null;
  if (Number.isNaN(v)) return '请填写数字，例如 1.5。';
  if (opts.min !== undefined && v < opts.min) return `不能少于 ${fmtSec(opts.min)}。`;
  if (opts.max !== undefined && v > opts.max) return `不能超过 ${fmtSec(opts.max)}。`;
  return null;
}

function checkBytes(
  st: ByteState,
  opts: { min?: number; max?: number; required?: boolean } = {},
): string | null {
  const v = readByteValue(st);
  if (v === null) return opts.required ? '请填写。' : null;
  if (Number.isNaN(v)) return '请填写数字，例如 512 或 1.5。';
  if (opts.min !== undefined && v < opts.min) return `不能小于 ${fmtBytes(opts.min)}。`;
  if (opts.max !== undefined && v > opts.max) return `不能超过 ${fmtBytes(opts.max)}。`;
  return null;
}

/* ---------------- Spark Engine 表格与弹窗 ---------------- */

const PoolLimitText: React.FC<{ value: unknown }> = ({ value }) =>
  Number(value) > 0 ? <>{`${fmtNum(value)} 个`}</> : <span className="muted">不限</span>;

const PoolsTable: React.FC<{ list: any[]; reload: () => void }> = ({ list, reload }) => {
  const open = (p: any) => openPoolDialog(p, reload);
  return (
    <DataTable
      caption="Spark Engine"
      rows={list}
      rowKey={(p) => String(p.name)}
      empty={<EmptyContent message="还没有 Spark Engine，Spark 查询会被拒绝。" />}
      columns={[
        {
          label: 'Spark Engine',
          render: (p) => <NameCell name={p.name} onOpen={() => open(p)} ariaLabel={`编辑 Spark Engine ${p.name}`} />,
        },
        {
          label: '并发上限',
          tip: 'sparkPool',
          num: true,
          render: (p) => <PoolLimitText value={p.maxConcurrency} />,
        },
        {
          label: '关联 Spark Proxy',
          render: (p) => joinList(p.adapterGroups, '—'),
        },
      ]}
      actions={(p) => (
        <RowActions>
          <Btn kind="text" ariaLabel={`编辑 Spark Engine ${p.name}`} onClick={() => open(p)}>
            编辑
          </Btn>
          <MoreMenu
            items={[{ label: '删除', danger: true, onClick: () => void removePool(p, reload) }]}
            ariaLabel={`Spark Engine ${p.name} 的更多操作`}
          />
        </RowActions>
      )}
    />
  );
};

const PoolDialogForm: React.FC<{ sheet: SheetContext; pool: any | null; reload: () => void }> = ({
  sheet,
  pool,
  reload,
}) => {
  const nameId = useId();
  const concId = useId();
  const [name, setName] = useState('');
  // 不限的池在接口里是 null，这里显示成 0，原样保存时不会被“必填”拦住。
  const [maxConcurrencyText, setMaxConcurrencyText] = useState(
    pool ? String(pool.maxConcurrency ?? 0) : '8',
  );
  const [errors, setErrors] = useState<Record<string, string | null>>({});

  return (
    <FormSheet
      sheet={sheet}
      kind="modal"
      onValidate={() => {
        const next: Record<string, string | null> = {};
        if (!pool) {
          const trimmed = name.trim();
          if (!trimmed) next.name = '请填写。';
          else if (!POOL_RE.test(trimmed)) {
            next.name = '要用 2–64 位小写字母、数字、短横线或下划线，以字母或数字开头。';
          }
        }
        const concVal = parseNumText(maxConcurrencyText, true);
        const concErr = validateNum(concVal, { min: 0, required: true });
        if (concErr) next.maxConcurrency = concVal === null ? '请填写。' : concErr;
        setErrors(next);
        return { fieldErrors: next };
      }}
      onApiFieldError={(field, msg) => {
        const rendered = pool ? ['maxConcurrency'] : ['name', 'maxConcurrency'];
        if (!rendered.includes(field)) return false;
        setErrors((prev) => ({ ...prev, [field]: msg }));
        return true;
      }}
      onSubmit={async () => {
        const concVal = parseNumText(maxConcurrencyText, true);
        await api.put('/api/v1/spark-pools', {
          name: pool ? pool.name : name.trim(),
          maxConcurrency: concVal,
        });
        reload();
      }}
    >
      {!pool ? (
        <Field
          name="name"
          label="名称"
          htmlFor={nameId}
          required
          hint="2–64 位小写字母、数字、短横线、下划线；建好后不能改"
          error={errors.name}
        >
          <input
            id={nameId}
            type="text"
            className="input"
            placeholder="比如 pool-b"
            maxLength={64}
            autoComplete="off"
            spellCheck={false}
            value={name}
            onChange={(e) => {
              setName(e.target.value);
              if (errors.name) setErrors((prev) => ({ ...prev, name: null }));
            }}
          />
        </Field>
      ) : null}
      <Field
        name="maxConcurrency"
        label="并发上限"
        htmlFor={concId}
        tipKey="sparkPool"
        required
        hint="0 = 不限"
        error={errors.maxConcurrency}
      >
        <NumberInput
          id={concId}
          value={maxConcurrencyText}
          onChange={(v) => {
            setMaxConcurrencyText(v);
            if (errors.maxConcurrency) setErrors((prev) => ({ ...prev, maxConcurrency: null }));
          }}
          placeholder=""
          suffix="个"
        />
      </Field>
    </FormSheet>
  );
};

export function openPoolDialog(pool: any | null, reload: () => void): void {
  openModal({
    title: pool ? `编辑 Spark Engine ${pool.name}` : '新建 Spark Engine',
    render: (sheet) => <PoolDialogForm sheet={sheet} pool={pool} reload={reload} />,
  });
}

async function removePool(p: any, reload: () => void): Promise<void> {
  const ok = await confirmAction({
    title: `删除 Spark Engine ${p.name}？`,
    message: '删除后不能恢复。',
    confirmText: '删除',
  });
  if (!ok) return;
  try {
    await api.del(`/api/v1/spark-pools/${enc(p.name)}`);
    toast(effect('已删除'));
    reload();
  } catch (e) {
    reportError(e, { IN_USE: '先在资源组里换掉它，或删除关联的 Spark Proxy 后再试。' });
  }
}

const ProbeDialogContent: React.FC<{ sheet: SheetContext }> = ({ sheet }) => {
  const inputId = useId();
  const formId = useId();
  const [endpoint, setEndpoint] = useState('');
  const [fieldErr, setFieldErr] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [result, setResult] = useState<any | null>(null);
  const [probeErr, setProbeErr] = useState<unknown>(null);

  const runProbe = async (e: React.FormEvent) => {
    e.preventDefault();
    if (busy) return;
    const trimmed = endpoint.trim();
    if (!trimmed) {
      setFieldErr('请填写。');
      return;
    }
    if (!trimmed.startsWith('sc://')) {
      setFieldErr('地址必须以 sc:// 开头');
      return;
    }
    setFieldErr(null);
    setProbeErr(null);
    setResult(null);
    setBusy(true);
    try {
      const r = await api.post('/api/v1/spark-pools/probe', { endpoint: trimmed });
      setResult(r);
    } catch (err) {
      if (!isHandledError(err)) setProbeErr(err);
    } finally {
      setBusy(false);
    }
  };

  return (
    <>
      <div className="modal-body">
        <form id={formId} className="form" noValidate onSubmit={(e) => void runProbe(e)}>
          <Field
            name="endpoint"
            label="Spark Connect 地址"
            htmlFor={inputId}
            required
            hint="仅检测目标端口的 TCP 连通性（超时 2 秒）"
            error={fieldErr}
          >
            <input
              id={inputId}
              type="text"
              className="input input-wide"
              placeholder="sc://spark-pool-a.uqp.svc.cluster.local:15002"
              maxLength={256}
              autoComplete="off"
              spellCheck={false}
              value={endpoint}
              onChange={(e) => {
                setEndpoint(e.target.value);
                if (fieldErr) setFieldErr(null);
              }}
            />
          </Field>
        </form>
        <div style={{ marginTop: '12px' }}>
          {busy ? (
            <LoadingBlock text="正在测试 TCP 连通性…" />
          ) : probeErr ? (
            <ErrorBlock err={probeErr} />
          ) : result ? (
            <Facts
              pairs={[
                ['连通结果', result.reachable ? <Status kind="ok">可达</Status> : <Status kind="error">不可达</Status>],
                ['目标地址', `${result.host}:${result.port}`],
                ['耗时', `${fmtNum(result.latencyMs)} ms`],
                ['说明', result.message || '—'],
              ]}
            />
          ) : null}
        </div>
      </div>
      <div className="modal-footer">
        <Btn onClick={() => sheet.close()}>关闭</Btn>
        <Btn type="submit" form={formId} kind="primary" disabled={busy}>
          {busy ? '探测中…' : '开始探测'}
        </Btn>
      </div>
    </>
  );
};

export function openProbeDialog(): void {
  openModal({
    title: 'Spark Connect 连通探测',
    trackDirty: false,
    render: (sheet) => <ProbeDialogContent sheet={sheet} />,
  });
}

/* ---------------- 单查询上限弹窗（平台全局 & 租户覆盖） ---------------- */

const CeilingDialogForm: React.FC<{ sheet: SheetContext; ceiling: any; reload: () => void }> = ({
  sheet,
  ceiling,
  reload,
}) => {
  const trinoId = useId();
  const sparkId = useId();
  const [trinoDur, setTrinoDur] = useState<DurationState>(() =>
    initDurationState(ceiling.trinoMaxRunTimeSec, ['m', 'h', 'd'], 'h'),
  );
  const [sparkDur, setSparkDur] = useState<DurationState>(() =>
    initDurationState(ceiling.sparkMaxRunTimeSec, ['m', 'h', 'd'], 'h'),
  );
  const [errors, setErrors] = useState<Record<string, string | null>>({});

  return (
    <FormSheet
      sheet={sheet}
      kind="modal"
      onValidate={() => {
        const next: Record<string, string | null> = {};
        const tErr = checkDuration(trinoDur, { min: 1, required: true });
        if (tErr) next.trinoMaxRunTimeSec = tErr;
        const sErr = checkDuration(sparkDur, { min: 1, required: true });
        if (sErr) next.sparkMaxRunTimeSec = sErr;
        setErrors(next);
        return { fieldErrors: next };
      }}
      onApiFieldError={(field, msg) => {
        if (field !== 'trinoMaxRunTimeSec' && field !== 'sparkMaxRunTimeSec') return false;
        setErrors((prev) => ({ ...prev, [field]: msg }));
        return true;
      }}
      onSubmit={async () => {
        await api.put('/api/v1/query-ceiling', {
          trinoMaxRunTimeSec: readDurationSeconds(trinoDur),
          sparkMaxRunTimeSec: readDurationSeconds(sparkDur),
        });
        reload();
      }}
    >
      <Field
        name="trinoMaxRunTimeSec"
        label="单个 Trino 查询最长运行"
        htmlFor={trinoId}
        required
        error={errors.trinoMaxRunTimeSec}
      >
        <DurationInput
          id={trinoId}
          state={trinoDur}
          onChange={(st) => {
            setTrinoDur(st);
            if (errors.trinoMaxRunTimeSec) setErrors((prev) => ({ ...prev, trinoMaxRunTimeSec: null }));
          }}
          units={['m', 'h', 'd']}
          placeholder=""
        />
      </Field>
      <Field
        name="sparkMaxRunTimeSec"
        label="单个 Spark 查询最长运行"
        htmlFor={sparkId}
        required
        error={errors.sparkMaxRunTimeSec}
      >
        <DurationInput
          id={sparkId}
          state={sparkDur}
          onChange={(st) => {
            setSparkDur(st);
            if (errors.sparkMaxRunTimeSec) setErrors((prev) => ({ ...prev, sparkMaxRunTimeSec: null }));
          }}
          units={['m', 'h', 'd']}
          placeholder=""
        />
      </Field>
    </FormSheet>
  );
};

function openCeilingDialog(c: any, reload: () => void): void {
  openModal({
    title: '编辑平台全局单查询上限',
    render: (sheet) => <CeilingDialogForm sheet={sheet} ceiling={c} reload={reload} />,
  });
}

const TenantCeilingDialogForm: React.FC<{
  sheet: SheetContext;
  row: any | null;
  globalCeiling: any;
  tenants: any[];
  reload: () => void;
  defaultScope: string;
}> = ({ sheet, row, globalCeiling, tenants, reload, defaultScope }) => {
  const isNew = !row;
  const tenantId = useId();
  const trinoId = useId();
  const sparkId = useId();
  const namedTenants: SelectOption[] = tenants
    .filter((t) => t.id !== 'public')
    .map((t) => ({ value: t.id, label: `${t.name || t.id}（${t.id}）` }));
  const prefillTenant =
    defaultScope && defaultScope !== 'ALL' && defaultScope !== '*' && defaultScope !== 'public' ? defaultScope : '';
  const tenantOptions = withCurrentOption([{ value: '', label: '请选择租户' }, ...namedTenants], prefillTenant);

  const [tenant, setTenant] = useState(prefillTenant);
  const [trinoDur, setTrinoDur] = useState<DurationState>(() =>
    initDurationState(row ? row.trinoMaxRunTimeSec : null, ['m', 'h', 'd'], 'h'),
  );
  const [sparkDur, setSparkDur] = useState<DurationState>(() =>
    initDurationState(row ? row.sparkMaxRunTimeSec : null, ['m', 'h', 'd'], 'h'),
  );
  const [errors, setErrors] = useState<Record<string, string | null>>({});

  return (
    <FormSheet
      sheet={sheet}
      kind="modal"
      onValidate={() => {
        const next: Record<string, string | null> = {};
        if (isNew && !tenant) next.tenant = '请选择。';
        const tVal = readDurationSeconds(trinoDur);
        const sVal = readDurationSeconds(sparkDur);
        const tErr = checkDuration(trinoDur, { min: 1 });
        if (tErr) next.trinoMaxRunTimeSec = tErr;
        else if (tVal == null && sVal == null) {
          next.trinoMaxRunTimeSec = 'Trino 上限和 Spark 上限至少填写一项；若均继承全局请恢复全局默认。';
        }
        const sErr = checkDuration(sparkDur, { min: 1 });
        if (sErr) next.sparkMaxRunTimeSec = sErr;
        setErrors(next);
        return { fieldErrors: next };
      }}
      onApiFieldError={(field, msg) => {
        const rendered = isNew
          ? ['tenant', 'trinoMaxRunTimeSec', 'sparkMaxRunTimeSec']
          : ['trinoMaxRunTimeSec', 'sparkMaxRunTimeSec'];
        if (!rendered.includes(field)) return false;
        setErrors((prev) => ({ ...prev, [field]: msg }));
        return true;
      }}
      onSubmit={async () => {
        const tVal = readDurationSeconds(trinoDur);
        const sVal = readDurationSeconds(sparkDur);
        await api.put('/api/v1/query-ceiling', {
          tenant: isNew ? tenant : row.tenant,
          trinoMaxRunTimeSec: tVal ?? null,
          sparkMaxRunTimeSec: sVal ?? null,
        });
        reload();
      }}
    >
      {isNew ? (
        <Field
          name="tenant"
          label="租户"
          htmlFor={tenantId}
          required
          hint="公共租户默认沿用平台全局；若所选租户已有覆盖则会更新原配置。"
          error={errors.tenant}
        >
          <select
            id={tenantId}
            className="input"
            value={tenant}
            onChange={(e) => {
              setTenant(e.target.value);
              if (errors.tenant) setErrors((prev) => ({ ...prev, tenant: null }));
            }}
          >
            {tenantOptions.map((o) => (
              <option key={o.value} value={o.value}>
                {o.label}
              </option>
            ))}
          </select>
        </Field>
      ) : null}
      <Field
        name="trinoMaxRunTimeSec"
        label="单个 Trino 查询上限"
        htmlFor={trinoId}
        hint="留空表示继承平台全局默认"
        error={errors.trinoMaxRunTimeSec}
      >
        <DurationInput
          id={trinoId}
          state={trinoDur}
          onChange={(st) => {
            setTrinoDur(st);
            if (errors.trinoMaxRunTimeSec) setErrors((prev) => ({ ...prev, trinoMaxRunTimeSec: null }));
          }}
          units={['m', 'h', 'd']}
          placeholder={`沿用全局（${fmtSec(globalCeiling.trinoMaxRunTimeSec)}）`}
        />
      </Field>
      <Field
        name="sparkMaxRunTimeSec"
        label="单个 Spark 查询上限"
        htmlFor={sparkId}
        hint="留空表示继承平台全局默认"
        error={errors.sparkMaxRunTimeSec}
      >
        <DurationInput
          id={sparkId}
          state={sparkDur}
          onChange={(st) => {
            setSparkDur(st);
            if (errors.sparkMaxRunTimeSec) setErrors((prev) => ({ ...prev, sparkMaxRunTimeSec: null }));
          }}
          units={['m', 'h', 'd']}
          placeholder={`沿用全局（${fmtSec(globalCeiling.sparkMaxRunTimeSec)}）`}
        />
      </Field>
    </FormSheet>
  );
};

function openTenantCeilingDialog(
  row: any | null,
  globalCeiling: any,
  tenants: any[],
  reload: () => void,
  defaultScope = 'ALL',
): void {
  const isNew = !row;
  openModal({
    title: isNew ? '新建租户单查询上限' : `编辑租户单查询上限 · ${tenantName(row.tenant)}`,
    render: (sheet) => (
      <TenantCeilingDialogForm
        sheet={sheet}
        row={row}
        globalCeiling={globalCeiling}
        tenants={tenants}
        reload={reload}
        defaultScope={defaultScope}
      />
    ),
  });
}

async function removeTenantCeiling(tenant: string, reload: () => void): Promise<void> {
  const ok = await confirmAction({
    title: `恢复 ${tenantName(tenant)} 的全局默认单查询上限？`,
    message: '删除该租户的覆盖后，其 Trino 与 Spark 查询均改回受平台全局单查询上限约束。',
    confirmText: '恢复全局',
  });
  if (!ok) return;
  try {
    await api.del(`/api/v1/query-ceiling/${enc(tenant)}`);
    toast(effect('已恢复全局默认'));
    reload();
  } catch (e) {
    reportError(e);
  }
}

const TenantCeilingsTable: React.FC<{
  rows: any[];
  globalCeiling: any;
  tenants: any[];
  emptyMessage: string;
  reload: () => void;
}> = ({ rows, globalCeiling, tenants, emptyMessage, reload }) => (
  <DataTable
    caption="租户单查询上限覆盖"
    rows={rows}
    rowKey={(r) => String(r.tenant)}
    empty={<EmptyContent message={emptyMessage} />}
    columns={[
      {
        label: '租户',
        render: (r) => (
          <NameCell
            name={tenantName(r.tenant)}
            onOpen={() => openTenantCeilingDialog(r, globalCeiling, tenants, reload)}
            ariaLabel={`编辑租户单查询上限 ${tenantName(r.tenant)}`}
            sub={tenantName(r.tenant) !== r.tenant ? r.tenant : null}
          />
        ),
      },
      {
        label: 'Trino 最长运行',
        num: true,
        render: (r) =>
          r.trinoMaxRunTimeSec != null ? (
            <span>
              {fmtSec(r.trinoMaxRunTimeSec)} <Pill kind="info">覆盖</Pill>
            </span>
          ) : (
            <span className="muted">{`继承全局（${fmtSec(globalCeiling.trinoMaxRunTimeSec)}）`}</span>
          ),
      },
      {
        label: 'Spark 最长运行',
        num: true,
        render: (r) =>
          r.sparkMaxRunTimeSec != null ? (
            <span>
              {fmtSec(r.sparkMaxRunTimeSec)} <Pill kind="info">覆盖</Pill>
            </span>
          ) : (
            <span className="muted">{`继承全局（${fmtSec(globalCeiling.sparkMaxRunTimeSec)}）`}</span>
          ),
      },
    ]}
    actions={(r) => (
      <RowActions>
        <Btn
          kind="text"
          ariaLabel={`编辑租户单查询上限 ${tenantName(r.tenant)}`}
          onClick={() => openTenantCeilingDialog(r, globalCeiling, tenants, reload)}
        >
          编辑
        </Btn>
        <MoreMenu
          items={[
            {
              label: '恢复全局默认',
              danger: true,
              onClick: () => void removeTenantCeiling(r.tenant, reload),
            },
          ]}
          ariaLabel={`租户 ${tenantName(r.tenant)} 单查询上限操作`}
        />
      </RowActions>
    )}
  />
);

/* ---------------- 直连库保护规则 ---------------- */

function dsText(cid: string, names: Record<string, string>): React.ReactNode {
  if (cid === '*') return <span className="muted">其余数据源</span>;
  return names[cid] ? (
    <>
      {names[cid]}
      <Sub>{`编号 ${cid}`}</Sub>
    </>
  ) : (
    `编号 ${cid}`
  );
}

function workloadText(w: string): React.ReactNode {
  return w === '*' ? <span className="muted">其余负载类型</span> : label(WORKLOAD_LABEL, w);
}

function workloadPlain(w: string): string {
  return w === '*' ? '其余负载类型' : label(WORKLOAD_LABEL, w);
}

const GuardsTable: React.FC<{ data: GuardData; reload: () => void; scope?: string }> = ({
  data,
  reload,
  scope = 'ALL',
}) => {
  const names: Record<string, string> = Object.fromEntries(data.datasources.map((d) => [String(d.cid), d.name]));
  const scopeOf = (r: any): string => r.tenant || '*';
  const filtered = data.rules.filter((r) => {
    const t = scopeOf(r);
    if (scope === '*') return t === '*';
    if (scope && scope !== 'ALL') return t === scope || t === '*';
    return true;
  });
  // 租户视图先显示租户覆盖再显示全局规则；全部视图先显示全局再按租户分组；具体的库与负载类型排在 * 前面。
  const rows = [...filtered].sort((a, b) => {
    const ta = scopeOf(a);
    const tb = scopeOf(b);
    const rank = (t: string) => {
      if (scope !== 'ALL' && scope !== '*') return t === scope ? '0' : '1';
      return t === '*' ? '0' : `1${t}`;
    };
    const k = (r: any, t: string) =>
      `${rank(t)}|${r.dataSource === '*' ? '1' : '0'}${r.dataSource}|${r.workload === '*' ? '1' : '0'}${r.workload}`;
    return k(a, ta).localeCompare(k(b, tb));
  });
  const open = (r: any) => openGuardPanel(r, data, reload);
  const coreRows = rows.filter((r) => String(r.workload || '').toUpperCase() !== 'SERVING');
  const servingRows = rows.filter((r) => String(r.workload || '').toUpperCase() === 'SERVING');

  const renderTable = (tableRows: any[], caption: string, emptyMsg: string) => (
    <DataTable
      caption={caption}
      rows={tableRows}
      rowKey={(r) => `${scopeOf(r)}|${r.dataSource}|${r.workload}`}
      empty={<EmptyContent message={emptyMsg} />}
      columns={[
        {
          label: '适用范围',
          render: (r) => {
            const t = scopeOf(r);
            return t === '*' ? <Pill kind="muted">全局</Pill> : <Pill kind="info">{tenantName(t)}</Pill>;
          },
        },
        {
          label: '数据源',
          tip: 'other',
          render: (r) => {
            const ds = String(r.dataSource);
            const name = ds === '*' ? '其余数据源' : names[ds] || `编号 ${ds}`;
            return (
              <NameCell
                name={name}
                onOpen={() => open(r)}
                ariaLabel={`编辑直连库保护规则 ${scopeOf(r) === '*' ? '全局' : tenantName(scopeOf(r))} ${name} ${workloadPlain(r.workload)}`}
                sub={ds !== '*' && names[ds] ? `编号 ${ds}` : null}
              />
            );
          },
        },
        {
          label: '负载类型',
          render: (r) => <span className="nowrap">{workloadText(r.workload)}</span>,
        },
        { label: '最长运行', num: true, render: (r) => fmtSec(r.maxRunTimeSec) },
        { label: '最多返回行数', num: true, priority: 2, render: (r) => `${fmtNum(r.maxRows)} 行` },
        { label: '最多返回数据量', num: true, priority: 2, render: (r) => fmtBytes(r.maxBytes) },
        {
          label: '单实例并发上限',
          tip: 'guardCap',
          num: true,
          priority: 3,
          render: (r) => `${fmtNum(r.maxConcurrencyPerInstance)} 个`,
        },
      ]}
      actions={(r) => {
        const isGlobalFallback = scopeOf(r) === '*' && String(r.dataSource) === '*' && String(r.workload) === '*';
        return (
          <RowActions>
            <Btn
              kind="text"
              ariaLabel={`编辑直连库保护规则 ${r.dataSource} ${workloadPlain(r.workload)}`}
              onClick={() => open(r)}
            >
              编辑
            </Btn>
            {isGlobalFallback ? null : (
              <MoreMenu
                items={[{ label: '删除', danger: true, onClick: () => void removeGuard(r, names, reload) }]}
                ariaLabel="这条直连库保护规则的更多操作"
              />
            )}
          </RowActions>
        );
      }}
    />
  );

  return (
    <>
      {renderTable(coreRows, '直连库保护规则', '当前范围暂无自定义直连库保护规则，沿用上方默认保护。')}
      {servingRows.length > 0 ? (
        <div style={{ padding: '12px 16px' }}>
          <details className="adv-details">
            <summary>{`高级选项：独立在线入口保护规则（${servingRows.length} 条）`}</summary>
            <div className="adv-body">
              {renderTable(servingRows, '独立在线入口保护规则', '暂无独立在线入口保护规则。')}
            </div>
          </details>
        </div>
      ) : null}
    </>
  );
};

const GuardPanelForm: React.FC<{
  sheet: SheetContext;
  rule: any | null;
  data: GuardData;
  reload: () => void;
  defaultScope: string;
}> = ({ sheet, rule, data, reload, defaultScope }) => {
  const isNew = !rule;
  const tenantId = useId();
  const dsId = useId();
  const wlId = useId();
  const runId = useId();
  const rowsId = useId();
  const bytesId = useId();
  const capId = useId();

  const names: Record<string, string> = Object.fromEntries(data.datasources.map((d) => [String(d.cid), d.name]));
  const dbSources = data.datasources.filter((d) => DB_ENGINE_SET.has(String(d.engine).toUpperCase()));
  const tenantList = data.tenants || [];
  const initialTenant = defaultScope && defaultScope !== 'ALL' ? defaultScope : '*';
  const tenantOptions = withCurrentOption(
    [
      { value: '*', label: '全局默认' },
      ...tenantList.map((t) => ({
        value: t.id,
        label: t.id === 'public' ? '公共租户' : `${t.name || t.id}（${t.id}）`,
      })),
    ],
    initialTenant,
  );
  const dsOptions: SelectOption[] = [
    { value: '', label: '请选择' },
    { value: '*', label: '其余数据源' },
    ...dbSources.map((d) => ({ value: String(d.cid), label: `${d.name}（${d.cid}，${label(ENGINE_LABEL, d.engine)}）` })),
  ];
  const exists = new Set(data.rules.map((r) => `${r.tenant || '*'}|${r.dataSource}|${r.workload}`));
  const initVal = rule || {
    maxRunTimeSec: 60,
    maxRows: 50000,
    maxBytes: 50 * 1024 * 1024,
    maxConcurrencyPerInstance: 16,
  };

  const [tenant, setTenant] = useState(initialTenant);
  const [dataSource, setDataSource] = useState('');
  const [workload, setWorkload] = useState('');
  const [allowServingWl, setAllowServingWl] = useState(false);
  const [runDur, setRunDur] = useState<DurationState>(() =>
    initDurationState(initVal.maxRunTimeSec, ['s', 'm', 'h'], 's'),
  );
  const [maxRowsText, setMaxRowsText] = useState(String(initVal.maxRows ?? ''));
  const [maxBytesState, setMaxBytesState] = useState<ByteState>(() => initByteState(initVal.maxBytes));
  const [maxCapText, setMaxCapText] = useState(String(initVal.maxConcurrencyPerInstance ?? ''));
  const [errors, setErrors] = useState<Record<string, string | null>>({});

  const allowedWorkloads =
    (tenant || '*') === '*' && (allowServingWl || workload === 'SERVING') ? WORKLOAD_OPTIONS : CORE_WORKLOAD_OPTIONS;
  const wlOptions: SelectOption[] = [
    { value: '', label: '请选择' },
    ...allowedWorkloads,
    { value: '*', label: '其余负载类型' },
  ];

  const isGlobalFallback =
    rule && (rule.tenant || '*') === '*' && String(rule.dataSource) === '*' && String(rule.workload) === '*';

  return (
    <FormSheet
      sheet={sheet}
      kind="panel"
      remove={
        rule && !isGlobalFallback
          ? { label: '删除规则', onClick: () => void removeGuard(rule, names, reload, sheet) }
          : null
      }
      onValidate={() => {
        const next: Record<string, string | null> = {};
        if (isNew) {
          if (!tenant) next.tenant = '请选择。';
          if (!dataSource) next.dataSource = '请选择。';
          if (!workload) {
            next.workload = '请选择。';
          } else if ((tenant || '*') !== '*' && workload === 'SERVING') {
            next.workload = '在线服务仅支持配置全局保护规则，不支持按租户单独设置。';
          } else if (exists.has(`${tenant || '*'}|${dataSource}|${workload}`)) {
            next.workload = '该适用范围、数据源和负载类型已有规则，请直接编辑。';
          }
        }
        const rErr = checkDuration(runDur, { min: 1, required: true });
        if (rErr) next.maxRunTimeSec = rErr;
        const rowsVal = parseNumText(maxRowsText, true);
        const rowsErr = validateNum(rowsVal, { min: 1, required: true });
        if (rowsErr) next.maxRows = rowsVal === null ? '请填写。' : rowsErr;
        const bErr = checkBytes(maxBytesState, { min: 1, required: true });
        if (bErr) next.maxBytes = bErr;
        const capVal = parseNumText(maxCapText, true);
        const capErr = validateNum(capVal, { min: 1, required: true });
        if (capErr) next.maxConcurrencyPerInstance = capVal === null ? '请填写。' : capErr;
        setErrors(next);
        return { fieldErrors: next };
      }}
      onApiFieldError={(field, msg) => {
        const rendered = isNew
          ? ['tenant', 'dataSource', 'workload', 'maxRunTimeSec', 'maxRows', 'maxBytes', 'maxConcurrencyPerInstance']
          : ['maxRunTimeSec', 'maxRows', 'maxBytes', 'maxConcurrencyPerInstance'];
        if (!rendered.includes(field)) return false;
        setErrors((prev) => ({ ...prev, [field]: msg }));
        return true;
      }}
      onSubmit={async () => {
        await api.put('/api/v1/guard-rules', {
          tenant: isNew ? tenant || '*' : rule.tenant || '*',
          dataSource: isNew ? dataSource : String(rule.dataSource),
          workload: isNew ? workload : rule.workload,
          maxRunTimeSec: readDurationSeconds(runDur),
          maxRows: parseNumText(maxRowsText, true),
          maxBytes: readByteValue(maxBytesState),
          maxConcurrencyPerInstance: parseNumText(maxCapText, true),
        });
        reload();
      }}
    >
      {isNew ? (
        <>
          <Field
            name="tenant"
            label="适用范围"
            htmlFor={tenantId}
            required
            hint="租户规则优先于全局规则。"
            error={errors.tenant}
          >
            <select
              id={tenantId}
              className="input"
              value={tenant}
              onChange={(e) => {
                const nextTenant = e.target.value;
                setTenant(nextTenant);
                if ((nextTenant || '*') !== '*') {
                  setAllowServingWl(false);
                  if (workload === 'SERVING') setWorkload('*');
                }
                if (errors.tenant || errors.workload) {
                  setErrors((prev) => ({ ...prev, tenant: null, workload: null }));
                }
              }}
            >
              {tenantOptions.map((o) => (
                <option key={o.value} value={o.value}>
                  {o.label}
                </option>
              ))}
            </select>
          </Field>
          <Field
            name="dataSource"
            label="数据源"
            htmlFor={dsId}
            tipKey="other"
            required
            hint="仅列出直连数据库"
            error={errors.dataSource}
          >
            <select
              id={dsId}
              className="input"
              value={dataSource}
              onChange={(e) => {
                setDataSource(e.target.value);
                if (errors.dataSource || errors.workload) {
                  setErrors((prev) => ({ ...prev, dataSource: null, workload: null }));
                }
              }}
            >
              {dsOptions.map((o) => (
                <option key={o.value} value={o.value}>
                  {o.label}
                </option>
              ))}
            </select>
          </Field>
          <Field name="workload" label="负载类型" htmlFor={wlId} required error={errors.workload}>
            <select
              id={wlId}
              className="input"
              value={workload}
              onChange={(e) => {
                setWorkload(e.target.value);
                if (errors.workload) setErrors((prev) => ({ ...prev, workload: null }));
              }}
            >
              {wlOptions.map((o) => (
                <option key={o.value} value={o.value}>
                  {o.label}
                </option>
              ))}
            </select>
          </Field>
          {(tenant || '*') === '*' ? (
            <details className="more" open={allowServingWl || workload === 'SERVING'}>
              <summary>高级选项：独立在线入口规则（可选）</summary>
              <label className="check-item" style={{ marginTop: '4px' }}>
                <input
                  type="checkbox"
                  checked={allowServingWl || workload === 'SERVING'}
                  onChange={(e) => {
                    const checked = e.target.checked;
                    setAllowServingWl(checked);
                    if (checked) setWorkload('SERVING');
                    else if (workload === 'SERVING') setWorkload('*');
                  }}
                />
                <span>配置独立在线入口（SERVING）全局保护规则</span>
              </label>
            </details>
          ) : null}
        </>
      ) : null}

      <FormSection title="上限" />
      <Field
        name="maxRunTimeSec"
        label="单个查询最长运行"
        htmlFor={runId}
        required
        error={errors.maxRunTimeSec}
      >
        <DurationInput
          id={runId}
          state={runDur}
          onChange={(st) => {
            setRunDur(st);
            if (errors.maxRunTimeSec) setErrors((prev) => ({ ...prev, maxRunTimeSec: null }));
          }}
          units={['s', 'm', 'h']}
          placeholder=""
        />
      </Field>
      <Field name="maxRows" label="最多返回行数" htmlFor={rowsId} required error={errors.maxRows}>
        <NumberInput
          id={rowsId}
          value={maxRowsText}
          onChange={(v) => {
            setMaxRowsText(v);
            if (errors.maxRows) setErrors((prev) => ({ ...prev, maxRows: null }));
          }}
          placeholder=""
          suffix="行"
        />
      </Field>
      <Field name="maxBytes" label="最多返回数据量" htmlFor={bytesId} required error={errors.maxBytes}>
        <ByteInput
          id={bytesId}
          state={maxBytesState}
          onChange={(st) => {
            setMaxBytesState(st);
            if (errors.maxBytes) setErrors((prev) => ({ ...prev, maxBytes: null }));
          }}
          placeholder=""
        />
      </Field>
      <Field
        name="maxConcurrencyPerInstance"
        label="单实例并发上限"
        htmlFor={capId}
        tipKey="guardCap"
        required
        error={errors.maxConcurrencyPerInstance}
      >
        <NumberInput
          id={capId}
          value={maxCapText}
          onChange={(v) => {
            setMaxCapText(v);
            if (errors.maxConcurrencyPerInstance) {
              setErrors((prev) => ({ ...prev, maxConcurrencyPerInstance: null }));
            }
          }}
          placeholder=""
          suffix="个"
        />
      </Field>
    </FormSheet>
  );
};

function openGuardPanel(rule: any | null, data: GuardData, reload: () => void, defaultScope = 'ALL'): void {
  const isNew = !rule;
  const names: Record<string, string> = Object.fromEntries(data.datasources.map((d) => [String(d.cid), d.name]));
  const dsName = rule
    ? rule.dataSource === '*'
      ? '其余数据源'
      : names[rule.dataSource] || `编号 ${rule.dataSource}`
    : '';
  const ruleScopeLabel = rule ? ((rule.tenant || '*') === '*' ? '全局' : tenantName(rule.tenant)) : '';
  openPanel({
    title: isNew ? '新建直连库保护规则' : '编辑直连库保护规则',
    subtitle: rule ? `${ruleScopeLabel} · ${dsName} · ${workloadPlain(rule.workload)}` : null,
    render: (sheet) => (
      <GuardPanelForm sheet={sheet} rule={rule} data={data} reload={reload} defaultScope={defaultScope} />
    ),
  });
}

async function removeGuard(
  r: any,
  names: Record<string, string>,
  reload: () => void,
  sheet?: SheetContext,
): Promise<void> {
  const tScope = r.tenant || '*';
  const scopeText = tScope === '*' ? '全局' : tenantName(tScope);
  const ds =
    r.dataSource === '*'
      ? '其余数据源'
      : names[r.dataSource]
        ? `${names[r.dataSource]}（${r.dataSource}）`
        : `编号 ${r.dataSource}`;
  const ok = await confirmAction({
    title: '删除这条直连库保护规则？',
    message: `${scopeText} · ${ds} · ${workloadPlain(r.workload)}：删除后将回落至更低优先级的规则或默认保护上限；如需还原可在「审批与变更」中回滚。`,
    confirmText: '删除',
  });
  if (!ok) return;
  try {
    await api.del(`/api/v1/guard-rules${query({ tenant: tScope, dataSource: r.dataSource, workload: r.workload })}`);
    if (sheet) {
      sheet.markClean();
      sheet.close();
    }
    toast(effect('已删除'));
    reload();
  } catch (e) {
    reportError(e);
  }
}

/* ---------------- 单实例并发上限 ---------------- */

/** 能经过该 Proxy 组的数据源：在线 Spark Proxy 仅接绑定到它的 Spark 数据源，分析 Spark Proxy 接未限定或绑定到它的 Spark 数据源，DB Proxy 接指向它的直连库。 */
export function capTargets(group: any, datasources: any[]): any[] {
  if (!group) return [];
  if (String(group.kind).toUpperCase() === 'SPARK') {
    const sparkDs = datasources.filter((d) => String(d.engine).toUpperCase() === 'SPARK');
    if (String(group.entry || '').toLowerCase() === 'serving') {
      return sparkDs.filter((d) => d.adapterGroupServing === group.name);
    }
    return sparkDs.filter((d) => !d.adapterGroupAnalytic || d.adapterGroupAnalytic === group.name);
  }
  return datasources.filter((d) => d.adapterGroupAnalytic === group.name || d.adapterGroupServing === group.name);
}

const CapsTable: React.FC<{ data: CapData; reload: () => void }> = ({ data, reload }) => {
  const names: Record<string, string> = Object.fromEntries(data.datasources.map((d) => [String(d.cid), d.name]));
  const groups: Record<string, any> = Object.fromEntries(data.groups.map((g) => [g.name, g]));
  const open = (c: any) => openCapDialog(c, data, reload);

  return (
    <DataTable
      caption="单实例并发上限"
      rows={data.caps}
      rowKey={(c) => `${c.adapterGroup}|${c.dataSource}`}
      empty={<EmptyContent message="还没有单独设置的上限。" />}
      columns={[
        {
          label: 'Proxy 组',
          render: (c) => (
            <>
              <span className="strong nowrap">{c.adapterGroup}</span>
              {groups[c.adapterGroup] ? (
                <Sub>
                  {String(groups[c.adapterGroup].entry || '').toLowerCase() === 'serving'
                    ? `${label(KIND_LABEL, groups[c.adapterGroup].kind)} · ${label(ENTRY_LABEL, groups[c.adapterGroup].entry)}`
                    : label(KIND_LABEL, groups[c.adapterGroup].kind)}
                </Sub>
              ) : (
                <Status kind="error">该 Proxy 组已不存在</Status>
              )}
            </>
          ),
        },
        {
          label: '数据源',
          render: (c) =>
            c.dataSource === '*' ? <span className="muted">该组其余数据源</span> : dsText(String(c.dataSource), names),
        },
        {
          label: '单实例并发',
          num: true,
          render: (c) => `${fmtNum(c.maxConcurrencyPerInstance)} 个`,
        },
      ]}
      actions={(c) => (
        <RowActions>
          <Btn kind="text" ariaLabel={`编辑 ${c.adapterGroup} 的并发上限`} onClick={() => open(c)}>
            编辑
          </Btn>
          <MoreMenu
            items={[{ label: '删除', danger: true, onClick: () => void removeCap(c, names, reload) }]}
            ariaLabel="这条并发上限的更多操作"
          />
        </RowActions>
      )}
    />
  );
};

const CapDialogForm: React.FC<{ sheet: SheetContext; cap: any | null; data: CapData; reload: () => void }> = ({
  sheet,
  cap,
  data,
  reload,
}) => {
  const isNew = !cap;
  const groupId = useId();
  const dsId = useId();
  const concId = useId();

  const byName: Record<string, any> = Object.fromEntries(data.groups.map((g) => [g.name, g]));
  const exists = new Set(data.caps.map((c) => `${c.adapterGroup}|${c.dataSource}`));

  const [adapterGroup, setAdapterGroup] = useState('');
  const [dataSource, setDataSource] = useState('');
  const [maxCapText, setMaxCapText] = useState(String(cap ? cap.maxConcurrencyPerInstance : 10));
  const [errors, setErrors] = useState<Record<string, string | null>>({});

  const groupOptions: SelectOption[] = [
    { value: '', label: '请选择' },
    ...data.groups.map((g) => ({
      value: g.name,
      label:
        String(g.entry || '').toLowerCase() === 'serving'
          ? `${g.name}（${label(KIND_LABEL, g.kind)}，${label(ENTRY_LABEL, g.entry)}）`
          : `${g.name}（${label(KIND_LABEL, g.kind)}）`,
    })),
  ];
  const dsOptions: SelectOption[] = [
    { value: '', label: '请选择' },
    { value: '*', label: '该组其余数据源' },
    ...capTargets(byName[adapterGroup], data.datasources).map((d) => ({
      value: String(d.cid),
      label: `${d.name}（${d.cid}）`,
    })),
  ];

  return (
    <FormSheet
      sheet={sheet}
      kind="modal"
      onValidate={() => {
        const next: Record<string, string | null> = {};
        if (isNew) {
          if (!adapterGroup) next.adapterGroup = '请选择。';
          if (!dataSource) next.dataSource = '请选择。';
          else if (exists.has(`${adapterGroup}|${dataSource}`)) {
            next.dataSource = '该 Proxy 组与数据源已配置过上限，请直接编辑。';
          }
        }
        const capVal = parseNumText(maxCapText, true);
        const capErr = validateNum(capVal, { min: 1, required: true });
        if (capErr) next.maxConcurrencyPerInstance = capVal === null ? '请填写。' : capErr;
        setErrors(next);
        return { fieldErrors: next };
      }}
      onApiFieldError={(field, msg) => {
        const rendered = isNew
          ? ['adapterGroup', 'dataSource', 'maxConcurrencyPerInstance']
          : ['maxConcurrencyPerInstance'];
        if (!rendered.includes(field)) return false;
        setErrors((prev) => ({ ...prev, [field]: msg }));
        return true;
      }}
      onSubmit={async () => {
        await api.put('/api/v1/adapter-caps', {
          adapterGroup: isNew ? adapterGroup : cap.adapterGroup,
          dataSource: isNew ? dataSource : String(cap.dataSource),
          maxConcurrencyPerInstance: parseNumText(maxCapText, true),
        });
        reload();
      }}
    >
      {isNew ? (
        <>
          <Field name="adapterGroup" label="Proxy 组" htmlFor={groupId} required error={errors.adapterGroup}>
            <select
              id={groupId}
              className="input"
              value={adapterGroup}
              onChange={(e) => {
                setAdapterGroup(e.target.value);
                setDataSource('');
                if (errors.adapterGroup || errors.dataSource) {
                  setErrors((prev) => ({ ...prev, adapterGroup: null, dataSource: null }));
                }
              }}
            >
              {groupOptions.map((o) => (
                <option key={o.value} value={o.value}>
                  {o.label}
                </option>
              ))}
            </select>
          </Field>
          <Field
            name="dataSource"
            label="数据源"
            htmlFor={dsId}
            required
            hint="仅列出经过该 Proxy 组的数据源"
            error={errors.dataSource}
          >
            <select
              id={dsId}
              className="input"
              value={dataSource}
              onChange={(e) => {
                setDataSource(e.target.value);
                if (errors.dataSource) setErrors((prev) => ({ ...prev, dataSource: null }));
              }}
            >
              {dsOptions.map((o) => (
                <option key={o.value} value={o.value}>
                  {o.label}
                </option>
              ))}
            </select>
          </Field>
        </>
      ) : null}
      <Field
        name="maxConcurrencyPerInstance"
        label="单实例并发上限"
        htmlFor={concId}
        tipKey="adapterCap"
        required
        error={errors.maxConcurrencyPerInstance}
      >
        <NumberInput
          id={concId}
          value={maxCapText}
          onChange={(v) => {
            setMaxCapText(v);
            if (errors.maxConcurrencyPerInstance) {
              setErrors((prev) => ({ ...prev, maxConcurrencyPerInstance: null }));
            }
          }}
          placeholder=""
          suffix="个"
        />
      </Field>
    </FormSheet>
  );
};

function openCapDialog(cap: any | null, data: CapData, reload: () => void): void {
  const isNew = !cap;
  const names: Record<string, string> = Object.fromEntries(data.datasources.map((d) => [String(d.cid), d.name]));
  openModal({
    title: isNew ? '新建并发上限' : `编辑 ${cap.adapterGroup} 的并发上限`,
    subtitle: cap
      ? cap.dataSource === '*'
        ? '该组其余数据源'
        : names[cap.dataSource] || `编号 ${cap.dataSource}`
      : null,
    render: (sheet) => <CapDialogForm sheet={sheet} cap={cap} data={data} reload={reload} />,
  });
}

async function removeCap(c: any, names: Record<string, string>, reload: () => void): Promise<void> {
  const ds =
    c.dataSource === '*'
      ? '其余数据源'
      : names[c.dataSource]
        ? `${names[c.dataSource]}（${c.dataSource}）`
        : `编号 ${c.dataSource}`;
  const ok = await confirmAction({
    title: '删除这条并发上限？',
    message: `${c.adapterGroup} · ${ds}：删除后按该组的“其余”上限、直连库保护规则或默认值（Spark ${SPARK_INSTANCE_DEFAULT} 个）生效。`,
    confirmText: '删除',
  });
  if (!ok) return;
  try {
    await api.del(`/api/v1/adapter-caps${query({ adapterGroup: c.adapterGroup, dataSource: c.dataSource })}`);
    toast(effect('已删除'));
    reload();
  } catch (e) {
    reportError(e);
  }
}

/* ---------------- DB Proxy ---------------- */

function strategyCell(a: any): React.ReactNode {
  const s = String(a.strategy || 'ROUND_ROBIN').toUpperCase();
  if (STRATEGY_LABEL[s]) return <span className="nowrap">{STRATEGY_LABEL[s]}</span>;
  return <Status kind="error">{`不支持的分配方式 ${s}，请改为轮询或随机`}</Status>;
}

async function removeAdapterGroup(a: any, reload: () => void): Promise<void> {
  const kindLabel = String(a.kind || 'DB').toUpperCase() === 'SPARK' ? 'Spark Proxy' : 'DB Proxy';
  const ok = await confirmAction({
    title: `删除 ${kindLabel} ${a.name}？`,
    message: '仅删除控制台登记记录，不影响已部署的 K8s 工作负载；删除后不能恢复。',
    confirmText: '删除',
  });
  if (!ok) return;
  try {
    await api.del(`/api/v1/adapter-groups/${enc(a.name)}`);
    toast(effect('已删除'));
    reload();
  } catch (e) {
    reportError(e, { IN_USE: '请先在数据源或单实例并发上限中解除引用后再删除。' });
  }
}

const RegisterAdapterGroupModal: React.FC<{
  sheet: SheetContext;
  fixedKind: 'SPARK' | 'DB';
  sparkPools: string[];
  tenants: any[];
  reload: () => void;
}> = ({ sheet, fixedKind, sparkPools, tenants, reload }) => {
  const isSpark = fixedKind === 'SPARK';
  const nameId = useId();
  const slugId = useId();
  const sparkPoolId = useId();
  const stsId = useId();
  const svcId = useId();
  const portId = useId();
  const ownerId = useId();

  const [name, setName] = useState('');
  const [groupSlug, setGroupSlug] = useState('');
  const [entry, setEntry] = useState<'analytic' | 'serving'>('analytic');
  const [sparkPool, setSparkPool] = useState('');
  const [statefulSet, setStatefulSet] = useState('');
  const [headlessService, setHeadlessService] = useState('');
  const [portText, setPortText] = useState('8080');
  const [strategy, setStrategy] = useState('ROUND_ROBIN');
  const [ownerTenant, setOwnerTenant] = useState('');
  const [errors, setErrors] = useState<Record<string, string | null>>({});

  const clearErr = (k: string) => {
    if (errors[k]) setErrors((prev) => ({ ...prev, [k]: null }));
  };

  const tenantOpts: SelectOption[] = [
    { value: '', label: '共享（不绑定单一租户）' },
    ...tenants
      .filter((t) => t.id !== 'public')
      .map((t) => ({ value: t.id, label: `独占 · ${t.name || t.id}（${t.id}）` })),
  ];

  const sparkPoolOpts: SelectOption[] = [
    { value: '', label: sparkPools.length ? '请选择 Spark Engine' : '暂无已登记的 Spark Engine' },
    ...sparkPools.map((p) => ({ value: p, label: p })),
  ];

  return (
    <FormSheet
      sheet={sheet}
      kind="modal"
      submitText="登记"
      fieldForCode={{ NAME_TAKEN: 'name', SLUG_TAKEN: 'groupSlug' }}
      onValidate={() => {
        const next: Record<string, string | null> = {};
        const trimmedName = name.trim();
        if (!trimmedName) next.name = '请填写。';
        else if (!POOL_RE.test(trimmedName)) {
          next.name = '要用 2–64 位小写字母、数字、短横线或下划线，以字母或数字开头。';
        }

        const trimmedSlug = groupSlug.trim();
        if (!trimmedSlug) next.groupSlug = '请填写。';
        else if (!SLUG_RE.test(trimmedSlug)) {
          next.groupSlug = '要用 2–16 位小写字母或数字。';
        }

        if (isSpark && !sparkPool) {
          next.sparkPool = sparkPools.length ? '请选择。' : '请先新建 Spark Engine 后再登记。';
        }

        if (!statefulSet.trim()) next.statefulSet = '请填写。';
        if (!headlessService.trim()) next.headlessService = '请填写。';

        const portVal = parseNumText(portText, true);
        const portErr = validateNum(portVal, { integer: true, min: 1, max: 65535, required: true });
        if (portErr) next.port = portVal === null ? '请填写。' : portErr;

        setErrors(next);
        return { fieldErrors: next };
      }}
      onApiFieldError={(field, msg) => {
        const rendered = new Set<string>([
          'name',
          'groupSlug',
          'statefulSet',
          'headlessService',
          'port',
          'strategy',
          'ownerTenant',
        ]);
        if (isSpark) rendered.add('sparkPool');
        else rendered.add('entry');
        if (!rendered.has(field)) return false;
        setErrors((prev) => ({ ...prev, [field]: msg }));
        return true;
      }}
      onSubmit={async () => {
        const portVal = parseNumText(portText, true) ?? 8080;
        await api.post('/api/v1/adapter-groups', {
          name: name.trim(),
          groupSlug: groupSlug.trim(),
          kind: fixedKind,
          entry: isSpark ? 'analytic' : entry,
          sparkPool: isSpark ? sparkPool || null : null,
          statefulSet: statefulSet.trim(),
          headlessService: headlessService.trim(),
          port: portVal,
          strategy,
          ownerTenant: ownerTenant || null,
        });
        reload();
      }}
    >
      <Field
        name="name"
        label="名称"
        htmlFor={nameId}
        required
        hint="2–64 位小写字母、数字、短横线或下划线，以字母或数字开头；登记后不可修改"
        error={errors.name}
      >
        <input
          id={nameId}
          type="text"
          className="input"
          placeholder={isSpark ? '例如 spark-pool-b' : '例如 db-analytic-flagship'}
          maxLength={64}
          autoComplete="off"
          spellCheck={false}
          value={name}
          onChange={(e) => {
            setName(e.target.value);
            clearErr('name');
          }}
        />
      </Field>

      <Field
        name="groupSlug"
        label="短码（groupSlug）"
        htmlFor={slugId}
        required
        hint="全局唯一短码，用于翻页粘滞寻址（2–16 位小写字母或数字）"
        error={errors.groupSlug}
      >
        <input
          id={slugId}
          type="text"
          className="input input-short"
          placeholder={isSpark ? '例如 spkb' : '例如 dbf1'}
          maxLength={16}
          autoComplete="off"
          spellCheck={false}
          value={groupSlug}
          onChange={(e) => {
            setGroupSlug(e.target.value);
            clearErr('groupSlug');
          }}
        />
      </Field>

      {isSpark ? (
        <Field
          name="sparkPool"
          label="关联 Spark Engine"
          htmlFor={sparkPoolId}
          required
          hint={sparkPools.length ? '选择该 Spark Proxy 对应的 Spark Engine' : '当前暂无 Spark Engine，请先在上方点击「新建 Spark Engine」'}
          error={errors.sparkPool}
        >
          <select
            id={sparkPoolId}
            className="input"
            value={sparkPool}
            onChange={(e) => {
              setSparkPool(e.target.value);
              clearErr('sparkPool');
            }}
          >
            {sparkPoolOpts.map((o) => (
              <option key={o.value} value={o.value}>
                {o.label}
              </option>
            ))}
          </select>
        </Field>
      ) : null}

      <Field
        name="statefulSet"
        label="K8s 工作负载名"
        htmlFor={stsId}
        required
        error={errors.statefulSet}
      >
        <input
          id={stsId}
          type="text"
          className="input input-wide"
          placeholder={isSpark ? '例如 uqp-spark-adapter-b' : '例如 uqp-db-adapter-flagship'}
          maxLength={128}
          autoComplete="off"
          spellCheck={false}
          value={statefulSet}
          onChange={(e) => {
            setStatefulSet(e.target.value);
            clearErr('statefulSet');
          }}
        />
      </Field>

      <Field
        name="headlessService"
        label="Headless Service 地址"
        htmlFor={svcId}
        required
        error={errors.headlessService}
      >
        <input
          id={svcId}
          type="text"
          className="input input-wide"
          placeholder={
            isSpark
              ? '例如 uqp-spark-adapter-b.uqp.svc.cluster.local'
              : '例如 uqp-db-adapter-flagship.uqp.svc.cluster.local'
          }
          maxLength={256}
          autoComplete="off"
          spellCheck={false}
          value={headlessService}
          onChange={(e) => {
            setHeadlessService(e.target.value);
            clearErr('headlessService');
          }}
        />
      </Field>

      <div className="form-row">
        <Field name="port" label="端口" htmlFor={portId} required error={errors.port}>
          <NumberInput
            id={portId}
            value={portText}
            onChange={(v) => {
              setPortText(v);
              clearErr('port');
            }}
            placeholder="8080"
          />
        </Field>
        <Field name="strategy" label="分配方式" tipKey="strategy" error={errors.strategy}>
          <RadioGroup options={ADAPTER_STRATEGY_OPTIONS} value={strategy} onChange={setStrategy} />
        </Field>
      </div>

      <Field
        name="ownerTenant"
        label="独占归属租户"
        htmlFor={ownerId}
        hint={
          isSpark
            ? '可选；绑定后仅归属租户可使用该 Spark Proxy'
            : '可选；绑定后仅归属租户可使用该 DB Proxy，且仅可拉取授权给此租户的数据源连接凭据'
        }
        error={errors.ownerTenant}
      >
        <select
          id={ownerId}
          className="input"
          value={ownerTenant}
          onChange={(e) => {
            setOwnerTenant(e.target.value);
            clearErr('ownerTenant');
          }}
        >
          {tenantOpts.map((o) => (
            <option key={o.value} value={o.value}>
              {o.label}
            </option>
          ))}
        </select>
      </Field>

      {!isSpark ? (
        <details className="more" open={entry === 'serving' || Boolean(errors.entry)}>
          <summary>高级选项：独立在线入口（可选）</summary>
          <p className="more-hint">
            默认登记为标准查询网关 DB Proxy；仅在部署独立在线只读入口（uqp-gateway-serving）时勾选。
          </p>
          <Field name="entry" error={errors.entry}>
            <label className="check-item">
              <input
                type="checkbox"
                checked={entry === 'serving'}
                onChange={(e) => {
                  setEntry(e.target.checked ? 'serving' : 'analytic');
                  clearErr('entry');
                }}
              />
              <span>登记为独立在线入口 DB Proxy（serving）</span>
            </label>
          </Field>
        </details>
      ) : null}
    </FormSheet>
  );
};

export function openRegisterAdapterGroupDialog(
  fixedKind: 'SPARK' | 'DB',
  sparkPools: string[],
  tenants: any[],
  reload: () => void,
): void {
  openModal({
    title: fixedKind === 'SPARK' ? '登记 Spark Proxy' : '登记 DB Proxy',
    render: (sheet) => (
      <RegisterAdapterGroupModal
        sheet={sheet}
        fixedKind={fixedKind}
        sparkPools={sparkPools}
        tenants={tenants}
        reload={reload}
      />
    ),
  });
}

const AdaptersTable: React.FC<{ list: any[]; reload: () => void; kind?: 'DB' | 'SPARK' }> = ({
  list,
  reload,
  kind,
}) => {
  const isDbOnly = kind === 'DB';
  const isSparkOnly = kind === 'SPARK';
  const caption = isSparkOnly ? 'Spark Proxy' : 'DB Proxy';
  const showEntryCol = list.some((a) => String(a.entry || 'analytic').toLowerCase() === 'serving');
  return (
    <DataTable
      caption={caption}
      rows={list}
      rowKey={(a) => String(a.name)}
      empty={
        <EmptyContent
          message={
            isSparkOnly
              ? '还没有 Spark Proxy，点击右上角「登记 Spark Proxy」进行登记。'
              : '还没有 DB Proxy，点击右上角「登记 DB Proxy」进行登记。'
          }
        />
      }
      columns={[
        { label: isSparkOnly ? 'Spark Proxy' : 'DB Proxy', render: (a) => <span className="strong nowrap">{a.name}</span> },
        !isDbOnly && !isSparkOnly
          ? { label: '类型', render: (a) => <span className="nowrap">{label(KIND_LABEL, a.kind)}</span> }
          : null,
        showEntryCol
          ? { label: '入口', render: (a) => <span className="nowrap">{label(ENTRY_LABEL, a.entry)}</span> }
          : null,
        !isDbOnly
          ? { label: 'Spark Engine', priority: 2, render: (a) => <span className="nowrap">{a.sparkPool || '—'}</span> }
          : null,
        {
          label: '归属',
          priority: 2,
          render: (a) =>
            a.ownerTenant ? (
              <Status kind="warn">{`独占 · ${tenantName(a.ownerTenant)}`}</Status>
            ) : (
              <span className="muted">共享</span>
            ),
        },
        { label: '分配方式', tip: 'strategy', render: strategyCell },
      ]}
      actions={(a) => (
        <RowActions>
          <Btn kind="text" ariaLabel={`配置 ${caption} ${a.name}`} onClick={() => openStrategyDialog(a, reload)}>
            配置
          </Btn>
          <MoreMenu
            items={[{ label: '删除', danger: true, onClick: () => void removeAdapterGroup(a, reload) }]}
            ariaLabel={`${caption} ${a.name} 的更多操作`}
          />
        </RowActions>
      )}
    />
  );
};

const StrategyDialogForm: React.FC<{ sheet: SheetContext; adapter: any; reload: () => void }> = ({
  sheet,
  adapter,
  reload,
}) => {
  const ownerId = useId();
  const current = String(adapter.strategy || 'ROUND_ROBIN').toUpperCase();
  const [strategy, setStrategy] = useState(STRATEGY_LABEL[current] ? current : 'ROUND_ROBIN');
  const [ownerTenant, setOwnerTenant] = useState<string>(adapter.ownerTenant || '');
  const tenants = useAppStore((s) => s.tenants);
  const tenantOpts = withCurrentOption(
    [
      { value: '', label: '共享（不绑定单一租户）' },
      ...tenants
        .filter((t) => t.id !== 'public')
        .map((t) => ({ value: t.id, label: `独占 · ${t.name}（${t.id}）` })),
    ],
    adapter.ownerTenant || '',
  );

  return (
    <FormSheet
      sheet={sheet}
      kind="modal"
      onSubmit={async () => {
        await api.put('/api/v1/adapter-groups', {
          name: adapter.name,
          strategy,
          ownerTenant: ownerTenant || null,
        });
        reload();
      }}
    >
      <Field
        name="strategy"
        label="分配方式"
        tipKey="strategy"
        hint="轮询：依次分配给各实例；随机：每次随机选择健康实例"
      >
        <RadioGroup options={ADAPTER_STRATEGY_OPTIONS} value={strategy} onChange={setStrategy} />
      </Field>
      <Field
        name="ownerTenant"
        label="独占归属租户"
        htmlFor={ownerId}
        hint="绑定后，该 Proxy 组仅可访问已授权给此租户的数据源连接凭据"
      >
        <select
          id={ownerId}
          className="input"
          value={ownerTenant}
          onChange={(e) => setOwnerTenant(e.target.value)}
        >
          {tenantOpts.map((o) => (
            <option key={o.value} value={o.value}>
              {o.label}
            </option>
          ))}
        </select>
      </Field>
      <div style={{ marginTop: '4px' }}>
        <Facts
          pairs={[
            ['工作负载名称', adapter.statefulSet || '—'],
            ['服务内部地址', adapter.headlessService ? `${adapter.headlessService}:${adapter.port || 8080}` : '—'],
            ['Proxy 标识', adapter.groupSlug || '—'],
          ]}
        />
      </div>
    </FormSheet>
  );
};

export function openStrategyDialog(adapter: any, reload: () => void): void {
  openModal({
    title: `配置 ${adapter.name}`,
    subtitle:
      String(adapter.entry || '').toLowerCase() === 'serving'
        ? `${label(KIND_LABEL, adapter.kind)} · ${label(ENTRY_LABEL, adapter.entry)}`
        : label(KIND_LABEL, adapter.kind),
    render: (sheet) => <StrategyDialogForm sheet={sheet} adapter={adapter} reload={reload} />,
  });
}

/* ---------------- 供资源池管理页嵌入的面板 ---------------- */

export function SparkPoolsPanel(props: { onChanged?: () => void }): React.ReactElement {
  const { onChanged } = props;
  const [pools, setPools] = useState<any[] | null>(null);
  const [err, setErr] = useState<unknown>(null);
  const aliveRef = useRef(true);

  const reload = useCallback(
    async (changed = false) => {
      try {
        const d = await api.get('/api/v1/spark-pools');
        if (!aliveRef.current) return;
        setPools(d.sparkPools || []);
        setErr(null);
        if (changed && onChanged) onChanged();
      } catch (e) {
        if (!aliveRef.current || isHandledError(e)) return;
        setErr(e);
      }
    },
    [onChanged],
  );

  useEffect(() => {
    aliveRef.current = true;
    void reload(false);
    return () => {
      aliveRef.current = false;
    };
  }, [reload]);

  return (
    <div className="pool-overview-stack">
      <Card
        title="Spark Engine 与连通探测"
        flush
        actions={
          <>
            <Btn kind="secondary" onClick={() => openProbeDialog()}>
              连通探测
            </Btn>
            <Btn kind="primary" onClick={() => openPoolDialog(null, () => void reload(true))}>
              新建 Spark Engine
            </Btn>
          </>
        }
      >
        {err ? (
          <ErrorBlock err={err} retry={() => void reload(false)} what="Spark Engine" />
        ) : pools === null ? (
          <LoadingBlock text="正在读取 Spark Engine…" />
        ) : (
          <PoolsTable list={pools} reload={() => void reload(true)} />
        )}
      </Card>
      <AdapterPoolsPanel
        kind="SPARK"
        sparkPools={(pools || []).map((p) => String(p.name))}
        onChanged={() => void reload(true)}
      />
    </div>
  );
}

export function AdapterPoolsPanel(props: {
  onChanged?: () => void;
  kind?: 'DB' | 'SPARK';
  sparkPools?: string[];
}): React.ReactElement {
  const { onChanged, kind = 'DB', sparkPools: sparkPoolsProp } = props;
  const title = kind === 'SPARK' ? 'Spark Proxy' : 'DB Proxy';
  const storeTenants = useAppStore((s) => s.tenants);
  const [adapters, setAdapters] = useState<any[] | null>(null);
  const [adaptersErr, setAdaptersErr] = useState<unknown>(null);
  const [fetchedSparkPools, setFetchedSparkPools] = useState<string[]>([]);
  const [capData, setCapData] = useState<CapData | null>(null);
  const [capsErr, setCapsErr] = useState<unknown>(null);
  const aliveRef = useRef(true);

  const effectiveSparkPools = sparkPoolsProp ?? fetchedSparkPools;

  const reloadAdapters = useCallback(
    async (changed = false) => {
      try {
        const [d, sp] = await Promise.all([
          api.get('/api/v1/adapter-groups'),
          kind === 'SPARK' && sparkPoolsProp === undefined
            ? api.get('/api/v1/spark-pools').catch(() => ({ sparkPools: [] }))
            : Promise.resolve(null),
        ]);
        if (!aliveRef.current) return;
        const filtered = (d.adapterGroups || []).filter((a: any) => String(a.kind || 'DB').toUpperCase() === kind);
        setAdapters(filtered);
        if (sp) {
          setFetchedSparkPools((sp.sparkPools || []).map((p: any) => String(p.name)));
        }
        setAdaptersErr(null);
        if (changed && onChanged) onChanged();
      } catch (e) {
        if (!aliveRef.current || isHandledError(e)) return;
        setAdaptersErr(e);
      }
    },
    [onChanged, kind, sparkPoolsProp],
  );

  const reloadCaps = useCallback(async () => {
    try {
      const [c, ag, ds] = await Promise.all([
        api.get('/api/v1/adapter-caps'),
        api.get('/api/v1/adapter-groups'),
        api.get('/api/v1/datasources').catch((e) => {
          if (isHandledError(e)) throw e;
          return null;
        }),
      ]);
      if (!aliveRef.current) return;
      const allGroups = ag.adapterGroups || [];
      const allGroupNames = new Set(allGroups.map((g: any) => g.name));
      const groups = allGroups.filter((a: any) => String(a.kind || 'DB').toUpperCase() === kind);
      const groupNames = new Set(groups.map((g: any) => g.name));
      const caps = (c.adapterCaps || []).filter(
        (x: any) => groupNames.has(x.adapterGroup) || (kind === 'DB' && !allGroupNames.has(x.adapterGroup)),
      );
      setCapData({
        caps,
        groups,
        datasources: (ds && ds.datasources) || [],
      });
      setCapsErr(null);
    } catch (e) {
      if (!aliveRef.current || isHandledError(e)) return;
      setCapsErr(e);
    }
  }, [kind]);

  useEffect(() => {
    aliveRef.current = true;
    void Promise.all([reloadAdapters(false), reloadCaps()]);
    return () => {
      aliveRef.current = false;
    };
  }, [reloadAdapters, reloadCaps]);

  const handleAdaptersMutated = () => {
    void reloadAdapters(true);
    void reloadCaps();
  };

  const coreAdapters = (adapters || []).filter((a) => String(a.entry || 'analytic').toLowerCase() !== 'serving');
  const servingAdapters = (adapters || []).filter((a) => String(a.entry || 'analytic').toLowerCase() === 'serving');

  return (
    <div className="pool-overview-stack">
      <Card
        title={title}
        flush
        actions={
          <Btn
            kind="primary"
            onClick={() =>
              openRegisterAdapterGroupDialog(kind, effectiveSparkPools, storeTenants, handleAdaptersMutated)
            }
          >
            {kind === 'SPARK' ? '登记 Spark Proxy' : '登记 DB Proxy'}
          </Btn>
        }
      >
        {adaptersErr ? (
          <ErrorBlock err={adaptersErr} retry={() => void reloadAdapters(false)} what={title} />
        ) : adapters === null ? (
          <LoadingBlock />
        ) : (
          <AdaptersTable list={coreAdapters} reload={handleAdaptersMutated} kind={kind} />
        )}
      </Card>
      {kind === 'DB' && servingAdapters.length > 0 ? (
        <details className="adv-details">
          <summary>{`高级选项：独立在线入口 DB Proxy（${servingAdapters.length} 个）`}</summary>
          <div className="adv-body">
            <AdaptersTable list={servingAdapters} reload={handleAdaptersMutated} kind={kind} />
          </div>
        </details>
      ) : null}
      <Card
        title={`${title} 单实例并发上限`}
        tipKey="adapterCap"
        flush
        actions={
          <Btn
            kind="primary"
            disabled={!capData || Boolean(capsErr)}
            onClick={() => capData && openCapDialog(null, capData, () => void reloadCaps())}
          >
            新建并发上限
          </Btn>
        }
      >
        {capsErr ? (
          <ErrorBlock err={capsErr} retry={() => void reloadCaps()} what="并发上限" />
        ) : capData === null ? (
          <LoadingBlock />
        ) : (
          <CapsTable data={capData} reload={() => void reloadCaps()} />
        )}
      </Card>
    </div>
  );
}

/* ---------------- 查询安全红线页 ---------------- */

export function QueryGuardsPage(): React.ReactElement {
  const [scope, setScope] = useState('ALL');
  const [tenants, setTenants] = useState<any[]>([]);
  const tenantsRef = useRef<any[]>([]);
  const [ceilingValue, setCeilingValue] = useState<any | null>(null);
  const [ceilingErr, setCeilingErr] = useState<unknown>(null);
  const [guardData, setGuardData] = useState<GuardData | null>(null);
  const [guardsErr, setGuardsErr] = useState<unknown>(null);
  const aliveRef = useRef(true);

  const reloadTenants = useCallback(async () => {
    const tRes = await api.get('/api/v1/tenants').catch(() => null);
    if (!aliveRef.current) return;
    if (tRes && Array.isArray(tRes.tenants)) {
      tenantsRef.current = tRes.tenants;
      setTenants(tRes.tenants);
      setGuardData((prev) => (prev ? { ...prev, tenants: tRes.tenants } : prev));
    }
  }, []);

  const reloadCeiling = useCallback(async () => {
    try {
      const c = await api.get('/api/v1/query-ceiling');
      if (!aliveRef.current) return;
      setCeilingValue(c);
      setCeilingErr(null);
    } catch (e) {
      if (!aliveRef.current || isHandledError(e)) return;
      setCeilingErr(e);
    }
  }, []);

  const reloadGuards = useCallback(async () => {
    try {
      const [g, ds] = await Promise.all([
        api.get('/api/v1/guard-rules'),
        api.get('/api/v1/datasources').catch((e) => {
          if (isHandledError(e)) throw e;
          return null;
        }),
      ]);
      if (!aliveRef.current) return;
      setGuardData({
        rules: g.guardRules || [],
        datasources: (ds && ds.datasources) || [],
        tenants: tenantsRef.current,
      });
      setGuardsErr(null);
    } catch (e) {
      if (!aliveRef.current || isHandledError(e)) return;
      setGuardsErr(e);
    }
  }, []);

  useEffect(() => {
    aliveRef.current = true;
    void (async () => {
      await reloadTenants();
      await Promise.all([reloadCeiling(), reloadGuards()]);
    })();
    return () => {
      aliveRef.current = false;
    };
  }, [reloadTenants, reloadCeiling, reloadGuards]);

  const effectiveScope =
    scope !== 'ALL' && scope !== '*' && !tenants.some((t) => t.id === scope) ? 'ALL' : scope;

  const scopeOptions: SelectOption[] = [
    { value: 'ALL', label: '全部（平台全局 + 全部租户覆盖）' },
    { value: '*', label: '仅看全局默认' },
    ...tenants.map((t) => ({
      value: t.id,
      label: t.id === 'public' ? '租户：公共租户' : `租户：${t.name || t.id}（${t.id}）`,
    })),
  ];

  const renderCeilingContent = (): React.ReactNode => {
    if (ceilingErr) return <ErrorBlock err={ceilingErr} retry={() => void reloadCeiling()} what="单查询上限" />;
    if (!ceilingValue) return <LoadingBlock />;

    const allOverrides: any[] = ceilingValue.tenantCeilings || [];
    const globalRows: KvPair[] = [
      [
        <span>
          平台全局 · 单个 Trino 查询
          <Tip helpKey="queryCeiling" label="单查询上限说明" />
        </span>,
        fmtSec(ceilingValue.trinoMaxRunTimeSec),
      ],
      ['平台全局 · 单个 Spark 查询', fmtSec(ceilingValue.sparkMaxRunTimeSec)],
    ];

    if (effectiveScope !== 'ALL' && effectiveScope !== '*') {
      const tc = allOverrides.find((x) => x.tenant === effectiveScope);
      globalRows.push(
        [
          `${tenantName(effectiveScope)} · Trino 生效`,
          tc && tc.trinoMaxRunTimeSec != null ? (
            <span>
              {fmtSec(tc.trinoMaxRunTimeSec)} <Pill kind="info">租户覆盖</Pill>
            </span>
          ) : (
            <span>
              {fmtSec(ceilingValue.trinoMaxRunTimeSec)} <Pill kind="muted">继承全局</Pill>
            </span>
          ),
        ],
        [
          `${tenantName(effectiveScope)} · Spark 生效`,
          tc && tc.sparkMaxRunTimeSec != null ? (
            <span>
              {fmtSec(tc.sparkMaxRunTimeSec)} <Pill kind="info">租户覆盖</Pill>
            </span>
          ) : (
            <span>
              {fmtSec(ceilingValue.sparkMaxRunTimeSec)} <Pill kind="muted">继承全局</Pill>
            </span>
          ),
        ],
      );
    }

    const shown = effectiveScope === 'ALL' ? allOverrides : allOverrides.filter((r) => r.tenant === effectiveScope);
    const emptyMsg =
      effectiveScope === 'ALL'
        ? '暂未设置租户级单查询上限覆盖，所有租户均沿用平台全局默认。'
        : `${tenantName(effectiveScope)} 暂未设单查询上限覆盖，Trino 与 Spark 均继承平台全局默认。`;

    return (
      <>
        <div style={{ maxWidth: '620px', marginBottom: effectiveScope === '*' ? '0' : '12px' }}>
          <Facts pairs={globalRows} />
        </div>
        {effectiveScope === 'public' ? (
          <Notice kind="info">公共租户统一沿用平台全局单查询上限，不支持单独设置租户覆盖。</Notice>
        ) : effectiveScope !== '*' ? (
          <TenantCeilingsTable
            rows={shown}
            globalCeiling={ceilingValue}
            tenants={tenants}
            emptyMessage={emptyMsg}
            reload={() => void reloadCeiling()}
          />
        ) : null}
      </>
    );
  };

  return (
    <PageLayout title="查询安全红线" crumbs={crumbsFor('query-guards')}>
      <div className="pool-overview-stack">
        <div className="toolbar">
          <div className="toolbar-start">
            <span className="pool-toolbar-label">适用范围</span>
            <select
              className="input"
              aria-label="适用范围"
              value={effectiveScope}
              onChange={(e) => setScope(e.target.value || 'ALL')}
            >
              {scopeOptions.map((o) => (
                <option key={o.value} value={o.value}>
                  {o.label}
                </option>
              ))}
            </select>
          </div>
        </div>

        <Card
          title="单查询最长运行上限"
          tipKey="queryCeiling"
          actions={
            <>
              <Btn
                kind="secondary"
                disabled={!ceilingValue || Boolean(ceilingErr)}
                onClick={() => ceilingValue && openCeilingDialog(ceilingValue, () => void reloadCeiling())}
              >
                编辑全局默认
              </Btn>
              {effectiveScope !== 'public' ? (
                <Btn
                  kind="primary"
                  disabled={!ceilingValue || Boolean(ceilingErr)}
                  onClick={() =>
                    ceilingValue &&
                    openTenantCeilingDialog(null, ceilingValue, tenants, () => void reloadCeiling(), effectiveScope)
                  }
                >
                  新建租户上限
                </Btn>
              ) : null}
            </>
          }
        >
          {renderCeilingContent()}
        </Card>

        <Card
          title="直连库保护规则"
          tipKey="guardPriority"
          flush
          actions={
            <Btn
              kind="primary"
              disabled={!guardData || Boolean(guardsErr)}
              onClick={() => guardData && openGuardPanel(null, guardData, () => void reloadGuards(), effectiveScope)}
            >
              新建直连库保护规则
            </Btn>
          }
        >
          <div style={{ padding: '12px 16px' }}>
            <Notice kind="info">
              未命中自定义规则时，系统兜底默认保护：最长运行 300 秒 · 最多返回 100,000 行 · 最多返回 64 MiB · 单实例并发 10 个。
            </Notice>
          </div>
          {guardsErr ? (
            <ErrorBlock err={guardsErr} retry={() => void reloadGuards()} what="直连库保护规则" />
          ) : guardData === null ? (
            <LoadingBlock />
          ) : (
            <GuardsTable data={guardData} reload={() => void reloadGuards()} scope={effectiveScope} />
          )}
        </Card>
      </div>
    </PageLayout>
  );
}

/* ---------------- 保护上限主页面（兼容旧入口 #/protection） ---------------- */

export default function ProtectionPage(): React.ReactElement {
  const params = useAppStore((s) => s.params);
  const initialTab = params.get('tab') || 'pools';
  const [tab, setTab] = useState(TABS.some((t) => t.id === initialTab) ? initialTab : 'pools');

  const [tenants, setTenants] = useState<any[]>([]);
  const [pools, setPools] = useState<any[] | null>(null);
  const [poolsErr, setPoolsErr] = useState<unknown>(null);

  const [ceilingValue, setCeilingValue] = useState<any | null>(null);
  const [ceilingErr, setCeilingErr] = useState<unknown>(null);

  const [guardData, setGuardData] = useState<GuardData | null>(null);
  const [guardsErr, setGuardsErr] = useState<unknown>(null);

  const [capData, setCapData] = useState<CapData | null>(null);
  const [capsErr, setCapsErr] = useState<unknown>(null);

  const [adapters, setAdapters] = useState<any[] | null>(null);
  const [adaptersErr, setAdaptersErr] = useState<unknown>(null);

  const aliveRef = useRef(true);

  useEffect(() => {
    const raw = params.get('tab') || 'pools';
    setTab(TABS.some((t) => t.id === raw) ? raw : 'pools');
  }, [params]);

  const loadTenants = useCallback(async () => {
    const t = await api.get('/api/v1/tenants').catch((e) => {
      if (isHandledError(e)) throw e;
      return null;
    });
    if (!aliveRef.current) return;
    if (t && Array.isArray(t.tenants)) {
      setTenants(t.tenants);
    }
  }, []);

  const loadPools = useCallback(async () => {
    try {
      const d = await api.get('/api/v1/spark-pools');
      if (!aliveRef.current) return;
      setPools(d.sparkPools || []);
      setPoolsErr(null);
    } catch (e) {
      if (!aliveRef.current || isHandledError(e)) return;
      setPoolsErr(e);
    }
  }, []);

  const loadCeiling = useCallback(async () => {
    try {
      const c = await api.get('/api/v1/query-ceiling');
      if (!aliveRef.current) return;
      setCeilingValue(c);
      setCeilingErr(null);
    } catch (e) {
      if (!aliveRef.current || isHandledError(e)) return;
      setCeilingErr(e);
    }
  }, []);

  const loadGuards = useCallback(async () => {
    try {
      const [g, ds, t] = await Promise.all([
        api.get('/api/v1/guard-rules'),
        api.get('/api/v1/datasources').catch((e) => {
          if (isHandledError(e)) throw e;
          return null;
        }),
        api.get('/api/v1/tenants').catch((e) => {
          if (isHandledError(e)) throw e;
          return null;
        }),
      ]);
      if (!aliveRef.current) return;
      const tList = (t && t.tenants) || [];
      if (tList.length) setTenants(tList);
      setGuardData({
        rules: g.guardRules || [],
        datasources: (ds && ds.datasources) || [],
        tenants: tList,
      });
      setGuardsErr(null);
    } catch (e) {
      if (!aliveRef.current || isHandledError(e)) return;
      setGuardsErr(e);
    }
  }, []);

  const loadCaps = useCallback(async () => {
    try {
      const [c, ag, ds] = await Promise.all([
        api.get('/api/v1/adapter-caps'),
        api.get('/api/v1/adapter-groups'),
        api.get('/api/v1/datasources').catch((e) => {
          if (isHandledError(e)) throw e;
          return null;
        }),
      ]);
      if (!aliveRef.current) return;
      setCapData({
        caps: c.adapterCaps || [],
        groups: ag.adapterGroups || [],
        datasources: (ds && ds.datasources) || [],
      });
      setCapsErr(null);
    } catch (e) {
      if (!aliveRef.current || isHandledError(e)) return;
      setCapsErr(e);
    }
  }, []);

  const loadAdapters = useCallback(async () => {
    try {
      const d = await api.get('/api/v1/adapter-groups');
      if (!aliveRef.current) return;
      setAdapters(d.adapterGroups || []);
      setAdaptersErr(null);
    } catch (e) {
      if (!aliveRef.current || isHandledError(e)) return;
      setAdaptersErr(e);
    }
  }, []);

  useEffect(() => {
    aliveRef.current = true;
    void Promise.all([loadTenants(), loadPools(), loadCeiling(), loadGuards(), loadCaps(), loadAdapters()]);
    return () => {
      aliveRef.current = false;
    };
  }, [loadTenants, loadPools, loadCeiling, loadGuards, loadCaps, loadAdapters]);

  const allCapGroupNames = new Set((capData?.groups || []).map((g) => g.name));
  const dbCapGroups = (capData?.groups || []).filter((g) => String(g.kind || 'DB').toUpperCase() === 'DB');
  const dbCapGroupNames = new Set(dbCapGroups.map((g) => g.name));
  const dbCapData: CapData | null = capData
    ? {
        ...capData,
        groups: dbCapGroups,
        caps: capData.caps.filter(
          (x) => dbCapGroupNames.has(x.adapterGroup) || !allCapGroupNames.has(x.adapterGroup),
        ),
      }
    : null;

  const renderTabActions = (): React.ReactNode => {
    if (tab === 'pools') {
      return (
        <>
          <Btn kind="secondary" onClick={() => openProbeDialog()}>
            连通探测
          </Btn>
          <Btn kind="primary" onClick={() => openPoolDialog(null, () => void loadPools())}>
            新建 Spark Engine
          </Btn>
        </>
      );
    }
    if (tab === 'ceiling') {
      return (
        <>
          <Btn
            kind="secondary"
            disabled={!ceilingValue || Boolean(ceilingErr)}
            onClick={() => ceilingValue && openCeilingDialog(ceilingValue, () => void loadCeiling())}
          >
            编辑全局默认
          </Btn>
          <Btn
            kind="primary"
            disabled={!ceilingValue || Boolean(ceilingErr)}
            onClick={() =>
              ceilingValue && openTenantCeilingDialog(null, ceilingValue, tenants, () => void loadCeiling(), 'ALL')
            }
          >
            新建租户上限
          </Btn>
        </>
      );
    }
    if (tab === 'guards') {
      return (
        <Btn
          kind="primary"
          disabled={!guardData || Boolean(guardsErr)}
          onClick={() => guardData && openGuardPanel(null, guardData, () => void loadGuards())}
        >
          新建直连库保护规则
        </Btn>
      );
    }
    return null;
  };

  return (
    <PageLayout
      title="保护上限"
      desc="管理平台单查询超时、直连库保护规则及资源池保护上限。"
      crumbs={crumbsFor('protection')}
    >
      <div className="tab-bar">
        <Tabs
          items={TABS}
          active={tab}
          label="保护上限分类"
          onSelect={(id) => {
            setTab(id);
            replaceParams({ tab: id === 'pools' ? null : id });
          }}
        />
        <div className="tab-actions">{renderTabActions()}</div>
      </div>

      <div className="tab-panel" role="tabpanel" hidden={tab !== 'pools'}>
        {poolsErr ? (
          <ErrorBlock err={poolsErr} retry={() => void loadPools()} what="Spark Engine" />
        ) : pools === null ? (
          <LoadingBlock />
        ) : (
          <PoolsTable list={pools} reload={() => void loadPools()} />
        )}
        <div style={{ marginTop: '16px' }}>
          <AdapterPoolsPanel
            kind="SPARK"
            sparkPools={(pools || []).map((p) => String(p.name))}
            onChanged={() => void loadPools()}
          />
        </div>
      </div>

      <div className="tab-panel" role="tabpanel" hidden={tab !== 'ceiling'}>
        {ceilingErr ? (
          <ErrorBlock err={ceilingErr} retry={() => void loadCeiling()} what="单查询上限" />
        ) : ceilingValue === null ? (
          <LoadingBlock />
        ) : (
          <>
            <div style={{ maxWidth: '560px', marginBottom: '12px' }}>
              <Facts
                pairs={[
                  [
                    <span>
                      单个 Trino 查询最长运行
                      <Tip helpKey="queryCeiling" label="单查询上限说明" />
                    </span>,
                    fmtSec(ceilingValue.trinoMaxRunTimeSec),
                  ],
                  ['单个 Spark 查询最长运行', fmtSec(ceilingValue.sparkMaxRunTimeSec)],
                ]}
              />
            </div>
            <TenantCeilingsTable
              rows={ceilingValue.tenantCeilings || []}
              globalCeiling={ceilingValue}
              tenants={tenants}
              emptyMessage="暂未设置租户级单查询上限覆盖，所有租户均沿用平台全局默认。"
              reload={() => void loadCeiling()}
            />
          </>
        )}
      </div>

      <div className="tab-panel" role="tabpanel" hidden={tab !== 'guards'}>
        <p className="tab-intro">MySQL、ClickHouse、Doris 等直连数据库的单查询保护上限。</p>
        <div style={{ marginBottom: '12px' }}>
          <Notice kind="info">
            未命中自定义规则时，系统兜底默认保护：最长运行 300 秒 · 最多返回 100,000 行 · 最多返回 64 MiB · 单实例并发 10 个。
          </Notice>
        </div>
        {guardsErr ? (
          <ErrorBlock err={guardsErr} retry={() => void loadGuards()} what="直连库保护规则" />
        ) : guardData === null ? (
          <LoadingBlock />
        ) : (
          <GuardsTable data={guardData} reload={() => void loadGuards()} />
        )}
      </div>

      <div className="tab-panel" role="tabpanel" hidden={tab !== 'adapters'}>
        <Section
          title="DB Proxy"
          actions={
            <Btn
              kind="primary"
              onClick={() =>
                openRegisterAdapterGroupDialog('DB', [], tenants, () => {
                  void loadAdapters();
                  void loadCaps();
                })
              }
            >
              登记 DB Proxy
            </Btn>
          }
        >
          {adaptersErr ? (
            <ErrorBlock err={adaptersErr} retry={() => void loadAdapters()} what="DB Proxy" />
          ) : adapters === null ? (
            <LoadingBlock />
          ) : (
            <AdaptersTable
              list={adapters.filter((a) => String(a.kind || 'DB').toUpperCase() === 'DB')}
              reload={() => {
                void loadAdapters();
                void loadCaps();
              }}
              kind="DB"
            />
          )}
        </Section>
        <Section
          title="DB Proxy 单实例并发上限"
          tipKey="adapterCap"
          actions={
            <Btn
              kind="primary"
              disabled={!dbCapData || Boolean(capsErr)}
              onClick={() => dbCapData && openCapDialog(null, dbCapData, () => void loadCaps())}
            >
              新建并发上限
            </Btn>
          }
        >
          {capsErr ? (
            <ErrorBlock err={capsErr} retry={() => void loadCaps()} what="并发上限" />
          ) : dbCapData === null ? (
            <LoadingBlock />
          ) : (
            <CapsTable data={dbCapData} reload={() => void loadCaps()} />
          )}
        </Section>
      </div>
    </PageLayout>
  );
}
