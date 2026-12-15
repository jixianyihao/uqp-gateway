import { useEffect, useRef, useState } from 'react';
import { lakehouseApi, type GenieSpaceItem, type GenieContext } from '../../api/lakehouseApi';
import { copyText } from '../../lib/format';
import { useAppStore } from '../../store/appStore';
import { WorkspaceHttpError } from '../../api/httpBackend';
import { Button, Field, Input, Spinner, Tag, Textarea, toast } from '../../components';
import { PageBackHeader, safeErrMsg } from './shared';
import { GenieAnswer } from './GenieAnswer';
import { GenieQuerySave } from './GenieQuerySave';
import { GenieBenchmarkPanel } from './GenieBenchmarkPanel';
import { useBenchmark } from './useBenchmark';
import { completeTurn, contextTags, followUps, resolvedTables, starterCards, usesWeekEnd, type Thread } from './genieThread';
import './genieConversation.css';

export function FollowUpActions({ context, onAsk, pending }: {
  context: GenieContext;
  onAsk: (question: string) => void;
  pending: boolean;
}) {
  const [start, setStart] = useState(context.from ?? '');
  const [end, setEnd] = useState(context.to ?? '');
  const week = usesWeekEnd(context);
  const invalid = !!start && !!end && start > end;
  if (!context.metric) return null;
  return (
    <div className="uqp-follow-ups" role="group" aria-label="继续追问">
      {!pending && followUps(context).map((q) => (
        <Button key={q} size="small" onClick={() => onAsk(q)}>{q}</Button>
      ))}
      <details>
        <summary>{week ? '指定周结束日范围' : '指定日期范围'}</summary>
        <form onSubmit={(event) => {
          event.preventDefault();
          if (!start || !end || invalid) return;
          onAsk(start === end ? start : `${start} 至 ${end}`);
        }}>
          <Field label="开始日期">
            <Input type="date" required aria-label="追问开始日期" value={start} max={end || '9999-12-31'}
              onChange={(event) => setStart(event.target.value)} />
          </Field>
          <Field label="结束日期">
            <Input type="date" required aria-label="追问结束日期" value={end} min={start} max="9999-12-31"
              onChange={(event) => setEnd(event.target.value)} />
          </Field>
          <Button size="small" type="submit" disabled={!start || !end || invalid}>按此范围追问</Button>
          {invalid && <span role="alert" className="db-field__error">结束日期不能早于开始日期</span>}
          {week && <span className="db-field__hint">仅统计周结束日落在上述范围内的周报记录。</span>}
        </form>
      </details>
    </div>
  );
}

interface ConversationProps {
  space: GenieSpaceItem;
  onBack: () => void;
  renderStart?: (ask: (question: string) => void) => React.ReactElement;
}

export function GenieConversation(props: ConversationProps) {
  const { space } = props;
  const account = useAppStore(state => state.userAccount);
  const tenant = useAppStore(state => state.tenantId);
  if (!account || tenant !== space.tenantId) return null;
  return <Conversation key={JSON.stringify([tenant, account, space.id])} account={account} {...props} />;
}

function Conversation({ account, space, onBack, renderStart }: ConversationProps & { account: string }) {
  const [opened, setOpened] = useState(false);
  const [thread, setThread] = useState<Thread>({ turns: [] });
  const [question, setQuestion] = useState('');
  const [busy, setBusy] = useState(false);
  const [saveTurn, setSaveTurn] = useState<number | null>(null);
  const request = useRef(0);
  const waiting = useRef(false);
  const latest = useRef<HTMLElement | null>(null);
  const context = thread.clarification ?? thread.confirmed;
  const tags = contextTags(context);
  const starters = starterCards(resolvedTables(space), space.sampleQuestions ?? []);
  const messages = thread.turns;
  const reset = () => {
    request.current++;
    waiting.current = false;
    setSaveTurn(null);
    setThread({ turns: [] });
    setBusy(false);
    setQuestion('');
  };
  useEffect(
    () => () => {
      request.current++;
    },
    [],
  );
  useEffect(() => {
    latest.current?.scrollIntoView({ block: 'start' });
  }, [messages.length, busy]);

  const assessment = useBenchmark(space, () => {
    reset();
    toast.warning('身份、空间或访问权限发生变化。已清除本页对话和评测记录，请重新打开空间。');
    onBack();
  });
  const saveOpen = saveTurn !== null;
  const unavailable = busy || assessment.pending || assessment.open;
  const ask = async (text: string, base?: GenieContext) => {
    const q = text.trim();
    if (!q || waiting.current || saveOpen || assessment.open) return;
    waiting.current = true;
    const id = ++request.current;
    const started = { ...thread, turns: [...thread.turns, { id, question: q, context: base }] };
    setThread(started);
    setQuestion('');
    setBusy(true);
    try {
      const response = await lakehouseApi.askGenie(space.id, q, base);
      if (request.current !== id) return;
      const current = useAppStore.getState();
      if (current.tenantId !== space.tenantId || current.userAccount !== response.account || response.spaceId !== space.id) {
        assessment.invalidate();
        return;
      }
      setThread(completeTurn(started, id, space.id, response));
    } catch (error) {
      if (request.current !== id) return;
      const denied = error instanceof WorkspaceHttpError && [401, 403, 404].includes(error.status);
      if (denied) {
        assessment.invalidate();
        return;
      }
      setThread({
        confirmed: thread.confirmed,
        turns: [
          ...messages,
          {
            id,
            question: q,
            context: base,
            failure: safeErrMsg(error),
          },
        ],
      });
    } finally {
      if (request.current === id) {
        waiting.current = false;
        setBusy(false);
      }
    }
  };
  // 首问和追问走同一条请求路径。仅由用户操作触发，刷新或还原路由不会重发。
  if (renderStart && !opened) {
    return renderStart((text) => {
      if (!text.trim()) return;
      setOpened(true);
      void ask(text);
    });
  }
  const submit = () => void ask(question, context);
  return (
    <div className="db-page uqp-thread" inert={saveOpen || assessment.open}>
      <PageBackHeader
        title={space.name}
        subtitle="只读问数 · 按你的表权限执行 · 离开空间即清空本页对话"
        onBack={onBack}
        actions={
          <div className="row gap-2">
            <Button onClick={assessment.show} disabled={unavailable || saveOpen}>
              问数评测{assessment.count ? ` · ${assessment.count}` : ''}
            </Button>
            <Button icon="plus" onClick={reset} disabled={saveOpen || (!messages.length && !question)}>
              新对话
            </Button>
          </div>
        }
      />
      {assessment.open && <GenieBenchmarkPanel {...assessment.panel} />}
      <div className="db-page__body uqp-thread-body">
        <div className="uqp-thread-layout">
          <section className="lh-pane uqp-thread-panel" aria-label="当前对话">
            <div className="uqp-turns">
              {!messages.length ? (
                <div className="uqp-thread-intro">
                  <Tag tone="accent">{space.engine} · 只读</Tag>
                  <h2>想从这些数据中了解什么？</h2>
                  <p>{space.description || '选择一个问题开始。你可以继续追问时间范围或统计维度。'}</p>
                  <div className="uqp-starters">
                    {starters.map(({ question: q, title, detail }) => (
                      <button type="button" key={q} aria-label={q} onClick={() => void ask(q)}>
                        <span>
                          {title && <strong>{title}</strong>}
                          {q}
                          {detail && <small>{detail}</small>}
                        </span>
                        <span aria-hidden="true">↗</span>
                      </button>
                    ))}
                  </div>
                </div>
              ) : (
                messages.map((turn, index) => {
                  const isLast = index === messages.length - 1;
                  const answer = turn.response;
                  return (
                    <article key={turn.id} ref={isLast ? latest : undefined} className="uqp-turn">
                      <div className="uqp-question">{turn.question}</div>
                      {answer ? (
                        <GenieAnswer
                          message={answer}
                          space={space}
                          busy={busy}
                          onAsk={(q) => void ask(q, answer.analysis?.context)}
                        />
                      ) : turn.failure ? (
                        <div role="alert" className="uqp-ask-error">
                          <p>{turn.failure}</p>
                          <Button
                            size="small"
                            icon="refresh"
                            disabled={busy}
                            onClick={() => void ask(turn.question, turn.context)}
                          >
                            重试本次提问
                          </Button>
                        </div>
                      ) : (
                        <div className="uqp-wait" role="status">
                          <Spinner size={16} label="问题已发送，正在等待问数服务返回…" />
                        </div>
                      )}
                      {answer?.status === 'SUCCEEDED' && answer.engineMode === 'SCHEMA_ENGINE' && (
                        <div className="row gap-2" style={{ flexWrap: 'wrap' }}>
                          <GenieQuerySave turn={turn} space={space} account={account} open={saveTurn === turn.id}
                            busy={unavailable || (saveOpen && saveTurn !== turn.id)} onOpen={() => setSaveTurn(turn.id)}
                            onClose={() => setSaveTurn(null)} onAccessLost={assessment.invalidate} />
                          {!!answer.analysis?.context?.metric && !answer.result?.truncated && (
                            <Button size="small" variant="ghost" disabled={unavailable || saveOpen}
                              title="核对回答后，将问题和本次口径设为个人评测基准"
                              onClick={() => void assessment.capture(turn)}>设为基准</Button>
                          )}
                        </div>
                      )}
                      {isLast && !busy && context && answer?.analysis?.context === context && (
                        <FollowUpActions context={context} pending={answer.status === 'NEEDS_CLARIFICATION'}
                          onAsk={(q) => void ask(q, context)} />
                      )}
                    </article>
                  );
                })
              )}
            </div>
            <div className="uqp-composer">
              {!!tags.length && (
                <div className="uqp-context">
                  <span className="muted">{thread.clarification ? '待确认' : '沿用'}</span>
                  {tags.map((text, i) => (
                    <Tag key={i}>{text}</Tag>
                  ))}
                  <Button variant="ghost" size="small" disabled={busy} onClick={() => setThread({ turns: messages })}>
                    清除条件
                  </Button>
                </div>
              )}
              <div className="uqp-prompt">
                <Textarea
                  aria-label="问数问题"
                  maxLength={2000}
                  rows={2}
                  value={question}
                  placeholder={thread.clarification ? '请补充查询条件，或选择上方的建议'
                    : context?.metric ? `继续追问，例如“${followUps(context)[0] ?? '上周呢？'}”`
                    : '输入问题，Enter 发送，Shift + Enter 换行'}
                  onChange={(e) => setQuestion(e.target.value)}
                  onKeyDown={(e) => {
                    if (e.key === 'Enter' && !e.shiftKey && !e.nativeEvent.isComposing) {
                      e.preventDefault();
                      submit();
                    }
                  }}
                />
                <Button variant="primary" icon="send" disabled={!question.trim() || busy} onClick={submit}>
                  发送
                </Button>
              </div>
            </div>
          </section>
          <aside className="lh-pane uqp-space-detail">
            <div className="lh-pane__head">问数范围</div>
            <div className="lh-pane__body">
              <strong>绑定表 · {space.tables?.length ?? 0}</strong>
              {space.tables?.map((table) => (
                <code key={table}>
                  {table.split('.').map((part, i) => (
                    <span key={i}>
                      {i > 0 && (
                        <>
                          .<wbr />
                        </>
                      )}
                      {part}
                    </span>
                  ))}
                </code>
              ))}
              <p className="muted">空间未配置授权或清空全部授权时，同租户成员默认可见。绑定表不会授予访问权，每次提问和评测都重新检查表权限。</p>
              {space.instructions && (
                <>
                  <strong>业务说明</strong>
                  <p>{space.instructions}</p>
                </>
              )}
              <details className="uqp-connect">
                <summary>在 AresClaw 中问数</summary>
                <p>复制空间 ID，在本机启动原生问数工具。使用同一账号登录后即可提问。</p>
                <code>{space.id}</code>
                <Button
                  size="small"
                  icon="copy"
                  onClick={async () => {
                    if (await copyText(space.id).catch(() => false)) toast.success('已复制问数空间 ID');
                    else toast.error('复制失败，请手动复制空间 ID');
                  }}
                >
                  复制空间 ID
                </Button>
              </details>
              {messages.length > 0 && starters.length > 0 && (
                <>
                  <strong>从新问题开始</strong>
                  <div className="uqp-starters">
                    {starters.map(({ question: q }) => (
                      <button key={q} disabled={busy} onClick={() => void ask(q)}>
                        {q}
                      </button>
                    ))}
                  </div>
                </>
              )}
            </div>
          </aside>
        </div>
      </div>
    </div>
  );
}
