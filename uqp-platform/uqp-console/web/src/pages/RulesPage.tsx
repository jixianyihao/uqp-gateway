// 分组规则：按优先级排列、读得懂的条件、增删改，以及“试算”。
// 规则属于它的资源组所在的租户：网关先定租户，再只看这个租户的规则和默认资源组；优先级在租户内不重复。

import React, { useCallback, useEffect, useId, useRef, useState } from 'react';
import { ApiError, api, reportError } from '../api/client';
import { DataTable } from '../components/DataTable';
import {
  CheckboxGroup,
  Field,
  FormErrorBanner,
  FormSection,
  NumberInput,
  TagInput,
  parseNumText,
  validateNum,
  type SelectOption,
} from '../components/FormFields';
import {
  Btn,
  EmptyContent,
  ErrorBlock,
  Kv,
  LoadingBlock,
  Notice,
  PageLayout,
  RowActions,
  Status,
} from '../components/Primitives';
import { MoreMenu } from '../components/Tip';
import { WORKLOAD_LABEL, WORKLOAD_OPTIONS, fmtDateTime, joinList, label } from '../lib/format';
import { crumbsFor } from '../lib/nav';
import { enc, query } from '../lib/url';
import {
  confirmAction,
  effect,
  openPanel,
  sentence,
  showTenantColumn,
  tenantName,
  tenantQuery,
  toast,
  useAppStore,
  zoneLabel,
  type SheetContext,
} from '../store/appStore';
import { LimitsView } from './ResourceGroupsPage';

const WINDOW_RE = /^(\d{2}):(\d{2})-(\d{2}):(\d{2})$/;
const ANALYTIC_WORKLOAD_OPTIONS = WORKLOAD_OPTIONS.filter((o) => o.value !== 'SERVING');
const RULE_FORM_FIELDS = new Set([
  'priority',
  'resourceGroup',
  'accounts',
  'dataRoles',
  'depts',
  'workloads',
  'dataSources',
  'timeWindows',
]);
const PREVIEW_FIELDS = new Set(['account', 'workload', 'dataSource', 'at']);

interface RulesData {
  rules: any[];
  groups: any[];
  datasources: any[];
  accounts: string[];
}

function isHandledError(err: unknown): boolean {
  return Boolean(err && typeof err === 'object' && 'handled' in err && (err as { handled?: boolean }).handled);
}

function withCurrentOption(options: SelectOption[], current: string): SelectOption[] {
  if (!current || options.some((o) => String(o.value) === String(current))) return options;
  return [...options, { value: current, label: `${current}（当前值）` }];
}

/** “9:00~18:00” → “09:00-18:00”。 */
function normalizeWindow(s: string): string {
  return s
    .replace(/[~～–—至]/g, '-')
    .replace(/\s+/g, '')
    .replace(/(^|-)(\d):/g, (_, lead: string, digit: string) => `${lead}0${digit}:`);
}

function checkWindow(s: string): string | null {
  const m = WINDOW_RE.exec(s);
  if (!m) return '时间段写成 09:00-18:00 这样。';
  const [h1, m1, h2, m2] = m.slice(1).map(Number);
  if (h1 > 23 || h2 > 23 || m1 > 59 || m2 > 59) return '小时是 00–23，分钟是 00–59。';
  return null;
}

/** 把一条规则的条件说成一句话，例如“账号是 alice 或 bob，且负载类型是人工查询”。 */
export function rulePhrase(r: any, dsNames: Record<string, string> = {}): string {
  const or = (arr: any[], f: (x: any) => string = (x) => String(x)) => arr.map(f).join(' 或 ');
  const parts: string[] = [];
  if (r.accounts && r.accounts.length) parts.push(`账号是 ${or(r.accounts)}`);
  if (r.dataRoles && r.dataRoles.length) parts.push(`有数据角色 ${or(r.dataRoles)}`);
  if (r.depts && r.depts.length) parts.push(`属于部门 ${or(r.depts)}（含下级）`);
  if (r.workloads && r.workloads.length) {
    parts.push(`负载类型是${or(r.workloads, (w) => WORKLOAD_LABEL[w] || String(w))}`);
  }
  if (r.dataSources && r.dataSources.length) {
    parts.push(`数据源是 ${or(r.dataSources, (c) => (dsNames[c] ? `${dsNames[c]}（${c}）` : String(c)))}`);
  }
  if (r.timeWindows && r.timeWindows.length) parts.push(`时间在 ${or(r.timeWindows)} 内`);
  return parts.length ? parts.join('，且') : '所有查询';
}

function suggestPriority(rules: any[]): number {
  if (!rules.length) return 10;
  const max = Math.max(...rules.map((r) => Number(r.priority) || 0));
  return (Math.floor(max / 10) + 1) * 10;
}

function dsNameMap(datasources: any[]): Record<string, string> {
  return Object.fromEntries(datasources.map((d) => [String(d.cid), d.name]));
}

async function removeRule(r: any, data: RulesData, reload: () => void, sheet?: SheetContext): Promise<void> {
  const ok = await confirmAction({
    title: `删除优先级 ${r.priority} 的规则？`,
    message: [
      `“${rulePhrase(r, dsNameMap(data.datasources))}”的查询以后改按后面的规则或默认资源组分组。`,
      '删错了可在“审批与变更”中回滚。',
    ],
    confirmText: '删除',
  });
  if (!ok) return;
  try {
    await api.del(`/api/v1/rules/${enc(r.id)}`);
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

/* ---------------- 新建 / 编辑分组规则面板 ---------------- */

const RulePanelForm: React.FC<{
  sheet: SheetContext;
  rule: any | null;
  data: RulesData;
  reload: () => void;
}> = ({ sheet, rule, data, reload }) => {
  const isNew = !rule;
  const formId = useId();
  const priorityId = useId();
  const rgId = useId();
  const accountsId = useId();
  const rolesId = useId();
  const deptsId = useId();
  const dsTagId = useId();
  const windowsId = useId();

  const dsNames = dsNameMap(data.datasources);
  const tenantOf: Record<string, string> = Object.fromEntries(data.groups.map((g) => [g.name, g.tenant]));
  // 优先级只在同一个租户里不能重复。
  const takenIn = (tenant: string | undefined) =>
    new Set(
      data.rules
        .filter((r) => (!rule || r.id !== rule.id) && r.tenant === tenant)
        .map((r) => Number(r.priority)),
    );

  const several = new Set(data.groups.map((g) => g.tenant)).size > 1;
  const groupOptions = withCurrentOption(
    [
      { value: '', label: '请选择' },
      ...data.groups.map((g) => ({
        value: g.name,
        label: `${g.name}${g.isDefault ? '（默认）' : ''}${several ? ` · ${tenantName(g.tenant)}` : ''}`,
      })),
    ],
    rule ? rule.resourceGroup || '' : '',
  );

  const [priorityText, setPriorityText] = useState<string>(() =>
    String(rule ? rule.priority : suggestPriority(data.rules)),
  );
  const [resourceGroup, setResourceGroup] = useState<string>(rule ? rule.resourceGroup || '' : '');
  const [accounts, setAccounts] = useState<string[]>(() => (rule && rule.accounts ? [...rule.accounts] : []));
  const [dataRoles, setDataRoles] = useState<string[]>(() => (rule && rule.dataRoles ? [...rule.dataRoles] : []));
  const [depts, setDepts] = useState<string[]>(() => (rule && rule.depts ? [...rule.depts] : []));
  const [workloads, setWorkloads] = useState<string[]>(() => (rule && rule.workloads ? [...rule.workloads] : []));
  const [dataSources, setDataSources] = useState<string[]>(() =>
    rule && rule.dataSources ? rule.dataSources.map(String) : [],
  );
  const [timeWindows, setTimeWindows] = useState<string[]>(() =>
    rule && rule.timeWindows ? [...rule.timeWindows] : [],
  );

  const [errors, setErrors] = useState<Record<string, string | null>>({});
  const [banner, setBanner] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const knownDs = new Set(data.datasources.map((d) => String(d.cid)));
  const currentDs = (rule && rule.dataSources) || [];
  const dsCheckOptions: SelectOption[] = [
    ...data.datasources.map((d) => ({ value: String(d.cid), label: `${d.name}（${d.cid}）` })),
    ...currentDs
      .filter((c: unknown) => !knownDs.has(String(c)))
      .map((c: unknown) => ({ value: String(c), label: `${String(c)}（已不存在）` })),
  ];

  const phrase = rulePhrase(
    { accounts, dataRoles, depts, workloads, dataSources, timeWindows },
    dsNames,
  );
  const who = phrase === '所有查询' ? '所有查询' : `满足“${phrase}”的查询`;
  const summaryText = resourceGroup
    ? `${who}进资源组 ${resourceGroup}。`
    : `${who}进哪个资源组：还没选。`;

  const clearErr = (k: string) => {
    if (errors[k]) setErrors((prev) => ({ ...prev, [k]: null }));
  };

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (busy) return;
    setBanner(null);

    const next: Record<string, string | null> = {};
    const pVal = parseNumText(priorityText, true);
    const pErr = validateNum(pVal, { min: 0, required: true });
    if (pErr) {
      next.priority = pVal === null ? '请填写。' : pErr;
    } else if (pVal !== null && takenIn(tenantOf[resourceGroup]).has(pVal)) {
      next.priority = `这个租户里优先级 ${pVal} 已被另一条规则使用，请换一个数字。`;
    }
    if (!resourceGroup) next.resourceGroup = '请选择。';
    for (const tw of timeWindows) {
      const wErr = checkWindow(tw);
      if (wErr) {
        next.timeWindows = wErr;
        break;
      }
    }
    setErrors(next);
    if (Object.values(next).some(Boolean)) return;

    setBusy(true);
    try {
      const body = {
        priority: pVal,
        resourceGroup,
        accounts,
        dataRoles,
        depts,
        workloads,
        dataSources,
        timeWindows,
      };
      if (isNew) await api.post('/api/v1/rules', body);
      else await api.put(`/api/v1/rules/${enc(rule.id)}`, body);
      sheet.markClean();
      sheet.close();
      toast(effect('已保存'));
      reload();
    } catch (err) {
      if (isHandledError(err)) return;
      if (err instanceof ApiError) {
        const mappedField = err.field || (err.code === 'PRIORITY_TAKEN' ? 'priority' : null);
        if (mappedField && RULE_FORM_FIELDS.has(mappedField)) {
          setErrors((prev) => ({ ...prev, [mappedField]: err.message }));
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
      <div className="panel-body" onInput={() => sheet.markDirty()} onChange={() => sheet.markDirty()}>
        <form id={formId} className="form" noValidate onSubmit={(e) => void handleSubmit(e)}>
          <FormErrorBanner message={banner} />
          <div className="form-row">
            <Field
              name="priority"
              label="优先级"
              htmlFor={priorityId}
              required
              hint="越小越先匹配"
              error={errors.priority}
            >
              <NumberInput
                id={priorityId}
                value={priorityText}
                onChange={(v) => {
                  setPriorityText(v);
                  clearErr('priority');
                }}
                placeholder=""
              />
            </Field>
            <Field name="resourceGroup" label="进入资源组" htmlFor={rgId} required error={errors.resourceGroup}>
              <select
                id={rgId}
                className="input"
                value={resourceGroup}
                onChange={(e) => {
                  setResourceGroup(e.target.value);
                  clearErr('resourceGroup');
                  clearErr('priority');
                }}
              >
                {groupOptions.map((o) => (
                  <option key={o.value} value={o.value}>
                    {o.label}
                  </option>
                ))}
              </select>
            </Field>
          </div>

          <FormSection title="条件" tipKey="ruleConditions" />
          <Field name="accounts" label="账号" htmlFor={accountsId} hint="区分大小写" error={errors.accounts}>
            <TagInput
              id={accountsId}
              values={accounts}
              onChange={(next) => {
                setAccounts(next);
                sheet.markDirty();
              }}
              suggestions={data.accounts.map((a) => ({ value: a }))}
              placeholder="账号名，回车添加"
            />
          </Field>
          <Field name="dataRoles" label="数据角色" htmlFor={rolesId} error={errors.dataRoles}>
            <TagInput
              id={rolesId}
              values={dataRoles}
              onChange={(next) => {
                setDataRoles(next);
                sheet.markDirty();
              }}
              placeholder="数据角色，回车添加"
            />
          </Field>
          <Field name="depts" label="部门" htmlFor={deptsId} hint="含下级部门" error={errors.depts}>
            <TagInput
              id={deptsId}
              values={depts}
              onChange={(next) => {
                setDepts(next);
                sheet.markDirty();
              }}
              placeholder="部门编号，回车添加"
            />
          </Field>
          <Field name="workloads" label="负载类型" tipKey="ruleWorkload" error={errors.workloads}>
            <CheckboxGroup
              options={ANALYTIC_WORKLOAD_OPTIONS}
              values={workloads}
              onChange={(next) => {
                setWorkloads(next);
                sheet.markDirty();
              }}
            />
          </Field>
          <Field
            name="dataSources"
            label="数据源"
            htmlFor={data.datasources.length ? undefined : dsTagId}
            error={errors.dataSources}
          >
            {data.datasources.length ? (
              <CheckboxGroup
                options={dsCheckOptions}
                values={dataSources}
                onChange={(next) => {
                  setDataSources(next);
                  sheet.markDirty();
                }}
              />
            ) : (
              <TagInput
                id={dsTagId}
                values={dataSources}
                onChange={(next) => {
                  setDataSources(next);
                  sheet.markDirty();
                }}
                placeholder="数据源编号，回车添加"
              />
            )}
          </Field>
          <Field
            name="timeWindows"
            label="时间段"
            htmlFor={windowsId}
            hint={`${zoneLabel()}；可跨午夜，如 22:00-06:00`}
            error={errors.timeWindows}
          >
            <TagInput
              id={windowsId}
              values={timeWindows}
              onChange={(next) => {
                setTimeWindows(next);
                sheet.markDirty();
              }}
              validate={checkWindow}
              normalize={normalizeWindow}
              placeholder="09:00-18:00"
              onError={(err) => setErrors((prev) => ({ ...prev, timeWindows: err }))}
            />
          </Field>
        </form>
      </div>
      <p className="preview preview-pinned" aria-live="polite">
        {summaryText}
      </p>
      <div className="panel-footer">
        <div className="footer-start">
          {rule ? (
            <Btn kind="text-danger" onClick={() => void removeRule(rule, data, reload, sheet)}>
              删除规则
            </Btn>
          ) : null}
        </div>
        <Btn onClick={() => void sheet.requestClose()}>取消</Btn>
        <Btn type="submit" form={formId} kind="primary" disabled={busy}>
          {busy ? '保存中…' : '保存'}
        </Btn>
      </div>
    </>
  );
};

function openRulePanel(rule: any | null, data: RulesData, reload: () => void): void {
  const isNew = !rule;
  openPanel({
    title: isNew ? '新建分组规则' : `编辑分组规则（优先级 ${rule.priority}）`,
    subtitle: rule && showTenantColumn() ? tenantName(rule.tenant) : null,
    render: (sheet) => <RulePanelForm sheet={sheet} rule={rule} data={data} reload={reload} />,
  });
}

/* ---------------- 试算面板 ---------------- */

const PreviewPanelContent: React.FC<{ sheet: SheetContext; data: RulesData }> = ({ sheet, data }) => {
  const formId = useId();
  const listId = useId();
  const accountId = useId();
  const workloadId = useId();
  const dsId = useId();
  const atId = useId();
  const resultRef = useRef<HTMLDivElement>(null);

  const dsNames = dsNameMap(data.datasources);
  const [account, setAccount] = useState('');
  const [workload, setWorkload] = useState('');
  const [dataSource, setDataSource] = useState('');
  const [at, setAt] = useState('');
  const [errors, setErrors] = useState<Record<string, string | null>>({});
  const [banner, setBanner] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [result, setResult] = useState<{ res: any; enteredAt: string } | null>(null);

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (busy) return;
    setBanner(null);
    const trimmedAccount = account.trim();
    if (!trimmedAccount) {
      setErrors({ account: '请填写。' });
      return;
    }
    setErrors({});
    const body: Record<string, string> = { account: trimmedAccount };
    if (workload) body.workload = workload;
    if (dataSource) body.dataSource = dataSource;
    // 不带时区发出去：服务端按网关判断时间段的时区来读，和规则里写的时间段对得上。
    if (at) body.at = at;

    setBusy(true);
    try {
      const r = await api.post('/api/v1/rules/preview', body);
      setResult({ res: r, enteredAt: at });
      requestAnimationFrame(() => resultRef.current?.scrollIntoView({ block: 'nearest' }));
    } catch (err) {
      if (isHandledError(err)) return;
      if (err instanceof ApiError) {
        if (err.field && PREVIEW_FIELDS.has(err.field)) {
          setErrors((prev) => ({ ...prev, [err.field as string]: err.message }));
        } else {
          setBanner(err.message);
        }
      } else {
        reportError(err);
      }
    } finally {
      setBusy(false);
    }
  };

  const renderResult = () => {
    if (!result) return null;
    const { res: r, enteredAt } = result;
    const tenant = tenantName(r.tenant);
    let verdict: string;
    if (r.reason === 'RULE' && r.matchedRule) {
      verdict = `属于租户 ${tenant}，命中优先级 ${r.matchedRule.priority} 的规则，进资源组 ${r.resourceGroup}。`;
    } else if (r.reason === 'DEFAULT') {
      verdict = `属于租户 ${tenant}，没有命中规则，进默认资源组 ${r.resourceGroup}。`;
    } else {
      verdict = `属于租户 ${tenant}，没有命中规则，这个租户也没有默认资源组：查询会被拒绝。`;
    }
    const matched = r.matchedRule ? data.rules.find((x) => String(x.id) === String(r.matchedRule.id)) : null;
    const ds = r.dataSource
      ? dsNames[r.dataSource]
        ? `${dsNames[r.dataSource]}（${r.dataSource}）`
        : r.dataSource
      : '不指定';
    const overrides: any[] = r.overridesApplied || [];
    const warnings: string[] = r.warnings || [];

    return (
      <>
        <h3 className="sub-title">结果</h3>
        <p className="verdict">{verdict}</p>
        {matched ? <p className="muted">{`规则条件：${rulePhrase(matched, dsNames)}`}</p> : null}
        {warnings.map((w, i) => (
          <Notice key={i}>{sentence(w)}</Notice>
        ))}
        <div style={{ marginTop: '12px' }}>
          <Kv
            compact
            pairs={[
              ['账号', `${r.account}（${r.accountType === 'SERVICE' ? '服务账号' : '个人账号'}）`],
              ['负载类型', label(WORKLOAD_LABEL, r.workload)],
              ['数据角色', joinList(r.dataRoles, '无')],
              ['部门', r.deptPath && r.deptPath.length ? r.deptPath.join(' / ') : '未查到'],
              ['数据源', ds],
              ['时间', enteredAt ? `${enteredAt.replace('T', ' ')}（${zoneLabel()}）` : `现在（${fmtDateTime(r.at)}）`],
              ['临时提额', overrides.length ? `${overrides.length} 条生效中，下面的上限已算上` : '没有'],
            ]}
          />
        </div>
        <h3 className="sub-title" style={{ marginTop: '16px' }}>
          生效上限
        </h3>
        {r.effective ? <LimitsView rg={r.effective} /> : <p className="muted">没有资源组，查询会被拒绝。</p>}
      </>
    );
  };

  return (
    <>
      <div className="panel-body">
        <datalist id={listId}>
          {data.accounts.map((a) => (
            <option key={a} value={a} />
          ))}
        </datalist>
        <form id={formId} className="form" noValidate onSubmit={(e) => void handleSubmit(e)}>
          <FormErrorBanner message={banner} />
          <Field name="account" label="账号" htmlFor={accountId} required error={errors.account}>
            <input
              id={accountId}
              type="text"
              className="input"
              list={listId}
              placeholder="比如 alice 或 svc_etl_orders"
              maxLength={128}
              autoComplete="off"
              spellCheck={false}
              value={account}
              onChange={(e) => {
                setAccount(e.target.value);
                if (errors.account) setErrors((prev) => ({ ...prev, account: null }));
              }}
            />
          </Field>
          <Field name="workload" label="负载类型" htmlFor={workloadId} tipKey="ruleWorkload" error={errors.workload}>
            <select
              id={workloadId}
              className="input"
              value={workload}
              onChange={(e) => setWorkload(e.target.value)}
            >
              <option value="">按账号自动判断</option>
              {ANALYTIC_WORKLOAD_OPTIONS.map((o) => (
                <option key={o.value} value={o.value}>
                  {o.label}
                </option>
              ))}
            </select>
          </Field>
          <Field name="dataSource" label="数据源" htmlFor={dsId} error={errors.dataSource}>
            <select
              id={dsId}
              className="input"
              value={dataSource}
              onChange={(e) => setDataSource(e.target.value)}
            >
              <option value="">不指定</option>
              {data.datasources.map((d) => (
                <option key={String(d.cid)} value={String(d.cid)}>
                  {`${d.name}（${d.cid}）`}
                </option>
              ))}
            </select>
          </Field>
          <Field
            name="at"
            label="时间"
            htmlFor={atId}
            hint={`${zoneLabel()}；留空表示现在`}
            error={errors.at}
          >
            <input
              id={atId}
              type="datetime-local"
              className="input"
              value={at}
              onChange={(e) => setAt(e.target.value)}
            />
          </Field>
        </form>
        <div ref={resultRef} className="preview-result" aria-live="polite">
          {renderResult()}
        </div>
      </div>
      <div className="panel-footer">
        <Btn onClick={() => sheet.close()}>关闭</Btn>
        <Btn type="submit" form={formId} kind="primary" disabled={busy}>
          {busy ? '试算中…' : '开始试算'}
        </Btn>
      </div>
    </>
  );
};

function openPreview(data: RulesData): void {
  openPanel({
    title: '分组规则试算',
    subtitle: '仅模拟计算，不会修改配置。',
    trackDirty: false,
    render: (sheet) => <PreviewPanelContent sheet={sheet} data={data} />,
  });
}

/* ---------------- 分组规则页面 ---------------- */

export default function RulesPage(props?: { embedded?: boolean }): React.ReactElement {
  const embedded = Boolean(props?.embedded);
  const tenant = useAppStore((s) => s.tenant);

  const [data, setData] = useState<RulesData | null>(null);
  const [err, setErr] = useState<unknown>(null);
  const aliveRef = useRef(true);

  const load = useCallback(async () => {
    try {
      const [rules, rgs, ds, sa] = await Promise.all([
        api.get(`/api/v1/rules${query(tenantQuery())}`),
        api.get(`/api/v1/resource-groups${query(tenantQuery())}`),
        api.get('/api/v1/datasources').catch((e) => {
          if (isHandledError(e)) throw e;
          return null;
        }),
        api.get(`/api/v1/service-accounts${query(tenantQuery())}`).catch((e) => {
          if (isHandledError(e)) throw e;
          return null;
        }),
      ]);
      if (!aliveRef.current) return;
      setData({
        rules: rules.rules || [],
        groups: rgs.resourceGroups || [],
        datasources: (ds && ds.datasources) || [],
        accounts: ((sa && sa.serviceAccounts) || []).map((a: any) => a.account),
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
  }, [load, tenant]);

  const previewBtn = (
    <Btn disabled={!data} onClick={() => data && openPreview(data)}>
      分组规则试算
    </Btn>
  );
  const addBtn = (
    <Btn kind="primary" disabled={!data} onClick={() => data && openRulePanel(null, data, () => void load())}>
      新建分组规则
    </Btn>
  );

  const renderTable = (): React.ReactNode => {
    if (err) return <ErrorBlock err={err} retry={() => void load()} what="分组规则" />;
    if (!data) return <LoadingBlock />;

    const groupNames = new Set(data.groups.map((g) => g.name));
    const dsNames = dsNameMap(data.datasources);
    const defaults = data.groups.filter((g) => g.isDefault);
    const def = tenant ? defaults[0] : null;
    const withTenant = showTenantColumn();
    const open = (r: any) => openRulePanel(r, data, () => void load());
    const fallback = def ? `默认资源组 ${def.name}` : '各租户的默认资源组';
    const summary: React.ReactNode[] = ['', ...(withTenant ? [''] : []), '其余查询', fallback, ''];

    return (
      <DataTable
        caption="分组规则，按优先级排列"
        rows={data.rules}
        rowKey={(r) => String(r.id)}
        empty={<EmptyContent message={`还没有分组规则，查询都进${fallback}。`} />}
        columns={[
          {
            label: '优先级',
            num: true,
            width: '80px',
            render: (r) => (
              <button
                type="button"
                className="name-link"
                aria-label={`编辑优先级 ${r.priority} 的规则`}
                onClick={() => open(r)}
              >
                {String(r.priority)}
              </button>
            ),
          },
          withTenant ? { label: '租户', priority: 3, render: (r) => tenantName(r.tenant) } : null,
          { label: '条件', render: (r) => rulePhrase(r, dsNames) },
          {
            label: '进入资源组',
            render: (r) =>
              groupNames.has(r.resourceGroup) ? (
                r.resourceGroup
              ) : (
                <>
                  <div>{r.resourceGroup}</div>
                  <Status kind="error">资源组不存在，这条不起作用</Status>
                </>
              ),
          },
        ]}
        actions={(r) => (
          <RowActions>
            <Btn kind="text" ariaLabel={`编辑优先级 ${r.priority} 的规则`} onClick={() => open(r)}>
              编辑
            </Btn>
            <MoreMenu
              items={[{ label: '删除', danger: true, onClick: () => void removeRule(r, data, () => void load()) }]}
              ariaLabel={`优先级 ${r.priority} 的规则的更多操作`}
            />
          </RowActions>
        )}
        summary={summary}
      />
    );
  };

  if (embedded) {
    return (
      <>
        <div className="pool-toolbar">
          <div className="pool-toolbar-spacer" />
          {previewBtn}
          {addBtn}
        </div>
        {renderTable()}
      </>
    );
  }

  return (
    <PageLayout
      title="分组规则"
      tipKey="rules"
      desc="决定查询进哪个资源组。"
      crumbs={crumbsFor('rules')}
      actions={
        <>
          {previewBtn}
          {addBtn}
        </>
      }
    >
      {renderTable()}
    </PageLayout>
  );
}
