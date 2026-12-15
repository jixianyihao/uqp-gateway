import { useEffect, useState } from 'react';
import { WorkspaceHttpError } from '../../api/httpBackend';
import { governanceApi, type ApprovalItem, type EtlReview } from '../../api/lakehouse/governance';
import { Alert, Button, Spinner, Tag } from '../../components';
import { formatDateTime } from '../../lib/format';
import { inspectTaskGraph } from './jobGraph';
import { businessDateError, dateEnabled, describeBusinessDate } from './jobBusinessDate';
import './etlSubmissionReview.css';

type ReadState = { status: 'loading' | 'restricted' | 'invalid' | 'failed' } | { status: 'reviewed'; data: EtlReview };

export function reviewMatches(item: ApprovalItem, data: EtlReview) {
  if (!Array.isArray(data.tasks) || !data.tasks.length || data.tasks.some((task) => !task || typeof task !== 'object')) return false;
  const graph = inspectTaskGraph(data.tasks);
  if (graph.kind === 'invalid' || businessDateError(data.tasks)) return false;
  if ((graph.kind === 'graph' || dateEnabled(data.tasks))
      && (!data.definitionMatches || data.tasks.some((task) => task.status !== 'MATCHED'))) {
    return false;
  }
  return (
    item.kind === 'ETL_RELEASE' &&
    item.id === data.approvalId &&
    item.payload.jobId === data.jobId &&
    /^[a-f0-9]{64}$/i.test(data.payloadSha256) &&
    item.payloadSha256 === data.payloadSha256 &&
    typeof data.definitionMatches === 'boolean' &&
    data.tasks.length === Number(item.payload.taskCount) &&
    data.tasks.every(
      (task, i) =>
        task.index === i + 1 &&
        (task.status === 'MATCHED'
          ? typeof task.readOnly === 'boolean' && typeof task.sql === 'string' && !!task.sql.trim()
          : ['CHANGED', 'UNAVAILABLE'].includes(task.status)),
    )
  );
}

export function useEtlReview(item?: ApprovalItem | null) {
  const [revision, setRevision] = useState(0);
  const key =
    item?.kind === 'ETL_RELEASE'
      ? JSON.stringify([item.tenantId, item.id, item.payloadSha256, item.updatedAt, revision])
      : null;
  const [entry, setEntry] = useState<{ key: string; state: ReadState }>();
  useEffect(() => {
    let active = true;
    setEntry(undefined);
    if (!key || !item) return;
    const finish = (state: ReadState) => {
      if (active) setEntry({ key, state });
    };
    void governanceApi
      .getEtlReview(item.id)
      .then((data) => {
        finish(reviewMatches(item, data) ? { status: 'reviewed', data } : { status: 'invalid' });
      })
      .catch((error) => {
        const code = error instanceof WorkspaceHttpError ? error.status : 0;
        if (code === 403 || code === 404) finish({ status: 'restricted' });
        else if (code === 409) finish({ status: 'invalid' });
        else finish({ status: 'failed' });
      });
    return () => {
      active = false;
    };
  }, [key, item]);
  const state: ReadState = entry?.key === key ? entry.state : { status: 'loading' };
  return {
    state,
    retry: () => setRevision((n) => n + 1),
    pending: !!key && !['reviewed', 'restricted'].includes(state.status),
  };
}

export function EtlSubmissionReview({ item, review }: { item: ApprovalItem; review: ReturnType<typeof useEtlReview> }) {
  const { state, retry } = review;
  const summary = item.payload;
  return (
    <div className="etl-review">
      <div className="etl-review-heading">
        <strong>本次送审内容</strong>
        <span>提交于 {formatDateTime(item.createdAt)}</span>
      </div>
      <p className="etl-review-reason">{item.reason || '申请人未填写说明'}</p>
      {state.status === 'loading' ? (
        <Spinner size={16} label="正在核对送审记录与当前访问权限…" />
      ) : state.status === 'reviewed' && reviewMatches(item, state.data) ? (
        <ReviewDetails data={state.data} />
      ) : (
        <div>
          {state.status === 'restricted' ? (
            <>
              <Alert tone="info" title="仅显示送审摘要">
                作业不可用，或当前身份无法核对全部引用。请通过有权访问的审核渠道复核 SQL。
              </Alert>
              <dl className="etl-facts">
                <div>
                  <dt>作业</dt>
                  <dd>{String(summary.jobId ?? '—')}</dd>
                </div>
                <div>
                  <dt>任务数</dt>
                  <dd>{String(summary.taskCount ?? '—')}</dd>
                </div>
                <div>
                  <dt>排期</dt>
                  <dd>{String(summary.scheduleCron || '手动')}</dd>
                </div>
                <div>
                  <dt>服务主体</dt>
                  <dd>{String(summary.servicePrincipalId ?? '—')}</dd>
                </div>
              </dl>
            </>
          ) : state.status === 'failed' ? (
            <Alert tone="error" title="暂时无法加载送审内容">
              请重新核对后再继续。
            </Alert>
          ) : (
            <Alert tone="error" title="送审版本核对未通过">
              请重新打开审批单，核实作业与版本摘要。
            </Alert>
          )}
          <Button size="small" icon="refresh" onClick={retry}>
            重新核对
          </Button>
        </div>
      )}
      <div className="etl-hash">
        送审 SHA-256 <code>{item.payloadSha256}</code>
      </div>
    </div>
  );
}

function ReviewDetails({ data }: { data: EtlReview }) {
  const matched = data.tasks.filter((t) => t.status === 'MATCHED').length;
  const current = matched === data.tasks.length && data.definitionMatches;
  const graph = current && !!data.tasks[0]?.taskKey;
  const offset = current ? data.tasks[0]?.businessDateOffsetDays : undefined;
  return (
    <>
      <dl className="etl-facts">
        <div>
          <dt>作业 ID</dt>
          <dd>{data.jobId}</dd>
        </div>
        <div>
          <dt>租户服务主体</dt>
          <dd>{data.servicePrincipalId}</dd>
        </div>
        <div>
          <dt>送审排期</dt>
          <dd>{data.scheduleCron ? `${data.scheduleCron} · ${data.timezone}` : '手动触发'}</dd>
        </div>
        <div>
          <dt>超时与重试</dt>
          <dd>
            {data.timeoutSec} 秒 · 最多重试 {data.maxRetries} 次
          </dd>
        </div>
        {data.dagId && (
          <div>
            <dt>Airflow DAG</dt>
            <dd>{data.dagId}</dd>
          </div>
        )}
        {offset !== undefined && (
          <div style={{ gridColumn: '1 / -1' }}>
            <dt>业务日期</dt>
            <dd>{describeBusinessDate(data.timezone, offset)}</dd>
          </div>
        )}
      </dl>
      <div className="etl-review-heading">
        <strong>
          {graph ? '任务依赖' : current ? '任务顺序' : '送审任务'} · {matched}/{data.tasks.length} 个节点内容一致
        </strong>
        <Tag tone={current ? 'success' : 'warning'}>{current ? '与当前作业一致' : '当前定义或节点有变化'}</Tag>
      </div>
      {!current && (
        <Alert tone="warning" title="当前作业与送审内容存在差异">
          排期来自送审记录。仅展示当前仍有权读取、且与送审内容一致的 SQL。无法核对全部内容时隐藏任务依赖和业务日期偏移。
        </Alert>
      )}
      {data.tasks.map((task) => (
        <details key={task.index} open={data.tasks.length <= 3 || task.index === 1} className="etl-task">
          <summary>
            <strong>
              {graph ? <code>{task.taskKey}</code> : task.index} · {task.name || '任务节点'}
            </strong>
            {graph && (
              <span>
                {task.dependsOn?.length ? (
                  <>上游全部成功后执行 · <code>{task.dependsOn.join('、')}</code></>
                ) : '起点'}
              </span>
            )}
            <span>{task.engine}</span>
            {typeof task.readOnly === 'boolean' && (
              <Tag tone={task.readOnly ? 'neutral' : 'warning'}>{task.readOnly ? '只读' : '允许写入'}</Tag>
            )}
            <Tag tone={task.status === 'MATCHED' ? 'success' : 'warning'}>
              {task.status === 'MATCHED' ? '已核对' : task.status === 'CHANGED' ? '已变更' : '无法核对'}
            </Tag>
          </summary>
          <div className="etl-task-meta">
            {task.cid && <span>数据源 {task.cid}</span>}
            <code>{[task.catalog, task.schema].filter(Boolean).join('.')}</code>
            {task.queryId && (
              <span>
                引用查询 <code>{task.queryId}</code>
              </span>
            )}
          </div>
          {task.status === 'MATCHED' ? (
            <pre className="db-sqlblock">{task.sql}</pre>
          ) : (
            <p>此节点不能与当前可读内容逐项核对，已隐藏 SQL。请核查对应的送审版本。</p>
          )}
        </details>
      ))}
      <div className="etl-hash">
        作业定义 SHA-256 <code>{data.definitionSha256}</code>
      </div>
    </>
  );
}
