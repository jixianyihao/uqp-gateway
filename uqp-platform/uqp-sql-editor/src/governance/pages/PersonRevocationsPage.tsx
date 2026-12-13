// 按人吊销：使指定账号此前签发的 Token 立即失效；重新登录后获取的新 Token 仍可使用。

import React, { useCallback, useEffect, useId, useMemo, useState } from 'react';
import { api, ApiError, reportError } from '../api/client';
import { DataTable, type Column } from '../components/DataTable';
import { Field, FormSheet } from '../components/FormFields';
import { Btn, Card, EmptyContent, ErrorBlock, LoadingBlock, Notice, PageLayout } from '../components/Primitives';
import { fmtDateTime, fmtFull } from '../lib/format';
import { crumbsFor } from '../lib/nav';
import { enc } from '../lib/url';
import { confirmAction, effect, openModal, toast, type SheetContext } from '../store/appStore';

interface PersonRevocation {
  account: string;
  revokedBefore?: string | null;
}

interface AddRevocationModalProps {
  sheet: SheetContext;
  onDone: () => void;
}

const AddRevocationModal: React.FC<AddRevocationModalProps> = ({ sheet, onDone }) => {
  const accountId = useId();
  const reasonId = useId();
  const [account, setAccount] = useState('');
  const [reason, setReason] = useState('');
  const [errors, setErrors] = useState<Record<string, string | null>>({});

  const validate = () => {
    const next: Record<string, string | null> = {};
    if (!account.trim()) next.account = '请填写这一项。';
    if (!reason.trim()) next.reason = '请填写这一项。';
    setErrors(next);
    return { fieldErrors: next };
  };

  return (
    <FormSheet
      sheet={sheet}
      kind="modal"
      submitText="吊销"
      busyText="吊销中…"
      danger
      doneText={effect('已吊销')}
      onValidate={validate}
      onApiFieldError={(field, msg) => {
        if (field !== 'account' && field !== 'reason') return false;
        setErrors((prev) => ({ ...prev, [field]: msg }));
        return true;
      }}
      onSubmit={async () => {
        const r = await api.post('/api/v1/person-revocations', {
          account: account.trim(),
          reason: reason.trim(),
        });
        onDone();
        return r;
      }}
    >
      <Field
        name="account"
        label="账号"
        htmlFor={accountId}
        required
        hint="再次吊销会将时间点更新为当前时间"
        error={errors.account}
      >
        <input
          id={accountId}
          type="text"
          className="input"
          placeholder="统一登录账号，例如 alice"
          maxLength={128}
          autoComplete="off"
          spellCheck={false}
          aria-required="true"
          aria-invalid={errors.account ? 'true' : undefined}
          value={account}
          onChange={(e) => {
            setAccount(e.target.value);
            if (errors.account) setErrors((prev) => ({ ...prev, account: null }));
          }}
        />
      </Field>
      <Field name="reason" label="原因" htmlFor={reasonId} required error={errors.reason}>
        <textarea
          id={reasonId}
          className="input"
          rows={2}
          maxLength={255}
          placeholder="例如：Token 疑似泄露 / 人员离职"
          aria-required="true"
          aria-invalid={errors.reason ? 'true' : undefined}
          value={reason}
          onChange={(e) => {
            setReason(e.target.value);
            if (errors.reason) setErrors((prev) => ({ ...prev, reason: null }));
          }}
        />
      </Field>
    </FormSheet>
  );
};

function openAddDialog(reload: () => void): void {
  openModal({
    title: '吊销个人 Token',
    render: (sheet) => <AddRevocationModal sheet={sheet} onDone={reload} />,
  });
}

export default function PersonRevocationsPage({ embedded = false }: { embedded?: boolean }): React.ReactElement {
  const [loaded, setLoaded] = useState(false);
  const [list, setList] = useState<PersonRevocation[]>([]);
  const [err, setErr] = useState<unknown>(null);
  const [kw, setKw] = useState('');

  const load = useCallback(async () => {
    try {
      const d = (await api.get('/api/v1/person-revocations')) as { revocations?: PersonRevocation[] };
      setList(d.revocations || []);
      setErr(null);
      setLoaded(true);
    } catch (e) {
      if (e instanceof ApiError && e.handled) return;
      setErr(e);
    }
  }, []);

  useEffect(() => {
    void load();
  }, [load]);

  const remove = useCallback(
    async (r: PersonRevocation) => {
      const ok = await confirmAction({
        title: `解除 ${r.account} 的 Token 吊销？`,
        message: `解除后，${r.account} 在 ${fmtDateTime(r.revokedBefore)} 前签发且未过期的 Token 将恢复可用。`,
        confirmText: '解除吊销',
      });
      if (!ok) return;
      try {
        await api.del(`/api/v1/person-revocations/${enc(r.account)}`);
        toast(effect('已解除吊销'));
        void load();
      } catch (e) {
        reportError(e);
      }
    },
    [load],
  );

  const sortedRows = useMemo(
    () => [...list].sort((a, b) => String(b.revokedBefore || '').localeCompare(String(a.revokedBefore || ''))),
    [list],
  );

  const trimmedKw = kw.trim().toLowerCase();
  const shown = useMemo(
    () => sortedRows.filter((r) => !trimmedKw || String(r.account || '').toLowerCase().includes(trimmedKw)),
    [sortedRows, trimmedKw],
  );

  const columns: Column<PersonRevocation>[] = useMemo(
    () => [
      {
        label: '账号',
        render: (r) => <span className="strong mono nowrap">{r.account}</span>,
      },
      {
        label: '吊销时间点',
        render: (r) => (
          <span className="nowrap" title={fmtFull(r.revokedBefore)}>
            {fmtDateTime(r.revokedBefore)}
          </span>
        ),
      },
    ],
    [],
  );

  const addBtn = (
    <Btn kind="primary" disabled={!loaded} onClick={() => openAddDialog(() => void load())}>
      吊销个人 Token
    </Btn>
  );

  let content: React.ReactNode;
  if (err && !loaded) {
    content = <ErrorBlock err={err} retry={() => void load()} what="按人吊销列表" />;
  } else if (!loaded) {
    content = <LoadingBlock />;
  } else {
    content = (
      <Card
        title="个人 Token 吊销记录"
        sub="吊销时间点之前签发且未过期的 Token 将被拒绝"
        tipKey={embedded ? 'personRevoke' : undefined}
        actions={embedded ? addBtn : undefined}
        flush
      >
        <div className="pool-toolbar">
          <div className="pool-toolbar-group">
            <span className="pool-toolbar-label">账号</span>
            <input
              type="search"
              className="pool-search"
              placeholder="搜索账号"
              aria-label="按账号筛选吊销记录"
              value={kw}
              onChange={(e) => setKw(e.target.value)}
            />
          </div>
          <div className="pool-toolbar-spacer" />
          <span className="pool-toolbar-count" role="status">
            {`显示 ${shown.length} / ${sortedRows.length} 条记录`}
          </span>
        </div>
        <DataTable
          caption="个人 Token 吊销记录"
          rows={shown}
          rowKey={(r) => r.account}
          empty={<EmptyContent message={trimmedKw ? '没有匹配的账号。' : '当前暂无个人 Token 吊销记录。'} />}
          columns={columns}
          actions={(r) => (
            <Btn
              kind="text-danger"
              ariaLabel={`解除 ${r.account} 的吊销`}
              onClick={() => void remove(r)}
            >
              解除吊销
            </Btn>
          )}
        />
      </Card>
    );
  }

  const reloadErrNotice =
    err && loaded ? (
      <Notice kind="error">
        {`刷新按人吊销列表失败：${err instanceof Error && err.message ? err.message : '请重试。'}`}{' '}
        <Btn kind="text" onClick={() => void load()}>
          重试
        </Btn>
      </Notice>
    ) : null;

  if (embedded) {
    return (
      <div>
        {reloadErrNotice}
        {content}
      </div>
    );
  }

  return (
    <PageLayout
      title="按人吊销"
      tipKey="personRevoke"
      crumbs={crumbsFor('person-revocations')}
      actions={addBtn}
    >
      {reloadErrNotice}
      {content}
    </PageLayout>
  );
}
