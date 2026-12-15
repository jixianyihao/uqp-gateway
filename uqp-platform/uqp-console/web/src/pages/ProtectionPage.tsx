import React, { useCallback, useEffect, useId, useRef, useState } from 'react';
import { api, reportError } from '../api/client';
import { DataTable } from '../components/DataTable';
import {
  DurationInput,
  Field,
  FormSheet,
  NumberInput,
  initDurationState,
  parseNumText,
  readDurationSeconds,
  validateNum,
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
  Status,
  type KvPair,
} from '../components/Primitives';
import { MoreMenu, Tip } from '../components/Tip';
import { fmtNum, fmtSec } from '../lib/format';
import { SPARK_CONNECT_LIMIT } from '../lib/help';
import { crumbsFor } from '../lib/nav';
import { enc, navHref } from '../lib/url';
import {
  confirmAction,
  effect,
  openModal,
  tenantName,
  toast,
  useAppStore,
  type SheetContext,
} from '../store/appStore';

const POOL_RE = /^[a-z0-9][a-z0-9_-]{1,63}$/;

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
      empty={<EmptyContent message="尚未登记 Spark Engine。" />}
      columns={[
        {
          label: 'Spark Engine',
          render: (p) => <NameCell name={p.name} onOpen={() => open(p)} ariaLabel={`编辑 Spark Engine ${p.name}`} />,
        },
        {
          label: '登记并发上限',
          tip: 'sparkPool',
          num: true,
          render: (p) => <PoolLimitText value={p.maxConcurrency} />,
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
      doneText="已保存 Spark 资源池登记，Workspace 配置未变"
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
        label="登记并发上限"
        htmlFor={concId}
        tipKey="sparkPool"
        required
        hint={`0 表示登记为不限。保存后不会调整 Workspace 的并发上限。${SPARK_CONNECT_LIMIT}`}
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
    toast('已删除 Spark 资源池登记');
    reload();
  } catch (e) {
    reportError(e, { IN_USE: '该 Spark Engine 仍被引用，请先解除关联后再删除。' });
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
        label="Spark 登记时限（实际时限由执行端控制）"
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
        label="Spark 登记时限（实际时限由执行端控制）"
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
    message: '删除后，该租户的 Trino 和 Spark 单查询上限将恢复为平台默认值。',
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
        label: 'Spark 登记时限',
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
        <p className="tab-intro">资源池登记和地址探测不会切换 Workspace 的 Spark Connect 连接。{SPARK_CONNECT_LIMIT}</p>
        {err ? (
          <ErrorBlock err={err} retry={() => void reload(false)} what="Spark Engine" />
        ) : pools === null ? (
          <LoadingBlock text="正在读取 Spark Engine…" />
        ) : (
          <PoolsTable list={pools} reload={() => void reload(true)} />
        )}
      </Card>
    </div>
  );
}

/* ---------------- 查询安全红线页 ---------------- */

export function QueryGuardsPage(): React.ReactElement {
  const [scope, setScope] = useState('ALL');
  const [tenants, setTenants] = useState<any[]>([]);
  const [ceilingValue, setCeilingValue] = useState<any | null>(null);
  const [ceilingErr, setCeilingErr] = useState<unknown>(null);
  const aliveRef = useRef(true);

  const reloadTenants = useCallback(async () => {
    const tRes = await api.get('/api/v1/tenants').catch(() => null);
    if (!aliveRef.current) return;
    if (tRes && Array.isArray(tRes.tenants)) {
      setTenants(tRes.tenants);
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

  useEffect(() => {
    aliveRef.current = true;
    void reloadTenants();
    void reloadCeiling();
    return () => {
      aliveRef.current = false;
    };
  }, [reloadTenants, reloadCeiling]);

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
      ['平台全局 · Spark 登记时限', fmtSec(ceilingValue.sparkMaxRunTimeSec)],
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
          `${tenantName(effectiveScope)} · Spark 配置`,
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
    <PageLayout
      title="查询安全红线"
      desc="Trino 查询通过网关执行。Spark 任务由 Workspace 单独提交，实际运行时限由执行端控制。"
      crumbs={crumbsFor('query-guards')}
    >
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
      </div>
    </PageLayout>
  );
}

// 旧书签仅跳转到现有管理入口，无需获取配置数据。
export default function ProtectionPage(): null {
  const tab = useAppStore((s) => s.params.get('tab'));
  useEffect(() => {
    const href = tab === 'adapters'
      ? navHref('resources')
      : !tab || tab === 'pools'
        ? navHref('resources', 'spark')
        : navHref('query-guards');
    window.location.replace(href);
  }, [tab]);
  return null;
}
