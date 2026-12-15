// 用量审计：资源组及账号用量水位、用量清零、操作记录与强制释放并发。

import React, { useCallback, useEffect, useId, useMemo, useRef, useState } from 'react';
import { api, ApiError } from '../api/client';
import { Board, BoardRow } from '../components/Board';
import { DataTable, type Column } from '../components/DataTable';
import { Field, FormErrorBanner, RadioGroup } from '../components/FormFields';
import { Gauge, type GaugeRaise } from '../components/Gauge';
import {
  Btn,
  Card,
  EmptyContent,
  EmptyState,
  ErrorBlock,
  Facts,
  LoadingBlock,
  Notice,
  PageLayout,
  RowActions,
  Status,
  Tabs,
  type KvPair,
} from '../components/Primitives';
import { Tip } from '../components/Tip';
import {
  fmtClock,
  fmtCount,
  fmtDateTime,
  fmtFull,
  fmtMs,
  fmtNum,
  fmtOperator,
  fmtTimeOfDay,
  METER_LABEL,
} from '../lib/format';
import { crumbsFor } from '../lib/nav';
import { enc, hashFor, query } from '../lib/url';
import {
  go,
  openModal,
  replaceParams,
  showTenantColumn,
  tenantName,
  tenantQuery,
  toast,
  useAppStore,
  type SheetContext,
} from '../store/appStore';

const REFRESH_MS = 15000;
const isNil = (v: unknown): v is null | undefined => v === null || v === undefined;
const concLimit = (v: unknown): number | null => (isNil(v) || Number(v) === 0 ? null : Number(v));
const secToMs = (v: unknown): number | null => (isNil(v) ? null : Number(v) * 1000);
/** 网关在单个 Spark Engine 没有登记上限时按 20 算。 */
const POOL_DEFAULT = 20;

interface ResourceGroupItem {
  name: string;
  tenant: string;
  isDefault?: boolean;
  sparkPool?: string | null;
  maxConcurrency?: number | null;
  maxConcurrencyPerAccount?: number | null;
  trinoMaxConcurrency?: number | null;
  trinoMaxConcurrencyPerAccount?: number | null;
  sparkMaxConcurrency?: number | null;
  sparkMaxConcurrencyPerAccount?: number | null;
  dbMaxConcurrency?: number | null;
  dbMaxConcurrencyPerAccount?: number | null;
  cpu1dSec?: number | null;
  cpu7dSec?: number | null;
  accountCpu1dSec?: number | null;
  accountCpu7dSec?: number | null;
  spark1dSec?: number | null;
  spark7dSec?: number | null;
  accountSpark1dSec?: number | null;
  accountSpark7dSec?: number | null;
  [key: string]: unknown;
}

interface SparkPoolItem {
  name: string;
  maxConcurrency?: number | null;
}

interface OverrideItem {
  id?: string | number;
  resourceGroup?: string | null;
  account?: string | null;
  expiresAt?: string | null;
  [key: string]: unknown;
}

interface UsageData {
  groupConcurrency?: number | null;
  accountConcurrency?: number | null;
  trinoGroupConcurrency?: number | null;
  trinoGroupConcurrencyLimit?: number | null;
  sparkGroupConcurrency?: number | null;
  sparkGroupConcurrencyLimit?: number | null;
  dbGroupConcurrency?: number | null;
  dbGroupConcurrencyLimit?: number | null;
  trinoAccountConcurrency?: number | null;
  trinoAccountConcurrencyLimit?: number | null;
  sparkAccountConcurrency?: number | null;
  sparkAccountConcurrencyLimit?: number | null;
  dbAccountConcurrency?: number | null;
  dbAccountConcurrencyLimit?: number | null;
  sparkPoolConcurrency?: number | null;
  cpu1dMs?: number | null;
  cpu7dMs?: number | null;
  spark1dMs?: number | null;
  spark7dMs?: number | null;
  account_cpu1dMs?: number | null;
  accountCpu1dMs?: number | null;
  account_cpu7dMs?: number | null;
  accountCpu7dMs?: number | null;
  account_spark1dMs?: number | null;
  accountSpark1dMs?: number | null;
  account_spark7dMs?: number | null;
  accountSpark7dMs?: number | null;
  activeQueryIds?: string[];
  trinoConcurrency?: number | null;
  sparkConcurrency?: number | null;
  [key: string]: unknown;
}

interface EffectiveResp {
  limits?: Record<string, unknown>;
  overridesApplied?: Array<string | number>;
}

interface TenantDetail {
  id?: string;
  trinoQuota?: number | null;
  sparkQuota?: number | null;
}

interface UsageSnapshot {
  group: ResourceGroupItem;
  account: string;
  pools: SparkPoolItem[];
  tenantUsage: UsageData | null;
  tenant: TenantDetail | null;
  usage: UsageData | null;
  usageError: unknown;
  effective: EffectiveResp | null;
  effectiveError: unknown;
  overrides: OverrideItem[];
}

interface ResetLogEntry {
  id: string | number;
  createdAt?: string | null;
  operator?: string | null;
  tenant?: string | null;
  action?: string | null;
  target?: unknown;
  reason?: string | null;
  result?: unknown;
}

/* ---------------- 清零（用量页和概览共用） ---------------- */

export interface ResetFormValues {
  resourceGroup?: string;
  target?: string;
  account?: string;
  meter?: string;
  scope?: string;
}

export function resetConsequence(v: ResetFormValues): string {
  const when = v.scope === '7d' ? '近 7 天' : '今天';
  const meter = (v.meter && METER_LABEL[v.meter]) || v.meter || '';
  const rg = v.resourceGroup || '这个资源组';
  if (v.target === 'account') {
    return `只清掉账号 ${v.account || '（未填）'} 在 ${rg} ${when}的 ${meter} 用量，全组总用量不变。立即生效，不能撤销。`;
  }
  return `清掉 ${rg} 全组${when}的 ${meter} 用量，组里每个账号的也一起清掉。立即生效，不能撤销。`;
}

export interface ResetDialogOptions {
  resourceGroup?: string;
  rg?: string;
  tenant?: string;
  account?: string;
  meter?: string;
  scope?: string;
  groups?: string[];
  accounts?: string[];
  onDone?: () => void;
}

const ResetUsageModal: React.FC<{
  sheet: SheetContext;
  opts: ResetDialogOptions;
}> = ({ sheet, opts }) => {
  const initialRg = opts.rg ?? opts.resourceGroup ?? '';
  const formId = useId();
  const rgId = useId();
  const acctId = useId();
  const reasonId = useId();
  const listId = useId();

  const [groups, setGroups] = useState<string[] | null>(opts.groups ? [...opts.groups] : null);
  const [resourceGroup, setResourceGroup] = useState<string>(initialRg || opts.groups?.[0] || '');
  const [target, setTarget] = useState<'group' | 'account'>(opts.account ? 'account' : 'group');
  const [account, setAccount] = useState<string>(opts.account || '');
  const [meter, setMeter] = useState<'cpu' | 'spark'>(opts.meter === 'spark' ? 'spark' : 'cpu');
  const [scope, setScope] = useState<'1d' | '7d'>(opts.scope === '7d' ? '7d' : '1d');
  const [reason, setReason] = useState<string>('');
  const [errors, setErrors] = useState<Record<string, string | null>>({});
  const [banner, setBanner] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    if (opts.groups) return;
    let alive = true;
    (async () => {
      try {
        const tq = opts.tenant ? { tenant: opts.tenant } : tenantQuery();
        const d = (await api.get(`/api/v1/resource-groups${query(tq)}`)) as {
          resourceGroups?: Array<{ name: string }>;
        };
        if (!alive) return;
        const names = (d.resourceGroups || []).map((g) => g.name);
        setGroups(names);
        setResourceGroup((cur) => cur || names[0] || '');
      } catch (e) {
        if (!alive) return;
        if (e instanceof ApiError && e.handled) {
          sheet.close();
          return;
        }
        const fallback = initialRg ? [initialRg] : [];
        setGroups(fallback);
        setResourceGroup((cur) => cur || fallback[0] || '');
      }
    })();
    return () => {
      alive = false;
    };
  }, [initialRg, opts.groups, opts.tenant, sheet]);

  if (groups === null) {
    return (
      <div className="modal-body">
        <LoadingBlock />
      </div>
    );
  }

  const selectOptions =
    resourceGroup && !groups.includes(resourceGroup) ? [...groups, resourceGroup] : groups;

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (busy) return;
    setBanner(null);
    const nextErrs: Record<string, string | null> = {};
    if (!resourceGroup) nextErrs.resourceGroup = '请填写这一项。';
    if (target === 'account' && !account.trim()) nextErrs.account = '请填写这一项。';
    if (!reason.trim()) nextErrs.reason = '请填写这一项。';
    setErrors(nextErrs);
    if (Object.values(nextErrs).some(Boolean)) return;

    setBusy(true);
    try {
      const body: Record<string, string> = {
        resourceGroup,
        meter,
        scope,
        reason: reason.trim(),
      };
      if (target === 'account') body.account = account.trim();
      const r = (await api.post('/api/v1/usage/reset', body)) as { clearedMs?: number | null };
      sheet.markClean();
      sheet.close();
      toast(r && !isNil(r.clearedMs) ? `已清零 ${fmtMs(r.clearedMs)}，立即生效` : '已清零，立即生效');
      opts.onDone?.();
    } catch (err) {
      if (err instanceof ApiError && err.handled) return;
      if (err instanceof ApiError) {
        const rendered = new Set([
          'resourceGroup',
          'target',
          'meter',
          'scope',
          'reason',
          ...(target === 'account' ? ['account'] : []),
        ]);
        if (err.field && rendered.has(err.field)) {
          setErrors((prev) => ({ ...prev, [err.field!]: err.message }));
        } else {
          setBanner(err.message);
        }
      } else {
        console.error(err);
        setBanner('操作未完成，请刷新页面后重试。');
      }
    } finally {
      setBusy(false);
    }
  };

  const consequence = resetConsequence({
    resourceGroup,
    target,
    account: account.trim(),
    meter,
    scope,
  });

  return (
    <>
      <div className="modal-body" onInput={() => sheet.markDirty()} onChange={() => sheet.markDirty()}>
        <form id={formId} className="form" noValidate onSubmit={(e) => void handleSubmit(e)}>
          <FormErrorBanner message={banner} />
          <Field name="resourceGroup" label="资源组" htmlFor={rgId} required error={errors.resourceGroup}>
            <select
              id={rgId}
              className="input"
              aria-required="true"
              aria-invalid={errors.resourceGroup ? 'true' : undefined}
              disabled={selectOptions.length === 0}
              value={resourceGroup}
              onChange={(e) => {
                setResourceGroup(e.target.value);
                if (errors.resourceGroup) setErrors((p) => ({ ...p, resourceGroup: null }));
              }}
            >
              {selectOptions.length === 0 ? (
                <option value="">暂无可用资源组</option>
              ) : (
                selectOptions.map((n) => (
                  <option key={n} value={n}>
                    {n}
                  </option>
                ))
              )}
            </select>
          </Field>
          <Field name="target" label="清零范围">
            <RadioGroup
              options={[
                { value: 'group', label: '全组' },
                { value: 'account', label: '指定账号' },
              ]}
              value={target}
              onChange={(v) => setTarget(v as 'group' | 'account')}
            />
          </Field>
          {target === 'account' ? (
            <Field name="account" label="账号" htmlFor={acctId} required error={errors.account}>
              <input
                id={acctId}
                type="text"
                className="input"
                list={opts.accounts && opts.accounts.length ? listId : undefined}
                placeholder="账号名"
                maxLength={128}
                autoComplete="off"
                spellCheck={false}
                aria-required="true"
                aria-invalid={errors.account ? 'true' : undefined}
                value={account}
                onChange={(e) => {
                  setAccount(e.target.value);
                  if (errors.account) setErrors((p) => ({ ...p, account: null }));
                }}
              />
            </Field>
          ) : null}
          <Field name="meter" label="计量项">
            <RadioGroup
              options={[
                { value: 'cpu', label: 'Trino CPU' },
                { value: 'spark', label: 'Spark' },
              ]}
              value={meter}
              onChange={(v) => setMeter(v as 'cpu' | 'spark')}
            />
          </Field>
          <Field name="scope" label="统计周期">
            <RadioGroup
              options={[
                { value: '1d', label: '今天' },
                { value: '7d', label: '近 7 天（含今天）' },
              ]}
              value={scope}
              onChange={(v) => setScope(v as '1d' | '7d')}
            />
          </Field>
          <Field name="reason" label="原因" htmlFor={reasonId} required error={errors.reason}>
            <textarea
              id={reasonId}
              className="input"
              rows={2}
              maxLength={255}
              placeholder="例如：月底报表补跑，负责人已同意"
              aria-required="true"
              aria-invalid={errors.reason ? 'true' : undefined}
              value={reason}
              onChange={(e) => {
                setReason(e.target.value);
                if (errors.reason) setErrors((p) => ({ ...p, reason: null }));
              }}
            />
          </Field>
          {opts.accounts && opts.accounts.length ? (
            <datalist id={listId}>
              {opts.accounts.map((a) => (
                <option key={a} value={a} />
              ))}
            </datalist>
          ) : null}
        </form>
      </div>
      <p className="preview preview-pinned" aria-live="polite">
        {consequence}
      </p>
      <div className="modal-footer">
        <Btn onClick={() => void sheet.requestClose()}>取消</Btn>
        <Btn type="submit" form={formId} kind="danger" disabled={busy || selectOptions.length === 0}>
          {busy ? '确认清零中…' : '确认清零'}
        </Btn>
      </div>
    </>
  );
};

/** 用量清零对话框（概览、用量页共用）。groups 不给时自己读资源组列表。 */
export function openResetDialog(opts: ResetDialogOptions = {}): void {
  openModal({
    title: '用量清零',
    render: (sheet) => <ResetUsageModal sheet={sheet} opts={opts} />,
  });
}

/* ---------------- 强制释放并发 & 终止查询对话框 ---------------- */

const ReleaseSlotModal: React.FC<{
  sheet: SheetContext;
  onDone: () => void;
}> = ({ sheet, onDone }) => {
  const formId = useId();
  const qidId = useId();
  const [queryId, setQueryId] = useState('');
  const [error, setError] = useState<string | null>(null);
  const [banner, setBanner] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (busy) return;
    setBanner(null);
    const trimmed = queryId.trim();
    if (!trimmed) {
      setError('请填写这一项。');
      return;
    }
    if (trimmed.startsWith('p_')) {
      setError('该查询尚处于提交阶段，60 秒内会自动释放，无需手动操作。');
      return;
    }
    setError(null);
    setBusy(true);
    try {
      const r = (await api.post('/api/v1/slots/release', { queryId: trimmed })) as {
        released?: boolean;
      };
      sheet.markClean();
      sheet.close();
      toast(r && r.released === false ? '该查询当前未占用并发计数，可能已自动释放' : '已强制释放并发，立即生效');
      onDone();
    } catch (err) {
      if (err instanceof ApiError && err.handled) return;
      if (err instanceof ApiError) {
        if (err.field === 'queryId' || ['BAD_REQUEST', 'VALIDATION_FAILED', 'NOT_FOUND'].includes(err.code)) {
          setError(err.message);
        } else {
          setBanner(err.message);
        }
      } else {
        console.error(err);
        setBanner('操作未完成，请刷新页面后重试。');
      }
    } finally {
      setBusy(false);
    }
  };

  return (
    <>
      <div className="modal-body" onInput={() => sheet.markDirty()} onChange={() => sheet.markDirty()}>
        <form id={formId} className="form" noValidate onSubmit={(e) => void handleSubmit(e)}>
          <FormErrorBanner message={banner} />
          <Field
            name="queryId"
            label="查询 ID"
            htmlFor={qidId}
            tipKey="releaseSlot"
            required
            error={error}
          >
            <input
              id={qidId}
              type="text"
              className="input input-wide"
              placeholder="例如 20261201_083012_00042_abcde"
              maxLength={200}
              autoComplete="off"
              spellCheck={false}
              aria-required="true"
              aria-invalid={error ? 'true' : undefined}
              value={queryId}
              onChange={(e) => {
                setQueryId(e.target.value);
                if (error) setError(null);
              }}
            />
          </Field>
        </form>
      </div>
      <p className="preview preview-pinned">仅清理网关并发计数，不会终止底层正在执行的查询。</p>
      <div className="modal-footer">
        <Btn onClick={() => void sheet.requestClose()}>取消</Btn>
        <Btn type="submit" form={formId} kind="danger" disabled={busy}>
          {busy ? '强制释放中…' : '强制释放'}
        </Btn>
      </div>
    </>
  );
};

function openReleaseDialog(onDone: () => void): void {
  openModal({
    title: '强制释放并发',
    render: (sheet) => <ReleaseSlotModal sheet={sheet} onDone={onDone} />,
  });
}

const CancelQueryModal: React.FC<{
  sheet: SheetContext;
  initialQueryId: string;
  onDone?: () => void;
}> = ({ sheet, initialQueryId, onDone }) => {
  const formId = useId();
  const qidId = useId();
  const reasonId = useId();
  const [queryId, setQueryId] = useState(initialQueryId);
  const [reason, setReason] = useState('');
  const [error, setError] = useState<string | null>(null);
  const [banner, setBanner] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (busy) return;
    setBanner(null);
    const trimmed = queryId.trim();
    if (!trimmed) {
      setError('请填写这一项。');
      return;
    }
    if (trimmed.startsWith('p_')) {
      setError('该查询尚处于提交阶段，60 秒内会自动超时，暂不支持终止。');
      return;
    }
    setError(null);
    setBusy(true);
    try {
      const r = (await api.post('/api/v1/queries/cancel', {
        queryId: trimmed,
        reason: reason.trim(),
      })) as { message?: string };
      sheet.markClean();
      sheet.close();
      toast((r && r.message) || '已发送终止指令');
      onDone?.();
    } catch (err) {
      if (err instanceof ApiError && err.handled) return;
      if (err instanceof ApiError) {
        if (err.field === 'queryId' || ['BAD_REQUEST', 'VALIDATION_FAILED', 'NOT_FOUND'].includes(err.code)) {
          setError(err.message);
        } else {
          setBanner(err.message);
        }
      } else {
        console.error(err);
        setBanner('操作未完成，请刷新页面后重试。');
      }
    } finally {
      setBusy(false);
    }
  };

  return (
    <>
      <div className="modal-body" onInput={() => sheet.markDirty()} onChange={() => sheet.markDirty()}>
        <form id={formId} className="form" noValidate onSubmit={(e) => void handleSubmit(e)}>
          <FormErrorBanner message={banner} />
          <Field name="queryId" label="查询 ID" htmlFor={qidId} required error={error}>
            <input
              id={qidId}
              type="text"
              className="input input-wide"
              placeholder="例如 20261205_083012_00042_abcde"
              maxLength={200}
              autoComplete="off"
              spellCheck={false}
              aria-required="true"
              aria-invalid={error ? 'true' : undefined}
              value={queryId}
              onChange={(e) => {
                setQueryId(e.target.value);
                if (error) setError(null);
              }}
            />
          </Field>
          <Field name="reason" label="终止原因" htmlFor={reasonId}>
            <textarea
              id={reasonId}
              className="input"
              rows={2}
              maxLength={255}
              placeholder="可选，例如：全表扫描拖慢共享引擎"
              value={reason}
              onChange={(e) => setReason(e.target.value)}
            />
          </Field>
        </form>
      </div>
      <p className="preview preview-pinned">网关仅在引擎确认查询已取消后释放并发名额。结果未确认时，请先核对查询状态。</p>
      <div className="modal-footer">
        <Btn onClick={() => void sheet.requestClose()}>取消</Btn>
        <Btn type="submit" form={formId} kind="danger" disabled={busy}>
          {busy ? '立即终止中…' : '立即终止'}
        </Btn>
      </div>
    </>
  );
};

function openCancelQueryDialog(initialQueryId: string, onDone?: () => void): void {
  openModal({
    title: '终止运行中查询',
    render: (sheet) => (
      <CancelQueryModal sheet={sheet} initialQueryId={initialQueryId} onDone={onDone} />
    ),
  });
}

/* ---------------- 用量指标映射与渲染 ---------------- */

// 资源组字段 → 临时提额里对应的字段（按账号的提额替换的是“每个账号”的上限）。
const OVERRIDE_FIELD: Record<string, string> = {
  maxConcurrency: 'maxConcurrency',
  maxConcurrencyPerAccount: 'maxConcurrencyPerAccount',
  trinoMaxConcurrency: 'trinoMaxConcurrency',
  trinoMaxConcurrencyPerAccount: 'trinoMaxConcurrencyPerAccount',
  sparkMaxConcurrency: 'sparkMaxConcurrency',
  sparkMaxConcurrencyPerAccount: 'sparkMaxConcurrencyPerAccount',
  dbMaxConcurrency: 'dbMaxConcurrency',
  dbMaxConcurrencyPerAccount: 'dbMaxConcurrencyPerAccount',
  cpu1dSec: 'cpu1dSec',
  cpu7dSec: 'cpu7dSec',
  spark1dSec: 'spark1dSec',
  spark7dSec: 'spark7dSec',
  accountCpu1dSec: 'cpu1dSec',
  accountCpu7dSec: 'cpu7dSec',
  accountSpark1dSec: 'spark1dSec',
  accountSpark7dSec: 'spark7dSec',
};

function serverDetail(err: unknown, platformAdmin: boolean): string | null {
  if (!platformAdmin || !(err instanceof ApiError)) return null;
  return err.data && typeof err.data.message === 'string' ? err.data.message : null;
}

interface MetricSpec {
  title: string;
  label: string;
  used: number | null | undefined;
  limit: number | null;
  base: number | null;
  fmt: (v: number) => string;
  field: string;
  toUnit: (v: unknown) => number | null;
}

interface ScopeColumn {
  label: string;
  tip?: string;
  metrics: MetricSpec[];
}

function scopeColumns(args: {
  scope: 'group' | 'account';
  U: UsageData | null;
  limits: Record<string, unknown>;
  group: ResourceGroupItem;
}): ScopeColumn[] {
  const { scope, U, limits, group } = args;
  const acct = scope === 'account';
  const pick = (a: string, b: string): number | null => {
    if (!U) return null;
    const val = U[a] ?? U[b] ?? null;
    return val === null || val === undefined ? null : Number(val);
  };
  const ms = (v: unknown): number | null => (isNil(v) ? null : Number(v) * 1000);
  const usageMetric = (
    title: string,
    lbl: string,
    usedKey: string,
    usedAlt: string,
    field: string,
  ): MetricSpec => ({
    title,
    label: lbl,
    used: pick(usedKey, usedAlt),
    limit: secToMs(limits[field]),
    base: secToMs(group[field]),
    fmt: fmtMs,
    field,
    toUnit: ms,
  });

  const concMetrics: MetricSpec[] = [
    {
      title: 'Trino Engine',
      label: 'Trino Engine 并发',
      used: U
        ? acct
          ? (U.trinoAccountConcurrency ?? U.accountConcurrency)
          : (U.trinoGroupConcurrency ?? U.groupConcurrency)
        : null,
      limit: concLimit(
        acct
          ? (limits.trinoMaxConcurrencyPerAccount ?? limits.maxConcurrencyPerAccount ?? U?.trinoAccountConcurrencyLimit)
          : (limits.trinoMaxConcurrency ?? limits.maxConcurrency ?? U?.trinoGroupConcurrencyLimit),
      ),
      base: concLimit(
        acct
          ? (group.trinoMaxConcurrencyPerAccount ?? group.maxConcurrencyPerAccount)
          : (group.trinoMaxConcurrency ?? group.maxConcurrency),
      ),
      fmt: fmtCount,
      field: acct ? 'trinoMaxConcurrencyPerAccount' : 'trinoMaxConcurrency',
      toUnit: concLimit,
    },
  ];
  const sparkRunning = U ? (acct ? U.sparkAccountConcurrency : U.sparkGroupConcurrency) : null;
  if (group.sparkPool || (sparkRunning !== null && sparkRunning !== undefined && Number(sparkRunning) > 0)) {
    concMetrics.push({
      title: 'Spark Engine',
      label: 'Spark Engine 并发',
      used: sparkRunning ?? null,
      limit: concLimit(
        acct
          ? (limits.sparkMaxConcurrencyPerAccount ?? limits.maxConcurrencyPerAccount ?? U?.sparkAccountConcurrencyLimit)
          : (limits.sparkMaxConcurrency ?? limits.maxConcurrency ?? U?.sparkGroupConcurrencyLimit),
      ),
      base: concLimit(
        acct
          ? (group.sparkMaxConcurrencyPerAccount ?? group.maxConcurrencyPerAccount)
          : (group.sparkMaxConcurrency ?? group.maxConcurrency),
      ),
      fmt: fmtCount,
      field: acct ? 'sparkMaxConcurrencyPerAccount' : 'sparkMaxConcurrency',
      toUnit: concLimit,
    });
  }
  concMetrics.push({
    title: 'DB Proxy',
    label: 'DB Proxy 并发',
    used: U ? (acct ? U.dbAccountConcurrency : U.dbGroupConcurrency) : null,
    limit: concLimit(
      acct
        ? (limits.dbMaxConcurrencyPerAccount ?? limits.maxConcurrencyPerAccount ?? U?.dbAccountConcurrencyLimit)
        : (limits.dbMaxConcurrency ?? limits.maxConcurrency ?? U?.dbGroupConcurrencyLimit),
    ),
    base: concLimit(
      acct
        ? (group.dbMaxConcurrencyPerAccount ?? group.maxConcurrencyPerAccount)
        : (group.dbMaxConcurrency ?? group.maxConcurrency),
    ),
    fmt: fmtCount,
    field: acct ? 'dbMaxConcurrencyPerAccount' : 'dbMaxConcurrency',
    toUnit: concLimit,
  });

  return [
    {
      label: '并发',
      tip: 'concurrency',
      metrics: concMetrics,
    },
    {
      label: '今天用量',
      tip: 'usageLimits',
      metrics: [
        usageMetric(
          'Trino 累计 CPU 时长',
          'Trino 累计 CPU 时长（今天）',
          acct ? 'account_cpu1dMs' : 'cpu1dMs',
          acct ? 'accountCpu1dMs' : 'cpu1dMs',
          acct ? 'accountCpu1dSec' : 'cpu1dSec',
        ),
        usageMetric(
          'Spark 累计占池时长',
          'Spark 累计占池时长（今天）',
          acct ? 'account_spark1dMs' : 'spark1dMs',
          acct ? 'accountSpark1dMs' : 'spark1dMs',
          acct ? 'accountSpark1dSec' : 'spark1dSec',
        ),
      ],
    },
    {
      label: '近 7 天用量',
      metrics: [
        usageMetric(
          'Trino 累计 CPU 时长',
          'Trino 累计 CPU 时长（近 7 天）',
          acct ? 'account_cpu7dMs' : 'cpu7dMs',
          acct ? 'accountCpu7dMs' : 'cpu7dMs',
          acct ? 'accountCpu7dSec' : 'cpu7dSec',
        ),
        usageMetric(
          'Spark 累计占池时长',
          'Spark 累计占池时长（近 7 天）',
          acct ? 'account_spark7dMs' : 'spark7dMs',
          acct ? 'accountSpark7dMs' : 'spark7dMs',
          acct ? 'accountSpark7dSec' : 'spark7dSec',
        ),
      ],
    },
  ];
}

/* ---------------- 操作记录辅助 ---------------- */

function asObject(x: unknown): Record<string, unknown> | null {
  if (x && typeof x === 'object' && !Array.isArray(x)) return x as Record<string, unknown>;
  if (typeof x === 'string' && x.trim().startsWith('{')) {
    try {
      const parsed: unknown = JSON.parse(x);
      return parsed && typeof parsed === 'object' && !Array.isArray(parsed)
        ? (parsed as Record<string, unknown>)
        : null;
    } catch {
      return null;
    }
  }
  return null;
}

function describeAction(e: ResetLogEntry): React.ReactNode {
  const t = asObject(e.target);
  const action = String(e.action || '').toUpperCase();
  if (action === 'QUERY_CANCEL' || action === 'SLOT_RELEASE' || (t && t.queryId)) {
    const verb = action === 'QUERY_CANCEL' ? '终止查询' : '强制释放并发';
    const qid = (t && typeof t.queryId === 'string' && t.queryId) || '';
    if (!qid) return verb;
    return (
      <div>
        <span>{verb}</span>
        <span className="code-ellipsis" title={qid}>
          {qid}
        </span>
      </div>
    );
  }
  if (!t) return isNil(e.target) ? '—' : String(e.target);
  const rg = String(t.resourceGroup || t.rg || '');
  const when = t.scope === '7d' || Number(t.days) > 1 ? '近 7 天' : '今天';
  const meterKey = String(t.meter || 'cpu').toLowerCase();
  const meter = METER_LABEL[meterKey] || String(t.meter || '');
  const who = t.account ? `账号 ${String(t.account)} ` : '全组';
  return `清零 ${rg} ${who}${when}的 ${meter} 用量`;
}

/** 旧的 I/O 错误和新记录的 UNCONFIRMED 均没有可核实的网关响应。 */
function describeResult(e: ResetLogEntry): React.ReactNode {
  let r = asObject(e.result);
  if (!r) return isNil(e.result) || e.result === '' ? '—' : String(e.result);
  if (r.state === 'UNCONFIRMED' || (isNil(r.status) && r.error)) {
    return <Status kind="warn">结果未确认</Status>;
  }
  const inner = asObject(r.body);
  if (inner) r = { ...inner, status: r.status };
  if (!isNil(r.clearedMs)) return `清零 ${fmtMs(r.clearedMs)}`;
  if (r.message && r.backendCanceled !== undefined) return String(r.message);
  if (r.released === true) return '已释放';
  if (r.released === false) return '无并发记录（可能已自动释放）';
  const code = Number(r.status || 0);
  if (r.code || code >= 400) {
    return <Status kind="error">{`执行失败${r.code ? `（${String(r.code)}）` : ''}`}</Status>;
  }
  return '完成';
}

/* ---------------- CSV 导出 ---------------- */

function csvCell(v: unknown): string {
  const s = v === null || v === undefined ? '' : String(v);
  return /[",\r\n]/.test(s) ? `"${s.replace(/"/g, '""')}"` : s;
}

function exportUsageCsv(snap: UsageSnapshot | null): void {
  if (!snap || !snap.group) return;
  const U: UsageData = snap.usage || {};
  const L: Record<string, unknown> = (snap.effective && snap.effective.limits) || snap.group;
  const rows: Array<Array<unknown>> = [
    [
      '导出时间',
      '租户',
      '资源组',
      '维度',
      '当前并发(合计)',
      'Trino当前并发',
      'Trino并发上限',
      'Spark当前并发',
      'Spark并发上限',
      'DB Proxy当前并发',
      'DB Proxy并发上限',
      '今日TrinoCPU(ms)',
      '近7天TrinoCPU(ms)',
      '今日Spark(ms)',
      '近7天Spark(ms)',
    ],
    [
      new Date().toISOString(),
      snap.group.tenant,
      snap.group.name,
      '全组',
      U.groupConcurrency ?? '',
      U.trinoGroupConcurrency ?? '',
      L.trinoMaxConcurrency ?? L.maxConcurrency ?? U.trinoGroupConcurrencyLimit ?? '',
      U.sparkGroupConcurrency ?? '',
      snap.group.sparkPool ? (L.sparkMaxConcurrency ?? L.maxConcurrency ?? U.sparkGroupConcurrencyLimit ?? '') : '未启用',
      U.dbGroupConcurrency ?? '',
      L.dbMaxConcurrency ?? L.maxConcurrency ?? U.dbGroupConcurrencyLimit ?? '',
      U.cpu1dMs ?? '',
      U.cpu7dMs ?? '',
      U.spark1dMs ?? '',
      U.spark7dMs ?? '',
    ],
  ];
  if (snap.account) {
    rows.push([
      new Date().toISOString(),
      snap.group.tenant,
      snap.group.name,
      `账号:${snap.account}`,
      U.accountConcurrency ?? '',
      U.trinoAccountConcurrency ?? '',
      L.trinoMaxConcurrencyPerAccount ?? L.maxConcurrencyPerAccount ?? U.trinoAccountConcurrencyLimit ?? '',
      U.sparkAccountConcurrency ?? '',
      snap.group.sparkPool
        ? (L.sparkMaxConcurrencyPerAccount ?? L.maxConcurrencyPerAccount ?? U.sparkAccountConcurrencyLimit ?? '')
        : '未启用',
      U.dbAccountConcurrency ?? '',
      L.dbMaxConcurrencyPerAccount ?? L.maxConcurrencyPerAccount ?? U.dbAccountConcurrencyLimit ?? '',
      U.account_cpu1dMs ?? U.accountCpu1dMs ?? '',
      U.account_cpu7dMs ?? U.accountCpu7dMs ?? '',
      U.account_spark1dMs ?? U.accountSpark1dMs ?? '',
      U.account_spark7dMs ?? U.accountSpark7dMs ?? '',
    ]);
  }
  const csv = `\uFEFF${rows.map((r) => r.map(csvCell).join(',')).join('\r\n')}\r\n`;
  const blob = new Blob([csv], { type: 'text/csv;charset=utf-8' });
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = `uqp-usage-${snap.group.name}.csv`;
  document.body.append(a);
  a.click();
  a.remove();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}

/* ---------------- 主页面 ---------------- */

export default function UsagePage(): React.ReactElement {
  const platformAdmin = useAppStore((s) => s.platformAdmin);
  const tenant = useAppStore((s) => s.tenant);
  const params = useAppStore((s) => s.params);

  const listId = useId();
  const acctInputRef = useRef<HTMLInputElement>(null);
  const focusedRef = useRef(false);
  const aliveRef = useRef(true);
  const reqSeqRef = useRef(0);
  const metaSeqRef = useRef(0);
  const logSeqRef = useRef(0);
  const prevViewKeyRef = useRef('');

  const [initLoading, setInitLoading] = useState(true);
  const [initErr, setInitErr] = useState<unknown>(null);
  const [groups, setGroups] = useState<ResourceGroupItem[]>([]);
  const [pools, setPools] = useState<SparkPoolItem[]>([]);
  const [accounts, setAccounts] = useState<string[]>([]);

  const initialTab = params.get('tab') === 'log' ? 'log' : 'usage';
  const [activeTab, setActiveTab] = useState<string>(initialTab);
  const activeTabRef = useRef(activeTab);
  activeTabRef.current = activeTab;

  const [snapshot, setSnapshot] = useState<UsageSnapshot | null>(null);
  const [updatedText, setUpdatedText] = useState<string>('');
  const [logEntries, setLogEntries] = useState<ResetLogEntry[] | null>(null);
  const [logErr, setLogErr] = useState<unknown>(null);

  const wantedRg = params.get('rg');
  const accountParam = (params.get('account') || '').trim();
  const [acctDraft, setAcctDraft] = useState<string>(accountParam);

  useEffect(() => {
    aliveRef.current = true;
    return () => {
      aliveRef.current = false;
    };
  }, []);

  useEffect(() => {
    setAcctDraft((params.get('account') || '').trim());
    setActiveTab(params.get('tab') === 'log' ? 'log' : 'usage');
    if (params.get('focus') !== 'account') {
      focusedRef.current = false;
    }
  }, [params]);

  const loadMeta = useCallback(async () => {
    const seq = ++metaSeqRef.current;
    setInitLoading(true);
    setInitErr(null);
    try {
      const [rg, sp, sa] = (await Promise.all([
        api.get(`/api/v1/resource-groups${query(tenantQuery(tenant))}`),
        // Spark Engine 的总并发是平台的事，租户管理员看不到。
        platformAdmin
          ? api.get('/api/v1/spark-pools').catch((e: unknown) => {
              if (e instanceof ApiError && e.handled) throw e;
              return null;
            })
          : null,
        api.get(`/api/v1/service-accounts${query(tenantQuery(tenant))}`).catch((e: unknown) => {
          if (e instanceof ApiError && e.handled) throw e;
          return null;
        }),
      ])) as [
        { resourceGroups?: ResourceGroupItem[] },
        { sparkPools?: SparkPoolItem[] } | null,
        { serviceAccounts?: Array<{ account: string }> } | null,
      ];
      if (!aliveRef.current || seq !== metaSeqRef.current) return;
      setGroups(rg.resourceGroups || []);
      setPools((sp && sp.sparkPools) || []);
      setAccounts(((sa && sa.serviceAccounts) || []).map((a) => a.account));
      setInitLoading(false);
    } catch (e) {
      if (!aliveRef.current || seq !== metaSeqRef.current) return;
      if (e instanceof ApiError && e.handled) return;
      setInitErr(e);
      setInitLoading(false);
    }
  }, [platformAdmin, tenant]);

  useEffect(() => {
    void loadMeta();
  }, [loadMeta]);

  const group = useMemo(() => {
    if (!groups.length) return null;
    return groups.find((g) => g.name === wantedRg) || groups.find((g) => g.isDefault) || groups[0];
  }, [groups, wantedRg]);

  const rgName = group?.name || '';

  useEffect(() => {
    const viewKey = `${rgName}|${accountParam}`;
    if (prevViewKeyRef.current !== viewKey) {
      prevViewKeyRef.current = viewKey;
      setSnapshot(null);
      setUpdatedText('');
    }
  }, [rgName, accountParam]);

  useEffect(() => {
    if (!initLoading && group && params.get('focus') === 'account' && !focusedRef.current) {
      focusedRef.current = true;
      acctInputRef.current?.focus();
    }
  }, [initLoading, group, params]);

  const loadView = useCallback(async () => {
    if (!group) return;
    const seq = ++reqSeqRef.current;
    const qs = query({
      rg: group.name,
      account: accountParam,
      sparkPool: platformAdmin ? group.sparkPool : null,
    });
    const [u, eff, ovr, tu, tq] = await Promise.allSettled([
      api.get(`/api/v1/usage${qs}`),
      api.get(`/api/v1/resource-groups/${enc(group.name)}/effective${query({ account: accountParam })}`),
      api.get('/api/v1/quota-overrides'),
      api.get(`/api/v1/usage${query({ tenant: group.tenant })}`),
      api.get(`/api/v1/tenants/${enc(group.tenant)}`),
    ]);
    if (!aliveRef.current || seq !== reqSeqRef.current) return;
    if (
      [u, eff, ovr, tu, tq].some(
        (r) => r.status === 'rejected' && r.reason instanceof ApiError && r.reason.handled,
      )
    ) {
      return;
    }
    setUpdatedText(`更新于 ${fmtTimeOfDay()}`);
    setSnapshot({
      group,
      account: accountParam,
      pools,
      tenantUsage: tu.status === 'fulfilled' ? (tu.value as UsageData) : null,
      tenant: tq.status === 'fulfilled' ? (tq.value as TenantDetail) : null,
      usage: u.status === 'fulfilled' ? (u.value as UsageData) : null,
      usageError: u.status === 'rejected' ? u.reason : null,
      effective: eff.status === 'fulfilled' ? (eff.value as EffectiveResp) : null,
      effectiveError: eff.status === 'rejected' ? eff.reason : null,
      overrides:
        ovr.status === 'fulfilled'
          ? ((ovr.value as { overrides?: OverrideItem[] }).overrides || [])
          : [],
    });
  }, [group, accountParam, platformAdmin, pools]);

  const loadLog = useCallback(async () => {
    const seq = ++logSeqRef.current;
    try {
      const d = (await api.get(`/api/v1/usage/reset-log${query({ ...tenantQuery(tenant), limit: 100 })}`)) as {
        entries?: ResetLogEntry[];
      };
      if (!aliveRef.current || seq !== logSeqRef.current) return;
      setLogEntries(d.entries || []);
      setLogErr(null);
    } catch (e) {
      if (!aliveRef.current || seq !== logSeqRef.current) return;
      if (e instanceof ApiError && e.handled) return;
      setLogErr(e);
    }
  }, [tenant]);

  const refreshAll = useCallback(() => {
    if (group) void loadView();
    void loadLog();
  }, [group, loadView, loadLog]);

  useEffect(() => {
    void loadLog();
  }, [loadLog]);

  // 初次加载与 15 秒轮询（仅页面可见且在用量页签时静默刷新，卸载或切页签时彻底清理）
  useEffect(() => {
    if (!group || activeTab !== 'usage') return;
    let alive = true;
    let timer: ReturnType<typeof setTimeout> | undefined;

    const schedule = () => {
      if (!alive || activeTabRef.current !== 'usage') return;
      timer = setTimeout(() => {
        if (!alive || activeTabRef.current !== 'usage') return;
        if (document.visibilityState === 'visible') {
          void loadView().finally(schedule);
        } else {
          schedule();
        }
      }, REFRESH_MS);
    };

    void loadView().finally(schedule);

    return () => {
      alive = false;
      if (timer !== undefined) clearTimeout(timer);
    };
  }, [group, activeTab, loadView]);

  const logColumns: ReadonlyArray<Column<ResetLogEntry> | null> = useMemo(
    () => [
      {
        label: '记录号',
        priority: 3,
        num: true,
        render: (e) => <span className="mono">{String(e.id)}</span>,
      },
      {
        label: '时间',
        render: (e) => (
          <span className="nowrap" title={fmtFull(e.createdAt)}>
            {fmtDateTime(e.createdAt)}
          </span>
        ),
      },
      { label: '操作人', render: (e) => fmtOperator(e.operator) },
      showTenantColumn(tenant)
        ? { label: '租户', priority: 3, render: (e) => (e.tenant ? tenantName(e.tenant) : '—') }
        : null,
      { label: '操作内容', render: (e) => describeAction(e) },
      {
        label: '原因',
        priority: 2,
        render: (e) => e.reason || String((asObject(e.target) || {}).reason || '') || '—',
      },
      { label: '结果', render: (e) => describeResult(e) },
    ],
    [tenant],
  );

  const pageActions =
    group || platformAdmin ? (
      <>
        {group ? (
          <>
            <Btn kind="secondary" disabled={!snapshot} onClick={() => exportUsageCsv(snapshot)}>
              导出 CSV
            </Btn>
            <Btn
              onClick={() =>
                openResetDialog({
                  rg: rgName,
                  account: accountParam,
                  groups: groups.map((g) => g.name),
                  accounts,
                  onDone: refreshAll,
                })
              }
            >
              用量清零
            </Btn>
          </>
        ) : null}
        {platformAdmin ? (
          <Btn onClick={() => openReleaseDialog(refreshAll)}>强制释放并发</Btn>
        ) : null}
      </>
    ) : undefined;

  if (initErr) {
    return (
      <PageLayout title="用量审计" crumbs={crumbsFor('usage')} actions={pageActions}>
        <ErrorBlock err={initErr} retry={() => void loadMeta()} what="资源组列表" />
      </PageLayout>
    );
  }

  if (initLoading) {
    return (
      <PageLayout title="用量审计" crumbs={crumbsFor('usage')} actions={pageActions}>
        <LoadingBlock />
      </PageLayout>
    );
  }

  // 构建水位看板、关联上限与运行中查询
  const renderUsageBody = () => {
    if (!snapshot) return <LoadingBlock />;
    const {
      group: snapGroup,
      account: snapAccount,
      pools: snapPools,
      tenantUsage,
      tenant: snapTenant,
      usage: U,
      usageError,
      effective,
      effectiveError,
      overrides,
    } = snapshot;

    const limits = (effective && effective.limits) || snapGroup;
    const appliedIds = new Set(((effective && effective.overridesApplied) || []).map(String));
    const applied = overrides.filter((o) => appliedIds.has(String(o.id)));

    const resolveMetricField = (obj: Record<string, unknown>, field: string): unknown => {
      if (obj[field] !== undefined && obj[field] !== null) return obj[field];
      if (field.endsWith('MaxConcurrencyPerAccount')) return obj.maxConcurrencyPerAccount;
      if (field.endsWith('MaxConcurrency')) return obj.maxConcurrency;
      return obj[field];
    };

    const raiseFor = (field: string, toUnit: (v: unknown) => number | null): GaugeRaise | null => {
      const eff = resolveMetricField(limits, field);
      const base = resolveMetricField(snapGroup, field);
      const a = isNil(eff) ? null : toUnit(eff);
      const b = isNil(base) ? null : toUnit(base);
      if (a === b) return null;
      const of = OVERRIDE_FIELD[field];
      const fallbackOf = field.endsWith('MaxConcurrencyPerAccount')
        ? 'maxConcurrencyPerAccount'
        : field.endsWith('MaxConcurrency')
          ? 'maxConcurrency'
          : null;
      const o = applied
        .filter((x) => !isNil(x[of]) || (fallbackOf ? !isNil(x[fallbackOf]) : false))
        .sort((x, y) => Number(y.id || 0) - Number(x.id || 0))[0];
      return { until: o ? o.expiresAt : null, original: b };
    };

    const groupCols = scopeColumns({ scope: 'group', U, limits, group: snapGroup });
    const accountCols = snapAccount
      ? scopeColumns({ scope: 'account', U, limits, group: snapGroup })
      : null;

    const renderGauge = (m: MetricSpec) => (
      <Gauge
        key={m.field}
        title={m.title}
        used={m.used}
        limit={m.limit}
        base={m.base}
        fmt={m.fmt}
        raise={raiseFor(m.field, m.toUnit)}
      />
    );

    const known = tenantUsage && tenantUsage.trinoConcurrency !== undefined;
    const runText = (v: unknown) => (known && !isNil(v) ? fmtNum(v) : '—');
    const quotaText = (v: unknown) =>
      !snapTenant ? '—' : Number(v) === 0 ? '0（不可用）' : fmtNum(v);

    const factRows: KvPair[] = [
      [
        <span key="q" className="nowrap">
          租户配额
          <Tip helpKey="quota" label="配额说明" />
        </span>,
        `${tenantName(snapGroup.tenant)} · Trino 在跑 ${runText(tenantUsage?.trinoConcurrency)} / 配额 ${quotaText(snapTenant?.trinoQuota)} · Spark 在跑 ${runText(tenantUsage?.sparkConcurrency)} / 配额 ${quotaText(snapTenant?.sparkQuota)}`,
      ],
    ];

    if (snapGroup.sparkPool && platformAdmin) {
      const pool = snapPools.find((p) => p.name === snapGroup.sparkPool);
      const cap = pool ? concLimit(pool.maxConcurrency) : POOL_DEFAULT;
      factRows.push([
        <span key="sp" className="nowrap">
          Spark Engine
          <Tip helpKey="sparkPool" label="Spark Engine 说明" />
        </span>,
        `${snapGroup.sparkPool} · 在跑 ${U && !isNil(U.sparkPoolConcurrency) ? fmtNum(U.sparkPoolConcurrency) : '—'} / 上限 ${cap === null ? '不限' : fmtNum(cap)}${pool ? '' : '（未登记，按 20 个算）'}`,
      ]);
    }

    if (applied.length) {
      factRows.push([
        '临时提额',
        <span>
          {applied
            .map((o) => `${o.account ? `账号 ${o.account}` : '全组'}，到 ${fmtClock(o.expiresAt)}`)
            .join('；')}{' '}
          <a href={hashFor(platformAdmin ? 'tenants' : 'my-resources')}>查看</a>
        </span>,
      ]);
    }

    return (
      <div style={{ padding: '16px', display: 'flex', flexDirection: 'column', gap: '16px' }}>
        <div>
          {usageError ? (
            <Notice
              detail={
                serverDetail(usageError, platformAdmin) ||
                (usageError instanceof Error ? usageError.message : undefined)
              }
            >
              用量数据暂不可用，请稍后再试。
            </Notice>
          ) : null}
          {effectiveError ? (
            <Notice detail={effectiveError instanceof Error ? effectiveError.message : undefined}>
              暂无法获取临时提额后的上限，当前按资源组默认上限显示。
            </Notice>
          ) : null}
          <Board
            caption="用量"
            firstLabel="范围"
            columns={groupCols.map((c) => ({ label: c.label, tip: c.tip }))}
          >
            <BoardRow
              title="全组"
              sub={snapGroup.name}
              labels={groupCols.map((c) => c.label)}
              cells={groupCols.map((c) => c.metrics.map(renderGauge))}
            />
            {accountCols ? (
              <BoardRow
                title="账号"
                sub={snapAccount}
                labels={accountCols.map((c) => c.label)}
                cells={accountCols.map((c) => c.metrics.map(renderGauge))}
              />
            ) : null}
          </Board>
        </div>
        <div>
          <Facts pairs={factRows} />
        </div>
      </div>
    );
  };

  const renderQueriesBody = () => {
    if (!snapshot) return <LoadingBlock />;
    const U = snapshot.usage;
    if (!U) return <p className="muted">暂无法获取运行中的查询。</p>;
    const ids = U.activeQueryIds || [];
    const count = ids.length >= 101 ? '100 个以上，只列前 100 个' : `${ids.length} 个`;
    return (
      <details className="block" open={ids.length > 0}>
        <summary>{`全组运行中查询（${count}）`}</summary>
        {ids.length ? (
          <ul className="query-list">
            {ids.slice(0, 100).map((id) => {
              const isPending = String(id).startsWith('p_');
              return (
                <li key={id} className="query-list-row">
                  <span className="query-id mono">{id}</span>
                  {isPending ? (
                    <span className="query-row-meta">
                      <Status kind="warn">提交中</Status>
                      <Tip helpKey="submitting" label="提交中说明" />
                    </span>
                  ) : platformAdmin ? (
                    <RowActions>
                      <Btn
                        kind="text-danger"
                        ariaLabel={`终止查询 ${id}`}
                        onClick={() => openCancelQueryDialog(id, refreshAll)}
                      >
                        终止查询
                      </Btn>
                    </RowActions>
                  ) : null}
                </li>
              );
            })}
          </ul>
        ) : (
          <p className="muted">当前没有运行中的查询。</p>
        )}
      </details>
    );
  };

  const handleSelectTab = (id: string) => {
    setActiveTab(id);
    replaceParams({ tab: id === 'log' ? 'log' : null });
  };

  return (
    <PageLayout title="用量审计" crumbs={crumbsFor('usage')} actions={pageActions}>
      <datalist id={listId}>
        {accounts.map((a) => (
          <option key={a} value={a} />
        ))}
      </datalist>

      <Tabs
        items={[
          { id: 'usage', label: '用量' },
          { id: 'log', label: '操作记录' },
        ]}
        active={activeTab}
        onSelect={handleSelectTab}
        label="用量页内容"
      />

      <div className="tab-panel" role="tabpanel" hidden={activeTab !== 'usage'}>
        {!group ? (
          <EmptyState
            message="还没有资源组。"
            action={
              <Btn kind="primary" onClick={() => go('resource-groups')}>
                新建资源组
              </Btn>
            }
          />
        ) : (
          <>
            <Card title="资源组用量与实时水位">
              <div className="pool-toolbar">
                <div className="pool-toolbar-group">
                  <span className="pool-toolbar-label">资源组 / 账号</span>
                  <form
                    className="form"
                    noValidate
                    onSubmit={(e) => {
                      e.preventDefault();
                      go('usage', { rg: rgName, account: acctDraft.trim() });
                    }}
                  >
                    <div className="pick">
                      <select
                        className="input"
                        aria-label="资源组"
                        value={rgName}
                        onChange={(e) => go('usage', { rg: e.target.value, account: acctDraft.trim() })}
                      >
                        {groups.map((g) => (
                          <option key={g.name} value={g.name}>
                            {`${g.name}${g.isDefault ? '（默认）' : ''}${showTenantColumn() ? ` · ${tenantName(g.tenant)}` : ''}`}
                          </option>
                        ))}
                      </select>
                      <input
                        ref={acctInputRef}
                        type="text"
                        className="input input-short"
                        list={listId}
                        placeholder="账号（不填看全组）"
                        maxLength={128}
                        autoComplete="off"
                        spellCheck={false}
                        aria-label="账号"
                        value={acctDraft}
                        onChange={(e) => setAcctDraft(e.target.value)}
                      />
                      <button type="submit" className="btn btn-secondary">
                        查看
                      </button>
                    </div>
                  </form>
                </div>
                <div className="pool-toolbar-spacer" />
                <span className="updated">{updatedText}</span>
                <Btn onClick={() => void loadView()}>刷新</Btn>
              </div>
              {renderUsageBody()}
            </Card>

            <Card title="运行中查询">{renderQueriesBody()}</Card>
          </>
        )}
      </div>

      <div className="tab-panel" role="tabpanel" hidden={activeTab !== 'log'}>
        <Card title="操作记录" flush>
          {logErr ? (
            <ErrorBlock err={logErr} retry={() => void loadLog()} what="操作记录" />
          ) : logEntries === null ? (
            <LoadingBlock />
          ) : (
            <DataTable
              caption="操作记录"
              rows={logEntries}
              rowKey={(e) => e.id}
              empty={<EmptyContent message="暂无用量清零、强制释放或终止查询记录。" />}
              footer={logEntries.length >= 100 ? '只列最近 100 条' : undefined}
              columns={logColumns}
            />
          )}
        </Card>
      </div>
    </PageLayout>
  );
}
