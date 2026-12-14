// 账号管理：整合服务账号与 Token、个人账号 HR 归属实时查询，以及（平台管理员）按人吊销。

import React, { useCallback, useEffect, useId, useMemo, useState } from 'react';
import { api, ApiError } from '../api/client';
import { Field } from '../components/FormFields';
import {
  Btn,
  Card,
  ErrorBlock,
  Facts,
  LoadingBlock,
  PageLayout,
  Status,
  Tabs,
} from '../components/Primitives';
import { joinList } from '../lib/format';
import { crumbsFor } from '../lib/nav';
import { query } from '../lib/url';
import { replaceParams, tenantName, useAppStore } from '../store/appStore';
import PersonRevocationsPage from './PersonRevocationsPage';
import ServiceAccountsPage from './ServiceAccountsPage';

interface HrLookupResp {
  account: string;
  tenant: string;
  knownInHr?: boolean;
  deptPath?: string[];
  dataRoles?: string[];
  warnings?: string[];
}

const HrLookupCard: React.FC = () => {
  const inputId = useId();
  const [account, setAccount] = useState('');
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [result, setResult] = useState<HrLookupResp | null>(null);
  const [apiErr, setApiErr] = useState<unknown>(null);

  const onSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    const trimmed = account.trim();
    if (!trimmed) {
      setError('请填写这一项。');
      return;
    }
    setError(null);
    setBusy(true);
    setApiErr(null);
    setResult(null);
    try {
      const r = (await api.get(`/api/v1/hr/lookup${query({ account: trimmed })}`)) as HrLookupResp;
      setResult(r);
    } catch (err) {
      if (err instanceof ApiError && err.handled) return;
      setApiErr(err);
    } finally {
      setBusy(false);
    }
  };

  return (
    <Card title="个人账号 / HR 归属查询">
      <form className="form" noValidate onSubmit={(e) => void onSubmit(e)}>
        <Field
          name="account"
          label="个人账号"
          htmlFor={inputId}
          required
          hint="实时查询企业 HR 与权限信息，计算该账号当前生效的归属租户（租户管理员仅可查询本租户成员）"
          error={error}
        >
          <input
            id={inputId}
            type="text"
            className="input input-short"
            placeholder="输入个人账号或工号，例如 zhang"
            maxLength={128}
            autoComplete="off"
            spellCheck={false}
            aria-required="true"
            aria-invalid={error ? 'true' : undefined}
            value={account}
            onChange={(e) => {
              setAccount(e.target.value);
              if (error) setError(null);
            }}
          />
        </Field>
        <div style={{ marginTop: '6px' }}>
          <Btn type="submit" kind="primary" disabled={busy}>
            {busy ? '查询中…' : '查询 HR 归属'}
          </Btn>
        </div>
      </form>
      <div>
        {busy ? <LoadingBlock text="正在查询 HR 部门与权限中心…" /> : null}
        {!busy && apiErr ? <ErrorBlock err={apiErr} /> : null}
        {!busy && result ? (
          <Facts
            pairs={[
              ['账号', result.account],
              [
                '归属租户',
                result.tenant === 'public'
                  ? '公共租户'
                  : `${tenantName(result.tenant)}（${result.tenant}）`,
              ],
              [
                'HR 记录状态',
                result.knownInHr ? <Status kind="ok">已命中 HR</Status> : <Status kind="warn">HR 未查到</Status>,
              ],
              ['部门路径', (result.deptPath || []).length ? result.deptPath!.join(' / ') : '—'],
              ['数据角色', joinList(result.dataRoles, '无')],
              (result.warnings || []).length ? ['提醒', result.warnings!.join('；')] : null,
            ]}
          />
        ) : null}
      </div>
    </Card>
  );
};

export default function AccountsPage(): React.ReactElement {
  const platformAdmin = useAppStore((s) => s.platformAdmin);
  const params = useAppStore((s) => s.params);

  const tabDefs = useMemo(
    () =>
      [
        { id: 'service', label: '服务账号' },
        { id: 'hr', label: '个人账号 / HR 归属' },
        platformAdmin ? { id: 'revocations', label: '按人吊销' } : null,
      ].filter((x): x is { id: string; label: string } => Boolean(x)),
    [platformAdmin],
  );

  const resolveTab = useCallback(
    (raw: string | null) => {
      const wanted = raw || 'service';
      return tabDefs.some((t) => t.id === wanted) ? wanted : 'service';
    },
    [tabDefs],
  );

  const initialTab = resolveTab(params.get('tab'));
  const [activeTab, setActiveTab] = useState<string>(initialTab);
  const [mounted, setMounted] = useState<Record<string, boolean>>(() => ({ [initialTab]: true }));

  useEffect(() => {
    const raw = params.get('tab');
    const next = resolveTab(raw);
    setActiveTab(next);
    setMounted((prev) => (prev[next] ? prev : { ...prev, [next]: true }));
    if (raw === 'service') {
      replaceParams({ tab: null });
    }
  }, [params, resolveTab]);

  const handleSelect = (id: string) => {
    setActiveTab(id);
    setMounted((prev) => (prev[id] ? prev : { ...prev, [id]: true }));
    replaceParams({ tab: id === 'service' ? null : id });
  };

  const tabsNode = (
    <Tabs items={tabDefs} active={activeTab} onSelect={handleSelect} label="账号管理分类" />
  );

  return (
    <PageLayout title="账号管理" crumbs={crumbsFor('accounts')}>
      {platformAdmin ? <div className="tabs-rail-mirrored">{tabsNode}</div> : tabsNode}

      <div className="tab-panel embedded-page" role="tabpanel" hidden={activeTab !== 'service'}>
        {mounted.service ? <ServiceAccountsPage embedded /> : null}
      </div>

      <div className="tab-panel embedded-page" role="tabpanel" hidden={activeTab !== 'hr'}>
        {mounted.hr ? <HrLookupCard /> : null}
      </div>

      {platformAdmin ? (
        <div className="tab-panel embedded-page" role="tabpanel" hidden={activeTab !== 'revocations'}>
          {mounted.revocations ? <PersonRevocationsPage embedded /> : null}
        </div>
      ) : null}
    </PageLayout>
  );
}
