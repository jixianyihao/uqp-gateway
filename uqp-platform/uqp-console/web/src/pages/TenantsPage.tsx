import React, { useCallback, useEffect, useId, useRef, useState } from 'react';
import { api, ApiError, refreshSession, reportError } from '../api/client';
import { DataTable, type Column } from '../components/DataTable';
import {
  CheckboxGroup,
  Field,
  FormSection,
  FormSheet,
  NumberInput,
  parseNumText,
  Segmented,
  TagInput,
  validateNum,
} from '../components/FormFields';
import {
  Attention,
  Btn,
  Card,
  EmptyContent,
  ErrorBlock,
  Facts,
  Kv,
  Lines,
  LoadingBlock,
  NameCell,
  PageLayout,
  Pill,
  RowActions,
  Status,
  Tabs,
  Tag,
  VipPill,
} from '../components/Primitives';
import { MoreMenu } from '../components/Tip';
import {
  ENTRY_LABEL,
  fmtBytes,
  fmtDateTime,
  fmtLimitSec,
  fmtNum,
  fmtOperator,
  fmtQuota,
  fmtSec,
  joinList,
  label,
  STATUS_LABEL,
  WORKLOAD_LABEL,
} from '../lib/format';
import { helpText } from '../lib/help';
import {
  CORE_ISO_DIMS,
  ISO_DIMS,
  ISO_MODE_OPTIONS,
  SERVING_ISO_DIMS,
  computeIsolationRows,
  computeServingIsolationRows,
  normalizeSelectableIsoMode,
  summarizeIsolationPills,
  type DedicatedGatewayInfo,
} from '../lib/isolation';
import { crumbsFor } from '../lib/nav';

export type { DedicatedGatewayInfo };
import { enc, query } from '../lib/url';
import {
  confirmAction,
  effect,
  go,
  openModal,
  openPanel,
  replaceParams,
  setTenantFilter,
  toast,
  useAppStore,
  type SheetContext,
} from '../store/appStore';
import { openOverridePanel, OverridesTable } from './OverridesPage';
import { EngineConcStack, openResourceGroupPanel } from './ResourceGroupsPage';

const ID_RE = /^[a-z][a-z0-9_]{1,31}$/;
const NO_SPACE_RE = /^\S{1,128}$/;
const MEMBER_LABEL: Record<string, string> = { DEPT: '部门', PERSON: '个人' };
const MAX_QUOTA = 100000;

const VIP_OPTIONS = [
  { value: 'NONE', label: '普通' },
  { value: 'P0', label: 'VIP P0（核心保障）' },
  { value: 'P1', label: 'VIP P1（重点业务）' },
  { value: 'P2', label: 'VIP P2（高优业务）' },
];

interface DomainPreset {
  id: string;
  name: string;
  vipTier: string;
  trinoQuota: number;
  sparkQuota: number;
  isolation: Record<string, string>;
}

const DOMAIN_PRESETS: DomainPreset[] = [
  { id: 'power_thermal', name: '功耗热领域', vipTier: 'P1', trinoQuota: 30, sparkQuota: 10, isolation: {} },
  { id: 'flagship', name: '旗舰', vipTier: 'P0', trinoQuota: 60, sparkQuota: 20, isolation: { dbAnalytic: 'DEDICATED' } },
  { id: 'iot', name: 'IOT', vipTier: 'P1', trinoQuota: 40, sparkQuota: 15, isolation: {} },
  { id: 'nova', name: 'Nova', vipTier: 'P1', trinoQuota: 35, sparkQuota: 10, isolation: {} },
  { id: 'wearable', name: '穿戴', vipTier: 'P2', trinoQuota: 25, sparkQuota: 8, isolation: {} },
  { id: 'audio', name: '音频', vipTier: 'P2', trinoQuota: 20, sparkQuota: 5, isolation: {} },
  { id: 'tablet_pc', name: '平板PC', vipTier: 'P1', trinoQuota: 30, sparkQuota: 10, isolation: {} },
];

interface TenantMember {
  kind: string;
  value: string;
}

interface TenantTargets {
  trinoGroups?: string[];
  sparkPools?: string[];
}

interface TenantRecord {
  id: string;
  name: string;
  builtIn?: boolean;
  vipTier?: string;
  trinoQuota?: number;
  sparkQuota?: number;
  isolation?: Record<string, string>;
  trinoGroups?: string[];
  sparkPools?: string[];
  admins?: string[];
  defaultResourceGroup?: string | null;
  resourceGroups?: string[];
  members?: TenantMember[];
  serviceAccounts?: number;
  dedicatedAdapters?: Array<{ name: string; kind: string; entry: string; sparkPool?: string | null }>;
  dedicatedGateways?: Partial<Record<'analytic' | 'serving', DedicatedGatewayInfo>>;
  updatedAt?: string;
  updatedBy?: string;
}

interface TenantsListRes {
  tenants?: TenantRecord[];
  canEdit?: boolean;
  targets?: TenantTargets;
}

interface ResourceGroupRecord {
  name: string;
  tenant: string;
  isDefault?: boolean;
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
  spark1dSec?: number | null;
  spark7dSec?: number | null;
  trinoMaxRunTimeSec?: number | null;
  trinoMaxScanBytes?: number | null;
  trinoMaxMemoryBytes?: number | null;
  sparkMaxRunTimeSec?: number | null;
  trinoGroup?: string | null;
  sparkPool?: string | null;
}

interface OverrideRecord {
  id?: string | number;
  tenant?: string;
  active?: boolean;
  [key: string]: unknown;
}

interface AdapterGroupRecord {
  name: string;
  kind?: string;
  entry?: string;
  ownerTenant?: string | null;
  sparkPool?: string | null;
}

interface ServiceAccountRecord {
  account: string;
  workload?: string;
  status?: string;
}

const isHandled = (e: unknown): boolean => Boolean(e && typeof e === 'object' && 'handled' in e && (e as ApiError).handled);
const countOf = (list: TenantMember[] | undefined, kind: string): number => (list || []).filter((m) => m.kind === kind).length;
const nul = (x: unknown): boolean => x === null || x === undefined;

function cannotDelete(t: TenantRecord): string | null {
  if (t.builtIn) return '公共租户不能删';
  if ((t.members || []).length) return '先移除它的归属';
  if (Number(t.serviceAccounts) > 0) return '先把它的服务账号迁走';
  return null;
}

function renderIsolationPills(t: TenantRecord, allTenants: TenantRecord[]): React.ReactNode {
  const summary = summarizeIsolationPills(t, { allTenants });
  if (!summary.items.length) return <span className="muted">全部共享</span>;
  return (
    <div className="pill-row" title={summary.title}>
      {summary.items.map((it) => (
        <Pill key={it.key} kind={it.kind}>
          {it.text}
        </Pill>
      ))}
      {summary.restCount > 0 ? <Pill kind="muted">{`+${summary.restCount}`}</Pill> : null}
    </div>
  );
}

async function removeTenant(t: TenantRecord, reload: () => void, sheet?: SheetContext): Promise<void> {
  const groups = joinList(t.resourceGroups, '');
  const ok = await confirmAction({
    title: `删除租户 ${t.name}？`,
    message: `会一并删掉它的资源组${groups ? `（${groups}）` : ''}、分组规则、临时提额、允许清单和管理员，不能恢复。`,
    confirmText: '删除',
  });
  if (!ok) return;
  try {
    await api.del(`/api/v1/tenants/${enc(t.id)}`);
    if (sheet) {
      sheet.markClean();
      sheet.close();
    }
    toast(effect('已删除'));
    await refreshSession();
    reload();
  } catch (e) {
    reportError(e, { IN_USE: '先移除它的归属，把服务账号迁到别的租户，再删除。' });
  }
}

function targetOptions(all?: string[], current?: string[]): Array<{ value: string; label: string }> {
  return [...new Set([...(all || []), ...(current || [])])].sort().map((x) => ({ value: x, label: x }));
}

function defaultIsoMap(iso?: Record<string, string>): Record<string, string> {
  const out: Record<string, string> = {};
  for (const dim of ISO_DIMS) out[dim.key] = normalizeSelectableIsoMode(iso?.[dim.key]);
  return out;
}

/* ---------------- 独占网关入口登记与解绑 ---------------- */

const DedicatedGatewayModal: React.FC<{
  sheet: SheetContext;
  tenant: TenantRecord;
  mode: 'analytic' | 'serving';
  existing?: DedicatedGatewayInfo | null;
  reload: () => void;
}> = ({ sheet, tenant, mode, existing, reload }) => {
  const urlId = useId();
  const nameId = useId();
  const refId = useId();
  const modeLabel = mode === 'serving' ? '在线网关' : '查询网关';

  const [endpointUrl, setEndpointUrl] = useState(existing?.endpointUrl || '');
  const [gatewayName, setGatewayName] = useState(existing?.gatewayName || '');
  const [deliveryRef, setDeliveryRef] = useState(existing?.deliveryRef || '');
  const [errors, setErrors] = useState<Record<string, string | null>>({});

  return (
    <FormSheet
      sheet={sheet}
      kind="modal"
      submitText={existing ? '保存入口' : '登记独占入口'}
      doneText={effect(existing ? `已更新独占${modeLabel}入口` : `已登记独占${modeLabel}入口`)}
      onValidate={() => {
        const next: Record<string, string | null> = {};
        const url = endpointUrl.trim();
        if (!url) {
          next.endpointUrl = '请填写这一项。';
        } else if (!/^https?:\/\/\S+$/i.test(url)) {
          next.endpointUrl = '请填写以 https:// 或 http:// 开头的完整入口地址。';
        }
        setErrors(next);
        return { fieldErrors: next };
      }}
      onApiFieldError={(field, msg) => {
        if (field !== 'endpointUrl' && field !== 'gatewayName' && field !== 'deliveryRef') return false;
        setErrors((prev) => ({ ...prev, [field]: msg }));
        return true;
      }}
      onSubmit={async () => {
        const body: Record<string, unknown> = {
          endpointUrl: endpointUrl.trim(),
        };
        if (gatewayName.trim()) body.gatewayName = gatewayName.trim();
        if (deliveryRef.trim()) body.deliveryRef = deliveryRef.trim();
        await api.put(`/api/v1/tenants/${enc(tenant.id)}/gateways/${mode}`, body);
        reload();
      }}
    >
      <Field
        name="endpointUrl"
        label={`独占${modeLabel}入口地址`}
        htmlFor={urlId}
        required
        hint="登记后共享网关将拒绝该租户并提示此地址；请先确认对应 Helm dedicatedGateways 实例已就绪"
        error={errors.endpointUrl}
      >
        <input
          id={urlId}
          type="url"
          className="input input-wide"
          placeholder="https://flagship-uqp.internal:8443"
          maxLength={256}
          autoComplete="off"
          spellCheck={false}
          aria-required="true"
          aria-invalid={errors.endpointUrl ? 'true' : undefined}
          value={endpointUrl}
          onChange={(e) => {
            setEndpointUrl(e.target.value);
            if (errors.endpointUrl) setErrors((p) => ({ ...p, endpointUrl: null }));
          }}
        />
      </Field>
      <Field
        name="gatewayName"
        label="K8s 工作负载名（可选）"
        htmlFor={nameId}
        hint="例如 uqp-gateway-flagship，对应 Helm dedicatedGateways 中的实例名"
        error={errors.gatewayName}
      >
        <input
          id={nameId}
          type="text"
          className="input input-wide"
          placeholder={mode === 'serving' ? `uqp-gateway-serving-${tenant.id}` : `uqp-gateway-${tenant.id}`}
          maxLength={128}
          autoComplete="off"
          spellCheck={false}
          aria-invalid={errors.gatewayName ? 'true' : undefined}
          value={gatewayName}
          onChange={(e) => {
            setGatewayName(e.target.value);
            if (errors.gatewayName) setErrors((p) => ({ ...p, gatewayName: null }));
          }}
        />
      </Field>
      <Field
        name="deliveryRef"
        label="交付单号 / 变更链接（可选）"
        htmlFor={refId}
        hint="例如 CHG-20261206 或变更记录链接"
        error={errors.deliveryRef}
      >
        <input
          id={refId}
          type="text"
          className="input input-wide"
          placeholder="CHG-20261206"
          maxLength={128}
          autoComplete="off"
          spellCheck={false}
          aria-invalid={errors.deliveryRef ? 'true' : undefined}
          value={deliveryRef}
          onChange={(e) => {
            setDeliveryRef(e.target.value);
            if (errors.deliveryRef) setErrors((p) => ({ ...p, deliveryRef: null }));
          }}
        />
      </Field>
    </FormSheet>
  );
};

function openDedicatedGatewayModal(
  tenant: TenantRecord,
  mode: 'analytic' | 'serving',
  existing: DedicatedGatewayInfo | null,
  reload: () => void,
): void {
  const modeLabel = mode === 'serving' ? '在线网关' : '查询网关';
  openModal({
    title: existing ? `编辑独占${modeLabel}入口` : `登记独占${modeLabel}入口`,
    subtitle: `${tenant.name}（${tenant.id}）`,
    render: (sheet) => (
      <DedicatedGatewayModal sheet={sheet} tenant={tenant} mode={mode} existing={existing} reload={reload} />
    ),
  });
}

async function unbindDedicatedGateway(
  tenantId: string,
  tenantLabel: string,
  mode: 'analytic' | 'serving',
  reload: () => void,
): Promise<void> {
  const modeLabel = mode === 'serving' ? '在线网关' : '查询网关';
  const ok = await confirmAction({
    title: `解除 ${tenantLabel} 的独占${modeLabel}绑定？`,
    message: `解除后共享${modeLabel}将重新允许该租户接入。若原独占网关工作负载不再使用，请同步从 Helm dedicatedGateways 下线。`,
    confirmText: '解除绑定',
  });
  if (!ok) return;
  try {
    await api.del(`/api/v1/tenants/${enc(tenantId)}/gateways/${mode}`);
    toast(effect('已解除绑定'));
    reload();
  } catch (e) {
    reportError(e);
  }
}

/* ---------------- 抽屉表单（新建租户 + 编辑基本与隔离） ---------------- */

const TenantFormBody: React.FC<{
  mode: 'create' | 'edit';
  tenant: TenantRecord | null;
  targets: TenantTargets;
  reload: () => void;
  sheet: SheetContext;
}> = ({ mode, tenant: t, targets, reload, sheet }) => {
  const isNew = mode === 'create';
  const idFieldId = useId();
  const nameId = useId();
  const vipId = useId();
  const trinoQuotaId = useId();
  const sparkQuotaId = useId();
  const defGroupNameId = useId();
  const defGroupConcId = useId();
  const defGroupPerAcctId = useId();

  const [tenantId, setTenantId] = useState('');
  const [name, setName] = useState(t ? t.name : '');
  const [vipTier, setVipTier] = useState((t && t.vipTier) || 'NONE');
  const [trinoQuota, setTrinoQuota] = useState(String(t ? (t.trinoQuota ?? 10) : 10));
  const [sparkQuota, setSparkQuota] = useState(String(t ? (t.sparkQuota ?? 0) : 0));
  const [isolation, setIsolation] = useState<Record<string, string>>(() => defaultIsoMap(t?.isolation));
  const [trinoGroups, setTrinoGroups] = useState<string[]>((t && t.trinoGroups) || []);
  const [sparkPools, setSparkPools] = useState<string[]>((t && t.sparkPools) || []);
  const [admins, setAdmins] = useState<string[]>((t && t.admins) || []);
  const [defaultGroupName, setDefaultGroupName] = useState('');
  const [defaultGroupConcurrency, setDefaultGroupConcurrency] = useState('10');
  const [defaultGroupPerAccount, setDefaultGroupPerAccount] = useState('3');
  const [errors, setErrors] = useState<Record<string, string | null>>({});

  const clearErr = (k: string) => {
    if (errors[k]) setErrors((prev) => ({ ...prev, [k]: null }));
  };

  const trinoOpts = targetOptions(targets.trinoGroups, t?.trinoGroups);
  const sparkOpts = targetOptions(targets.sparkPools, t?.sparkPools);

  const applyPreset = (p: DomainPreset) => {
    setTenantId(p.id);
    setName(p.name);
    setVipTier(p.vipTier);
    setTrinoQuota(String(p.trinoQuota));
    setSparkQuota(String(p.sparkQuota));
    setIsolation(defaultIsoMap(p.isolation));
    if ((targets.trinoGroups || []).length) {
      setTrinoGroups([targets.trinoGroups![0]]);
    }
    setErrors({});
    sheet.markDirty();
  };

  const validate = () => {
    const next: Record<string, string | null> = {};
    if (isNew) {
      const tid = tenantId.trim();
      if (!tid) next.id = '请填写这一项。';
      else if (!ID_RE.test(tid)) next.id = '要以小写字母开头，2–32 位小写字母、数字或下划线。';
    }
    if (!name.trim()) next.name = '请填写这一项。';

    const tq = parseNumText(trinoQuota, true);
    const tqErr = validateNum(tq, { integer: true, min: 0, max: MAX_QUOTA, required: true });
    if (tqErr) next.trinoQuota = tqErr;

    const sq = parseNumText(sparkQuota, true);
    const sqErr = validateNum(sq, { integer: true, min: 0, max: MAX_QUOTA, required: true });
    if (sqErr) next.sparkQuota = sqErr;

    if (!trinoGroups.length) next.trinoGroups = '请至少选择一项。';

    if (isNew) {
      const dgn = defaultGroupName.trim();
      if (dgn && !/^[a-z0-9_]{2,64}$/.test(dgn)) {
        next.defaultGroupName = '要用 2–64 位小写字母、数字、下划线。';
      }
      const dgc = parseNumText(defaultGroupConcurrency, true);
      const dgcErr = validateNum(dgc, { integer: true, min: 0, required: false });
      if (dgcErr) next.defaultGroupConcurrency = dgcErr;

      const dgp = parseNumText(defaultGroupPerAccount, true);
      const dgpErr = validateNum(dgp, { integer: true, min: 0, required: false });
      if (dgpErr) next.defaultGroupPerAccount = dgpErr;
    }

    setErrors(next);
    return { fieldErrors: next };
  };

  const handleSubmit = async () => {
    const body = {
      name: name.trim(),
      vipTier: vipTier || 'NONE',
      isolation,
      trinoQuota: parseNumText(trinoQuota, true) ?? 0,
      sparkQuota: parseNumText(sparkQuota, true) ?? 0,
      trinoGroups,
      sparkPools,
      admins: t?.builtIn ? [] : admins,
    };

    if (isNew) {
      const dgc = parseNumText(defaultGroupConcurrency, true);
      const dgp = parseNumText(defaultGroupPerAccount, true);
      const defaultGroup: { maxConcurrency: number; maxConcurrencyPerAccount: number; name?: string } = {
        maxConcurrency: dgc ?? 0,
        maxConcurrencyPerAccount: dgp ?? 0,
      };
      if (defaultGroupName.trim()) defaultGroup.name = defaultGroupName.trim();
      try {
        await api.post('/api/v1/tenants', { id: tenantId.trim(), ...body, defaultGroup });
      } catch (e) {
        if (e instanceof ApiError && e.field && e.field.startsWith('defaultGroup.')) {
          e.field = e.field === 'defaultGroup.name' ? 'defaultGroupName' : null;
        }
        throw e;
      }
    } else if (t) {
      await api.put(`/api/v1/tenants/${enc(t.id)}`, body);
    }
    await refreshSession();
    reload();
  };

  const renderedErrorFields = new Set([
    'name',
    'vipTier',
    'trinoQuota',
    'sparkQuota',
    'trinoGroups',
    'sparkPools',
    ...(isNew ? ['id', 'defaultGroupName', 'defaultGroupConcurrency', 'defaultGroupPerAccount'] : []),
    ...(!t?.builtIn ? ['admins'] : []),
  ]);

  return (
    <FormSheet
      sheet={sheet}
      fieldForCode={isNew ? { NAME_TAKEN: 'id' } : undefined}
      doneText={effect(isNew ? '已新建' : '已保存')}
      onValidate={validate}
      onApiFieldError={(f, msg) => {
        if (f === 'isolation' || !renderedErrorFields.has(f)) return false;
        setErrors((prev) => ({ ...prev, [f]: msg }));
        return true;
      }}
      onSubmit={handleSubmit}
    >
      {isNew ? (
        <>
          <div className="preset-bar">
            <span className="preset-bar-label">快速套用业务域模板（可继续微调）：</span>
            {DOMAIN_PRESETS.map((p) => (
              <button
                key={p.id}
                type="button"
                className="preset-chip"
                onClick={() => applyPreset(p)}
              >
                {`${p.name}（VIP ${p.vipTier}）`}
              </button>
            ))}
          </div>
          <Field
            label="租户编号"
            htmlFor={idFieldId}
            required
            hint="小写字母开头，2–32 位；建好后不能改"
            error={errors.id}
            name="id"
          >
            <input
              id={idFieldId}
              type="text"
              className="input input-short"
              maxLength={32}
              placeholder="比如 flagship"
              autoComplete="off"
              aria-invalid={errors.id ? 'true' : undefined}
              value={tenantId}
              onChange={(e) => {
                setTenantId(e.target.value);
                clearErr('id');
              }}
            />
          </Field>
        </>
      ) : null}

      <Field label="名称" htmlFor={nameId} required error={errors.name} name="name">
        <input
          id={nameId}
          type="text"
          className="input"
          maxLength={128}
          placeholder="比如 商业智能"
          autoComplete="off"
          aria-invalid={errors.name ? 'true' : undefined}
          value={name}
          onChange={(e) => {
            setName(e.target.value);
            clearErr('name');
          }}
        />
      </Field>

      <Field
        label="VIP 保障等级"
        htmlFor={vipId}
        hint="供 Trino 资源组和路由策略优先保障使用"
        error={errors.vipTier}
        name="vipTier"
      >
        <select
          id={vipId}
          className="input input-short"
          value={vipTier}
          onChange={(e) => setVipTier(e.target.value)}
        >
          {VIP_OPTIONS.map((o) => (
            <option key={o.value} value={o.value}>
              {o.label}
            </option>
          ))}
        </select>
      </Field>

      <FormSection title="配额" tipKey="quota" />
      <div className="form-row">
        <Field
          label="Trino"
          htmlFor={trinoQuotaId}
          required
          hint="0 = 不可使用 Trino"
          error={errors.trinoQuota}
          name="trinoQuota"
        >
          <NumberInput
            id={trinoQuotaId}
            value={trinoQuota}
            onChange={(raw) => {
              setTrinoQuota(raw);
              clearErr('trinoQuota');
            }}
            placeholder=""
            suffix="个"
          />
        </Field>
        <Field
          label="Spark"
          htmlFor={sparkQuotaId}
          required
          hint="0 = 不可使用 Spark"
          error={errors.sparkQuota}
          name="sparkQuota"
        >
          <NumberInput
            id={sparkQuotaId}
            value={sparkQuota}
            onChange={(raw) => {
              setSparkQuota(raw);
              clearErr('sparkQuota');
            }}
            placeholder=""
            suffix="个"
          />
        </Field>
      </div>

      <FormSection title="资源隔离策略" />
      <div className="iso-grid">
        {CORE_ISO_DIMS.map((dim) => {
          const selectId = `iso-${dim.key}`;
          return (
            <div key={dim.key} className="iso-item">
              <Field label={dim.label} htmlFor={selectId} name={`iso_${dim.key}`}>
                <select
                  id={selectId}
                  className="input"
                  value={normalizeSelectableIsoMode(isolation[dim.key])}
                  onChange={(e) => setIsolation((prev) => ({ ...prev, [dim.key]: e.target.value }))}
                >
                  {ISO_MODE_OPTIONS.map((m) => (
                    <option key={m.value} value={m.value}>
                      {m.label}
                    </option>
                  ))}
                </select>
              </Field>
            </div>
          );
        })}
      </div>
      <details
        className="more"
        open={SERVING_ISO_DIMS.some((d) => normalizeSelectableIsoMode(isolation[d.key]) === 'DEDICATED')}
      >
        <summary>高级选项：独立在线入口隔离（可选）</summary>
        <p className="more-hint">
          仅在使用独立在线只读入口（uqp-gateway-serving）时需要配置隔离等级。
        </p>
        <div className="iso-grid">
          {SERVING_ISO_DIMS.map((dim) => {
            const selectId = `iso-${dim.key}`;
            return (
              <div key={dim.key} className="iso-item">
                <Field label={dim.label} htmlFor={selectId} name={`iso_${dim.key}`}>
                  <select
                    id={selectId}
                    className="input"
                    value={normalizeSelectableIsoMode(isolation[dim.key])}
                    onChange={(e) => setIsolation((prev) => ({ ...prev, [dim.key]: e.target.value }))}
                  >
                    {ISO_MODE_OPTIONS.map((m) => (
                      <option key={m.value} value={m.value}>
                        {m.label}
                      </option>
                    ))}
                  </select>
                </Field>
              </div>
            );
          })}
        </div>
      </details>

      <FormSection title="允许清单" tipKey="allowList" />
      <Field
        label="Trino 路由组"
        required
        hint={trinoOpts.length ? '至少选一个' : '还没有 Trino Engine，先到“资源池管理”添加'}
        error={errors.trinoGroups}
        name="trinoGroups"
      >
        {trinoOpts.length ? (
          <CheckboxGroup
            options={trinoOpts}
            values={trinoGroups}
            onChange={(next) => {
              setTrinoGroups(next);
              clearErr('trinoGroups');
            }}
          />
        ) : (
          <TagInput
            values={trinoGroups}
            onChange={(next) => {
              setTrinoGroups(next);
              clearErr('trinoGroups');
            }}
            placeholder="路由组名，回车添加"
          />
        )}
      </Field>

      <Field
        label="Spark Engine"
        hint={sparkOpts.length ? undefined : '还没有 Spark Engine，要用时先到“资源池管理”新建'}
        error={errors.sparkPools}
        name="sparkPools"
      >
        {sparkOpts.length ? (
          <CheckboxGroup options={sparkOpts} values={sparkPools} onChange={setSparkPools} />
        ) : (
          <TagInput values={sparkPools} onChange={setSparkPools} placeholder="Spark Engine 名称，回车添加" />
        )}
      </Field>

      <FormSection title="管理员" tipKey="tenantAdmins" />
      {t?.builtIn ? (
        <p className="field-hint">公共租户仅平台管理员可见与管理，不指派租户管理员。</p>
      ) : (
        <Field error={errors.admins} name="admins">
          <TagInput
            values={admins}
            onChange={setAdmins}
            placeholder="人的账号，回车添加"
            ariaLabel="管理员账号"
            validate={(s) =>
              NO_SPACE_RE.test(s) && !s.toLowerCase().startsWith('svc_')
                ? null
                : '要填人的账号（不带空格，不能是服务账号）。'
            }
            onError={(err) => setErrors((prev) => ({ ...prev, admins: err }))}
          />
        </Field>
      )}

      {isNew ? (
        <details className="more">
          <summary>默认资源组</summary>
          <p className="more-hint">{helpText('defaultGroup')}</p>
          <Field label="名称" htmlFor={defGroupNameId} error={errors.defaultGroupName} name="defaultGroupName">
            <input
              id={defGroupNameId}
              type="text"
              className="input"
              maxLength={64}
              placeholder="留空时叫 rg_<租户编号>"
              autoComplete="off"
              aria-invalid={errors.defaultGroupName ? 'true' : undefined}
              value={defaultGroupName}
              onChange={(e) => {
                setDefaultGroupName(e.target.value);
                clearErr('defaultGroupName');
              }}
            />
          </Field>
          <div className="form-row">
            <Field label="全组并发" htmlFor={defGroupConcId} error={errors.defaultGroupConcurrency} name="defaultGroupConcurrency">
              <NumberInput
                id={defGroupConcId}
                value={defaultGroupConcurrency}
                onChange={(raw) => {
                  setDefaultGroupConcurrency(raw);
                  clearErr('defaultGroupConcurrency');
                }}
                suffix="个"
              />
            </Field>
            <Field label="每个账号" htmlFor={defGroupPerAcctId} error={errors.defaultGroupPerAccount} name="defaultGroupPerAccount">
              <NumberInput
                id={defGroupPerAcctId}
                value={defaultGroupPerAccount}
                onChange={(raw) => {
                  setDefaultGroupPerAccount(raw);
                  clearErr('defaultGroupPerAccount');
                }}
                suffix="个"
              />
            </Field>
          </div>
        </details>
      ) : null}
    </FormSheet>
  );
};

function openCreatePanel(data: TenantsListRes, reload: () => void): void {
  openPanel({
    title: '新建租户',
    render: (sheet) => (
      <TenantFormBody mode="create" tenant={null} targets={data.targets || {}} reload={reload} sheet={sheet} />
    ),
  });
}

function openEditBasicPanel(t: TenantRecord, targets: TenantTargets, reload: () => void): void {
  const subParts = [t.id === 'public' ? null : t.id, t.defaultResourceGroup ? `默认资源组 ${t.defaultResourceGroup}` : null].filter(Boolean);
  openPanel({
    title: `编辑租户 ${t.name}`,
    subtitle: subParts.join(' · ') || null,
    render: (sheet) => (
      <TenantFormBody mode="edit" tenant={t} targets={targets} reload={reload} sheet={sheet} />
    ),
  });
}

/* ---------------- 状态 A：租户列表 ---------------- */

const TenantListView: React.FC = () => {
  const [data, setData] = useState<TenantsListRes | null>(null);
  const [overrides, setOverrides] = useState<OverrideRecord[]>([]);
  const [error, setError] = useState<unknown>(null);

  const load = useCallback(async () => {
    setError(null);
    try {
      const [ts, ovr] = await Promise.all([
        api.get('/api/v1/tenants'),
        api.get('/api/v1/quota-overrides').catch((e: unknown) => {
          if (isHandled(e)) throw e;
          return null;
        }),
      ]);
      setData((ts || {}) as TenantsListRes);
      setOverrides(((ovr && ovr.overrides) || []) as OverrideRecord[]);
    } catch (e) {
      if (!isHandled(e)) setError(e);
    }
  }, []);

  useEffect(() => {
    void load();
  }, [load]);

  const showAddBtn = Boolean(data?.canEdit);

  let body: React.ReactNode;
  if (error) {
    body = <ErrorBlock err={error} retry={() => void load()} what="租户列表" />;
  } else if (!data) {
    body = <LoadingBlock />;
  } else {
    const tenants = [...(data.tenants || [])].sort((a, b) => {
      const ab = a.builtIn ? 1 : 0;
      const bb = b.builtIn ? 1 : 0;
      if (ab !== bb) return ab - bb;
      return String(a.name).localeCompare(String(b.name), 'zh-CN');
    });
    const canEdit = Boolean(data.canEdit);
    const ovMap = new Map<string, number>();
    for (const o of overrides) {
      if (o.active === false || !o.tenant) continue;
      ovMap.set(o.tenant, (ovMap.get(o.tenant) || 0) + 1);
    }
    const missing = tenants.filter((t) => !t.defaultResourceGroup);

    const columns: Column<TenantRecord>[] = [
      {
        label: '租户 / 编号',
        render: (t) => (
          <NameCell
            name={t.name}
            onOpen={() => go('tenants', { id: t.id })}
            ariaLabel={`打开租户 ${t.name} 工作台`}
            sub={t.id === 'public' ? null : t.id}
            tags={[
              t.builtIn ? <Tag key="builtin">内置</Tag> : null,
              t.builtIn && String(t.vipTier || 'NONE').toUpperCase() === 'NONE' ? null : (
                <VipPill key="vip" tier={t.vipTier} />
              ),
            ]}
          />
        ),
      },
      {
        label: '配额',
        tip: 'quota',
        className: 'nowrap',
        render: (t) => <Lines items={[`Trino ${fmtQuota(t.trinoQuota)}`, `Spark ${fmtQuota(t.sparkQuota)}`]} />,
      },
      {
        label: '隔离状态',
        priority: 2,
        render: (t) => renderIsolationPills(t, tenants),
      },
      {
        label: '可用资源池',
        tip: 'allowList',
        priority: 3,
        className: 'nowrap',
        render: (t) => (
          <Lines
            items={[
              (t.trinoGroups || []).length ? (
                `Trino ${joinList(t.trinoGroups)}`
              ) : (
                <Status kind="error">无路由组</Status>
              ),
              (t.sparkPools || []).length ? (
                `Spark ${joinList(t.sparkPools)}`
              ) : (
                <span className="muted">无 Spark Engine</span>
              ),
            ]}
          />
        ),
      },
      {
        label: '默认组 / 提额',
        render: (t) => (
          <Lines
            items={[
              t.defaultResourceGroup ? (
                <span className="mono rg-name-nowrap" title={t.defaultResourceGroup}>{t.defaultResourceGroup}</span>
              ) : (
                <Status kind="error">未配置</Status>
              ),
              (ovMap.get(t.id) || 0) > 0 ? (
                <Pill kind="info">{`提额 ${ovMap.get(t.id)} 条`}</Pill>
              ) : (
                <span className="muted">{`${fmtNum((t.resourceGroups || []).length)} 个资源组`}</span>
              ),
            ]}
          />
        ),
      },
      {
        label: '成员 / 账号',
        priority: 3,
        className: 'nowrap',
        render: (t) =>
          t.builtIn && !(t.members || []).length ? (
            <Lines
              items={[
                <span key="pub" className="muted">
                  未归属人员默认进入
                </span>,
                `服务账号 ${fmtNum(t.serviceAccounts)} 个`,
              ]}
            />
          ) : (
            <Lines
              items={[
                `${countOf(t.members, 'DEPT')} 部门 · ${countOf(t.members, 'PERSON')} 人`,
                `服务账号 ${fmtNum(t.serviceAccounts)} 个`,
              ]}
            />
          ),
      },
    ];

    body = (
      <>
        <Attention
          items={missing.map((t) => ({
            level: 'error' as const,
            text: `${t.name}没有默认资源组，它的查询会被拒绝`,
            action: { label: '进入工作台', onClick: () => go('tenants', { id: t.id }) },
          }))}
        />
        <DataTable
          caption="租户列表"
          rows={tenants}
          rowKey={(t) => t.id}
          empty={<EmptyContent message={canEdit ? '还没有租户。' : '你还不是任何租户的管理员。'} />}
          columns={columns}
          actions={(t) => (
            <RowActions>
              <Btn kind="text" ariaLabel={`管理租户 ${t.name}`} onClick={() => go('tenants', { id: t.id })}>
                管理
              </Btn>
              {t.defaultResourceGroup ? (
                <Btn
                  kind="text"
                  onClick={() => {
                    setTenantFilter(t.id);
                    go('usage', { rg: t.defaultResourceGroup });
                  }}
                >
                  用量
                </Btn>
              ) : null}
              {canEdit ? (
                <MoreMenu
                  ariaLabel={`租户 ${t.name} 的更多操作`}
                  items={[
                    { label: '编辑租户配置', onClick: () => openEditBasicPanel(t, data.targets || {}, () => void load()) },
                    {
                      label: '删除租户',
                      danger: true,
                      onClick: () => void removeTenant(t, () => void load()),
                      disabled: cannotDelete(t),
                    },
                  ]}
                />
              ) : null}
            </RowActions>
          )}
        />
      </>
    );
  }

  return (
    <PageLayout
      title="租户管理"
      crumbs={crumbsFor('tenants')}
      actions={
        showAddBtn && data ? (
          <Btn kind="primary" onClick={() => openCreatePanel(data, () => void load())}>
            新建租户
          </Btn>
        ) : undefined
      }
    >
      {body}
    </PageLayout>
  );
};

/* ---------------- 状态 B：一站式租户详情工作台 ---------------- */

interface WorkbenchData {
  t: TenantRecord;
  allTenants: TenantRecord[];
  canEdit: boolean;
  targets: TenantTargets;
  groups: ResourceGroupRecord[];
  overrides: OverrideRecord[];
  adapterGroups: AdapterGroupRecord[];
  serviceAccounts: ServiceAccountRecord[];
  rules: unknown[];
}

const resolveWorkbenchTab = (raw: string | null): string =>
  raw && ['quota', 'isolation', 'members'].includes(raw) ? raw : 'quota';

const TenantWorkbenchView: React.FC<{ id: string }> = ({ id }) => {
  const params = useAppStore((s) => s.params);
  const resolvedTab = resolveWorkbenchTab(params.get('tab'));

  const [activeTab, setActiveTab] = useState(resolvedTab);
  const [showExpiredOv, setShowExpiredOv] = useState(false);

  useEffect(() => {
    setActiveTab(resolvedTab);
  }, [resolvedTab]);
  const [wb, setWb] = useState<WorkbenchData | null>(null);
  const [error, setError] = useState<unknown>(null);

  const [memberKind, setMemberKind] = useState('DEPT');
  const [memberVal, setMemberVal] = useState('');
  const [addingMember, setAddingMember] = useState(false);
  const memberInputRef = useRef<HTMLInputElement>(null);

  const loadAll = useCallback(
    async (expiredOverride?: boolean) => {
      const includeExp = expiredOverride !== undefined ? expiredOverride : showExpiredOv;
      setError(null);
      try {
        const [t, listRes, rgRes, ovRes, agRes, saRes, rulesRes] = await Promise.all([
          api.get(`/api/v1/tenants/${enc(id)}`),
          api.get('/api/v1/tenants'),
          api.get(`/api/v1/resource-groups${query({ tenant: id })}`),
          api.get(`/api/v1/quota-overrides${query({ tenant: id, includeExpired: includeExp ? 'true' : 'false' })}`),
          api.get('/api/v1/adapter-groups').catch(() => ({ adapterGroups: [] })),
          api.get(`/api/v1/service-accounts${query({ tenant: id })}`).catch(() => ({ serviceAccounts: [] })),
          api.get(`/api/v1/rules${query({ tenant: id })}`).catch(() => ({ rules: [] })),
        ]);
        const groups = (((rgRes && rgRes.resourceGroups) || []) as ResourceGroupRecord[]).filter((g) => g.tenant === id);
        const overrides = (((ovRes && ovRes.overrides) || []) as OverrideRecord[]).filter((o) => o.tenant === id);
        setWb({
          t: t as TenantRecord,
          allTenants: ((listRes && listRes.tenants) || []) as TenantRecord[],
          canEdit: Boolean(listRes && listRes.canEdit),
          targets: ((listRes && listRes.targets) || {}) as TenantTargets,
          groups,
          overrides,
          adapterGroups: ((agRes && agRes.adapterGroups) || []) as AdapterGroupRecord[],
          serviceAccounts: ((saRes && saRes.serviceAccounts) || []) as ServiceAccountRecord[],
          rules: (rulesRes && rulesRes.rules) || [],
        });
      } catch (e) {
        if (!isHandled(e)) setError(e);
      }
    },
    [id, showExpiredOv],
  );

  useEffect(() => {
    void loadAll();
  }, [loadAll]);

  const handleTabSelect = (tabId: string) => {
    setActiveTab(tabId);
    replaceParams({ id, tab: tabId === 'quota' ? null : tabId });
  };

  if (error) {
    return (
      <div className="page">
        <div className="page-head">
          <div className="page-head-text">
            <div className="page-crumbs" aria-label="当前位置">
              <span className="page-crumb">计算与资源</span>
              <span className="page-crumb-sep" aria-hidden="true">›</span>
              <a className="page-crumb page-crumb-link" href="#/tenants">租户管理</a>
              <span className="page-crumb-sep" aria-hidden="true">›</span>
              <span className="page-crumb">{id}</span>
            </div>
            <div className="page-title-row workbench-title-row">
              <Btn kind="secondary" className="btn-sm" onClick={() => go('tenants')}>
                ← 返回
              </Btn>
              <h1 className="page-title" tabIndex={-1}>
                {id}
              </h1>
            </div>
          </div>
        </div>
        <div className="page-body">
          <ErrorBlock err={error} retry={() => void loadAll()} what={`租户 ${id} 工作台`} />
        </div>
      </div>
    );
  }

  if (!wb) {
    return (
      <div className="page">
        <div className="page-head">
          <div className="page-head-text">
            <div className="page-crumbs" aria-label="当前位置">
              <span className="page-crumb">计算与资源</span>
              <span className="page-crumb-sep" aria-hidden="true">›</span>
              <a className="page-crumb page-crumb-link" href="#/tenants">租户管理</a>
              <span className="page-crumb-sep" aria-hidden="true">›</span>
              <span className="page-crumb">{id}</span>
            </div>
            <div className="page-title-row workbench-title-row">
              <Btn kind="secondary" className="btn-sm" onClick={() => go('tenants')}>
                ← 返回
              </Btn>
              <h1 className="page-title" tabIndex={-1}>
                {id}
              </h1>
            </div>
          </div>
        </div>
        <div className="page-body">
          <LoadingBlock />
        </div>
      </div>
    );
  }

  const { t, allTenants, canEdit, targets, groups, overrides, adapterGroups, serviceAccounts, rules } = wb;
  const defRg = groups.find((g) => g.isDefault) || null;
  const subGroups = groups.filter((g) => !g.isDefault);
  const modified = t.updatedAt ? `更新于 ${fmtDateTime(t.updatedAt)} · ${fmtOperator(t.updatedBy)}` : '未记录修改';
  const delReason = cannotDelete(t);

  const handleAddMember = async () => {
    const val = memberVal.trim();
    if (!NO_SPACE_RE.test(val)) {
      toast('请填不带空格的部门编号或账号。', { kind: 'error' });
      memberInputRef.current?.focus();
      return;
    }
    const body = { kind: memberKind, value: val };
    setAddingMember(true);
    try {
      await api.post(`/api/v1/tenants/${enc(t.id)}/members`, body);
      setMemberVal('');
      toast(effect('已添加'));
      await loadAll();
    } catch (e) {
      if (e instanceof ApiError && e.code === 'MEMBER_TAKEN') {
        const ok = await confirmAction({
          title: `把${MEMBER_LABEL[body.kind] || body.kind} ${body.value} 移到 ${t.name}？`,
          message: e.message,
          confirmText: '移过来',
          danger: false,
        });
        if (ok) {
          await api.put(`/api/v1/tenants/${enc(t.id)}/members`, body);
          setMemberVal('');
          toast(effect('已移过来'));
          await loadAll();
        }
      } else {
        reportError(e);
      }
    } finally {
      setAddingMember(false);
    }
  };

  const handleRemoveMember = async (m: TenantMember) => {
    const ok = await confirmAction({
      title: `移除${MEMBER_LABEL[m.kind] || m.kind} ${m.value}？`,
      message:
        m.kind === 'DEPT'
          ? '该部门成员将改按上级部门找租户，找不到归入公共租户。'
          : '该人员将改按所属部门找租户，找不到归入公共租户。',
      confirmText: '移除',
    });
    if (!ok) return;
    try {
      await api.del(`/api/v1/tenants/${enc(t.id)}/members${query({ kind: m.kind, value: m.value })}`);
      toast(effect('已移除'));
      await loadAll();
    } catch (e) {
      reportError(e);
    }
  };

  const ownedAdapters = adapterGroups.length
    ? adapterGroups.filter((a) => a.ownerTenant === id)
    : (t.dedicatedAdapters || []);
  const dedicatedDbProxies = ownedAdapters.filter((a) => String(a.kind || 'DB').toUpperCase() === 'DB');
  const dedicatedSparkProxies = ownedAdapters.filter((a) => String(a.kind || '').toUpperCase() === 'SPARK');
  const isoRows = computeIsolationRows(t, {
    adapters: adapterGroups,
    allTenants,
  });
  const servingIsoRows = computeServingIsolationRows(t, {
    adapters: adapterGroups,
    allTenants,
  });
  const servingDedicatedCount = servingIsoRows.filter((r) => r.status !== 'shared').length;

  return (
    <div className="page">
      <div className="page-head">
        <div className="page-head-text">
          <div className="page-crumbs" aria-label="当前位置">
            <span className="page-crumb">计算与资源</span>
            <span className="page-crumb-sep" aria-hidden="true">›</span>
            <a className="page-crumb page-crumb-link" href="#/tenants">
              租户管理
            </a>
            <span className="page-crumb-sep" aria-hidden="true">›</span>
            <span className="page-crumb">{t.name || t.id}</span>
          </div>
          <div className="page-title-row workbench-title-row">
            <Btn kind="secondary" className="btn-sm" onClick={() => go('tenants')}>
              ← 返回
            </Btn>
            <h1 className="page-title" tabIndex={-1}>
              {t.name}
            </h1>
            {t.id === 'public' ? null : <span className="mono muted">{t.id}</span>}
            {t.builtIn ? <Tag>内置</Tag> : null}
            <VipPill tier={t.vipTier} />
            <span className="sub">{modified}</span>
          </div>
        </div>
        <div className="page-actions">
          {defRg ? (
            <Btn
              onClick={() => {
                setTenantFilter(t.id);
                go('usage', { rg: defRg.name });
              }}
            >
              查看实时用量
            </Btn>
          ) : null}
          {canEdit ? (
            <Btn kind="primary" onClick={() => openEditBasicPanel(t, targets, () => void loadAll())}>
              编辑租户配置
            </Btn>
          ) : null}
          {canEdit && !t.builtIn ? (
            <Btn
              kind="danger"
              disabled={Boolean(delReason)}
              title={delReason || ''}
              onClick={() => void removeTenant(t, () => go('tenants'))}
            >
              删除租户
            </Btn>
          ) : null}
        </div>
      </div>

      <div className="page-body">
        <Tabs
          items={[
            { id: 'quota', label: '配额与提额' },
            { id: 'isolation', label: '资源与隔离' },
            { id: 'members', label: '成员与管理员' },
          ]}
          active={activeTab}
          onSelect={handleTabSelect}
          label="租户工作台分类"
        />

        <div className="tab-panel" role="tabpanel" hidden={activeTab !== 'quota'}>
          <Card
            title={`租户总配额与默认资源组 · ${t.name}`}
            tipKey="quota"
            actions={
              <>
                {canEdit ? (
                  <Btn onClick={() => openEditBasicPanel(t, targets, () => void loadAll())}>编辑配置</Btn>
                ) : null}
                {defRg && canEdit ? (
                  <Btn kind="primary" onClick={() => openResourceGroupPanel(defRg, { onSaved: () => void loadAll() })}>
                    编辑默认资源组
                  </Btn>
                ) : null}
              </>
            }
          >
            <div className="kv-two-col">
              <Kv
                pairs={[
                  ['Trino 并发总配额', <span key="tq" className="strong">{fmtQuota(t.trinoQuota)}</span>],
                  ['Spark 并发总配额', <span key="sq" className="strong">{fmtQuota(t.sparkQuota)}</span>],
                  ['VIP 等级', <VipPill key="vip" tier={t.vipTier} />],
                ]}
              />
              {defRg ? (
                <Kv
                  pairs={[
                    ['默认资源组', <span key="rg" className="mono strong">{defRg.name}</span>],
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
                      `Trino ${nul(defRg.trinoMaxRunTimeSec) ? '按平台' : fmtSec(defRg.trinoMaxRunTimeSec)} · 扫描 ${
                        nul(defRg.trinoMaxScanBytes) ? '不限' : fmtBytes(defRg.trinoMaxScanBytes)
                      } · 内存 ${nul(defRg.trinoMaxMemoryBytes) ? '不限' : fmtBytes(defRg.trinoMaxMemoryBytes)} · Spark ${
                        nul(defRg.sparkMaxRunTimeSec) ? '按平台' : fmtSec(defRg.sparkMaxRunTimeSec)
                      }`,
                    ],
                    ['目标计算引擎', `${defRg.trinoGroup || '未配置'} / ${defRg.sparkPool || '不指定'}`],
                  ]}
                />
              ) : (
                <Status kind="error">该租户缺少默认资源组</Status>
              )}
            </div>
          </Card>

          <Card
            title="临时提额"
            actions={
              <>
                <Segmented
                  label="显示哪些提额"
                  options={[
                    { value: 'active', label: '生效中' },
                    { value: 'recent', label: '含近 7 天已结束' },
                  ]}
                  value={showExpiredOv ? 'recent' : 'active'}
                  onChange={(v) => {
                    const next = v === 'recent';
                    setShowExpiredOv(next);
                    void loadAll(next);
                  }}
                />
                <Btn
                  kind="primary"
                  onClick={() =>
                    openOverridePanel({
                      tenant: id,
                      onSaved: () => void loadAll(),
                      tenants: [t],
                      groups,
                    })
                  }
                >
                  新建临时提额
                </Btn>
              </>
            }
          >
            <OverridesTable
              list={overrides}
              reload={() => void loadAll()}
              showTenant={false}
              groups={groups}
              showExpired={showExpiredOv}
            />
          </Card>

          <details className="adv-details">
            <summary>{`高级设置：自定义资源组与分组规则（自定义资源组 ${subGroups.length} 个 · 规则 ${rules.length} 条）`}</summary>
            <div className="adv-body stack">
              <div className="toolbar">
                <div className="toolbar-start">
                  <Btn
                    kind="secondary"
                    className="btn-sm"
                    onClick={() => openResourceGroupPanel(null, { onSaved: () => void loadAll(), presetTenant: id })}
                  >
                    新建自定义资源组
                  </Btn>
                  <Btn
                    kind="text"
                    className="btn-sm"
                    onClick={() => {
                      setTenantFilter(id);
                      go('trino-routing');
                    }}
                  >
                    管理分组规则（路由与分组页）
                  </Btn>
                </div>
              </div>
              <DataTable
                caption="自定义资源组"
                rows={subGroups}
                rowKey={(g) => g.name}
                empty={<EmptyContent message="暂无自定义资源组。" />}
                columns={[
                  {
                    label: '资源组',
                    render: (g) => (
                      <NameCell name={g.name} onOpen={() => openResourceGroupPanel(g, { onSaved: () => void loadAll() })} />
                    ),
                  },
                  {
                    label: '并发上限',
                    tip: 'concurrency',
                    render: (g) => <EngineConcStack rg={g} />,
                  },
                  { label: 'Trino 路由组', render: (g) => g.trinoGroup || '—' },
                  { label: 'Spark Engine', render: (g) => g.sparkPool || '—' },
                ]}
                actions={(g) => (
                  <Btn kind="text" onClick={() => openResourceGroupPanel(g, { onSaved: () => void loadAll() })}>
                    编辑
                  </Btn>
                )}
              />
            </div>
          </details>
        </div>

        <div className="tab-panel" role="tabpanel" hidden={activeTab !== 'isolation'}>
          <Card
            title="资源隔离状态"
            flush
            actions={
              canEdit ? (
                <Btn kind="primary" onClick={() => openEditBasicPanel(t, targets, () => void loadAll())}>
                  编辑配置
                </Btn>
              ) : undefined
            }
          >
            <DataTable
              caption="资源隔离状态"
              rows={isoRows}
              rowKey={(r) => r.key}
              columns={[
                { label: '资源维度', render: (r) => <span className="strong">{r.label}</span> },
                { label: '隔离状态', render: (r) => <Pill kind={r.pillKind}>{r.statusLabel}</Pill> },
                { label: '目标资源与交付状态', render: (r) => <span className="break">{r.targetText}</span> },
              ]}
              actions={
                canEdit && !t.builtIn
                  ? (r) => {
                      if (r.kind !== 'gateway' || !r.entry) return null;
                      const gwMode = r.entry;
                      if (r.gateway) {
                        const existingGw = r.gateway;
                        return (
                          <RowActions>
                            <Btn
                              kind="text"
                              onClick={() => openDedicatedGatewayModal(t, gwMode, existingGw, () => void loadAll())}
                            >
                              编辑入口
                            </Btn>
                            <Btn
                              kind="text-danger"
                              onClick={() => void unbindDedicatedGateway(t.id, t.name, gwMode, () => void loadAll())}
                            >
                              解除绑定
                            </Btn>
                          </RowActions>
                        );
                      }
                      return (
                        <Btn
                          kind="text"
                          onClick={() => openDedicatedGatewayModal(t, gwMode, null, () => void loadAll())}
                        >
                          登记独占入口
                        </Btn>
                      );
                    }
                  : undefined
              }
            />
          </Card>

          <details className="adv-details" open={servingDedicatedCount > 0}>
            <summary>
              {`高级选项：独立在线入口隔离（可选${servingDedicatedCount ? ` · ${servingDedicatedCount} 项独占` : ''}）`}
            </summary>
            <div className="adv-body">
              <DataTable
                caption="独立在线入口隔离状态"
                rows={servingIsoRows}
                rowKey={(r) => r.key}
                columns={[
                  { label: '资源维度', render: (r) => <span className="strong">{r.label}</span> },
                  { label: '隔离状态', render: (r) => <Pill kind={r.pillKind}>{r.statusLabel}</Pill> },
                  { label: '目标资源与交付状态', render: (r) => <span className="break">{r.targetText}</span> },
                ]}
                actions={
                  canEdit && !t.builtIn
                    ? (r) => {
                        if (r.kind !== 'gateway' || !r.entry) return null;
                        const gwMode = r.entry;
                        if (r.gateway) {
                          const existingGw = r.gateway;
                          return (
                            <RowActions>
                              <Btn
                                kind="text"
                                onClick={() => openDedicatedGatewayModal(t, gwMode, existingGw, () => void loadAll())}
                              >
                                编辑入口
                              </Btn>
                              <Btn
                                kind="text-danger"
                                onClick={() => void unbindDedicatedGateway(t.id, t.name, gwMode, () => void loadAll())}
                              >
                                解除绑定
                              </Btn>
                            </RowActions>
                          );
                        }
                        return (
                          <Btn
                            kind="text"
                            onClick={() => openDedicatedGatewayModal(t, gwMode, null, () => void loadAll())}
                          >
                            登记独占入口
                          </Btn>
                        );
                      }
                    : undefined
                }
              />
            </div>
          </details>

          <Card title="允许清单与独占 Proxy" tipKey="allowList">
            <Facts
              pairs={[
                [
                  '允许 Trino 路由组',
                  (t.trinoGroups || []).length ? (
                    <div className="pill-row">
                      {(t.trinoGroups || []).map((g) => (
                        <Pill key={g} kind="info">
                          {g}
                        </Pill>
                      ))}
                    </div>
                  ) : (
                    <Status kind="error">未配置</Status>
                  ),
                ],
                [
                  '允许 Spark Engine',
                  (t.sparkPools || []).length ? (
                    <div className="pill-row">
                      {(t.sparkPools || []).map((p) => (
                        <Pill key={p} kind="ok">
                          {p}
                        </Pill>
                      ))}
                    </div>
                  ) : (
                    <span className="muted">未配置</span>
                  ),
                ],
                [
                  '绑定独占 DB Proxy',
                  dedicatedDbProxies.length ? (
                    <div className="pill-row">
                      {dedicatedDbProxies.map((a) => (
                        <Pill key={a.name} kind="ded">
                          {String(a.entry || '').toLowerCase() === 'serving'
                            ? `${a.name}（${label(ENTRY_LABEL, a.entry)}）`
                            : a.name}
                        </Pill>
                      ))}
                    </div>
                  ) : (
                    <span className="muted">无</span>
                  ),
                ],
                [
                  '绑定独占 Spark Proxy',
                  dedicatedSparkProxies.length ? (
                    <div className="pill-row">
                      {dedicatedSparkProxies.map((a) => (
                        <Pill key={a.name} kind="ded">
                          {a.sparkPool ? `${a.name}（${a.sparkPool}）` : a.name}
                        </Pill>
                      ))}
                    </div>
                  ) : (
                    <span className="muted">无</span>
                  ),
                ],
              ]}
            />
          </Card>
        </div>

        <div className="tab-panel" role="tabpanel" hidden={activeTab !== 'members'}>
          <Card
            title="租户管理员"
            tipKey="tenantAdmins"
            actions={
              canEdit && !t.builtIn ? (
                <Btn onClick={() => openEditBasicPanel(t, targets, () => void loadAll())}>编辑配置</Btn>
              ) : undefined
            }
          >
            {t.builtIn ? (
              <p className="muted">公共租户仅由平台管理员管理，不指派租户管理员。</p>
            ) : (t.admins || []).length ? (
              <div className="pill-row">
                {(t.admins || []).map((a) => (
                  <Pill key={a} kind="info">
                    {a}
                  </Pill>
                ))}
              </div>
            ) : (
              <p className="muted">尚未指派租户管理员。</p>
            )}
          </Card>

          <Card title="部门与人员归属" tipKey="members">
            {canEdit ? (
              <>
                <div className="inline-add">
                  <select
                    className="input"
                    aria-label="归属类型"
                    style={{ maxWidth: '96px' }}
                    value={memberKind}
                    onChange={(e) => setMemberKind(e.target.value)}
                  >
                    <option value="DEPT">部门</option>
                    <option value="PERSON">个人</option>
                  </select>
                  <input
                    ref={memberInputRef}
                    type="text"
                    className="input"
                    maxLength={128}
                    placeholder="部门编号（如 D_TERM_FLAGSHIP）或账号"
                    aria-label="部门编号或账号"
                    autoComplete="off"
                    value={memberVal}
                    onChange={(e) => setMemberVal(e.target.value)}
                    onKeyDown={(e) => {
                      if (e.key === 'Enter') {
                        e.preventDefault();
                        void handleAddMember();
                      }
                    }}
                  />
                  <Btn kind="primary" disabled={addingMember} onClick={() => void handleAddMember()}>
                    添加归属
                  </Btn>
                </div>
                <p className="field-hint">按部门绑定时自动覆盖其所有下级部门。</p>
              </>
            ) : null}
            <DataTable
              caption="部门与人员归属"
              rows={t.members || []}
              rowKey={(m) => `${m.kind}:${m.value}`}
              empty={
                <EmptyContent
                  message={
                    t.builtIn
                      ? '未指定成员；所有未归属部门与人员的个人账号自动进入公共租户。'
                      : '还没有部门或人归属这个租户。'
                  }
                />
              }
              columns={[
                { label: '类型', render: (m) => <Pill kind="muted">{MEMBER_LABEL[m.kind] || m.kind}</Pill> },
                { label: '部门编号或账号', render: (m) => <span className="mono strong">{m.value}</span> },
              ]}
              actions={
                canEdit
                  ? (m) => (
                      <Btn kind="text-danger" onClick={() => void handleRemoveMember(m)}>
                        移除
                      </Btn>
                    )
                  : undefined
              }
            />
          </Card>

          <Card
            title="本租户服务账号"
            flush
            actions={
              <Btn
                kind="text"
                onClick={() => {
                  setTenantFilter(id);
                  go('accounts');
                }}
              >
                前往账号管理
              </Btn>
            }
          >
            <DataTable
              caption="租户服务账号"
              rows={serviceAccounts}
              rowKey={(sa) => sa.account}
              empty={<EmptyContent message="该租户下暂无服务账号。" />}
              columns={[
                { label: '账号', render: (sa) => <span className="mono strong">{sa.account}</span> },
                { label: '负载类型', render: (sa) => <Pill kind="info">{label(WORKLOAD_LABEL, sa.workload)}</Pill> },
                {
                  label: '状态',
                  render: (sa) => (
                    <Status kind={sa.status === 'ACTIVE' ? 'ok' : 'off'}>{label(STATUS_LABEL, sa.status)}</Status>
                  ),
                },
              ]}
            />
          </Card>
        </div>
      </div>
    </div>
  );
};

const TenantsPage: React.FC = () => {
  const params = useAppStore((s) => s.params);
  const paramId = params.get('id');
  const [selId, setSelId] = useState<string | null>(paramId);

  useEffect(() => {
    setSelId(paramId);
  }, [paramId]);

  if (selId) return <TenantWorkbenchView key={selId} id={selId} />;
  return <TenantListView />;
};

export default TenantsPage;
