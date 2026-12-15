// 临时提额：生效中的列表（剩余时间）、新建、提前结束、看最近 7 天已结束的。
// 同步导出 openOverridePanel 与 OverridesTable，供“租户工作台”与“我的资源”一站式嵌入。

import React, { useCallback, useEffect, useId, useRef, useState } from 'react';
import { api, reportError } from '../api/client';
import { DataTable } from '../components/DataTable';
import {
  DurationInput,
  Field,
  FormSection,
  FormSheet,
  NumberInput,
  RadioGroup,
  Segmented,
  initDurationState,
  parseNumText,
  readDurationSeconds,
  validateNum,
  type DurationState,
  type SelectOption,
} from '../components/FormFields';
import {
  Btn,
  EmptyContent,
  ErrorBlock,
  LoadingBlock,
  PageLayout,
  Pill,
  Status,
  Sub,
  Toolbar,
} from '../components/Primitives';
import { Tip } from '../components/Tip';
import {
  ENGINE_LABEL,
  fmtClock,
  fmtConcLimit,
  fmtDateTime,
  fmtFull,
  fmtLeft,
  fmtLimitSec,
  fmtNum,
  fmtSec,
  isTenantConcurrency,
  label,
  overrideAudience,
} from '../lib/format';
import { SPARK_CONNECT_LIMIT, SPARK_OVERRIDE_NOTE } from '../lib/help';
import { crumbsFor } from '../lib/nav';
import { enc, hashFor, query } from '../lib/url';
import {
  confirmAction,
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

const MAX_TTL = 30 * 86400;

type ConcFieldKey =
  | 'trinoMaxConcurrency'
  | 'trinoMaxConcurrencyPerAccount'
  | 'sparkMaxConcurrency'
  | 'sparkMaxConcurrencyPerAccount';

type DurFieldKey = 'cpu1dSec' | 'cpu7dSec';

type DisplayFieldKey = ConcFieldKey | DurFieldKey | 'maxConcurrency' | 'maxConcurrencyPerAccount';

interface OverrideFieldMeta {
  key: DisplayFieldKey;
  kind: 'conc' | 'sec';
  engine?: 'trino' | 'spark';
  group: string;
  account: string;
  base: string;
  accountBase: string;
  fallbackBase?: string;
  fallbackAccountBase?: string;
  accountTip?: boolean;
  legacyOnly?: boolean;
}

/** 并发配置和 Trino CPU 上限，兼容只记录全组或单账号并发的历史提额。 */
const ALL_DISPLAY_FIELDS: readonly OverrideFieldMeta[] = [
  {
    key: 'trinoMaxConcurrency',
    kind: 'conc',
    engine: 'trino',
    group: 'Trino 全组并发',
    account: 'Trino 全组并发',
    base: 'trinoMaxConcurrency',
    accountBase: 'trinoMaxConcurrency',
    fallbackBase: 'maxConcurrency',
    fallbackAccountBase: 'maxConcurrency',
    accountTip: true,
  },
  {
    key: 'trinoMaxConcurrencyPerAccount',
    kind: 'conc',
    engine: 'trino',
    group: 'Trino 每账号并发',
    account: 'Trino 该账号并发',
    base: 'trinoMaxConcurrencyPerAccount',
    accountBase: 'trinoMaxConcurrencyPerAccount',
    fallbackBase: 'maxConcurrencyPerAccount',
    fallbackAccountBase: 'maxConcurrencyPerAccount',
  },
  {
    key: 'sparkMaxConcurrency',
    kind: 'conc',
    engine: 'spark',
    group: 'Spark 全组并发',
    account: 'Spark 全组并发',
    base: 'sparkMaxConcurrency',
    accountBase: 'sparkMaxConcurrency',
    fallbackBase: 'maxConcurrency',
    fallbackAccountBase: 'maxConcurrency',
    accountTip: true,
  },
  {
    key: 'sparkMaxConcurrencyPerAccount',
    kind: 'conc',
    engine: 'spark',
    group: 'Spark 每账号并发',
    account: 'Spark 该账号并发',
    base: 'sparkMaxConcurrencyPerAccount',
    accountBase: 'sparkMaxConcurrencyPerAccount',
    fallbackBase: 'maxConcurrencyPerAccount',
    fallbackAccountBase: 'maxConcurrencyPerAccount',
  },
  {
    key: 'maxConcurrency',
    kind: 'conc',
    group: '全组并发',
    account: '全组并发',
    base: 'maxConcurrency',
    accountBase: 'maxConcurrency',
    legacyOnly: true,
  },
  {
    key: 'maxConcurrencyPerAccount',
    kind: 'conc',
    group: '每账号并发',
    account: '这个账号并发',
    base: 'maxConcurrencyPerAccount',
    accountBase: 'maxConcurrencyPerAccount',
    legacyOnly: true,
  },
  {
    key: 'cpu1dSec',
    kind: 'sec',
    engine: 'trino',
    group: '今天 Trino CPU',
    account: '今天 Trino CPU',
    base: 'cpu1dSec',
    accountBase: 'accountCpu1dSec',
  },
  {
    key: 'cpu7dSec',
    kind: 'sec',
    engine: 'trino',
    group: '近 7 天 Trino CPU',
    account: '近 7 天 Trino CPU',
    base: 'cpu7dSec',
    accountBase: 'accountCpu7dSec',
  },
];

const EDIT_FIELDS: readonly OverrideFieldMeta[] = ALL_DISPLAY_FIELDS.filter((f) => !f.legacyOnly);

const CONC_ENGINE_PAIRS: ReadonlyArray<[ConcFieldKey, ConcFieldKey, 'trino' | 'spark']> = [
  ['trinoMaxConcurrency', 'trinoMaxConcurrencyPerAccount', 'trino'],
  ['sparkMaxConcurrency', 'sparkMaxConcurrencyPerAccount', 'spark'],
];

const TTL_PRESETS = [
  { label: '1 小时', value: 3600 },
  { label: '4 小时', value: 4 * 3600 },
  { label: '1 天', value: 86400 },
  { label: '7 天', value: 7 * 86400 },
];

const isNil = (v: unknown): v is null | undefined => v === null || v === undefined;
const fmtValue = (kind: 'conc' | 'sec', v: unknown): string => (kind === 'conc' ? fmtConcLimit(v) : fmtLimitSec(v));
const isActive = (o: any): boolean =>
  isNil(o.active) ? new Date(o.expiresAt).getTime() > Date.now() : Boolean(o.active);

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

function overrideTarget(o: any): string {
  if (isTenantConcurrency(o)) return `${tenantName(o.tenant)} · ${label(ENGINE_LABEL, o.engine)} · ${overrideAudience(o)}`;
  return o.account ? `${o.resourceGroup} 的账号 ${o.account}` : `${o.resourceGroup} 全组`;
}

function resolveBaseVal(g: any, f: OverrideFieldMeta, perAccount: boolean): unknown {
  const primary = perAccount ? f.accountBase : f.base;
  const fallback = perAccount ? f.fallbackAccountBase : f.fallbackBase;
  const v = g[primary];
  if (!isNil(v)) return v;
  return fallback ? g[fallback] : v;
}

function includesRetiredLimits(o: any): boolean {
  return ['dbMaxConcurrency', 'dbMaxConcurrencyPerAccount', 'spark1dSec', 'spark7dSec'].some((key) => !isNil(o[key]));
}

function hasCurrentLimits(o: any): boolean {
  return isTenantConcurrency(o) || ALL_DISPLAY_FIELDS.some((f) => !isNil(o[f.key]));
}

function hasSparkRegistration(o: any): boolean {
  return isTenantConcurrency(o)
    ? o.engine === 'spark'
    : !isNil(o.sparkMaxConcurrency) || !isNil(o.sparkMaxConcurrencyPerAccount);
}

function changesCell(o: any, groupsByName: Record<string, any>): React.ReactNode {
  if (isTenantConcurrency(o)) return `增加 ${fmtNum(o.extraConcurrency)} 个${o.account ? '专属' : '共享'}并发`;
  const g = isActive(o) ? groupsByName[o.resourceGroup] : null;
  const hasPerEngineGroup = !isNil(o.trinoMaxConcurrency) || !isNil(o.sparkMaxConcurrency);
  const hasPerEngineAcct = !isNil(o.trinoMaxConcurrencyPerAccount) || !isNil(o.sparkMaxConcurrencyPerAccount);

  const parts: string[] = [];
  for (const f of ALL_DISPLAY_FIELDS) {
    if (isNil(o[f.key])) continue;
    if (f.key === 'maxConcurrency' && hasPerEngineGroup) continue;
    if (f.key === 'maxConcurrencyPerAccount' && hasPerEngineAcct) continue;
    const name = o.account ? f.account : f.group;
    const now = fmtValue(f.kind, o[f.key]);
    parts.push(
      g ? `${name}：${fmtValue(f.kind, resolveBaseVal(g, f, Boolean(o.account)))} 改为 ${now}` : `${name}：改为 ${now}`,
    );
  }
  if (includesRetiredLimits(o)) parts.push('历史配置可在变更记录中查看');
  if (!parts.length) return '—';
  return (
    <div className="lines">
      {parts.map((p, i) => (
        <div key={i}>{p}</div>
      ))}
    </div>
  );
}

async function endEarly(o: any, reload: () => void): Promise<void> {
  const who = overrideTarget(o);
  const ok = await confirmAction({
    title: '提前结束这条临时提额？',
    message: hasSparkRegistration(o)
      ? `将提前结束 ${who} 的整条提额记录。${isTenantConcurrency(o) ? '' : '若含 Trino 提额，对应上限也会恢复。'}${SPARK_OVERRIDE_NOTE}`
      : isTenantConcurrency(o)
        ? `${who} 的额外并发将减少 ${fmtNum(o.extraConcurrency)} 个。已运行的查询继续执行。`
        : includesRetiredLimits(o)
          ? `${who} 的这条提额还包含历史配置，提前结束将同时恢复整条记录中的上限。`
          : `${who} 的上限将恢复原值。若已超过原用量上限，新查询可能被拒绝。`,
    confirmText: '提前结束',
  });
  if (!ok) return;
  try {
    await api.del(`/api/v1/quota-overrides/${enc(o.id)}`);
    toast(hasSparkRegistration(o) ? '已结束提额记录，Workspace 的 Spark 并发上限未变' : effect('已结束'));
    reload();
  } catch (e) {
    reportError(e);
  }
}

/* ---------------- 临时提额列表表格 ---------------- */

export function OverridesTable(props: {
  list: any[];
  reload: () => void;
  showTenant?: boolean;
  groups?: any[];
  showExpired?: boolean;
}): React.ReactElement {
  const { list, reload, showTenant, groups = [], showExpired = false } = props;
  const platformAdmin = useAppStore((s) => s.platformAdmin);
  const withTenant = showTenant !== undefined ? showTenant : showTenantColumn();
  const byName: Record<string, any> = Object.fromEntries(groups.map((g) => [g.name, g]));

  return (
    <DataTable
      caption="临时提额"
      rows={showExpired ? list : list.filter(hasCurrentLimits)}
      rowKey={(o, idx) => String(o.id ?? idx)}
      rowClass={(o) => (isActive(o) ? undefined : 'is-ended')}
      empty={<EmptyContent message={showExpired ? '最近 7 天没有临时提额。' : '现在没有生效中的临时提额。'} />}
      columns={[
        {
          label: '适用范围',
          render: (o) =>
            isTenantConcurrency(o) ? (
              <>
                <Pill kind="info">租户级额外并发</Pill>{' '}
                <span className="strong">{tenantName(o.tenant)}</span>
                <Sub>{`${label(ENGINE_LABEL, o.engine)} · 租户并发`}</Sub>
              </>
            ) : (
              <>
                <span className="strong">{o.resourceGroup}</span>
                {withTenant ? <Sub>{tenantName(o.tenant)}</Sub> : null}
              </>
            ),
        },
        { label: '适用对象', render: (o) => overrideAudience(o) },
        {
          label: '调整',
          render: (o) => (
            <>
              {changesCell(o, byName)}
              {hasSparkRegistration(o) ? <Sub>{SPARK_OVERRIDE_NOTE}</Sub> : null}
            </>
          ),
        },
        {
          label: '时间',
          render: (o) =>
            isActive(o) ? (
              <>
                <Status kind="ok">{fmtLeft(o.expiresAt)}</Status>
                <span className="sub" title={fmtFull(o.expiresAt)}>
                  {`到 ${fmtDateTime(o.expiresAt)}`}
                </span>
              </>
            ) : (
              <>
                <Status kind="off">已结束</Status>
                <span className="sub" title={fmtFull(o.expiresAt)}>
                  {`${fmtDateTime(o.expiresAt)} 结束`}
                </span>
              </>
            ),
        },
        {
          label: '原因',
          priority: 2,
          render: (o) => (
            <>
              {o.reason || '—'}
              {o.createdAt ? <Sub>{`${fmtDateTime(o.createdAt)} 创建`}</Sub> : null}
            </>
          ),
        },
      ]}
      actions={(o) =>
        isActive(o) && hasCurrentLimits(o) && (!isTenantConcurrency(o) || platformAdmin) ? (
          <Btn
            kind="text"
            ariaLabel={`提前结束${overrideTarget(o)}的临时提额`}
            onClick={() => void endEarly(o, reload)}
          >
            提前结束
          </Btn>
        ) : null
      }
    />
  );
}

/* ---------------- 新建临时提额面板 ---------------- */

export interface OpenOverridePanelOpts {
  tenant?: string;
  resourceGroup?: string;
  onSaved?: () => void;
  tenants?: any[];
  groups?: any[];
  tenantCeilings?: Record<string, any>;
  defaultScope?: string;
  onEscalateApproval?: () => void;
}

const OverrideCreateForm: React.FC<{
  sheet: SheetContext;
  groups: any[];
  tenantCeilings: Record<string, any>;
  opts: OpenOverridePanelOpts;
}> = ({ sheet, groups, tenantCeilings, opts }) => {
  const platformAdmin = useAppStore((s) => s.platformAdmin);
  const storeTenant = useAppStore((s) => s.tenant);

  const rgId = useId();
  const tenantId = useId();
  const engineId = useId();
  const accountId = useId();
  const extraConcId = useId();
  const ttlId = useId();
  const reasonId = useId();

  const byName: Record<string, any> = Object.fromEntries(groups.map((g) => [g.name, g]));
  const def = groups.find((g) => g.isDefault) || groups[0];
  const initialRg = opts.resourceGroup || (def ? def.name : '');
  const tenantsList = tenantChoices();
  const initialTenant =
    opts.tenant || storeTenant || (tenantsList.length === 1 ? tenantsList[0].value : '');

  const scopes: SelectOption[] = [
    { value: 'group', label: '全组' },
    { value: 'account', label: '一个账号' },
    ...(platformAdmin ? [{ value: 'tenant', label: '租户并发' }] : []),
  ];

  const [scope, setScope] = useState<string>(opts.defaultScope || 'group');
  const [resourceGroup, setResourceGroup] = useState<string>(initialRg);
  const [tenant, setTenant] = useState<string>(initialTenant);
  const [engine, setEngine] = useState<string>('');
  const [account, setAccount] = useState<string>('');
  const [extraConcurrencyText, setExtraConcurrencyText] = useState<string>('');

  const [concVals, setConcVals] = useState<Record<ConcFieldKey, string>>({
    trinoMaxConcurrency: '',
    trinoMaxConcurrencyPerAccount: '',
    sparkMaxConcurrency: '',
    sparkMaxConcurrencyPerAccount: '',
  });
  const [durVals, setDurVals] = useState<Record<DurFieldKey, DurationState>>(() => ({
    cpu1dSec: initDurationState(null, ['m', 'h'], 'h'),
    cpu7dSec: initDurationState(null, ['m', 'h'], 'h'),
  }));

  const [ttlDur, setTtlDur] = useState<DurationState>(() => initDurationState(3600, ['m', 'h', 'd'], 'h'));
  const [reason, setReason] = useState<string>('');
  const [errors, setErrors] = useState<Record<string, string | null>>({});

  const clearErr = (...keys: string[]) => {
    if (keys.some((k) => Boolean(errors[k]))) {
      setErrors((prev) => {
        const next = { ...prev };
        for (const k of keys) next[k] = null;
        return next;
      });
    }
  };

  const rgOptions = withCurrentOption(
    [
      { value: '', label: '请选择' },
      ...groups.map((g) => ({ value: g.name, label: g.isDefault ? `${g.name}（默认）` : g.name })),
    ],
    resourceGroup,
  );
  const tenantOptions = withCurrentOption([{ value: '', label: '请选择' }, ...tenantsList], tenant);

  const isTenantScope = scope === 'tenant';
  const perAccount = scope === 'account';
  const curGroup = byName[resourceGroup];
  const sparkEnabled = !curGroup || Boolean(curGroup.sparkPool);
  const visibleFields = EDIT_FIELDS.filter((f) => sparkEnabled || f.engine !== 'spark');
  const visibleConcFields = visibleFields.filter((f) => f.kind === 'conc');
  const visibleDurFields = visibleFields.filter((f) => f.kind === 'sec');

  const readFieldValue = (f: OverrideFieldMeta): number | null => {
    if (f.kind === 'conc') {
      return parseNumText(concVals[f.key as ConcFieldKey], true);
    }
    return readDurationSeconds(durVals[f.key as DurFieldKey]);
  };

  const hasZero = !isTenantScope && visibleFields.some((f) => readFieldValue(f) === 0);

  let warnText = '';
  let sparkWarning = false;
  if (!isTenantScope && curGroup && tenantCeilings[curGroup.tenant]) {
    const ceil = tenantCeilings[curGroup.tenant];
    const trinoQuota = Number(ceil.trinoQuota || 0);
    const sparkQuota = Number(ceil.sparkQuota || 0);
    const newTrinoG = Number(parseNumText(concVals.trinoMaxConcurrency, true) || 0);
    const newTrinoA = Number(parseNumText(concVals.trinoMaxConcurrencyPerAccount, true) || 0);
    const newSparkG = sparkEnabled ? Number(parseNumText(concVals.sparkMaxConcurrency, true) || 0) : 0;
    const newSparkA = sparkEnabled ? Number(parseNumText(concVals.sparkMaxConcurrencyPerAccount, true) || 0) : 0;
    const maxTrino = Math.max(newTrinoG, newTrinoA);
    const maxSpark = Math.max(newSparkG, newSparkA);
    if (trinoQuota > 0 && maxTrino > trinoQuota) {
      warnText = `所填 Trino 并发（${maxTrino}）超过租户当前 Trino 总配额上限（${trinoQuota}）。组内临时提额不能突破租户配额，请发起「租户级额外并发」审批。`;
    } else if (sparkQuota > 0 && maxSpark > sparkQuota) {
      sparkWarning = true;
      warnText = `所填 Spark 并发（${maxSpark}）超过租户常驻配额（${sparkQuota}）。如需提高实际并发，请申请调整租户常驻配额，并核对 Workspace 上限。`;
    }
  }

  return (
    <FormSheet
      sheet={sheet}
      kind="panel"
      doneText={(r) => {
        const { until, spark } = (r as { until?: Date; spark?: boolean } | null) ?? {};
        if (spark) return `已保存提额记录${until ? `，${fmtClock(until)} 到期` : ''}。${SPARK_OVERRIDE_NOTE}`;
        return until ? `${effect('已保存')}，${fmtClock(until)} 自动恢复` : effect('已保存');
      }}
      onValidate={() => {
        const next: Record<string, string | null> = {};
        if (!isTenantScope && !resourceGroup) next.resourceGroup = '请选择。';
        if (isTenantScope) {
          if (!tenant) next.tenant = '请选择。';
          if (!engine) next.engine = '请选择。';
          const ecVal = parseNumText(extraConcurrencyText, true);
          const ecErr = validateNum(ecVal, { min: 1, max: 2147483647, required: true });
          if (ecErr) next.extraConcurrency = ecVal === null ? '请填写。' : ecErr;
        }
        if (scope === 'account' && !account.trim()) {
          next.account = '请填写。';
        }
        if (!isTenantScope) {
          for (const f of visibleFields) {
            if (f.kind === 'conc') {
              const v = readFieldValue(f);
              const e = validateNum(v, { integer: true, min: 0 });
              if (e) next[f.key] = e;
            } else {
              const e = checkDuration(durVals[f.key as DurFieldKey], { min: 0 });
              if (e) next[f.key] = e;
            }
          }
          for (const [gk, ak, eng] of CONC_ENGINE_PAIRS) {
            if (!sparkEnabled && eng === 'spark') continue;
            if (next[gk] || next[ak]) continue;
            const gv = parseNumText(concVals[gk], true);
            const av = parseNumText(concVals[ak], true);
            if (gv !== null && av !== null && gv > 0 && av > 0 && av > gv) {
              next[ak] = '每个账号并发不能大于全组并发。';
            }
          }
        }
        const ttlErr = checkDuration(ttlDur, { min: 60, max: MAX_TTL, required: true });
        if (ttlErr) next.ttlSeconds = ttlErr;
        if (!reason.trim()) next.reason = '请填写。';

        setErrors(next);
        if (Object.values(next).some(Boolean)) return { fieldErrors: next };

        if (!isTenantScope && !visibleFields.some((f) => !isNil(readFieldValue(f)))) {
          return { banner: '至少填一项新的上限。' };
        }
        return true;
      }}
      onApiFieldError={(field, msg) => {
        const rendered = new Set<string>(['scope', 'ttlSeconds', 'reason']);
        if (!isTenantScope) {
          rendered.add('resourceGroup');
          for (const f of visibleFields) rendered.add(f.key);
        }
        if (platformAdmin && isTenantScope) {
          rendered.add('tenant');
          rendered.add('engine');
          rendered.add('extraConcurrency');
        }
        if (scope !== 'group') {
          rendered.add('account');
        }
        if (!rendered.has(field)) return false;
        setErrors((prev) => ({ ...prev, [field]: msg }));
        return true;
      }}
      onSubmit={async () => {
        const ttlSeconds = readDurationSeconds(ttlDur) || 3600;
        const body: Record<string, unknown> = { ttlSeconds, reason: reason.trim() };
        if (isTenantScope) {
          Object.assign(body, {
            tenant,
            engine,
            account: account.trim() || null,
            extraConcurrency: parseNumText(extraConcurrencyText, true),
          });
        } else {
          Object.assign(body, {
            resourceGroup,
            account: scope === 'account' ? account.trim() : null,
            maxConcurrency: null,
            maxConcurrencyPerAccount: null,
            // 创建请求沿用完整的空字段契约，旧字段不参与提额。
            dbMaxConcurrency: null,
            dbMaxConcurrencyPerAccount: null,
            spark1dSec: null,
            spark7dSec: null,
          });
          for (const f of EDIT_FIELDS) {
            if (!sparkEnabled && f.engine === 'spark') {
              body[f.key] = null;
              continue;
            }
            const v = readFieldValue(f);
            body[f.key] = isNil(v) ? null : v;
          }
        }
        await api.post('/api/v1/quota-overrides', body);
        opts.onSaved?.();
        return { until: new Date(Date.now() + ttlSeconds * 1000), spark: hasSparkRegistration(body) };
      }}
    >
      <Field name="scope" label="提额范围">
        <RadioGroup
          options={scopes}
          value={scope}
          onChange={(v) => {
            setScope(v);
            setErrors({});
          }}
        />
      </Field>

      {!isTenantScope ? (
        <Field name="resourceGroup" label="资源组" htmlFor={rgId} required error={errors.resourceGroup}>
          <select
            id={rgId}
            className="input"
            value={resourceGroup}
            onChange={(e) => {
              setResourceGroup(e.target.value);
              clearErr('resourceGroup');
            }}
          >
            {rgOptions.map((o) => (
              <option key={o.value} value={o.value}>
                {o.label}
              </option>
            ))}
          </select>
        </Field>
      ) : null}

      {platformAdmin && isTenantScope ? (
        <>
          <Field name="tenant" label="租户" htmlFor={tenantId} required error={errors.tenant}>
            <select
              id={tenantId}
              className="input"
              value={tenant}
              onChange={(e) => {
                setTenant(e.target.value);
                clearErr('tenant');
              }}
            >
              {tenantOptions.map((o) => (
                <option key={o.value} value={o.value}>
                  {o.label}
                </option>
              ))}
            </select>
          </Field>
          <Field name="engine" label="引擎" htmlFor={engineId} required error={errors.engine}>
            <select
              id={engineId}
              className="input"
              value={engine}
              onChange={(e) => {
                setEngine(e.target.value);
                clearErr('engine');
              }}
            >
              <option value="">请选择</option>
              <option value="trino">Trino</option>
              <option value="spark">Spark（仅登记）</option>
            </select>
          </Field>
        </>
      ) : null}

      {(isTenantScope ? engine === 'spark' : sparkEnabled) ? (
        <p className="field-hint">
          {SPARK_OVERRIDE_NOTE}{SPARK_CONNECT_LIMIT}
        </p>
      ) : null}

      {scope !== 'group' ? (
        <Field
          name="account"
          label="账号"
          htmlFor={accountId}
          required={scope === 'account'}
          hint={!isTenantScope ? undefined : engine === 'spark'
            ? '选填。留空时登记为全租户共享，填写后登记到该账号。'
            : '选填。留空时全租户共享新增并发，填写后仅该账号能使用。'}
          error={errors.account}
        >
          <input
            id={accountId}
            type="text"
            className="input"
            placeholder="账号名"
            maxLength={128}
            autoComplete="off"
            spellCheck={false}
            aria-required={scope === 'account' ? 'true' : 'false'}
            aria-invalid={errors.account ? true : undefined}
            aria-describedby={errors.account ? `${accountId}-error` : undefined}
            value={account}
            onChange={(e) => {
              setAccount(e.target.value);
              clearErr('account');
            }}
          />
        </Field>
      ) : null}

      {platformAdmin && isTenantScope ? (
        <Field
          name="extraConcurrency"
          label="增加的并发数"
          htmlFor={extraConcId}
          required
          error={errors.extraConcurrency}
        >
          <NumberInput
            id={extraConcId}
            value={extraConcurrencyText}
            onChange={(v) => {
              setExtraConcurrencyText(v);
              clearErr('extraConcurrency');
            }}
            placeholder="正整数"
            suffix="个"
          />
        </Field>
      ) : null}

      {!isTenantScope ? (
        <>
          <FormSection title="新的上限" tipKey="raiseValues" />
          <div className="gcp-subhead" style={{ marginBottom: '8px' }}>
            <span>分引擎并发上限</span>
          </div>
          <div className="grid-form" style={{ '--cols': 2 } as React.CSSProperties}>
            <span className="gf-head" aria-hidden="true" />
            <span className="gf-head" aria-hidden="true">
              现在
            </span>
            <span className="gf-head" aria-hidden="true">
              改为
            </span>
            {visibleConcFields.map((f) => {
              const rowLabel = perAccount ? f.account : f.group;
              const nowText = curGroup ? fmtValue(f.kind, resolveBaseVal(curGroup, f, perAccount)) : '—';
              const concKey = f.key as ConcFieldKey;
              return (
                <React.Fragment key={f.key}>
                  <span className="gf-label-wrap" style={{ display: 'inline-flex', alignItems: 'center', gap: '6px' }}>
                    {f.engine ? <span className={`conc-dot is-${f.engine}`} aria-hidden="true" /> : null}
                    <span className="gf-label">{rowLabel}</span>
                    {perAccount && f.accountTip ? (
                      <Tip text="这个账号提交查询时，全组的该引擎并发按这个值判断。" label="全组并发说明" />
                    ) : null}
                  </span>
                  <span className="gf-value">{nowText}</span>
                  <Field
                    name={f.key}
                    label="改为"
                    labelPrefix={rowLabel}
                    labelClass="gf-cell-label"
                    error={errors[f.key]}
                  >
                    <NumberInput
                      value={concVals[concKey]}
                      onChange={(v) => {
                        setConcVals((prev) => ({ ...prev, [concKey]: v }));
                        const pair = CONC_ENGINE_PAIRS.find(([gk]) => gk === concKey);
                        clearErr(concKey, ...(pair ? [pair[1]] : []));
                      }}
                      placeholder="不改"
                      suffix="个"
                    />
                  </Field>
                </React.Fragment>
              );
            })}
          </div>

          <div className="gcp-subhead" style={{ marginTop: '14px', marginBottom: '8px' }}>
            <span>Trino 累计 CPU 上限</span>
          </div>
          <div className="grid-form" style={{ '--cols': 2 } as React.CSSProperties}>
            <span className="gf-head" aria-hidden="true" />
            <span className="gf-head" aria-hidden="true">
              现在
            </span>
            <span className="gf-head" aria-hidden="true">
              改为
            </span>
            {visibleDurFields.map((f) => {
              const rowLabel = perAccount ? f.account : f.group;
              const nowText = curGroup ? fmtValue(f.kind, resolveBaseVal(curGroup, f, perAccount)) : '—';
              const durKey = f.key as DurFieldKey;
              return (
                <React.Fragment key={f.key}>
                  <span className="gf-label-wrap" style={{ display: 'inline-flex', alignItems: 'center', gap: '6px' }}>
                    {f.engine ? <span className={`conc-dot is-${f.engine}`} aria-hidden="true" /> : null}
                    <span className="gf-label">{rowLabel}</span>
                  </span>
                  <span className="gf-value">{nowText}</span>
                  <Field
                    name={f.key}
                    label="改为"
                    labelPrefix={rowLabel}
                    labelClass="gf-cell-label"
                    error={errors[f.key]}
                  >
                    <DurationInput
                      state={durVals[durKey]}
                      onChange={(st) => {
                        setDurVals((prev) => ({ ...prev, [durKey]: st }));
                        clearErr(f.key);
                      }}
                      units={['m', 'h']}
                      placeholder="不改"
                    />
                  </Field>
                </React.Fragment>
              );
            })}
          </div>

          {!sparkEnabled ? (
            <p className="field-hint" style={{ marginTop: '6px' }}>
              该资源组未指定 Spark Engine，已隐藏 Spark 相关提额项。
            </p>
          ) : null}
          <p className="field-hint" hidden={!hasZero} aria-live="polite">
            并发填 0 表示不限。Trino CPU 上限填 0 会拒绝新的 Trino 查询。
          </p>
          {warnText ? (
            <div className="ceiling-warn" role="alert">
              <div>
                <strong>超过租户配额上限</strong>
                <div style={{ marginTop: '2px' }}>{warnText}</div>
              </div>
              {platformAdmin || sparkWarning ? null : (
                <Btn
                  kind="danger"
                  className="btn-sm"
                  onClick={() => {
                    sheet.markClean();
                    sheet.close();
                    if (opts.onEscalateApproval) opts.onEscalateApproval();
                    else go('my-resources');
                  }}
                >
                  改为发起租户级额外并发审批
                </Btn>
              )}
            </div>
          ) : null}
        </>
      ) : null}

      <div className="form-section" />
      <Field
        name="ttlSeconds"
        label="有效时长"
        htmlFor={ttlId}
        required
        hint="1 分钟到 30 天"
        error={errors.ttlSeconds}
      >
        <DurationInput
          id={ttlId}
          state={ttlDur}
          onChange={(st) => {
            setTtlDur(st);
            clearErr('ttlSeconds');
          }}
          units={['m', 'h', 'd']}
          placeholder=""
          presets={TTL_PRESETS}
        />
      </Field>
      <Field name="reason" label="原因" htmlFor={reasonId} required error={errors.reason}>
        <textarea
          id={reasonId}
          className="input"
          rows={2}
          maxLength={255}
          placeholder="例如：大促期间报表加量，负责人已同意"
          value={reason}
          onChange={(e) => {
            setReason(e.target.value);
            clearErr('reason');
          }}
        />
      </Field>
    </FormSheet>
  );
};

const OverridePanelLoader: React.FC<{ sheet: SheetContext; opts: OpenOverridePanelOpts }> = ({ sheet, opts }) => {
  const needsGroups = opts.groups === undefined;
  const needsCeilings = opts.tenantCeilings === undefined && opts.tenants === undefined;

  const initialCeilings: Record<string, any> = opts.tenantCeilings
    ? opts.tenantCeilings
    : opts.tenants
      ? Object.fromEntries(opts.tenants.map((t) => [t.id, t]))
      : {};

  const [state, setState] = useState<{
    loading: boolean;
    error: unknown;
    groups: any[];
    tenantCeilings: Record<string, any>;
  }>({
    loading: needsGroups || needsCeilings,
    error: null,
    groups: opts.groups || [],
    tenantCeilings: initialCeilings,
  });

  const sheetRef = useRef(sheet);
  sheetRef.current = sheet;

  useEffect(() => {
    if (!needsGroups && !needsCeilings) return;
    let alive = true;
    (async () => {
      try {
        const rgQuery = opts.tenant ? { tenant: opts.tenant } : tenantQuery();
        const [rgRes, tsRes] = await Promise.all([
          needsGroups ? api.get(`/api/v1/resource-groups${query(rgQuery)}`) : Promise.resolve(null),
          needsCeilings ? api.get('/api/v1/tenants').catch(() => null) : Promise.resolve(null),
        ]);
        if (!alive) return;
        const nextGroups = rgRes ? rgRes.resourceGroups || [] : opts.groups || [];
        const nextCeilings = tsRes
          ? Object.fromEntries((tsRes.tenants || []).map((t: any) => [t.id, t]))
          : initialCeilings;
        setState({ loading: false, error: null, groups: nextGroups, tenantCeilings: nextCeilings });
      } catch (e) {
        if (!alive) return;
        if (isHandledError(e)) {
          sheetRef.current.close();
          return;
        }
        setState((prev) => ({ ...prev, loading: false, error: e }));
      }
    })();
    return () => {
      alive = false;
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [needsGroups, needsCeilings, opts.tenant]);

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
  return (
    <OverrideCreateForm
      sheet={sheet}
      groups={state.groups}
      tenantCeilings={state.tenantCeilings}
      opts={opts}
    />
  );
};

export function openOverridePanel(opts: OpenOverridePanelOpts = {}): void {
  openPanel({
    title: '新建临时提额',
    render: (sheet) => <OverridePanelLoader sheet={sheet} opts={opts} />,
  });
}

/* ---------------- 临时提额页面 ---------------- */

export default function OverridesPage(): React.ReactElement {
  const platformAdmin = useAppStore((s) => s.platformAdmin);
  const tenant = useAppStore((s) => s.tenant);

  const [showExpired, setShowExpired] = useState(false);
  const [loaded, setLoaded] = useState(false);
  const [overrides, setOverrides] = useState<any[] | null>(null);
  const [groups, setGroups] = useState<any[]>([]);
  const [tenantCeilings, setTenantCeilings] = useState<Record<string, any>>({});
  const [err, setErr] = useState<unknown>(null);
  const aliveRef = useRef(true);

  const load = useCallback(async (expired: boolean) => {
    try {
      const [ov, rg, ts] = await Promise.all([
        api.get(`/api/v1/quota-overrides${query({ ...tenantQuery(), includeExpired: expired ? 'true' : 'false' })}`),
        api.get(`/api/v1/resource-groups${query(tenantQuery())}`),
        api.get('/api/v1/tenants').catch(() => null),
      ]);
      if (!aliveRef.current) return;
      setGroups(rg.resourceGroups || []);
      setTenantCeilings(Object.fromEntries(((ts && ts.tenants) || []).map((t: any) => [t.id, t])));
      setOverrides(ov.overrides || []);
      setErr(null);
      setLoaded(true);
    } catch (e) {
      if (!aliveRef.current || isHandledError(e)) return;
      setErr(e);
    }
  }, []);

  useEffect(() => {
    aliveRef.current = true;
    void load(showExpired);
    return () => {
      aliveRef.current = false;
    };
  }, [load, showExpired, tenant]);

  return (
    <PageLayout
      title="临时提额"
      desc={`Trino 提额到期自动恢复。${SPARK_OVERRIDE_NOTE}`}
      crumbs={crumbsFor('overrides')}
      actions={
        <>
          {!platformAdmin ? (
            <a className="btn btn-text" href={hashFor('changes', { tab: 'changes' })}>
              变更记录
            </a>
          ) : null}
          <Btn
            kind="primary"
            disabled={!loaded}
            onClick={() =>
              openOverridePanel({
                groups,
                tenantCeilings,
                onSaved: () => void load(showExpired),
              })
            }
          >
            新建临时提额
          </Btn>
        </>
      }
    >
      <Toolbar
        start={
          <Segmented
            label="显示哪些"
            options={[
              { value: 'active', label: '生效中' },
              { value: 'recent', label: '含近 7 天已结束' },
            ]}
            value={showExpired ? 'recent' : 'active'}
            onChange={(v) => setShowExpired(v === 'recent')}
          />
        }
      />
      {err ? (
        <ErrorBlock err={err} retry={() => void load(showExpired)} what="临时提额" />
      ) : overrides === null ? (
        <LoadingBlock />
      ) : (
        <OverridesTable
          list={overrides}
          groups={groups}
          reload={() => void load(showExpired)}
          showExpired={showExpired}
        />
      )}
    </PageLayout>
  );
}
