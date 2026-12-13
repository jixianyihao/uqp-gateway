import React, { useCallback, useEffect, useId, useState } from 'react';
import { api, ApiError } from '../api/client';
import { Field, FormSheet, NumberInput, parseNumText, validateNum } from '../components/FormFields';
import {
  Btn,
  Card,
  ErrorBlock,
  Facts,
  Kv,
  LoadingBlock,
  Notice,
  PageLayout,
  Pill,
  Status,
  VipPill,
  type PillKind,
  type StatusKind,
} from '../components/Primitives';
import { fmtDateTime, fmtNum, fmtOperator, joinList, WORKLOAD_LABEL } from '../lib/format';
import { crumbsFor } from '../lib/nav';
import { effect, openPanel, tenantName, useAppStore, type SheetContext } from '../store/appStore';
import RulesPage from './RulesPage';

const MODE_OPTIONS = [
  { value: 'OFF', label: '关闭（仅静态分组规则）' },
  { value: 'SHADOW', label: '影子对比（旁路验证动态路由，不影响实际流量）' },
  { value: 'CANARY', label: '灰度切流（按比例启用动态路由）' },
  { value: 'ACTIVE', label: '全量启用（全部流量走动态路由）' },
];

const MODE_PILL: Record<string, [string, PillKind]> = {
  OFF: ['静态路由', 'muted'],
  SHADOW: ['影子对比', 'info'],
  CANARY: ['灰度切流', 'warn'],
  ACTIVE: ['全量生效', 'ok'],
};

const CHECK_META: Record<string, [StatusKind, string]> = {
  APPLIED: ['ok', '校验通过 · 已切换路由组'],
  NO_CHANGE: ['ok', '与静态分组结果一致'],
  SKIPPED: ['off', '未配置动态路由地址'],
  REJECTED_NOT_ALLOWED: ['warn', '安全校验拦截 · 超出租户允许清单，已回退静态分组'],
  REJECTED_FORBIDDEN_TAG: ['error', '安全校验拦截 · 禁止修改系统保留标签，已回退静态分组'],
  FALLBACK_ERROR: ['warn', '调用异常或超时 · 已安全回退静态分组'],
};

const STATIC_REASON_LABEL: Record<string, string> = {
  RULE: '命中分组规则',
  DEFAULT: '默认资源组',
  NONE: '未命中',
};

const WORKLOAD_CHOICES = [
  { value: '', label: '按账号自动判断' },
  { value: 'ADHOC', label: WORKLOAD_LABEL.ADHOC },
  { value: 'ETL', label: WORKLOAD_LABEL.ETL },
  { value: 'AGENT', label: WORKLOAD_LABEL.AGENT },
];

interface RoutingPolicy {
  mode?: string;
  canaryPercent?: number;
  externalUrl?: string;
  timeoutMs?: number;
  availableGroups?: string[];
  updatedAt?: string;
  updatedBy?: string;
  canEdit?: boolean;
}

interface DryRunResult {
  account?: string;
  tenant?: string;
  vipTier?: string;
  allowedTrinoGroups?: string[];
  warnings?: string[];
  staticResult?: {
    resourceGroup?: string;
    trinoGroup?: string;
    reason?: string;
  };
  externalResult?: {
    guardrailStatus?: string;
    url?: string;
    rawRoutingGroup?: string;
    effectiveRoutingGroup?: string;
    latencyMs?: number;
    guardrailReason?: string;
  };
}

const isHandled = (e: unknown): boolean => Boolean(e && typeof e === 'object' && 'handled' in e && (e as ApiError).handled);

const PolicyFormBody: React.FC<{
  current: RoutingPolicy;
  reload: () => void;
  sheet: SheetContext;
}> = ({ current, reload, sheet }) => {
  const modeId = useId();
  const canaryId = useId();
  const urlId = useId();
  const timeoutId = useId();

  const [mode, setMode] = useState(current.mode || 'OFF');
  const [canaryText, setCanaryText] = useState(String(current.canaryPercent ?? 0));
  const [externalUrl, setExternalUrl] = useState(current.externalUrl || '');
  const [timeoutText, setTimeoutText] = useState(String(current.timeoutMs ?? 150));
  const [errors, setErrors] = useState<Record<string, string | null>>({});

  const clearErr = (k: string) => {
    if (errors[k]) setErrors((prev) => ({ ...prev, [k]: null }));
  };

  const validate = () => {
    const next: Record<string, string | null> = {};
    if (!mode) next.mode = '请填写这一项。';
    if (mode === 'CANARY') {
      const cp = parseNumText(canaryText, true);
      const cpErr = validateNum(cp, { integer: true, min: 0, max: 100, required: true });
      if (cpErr) next.canaryPercent = cpErr;
    }
    const tm = parseNumText(timeoutText, true);
    const tmErr = validateNum(tm, { integer: true, min: 10, max: 10000, required: true });
    if (tmErr) next.timeoutMs = tmErr;
    setErrors(next);
    return { fieldErrors: next };
  };

  const handleSubmit = async () => {
    const parsedCanary = parseNumText(canaryText, true);
    const canaryPercent =
      mode === 'CANARY'
        ? (parsedCanary ?? 0)
        : parsedCanary !== null && !Number.isNaN(parsedCanary)
          ? parsedCanary
          : (current.canaryPercent ?? 0);
    const timeoutMs = parseNumText(timeoutText, true) ?? 150;
    await api.put('/api/v1/trino-routing', {
      mode,
      canaryPercent,
      externalUrl: externalUrl.trim(),
      timeoutMs,
    });
    reload();
  };

  const renderedErrorFields = new Set([
    'mode',
    'externalUrl',
    'timeoutMs',
    ...(mode === 'CANARY' ? ['canaryPercent'] : []),
  ]);

  return (
    <FormSheet
      sheet={sheet}
      doneText={effect('路由策略已保存')}
      onValidate={validate}
      onApiFieldError={(f, msg) => {
        if (!renderedErrorFields.has(f)) return false;
        setErrors((prev) => ({ ...prev, [f]: msg }));
        return true;
      }}
      onSubmit={handleSubmit}
    >
      <Field label="策略模式" htmlFor={modeId} required error={errors.mode} name="mode">
        <select
          id={modeId}
          className="input"
          value={mode}
          onChange={(e) => {
            setMode(e.target.value);
            clearErr('mode');
            clearErr('canaryPercent');
          }}
        >
          {MODE_OPTIONS.map((o) => (
            <option key={o.value} value={o.value}>
              {o.label}
            </option>
          ))}
        </select>
      </Field>

      {mode === 'CANARY' ? (
        <Field
          label="灰度比例"
          htmlFor={canaryId}
          required
          hint="仅灰度切流模式生效"
          error={errors.canaryPercent}
          name="canaryPercent"
        >
          <NumberInput
            id={canaryId}
            value={canaryText}
            onChange={(raw) => {
              setCanaryText(raw);
              clearErr('canaryPercent');
            }}
            placeholder=""
            suffix="%"
          />
        </Field>
      ) : null}

      <Field label="动态路由地址（可选）" htmlFor={urlId} error={errors.externalUrl} name="externalUrl">
        <input
          id={urlId}
          type="text"
          className="input input-wide"
          maxLength={512}
          placeholder="http://uqp-router.uqp.svc.cluster.local:8080/route"
          autoComplete="off"
          value={externalUrl}
          onChange={(e) => {
            setExternalUrl(e.target.value);
            clearErr('externalUrl');
          }}
        />
      </Field>

      <Field
        label="超时时间"
        htmlFor={timeoutId}
        required
        hint="超时后自动回退静态分组"
        error={errors.timeoutMs}
        name="timeoutMs"
      >
        <NumberInput
          id={timeoutId}
          value={timeoutText}
          onChange={(raw) => {
            setTimeoutText(raw);
            clearErr('timeoutMs');
          }}
          placeholder=""
          suffix="ms"
        />
      </Field>
    </FormSheet>
  );
};

function openPolicyPanel(current: RoutingPolicy, reload: () => void): void {
  openPanel({
    title: '配置 Trino 路由策略',
    render: (sheet) => <PolicyFormBody current={current} reload={reload} sheet={sheet} />,
  });
}

const DryRunResultView: React.FC<{ result: DryRunResult }> = ({ result: r }) => {
  const st = r.staticResult || {};
  const ext = r.externalResult || {};
  const [gKind, gText]: [StatusKind, string] =
    (ext.guardrailStatus && CHECK_META[ext.guardrailStatus]) || ['off', ext.guardrailStatus || '—'];
  const warnings = Array.isArray(r.warnings) ? r.warnings.filter(Boolean) : [];

  const grid = (
    <div className="compare-grid">
      <div className="compare-card">
        <h3>静态分组结果</h3>
        <Kv
          compact
          pairs={[
            ['账号 / 租户', `${r.account || '—'} · ${tenantName(r.tenant)}`],
            ['保障等级', <VipPill key="vip" tier={r.vipTier} />],
            ['允许路由组', joinList(r.allowedTrinoGroups, '无')],
            ['命中资源组', st.resourceGroup || '—'],
            [
              '静态路由组',
              st.trinoGroup ? (
                <span className="strong">{st.trinoGroup}</span>
              ) : (
                <Status kind="error">未匹配</Status>
              ),
            ],
            ['匹配方式', (st.reason && STATIC_REASON_LABEL[st.reason]) || st.reason || '—'],
          ]}
        />
      </div>
      <div className="compare-card">
        <h3>动态路由试算结果</h3>
        <Kv
          compact
          pairs={[
            ['校验结论', <Status key="st" kind={gKind}>{gText}</Status>],
            ['动态路由地址', ext.url ? <span className="mono break">{ext.url}</span> : '未配置'],
            ['动态候选组', ext.rawRoutingGroup || '—'],
            [
              '最终生效路由组',
              ext.effectiveRoutingGroup ? <span className="strong">{ext.effectiveRoutingGroup}</span> : '—',
            ],
            ['调用耗时', ext.latencyMs !== undefined ? `${fmtNum(ext.latencyMs)} ms` : '—'],
            ['说明', ext.guardrailReason || '—'],
          ]}
        />
      </div>
    </div>
  );

  if (!warnings.length) return grid;
  return (
    <div className="stack">
      <Notice kind="warn">{warnings.join('；')}</Notice>
      {grid}
    </div>
  );
};

const DryRunSection: React.FC = () => {
  const platformAdmin = useAppStore((s) => s.platformAdmin);
  const accountId = useId();
  const workloadId = useId();
  const sqlId = useId();
  const extOverrideId = useId();

  const [account, setAccount] = useState('');
  const [workload, setWorkload] = useState('');
  const [sql, setSql] = useState('');
  const [externalUrlOverride, setExternalUrlOverride] = useState('');
  const [accountError, setAccountError] = useState<string | null>(null);
  const [running, setRunning] = useState(false);
  const [result, setResult] = useState<DryRunResult | null>(null);
  const [error, setError] = useState<unknown>(null);

  const onSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    const acc = account.trim();
    if (!acc) {
      setAccountError('请填写这一项。');
      return;
    }
    setAccountError(null);
    setRunning(true);
    setError(null);
    setResult(null);
    try {
      const payload: Record<string, string> = { account: acc, sql: sql.trim() };
      if (workload) payload.workload = workload;
      if (externalUrlOverride.trim()) payload.externalUrlOverride = externalUrlOverride.trim();
      const r = await api.post('/api/v1/trino-routing/dry-run', payload);
      setResult(r as DryRunResult);
    } catch (err) {
      if (!isHandled(err)) setError(err);
    } finally {
      setRunning(false);
    }
  };

  return (
    <>
      <form className="form" noValidate onSubmit={(e) => void onSubmit(e)}>
        <div className="form-row">
          <Field label="测试账号" htmlFor={accountId} required error={accountError} name="account">
            <input
              id={accountId}
              type="text"
              className="input"
              maxLength={128}
              placeholder="例如 alice 或 svc_etl_orders"
              autoComplete="off"
              aria-invalid={accountError ? 'true' : undefined}
              value={account}
              onChange={(e) => {
                setAccount(e.target.value);
                if (accountError) setAccountError(null);
              }}
            />
          </Field>
          <Field label="负载类型" htmlFor={workloadId} name="workload">
            <select
              id={workloadId}
              className="input"
              value={workload}
              onChange={(e) => setWorkload(e.target.value)}
            >
              {WORKLOAD_CHOICES.map((o) => (
                <option key={o.value} value={o.value}>
                  {o.label}
                </option>
              ))}
            </select>
          </Field>
        </div>

        <Field label="测试 SQL（可选）" htmlFor={sqlId} name="sql">
          <textarea
            id={sqlId}
            className="input"
            rows={2}
            maxLength={4096}
            placeholder="SELECT count(*) FROM tpch.tiny.orders"
            value={sql}
            onChange={(e) => setSql(e.target.value)}
          />
        </Field>

        {platformAdmin ? (
          <Field
            label="临时覆盖动态路由地址（平台管理员）"
            htmlFor={extOverrideId}
            name="externalUrlOverride"
          >
            <input
              id={extOverrideId}
              type="text"
              className="input input-wide"
              maxLength={512}
              placeholder="留空使用当前已保存的动态路由地址"
              autoComplete="off"
              value={externalUrlOverride}
              onChange={(e) => setExternalUrlOverride(e.target.value)}
            />
          </Field>
        ) : null}

        <div style={{ marginTop: '8px' }}>
          <Btn type="submit" kind="primary" disabled={running}>
            {running ? '试算中…' : '开始试算'}
          </Btn>
        </div>
      </form>
      <div>
        {running ? <LoadingBlock text="正在对比静态分组与动态路由结果…" /> : null}
        {!running && error ? <ErrorBlock err={error} /> : null}
        {!running && result ? <DryRunResultView result={result} /> : null}
      </div>
    </>
  );
};

const TrinoRoutingPage: React.FC = () => {
  const [policy, setPolicy] = useState<RoutingPolicy | null>(null);
  const [policyError, setPolicyError] = useState<unknown>(null);

  const loadPolicy = useCallback(async () => {
    setPolicyError(null);
    try {
      const res = await api.get('/api/v1/trino-routing');
      setPolicy(res as RoutingPolicy);
    } catch (e) {
      if (!isHandled(e)) setPolicyError(e);
    }
  }, []);

  useEffect(() => {
    void loadPolicy();
  }, [loadPolicy]);

  const mode = policy?.mode || 'OFF';
  const [mLabel, mKind]: [string, PillKind] = MODE_PILL[mode] || [mode, 'info'];

  const showEditBtn = Boolean(policy?.canEdit);

  const policyCard = (
    <Card title="Trino 动态路由策略" actions={policy ? <Pill kind={mKind}>{mLabel}</Pill> : undefined}>
      {policyError ? (
        <ErrorBlock err={policyError} retry={() => void loadPolicy()} what="Trino 路由策略" />
      ) : !policy ? (
        <LoadingBlock />
      ) : (
        <Facts
          pairs={[
            ['路由模式', <Pill key="mode" kind={mKind}>{mLabel}</Pill>],
            mode === 'CANARY' ? ['灰度比例', `${fmtNum(policy.canaryPercent ?? 0)}%`] : null,
            [
              '动态路由地址',
              policy.externalUrl ? (
                <span className="mono break">{policy.externalUrl}</span>
              ) : (
                <span className="muted">未配置</span>
              ),
            ],
            ['调用超时', `${fmtNum(policy.timeoutMs ?? 150)} ms`],
            [
              '平台可用路由组',
              (policy.availableGroups || []).length ? (
                <div className="pill-row">
                  {(policy.availableGroups || []).map((g) => (
                    <Pill key={g} kind="info">
                      {g}
                    </Pill>
                  ))}
                </div>
              ) : (
                joinList([], '暂无')
              ),
            ],
            [
              '最后更新',
              policy.updatedAt ? `${fmtDateTime(policy.updatedAt)} · ${fmtOperator(policy.updatedBy)}` : '默认配置',
            ],
          ]}
        />
      )}
    </Card>
  );

  const dryRunCard = (
    <Card title="路由对比试算">
      <DryRunSection />
    </Card>
  );

  const rulesCard = (
    <Card
      title="分组规则（Trino / Spark / 直连 DB 通用）"
      sub="决定 Trino、Spark 与直连 DB 查询归属哪个资源组"
      tipKey="rules"
    >
      <RulesPage embedded />
    </Card>
  );

  return (
    <PageLayout
      title="路由与分组"
      desc="先按通用分组规则为查询匹配资源组（Trino / Spark / 直连 DB 通用），Trino 查询可再叠加动态路由策略与对比试算。"
      crumbs={crumbsFor('trino-routing')}
      actions={
        showEditBtn && policy ? (
          <Btn kind="primary" onClick={() => openPolicyPanel(policy, () => void loadPolicy())}>
            配置路由策略
          </Btn>
        ) : undefined
      }
    >
      {rulesCard}
      {policyCard}
      {dryRunCard}
    </PageLayout>
  );
};

export default TrinoRoutingPage;
