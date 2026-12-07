// 入口允许网段：默认展示统一查询网关允许网段；独立在线入口网段收口于高级选项折叠区。

import React, { useCallback, useEffect, useId, useState } from 'react';
import { api, ApiError, reportError } from '../api/client';
import { DataTable } from '../components/DataTable';
import { Field, FormSheet } from '../components/FormFields';
import {
  ActionButton,
  Btn,
  Card,
  EmptyContent,
  ErrorBlock,
  LoadingBlock,
  Notice,
  PageLayout,
  Status,
} from '../components/Primitives';
import { crumbsFor } from '../lib/nav';
import { query } from '../lib/url';
import { confirmAction, effect, openModal, toast, type SheetContext } from '../store/appStore';

interface EntryDef {
  entry: 'analytic' | 'serving';
  title: string;
  tip: string;
}

const ANALYTIC_ENTRY: EntryDef = { entry: 'analytic', title: '查询网关允许网段', tip: 'analyticEntry' };
const SERVING_ENTRY: EntryDef = { entry: 'serving', title: '在线入口允许网段', tip: 'servingEntry' };
const ENTRIES: readonly EntryDef[] = [ANALYTIC_ENTRY, SERVING_ENTRY];

const OPEN_ALL = new Set(['0.0.0.0/0', '::/0']);

function isIPv4(s: string): boolean {
  const parts = s.split('.');
  return parts.length === 4 && parts.every((p) => /^\d{1,3}$/.test(p) && Number(p) <= 255);
}

function isIPv6(s: string): boolean {
  if (!/^[0-9a-fA-F:.]+$/.test(s) || !s.includes(':')) return false;
  const doubles = s.split('::').length - 1;
  if (doubles > 1) return false;
  const groups = s.split(':').filter((g) => g !== '');
  if (groups.some((g) => !/^[0-9a-fA-F]{1,4}$/.test(g) && !isIPv4(g))) return false;
  return doubles === 1 ? groups.length < 8 : groups.length === 8 || (groups.length === 7 && isIPv4(groups[6]));
}

/** 只查格式；规范化交给服务端。 */
export function checkCidr(s: string): string | null {
  const m = /^([^/\s]+)\/(\d{1,3})$/.exec(s);
  if (!m) return '请写成“地址/前缀长度”，比如 10.20.0.0/16；单个地址写 /32。';
  const [, ip, lenText] = m;
  const len = Number(lenText);
  if (ip.includes(':')) {
    if (!isIPv6(ip)) return 'IPv6 地址格式不对，比如 fd00::/8。';
    if (len > 128) return 'IPv6 的前缀长度最大是 128。';
  } else {
    if (!isIPv4(ip)) return 'IPv4 地址格式不对：四段数字，每段 0–255。';
    if (len > 32) return 'IPv4 的前缀长度最大是 32。';
  }
  return null;
}

type NetworkLists = Record<string, string[]>;

interface AddNetworkModalProps {
  sheet: SheetContext;
  lists: NetworkLists;
  defaultEntry: 'analytic' | 'serving';
  onDone: () => void;
}

const AddNetworkModal: React.FC<AddNetworkModalProps> = ({ sheet, lists, defaultEntry, onDone }) => {
  const cidrId = useId();
  const entry = defaultEntry;
  const [cidr, setCidr] = useState('');
  const [errors, setErrors] = useState<Record<string, string | null>>({});

  const validate = () => {
    const trimmed = cidr.trim();
    const next: Record<string, string | null> = {};
    if (!trimmed) {
      next.cidr = '请填写这一项。';
    } else {
      const fmtErr = checkCidr(trimmed);
      if (fmtErr) next.cidr = fmtErr;
      else if ((lists[entry] || []).includes(trimmed)) next.cidr = '这个网段已经在列表里了。';
    }
    setErrors(next);
    return { fieldErrors: next };
  };

  return (
    <FormSheet
      sheet={sheet}
      kind="modal"
      submitText="添加"
      doneText={effect('已添加')}
      fieldForCode={{ BAD_REQUEST: 'cidr', VALIDATION_FAILED: 'cidr', ALREADY_EXISTS: 'cidr' }}
      onValidate={validate}
      onApiFieldError={(field, msg) => {
        if (field !== 'entry' && field !== 'cidr') return false;
        setErrors((prev) => ({ ...prev, [field]: msg }));
        return true;
      }}
      onSubmit={async () => {
        await api.post('/api/v1/allowed-networks', { entry, cidr: cidr.trim() });
        onDone();
      }}
    >
      <Field
        name="cidr"
        label="网段"
        htmlFor={cidrId}
        required
        hint="单个地址写 /32"
        error={errors.cidr}
      >
        <input
          id={cidrId}
          type="text"
          className="input"
          placeholder="10.20.0.0/16"
          maxLength={64}
          autoComplete="off"
          spellCheck={false}
          aria-required="true"
          aria-invalid={errors.cidr ? 'true' : undefined}
          value={cidr}
          onChange={(e) => {
            setCidr(e.target.value);
            if (errors.cidr) setErrors((prev) => ({ ...prev, cidr: null }));
          }}
        />
      </Field>
    </FormSheet>
  );
};

function openAddDialog(
  lists: NetworkLists,
  reload: () => void,
  defaultEntry: 'analytic' | 'serving' = 'analytic',
): void {
  openModal({
    title: defaultEntry === 'serving' ? '添加在线入口允许网段' : '添加允许网段',
    render: (sheet) => (
      <AddNetworkModal sheet={sheet} lists={lists} defaultEntry={defaultEntry} onDone={reload} />
    ),
  });
}

export default function NetworksPage({ embedded = false }: { embedded?: boolean }): React.ReactElement {
  const [lists, setLists] = useState<NetworkLists | null>(null);
  const [err, setErr] = useState<unknown>(null);

  const load = useCallback(async () => {
    try {
      const d = (await api.get('/api/v1/allowed-networks')) as {
        allowedNetworks?: Array<{ entry: string; cidr: string }>;
      };
      const all = d.allowedNetworks || [];
      const next: NetworkLists = Object.fromEntries(
        ENTRIES.map((e) => [e.entry, all.filter((n) => n.entry === e.entry).map((n) => n.cidr)]),
      );
      setLists(next);
      setErr(null);
    } catch (e) {
      if (e instanceof ApiError && e.handled) return;
      setErr(e);
    }
  }, []);

  useEffect(() => {
    void load();
  }, [load]);

  const removeCidr = useCallback(
    async (s: EntryDef, cidr: string, list: string[]) => {
      const rest = list.filter((c) => c !== cidr);
      let message: string;
      if (rest.some((c) => OPEN_ALL.has(c))) {
        message = `列表中仍存在不限来源的网段，移除后${s.title}将继续不限来源。`;
      } else if (OPEN_ALL.has(cidr)) {
        message = `移除后，仅 ${rest.join('、')} 网段可使用普通 Token 访问${s.title}。`;
      } else {
        message = `移除后，来自 ${cidr} 的普通 Token 将无法访问${s.title}。`;
      }
      const ok = await confirmAction({
        title: `从${s.title}移除 ${cidr}？`,
        message,
        confirmText: '移除',
      });
      if (!ok) return;
      try {
        await api.del(`/api/v1/allowed-networks${query({ entry: s.entry, cidr })}`);
        toast(effect('已移除'));
        void load();
      } catch (e) {
        reportError(e);
      }
    },
    [load],
  );

  const addBtn = (
    <Btn
      kind="primary"
      disabled={!lists}
      onClick={() => lists && openAddDialog(lists, () => void load())}
    >
      添加允许网段
    </Btn>
  );

  let body: React.ReactNode;
  if (err && !lists) {
    body = <ErrorBlock err={err} retry={() => void load()} what="入口允许网段" />;
  } else if (!lists) {
    body = <LoadingBlock />;
  } else {
    const renderEntryCard = (s: EntryDef) => {
      const list = lists[s.entry] || [];
      const openAll = list.some((c) => OPEN_ALL.has(c));
      return (
        <Card
          key={s.entry}
          title={s.title}
          tipKey={s.tip}
          actions={
            <Btn
              kind="text"
              onClick={() => openAddDialog(lists, () => void load(), s.entry)}
            >
              添加允许网段
            </Btn>
          }
          flush
        >
          <div className="pool-toolbar">
            <div className="pool-toolbar-group">
              <span className="pool-toolbar-label">已放行网段</span>
              <span className="pool-toolbar-count" role="status">
                {`${list.length} 个`}
              </span>
            </div>
            <div className="pool-toolbar-spacer" />
          </div>
          {openAll && list.length > 1 ? (
            <Notice>当前列表包含不限来源网段，其余网段规则暂不生效。</Notice>
          ) : null}
          <DataTable
            caption={`${s.title}列表`}
            rows={list.map((cidr) => ({ cidr }))}
            rowKey={(r) => r.cidr}
            empty={<EmptyContent message={`列表为空：${s.title}暂不放行任何普通 Token。`} />}
            columns={[
              {
                label: '网段',
                render: (r) => (
                  <>
                    <span className="mono">{r.cidr}</span>
                    {OPEN_ALL.has(r.cidr) ? (
                      <span style={{ marginLeft: '12px' }}>
                        <Status kind="warn">不限来源</Status>
                      </span>
                    ) : null}
                  </>
                ),
              },
            ]}
            actions={(r) => (
              <ActionButton
                label="移除"
                kind="text-danger"
                ariaLabel={`从${s.title}移除 ${r.cidr}`}
                disabled={list.length <= 1 ? '最后一个网段不能移除，先添加新的再移除' : null}
                onClick={() => void removeCidr(s, r.cidr, list)}
              />
            )}
          />
        </Card>
      );
    };

    const servingCount = (lists.serving || []).length;
    body = (
      <div className="pool-overview-stack">
        {renderEntryCard(ANALYTIC_ENTRY)}
        <details className="adv-details">
          <summary>{`高级选项：独立在线入口允许网段（可选${servingCount ? ` · 已配 ${servingCount} 个` : ''}）`}</summary>
          <div className="adv-body">{renderEntryCard(SERVING_ENTRY)}</div>
        </details>
      </div>
    );
  }

  const reloadErrNotice =
    err && lists ? (
      <Notice kind="error">
        {`刷新入口允许网段失败：${err instanceof Error && err.message ? err.message : '请重试。'}`}{' '}
        <Btn kind="text" onClick={() => void load()}>
          重试
        </Btn>
      </Notice>
    ) : null;

  if (embedded) {
    return (
      <div>
        {reloadErrNotice}
        {body}
      </div>
    );
  }

  return (
    <PageLayout
      title="入口允许网段"
      desc="普通 Token 仅允许从以下来源网段访问入口。"
      crumbs={crumbsFor('networks')}
      actions={addBtn}
    >
      {reloadErrNotice}
      {body}
    </PageLayout>
  );
}
