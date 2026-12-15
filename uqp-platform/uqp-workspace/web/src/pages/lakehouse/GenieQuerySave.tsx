import { useEffect, useRef, useState } from 'react';
import { WorkspaceHttpError } from '../../api/httpBackend';
import { lakehouseApi, type GenieQueryReceipt, type GenieQueryRequest, type GenieSpaceItem } from '../../api/lakehouseApi';
import { Alert, Button, Field, Input, Modal, Tag } from '../../components';
import { useAppStore } from '../../store/appStore';
import { contextTags, type Turn } from './genieThread';

type Source = Pick<GenieSpaceItem, 'id' | 'tenantId'>;

function requestKey() {
  // randomUUID only exists on secure origins. Private HTTP deployments still have getRandomValues.
  if (globalThis.crypto?.randomUUID) return globalThis.crypto.randomUUID();
  const bytes = globalThis.crypto.getRandomValues(new Uint8Array(16));
  bytes[6] = (bytes[6] & 0x0f) | 0x40;
  bytes[8] = (bytes[8] & 0x3f) | 0x80;
  const hex = Array.from(bytes, (byte) => byte.toString(16).padStart(2, '0')).join('');
  return [hex.slice(0, 8), hex.slice(8, 12), hex.slice(12, 16), hex.slice(16, 20), hex.slice(20)].join('-');
}

function savableFingerprint(turn: Turn, space: Source, account: string) {
  const answer = turn.response;
  if (!account || !space.tenantId || !space.id || !answer || answer.account !== account || answer.spaceId !== space.id
    || !turn.question.trim() || turn.question !== answer.question || answer.status !== 'SUCCEEDED'
    || answer.engineMode !== 'SCHEMA_ENGINE' || answer.errorMessage || !answer.generatedSql?.trim()
    || typeof answer.queryFingerprint !== 'string' || !/^[a-f0-9]{64}$/.test(answer.queryFingerprint)) return;
  return answer.queryFingerprint;
}

function queryNameError(name: string) {
  if (/\p{Cc}/u.test(name)) return '名称不能含有控制字符';
  const length = Array.from(name.trim()).length;
  return length >= 1 && length <= 100 ? '' : '请输入 1 到 100 字的查询名称';
}

export function prepareQuerySave(turn: Turn, space: Source, account: string, name: string): GenieQueryRequest | undefined {
  const queryFingerprint = savableFingerprint(turn, space, account);
  if (!queryFingerprint || queryNameError(name)) return;
  // Replay the question's input, never the context inferred by this answer or SQL supplied by the client.
  const { table, metric, dateColumn, from, to, groupBy } = turn.context ?? {};
  return {
    expectedAccount: account, expectedTenantId: space.tenantId, question: turn.question,
    context: turn.context && { table, metric, dateColumn, from, to, groupBy: groupBy?.slice() },
    name: name.trim(), queryFingerprint, requestKey: requestKey(),
  };
}

type SaveResult =
  | { status: 'saved'; receipt: GenieQueryReceipt }
  | { status: 'denied' | 'unknown' | 'stale' }
  | { status: 'rejected'; message: string };

export async function submitQuerySave(spaceId: string, body: GenieQueryRequest, current: () => boolean): Promise<SaveResult> {
  if (!current()) return { status: 'stale' };
  try {
    const receipt = await lakehouseApi.saveGenieQuery(spaceId, body);
    if (!current()) return { status: 'stale' };
    if (receipt.owner && receipt.owner !== body.expectedAccount) return { status: 'denied' };
    if (!receipt.owner || typeof receipt.id !== 'string' || !/^qry-[a-f0-9]{12}$/.test(receipt.id)
      || receipt.name !== body.name || typeof receipt.created !== 'boolean') return { status: 'unknown' };
    return { status: 'saved', receipt };
  } catch (error) {
    if (!current()) return { status: 'stale' };
    if (error instanceof WorkspaceHttpError) {
      if ([401, 403, 404].includes(error.status)) return { status: 'denied' };
      if (error.status >= 400 && error.status < 500 && error.status !== 408) {
        return { status: 'rejected', message: error.status === 409
          ? '无法匹配原回答或保存记录。请先检查已保存查询，必要时重新提问。'
          : '保存未通过，请检查查询名称和问数条件后再试。' };
      }
    }
    return { status: 'unknown' };
  }
}

interface Props {
  turn: Turn;
  space: Source;
  account: string;
  busy: boolean;
  open: boolean;
  onOpen: () => void;
  onClose: () => void;
  onAccessLost: () => void;
}

export function GenieQuerySave({ turn, space, account, busy, open, onOpen, onClose, onAccessLost }: Props) {
  const [name, setName] = useState(() => {
    const context = turn.response?.analysis?.context;
    const label = context?.metric ? contextTags({ ...context, table: undefined }).join(' · ') : turn.question;
    return Array.from(label.trim().replace(/\s+/g, ' ')).slice(0, 100).join('');
  });
  const [receipt, setReceipt] = useState<GenieQueryReceipt>();
  const [retry, setRetry] = useState<GenieQueryRequest>();
  const [error, setError] = useState('');
  const [sending, setSending] = useState(false);
  const lock = useRef(false);
  const alive = useRef(false);
  useEffect(() => {
    alive.current = true;
    return () => { alive.current = false; };
  }, []);
  if (!savableFingerprint(turn, space, account)) return null;
  const current = () => {
    const state = useAppStore.getState();
    return alive.current && state.userAccount === account && state.tenantId === space.tenantId;
  };
  if (receipt) return (
    <>
      <Tag tone="success">已保存为个人查询</Tag>
      <Button size="small" variant="link" disabled={busy} title={receipt.name}
        onClick={() => { if (current()) useAppStore.getState().navigate('queries', { id: receipt.id }); }}>
        查看已保存查询
      </Button>
    </>
  );

  const nameError = queryNameError(name);
  const close = () => {
    if (lock.current) return;
    setError('');
    onClose();
  };
  const confirm = async () => {
    if (!open || busy || lock.current || nameError || !current()) return;
    let body: GenieQueryRequest | undefined;
    try {
      body = retry ?? prepareQuerySave(turn, space, account, name);
    } catch {
      setError('无法生成保存请求标识，请使用支持安全随机数的浏览器。');
      return;
    }
    if (!body) return;
    lock.current = true;
    setSending(true);
    setError('');
    const result = await submitQuerySave(space.id, body, current);
    if (!current() || result.status === 'stale') return;
    if (result.status === 'denied') {
      onAccessLost();
      return;
    }
    setSending(false);
    if (result.status === 'saved') {
      setReceipt(result.receipt);
      onClose();
      void useAppStore.getState().refreshSavedQueries();
      return;
    }
    lock.current = false;
    if (result.status === 'rejected') setError(result.message);
    else setRetry(body);
  };

  return (
    <>
      <Button icon="save" size="small" variant="ghost" disabled={busy || open}
        onClick={() => { if (current()) onOpen(); }}>{retry ? '核对保存结果' : '保存为个人查询'}</Button>
      {open && (
        <Modal open width={680} title="保存为个人查询" hideClose={sending} onClose={close}
          footer={<>
            <Button disabled={sending} onClick={close}>{retry ? '稍后核对' : '取消'}</Button>
            <Button variant="primary" loading={sending} disabled={sending || !!nameError || busy}
              onClick={() => void confirm()}>{retry ? '用原请求重试' : '确认保存'}</Button>
          </>}>
          <div className="db-form-stack">
            <Field label="查询名称" required hint="去掉首尾空格后最多 100 字" error={nameError}>
              <Input aria-label="查询名称" value={retry?.name ?? name} disabled={!!retry || sending}
                onChange={(event) => { setName(event.target.value); setError(''); }} />
            </Field>
            <Field label="本次生成的 SQL" hint="保留 SQL 中的查询条件，后续执行时仍需通过数据权限检查。">
              <pre className="db-sqlblock">{turn.response?.generatedSql}</pre>
            </Field>
            <div>保存到个人查询，不自动共享，不会再次执行。租户管理员仍可按权限查看。</div>
            {retry && <Alert tone="warning">尚未收到有效回执，可能已保存。请用原请求重试，避免重复创建。离开对话前请核对保存结果。</Alert>}
            {error && <Alert tone="error">{error}</Alert>}
          </div>
        </Modal>
      )}
    </>
  );
}
