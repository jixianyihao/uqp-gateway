// 我的资源（租户管理员工作台）：
// 只读隔离状态与租户总配额、组内临时提额、自定义资源组以及我的申请进度。

import React, { useCallback, useEffect, useId, useRef, useState } from 'react';
import { api, refreshPendingBadge } from '../api/client';
import { DataTable } from '../components/DataTable';
import {
  DurationInput,
  Field,
  FormSheet,
  NumberInput,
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
  Card,
  EmptyState,
  ErrorBlock,
  KpiRow,
  Kv,
  LoadingBlock,
  PageLayout,
  Pill,
  Status,
  VipPill,
} from '../components/Primitives';
import {
  fmtBytes,
  fmtLimitSec,
  fmtQuota,
  fmtSec,
  joinList,
} from '../lib/format';
import {
  CORE_ISO_DIMS,
  SERVING_ISO_DIMS,
  computeIsolationRows,
  computeServingIsolationRows,
} from '../lib/isolation';
import { crumbsFor } from '../lib/nav';
import { query } from '../lib/url';
import {
  defaultTenant,
  openPanel,
  replaceParams,
  showTenantColumn,
  tenantChoices,
  tenantQuery,
  useAppStore,
  type SheetContext,
} from '../store/appStore';
import { ApprovalsTable } from './ChangesPage';
import { OverridesTable, openOverridePanel } from './OverridesPage';
import ResourceGroupsPage, { EngineConcStack } from './ResourceGroupsPage';

const KIND_OPTIONS: SelectOption[] = [
  { value: 'TENANT_QUOTA', label: '租户常驻配额 / 默认资源组上限调整' },
  { value: 'TENANT_EXTRA_CONCURRENCY', label: '临时额外并发（突破租户配额）' },
  { value: 'RESOURCE_ISOLATION', label: '资源隔离等级调整（共享 / 独占）' },
  { value: 'RESOURCE_SCALE', label: '引擎 / 资源池扩容申请' },
];

const APPROVAL_FIELD_MAP: Record<string, string> = {
  'payload.extraConcurrency': 'extraConcurrency',
  'payload.targetName': 'targetName',
  'payload.desiredSpec': 'desiredSpec',
  'payload.ttlSeconds': 'extraTtlSeconds',
  ttlSeconds: 'extraTtlSeconds',
  'payload.trinoQuota': 'trinoQuota',
  'payload.sparkQuota': 'sparkQuota',
  'payload.defaultMaxConcurrency': 'defaultMaxConcurrency',
  'payload.maxConcurrency': 'maxConcurrency',
  'payload.dimension': 'dimension',
  'payload.targetMode': 'targetMode',
  'payload.account': 'extraAccount',
};

const CORE_ISO_DIM_OPTIONS: SelectOption[] = CORE_ISO_DIMS.map((d) => ({
  value: d.key,
  label: d.label,
}));

const SERVING_ISO_DIM_OPTIONS: SelectOption[] = SERVING_ISO_DIMS.map((d) => ({
  value: d.key,
  label: d.label,
}));

const APPROVAL_ISO_MODE_OPTIONS: SelectOption[] = [
  { value: 'DEDICATED', label: '独占' },
  { value: 'SHARED', label: '共享' },
];

const EXTRA_TTL_PRESETS = [
  { label: '1 小时', value: 3600 },
  { label: '4 小时', value: 4 * 3600 },
  { label: '1 天', value: 86400 },
  { label: '7 天', value: 7 * 86400 },
];

const MAX_TTL = 30 * 86400;
const isNil = (v: unknown): v is null | undefined => v === null || v === undefined;

function isHandledError(err: unknown): boolean {
  return Boolean(err && typeof err === 'object' && 'handled' in err && (err as { handled?: boolean }).handled);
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

function fmtShortConcNum(v: unknown): string {
  if (isNil(v) || Number(v) === 0) return '不限';
  return Number(v).toLocaleString('zh-CN');
}

function fmtDefaultGroupConcSummary(rg: any): string {
  const trG = fmtShortConcNum(rg.trinoMaxConcurrency ?? rg.maxConcurrency);
  const trA = fmtShortConcNum(rg.trinoMaxConcurrencyPerAccount ?? rg.maxConcurrencyPerAccount);
  const spPart = rg.sparkPool
    ? `Spark ${fmtShortConcNum(rg.sparkMaxConcurrency ?? rg.maxConcurrency)}/${fmtShortConcNum(
        rg.sparkMaxConcurrencyPerAccount ?? rg.maxConcurrencyPerAccount,
      )}`
    : 'Spark 禁用';
  const dbG = fmtShortConcNum(rg.dbMaxConcurrency ?? rg.maxConcurrency);
  const dbA = fmtShortConcNum(rg.dbMaxConcurrencyPerAccount ?? rg.maxConcurrencyPerAccount);
  return `Trino ${trG}/${trA} · ${spPart} · DB ${dbG}/${dbA}`;
}

/* ---------------- 只读隔离状态 & 总配额卡片 ---------------- */

const ReadonlyIsoCard: React.FC<{ tenant: any; onSubmitted: () => void }> = ({ tenant: t, onSubmitted }) => {
  const rows = computeIsolationRows(t);
  const servingRows = computeServingIsolationRows(t);
  const hasDedicatedServing = servingRows.some((r) => r.status !== 'shared');

  return (
    <Card
      title={`资源隔离状态 · ${t.name}`}
      sub={t.id}
      flush
      actions={
        <>
          <VipPill tier={t.vipTier} />
          <Pill kind="muted">只读</Pill>
          <Btn onClick={() => openApprovalPanel('RESOURCE_ISOLATION', onSubmitted, t.id)}>申请隔离升级</Btn>
        </>
      }
    >
      <DataTable
        caption="本租户资源隔离状态"
        rows={rows}
        rowKey={(r) => r.key}
        columns={[
          { label: '资源维度', render: (r) => <span className="strong">{r.label}</span> },
          { label: '隔离状态', render: (r) => <Pill kind={r.pillKind}>{r.statusLabel}</Pill> },
          { label: '目标资源与交付状态', render: (r) => <span className="break">{r.targetText}</span> },
        ]}
      />
      {hasDedicatedServing ? (
        <div style={{ padding: '12px 16px' }}>
          <details className="adv-details">
            <summary>高级选项：独立在线入口隔离状态</summary>
            <div className="adv-body">
              <DataTable
                caption="独立在线入口隔离状态"
                rows={servingRows}
                rowKey={(r) => r.key}
                columns={[
                  { label: '资源维度', render: (r) => <span className="strong">{r.label}</span> },
                  { label: '隔离状态', render: (r) => <Pill kind={r.pillKind}>{r.statusLabel}</Pill> },
                  { label: '目标资源与交付状态', render: (r) => <span className="break">{r.targetText}</span> },
                ]}
              />
            </div>
          </details>
        </div>
      ) : null}
    </Card>
  );
};

const ReadonlyQuotaCard: React.FC<{ tenant: any; rgList: any[]; onSubmitted: () => void }> = ({
  tenant: t,
  rgList,
  onSubmitted,
}) => {
  const defRg = rgList.find((g) => g.tenant === t.id && g.isDefault);
  return (
    <Card
      title={`租户总配额与默认资源组 · ${t.name}`}
      actions={
        <>
          <Pill kind="muted">只读</Pill>
          <Btn kind="primary" onClick={() => openApprovalPanel('TENANT_QUOTA', onSubmitted, t.id)}>
            申请调整租户配额
          </Btn>
        </>
      }
    >
      <div className="kv-two-col">
        <Kv
          pairs={[
            ['Trino 并发总配额', <span className="strong">{fmtQuota(t.trinoQuota)}</span>],
            ['Spark 并发总配额', <span className="strong">{fmtQuota(t.sparkQuota)}</span>],
            ['允许 Trino 路由组', joinList(t.trinoGroups, '无')],
            ['允许 Spark Engine', joinList(t.sparkPools, '无')],
          ]}
        />
        {defRg ? (
          <Kv
            pairs={[
              ['默认资源组', <span className="mono strong">{defRg.name}</span>],
              [
                '分引擎并发（全组 / 单账号）',
                <EngineConcStack key="conc" rg={defRg} />,
              ],
              [
                'Trino 累计 CPU 时长上限（今日 / 近 7 天）',
                `${fmtLimitSec(defRg.cpu1dSec)} / ${fmtLimitSec(defRg.cpu7dSec)}`,
              ],
              [
                'Spark 累计占池时长上限（今日 / 近 7 天）',
                `${fmtLimitSec(defRg.spark1dSec)} / ${fmtLimitSec(defRg.spark7dSec)}`,
              ],
              [
                '单查询上限',
                `Trino ${isNil(defRg.trinoMaxRunTimeSec) ? '按平台' : fmtSec(defRg.trinoMaxRunTimeSec)} · 扫描 ${
                  isNil(defRg.trinoMaxScanBytes) ? '不限' : fmtBytes(defRg.trinoMaxScanBytes)
                } · 内存 ${
                  isNil(defRg.trinoMaxMemoryBytes) ? '不限' : fmtBytes(defRg.trinoMaxMemoryBytes)
                } · Spark ${isNil(defRg.sparkMaxRunTimeSec) ? '按平台' : fmtSec(defRg.sparkMaxRunTimeSec)}`,
              ],
            ]}
          />
        ) : (
          <Status kind="error">缺少默认资源组</Status>
        )}
      </div>
    </Card>
  );
};

/* ---------------- 审批申请面板 ---------------- */

const ApprovalPanelForm: React.FC<{
  sheet: SheetContext;
  initialKind: string;
  initialTenant: string | null;
  onSubmitted?: () => void;
}> = ({ sheet, initialKind, initialTenant, onSubmitted }) => {
  const tenantId = useId();
  const kindId = useId();
  const trinoQuotaId = useId();
  const sparkQuotaId = useId();
  const defConcId = useId();
  const extraEngineId = useId();
  const extraConcId = useId();
  const extraTtlId = useId();
  const extraAccountId = useId();
  const dimId = useId();
  const modeId = useId();
  const scaleEngineId = useId();
  const targetNameId = useId();
  const desiredSpecId = useId();
  const reasonId = useId();

  const choices = tenantChoices().filter((c) => c.value !== 'public');
  const preferred =
    initialTenant && choices.some((c) => c.value === initialTenant) ? initialTenant : defaultTenant();
  const defTenant = choices.some((c) => c.value === preferred) ? preferred : (choices[0] && choices[0].value) || '';

  const [tenant, setTenant] = useState(defTenant);
  const [kind, setKind] = useState(initialKind || 'TENANT_QUOTA');

  const [trinoQuotaText, setTrinoQuotaText] = useState('');
  const [sparkQuotaText, setSparkQuotaText] = useState('');
  const [defaultMaxConcText, setDefaultMaxConcText] = useState('');

  const [extraEngine, setExtraEngine] = useState('trino');
  const [extraConcText, setExtraConcText] = useState('5');
  const [extraTtlDur, setExtraTtlDur] = useState<DurationState>(() => initDurationState(3600, ['m', 'h', 'd'], 'h'));
  const [extraAccount, setExtraAccount] = useState('');

  const [dimension, setDimension] = useState('trino');
  const [showServingDims, setShowServingDims] = useState(false);
  const [targetMode, setTargetMode] = useState('DEDICATED');

  const [scaleEngine, setScaleEngine] = useState('TRINO');
  const [targetName, setTargetName] = useState('');
  const [desiredSpec, setDesiredSpec] = useState('');

  const [reason, setReason] = useState('');
  const [errors, setErrors] = useState<Record<string, string | null>>({});

  const clearErr = (k: string) => {
    if (errors[k]) setErrors((prev) => ({ ...prev, [k]: null }));
  };

  return (
    <FormSheet
      sheet={sheet}
      kind="panel"
      submitText="提交审批"
      doneText="申请已提交，等待平台管理员审批"
      onValidate={() => {
        const next: Record<string, string | null> = {};
        if (!tenant) next.tenant = '请选择。';
        if (!kind) next.kind = '请选择。';
        if (kind === 'TENANT_QUOTA') {
          const tVal = parseNumText(trinoQuotaText, true);
          const sVal = parseNumText(sparkQuotaText, true);
          const dVal = parseNumText(defaultMaxConcText, true);
          const tErr = validateNum(tVal, { min: 0, max: 100000 });
          if (tErr) next.trinoQuota = tErr;
          const sErr = validateNum(sVal, { min: 0, max: 100000 });
          if (sErr) next.sparkQuota = sErr;
          const dErr = validateNum(dVal, { min: 0, max: 100000 });
          if (dErr) next.defaultMaxConcurrency = dErr;
          if (tVal === null && sVal === null && dVal === null) {
            next.trinoQuota = 'Trino 配额、Spark 配额或默认资源组并发上限至少填写一项。';
          }
        } else if (kind === 'TENANT_EXTRA_CONCURRENCY') {
          const cVal = parseNumText(extraConcText, true);
          const cErr = validateNum(cVal, { min: 1, max: 10000, required: true });
          if (cErr) next.extraConcurrency = cVal === null ? '请填写。' : cErr;
          const ttlErr = checkDuration(extraTtlDur, { min: 60, max: MAX_TTL, required: true });
          if (ttlErr) next.extraTtlSeconds = ttlErr;
        } else if (kind === 'RESOURCE_SCALE') {
          if (!targetName.trim()) next.targetName = '请填写。';
          if (!desiredSpec.trim()) next.desiredSpec = '请填写。';
        }
        if (!reason.trim()) next.reason = '请填写。';
        setErrors(next);
        return { fieldErrors: next };
      }}
      onApiFieldError={(field, msg) => {
        const mapped =
          field === 'payload.engine'
            ? kind === 'RESOURCE_SCALE'
              ? 'scaleEngine'
              : 'extraEngine'
            : APPROVAL_FIELD_MAP[field] || field;
        const rendered = new Set<string>(['tenant', 'kind', 'reason']);
        if (kind === 'TENANT_QUOTA') {
          rendered.add('trinoQuota');
          rendered.add('sparkQuota');
          rendered.add('defaultMaxConcurrency');
        } else if (kind === 'TENANT_EXTRA_CONCURRENCY') {
          rendered.add('extraEngine');
          rendered.add('extraConcurrency');
          rendered.add('extraTtlSeconds');
          rendered.add('extraAccount');
        } else if (kind === 'RESOURCE_ISOLATION') {
          rendered.add('dimension');
          rendered.add('targetMode');
        } else if (kind === 'RESOURCE_SCALE') {
          rendered.add('scaleEngine');
          rendered.add('targetName');
          rendered.add('desiredSpec');
        }
        if (!rendered.has(mapped)) return false;
        setErrors((prev) => ({ ...prev, [mapped]: msg }));
        return true;
      }}
      onSubmit={async () => {
        let payload: Record<string, unknown> = {};
        if (kind === 'TENANT_QUOTA') {
          const tq = parseNumText(trinoQuotaText, true);
          const sq = parseNumText(sparkQuotaText, true);
          const dmc = parseNumText(defaultMaxConcText, true);
          if (tq !== null && tq !== undefined) payload.trinoQuota = tq;
          if (sq !== null && sq !== undefined) payload.sparkQuota = sq;
          if (dmc !== null && dmc !== undefined) payload.defaultMaxConcurrency = dmc;
        } else if (kind === 'TENANT_EXTRA_CONCURRENCY') {
          payload = {
            engine: extraEngine || 'trino',
            extraConcurrency: parseNumText(extraConcText, true),
            ttlSeconds: readDurationSeconds(extraTtlDur) || 3600,
          };
          const acct = extraAccount.trim();
          if (acct) payload.account = acct;
        } else if (kind === 'RESOURCE_ISOLATION') {
          payload = { dimension, targetMode };
        } else {
          payload = {
            engine: scaleEngine,
            targetName: targetName.trim(),
            desiredSpec: desiredSpec.trim(),
          };
        }
        await api.post('/api/v1/approvals', {
          tenant,
          kind,
          payload,
          reason: reason.trim(),
        });
        void refreshPendingBadge();
        onSubmitted?.();
      }}
    >
      <Field name="tenant" label="申请租户" htmlFor={tenantId} required error={errors.tenant}>
        <select
          id={tenantId}
          className="input"
          value={tenant}
          onChange={(e) => {
            setTenant(e.target.value);
            clearErr('tenant');
          }}
        >
          {choices.map((c) => (
            <option key={c.value} value={c.value}>
              {c.label}
            </option>
          ))}
        </select>
      </Field>

      <Field name="kind" label="申请类型" htmlFor={kindId} required error={errors.kind}>
        <select
          id={kindId}
          className="input"
          value={kind}
          onChange={(e) => {
            setKind(e.target.value);
            setErrors({});
          }}
        >
          {KIND_OPTIONS.map((o) => (
            <option key={o.value} value={o.value}>
              {o.label}
            </option>
          ))}
        </select>
      </Field>

      {kind === 'TENANT_QUOTA' ? (
        <>
          <Field name="trinoQuota" label="目标 Trino 配额" htmlFor={trinoQuotaId} error={errors.trinoQuota}>
            <NumberInput
              id={trinoQuotaId}
              value={trinoQuotaText}
              onChange={(v) => {
                setTrinoQuotaText(v);
                clearErr('trinoQuota');
              }}
              placeholder="留空不改"
              suffix="个"
            />
          </Field>
          <Field name="sparkQuota" label="目标 Spark 配额" htmlFor={sparkQuotaId} error={errors.sparkQuota}>
            <NumberInput
              id={sparkQuotaId}
              value={sparkQuotaText}
              onChange={(v) => {
                setSparkQuotaText(v);
                clearErr('sparkQuota');
                clearErr('trinoQuota');
              }}
              placeholder="留空不改"
              suffix="个"
            />
          </Field>
          <Field
            name="defaultMaxConcurrency"
            label="默认资源组并发上限"
            htmlFor={defConcId}
            error={errors.defaultMaxConcurrency}
          >
            <NumberInput
              id={defConcId}
              value={defaultMaxConcText}
              onChange={(v) => {
                setDefaultMaxConcText(v);
                clearErr('defaultMaxConcurrency');
                clearErr('trinoQuota');
              }}
              placeholder="留空不改"
              suffix="个"
            />
          </Field>
        </>
      ) : null}

      {kind === 'TENANT_EXTRA_CONCURRENCY' ? (
        <>
          <Field name="extraEngine" label="引擎" htmlFor={extraEngineId} error={errors.extraEngine}>
            <select
              id={extraEngineId}
              className="input"
              value={extraEngine}
              onChange={(e) => setExtraEngine(e.target.value)}
            >
              <option value="trino">Trino</option>
              <option value="spark">Spark</option>
            </select>
          </Field>
          <Field
            name="extraConcurrency"
            label="申请额外并发数"
            htmlFor={extraConcId}
            required
            error={errors.extraConcurrency}
          >
            <NumberInput
              id={extraConcId}
              value={extraConcText}
              onChange={(v) => {
                setExtraConcText(v);
                clearErr('extraConcurrency');
              }}
              placeholder=""
              suffix="个"
            />
          </Field>
          <Field
            name="extraTtlSeconds"
            label="有效时长"
            htmlFor={extraTtlId}
            required
            hint="1 分钟到 30 天"
            error={errors.extraTtlSeconds}
          >
            <DurationInput
              id={extraTtlId}
              state={extraTtlDur}
              onChange={(st) => {
                setExtraTtlDur(st);
                clearErr('extraTtlSeconds');
              }}
              units={['m', 'h', 'd']}
              placeholder=""
              presets={EXTRA_TTL_PRESETS}
            />
          </Field>
          <Field name="extraAccount" label="指定账号（可选）" htmlFor={extraAccountId} error={errors.extraAccount}>
            <input
              id={extraAccountId}
              type="text"
              className="input"
              placeholder="留空表示全租户共享"
              maxLength={128}
              autoComplete="off"
              spellCheck={false}
              value={extraAccount}
              onChange={(e) => setExtraAccount(e.target.value)}
            />
          </Field>
        </>
      ) : null}

      {kind === 'RESOURCE_ISOLATION' ? (
        <>
          <Field name="dimension" label="隔离维度" htmlFor={dimId} error={errors.dimension}>
            <select
              id={dimId}
              className="input"
              value={dimension}
              onChange={(e) => setDimension(e.target.value)}
            >
              {(showServingDims ? [...CORE_ISO_DIM_OPTIONS, ...SERVING_ISO_DIM_OPTIONS] : CORE_ISO_DIM_OPTIONS).map(
                (o) => (
                  <option key={o.value} value={o.value}>
                    {o.label}
                  </option>
                ),
              )}
            </select>
          </Field>
          <Field name="targetMode" label="目标隔离模式" htmlFor={modeId} error={errors.targetMode}>
            <select
              id={modeId}
              className="input"
              value={targetMode}
              onChange={(e) => setTargetMode(e.target.value)}
            >
              {APPROVAL_ISO_MODE_OPTIONS.map((o) => (
                <option key={o.value} value={o.value}>
                  {o.label}
                </option>
              ))}
            </select>
          </Field>
          <details className="more">
            <summary>高级选项：独立在线入口隔离（可选）</summary>
            <label className="check-item" style={{ marginTop: '4px' }}>
              <input
                type="checkbox"
                checked={showServingDims}
                onChange={(e) => {
                  const checked = e.target.checked;
                  setShowServingDims(checked);
                  if (!checked && SERVING_ISO_DIM_OPTIONS.some((o) => o.value === dimension)) {
                    setDimension('trino');
                  }
                }}
              />
              <span>包含独立在线入口维度（在线网关 / 在线 DB Proxy）</span>
            </label>
          </details>
        </>
      ) : null}

      {kind === 'RESOURCE_SCALE' ? (
        <>
          <Field name="scaleEngine" label="扩容对象类型" htmlFor={scaleEngineId} error={errors.scaleEngine}>
            <select
              id={scaleEngineId}
              className="input"
              value={scaleEngine}
              onChange={(e) => setScaleEngine(e.target.value)}
            >
              <option value="TRINO">Trino Engine</option>
              <option value="SPARK">Spark Engine</option>
              <option value="DB_ADAPTER">DB Proxy</option>
            </select>
          </Field>
          <Field
            name="targetName"
            label="目标引擎 / 资源池名称"
            htmlFor={targetNameId}
            required
            error={errors.targetName}
          >
            <input
              id={targetNameId}
              type="text"
              className="input"
              placeholder="例如 adhoc 或 pool-a"
              maxLength={64}
              autoComplete="off"
              spellCheck={false}
              value={targetName}
              onChange={(e) => {
                setTargetName(e.target.value);
                clearErr('targetName');
              }}
            />
          </Field>
          <Field name="desiredSpec" label="期望规格说明" htmlFor={desiredSpecId} required error={errors.desiredSpec}>
            <input
              id={desiredSpecId}
              type="text"
              className="input"
              placeholder="例如：并发能力翻倍，或支持峰值 50 并发"
              maxLength={128}
              autoComplete="off"
              spellCheck={false}
              value={desiredSpec}
              onChange={(e) => {
                setDesiredSpec(e.target.value);
                clearErr('desiredSpec');
              }}
            />
          </Field>
        </>
      ) : null}

      <Field name="reason" label="申请原因" htmlFor={reasonId} required error={errors.reason}>
        <textarea
          id={reasonId}
          className="input"
          rows={3}
          maxLength={255}
          placeholder="请说明业务背景、预期峰值与持续时间"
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

function openApprovalPanel(initialKind: string, onSubmitted?: () => void, initialTenant: string | null = null): void {
  openPanel({
    title: '发起资源与配额申请',
    render: (sheet) => (
      <ApprovalPanelForm
        sheet={sheet}
        initialKind={initialKind}
        initialTenant={initialTenant}
        onSubmitted={onSubmitted}
      />
    ),
  });
}

/* ---------------- 我的资源主页面 ---------------- */

interface MyResourcesData {
  tenants: any[];
  rgList: any[];
  ovList: any[];
  approvals: any[];
}

export default function MyResourcesPage(): React.ReactElement {
  const storeTenant = useAppStore((s) => s.tenant);
  const params = useAppStore((s) => s.params);

  const [showExpiredOv, setShowExpiredOv] = useState(false);
  const [advOpen, setAdvOpen] = useState(false);
  const [data, setData] = useState<MyResourcesData | null>(null);
  const [err, setErr] = useState<unknown>(null);

  const overridesRef = useRef<HTMLDivElement>(null);
  const aliveRef = useRef(true);
  const appliedParamRef = useRef<string | null>(null);

  const loadData = useCallback(
    async (includeExpired: boolean = showExpiredOv) => {
      try {
        const [ts, rgs, ov, ap] = await Promise.all([
          api.get('/api/v1/tenants'),
          api.get(`/api/v1/resource-groups${query(tenantQuery())}`),
          api.get(`/api/v1/quota-overrides${query({ ...tenantQuery(), includeExpired: includeExpired ? 'true' : 'false' })}`),
          api.get(`/api/v1/approvals${query(tenantQuery())}`),
        ]);
        if (!aliveRef.current) return;
        const curTenant = useAppStore.getState().tenant;
        // 租户管理员视角不展示公共租户
        const tenants = (ts.tenants || []).filter(
          (t: any) => t.id !== 'public' && !t.builtIn && (!curTenant || t.id === curTenant),
        );
        const rgList = (rgs.resourceGroups || []).filter((g: any) => g.tenant !== 'public');
        const ovList = (ov.overrides || []).filter((o: any) => o.tenant !== 'public');
        const approvals = ap.approvals || [];
        setData({ tenants, rgList, ovList, approvals });
        setErr(null);
      } catch (e) {
        if (!aliveRef.current || isHandledError(e)) return;
        setErr(e);
      }
    },
    [showExpiredOv],
  );

  useEffect(() => {
    aliveRef.current = true;
    void loadData(showExpiredOv);
    return () => {
      aliveRef.current = false;
    };
  }, [loadData, showExpiredOv, storeTenant]);

  useEffect(() => {
    if (params.get('tab') === 'overrides') {
      requestAnimationFrame(() => overridesRef.current?.scrollIntoView({ behavior: 'smooth', block: 'start' }));
    }
  }, [params, data]);

  const reloadAll = useCallback(() => {
    void loadData(showExpiredOv);
  }, [loadData, showExpiredOv]);

  const reloadWithBadge = useCallback(() => {
    void loadData(showExpiredOv);
    void refreshPendingBadge();
  }, [loadData, showExpiredOv]);

  useEffect(() => {
    const applyKind = params.get('apply');
    if (!applyKind) {
      appliedParamRef.current = null;
      return;
    }
    if (!data || !data.tenants.length) return;
    if (appliedParamRef.current === applyKind) return;
    appliedParamRef.current = applyKind;
    const validKind = KIND_OPTIONS.some((o) => o.value === applyKind) ? applyKind : 'TENANT_QUOTA';
    replaceParams({ apply: null });
    openApprovalPanel(validKind, reloadAll);
  }, [params, data, reloadAll]);

  const current = data && data.tenants.length ? data.tenants[0] : null;
  const multiTenant = Boolean(data && data.tenants.length > 1 && !storeTenant);
  const ceilings = data ? Object.fromEntries(data.tenants.map((t) => [t.id, t])) : {};
  const kpiDefRg = current && data ? data.rgList.find((g) => g.tenant === current.id && g.isDefault) : null;
  const totalTrinoQuota = data ? data.tenants.reduce((sum, t) => sum + Number(t.trinoQuota || 0), 0) : 0;
  const totalSparkQuota = data ? data.tenants.reduce((sum, t) => sum + Number(t.sparkQuota || 0), 0) : 0;
  const defRgCount = data
    ? data.tenants.filter((t) => data.rgList.some((g) => g.tenant === t.id && g.isDefault)).length
    : 0;
  const pendingN = data ? data.approvals.filter((a) => a.status === 'PENDING').length : 0;
  const deliveryN = data ? data.approvals.filter((a) => a.status === 'DELIVERY_PENDING').length : 0;

  return (
    <PageLayout
      title="我的资源"
      crumbs={crumbsFor('my-resources')}
      actions={
        <>
          <Btn disabled={!current} onClick={() => openApprovalPanel('RESOURCE_ISOLATION', reloadAll)}>
            申请扩容 / 隔离升级
          </Btn>
          <Btn disabled={!current} onClick={() => openApprovalPanel('TENANT_EXTRA_CONCURRENCY', reloadAll)}>
            申请临时额外并发
          </Btn>
          <Btn kind="primary" disabled={!current} onClick={() => openApprovalPanel('TENANT_QUOTA', reloadAll)}>
            申请调整租户配额
          </Btn>
        </>
      }
    >
      {err ? (
        <ErrorBlock err={err} retry={reloadAll} what="我的资源" />
      ) : !data ? (
        <LoadingBlock />
      ) : !current ? (
        <EmptyState message="当前没有可见的业务租户资源。" />
      ) : (
        <>
          <KpiRow
            items={[
              {
                label: 'Trino 并发总配额',
                value: fmtQuota(multiTenant ? totalTrinoQuota : current.trinoQuota),
                sub: multiTenant
                  ? `管理 ${data.tenants.length} 个租户（合计）`
                  : `允许路由组 ${joinList(current.trinoGroups, '无')}`,
              },
              {
                label: 'Spark 并发总配额',
                value: fmtQuota(multiTenant ? totalSparkQuota : current.sparkQuota),
                sub: multiTenant
                  ? `管理 ${data.tenants.length} 个租户（合计）`
                  : `允许 Spark Engine ${joinList(current.sparkPools, '无')}`,
              },
              {
                label: '默认资源组',
                value: multiTenant ? `${defRgCount} / ${data.tenants.length} 个` : kpiDefRg ? kpiDefRg.name : '缺失',
                compact: !multiTenant,
                sub: multiTenant
                  ? `共 ${data.rgList.length} 个资源组`
                  : kpiDefRg
                    ? fmtDefaultGroupConcSummary(kpiDefRg)
                    : '缺少默认资源组',
              },
              {
                label: '待处理申请',
                value: `${pendingN + deliveryN}`,
                sub: deliveryN
                  ? `待审批 ${pendingN} · 待交付 ${deliveryN}（共 ${data.approvals.length} 条）`
                  : `共 ${data.approvals.length} 条申请记录`,
              },
            ]}
          />

          {data.tenants.map((t) => (
            <ReadonlyIsoCard key={`iso-${t.id}`} tenant={t} onSubmitted={reloadAll} />
          ))}

          {data.tenants.map((t) => (
            <ReadonlyQuotaCard key={t.id} tenant={t} rgList={data.rgList} onSubmitted={reloadAll} />
          ))}

          <div ref={overridesRef}>
            <Card
              title="组内临时提额"
              actions={
                <>
                  <Segmented
                    label="筛选提额记录"
                    options={[
                      { value: 'active', label: '生效中' },
                      { value: 'recent', label: '含近 7 天已结束' },
                    ]}
                    value={showExpiredOv ? 'recent' : 'active'}
                    onChange={(v) => setShowExpiredOv(v === 'recent')}
                  />
                  <Btn
                    kind="primary"
                    onClick={() =>
                      openOverridePanel({
                        tenant: multiTenant ? undefined : current.id,
                        groups: data.rgList,
                        tenantCeilings: ceilings,
                        onSaved: reloadAll,
                        onEscalateApproval: () => openApprovalPanel('TENANT_EXTRA_CONCURRENCY', reloadAll),
                      })
                    }
                  >
                    新建组内临时提额
                  </Btn>
                </>
              }
            >
              <OverridesTable
                list={data.ovList}
                groups={data.rgList}
                reload={reloadAll}
                showExpired={showExpiredOv}
              />
            </Card>
          </div>

          <details
            className="adv-details"
            onToggle={(e) => {
              if ((e.currentTarget as HTMLDetailsElement).open) setAdvOpen(true);
            }}
          >
            <summary>高级设置：自定义资源组</summary>
            <div className="adv-body embedded-page">
              {advOpen ? <ResourceGroupsPage embedded hideHeader onChanged={reloadAll} /> : null}
            </div>
          </details>

          <Card
            title="我的申请进度"
            flush
            actions={
              <>
                <Btn onClick={reloadAll}>刷新</Btn>
                <Btn kind="primary" onClick={() => openApprovalPanel('TENANT_QUOTA', reloadAll)}>
                  发起新申请
                </Btn>
              </>
            }
          >
            <ApprovalsTable
              list={data.approvals}
              reload={reloadWithBadge}
              canReview={false}
              showTenant={showTenantColumn()}
            />
          </Card>
        </>
      )}
    </PageLayout>
  );
}
