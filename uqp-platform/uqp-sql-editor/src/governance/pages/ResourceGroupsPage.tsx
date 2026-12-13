// 资源组：列表、Google Cloud Console 风格分引擎编辑面板、只读生效上限视图与内联租户筛选。
// 每个资源组属于一个租户；Trino 路由组和 Spark Engine 只能选这个租户允许清单里的。

import React, { useCallback, useEffect, useId, useMemo, useRef, useState } from 'react';
import { ApiError, api, reportError } from '../api/client';
import { DataTable } from '../components/DataTable';
import {
  ByteInput,
  DurationInput,
  Field,
  FormSheet,
  NumberInput,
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
  Kv,
  Lines,
  LoadingBlock,
  NameCell,
  PageLayout,
  Pill,
  RowActions,
  Status,
  Tag,
  Toolbar,
  VipPill,
} from '../components/Primitives';
import { MoreMenu, Tip } from '../components/Tip';
import { fmtBytes, fmtConcLimit, fmtLimitSec, fmtQuota, fmtSec } from '../lib/format';
import { helpText } from '../lib/help';
import { crumbsFor } from '../lib/nav';
import { enc, query } from '../lib/url';
import {
  confirmAction,
  defaultTenant,
  effect,
  go,
  openPanel,
  showTenantColumn,
  tenantChoices,
  tenantName,
  tenantQuery,
  toast,
  useAppStore,
  type SheetContext,
} from '../store/appStore';

/** 用量上限的四行：全组字段和每个账号字段。 */
export const USAGE_LIMITS = [
  { label: '今日 Trino CPU 时长', group: 'cpu1dSec', account: 'accountCpu1dSec' },
  { label: '近 7 天 Trino CPU 时长', group: 'cpu7dSec', account: 'accountCpu7dSec' },
  { label: '今日 Spark 占池时长', group: 'spark1dSec', account: 'accountSpark1dSec' },
  { label: '近 7 天 Spark 占池时长', group: 'spark7dSec', account: 'accountSpark7dSec' },
] as const;

const TRINO_USAGE_LIMITS = [
  { label: '今日 CPU 时长', fullLabel: '今日 Trino CPU 时长', group: 'cpu1dSec', account: 'accountCpu1dSec' },
  { label: '近 7 天 CPU 时长', fullLabel: '近 7 天 Trino CPU 时长', group: 'cpu7dSec', account: 'accountCpu7dSec' },
] as const;

const SPARK_USAGE_LIMITS = [
  { label: '今日占池时长', fullLabel: '今日 Spark 占池时长', group: 'spark1dSec', account: 'accountSpark1dSec' },
  { label: '近 7 天占池时长', fullLabel: '近 7 天 Spark 占池时长', group: 'spark7dSec', account: 'accountSpark7dSec' },
] as const;

const TRINO_ADV_FIELDS = [
  'trinoMaxRunTimeSec',
  'trinoMaxCpuTimeSec',
  'trinoMaxScanBytes',
  'trinoMaxMemoryBytes',
] as const;

const NAME_RE = /^[a-z0-9_]{2,64}$/;
const isNil = (v: unknown): v is null | undefined => v === null || v === undefined;

/** 字节输入框旁给出人读的换算，避免出现 4882812500 KiB 这种原始值。 */
function byteHint(st: ByteState): string | undefined {
  const v = readByteValue(st);
  return v === null || !Number.isFinite(v) ? undefined : `约 ${fmtBytes(v)}`;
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

/** Trino 路由组和 Spark Engine 的选项：只能选租户允许清单里的。 */
function targetOptions(tenant: any, kind: 'trino' | 'spark'): SelectOption[] {
  const list: string[] = (tenant && (kind === 'trino' ? tenant.trinoGroups : tenant.sparkPools)) || [];
  return list.map((x) => ({ value: x, label: x }));
}

function fmtShortConc(v: unknown): React.ReactNode {
  if (isNil(v) || Number(v) === 0) return <span className="muted">不限</span>;
  return Number(v).toLocaleString('zh-CN');
}

function fmtSummaryConc(text: string): string {
  const s = text.trim();
  if (!s || s === '0') return '不限';
  return s;
}

/** 表格与摘要中统一使用的分引擎并发紧凑视图（Trino / Spark / DB，显示 全组 / 单账号）。 */
export const EngineConcStack: React.FC<{ rg: any }> = ({ rg }) => {
  const trinoG = rg.trinoMaxConcurrency ?? rg.maxConcurrency;
  const trinoA = rg.trinoMaxConcurrencyPerAccount ?? rg.maxConcurrencyPerAccount;
  const sparkG = rg.sparkMaxConcurrency ?? rg.maxConcurrency;
  const sparkA = rg.sparkMaxConcurrencyPerAccount ?? rg.maxConcurrencyPerAccount;
  const dbG = rg.dbMaxConcurrency ?? rg.maxConcurrency;
  const dbA = rg.dbMaxConcurrencyPerAccount ?? rg.maxConcurrencyPerAccount;

  return (
    <div className="conc-stack" title="全组并发 / 每个账号并发">
      <div className="conc-line">
        <span className="conc-dot is-trino" aria-hidden="true" />
        <span className="conc-engine">Trino</span>
        <span className="conc-val">
          {fmtShortConc(trinoG)}
          <span className="conc-sep">/</span>
          {fmtShortConc(trinoA)}
        </span>
      </div>
      {rg.sparkPool ? (
        <div className="conc-line">
          <span className="conc-dot is-spark" aria-hidden="true" />
          <span className="conc-engine">Spark</span>
          <span className="conc-val">
            {fmtShortConc(sparkG)}
            <span className="conc-sep">/</span>
            {fmtShortConc(sparkA)}
          </span>
        </div>
      ) : (
        <div className="conc-line">
          <span className="conc-dot is-muted" aria-hidden="true" />
          <span className="conc-engine">Spark</span>
          <span className="muted">禁用</span>
        </div>
      )}
      <div className="conc-line">
        <span className="conc-dot is-db" aria-hidden="true" />
        <span className="conc-engine">DB</span>
        <span className="conc-val">
          {fmtShortConc(dbG)}
          <span className="conc-sep">/</span>
          {fmtShortConc(dbA)}
        </span>
      </div>
    </div>
  );
};

function meterCell(g: any, d1: string, d7: string): React.ReactNode {
  if (isNil(g[d1]) && isNil(g[d7])) return <span className="muted">不限</span>;
  const line = (name: string, v: unknown) => (
    <div className="nowrap">
      {`${name} `}
      {isNil(v) ? <span className="muted">不限</span> : fmtLimitSec(v)}
    </div>
  );
  return (
    <>
      {line('今天', g[d1])}
      {line('近 7 天', g[d7])}
    </>
  );
}

function concCell(g: any): React.ReactNode {
  return <EngineConcStack rg={g} />;
}

function routeCell(g: any): React.ReactNode {
  return (
    <>
      {g.trinoGroup ? (
        <div className="nowrap">{`Trino 路由组 ${g.trinoGroup}`}</div>
      ) : (
        <div>
          <Status kind="error">未选 Trino 路由组</Status>
        </div>
      )}
      {g.sparkPool ? (
        <div className="nowrap">{`Spark Engine ${g.sparkPool}`}</div>
      ) : (
        <div className="muted">不可使用 Spark</div>
      )}
    </>
  );
}

async function removeGroup(g: any, reload: () => void, sheet?: SheetContext): Promise<void> {
  const ok = await confirmAction({
    title: `删除资源组 ${g.name}？`,
    message: '删除后不能恢复。',
    confirmText: '删除',
  });
  if (!ok) return;
  try {
    await api.del(`/api/v1/resource-groups/${enc(g.name)}`);
    if (sheet) {
      sheet.markClean();
      sheet.close();
    }
    toast(effect('已删除'));
    reload();
  } catch (e) {
    reportError(e, { IN_USE: '先改掉用到它的分组规则，或提前结束相关的临时提额，再删除。' });
  }
}

/** 一个资源组的全部上限，给只读查看和分组规则试算用。 */
export const LimitsView: React.FC<{ rg: any }> = ({ rg }) => {
  const hasSpark = Boolean(rg.sparkPool);
  const rows = [
    {
      name: 'Trino Engine 并发',
      group: fmtConcLimit(rg.trinoMaxConcurrency ?? rg.maxConcurrency),
      account: fmtConcLimit(rg.trinoMaxConcurrencyPerAccount ?? rg.maxConcurrencyPerAccount),
    },
    {
      name: 'Spark Engine 并发',
      group: hasSpark ? fmtConcLimit(rg.sparkMaxConcurrency ?? rg.maxConcurrency) : '未启用',
      account: hasSpark ? fmtConcLimit(rg.sparkMaxConcurrencyPerAccount ?? rg.maxConcurrencyPerAccount) : '未启用',
    },
    {
      name: 'DB Proxy 并发',
      group: fmtConcLimit(rg.dbMaxConcurrency ?? rg.maxConcurrency),
      account: fmtConcLimit(rg.dbMaxConcurrencyPerAccount ?? rg.maxConcurrencyPerAccount),
    },
    ...USAGE_LIMITS.map((r) => ({
      name: r.label,
      group: fmtLimitSec(rg[r.group]),
      account: fmtLimitSec(rg[r.account]),
    })),
  ];
  return (
    <div>
      <DataTable
        caption="生效上限"
        rows={rows}
        rowKey={(r) => r.name}
        columns={[
          { label: '上限', key: 'name' },
          { label: '全组', key: 'group' },
          { label: '每个账号', key: 'account' },
        ]}
      />
      <div style={{ marginTop: '12px' }}>
        <Kv
          compact
          pairs={[
            [
              '单个 Trino 查询',
              <Lines
                items={[
                  `最长运行 ${isNil(rg.trinoMaxRunTimeSec) ? '按平台上限' : fmtSec(rg.trinoMaxRunTimeSec)}`,
                  `CPU ${isNil(rg.trinoMaxCpuTimeSec) ? '不限' : fmtSec(rg.trinoMaxCpuTimeSec)} · 扫描 ${
                    isNil(rg.trinoMaxScanBytes) ? '不限' : fmtBytes(rg.trinoMaxScanBytes)
                  } · 内存 ${isNil(rg.trinoMaxMemoryBytes) ? '不限' : fmtBytes(rg.trinoMaxMemoryBytes)}`,
                ]}
              />,
            ],
            ['单个 Spark 查询', `最长运行 ${isNil(rg.sparkMaxRunTimeSec) ? '按平台上限' : fmtSec(rg.sparkMaxRunTimeSec)}`],
            ['Trino 路由组', rg.trinoGroup || <Status kind="error">未选，Trino 查询会被拒绝</Status>],
            ['Spark Engine', rg.sparkPool || '未指定（不可使用 Spark）'],
          ]}
        />
      </div>
    </div>
  );
};

/* ---------------- 资源组编辑面板（Google Cloud Console 风格分引擎卡片） ---------------- */

interface OpenResourceGroupOpts {
  onSaved?: () => void;
  presetTenant?: string;
  tenantId?: string | null;
  title?: string | null;
}

const ResourceGroupForm: React.FC<{
  sheet: SheetContext;
  rg: any | null;
  tenants: Record<string, any>;
  prefillTenant: string | null;
  onSaved?: () => void;
}> = ({ sheet, rg, tenants, prefillTenant, onSaved }) => {
  const platformAdmin = useAppStore((s) => s.platformAdmin);
  const isNew = !rg;
  const initTenantId = isNew ? prefillTenant || defaultTenant() : rg.tenant;
  const firstOf = (tid: string, kind: 'trino' | 'spark'): string => {
    const o = targetOptions(tenants[tid], kind);
    return o.length ? o[0].value : '';
  };

  const nameId = useId();
  const tenantIdEl = useId();
  const trinoGroupId = useId();
  const sparkPoolId = useId();
  const trinoConcId = useId();
  const trinoConcAcctId = useId();
  const sparkConcId = useId();
  const sparkConcAcctId = useId();
  const dbConcId = useId();
  const dbConcAcctId = useId();
  const trinoRunId = useId();
  const trinoCpuId = useId();
  const trinoScanId = useId();
  const trinoMemId = useId();
  const sparkRunId = useId();
  const isDefaultId = useId();

  const initConc = (engineVal: unknown, legacyVal: unknown, defaultVal: number): string => {
    const v = rg ? (engineVal ?? legacyVal) : defaultVal;
    return isNil(v) || Number(v) === 0 ? '' : String(v);
  };

  const [name, setName] = useState('');
  const [tenantId, setTenantId] = useState<string>(initTenantId);

  const [trinoMaxConcText, setTrinoMaxConcText] = useState<string>(() =>
    initConc(rg?.trinoMaxConcurrency, rg?.maxConcurrency, 10),
  );
  const [trinoMaxConcAcctText, setTrinoMaxConcAcctText] = useState<string>(() =>
    initConc(rg?.trinoMaxConcurrencyPerAccount, rg?.maxConcurrencyPerAccount, 3),
  );
  const [sparkMaxConcText, setSparkMaxConcText] = useState<string>(() =>
    initConc(rg?.sparkMaxConcurrency, rg?.maxConcurrency, 10),
  );
  const [sparkMaxConcAcctText, setSparkMaxConcAcctText] = useState<string>(() =>
    initConc(rg?.sparkMaxConcurrencyPerAccount, rg?.maxConcurrencyPerAccount, 3),
  );
  const [dbMaxConcText, setDbMaxConcText] = useState<string>(() =>
    initConc(rg?.dbMaxConcurrency, rg?.maxConcurrency, 10),
  );
  const [dbMaxConcAcctText, setDbMaxConcAcctText] = useState<string>(() =>
    initConc(rg?.dbMaxConcurrencyPerAccount, rg?.maxConcurrencyPerAccount, 3),
  );

  const [usageDurs, setUsageDurs] = useState<Record<string, DurationState>>(() => {
    const init: Record<string, DurationState> = {};
    for (const row of USAGE_LIMITS) {
      init[row.group] = initDurationState(rg ? rg[row.group] : null, ['s', 'm', 'h'], 'h');
      init[row.account] = initDurationState(rg ? rg[row.account] : null, ['s', 'm', 'h'], 'h');
    }
    return init;
  });

  const [trinoGroup, setTrinoGroup] = useState<string>(() =>
    rg ? rg.trinoGroup || '' : firstOf(initTenantId, 'trino'),
  );
  const [sparkPool, setSparkPool] = useState<string>(() =>
    rg ? rg.sparkPool || '' : firstOf(initTenantId, 'spark'),
  );
  const [isDefault, setIsDefault] = useState(false);

  const [trinoRunDur, setTrinoRunDur] = useState<DurationState>(() =>
    initDurationState(rg ? rg.trinoMaxRunTimeSec : null, ['s', 'm', 'h'], 'm'),
  );
  const [trinoCpuDur, setTrinoCpuDur] = useState<DurationState>(() =>
    initDurationState(rg ? rg.trinoMaxCpuTimeSec : null, ['s', 'm', 'h'], 'm'),
  );
  const [trinoScanBytes, setTrinoScanBytes] = useState<ByteState>(() =>
    initByteState(rg ? rg.trinoMaxScanBytes : null, 'GiB'),
  );
  const [trinoMemBytes, setTrinoMemBytes] = useState<ByteState>(() =>
    initByteState(rg ? rg.trinoMaxMemoryBytes : null, 'MiB'),
  );
  const [sparkRunDur, setSparkRunDur] = useState<DurationState>(() =>
    initDurationState(rg ? rg.sparkMaxRunTimeSec : null, ['s', 'm', 'h'], 'h'),
  );

  const [trinoAdvOpen, setTrinoAdvOpen] = useState<boolean>(() =>
    Boolean(
      rg &&
        (!isNil(rg.trinoMaxRunTimeSec) ||
          !isNil(rg.trinoMaxCpuTimeSec) ||
          !isNil(rg.trinoMaxScanBytes) ||
          !isNil(rg.trinoMaxMemoryBytes)),
    ),
  );
  const [sparkAdvOpen, setSparkAdvOpen] = useState<boolean>(() =>
    Boolean(rg && !isNil(rg.sparkMaxRunTimeSec)),
  );

  const [errors, setErrors] = useState<Record<string, string | null>>({});

  const tenantOptList = withCurrentOption([{ value: '', label: '请选择' }, ...tenantChoices()], tenantId);
  const activeTenant = tenants[tenantId];
  const trinoOpts = withCurrentOption(
    [{ value: '', label: '请选择' }, ...targetOptions(activeTenant, 'trino')],
    trinoGroup,
  );
  const sparkOpts = withCurrentOption(
    [{ value: '', label: '不指定（不可使用 Spark）' }, ...targetOptions(activeTenant, 'spark')],
    sparkPool,
  );

  const hasZeroTrinoUsage = TRINO_USAGE_LIMITS.some(
    (r) => readDurationSeconds(usageDurs[r.group]) === 0 || readDurationSeconds(usageDurs[r.account]) === 0,
  );
  const hasZeroSparkUsage =
    Boolean(sparkPool) &&
    SPARK_USAGE_LIMITS.some(
      (r) => readDurationSeconds(usageDurs[r.group]) === 0 || readDurationSeconds(usageDurs[r.account]) === 0,
    );

  const trinoAdvCount = [
    trinoRunDur.text.trim(),
    trinoCpuDur.text.trim(),
    trinoScanBytes.text.trim(),
    trinoMemBytes.text.trim(),
  ].filter(Boolean).length;
  const sparkAdvCount = sparkRunDur.text.trim() ? 1 : 0;

  const showDefaultToggle = !(rg && rg.isDefault) && platformAdmin;
  const effectiveIsDefault = Boolean((rg && rg.isDefault) || isDefault);

  const clearErr = (...keys: string[]) => {
    if (keys.some((k) => Boolean(errors[k]))) {
      setErrors((prev) => {
        const next = { ...prev };
        for (const k of keys) next[k] = null;
        return next;
      });
    }
  };

  return (
    <FormSheet
      sheet={sheet}
      kind="panel"
      fieldForCode={{ NOT_YOUR_TENANT: 'tenant', NAME_TAKEN: 'name' }}
      remove={
        rg
          ? {
              label: '删除资源组',
              disabled: rg.isDefault ? '默认资源组不能删' : null,
              onClick: () => void removeGroup(rg, () => onSaved?.(), sheet),
            }
          : null
      }
      onValidate={() => {
        const next: Record<string, string | null> = {};
        if (isNew) {
          const trimmed = name.trim();
          if (!trimmed) next.name = '请填写。';
          else if (!NAME_RE.test(trimmed)) next.name = '要用 2–64 位小写字母、数字、下划线。';
          if (!tenantId) next.tenant = '请选择。';
        }

        const validateConcPair = (
          groupField: string,
          groupText: string,
          acctField: string,
          acctText: string,
        ) => {
          const gv = parseNumText(groupText, true);
          const gErr = validateNum(gv, { integer: true, min: 0 });
          if (gErr) next[groupField] = gErr;

          const av = parseNumText(acctText, true);
          const aErr = validateNum(av, { integer: true, min: 0 });
          if (aErr) next[acctField] = aErr;

          if (!gErr && !aErr && gv !== null && av !== null && gv > 0 && av > 0 && av > gv) {
            next[acctField] = '每个账号并发不能大于全组并发。';
          }
        };

        validateConcPair(
          'trinoMaxConcurrency',
          trinoMaxConcText,
          'trinoMaxConcurrencyPerAccount',
          trinoMaxConcAcctText,
        );
        if (sparkPool) {
          validateConcPair(
            'sparkMaxConcurrency',
            sparkMaxConcText,
            'sparkMaxConcurrencyPerAccount',
            sparkMaxConcAcctText,
          );
        }
        validateConcPair('dbMaxConcurrency', dbMaxConcText, 'dbMaxConcurrencyPerAccount', dbMaxConcAcctText);

        for (const row of TRINO_USAGE_LIMITS) {
          const ge = checkDuration(usageDurs[row.group], { min: 0 });
          if (ge) next[row.group] = ge;
          const ae = checkDuration(usageDurs[row.account], { min: 0 });
          if (ae) next[row.account] = ae;
        }
        if (sparkPool) {
          for (const row of SPARK_USAGE_LIMITS) {
            const ge = checkDuration(usageDurs[row.group], { min: 0 });
            if (ge) next[row.group] = ge;
            const ae = checkDuration(usageDurs[row.account], { min: 0 });
            if (ae) next[row.account] = ae;
          }
        }

        if (!trinoGroup) next.trinoGroup = '请选择。';

        let hasTrinoAdvErr = false;
        const trErr = checkDuration(trinoRunDur, { min: 1 });
        if (trErr) {
          next.trinoMaxRunTimeSec = trErr;
          hasTrinoAdvErr = true;
        }
        const tcErr = checkDuration(trinoCpuDur, { min: 1 });
        if (tcErr) {
          next.trinoMaxCpuTimeSec = tcErr;
          hasTrinoAdvErr = true;
        }
        const tsErr = checkBytes(trinoScanBytes, { min: 1 });
        if (tsErr) {
          next.trinoMaxScanBytes = tsErr;
          hasTrinoAdvErr = true;
        }
        const tmErr = checkBytes(trinoMemBytes, { min: 1 });
        if (tmErr) {
          next.trinoMaxMemoryBytes = tmErr;
          hasTrinoAdvErr = true;
        }
        if (hasTrinoAdvErr) setTrinoAdvOpen(true);

        if (sparkPool) {
          const srErr = checkDuration(sparkRunDur, { min: 1 });
          if (srErr) {
            next.sparkMaxRunTimeSec = srErr;
            setSparkAdvOpen(true);
          }
        }

        setErrors(next);
        return { fieldErrors: next };
      }}
      onApiFieldError={(field, msg) => {
        const rendered = new Set<string>([
          'trinoGroup',
          'sparkPool',
          'trinoMaxConcurrency',
          'trinoMaxConcurrencyPerAccount',
          'dbMaxConcurrency',
          'dbMaxConcurrencyPerAccount',
          ...TRINO_ADV_FIELDS,
          ...TRINO_USAGE_LIMITS.flatMap((r) => [r.group, r.account]),
        ]);
        if (sparkPool) {
          rendered.add('sparkMaxConcurrency');
          rendered.add('sparkMaxConcurrencyPerAccount');
          rendered.add('sparkMaxRunTimeSec');
          for (const r of SPARK_USAGE_LIMITS) {
            rendered.add(r.group);
            rendered.add(r.account);
          }
        }
        if (isNew) {
          rendered.add('name');
          rendered.add('tenant');
        }
        if (showDefaultToggle) {
          rendered.add('isDefault');
        }
        if (!rendered.has(field)) return false;
        if ((TRINO_ADV_FIELDS as readonly string[]).includes(field)) {
          setTrinoAdvOpen(true);
        }
        if (field === 'sparkMaxRunTimeSec') {
          setSparkAdvOpen(true);
        }
        setErrors((prev) => ({ ...prev, [field]: msg }));
        return true;
      }}
      onSubmit={async () => {
        // 并发留空表示不限：写入 0 表示显式不限；原来就是空且无旧值时保持 null 避免冗余变更。
        const concVal = (text: string, origEngine: unknown, origLegacy: unknown): number | null => {
          const x = parseNumText(text, true);
          if (x !== null && x !== undefined) return x;
          if (rg && isNil(origEngine) && (isNil(origLegacy) || Number(origLegacy) === 0)) return null;
          return 0;
        };

        const trinoConc = concVal(trinoMaxConcText, rg?.trinoMaxConcurrency, rg?.maxConcurrency);
        const trinoConcAcct = concVal(
          trinoMaxConcAcctText,
          rg?.trinoMaxConcurrencyPerAccount,
          rg?.maxConcurrencyPerAccount,
        );
        const sparkConc = sparkPool
          ? concVal(sparkMaxConcText, rg?.sparkMaxConcurrency, rg?.maxConcurrency)
          : rg && isNil(rg.sparkMaxConcurrency) && !rg.sparkPool
            ? null
            : 0;
        const sparkConcAcct = sparkPool
          ? concVal(sparkMaxConcAcctText, rg?.sparkMaxConcurrencyPerAccount, rg?.maxConcurrencyPerAccount)
          : rg && isNil(rg.sparkMaxConcurrencyPerAccount) && !rg.sparkPool
            ? null
            : 0;
        const dbConc = concVal(dbMaxConcText, rg?.dbMaxConcurrency, rg?.maxConcurrency);
        const dbConcAcct = concVal(
          dbMaxConcAcctText,
          rg?.dbMaxConcurrencyPerAccount,
          rg?.maxConcurrencyPerAccount,
        );

        const body: Record<string, unknown> = {
          name: rg ? rg.name : name.trim(),
          // 默认资源组不显示这个勾选框，照旧发 true。
          isDefault: rg && rg.isDefault ? true : Boolean(isDefault),
          ...(rg ? {} : { tenant: tenantId }),
          maxConcurrency: trinoConc,
          maxConcurrencyPerAccount: trinoConcAcct,
          trinoMaxConcurrency: trinoConc,
          trinoMaxConcurrencyPerAccount: trinoConcAcct,
          sparkMaxConcurrency: sparkConc,
          sparkMaxConcurrencyPerAccount: sparkConcAcct,
          dbMaxConcurrency: dbConc,
          dbMaxConcurrencyPerAccount: dbConcAcct,
          trinoMaxRunTimeSec: readDurationSeconds(trinoRunDur),
          trinoMaxCpuTimeSec: readDurationSeconds(trinoCpuDur),
          trinoMaxScanBytes: readByteValue(trinoScanBytes),
          trinoMaxMemoryBytes: readByteValue(trinoMemBytes),
          sparkMaxRunTimeSec: readDurationSeconds(sparkRunDur),
          trinoGroup: trinoGroup || null,
          sparkPool: sparkPool || null,
        };
        for (const row of USAGE_LIMITS) {
          body[row.group] = readDurationSeconds(usageDurs[row.group]);
          body[row.account] = readDurationSeconds(usageDurs[row.account]);
        }
        if (rg) await api.put('/api/v1/resource-groups', body);
        else await api.post('/api/v1/resource-groups', body);
        onSaved?.();
      }}
    >
      {/* 顶部 GCP 风格租户配额上下文条 */}
      {!isNew || activeTenant || tenantId ? (
        <div className="gcp-context-bar" aria-label="资源组与租户配额上下文">
          <div className="gcp-context-item">
            <span className="gcp-context-label">所属租户</span>
            <span className="gcp-context-val">
              <span>{activeTenant ? activeTenant.name : tenantId ? tenantName(tenantId) : '未选择'}</span>
              {activeTenant ? <VipPill tier={activeTenant.vipTier} /> : null}
            </span>
          </div>
          <div className="gcp-context-item">
            <span className="gcp-context-label">资源组角色</span>
            <span className="gcp-context-val">
              {effectiveIsDefault ? <Pill kind="info">默认资源组</Pill> : <Pill kind="muted">自定义资源组</Pill>}
            </span>
          </div>
          {activeTenant ? (
            <div className="gcp-context-item">
              <span className="gcp-context-label">租户总配额预算</span>
              <div className="gcp-quota-pills">
                <span className="gcp-quota-pill">
                  <span className="conc-dot is-trino" aria-hidden="true" />
                  {`Trino Engine 上限 ${fmtQuota(activeTenant.trinoQuota)}`}
                </span>
                <span className="gcp-quota-pill">
                  <span className="conc-dot is-spark" aria-hidden="true" />
                  {`Spark Engine 上限 ${fmtQuota(activeTenant.sparkQuota)}`}
                </span>
              </div>
            </div>
          ) : null}
        </div>
      ) : null}

      <div className="gcp-section-stack">
        {/* 基本信息卡片（新建模式或平台管理员可切换默认资源组时显示） */}
        {isNew || showDefaultToggle ? (
          <section className="gcp-basic-card" aria-label="基本信息">
            {isNew ? (
              <div className="gcp-grid-2">
                <Field
                  name="name"
                  label="名称"
                  htmlFor={nameId}
                  required
                  hint="2–64 位小写字母、数字、下划线；建好后不能改"
                  error={errors.name}
                >
                  <input
                    id={nameId}
                    type="text"
                    className="input"
                    maxLength={64}
                    placeholder="比如 rg_bi"
                    autoComplete="off"
                    spellCheck={false}
                    value={name}
                    onChange={(e) => {
                      setName(e.target.value);
                      clearErr('name');
                    }}
                  />
                </Field>
                <Field name="tenant" label="所属租户" htmlFor={tenantIdEl} required error={errors.tenant}>
                  <select
                    id={tenantIdEl}
                    className="input"
                    value={tenantId}
                    onChange={(e) => {
                      const nextT = e.target.value;
                      setTenantId(nextT);
                      setTrinoGroup(firstOf(nextT, 'trino'));
                      setSparkPool(firstOf(nextT, 'spark'));
                      clearErr('tenant', 'trinoGroup', 'sparkPool');
                    }}
                  >
                    {tenantOptList.map((o) => (
                      <option key={o.value} value={o.value}>
                        {o.label}
                      </option>
                    ))}
                  </select>
                </Field>
              </div>
            ) : null}

            {showDefaultToggle ? (
              <Field name="isDefault" hint="原来的默认资源组会自动取消">
                <div style={{ display: 'inline-flex', alignItems: 'center', gap: '4px' }}>
                  <label className="choice" htmlFor={isDefaultId}>
                    <input
                      id={isDefaultId}
                      type="checkbox"
                      checked={isDefault}
                      onChange={(e) => setIsDefault(e.target.checked)}
                    />
                    <span>设为本租户默认资源组</span>
                  </label>
                  <Tip helpKey="defaultGroup" label="默认资源组说明" />
                </div>
              </Field>
            ) : null}
          </section>
        ) : null}

        {/* Card 1: Trino Engine */}
        <section className="gcp-engine-card is-trino" aria-label="Trino Engine 配置">
          <div className="gcp-engine-head">
            <div className="gcp-engine-title-wrap">
              <h3 className="gcp-engine-title">Trino Engine</h3>
              <span className="gcp-engine-tag is-trino">交互分析</span>
            </div>
            <span className="gcp-engine-summary">
              {`${trinoGroup || '未选路由组'} · 并发 ${fmtSummaryConc(trinoMaxConcText)} / 单账号 ${fmtSummaryConc(trinoMaxConcAcctText)}`}
            </span>
          </div>
          <div className="gcp-engine-body">
            <div className="gcp-engine-block">
              <Field
                name="trinoGroup"
                label="Trino 路由组"
                htmlFor={trinoGroupId}
                required
                hint="仅列出租户允许清单内的路由组"
                error={errors.trinoGroup}
              >
                <select
                  id={trinoGroupId}
                  className="input"
                  value={trinoGroup}
                  onChange={(e) => {
                    setTrinoGroup(e.target.value);
                    clearErr('trinoGroup');
                  }}
                >
                  {trinoOpts.map((o) => (
                    <option key={o.value} value={o.value}>
                      {o.label}
                    </option>
                  ))}
                </select>
              </Field>
            </div>

            <div className="gcp-engine-block">
              <div className="gcp-subhead">
                <span>并发配额</span>
                <Tip helpKey="concurrency" label="并发说明" />
              </div>
              <div className="gcp-grid-2">
                <Field
                  name="trinoMaxConcurrency"
                  label="全组并发"
                  htmlFor={trinoConcId}
                  hint={
                    activeTenant && activeTenant.trinoQuota !== undefined
                      ? `租户 Trino 配额上限 ${fmtQuota(activeTenant.trinoQuota)}；留空表示不限`
                      : '留空表示不限'
                  }
                  error={errors.trinoMaxConcurrency}
                >
                  <NumberInput
                    id={trinoConcId}
                    value={trinoMaxConcText}
                    onChange={(v) => {
                      setTrinoMaxConcText(v);
                      clearErr('trinoMaxConcurrency', 'trinoMaxConcurrencyPerAccount');
                    }}
                    suffix="个"
                  />
                </Field>
                <Field
                  name="trinoMaxConcurrencyPerAccount"
                  label="每个账号并发"
                  htmlFor={trinoConcAcctId}
                  hint="留空表示不限；不能大于全组并发"
                  error={errors.trinoMaxConcurrencyPerAccount}
                >
                  <NumberInput
                    id={trinoConcAcctId}
                    value={trinoMaxConcAcctText}
                    onChange={(v) => {
                      setTrinoMaxConcAcctText(v);
                      clearErr('trinoMaxConcurrencyPerAccount');
                    }}
                    suffix="个"
                  />
                </Field>
              </div>
            </div>

            <div className="gcp-engine-block">
              <div className="gcp-subhead">
                <span>累计 CPU 时长上限</span>
                <Tip helpKey="usageLimits" label="用量上限说明" />
              </div>
              <div className="gcp-usage-grid">
                <span className="gcp-usage-colhead" aria-hidden="true" />
                <span className="gcp-usage-colhead" aria-hidden="true">
                  全组
                </span>
                <span className="gcp-usage-colhead" aria-hidden="true">
                  每个账号
                </span>
                {TRINO_USAGE_LIMITS.map((row) => (
                  <React.Fragment key={row.group}>
                    <span className="gcp-usage-rowlabel" aria-hidden="true">
                      {row.label}
                    </span>
                    <Field
                      name={row.group}
                      label="全组"
                      labelPrefix={row.fullLabel}
                      labelClass="gf-cell-label"
                      error={errors[row.group]}
                    >
                      <DurationInput
                        state={usageDurs[row.group]}
                        onChange={(st) => {
                          setUsageDurs((prev) => ({ ...prev, [row.group]: st }));
                          clearErr(row.group);
                        }}
                        units={['s', 'm', 'h']}
                      />
                    </Field>
                    <Field
                      name={row.account}
                      label="每个账号"
                      labelPrefix={row.fullLabel}
                      labelClass="gf-cell-label"
                      error={errors[row.account]}
                    >
                      <DurationInput
                        state={usageDurs[row.account]}
                        onChange={(st) => {
                          setUsageDurs((prev) => ({ ...prev, [row.account]: st }));
                          clearErr(row.account);
                        }}
                        units={['s', 'm', 'h']}
                      />
                    </Field>
                  </React.Fragment>
                ))}
              </div>
              {hasZeroTrinoUsage ? (
                <p className="field-hint" aria-live="polite">
                  填 0 的项会拒绝新的 Trino 查询
                </p>
              ) : null}
            </div>

            <details
              className="gcp-advanced"
              open={trinoAdvOpen}
              onToggle={(e) => setTrinoAdvOpen((e.currentTarget as HTMLDetailsElement).open)}
            >
              <summary>
                <span>单查询保护（可选覆盖）</span>
                {trinoAdvCount > 0 ? <span className="gcp-advanced-badge">{`已配置 ${trinoAdvCount} 项`}</span> : null}
              </summary>
              <div className="gcp-advanced-body">
                <p className="gcp-advanced-hint">{helpText('queryLimits')}</p>
                <div className="gcp-grid-2">
                  <Field
                    name="trinoMaxRunTimeSec"
                    label="最长运行"
                    htmlFor={trinoRunId}
                    error={errors.trinoMaxRunTimeSec}
                  >
                    <DurationInput
                      id={trinoRunId}
                      state={trinoRunDur}
                      onChange={(st) => {
                        setTrinoRunDur(st);
                        clearErr('trinoMaxRunTimeSec');
                      }}
                      units={['s', 'm', 'h']}
                      placeholder="按平台上限"
                    />
                  </Field>
                  <Field
                    name="trinoMaxCpuTimeSec"
                    label="CPU 时间"
                    htmlFor={trinoCpuId}
                    error={errors.trinoMaxCpuTimeSec}
                  >
                    <DurationInput
                      id={trinoCpuId}
                      state={trinoCpuDur}
                      onChange={(st) => {
                        setTrinoCpuDur(st);
                        clearErr('trinoMaxCpuTimeSec');
                      }}
                      units={['s', 'm', 'h']}
                      placeholder="不限"
                    />
                  </Field>
                  <Field
                    name="trinoMaxScanBytes"
                    label="扫描量"
                    htmlFor={trinoScanId}
                    error={errors.trinoMaxScanBytes}
                    hint={byteHint(trinoScanBytes)}
                  >
                    <ByteInput
                      id={trinoScanId}
                      state={trinoScanBytes}
                      onChange={(st) => {
                        setTrinoScanBytes(st);
                        clearErr('trinoMaxScanBytes');
                      }}
                      placeholder="不限"
                    />
                  </Field>
                  <Field
                    name="trinoMaxMemoryBytes"
                    label="内存"
                    htmlFor={trinoMemId}
                    error={errors.trinoMaxMemoryBytes}
                    hint={byteHint(trinoMemBytes)}
                  >
                    <ByteInput
                      id={trinoMemId}
                      state={trinoMemBytes}
                      onChange={(st) => {
                        setTrinoMemBytes(st);
                        clearErr('trinoMaxMemoryBytes');
                      }}
                      placeholder="不限"
                    />
                  </Field>
                </div>
              </div>
            </details>
          </div>
        </section>

        {/* Card 2: Spark Engine */}
        <section
          className={sparkPool ? 'gcp-engine-card is-spark' : 'gcp-engine-card is-muted'}
          aria-label="Spark Engine 配置"
        >
          <div className="gcp-engine-head">
            <div className="gcp-engine-title-wrap">
              <h3 className="gcp-engine-title">Spark Engine</h3>
              <span className={sparkPool ? 'gcp-engine-tag is-spark' : 'gcp-engine-tag is-muted'}>批处理</span>
            </div>
            <span className="gcp-engine-summary">
              {sparkPool
                ? `${sparkPool} · 并发 ${fmtSummaryConc(sparkMaxConcText)} / 单账号 ${fmtSummaryConc(sparkMaxConcAcctText)}`
                : '未启用'}
            </span>
          </div>
          <div className="gcp-engine-body">
            <div className="gcp-engine-block">
              <Field
                name="sparkPool"
                label="Spark Engine"
                htmlFor={sparkPoolId}
                hint="仅列出租户允许清单内的 Spark Engine"
                error={errors.sparkPool}
              >
                <select
                  id={sparkPoolId}
                  className="input"
                  value={sparkPool}
                  onChange={(e) => {
                    setSparkPool(e.target.value);
                    clearErr(
                      'sparkPool',
                      'sparkMaxConcurrency',
                      'sparkMaxConcurrencyPerAccount',
                      'spark1dSec',
                      'accountSpark1dSec',
                      'spark7dSec',
                      'accountSpark7dSec',
                      'sparkMaxRunTimeSec',
                    );
                  }}
                >
                  {sparkOpts.map((o) => (
                    <option key={o.value} value={o.value}>
                      {o.label}
                    </option>
                  ))}
                </select>
              </Field>
            </div>

            {!sparkPool ? (
              <div className="gcp-disabled-note">
                未指定 Spark Engine 时，此资源组无法提交 Spark 查询，无需配置 Spark 并发与时长上限。
              </div>
            ) : (
              <>
                <div className="gcp-engine-block">
                  <div className="gcp-subhead">
                    <span>并发配额</span>
                  </div>
                  <div className="gcp-grid-2">
                    <Field
                      name="sparkMaxConcurrency"
                      label="全组并发"
                      htmlFor={sparkConcId}
                      hint={
                        activeTenant && activeTenant.sparkQuota !== undefined
                          ? `租户 Spark 配额上限 ${fmtQuota(activeTenant.sparkQuota)}；留空表示不限`
                          : '留空表示不限'
                      }
                      error={errors.sparkMaxConcurrency}
                    >
                      <NumberInput
                        id={sparkConcId}
                        value={sparkMaxConcText}
                        onChange={(v) => {
                          setSparkMaxConcText(v);
                          clearErr('sparkMaxConcurrency', 'sparkMaxConcurrencyPerAccount');
                        }}
                        suffix="个"
                      />
                    </Field>
                    <Field
                      name="sparkMaxConcurrencyPerAccount"
                      label="每个账号并发"
                      htmlFor={sparkConcAcctId}
                      hint="留空表示不限；不能大于全组并发"
                      error={errors.sparkMaxConcurrencyPerAccount}
                    >
                      <NumberInput
                        id={sparkConcAcctId}
                        value={sparkMaxConcAcctText}
                        onChange={(v) => {
                          setSparkMaxConcAcctText(v);
                          clearErr('sparkMaxConcurrencyPerAccount');
                        }}
                        suffix="个"
                      />
                    </Field>
                  </div>
                </div>

                <div className="gcp-engine-block">
                  <div className="gcp-subhead">
                    <span>累计占池时长上限</span>
                    <Tip helpKey="usageLimits" label="用量上限说明" />
                  </div>
                  <div className="gcp-usage-grid">
                    <span className="gcp-usage-colhead" aria-hidden="true" />
                    <span className="gcp-usage-colhead" aria-hidden="true">
                      全组
                    </span>
                    <span className="gcp-usage-colhead" aria-hidden="true">
                      每个账号
                    </span>
                    {SPARK_USAGE_LIMITS.map((row) => (
                      <React.Fragment key={row.group}>
                        <span className="gcp-usage-rowlabel" aria-hidden="true">
                          {row.label}
                        </span>
                        <Field
                          name={row.group}
                          label="全组"
                          labelPrefix={row.fullLabel}
                          labelClass="gf-cell-label"
                          error={errors[row.group]}
                        >
                          <DurationInput
                            state={usageDurs[row.group]}
                            onChange={(st) => {
                              setUsageDurs((prev) => ({ ...prev, [row.group]: st }));
                              clearErr(row.group);
                            }}
                            units={['s', 'm', 'h']}
                          />
                        </Field>
                        <Field
                          name={row.account}
                          label="每个账号"
                          labelPrefix={row.fullLabel}
                          labelClass="gf-cell-label"
                          error={errors[row.account]}
                        >
                          <DurationInput
                            state={usageDurs[row.account]}
                            onChange={(st) => {
                              setUsageDurs((prev) => ({ ...prev, [row.account]: st }));
                              clearErr(row.account);
                            }}
                            units={['s', 'm', 'h']}
                          />
                        </Field>
                      </React.Fragment>
                    ))}
                  </div>
                  {hasZeroSparkUsage ? (
                    <p className="field-hint" aria-live="polite">
                      填 0 的项会拒绝新的 Spark 查询
                    </p>
                  ) : null}
                </div>

                <details
                  className="gcp-advanced"
                  open={sparkAdvOpen}
                  onToggle={(e) => setSparkAdvOpen((e.currentTarget as HTMLDetailsElement).open)}
                >
                  <summary>
                    <span>单查询保护（可选覆盖）</span>
                    {sparkAdvCount > 0 ? <span className="gcp-advanced-badge">已配置 1 项</span> : null}
                  </summary>
                  <div className="gcp-advanced-body">
                    <Field
                      name="sparkMaxRunTimeSec"
                      label="Spark 最长运行"
                      htmlFor={sparkRunId}
                      error={errors.sparkMaxRunTimeSec}
                    >
                      <DurationInput
                        id={sparkRunId}
                        state={sparkRunDur}
                        onChange={(st) => {
                          setSparkRunDur(st);
                          clearErr('sparkMaxRunTimeSec');
                        }}
                        units={['s', 'm', 'h']}
                        placeholder="按平台上限"
                      />
                    </Field>
                  </div>
                </details>
              </>
            )}
          </div>
        </section>

        {/* Card 3: DB Proxy */}
        <section className="gcp-engine-card is-db" aria-label="DB Proxy 配置">
          <div className="gcp-engine-head">
            <div className="gcp-engine-title-wrap">
              <h3 className="gcp-engine-title">DB Proxy（直连数据库）</h3>
              <span className="gcp-engine-tag is-db">直连库</span>
            </div>
            <span className="gcp-engine-summary">
              {`并发 ${fmtSummaryConc(dbMaxConcText)} / 单账号 ${fmtSummaryConc(dbMaxConcAcctText)}`}
            </span>
          </div>
          <div className="gcp-engine-body">
            <p className="gcp-engine-desc">
              控制经 DB Proxy 直连 MySQL / Doris / ClickHouse 的分析查询并发，独立于 Trino / Spark；单查询行数与超时红线由「查询安全红线」统一约束。
            </p>
            <div className="gcp-engine-block">
              <div className="gcp-subhead">
                <span>并发配额</span>
              </div>
              <div className="gcp-grid-2">
                <Field
                  name="dbMaxConcurrency"
                  label="全组并发"
                  htmlFor={dbConcId}
                  hint="留空表示不限"
                  error={errors.dbMaxConcurrency}
                >
                  <NumberInput
                    id={dbConcId}
                    value={dbMaxConcText}
                    onChange={(v) => {
                      setDbMaxConcText(v);
                      clearErr('dbMaxConcurrency', 'dbMaxConcurrencyPerAccount');
                    }}
                    suffix="个"
                  />
                </Field>
                <Field
                  name="dbMaxConcurrencyPerAccount"
                  label="每个账号并发"
                  htmlFor={dbConcAcctId}
                  hint="留空表示不限；不能大于全组并发"
                  error={errors.dbMaxConcurrencyPerAccount}
                >
                  <NumberInput
                    id={dbConcAcctId}
                    value={dbMaxConcAcctText}
                    onChange={(v) => {
                      setDbMaxConcAcctText(v);
                      clearErr('dbMaxConcurrencyPerAccount');
                    }}
                    suffix="个"
                  />
                </Field>
              </div>
            </div>
          </div>
        </section>
      </div>
    </FormSheet>
  );
};

const ResourceGroupPanelLoader: React.FC<{
  sheet: SheetContext;
  input: any | null;
  opts?: OpenResourceGroupOpts;
}> = ({ sheet, input, opts }) => {
  const platformAdmin = useAppStore((s) => s.platformAdmin);
  const [state, setState] = useState<{
    loading: boolean;
    error: unknown;
    rg: any | null;
    tenants: Record<string, any>;
  }>({ loading: true, error: null, rg: null, tenants: {} });

  const sheetRef = useRef(sheet);
  sheetRef.current = sheet;

  useEffect(() => {
    let alive = true;
    const isNew = input === null || input === undefined;
    const name = isNew ? null : typeof input === 'string' ? input : input.name;
    let initRg = !isNew && typeof input === 'object' ? input : null;

    (async () => {
      try {
        const [list, ts] = await Promise.all([
          !initRg && !isNew ? api.get('/api/v1/resource-groups') : Promise.resolve(null),
          api.get('/api/v1/tenants'),
        ]);
        if (!alive) return;
        if (list) {
          initRg = (list.resourceGroups || []).find((g: any) => g.name === name) || null;
          if (!initRg) throw new ApiError(404, 'NOT_FOUND', `资源组 ${name} 已经不存在，可能刚被删了。`);
        }
        const tenantMap: Record<string, any> = Object.fromEntries((ts.tenants || []).map((t: any) => [t.id, t]));
        if (initRg) {
          sheetRef.current.setTitle(
            `${!platformAdmin && initRg.isDefault ? '查看' : '编辑'}资源组 ${initRg.name}`,
            [tenantName(initRg.tenant), initRg.isDefault ? '默认资源组' : null].filter(Boolean).join(' · '),
          );
        }
        setState({ loading: false, error: null, rg: initRg, tenants: tenantMap });
      } catch (e) {
        if (!alive) return;
        if (isHandledError(e)) {
          sheetRef.current.close();
          return;
        }
        setState({ loading: false, error: e, rg: null, tenants: {} });
      }
    })();

    return () => {
      alive = false;
    };
  }, [input, platformAdmin]);

  if (state.loading) {
    return (
      <div className="panel-body">
        <LoadingBlock />
      </div>
    );
  }
  if (state.error) {
    return (
      <>
        <div className="panel-body">
          <ErrorBlock err={state.error} />
        </div>
        <div className="panel-footer">
          <Btn onClick={() => sheet.close()}>关闭</Btn>
        </div>
      </>
    );
  }
  if (state.rg && state.rg.isDefault && !platformAdmin) {
    return (
      <>
        <div className="panel-body">
          <p className="field-hint" style={{ marginBottom: '12px' }}>
            默认资源组配额由平台管理员统一管控，当前为只读视图；如需调整，请发起配额申请。
          </p>
          <LimitsView rg={state.rg} />
        </div>
        <div className="panel-footer">
          <Btn onClick={() => sheet.close()}>关闭</Btn>
          <Btn
            kind="primary"
            onClick={() => {
              sheet.close();
              go('my-resources', { apply: 'TENANT_QUOTA' });
            }}
          >
            发起配额申请
          </Btn>
        </div>
      </>
    );
  }

  const prefillTenant = opts?.presetTenant ?? opts?.tenantId ?? null;
  return (
    <ResourceGroupForm
      sheet={sheet}
      rg={state.rg}
      tenants={state.tenants}
      prefillTenant={prefillTenant}
      onSaved={opts?.onSaved}
    />
  );
};

/**
 * 资源组编辑面板。g 可以是资源组对象、资源组名，或 null（新建）。
 */
export function openResourceGroupPanel(g: any | null, opts?: OpenResourceGroupOpts): void {
  const isNew = g === null || g === undefined;
  const name = isNew ? null : typeof g === 'string' ? g : g.name;
  const platformAdmin = useAppStore.getState().platformAdmin;
  const isReadOnly = !isNew && !platformAdmin && typeof g === 'object' && Boolean(g.isDefault);
  const initialSubtitle =
    !isNew && typeof g === 'object'
      ? [tenantName(g.tenant), g.isDefault ? '默认资源组' : null].filter(Boolean).join(' · ')
      : null;
  openPanel({
    title: opts?.title || (isNew ? '新建资源组' : `${isReadOnly ? '查看' : '编辑'}资源组 ${name}`),
    subtitle: initialSubtitle,
    trackDirty: !isReadOnly,
    render: (sheet) => <ResourceGroupPanelLoader sheet={sheet} input={g} opts={opts} />,
  });
}

/* ---------------- 资源组列表页 ---------------- */

export default function ResourceGroupsPage(props?: {
  embedded?: boolean;
  hideHeader?: boolean;
  allTenants?: boolean;
  onChanged?: () => void;
}): React.ReactElement {
  const embedded = Boolean(props?.embedded);
  const hideHeader = Boolean(props?.hideHeader);
  const allTenants = Boolean(props?.allTenants);
  const onChanged = props?.onChanged;
  const platformAdmin = useAppStore((s) => s.platformAdmin);
  const tenant = useAppStore((s) => s.tenant);
  const storeTenants = useAppStore((s) => s.tenants);

  const [groups, setGroups] = useState<any[] | null>(null);
  const [err, setErr] = useState<unknown>(null);
  const [loaded, setLoaded] = useState(false);
  const [inlineTenant, setInlineTenant] = useState<string>('');
  const [keyword, setKeyword] = useState<string>('');
  const aliveRef = useRef(true);

  // allTenants 模式彻底忽略顶栏隐藏的 store.tenant，避免残留隐形过滤。
  const effectiveTenantDep = allTenants ? '' : tenant;

  const load = useCallback(async () => {
    try {
      const url = allTenants ? '/api/v1/resource-groups' : `/api/v1/resource-groups${query(tenantQuery())}`;
      const data = await api.get(url);
      if (!aliveRef.current) return;
      setGroups(data.resourceGroups || []);
      setErr(null);
      setLoaded(true);
    } catch (e) {
      if (!aliveRef.current || isHandledError(e)) return;
      setErr(e);
    }
  }, [allTenants]);

  useEffect(() => {
    aliveRef.current = true;
    void load();
    return () => {
      aliveRef.current = false;
    };
  }, [load, effectiveTenantDep, allTenants]);

  const handleMutated = useCallback(() => {
    void load();
    onChanged?.();
  }, [load, onChanged]);

  const showTenant = allTenants || showTenantColumn();
  const showInlineFilter = allTenants || (hideHeader && showTenant);

  const inlineTenantOpts = useMemo(() => {
    const base = tenantChoices();
    if (!groups) return base;
    const seen = new Set(base.map((o) => o.value));
    const extra = [...new Set(groups.map((g) => String(g.tenant || '')).filter((tid) => tid && !seen.has(tid)))].map(
      (tid) => ({ value: tid, label: tenantName(tid) }),
    );
    return [...base, ...extra];
  }, [storeTenants, groups]);

  const filteredGroups = useMemo(() => {
    if (!groups) return null;
    if (!showInlineFilter) return groups;
    const kw = keyword.trim().toLowerCase();
    return groups.filter((g) => {
      if (inlineTenant && g.tenant !== inlineTenant) return false;
      if (kw) {
        const hay = [g.name, g.trinoGroup, g.sparkPool, g.tenant, tenantName(g.tenant)]
          .filter(Boolean)
          .join(' ')
          .toLowerCase();
        if (!hay.includes(kw)) return false;
      }
      return true;
    });
  }, [groups, showInlineFilter, inlineTenant, keyword]);

  const hasActiveFilter = showInlineFilter && Boolean(inlineTenant || keyword.trim());

  const clearInlineFilters = () => {
    setInlineTenant('');
    setKeyword('');
  };

  const addBtn = (
    <Btn
      kind="primary"
      disabled={!loaded}
      onClick={() =>
        openResourceGroupPanel(null, {
          presetTenant: showInlineFilter && inlineTenant ? inlineTenant : undefined,
          onSaved: handleMutated,
        })
      }
    >
      新建资源组
    </Btn>
  );

  const open = (g: any) => openResourceGroupPanel(g, { onSaved: handleMutated });

  const tableEl =
    filteredGroups === null ? null : (
      <DataTable
        caption="资源组列表"
        rows={filteredGroups}
        rowKey={(g) => String(g.name)}
        empty={
          hasActiveFilter ? (
            <EmptyContent
              message="没有符合当前筛选条件的资源组。"
              action={
                <Btn kind="secondary" className="btn-sm" onClick={clearInlineFilters}>
                  清除筛选
                </Btn>
              }
            />
          ) : (
            <EmptyContent message="还没有资源组。" />
          )
        }
        columns={[
          {
            label: '资源组',
            render: (g) => {
              const readOnlyDefault = !platformAdmin && Boolean(g.isDefault);
              return (
                <NameCell
                  name={g.name}
                  onOpen={() => open(g)}
                  ariaLabel={`${readOnlyDefault ? '查看' : '编辑'}资源组 ${g.name}`}
                  tags={g.isDefault ? [<Tag key="def">默认</Tag>] : undefined}
                />
              );
            },
          },
          showTenant ? { label: '租户', priority: 3, render: (g) => tenantName(g.tenant) } : null,
          { label: '并发', tip: 'concurrency', render: concCell },
          { label: 'Trino 累计 CPU 时长上限', priority: 2, render: (g) => meterCell(g, 'cpu1dSec', 'cpu7dSec') },
          { label: 'Spark 累计占池时长上限', priority: 2, render: (g) => meterCell(g, 'spark1dSec', 'spark7dSec') },
          { label: '目标计算引擎', priority: 3, render: routeCell },
        ]}
        actions={(g) => {
          const readOnlyDefault = !platformAdmin && g.isDefault;
          return (
            <RowActions>
              <Btn
                kind="text"
                ariaLabel={`${readOnlyDefault ? '查看' : '编辑'}资源组 ${g.name}`}
                onClick={() => open(g)}
              >
                {readOnlyDefault ? '查看' : '编辑'}
              </Btn>
              {readOnlyDefault ? null : (
                <MoreMenu
                  items={[
                    {
                      label: '删除',
                      danger: true,
                      onClick: () => void removeGroup(g, handleMutated),
                      disabled: g.isDefault ? '默认资源组不能删' : null,
                    },
                  ]}
                  ariaLabel={`资源组 ${g.name} 的更多操作`}
                />
              )}
            </RowActions>
          );
        }}
      />
    );

  const countText =
    groups === null || filteredGroups === null
      ? ''
      : hasActiveFilter
        ? `显示 ${filteredGroups.length} / ${groups.length} 个`
        : `共 ${groups.length} 个资源组`;

  const inlineFilterCard = (
    <Card>
      <div className="pool-toolbar">
        <div className="pool-toolbar-group">
          <span className="pool-toolbar-label">租户</span>
          <select
            className="input rg-tenant-select"
            aria-label="按租户筛选资源组"
            value={inlineTenant}
            onChange={(e) => setInlineTenant(e.target.value)}
          >
            <option value="">全部租户</option>
            {inlineTenantOpts.map((o) => (
              <option key={o.value} value={o.value}>
                {o.label}
              </option>
            ))}
          </select>
        </div>
        <input
          type="search"
          className="pool-search rg-search-input"
          aria-label="搜索资源组"
          placeholder="搜索资源组 / 路由组 / Spark"
          value={keyword}
          onChange={(e) => setKeyword(e.target.value)}
        />
        {hasActiveFilter ? (
          <Btn kind="text" className="btn-sm" onClick={clearInlineFilters}>
            清除筛选
          </Btn>
        ) : null}
        <div className="pool-toolbar-spacer" />
        {countText ? <span className="pool-toolbar-count">{countText}</span> : null}
        {hideHeader ? addBtn : null}
      </div>
      {err ? (
        <div style={{ padding: '16px' }}>
          <ErrorBlock err={err} retry={() => void load()} what="资源组列表" />
        </div>
      ) : filteredGroups === null ? (
        <div style={{ padding: '16px' }}>
          <LoadingBlock />
        </div>
      ) : (
        tableEl
      )}
    </Card>
  );

  const bodyContent = showInlineFilter ? (
    inlineFilterCard
  ) : err ? (
    <ErrorBlock err={err} retry={() => void load()} what="资源组列表" />
  ) : filteredGroups === null ? (
    <LoadingBlock />
  ) : (
    tableEl
  );

  if (hideHeader) {
    if (showInlineFilter) return inlineFilterCard;
    return (
      <>
        <Toolbar end={addBtn} />
        {bodyContent}
      </>
    );
  }

  if (embedded) {
    return (
      <div className="embedded-page">
        <PageLayout title="资源组" desc="管理资源组的分引擎并发、用量上限及目标计算引擎。" actions={addBtn}>
          {bodyContent}
        </PageLayout>
      </div>
    );
  }

  return (
    <PageLayout
      title="资源组"
      desc="管理资源组的分引擎并发、用量上限及目标计算引擎。"
      crumbs={crumbsFor('resource-groups')}
      actions={addBtn}
    >
      {bodyContent}
    </PageLayout>
  );
}
