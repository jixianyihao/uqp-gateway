// 服务账号：列表、新建、租户迁移；编辑面板分页签：基本信息、Token、在线服务数据源（在线服务类账号，平台管理员）。
// 租户管理员仅可签发普通 Token。

import React, { useCallback, useEffect, useId, useMemo, useRef, useState } from 'react';
import { api, ApiError, reportError } from '../api/client';
import { DataTable, type Column } from '../components/DataTable';
import {
  DurationInput,
  Field,
  FormErrorBanner,
  FormSheet,
  initDurationState,
  RadioGroup,
  readDurationSeconds,
  TagInput,
  type DurationState,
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
  RowActions,
  Status,
  Sub,
  Tabs,
  Tag,
  Toolbar,
} from '../components/Primitives';
import { MoreMenu } from '../components/Tip';
import {
  CORE_SERVICE_WORKLOAD_OPTIONS,
  fmtDateTime,
  fmtFull,
  fmtNum,
  label,
  LEVEL_LABEL,
  OWNER_TYPE_LABEL,
  SERVICE_WORKLOAD_OPTIONS,
  WORKLOAD_LABEL,
} from '../lib/format';
import { crumbsFor } from '../lib/nav';
import { enc, query } from '../lib/url';
import {
  confirmAction,
  defaultTenant,
  effect,
  openModal,
  openPanel,
  showTenantColumn,
  tenantChoices,
  tenantName,
  tenantQuery,
  toast,
  useAppStore,
  type SheetContext,
} from '../store/appStore';

const NAME_RE = /^svc_[a-z0-9_]{3,40}$/;
/** 控制台内置账号：不可停用，不可修改负载类型，不对外签发 Token。 */
const PROTECTED = 'svc_uqp_console';
const DAY = 86400;
const YEAR = 365 * DAY;
/** 受信 Token 不校验网段，最长 7 天（服务端同样限制）。 */
const TRUSTED_MAX = 7 * DAY;

interface ServiceAccount {
  account: string;
  tenant: string;
  workload?: string;
  status?: string;
  ownerType?: string;
  ownerId?: string;
  deptId?: string;
  deptPath?: string[];
  activeTokens?: number | null;
  createdAt?: string | null;
}

interface TokenItem {
  jti: string;
  note?: string | null;
  level?: string;
  state: string;
  issuedAt?: string | null;
  expiresAt?: string | null;
  revokedAt?: string | null;
}

interface IssuedTokenResp {
  token: string;
  jti: string;
  level?: string;
  expiresAt?: string | null;
}

interface ServingGrant {
  account: string;
  cid: string;
  createdAt?: string | null;
}

interface DatasourceRef {
  cid: string;
  name: string;
  status?: string;
  adapterGroupServing?: string | null;
  trinoClusterServing?: string | null;
}

const hasServingEntry = (d?: DatasourceRef | null): boolean =>
  Boolean(d && (d.adapterGroupServing || d.trinoClusterServing));

const TRUNC_STYLE: React.CSSProperties = {
  display: 'block',
  maxWidth: '200px',
  overflow: 'hidden',
  textOverflow: 'ellipsis',
  whiteSpace: 'nowrap',
};

function TruncText({ text, title }: { text?: string | null; title?: string }): React.ReactElement {
  if (text === null || text === undefined || text === '') {
    return <span className="muted nowrap">—</span>;
  }
  const t = String(text);
  return (
    <span className="nowrap" style={TRUNC_STYLE} title={title || t}>
      {t}
    </span>
  );
}

function renderAccountStatus(a: ServiceAccount): React.ReactElement {
  return a.status === 'DISABLED' ? <Status kind="off">停用</Status> : <Status kind="ok">启用</Status>;
}

const otherTenants = (current: string) => tenantChoices().filter((t) => t.value !== current);

function moveBlocked(a: ServiceAccount): string | null {
  if (a.account === PROTECTED) return '控制台自用，不能迁';
  return otherTenants(a.tenant).length ? null : '没有别的租户';
}

/* ---------------- 迁移对话框 ---------------- */

const MoveAccountModal: React.FC<{
  sheet: SheetContext;
  account: ServiceAccount;
  onDone: () => void;
}> = ({ sheet, account, onDone }) => {
  const selectId = useId();
  const options = useMemo(() => otherTenants(account.tenant), [account.tenant]);
  const [targetTenant, setTargetTenant] = useState('');
  const [error, setError] = useState<string | null>(null);

  return (
    <FormSheet
      sheet={sheet}
      kind="modal"
      submitText="迁移"
      doneText={effect('已迁移')}
      fieldForCode={{ NO_DEFAULT_GROUP: 'tenant' }}
      onValidate={() => {
        if (!targetTenant) {
          setError('请填写这一项。');
          return false;
        }
        setError(null);
        return true;
      }}
      onApiFieldError={(field, msg) => {
        if (field === 'tenant') {
          setError(msg);
          return true;
        }
        return false;
      }}
      onSubmit={async () => {
        await api.post(`/api/v1/service-accounts/${enc(account.account)}/move`, { tenant: targetTenant });
        onDone();
      }}
    >
      <Field
        name="tenant"
        label="迁到哪个租户"
        htmlFor={selectId}
        required
        hint="迁移后查询按新租户配额和规则生效，已签发的 Token 不受影响"
        error={error}
      >
        <select
          id={selectId}
          className="input"
          aria-required="true"
          aria-invalid={error ? 'true' : undefined}
          value={targetTenant}
          onChange={(e) => {
            setTargetTenant(e.target.value);
            if (error) setError(null);
          }}
        >
          <option value="">请选择</option>
          {options.map((o) => (
            <option key={o.value} value={o.value}>
              {o.label}
            </option>
          ))}
        </select>
      </Field>
    </FormSheet>
  );
};

function moveAccount(a: ServiceAccount, reload: () => void): void {
  openModal({
    title: `迁移服务账号 ${a.account}`,
    subtitle: `现在属于 ${tenantName(a.tenant)}`,
    render: (sheet) => <MoveAccountModal sheet={sheet} account={a} onDone={reload} />,
  });
}

/* ---------------- 新建面板 ---------------- */

const CreateAccountSheet: React.FC<{
  sheet: SheetContext;
  reload: () => void;
  defaultWorkload?: string;
}> = ({ sheet, reload, defaultWorkload = 'ETL' }) => {
  const idAccount = useId();
  const idTenant = useId();
  const idWorkload = useId();
  const idOwnerType = useId();
  const idOwnerId = useId();
  const idDeptId = useId();
  const idDeptPath = useId();

  const choices = useMemo(() => tenantChoices(), []);
  const [account, setAccount] = useState('');
  const [tenant, setTenant] = useState(defaultTenant());
  const [workload, setWorkload] = useState(defaultWorkload);
  const [servingMode, setServingMode] = useState(defaultWorkload === 'SERVING');
  const [ownerType, setOwnerType] = useState('TEAM');
  const [ownerId, setOwnerId] = useState('');
  const [deptId, setDeptId] = useState('');
  const [deptPath, setDeptPath] = useState<string[]>([]);
  const [statusVal, setStatusVal] = useState('ACTIVE');
  const [errors, setErrors] = useState<Record<string, string | null>>({});

  const clearErr = (k: string) => {
    if (errors[k]) setErrors((prev) => ({ ...prev, [k]: null }));
  };

  const validate = () => {
    const next: Record<string, string | null> = {};
    const accTrim = account.trim();
    if (!accTrim) next.account = '请填写这一项。';
    else if (!NAME_RE.test(accTrim)) {
      next.account = '要以 svc_ 开头，后面是 3–40 个小写字母、数字或下划线。';
    }
    if (!tenant) next.tenant = '请填写这一项。';
    if (!workload) next.workload = '请填写这一项。';
    if (!ownerId.trim()) next.ownerId = '请填写这一项。';
    if (!deptId.trim()) next.deptId = '请填写这一项。';
    setErrors(next);
    return { fieldErrors: next };
  };

  return (
    <FormSheet
      sheet={sheet}
      kind="panel"
      submitText="保存"
      doneText={effect('已新建')}
      fieldForCode={{ NAME_TAKEN: 'account', NO_DEFAULT_GROUP: 'tenant', NOT_YOUR_TENANT: 'tenant' }}
      onValidate={validate}
      onApiFieldError={(field, msg) => {
        const rendered = new Set([
          'account',
          'tenant',
          'workload',
          'ownerType',
          'ownerId',
          'deptId',
          'deptPath',
          'status',
        ]);
        if (!rendered.has(field)) return false;
        setErrors((prev) => ({ ...prev, [field]: msg }));
        return true;
      }}
      onSubmit={async () => {
        const body: ServiceAccount = {
          account: account.trim(),
          tenant,
          workload,
          status: statusVal,
          ownerType,
          ownerId: ownerId.trim(),
          deptId: deptId.trim(),
          deptPath,
        };
        await api.post('/api/v1/service-accounts', body);
        reload();
        const created: ServiceAccount = { ...body, activeTokens: 0 };
        // 建好后直接打开它的 Token 页签，接着签发。
        setTimeout(() => openManagePanel(created, reload, 'tokens'), 0);
      }}
    >
      <Field
        name="account"
        label="账号名"
        htmlFor={idAccount}
        required
        hint="svc_ 开头，后面 3–40 位；建好后不能改"
        error={errors.account}
      >
        <input
          id={idAccount}
          type="text"
          className="input"
          placeholder="svc_"
          maxLength={44}
          autoComplete="off"
          spellCheck={false}
          aria-required="true"
          aria-invalid={errors.account ? 'true' : undefined}
          value={account}
          onChange={(e) => {
            setAccount(e.target.value);
            clearErr('account');
          }}
        />
      </Field>
      <Field
        name="tenant"
        label="租户"
        htmlFor={idTenant}
        required
        hint="查询按这个租户的配额和规则走"
        error={errors.tenant}
      >
        <select
          id={idTenant}
          className="input"
          aria-required="true"
          aria-invalid={errors.tenant ? 'true' : undefined}
          value={tenant}
          onChange={(e) => {
            setTenant(e.target.value);
            clearErr('tenant');
          }}
        >
          <option value="">请选择</option>
          {choices.map((c) => (
            <option key={c.value} value={c.value}>
              {c.label}
            </option>
          ))}
        </select>
      </Field>
      <Field
        name="workload"
        label="负载类型"
        htmlFor={idWorkload}
        tipKey="workload"
        required
        error={errors.workload}
      >
        <select
          id={idWorkload}
          className="input"
          aria-required="true"
          value={workload}
          onChange={(e) => {
            setWorkload(e.target.value);
            if (e.target.value !== 'SERVING') setServingMode(false);
            clearErr('workload');
          }}
        >
          {(servingMode || workload === 'SERVING' ? SERVICE_WORKLOAD_OPTIONS : CORE_SERVICE_WORKLOAD_OPTIONS).map(
            (o) => (
              <option key={o.value} value={o.value}>
                {o.label}
              </option>
            ),
          )}
        </select>
      </Field>
      <div className="form-row">
        <Field name="ownerType" label="责任主体类型" htmlFor={idOwnerType}>
          <select
            id={idOwnerType}
            className="input input-short"
            value={ownerType}
            onChange={(e) => setOwnerType(e.target.value)}
          >
            {Object.entries(OWNER_TYPE_LABEL).map(([val, text]) => (
              <option key={val} value={val}>
                {text}
              </option>
            ))}
          </select>
        </Field>
        <Field
          name="ownerId"
          label="责任主体"
          htmlFor={idOwnerId}
          required
          hint="出问题找谁（人或团队的编号）"
          error={errors.ownerId}
        >
          <input
            id={idOwnerId}
            type="text"
            className="input input-short"
            maxLength={64}
            placeholder="团队编号或工号"
            autoComplete="off"
            spellCheck={false}
            aria-required="true"
            aria-invalid={errors.ownerId ? 'true' : undefined}
            value={ownerId}
            onChange={(e) => {
              setOwnerId(e.target.value);
              clearErr('ownerId');
            }}
          />
        </Field>
      </div>
      <Field name="deptId" label="所属部门" htmlFor={idDeptId} required error={errors.deptId}>
        <input
          id={idDeptId}
          type="text"
          className="input input-short"
          maxLength={64}
          placeholder="比如 D_DATA"
          autoComplete="off"
          spellCheck={false}
          aria-required="true"
          aria-invalid={errors.deptId ? 'true' : undefined}
          value={deptId}
          onChange={(e) => {
            setDeptId(e.target.value);
            clearErr('deptId');
          }}
        />
      </Field>
      <Field name="deptPath" label="部门路径" htmlFor={idDeptPath} hint="从上到下，如 D0、D_DATA">
        <TagInput
          id={idDeptPath}
          values={deptPath}
          onChange={setDeptPath}
          placeholder="部门编号，回车添加"
        />
      </Field>
      <details className="more" open={servingMode}>
        <summary>更多设置与高级选项</summary>
        <Field name="status" label="状态">
          <RadioGroup
            options={[
              { value: 'ACTIVE', label: '启用' },
              { value: 'DISABLED', label: '停用' },
            ]}
            value={statusVal}
            onChange={setStatusVal}
          />
        </Field>
        <Field
          label="独立在线入口（可选）"
          hint="仅在对接独立在线只读入口（uqp-gateway-serving）时勾选；常规调度与智能体请保持关闭。"
        >
          <label className="check-item">
            <input
              type="checkbox"
              checked={servingMode || workload === 'SERVING'}
              onChange={(e) => {
                const checked = e.target.checked;
                setServingMode(checked);
                setWorkload(checked ? 'SERVING' : 'ETL');
              }}
            />
            <span>设为在线服务账号（SERVING）</span>
          </label>
        </Field>
      </details>
    </FormSheet>
  );
};

function openCreatePanel(reload: () => void, defaultWorkload = 'ETL'): void {
  openPanel({
    title: defaultWorkload === 'SERVING' ? '新建在线服务账号' : '新建服务账号',
    render: (sheet) => <CreateAccountSheet sheet={sheet} reload={reload} defaultWorkload={defaultWorkload} />,
  });
}

/* ---------------- Token 签发对话框（一次性展示） ---------------- */

async function copyText(textarea: HTMLTextAreaElement | null): Promise<boolean> {
  if (!textarea) return false;
  try {
    if (navigator.clipboard && window.isSecureContext) {
      await navigator.clipboard.writeText(textarea.value);
      return true;
    }
  } catch {
    // 回退到选中复制
  }
  try {
    textarea.focus();
    textarea.select();
    return document.execCommand('copy');
  } catch {
    return false;
  }
}

const IssueTokenModal: React.FC<{
  sheet: SheetContext;
  acc: ServiceAccount;
  uncopiedRef: { current: boolean };
  onIssued: () => void;
}> = ({ sheet, acc, uncopiedRef, onIssued }) => {
  const platformAdmin = useAppStore((s) => s.platformAdmin);
  const ttlId = useId();
  const noteId = useId();
  const tokenAreaRef = useRef<HTMLTextAreaElement>(null);

  const [level, setLevel] = useState<'standard' | 'trusted'>('standard');
  const [ttl, setTtl] = useState<DurationState>(() => initDurationState(YEAR, ['h', 'd'], 'd'));
  const [note, setNote] = useState('');
  const [errors, setErrors] = useState<Record<string, string | null>>({});
  const [issued, setIssued] = useState<IssuedTokenResp | null>(null);

  useEffect(() => {
    if (issued && tokenAreaRef.current) {
      tokenAreaRef.current.focus();
      tokenAreaRef.current.select();
    }
  }, [issued]);

  if (issued) {
    return (
      <>
        <div className="modal-body">
          <div className="token-box" role="region" aria-label="新签发的 Token">
            <p className="token-warn">该 Token 仅显示一次，请立即复制并交由账号负责人妥善保存。</p>
            <textarea
              ref={tokenAreaRef}
              className="input token-value"
              readOnly
              rows={4}
              value={issued.token}
              aria-label="新签发的 Token"
              spellCheck={false}
            />
            <p className="token-meta">{`编号 ${issued.jti}`}</p>
          </div>
        </div>
        <div className="modal-footer">
          <Btn onClick={() => void sheet.requestClose()}>完成</Btn>
          <Btn
            kind="primary"
            onClick={async () => {
              if (await copyText(tokenAreaRef.current)) {
                uncopiedRef.current = false;
                toast('已复制');
              } else {
                toast('自动复制失败，请手动选中复制。', { kind: 'error' });
              }
            }}
          >
            复制
          </Btn>
        </div>
      </>
    );
  }

  const validate = () => {
    const next: Record<string, string | null> = {};
    const secs = readDurationSeconds(ttl);
    if (secs === null) next.ttlSeconds = '请填写这一项。';
    else if (Number.isNaN(secs)) next.ttlSeconds = '请填写数字。';
    else if (secs < 60) next.ttlSeconds = '不能小于 60 秒。';
    else if (secs > YEAR) next.ttlSeconds = '不能超过 1 年。';
    else if (level === 'trusted' && secs > TRUSTED_MAX) {
      next.ttlSeconds = '受信 Token 最长 7 天，请缩短有效期。';
    }
    setErrors(next);
    return { fieldErrors: next };
  };

  return (
    <FormSheet
      sheet={sheet}
      kind="modal"
      submitText="签发"
      closeOnDone={false}
      doneText="已签发"
      onValidate={validate}
      onApiFieldError={(field, msg) => {
        if (field !== 'level' && field !== 'ttlSeconds' && field !== 'note') return false;
        setErrors((prev) => ({ ...prev, [field]: msg }));
        return true;
      }}
      onSubmit={async () => {
        const secs = readDurationSeconds(ttl);
        const r = (await api.post(`/api/v1/service-accounts/${enc(acc.account)}/tokens`, {
          level,
          ttlSeconds: secs,
          note: note.trim() || null,
        })) as IssuedTokenResp;
        uncopiedRef.current = true;
        sheet.setTitle('Token 已签发', `${label(LEVEL_LABEL, r.level)} · ${fmtDateTime(r.expiresAt)} 过期`);
        setIssued(r);
        onIssued();
        return r;
      }}
    >
      <Field name="level" label="级别" tipKey="trusted">
        <RadioGroup
          options={[
            { value: 'standard', label: '普通' },
            {
              value: 'trusted',
              label: '受信',
              disabled: !platformAdmin,
              title: platformAdmin ? undefined : '仅平台管理员可签发受信 Token',
            },
          ]}
          value={level}
          onChange={(v) => {
            const nextLevel = v as 'standard' | 'trusted';
            setLevel(nextLevel);
            if (nextLevel === 'trusted') {
              const cur = readDurationSeconds(ttl);
              if (cur !== null && !Number.isNaN(cur) && cur > TRUSTED_MAX) {
                setTtl({ ...initDurationState(TRUSTED_MAX, ['h', 'd'], 'd'), touched: true });
              }
            }
            if (errors.ttlSeconds) setErrors((prev) => ({ ...prev, ttlSeconds: null }));
          }}
        />
      </Field>
      <Field
        name="ttlSeconds"
        label="有效期"
        htmlFor={ttlId}
        required
        hint={level === 'trusted' ? '受信最长 7 天' : '普通最长 1 年，受信最长 7 天'}
        error={errors.ttlSeconds}
      >
        <DurationInput
          id={ttlId}
          state={ttl}
          onChange={(next) => {
            setTtl(next);
            if (errors.ttlSeconds) setErrors((prev) => ({ ...prev, ttlSeconds: null }));
          }}
          units={['h', 'd']}
          placeholder=""
          presets={[
            { label: '1 天', value: DAY },
            { label: '7 天', value: TRUSTED_MAX },
            ...(level === 'trusted'
              ? []
              : [
                  { label: '90 天', value: 90 * DAY },
                  { label: '1 年', value: YEAR },
                ]),
          ]}
        />
      </Field>
      <Field name="note" label="备注" htmlFor={noteId} error={errors.note}>
        <input
          id={noteId}
          type="text"
          className="input"
          maxLength={255}
          placeholder="用途说明，例如：订单调度生产环境"
          autoComplete="off"
          spellCheck={false}
          value={note}
          onChange={(e) => setNote(e.target.value)}
        />
      </Field>
    </FormSheet>
  );
};

function openIssueDialog(acc: ServiceAccount, onIssued: () => void): void {
  const uncopiedRef = { current: false };
  openModal({
    title: '签发 Token',
    subtitle: `服务账号 ${acc.account}`,
    onBeforeClose: async () => {
      if (!uncopiedRef.current) return true;
      return confirmAction({
        title: 'Token 尚未复制，仍要关闭？',
        message: '关闭后该 Token 将无法再次查看，只能重新签发。',
        confirmText: '仍要关闭',
        cancelText: '返回复制',
      });
    },
    render: (sheet) => (
      <IssueTokenModal sheet={sheet} acc={acc} uncopiedRef={uncopiedRef} onIssued={onIssued} />
    ),
  });
}

/* ---------------- 编辑面板（基本信息 / Token / 在线服务数据源） ---------------- */

function renderTokenState(stateVal: string): React.ReactNode {
  if (stateVal === 'ACTIVE') return <Status kind="ok">有效</Status>;
  if (stateVal === 'EXPIRED') return <Status kind="off">已过期</Status>;
  if (stateVal === 'REVOKED') return <Status kind="error">已吊销</Status>;
  return stateVal;
}

const ManageAccountSheet: React.FC<{
  sheet: SheetContext;
  acc: ServiceAccount;
  reload: () => void;
  firstTab: string;
}> = ({ sheet, acc, reload, firstTab }) => {
  const platformAdmin = useAppStore((s) => s.platformAdmin);
  const prot = acc.account === PROTECTED;
  const origWorkload = acc.workload || 'ETL';

  const basicFormId = useId();
  const idWorkload = useId();
  const idOwnerType = useId();
  const idOwnerId = useId();
  const idDeptId = useId();
  const idDeptPath = useId();
  const grantSelRef = useRef<HTMLSelectElement>(null);

  const [currentTab, setCurrentTab] = useState<string>(firstTab);

  // Basic form state
  const [workload, setWorkload] = useState(origWorkload);
  const [servingMode, setServingMode] = useState(origWorkload === 'SERVING');
  const [statusVal, setStatusVal] = useState(acc.status || 'ACTIVE');
  const [ownerType, setOwnerType] = useState(acc.ownerType || 'TEAM');
  const [ownerId, setOwnerId] = useState(acc.ownerId || '');
  const [deptId, setDeptId] = useState(acc.deptId || '');
  const [deptPath, setDeptPath] = useState<string[]>(acc.deptPath || []);
  const [basicErrors, setBasicErrors] = useState<Record<string, string | null>>({});
  const [basicBanner, setBasicBanner] = useState<string | null>(null);
  const [basicBusy, setBasicBusy] = useState(false);

  // Tokens state
  const [tokens, setTokens] = useState<TokenItem[] | null>(null);
  const [tokensErr, setTokensErr] = useState<unknown>(null);

  // Serving grants state (platformAdmin only)
  const [grants, setGrants] = useState<ServingGrant[] | null>(null);
  const [datasources, setDatasources] = useState<DatasourceRef[]>([]);
  const [grantsErr, setGrantsErr] = useState<unknown>(null);
  const [grantCid, setGrantCid] = useState('');
  const [grantAdding, setGrantAdding] = useState(false);

  const loadTokens = useCallback(async () => {
    try {
      const d = (await api.get(`/api/v1/service-accounts/${enc(acc.account)}/tokens`)) as {
        tokens?: TokenItem[];
      };
      setTokens(d.tokens || []);
      setTokensErr(null);
    } catch (e) {
      if (e instanceof ApiError && e.handled) return;
      setTokensErr(e);
    }
  }, [acc.account]);

  const loadGrants = useCallback(async () => {
    if (!platformAdmin) return;
    try {
      const [g, ds] = (await Promise.all([
        api.get('/api/v1/serving-grants'),
        api.get('/api/v1/datasources').catch((e: unknown) => {
          if (e instanceof ApiError && e.handled) throw e;
          return null;
        }),
      ])) as [{ grants?: ServingGrant[] }, { datasources?: DatasourceRef[] } | null];
      const mine = (g.grants || []).filter((x) => x.account === acc.account);
      setGrants(mine);
      setDatasources((ds && ds.datasources) || []);
      setGrantsErr(null);
    } catch (e) {
      if (e instanceof ApiError && e.handled) return;
      setGrantsErr(e);
    }
  }, [acc.account, platformAdmin]);

  useEffect(() => {
    void loadTokens();
    if (platformAdmin) void loadGrants();
  }, [loadTokens, loadGrants, platformAdmin]);

  const isServing = acc.workload === 'SERVING';
  const showGrantsTab = platformAdmin && (isServing || (grants !== null && grants.length > 0));

  const tabItems = useMemo(
    () => [
      { id: 'basic', label: '基本信息' },
      { id: 'tokens', label: 'Token' },
      showGrantsTab ? { id: 'grants', label: '在线服务数据源' } : null,
    ],
    [showGrantsTab],
  );

  const handleBasicSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (basicBusy) return;
    setBasicBanner(null);
    const nextErrs: Record<string, string | null> = {};
    if (!prot && !workload) nextErrs.workload = '请填写这一项。';
    if (!ownerId.trim()) nextErrs.ownerId = '请填写这一项。';
    if (!deptId.trim()) nextErrs.deptId = '请填写这一项。';
    setBasicErrors(nextErrs);
    if (Object.values(nextErrs).some(Boolean)) return;

    if (!prot && statusVal === 'DISABLED' && acc.status !== 'DISABLED') {
      const ok = await confirmAction({
        title: `停用服务账号 ${acc.account}？`,
        message: '停用后新查询将被拒绝，运行中的查询不受影响；重新启用后原 Token 可恢复使用。',
        confirmText: '停用',
      });
      if (!ok) return;
    }

    setBasicBusy(true);
    try {
      const body: Record<string, unknown> = {
        account: acc.account,
        ownerType,
        ownerId: ownerId.trim(),
        deptId: deptId.trim(),
        deptPath,
      };
      if (!prot) {
        body.workload = workload;
        body.status = statusVal;
      }
      await api.put('/api/v1/service-accounts', body);
      sheet.markClean();
      sheet.close();
      toast(effect('已保存'));
      reload();
    } catch (err) {
      if (err instanceof ApiError && err.handled) return;
      if (err instanceof ApiError) {
        const mapped = err.field || (err.code === 'PROTECTED' ? 'status' : undefined);
        const rendered = new Set(
          prot
            ? ['ownerType', 'ownerId', 'deptId', 'deptPath']
            : ['workload', 'status', 'ownerType', 'ownerId', 'deptId', 'deptPath'],
        );
        if (mapped && rendered.has(mapped)) setBasicErrors((prev) => ({ ...prev, [mapped]: err.message }));
        else setBasicBanner(err.message);
      } else {
        console.error(err);
        setBasicBanner('操作未完成，请刷新页面后重试。');
      }
    } finally {
      setBasicBusy(false);
    }
  };

  const revokeToken = async (t: TokenItem) => {
    const tName = t.note || `${String(t.jti).slice(0, 8)}…`;
    const ok = await confirmAction({
      title: `吊销 Token「${tName}」？`,
      message: '使用该 Token 提交的新查询将被拒绝，运行中的查询不受影响，操作不可撤销。',
      confirmText: '吊销',
    });
    if (!ok) return;
    try {
      await api.post(`/api/v1/tokens/${enc(t.jti)}/revoke`);
      toast(effect('已吊销'));
      void loadTokens();
      reload();
    } catch (e) {
      reportError(e);
    }
  };

  const dsByCid = useMemo(
    () => Object.fromEntries(datasources.map((d) => [String(d.cid), d])),
    [datasources],
  );

  const addGrant = async () => {
    if (!grantCid) {
      grantSelRef.current?.focus();
      return;
    }
    const targetDs = dsByCid[grantCid];
    if (targetDs && !hasServingEntry(targetDs)) {
      toast('该数据源尚未开放在线入口，请先在数据源管理中配置在线入口后再授权。', { kind: 'error' });
      return;
    }
    setGrantAdding(true);
    try {
      await api.post('/api/v1/serving-grants', { account: acc.account, cid: grantCid });
      toast(effect('已添加'));
      setGrantCid('');
      void loadGrants();
    } catch (e) {
      reportError(e);
    } finally {
      setGrantAdding(false);
    }
  };

  const removeGrant = async (x: ServingGrant, dsNames: Record<string, string>) => {
    const name = dsNames[x.cid] ? `${dsNames[x.cid]}（${x.cid}）` : `编号 ${x.cid}`;
    const ok = await confirmAction({
      title: `移除数据源 ${name}？`,
      message: `${acc.account} 将无法再通过在线入口查询该数据源。`,
      confirmText: '移除',
    });
    if (!ok) return;
    try {
      await api.del(`/api/v1/serving-grants${query({ account: acc.account, cid: x.cid })}`);
      toast(effect('已移除'));
      void loadGrants();
    } catch (e) {
      reportError(e);
    }
  };

  const dsNames = useMemo(
    () => Object.fromEntries(datasources.map((d) => [String(d.cid), d.name])),
    [datasources],
  );
  const grantedSet = useMemo(() => new Set((grants || []).map((x) => String(x.cid))), [grants]);
  const grantOptions = useMemo(
    () =>
      datasources
        .filter((d) => !grantedSet.has(String(d.cid)))
        .map((d) => {
          const servingEnabled = hasServingEntry(d);
          const tags: string[] = [];
          if (d.status === 'INACTIVE') tags.push('已停用');
          if (!servingEnabled) tags.push('未开放在线入口');
          return {
            value: String(d.cid),
            label: `${d.name}（${d.cid}）${tags.length ? `（${tags.join('，')}）` : ''}`,
            disabled: !servingEnabled,
          };
        }),
    [datasources, grantedSet],
  );

  const accDisabled = acc.status === 'DISABLED';
  const tokenName = (t: TokenItem) => t.note || `${String(t.jti).slice(0, 8)}…`;

  return (
    <>
      <div className="panel-tabs">
        <Tabs items={tabItems} active={currentTab} onSelect={setCurrentTab} label="服务账号内容" />
      </div>
      <div className="panel-body">
        <div
          className="tab-panel"
          role="tabpanel"
          hidden={currentTab !== 'basic'}
          onInput={() => sheet.markDirty()}
          onChange={() => sheet.markDirty()}
        >
          {prot ? (
            <Facts
              pairs={[
                ['负载类型', label(WORKLOAD_LABEL, acc.workload)],
                ['状态', '启用（控制台自用，不能停用）'],
              ]}
            />
          ) : null}
          <form id={basicFormId} className="form" noValidate onSubmit={(e) => void handleBasicSubmit(e)}>
            <FormErrorBanner message={basicBanner} />
            {!prot ? (
              <Field
                name="workload"
                label="负载类型"
                htmlFor={idWorkload}
                tipKey="workload"
                required
                hint={workload && workload !== origWorkload ? '修改后需重新签发 Token' : undefined}
                error={basicErrors.workload}
              >
                <select
                  id={idWorkload}
                  className="input"
                  value={workload}
                  onChange={(e) => {
                    setWorkload(e.target.value);
                    if (e.target.value !== 'SERVING') setServingMode(false);
                    if (basicErrors.workload) setBasicErrors((p) => ({ ...p, workload: null }));
                  }}
                >
                  {(servingMode || workload === 'SERVING'
                    ? SERVICE_WORKLOAD_OPTIONS
                    : CORE_SERVICE_WORKLOAD_OPTIONS
                  ).map((o) => (
                    <option key={o.value} value={o.value}>
                      {o.label}
                    </option>
                  ))}
                </select>
              </Field>
            ) : null}
            {!prot ? (
              <Field name="status" label="状态" error={basicErrors.status}>
                <RadioGroup
                  options={[
                    { value: 'ACTIVE', label: '启用' },
                    { value: 'DISABLED', label: '停用' },
                  ]}
                  value={statusVal}
                  onChange={(v) => {
                    setStatusVal(v);
                    if (basicErrors.status) setBasicErrors((p) => ({ ...p, status: null }));
                  }}
                />
              </Field>
            ) : null}
            <div className="form-row">
              <Field name="ownerType" label="责任主体类型" htmlFor={idOwnerType}>
                <select
                  id={idOwnerType}
                  className="input input-short"
                  value={ownerType}
                  onChange={(e) => setOwnerType(e.target.value)}
                >
                  {Object.entries(OWNER_TYPE_LABEL).map(([val, text]) => (
                    <option key={val} value={val}>
                      {text}
                    </option>
                  ))}
                </select>
              </Field>
              <Field
                name="ownerId"
                label="责任主体"
                htmlFor={idOwnerId}
                required
                hint="出问题找谁（人或团队的编号）"
                error={basicErrors.ownerId}
              >
                <input
                  id={idOwnerId}
                  type="text"
                  className="input input-short"
                  maxLength={64}
                  placeholder="团队编号或工号"
                  autoComplete="off"
                  spellCheck={false}
                  aria-required="true"
                  aria-invalid={basicErrors.ownerId ? 'true' : undefined}
                  value={ownerId}
                  onChange={(e) => {
                    setOwnerId(e.target.value);
                    if (basicErrors.ownerId) setBasicErrors((p) => ({ ...p, ownerId: null }));
                  }}
                />
              </Field>
            </div>
            <Field name="deptId" label="所属部门" htmlFor={idDeptId} required error={basicErrors.deptId}>
              <input
                id={idDeptId}
                type="text"
                className="input input-short"
                maxLength={64}
                placeholder="比如 D_DATA"
                autoComplete="off"
                spellCheck={false}
                aria-required="true"
                aria-invalid={basicErrors.deptId ? 'true' : undefined}
                value={deptId}
                onChange={(e) => {
                  setDeptId(e.target.value);
                  if (basicErrors.deptId) setBasicErrors((p) => ({ ...p, deptId: null }));
                }}
              />
            </Field>
            <Field name="deptPath" label="部门路径" htmlFor={idDeptPath} hint="从上到下，如 D0、D_DATA">
              <TagInput
                id={idDeptPath}
                values={deptPath}
                onChange={(next) => {
                  setDeptPath(next);
                  sheet.markDirty();
                }}
                placeholder="部门编号，回车添加"
              />
            </Field>
            {!prot ? (
              <details className="more" open={servingMode}>
                <summary>高级选项：独立在线入口模式（可选）</summary>
                <p className="more-hint">
                  仅在对接独立在线只读入口（uqp-gateway-serving）时使用。
                </p>
                <label className="check-item">
                  <input
                    type="checkbox"
                    checked={servingMode || workload === 'SERVING'}
                    onChange={(e) => {
                      const checked = e.target.checked;
                      setServingMode(checked);
                      setWorkload(checked ? 'SERVING' : origWorkload === 'SERVING' ? 'ETL' : origWorkload);
                      sheet.markDirty();
                    }}
                  />
                  <span>设为在线服务账号（SERVING）</span>
                </label>
              </details>
            ) : null}
          </form>
        </div>

        <div className="tab-panel" role="tabpanel" hidden={currentTab !== 'tokens'}>
          <div>
            {prot ? (
              <p className="muted">控制台内置账号不可对外签发 Token。</p>
            ) : accDisabled ? (
              <Toolbar
                start={<span className="muted">账号已停用，启用后才能签发 Token。</span>}
                end={
                  <Btn kind="primary" disabled>
                    签发 Token
                  </Btn>
                }
              />
            ) : (
              <Toolbar
                end={
                  <Btn
                    kind="primary"
                    onClick={() =>
                      openIssueDialog(acc, () => {
                        void loadTokens();
                        reload();
                      })
                    }
                  >
                    签发 Token
                  </Btn>
                }
              />
            )}
            <div style={{ marginTop: '12px' }}>
              {tokensErr ? (
                <ErrorBlock err={tokensErr} retry={() => void loadTokens()} what="Token 列表" />
              ) : tokens === null ? (
                <LoadingBlock />
              ) : (
                <DataTable
                  caption="Token 列表"
                  rows={tokens}
                  rowKey={(t) => t.jti}
                  rowClass={(t) => (t.state === 'ACTIVE' ? undefined : 'is-ended')}
                  empty={<EmptyContent message={prot ? '没有对外签发的 Token。' : '还没有签发过 Token。'} />}
                  columns={[
                    {
                      label: '备注',
                      render: (t) => (
                        <>
                          <span className={t.note ? 'strong' : 'muted'}>{t.note || '无备注'}</span>
                          <span className="sub mono" title={t.jti}>
                            {`${String(t.jti).slice(0, 8)}…`}
                          </span>
                        </>
                      ),
                    },
                    { label: '级别', render: (t) => label(LEVEL_LABEL, t.level) },
                    {
                      label: '到期',
                      render: (t) => (
                        <>
                          <span className="nowrap" title={fmtFull(t.expiresAt)}>
                            {fmtDateTime(t.expiresAt)}
                          </span>
                          <span className="sub nowrap" title={fmtFull(t.issuedAt)}>
                            {`${fmtDateTime(t.issuedAt)} 签发`}
                          </span>
                        </>
                      ),
                    },
                    {
                      label: '状态',
                      render: (t) => (
                        <>
                          {renderTokenState(t.state)}
                          {t.state === 'REVOKED' && t.revokedAt ? (
                            <span className="sub nowrap">{`${fmtDateTime(t.revokedAt)} 吊销`}</span>
                          ) : null}
                        </>
                      ),
                    },
                  ]}
                  actions={(t) =>
                    t.state === 'ACTIVE' ? (
                      <Btn
                        kind="text-danger"
                        ariaLabel={`吊销 Token ${tokenName(t)}`}
                        onClick={() => void revokeToken(t)}
                      >
                        吊销
                      </Btn>
                    ) : null
                  }
                />
              )}
            </div>
          </div>
        </div>

        {platformAdmin ? (
          <div className="tab-panel" role="tabpanel" hidden={currentTab !== 'grants'}>
            <div className="stack">
              {grantsErr ? (
                <ErrorBlock err={grantsErr} retry={() => void loadGrants()} what="在线服务数据源" />
              ) : grants === null ? (
                <LoadingBlock />
              ) : (
                <>
                  {!isServing ? (
                    <p className="field-hint">仅负载类型为“在线服务”的账号可新增数据源授权</p>
                  ) : !grantOptions.length ? (
                    <p className="field-hint">
                      {datasources.length ? '所有数据源均已授权' : '暂无法读取数据源列表'}
                    </p>
                  ) : (
                    <div className="inline-add">
                      <select
                        ref={grantSelRef}
                        className="input"
                        aria-label="要添加的数据源"
                        value={grantCid}
                        onChange={(e) => setGrantCid(e.target.value)}
                      >
                        <option value="">选择数据源</option>
                        {grantOptions.map((o) => (
                          <option key={o.value} value={o.value} disabled={o.disabled}>
                            {o.label}
                          </option>
                        ))}
                      </select>
                      <Btn disabled={grantAdding} onClick={() => void addGrant()}>
                        添加
                      </Btn>
                    </div>
                  )}
                  <DataTable
                    caption="在线服务数据源"
                    rows={grants}
                    rowKey={(x) => `${x.account}:${x.cid}`}
                    empty={<EmptyContent message="暂未授权在线服务数据源。" />}
                    columns={[
                      {
                        label: '数据源',
                        render: (x) => {
                          const ds = dsByCid[String(x.cid)];
                          const noServing = ds && !hasServingEntry(ds);
                          return dsNames[x.cid] ? (
                            <>
                              <span className="strong">{dsNames[x.cid]}</span>
                              {noServing ? (
                                <>
                                  {' '}
                                  <Status kind="warn">未开放在线入口</Status>
                                </>
                              ) : null}
                              <Sub>{`编号 ${x.cid}`}</Sub>
                            </>
                          ) : (
                            `编号 ${x.cid}`
                          );
                        },
                      },
                      {
                        label: '添加时间',
                        render: (x) => (
                          <span className="nowrap" title={fmtFull(x.createdAt)}>
                            {fmtDateTime(x.createdAt)}
                          </span>
                        ),
                      },
                    ]}
                    actions={(x) => (
                      <Btn
                        kind="text-danger"
                        ariaLabel={`移除数据源 ${x.cid}`}
                        onClick={() => void removeGrant(x, dsNames)}
                      >
                        移除
                      </Btn>
                    )}
                  />
                </>
              )}
            </div>
          </div>
        ) : null}
      </div>

      <div className="panel-footer">
        {currentTab === 'basic' ? (
          <>
            <Btn onClick={() => void sheet.requestClose()}>取消</Btn>
            <Btn type="submit" form={basicFormId} kind="primary" disabled={basicBusy}>
              {basicBusy ? '保存中…' : '保存'}
            </Btn>
          </>
        ) : (
          <Btn onClick={() => void sheet.requestClose()}>关闭</Btn>
        )}
      </div>
    </>
  );
};

function openManagePanel(acc: ServiceAccount, reload: () => void, firstTab = 'basic'): void {
  const subtitle = [
    tenantName(acc.tenant),
    label(WORKLOAD_LABEL, acc.workload),
    acc.status === 'DISABLED' ? '已停用' : '启用',
  ].join(' · ');
  openPanel({
    title: `编辑服务账号 ${acc.account}`,
    subtitle,
    render: (sheet) => <ManageAccountSheet sheet={sheet} acc={acc} reload={reload} firstTab={firstTab} />,
  });
}

/* ---------------- 主页面 ---------------- */

export default function ServiceAccountsPage({ embedded = false }: { embedded?: boolean }): React.ReactElement {
  const platformAdmin = useAppStore((s) => s.platformAdmin);
  const tenant = useAppStore((s) => s.tenant);

  const [loaded, setLoaded] = useState(false);
  const [list, setList] = useState<ServiceAccount[]>([]);
  const [err, setErr] = useState<unknown>(null);

  const [statusFilter, setStatusFilter] = useState<'all' | 'on' | 'off'>('all');
  const [workloadFilter, setWorkloadFilter] = useState<string>('all');
  const [kw, setKw] = useState('');

  const load = useCallback(async () => {
    try {
      const d = (await api.get(`/api/v1/service-accounts${query(tenantQuery())}`)) as {
        serviceAccounts?: ServiceAccount[];
      };
      setList(d.serviceAccounts || []);
      setErr(null);
      setLoaded(true);
    } catch (e) {
      if (e instanceof ApiError && e.handled) return;
      setErr(e);
    }
  }, [tenant]);

  useEffect(() => {
    void load();
  }, [load]);

  const statusKey = (a: ServiceAccount) => (a.status === 'DISABLED' ? 'off' : 'on');
  const workloadKey = (a: ServiceAccount) => String(a.workload || '').toUpperCase();

  const coreList = useMemo(() => list.filter((a) => workloadKey(a) !== 'SERVING'), [list]);
  const servingList = useMemo(() => list.filter((a) => workloadKey(a) === 'SERVING'), [list]);

  const workloads = useMemo(() => {
    const order = CORE_SERVICE_WORKLOAD_OPTIONS.map((o) => o.value);
    return [...new Set(coreList.map(workloadKey).filter(Boolean))].sort((x, y) => {
      const ix = order.indexOf(x);
      const iy = order.indexOf(y);
      return (ix < 0 ? 99 : ix) - (iy < 0 ? 99 : iy);
    });
  }, [coreList]);

  const trimmedKw = kw.trim().toLowerCase();
  const filteredRows = useMemo(
    () =>
      coreList.filter((a) => {
        if (statusFilter !== 'all' && statusKey(a) !== statusFilter) return false;
        if (workloadFilter !== 'all' && workloadKey(a) !== workloadFilter) return false;
        if (trimmedKw) {
          const hay = [
            a.account,
            a.tenant,
            tenantName(a.tenant),
            a.ownerType,
            a.ownerId,
            a.deptId,
            label(WORKLOAD_LABEL, a.workload),
            a.status,
          ]
            .filter(Boolean)
            .join(' ')
            .toLowerCase();
          if (!hay.includes(trimmedKw)) return false;
        }
        return true;
      }),
    [coreList, statusFilter, workloadFilter, trimmedKw],
  );

  const resetFilters = () => {
    setStatusFilter('all');
    setWorkloadFilter('all');
    setKw('');
  };

  const open = useCallback((a: ServiceAccount) => openManagePanel(a, () => void load()), [load]);

  const columns: ReadonlyArray<Column<ServiceAccount> | null> = useMemo(
    () => [
      {
        label: '账号',
        render: (a) => (
          <NameCell
            name={a.account}
            onOpen={() => open(a)}
            ariaLabel={`编辑服务账号 ${a.account}`}
            tags={a.account === PROTECTED ? [<Tag key="prot">控制台自用</Tag>] : undefined}
          />
        ),
      },
      showTenantColumn() ? { label: '租户', priority: 3, render: (a) => tenantName(a.tenant) } : null,
      {
        label: '负载类型',
        render: (a) => <span className="nowrap">{label(WORKLOAD_LABEL, a.workload)}</span>,
      },
      {
        label: '责任主体',
        priority: 2,
        render: (a) => <TruncText text={`${label(OWNER_TYPE_LABEL, a.ownerType)} · ${a.ownerId || '—'}`} />,
      },
      { label: '状态', render: (a) => renderAccountStatus(a) },
      {
        label: '有效 Token',
        num: true,
        render: (a) => (a.activeTokens === null || a.activeTokens === undefined ? '—' : `${fmtNum(a.activeTokens)} 个`),
      },
      {
        label: '创建时间',
        priority: 3,
        render: (a) => (
          <span className="nowrap" title={fmtFull(a.createdAt)}>
            {fmtDateTime(a.createdAt)}
          </span>
        ),
      },
    ],
    [open, tenant],
  );

  const addBtn = (
    <Btn kind="primary" disabled={!loaded} onClick={() => openCreatePanel(() => void load())}>
      新建服务账号
    </Btn>
  );

  let content: React.ReactNode;
  if (err && !loaded) {
    content = <ErrorBlock err={err} retry={() => void load()} what="服务账号列表" />;
  } else if (!loaded) {
    content = <LoadingBlock />;
  } else {
    content = (
      <>
        {err ? (
          <Notice kind="error">
            {`刷新服务账号列表失败：${err instanceof Error && err.message ? err.message : '请重试。'}`}{' '}
            <Btn kind="text" onClick={() => void load()}>
              重试
            </Btn>
          </Notice>
        ) : null}
        <Card title="服务账号目录" actions={embedded ? addBtn : undefined} flush>
        <div className="pool-toolbar">
          <div className="pool-toolbar-group">
            <span className="pool-toolbar-label">状态</span>
            <div className="pool-filter-chips" role="group" aria-label="状态筛选">
              {(
                [
                  ['all', '全部', coreList.length],
                  ['on', '启用', coreList.filter((a) => statusKey(a) === 'on').length],
                  ['off', '停用', coreList.filter((a) => statusKey(a) === 'off').length],
                ] as const
              ).map(([val, text, count]) => (
                <button
                  key={val}
                  type="button"
                  className="chip-btn"
                  aria-pressed={statusFilter === val}
                  data-value={val}
                  onClick={() => setStatusFilter(val)}
                >
                  {text}
                  <span className="chip-count">{count}</span>
                </button>
              ))}
            </div>
          </div>
          <div className="pool-toolbar-group">
            <span className="pool-toolbar-label">负载类型</span>
            <div className="pool-filter-chips" role="group" aria-label="负载类型筛选">
              <button
                type="button"
                className="chip-btn"
                aria-pressed={workloadFilter === 'all'}
                data-value="all"
                onClick={() => setWorkloadFilter('all')}
              >
                全部
                <span className="chip-count">{coreList.length}</span>
              </button>
              {workloads.map((w) => (
                <button
                  key={w}
                  type="button"
                  className="chip-btn"
                  aria-pressed={workloadFilter === w}
                  data-value={w}
                  onClick={() => setWorkloadFilter(w)}
                >
                  {label(WORKLOAD_LABEL, w)}
                  <span className="chip-count">{coreList.filter((a) => workloadKey(a) === w).length}</span>
                </button>
              ))}
            </div>
          </div>
          <div className="pool-toolbar-spacer" />
          <input
            type="search"
            className="pool-search"
            placeholder="搜索账号 / 租户 / 责任主体"
            aria-label="按关键字筛选服务账号"
            value={kw}
            onChange={(e) => setKw(e.target.value)}
          />
          <span className="pool-toolbar-count" role="status">
            {`显示 ${filteredRows.length} / ${coreList.length} 个账号`}
          </span>
        </div>
        <DataTable
          caption="服务账号"
          rows={filteredRows}
          rowKey={(a) => a.account}
          empty={
            <EmptyContent
              message={coreList.length ? '没有匹配的服务账号，换个筛选条件试试。' : '还没有服务账号。'}
              action={
                coreList.length ? (
                  <Btn kind="text" onClick={resetFilters}>
                    清空筛选
                  </Btn>
                ) : undefined
              }
            />
          }
          columns={columns}
          actions={(a) => (
            <RowActions>
              <Btn kind="text" ariaLabel={`编辑服务账号 ${a.account}`} onClick={() => open(a)}>
                编辑
              </Btn>
              {platformAdmin ? (
                <MoreMenu
                  ariaLabel={`服务账号 ${a.account} 的更多操作`}
                  items={[
                    {
                      label: '迁到别的租户',
                      onClick: () => moveAccount(a, () => void load()),
                      disabled: moveBlocked(a),
                    },
                  ]}
                />
              ) : null}
            </RowActions>
          )}
        />
      </Card>
      {platformAdmin || servingList.length > 0 ? (
        <details className="adv-details" style={{ marginTop: '16px' }}>
          <summary>
            {`高级选项：独立在线入口服务账号（可选${servingList.length ? ` · ${servingList.length} 个` : ''}）`}
          </summary>
          <div className="adv-body stack">
            <div className="toolbar">
              <div className="toolbar-start">
                <span className="muted">
                  仅在对接独立在线只读入口（uqp-gateway-serving）时使用；点击编辑可管理在线服务数据源授权。
                </span>
              </div>
              <div className="toolbar-end">
                <Btn kind="secondary" className="btn-sm" onClick={() => openCreatePanel(() => void load(), 'SERVING')}>
                  新建在线服务账号
                </Btn>
              </div>
            </div>
            <DataTable
              caption="在线服务账号"
              rows={servingList}
              rowKey={(a) => a.account}
              empty={<EmptyContent message="暂无在线服务账号。" />}
              columns={columns}
              actions={(a) => (
                <RowActions>
                  <Btn kind="text" ariaLabel={`编辑服务账号 ${a.account}`} onClick={() => open(a)}>
                    编辑
                  </Btn>
                  {platformAdmin ? (
                    <MoreMenu
                      ariaLabel={`服务账号 ${a.account} 的更多操作`}
                      items={[
                        {
                          label: '迁到别的租户',
                          onClick: () => moveAccount(a, () => void load()),
                          disabled: moveBlocked(a),
                        },
                      ]}
                    />
                  ) : null}
                </RowActions>
              )}
            />
          </div>
        </details>
      ) : null}
      </>
    );
  }

  if (embedded) return <div>{content}</div>;

  return (
    <PageLayout
      title="服务账号"
      desc="用于程序与任务调用的账号和 Token。"
      crumbs={crumbsFor('service-accounts')}
      actions={addBtn}
    >
      {content}
    </PageLayout>
  );
}
