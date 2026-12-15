import { useEffect, useState } from 'react';
import { engineeringApi, type JobItem, type JobTaskDef } from '../../api/lakehouse/engineering';
import { enc, lhRequest } from '../../api/lakehouse/http';
import { Tag } from '../../components';
import { formatDateTime } from '../../lib/format';
import { buildRouteHash } from '../../lib/router';
import { prepQualityActions } from '../../pages/lakehouse/prepStages';
import { qualityGraphError } from './jobDraft';
import { inspectTaskGraph } from './jobGraph';
import { businessDateError, describeBusinessDate } from './jobBusinessDate';
import './release-job-summary.css';

function releaseError(job: JobItem) {
  const graph = inspectTaskGraph(job.tasks);
  if (graph.kind === 'invalid') return graph.error;
  if (job.businessDateOffsetDays !== undefined && job.businessDateOffsetDays !== job.tasks[0]?.businessDateOffsetDays) {
    return '作业与节点的业务日期偏移不一致，请重新核对';
  }
  return qualityGraphError(job.tasks) ?? businessDateError(job.tasks);
}

export async function loadReleaseJob(id: string, tenantId: string) {
  const job = await engineeringApi.getJob(id);
  if (job.id !== id || job.tenantId !== tenantId || job.canEdit !== true || job.canRun !== true) {
    throw new Error('作业或发布权限已变化，请刷新作业列表后重新核对');
  }
  if (!Array.isArray(job.tasks) || !job.tasks.length) throw new Error('未获取到可供核对的作业任务');
  const error = releaseError(job);
  if (error) throw new Error(error);
  return job;
}

type QueryDefinition = Pick<JobTaskDef, 'sql' | 'engine' | 'cid' | 'catalog' | 'schema'> & {
  id: string;
  tenantId: string;
};

export async function loadTaskReference(task: JobTaskDef, tenantId: string): Promise<JobTaskDef> {
  const id = task.queryId?.trim();
  if (!id || id === '.' || id === '..' || task.sql?.trim()) throw new Error('任务未使用引用查询的 SQL');
  const saved = await lhRequest<QueryDefinition>('GET', `/ws/api/v1/queries/${enc(id)}`);
  if (saved.id !== id || saved.tenantId !== tenantId || !saved.sql?.trim()) {
    throw new Error('未能核对当前租户的引用查询');
  }
  // JobTaskPreflight uses the saved engine but only fills absent source fields.
  return {
    ...task,
    sql: saved.sql,
    engine: saved.engine?.trim() || task.engine,
    cid: task.cid?.trim() || saved.cid,
    catalog: task.catalog?.trim() || saved.catalog,
    schema: task.schema?.trim() || saved.schema,
  };
}

function TaskSource({ task }: { task: JobTaskDef }) {
  const source = [task.catalog, task.schema].filter(Boolean).join('.');
  return (
    <div className="release-review__source">
      <strong>{task.engine?.trim().toUpperCase() || 'TRINO'}</strong>
      <span>{task.cid?.trim() ? `数据源 CID ${task.cid}` : '未指定数据源编号'}</span>
      {source && <code>{source}</code>}
    </div>
  );
}

function QuerySql({ task, tenantId, onUnavailable }: {
  task: JobTaskDef;
  tenantId: string;
  onUnavailable?: () => void;
}) {
  const [definition, setDefinition] = useState<JobTaskDef | null>(null);
  const [failed, setFailed] = useState(false);
  useEffect(() => {
    let active = true;
    void loadTaskReference(task, tenantId).then(
      (result) => { if (active) setDefinition(result); },
      () => {
        if (!active) return;
        setFailed(true);
        onUnavailable?.();
      },
    );
    return () => { active = false; };
  }, [task, tenantId, onUnavailable]);
  if (failed) return <div role="alert">无法读取当前引用查询，请核对访问权限后重新打开送审窗口。</div>;
  if (!definition) return <div role="status">正在读取已保存查询…</div>;
  return (
    <>
      <TaskSource task={definition} />
      <pre className="db-sqlblock"><code>{definition.sql}</code></pre>
    </>
  );
}

function ReleaseTask({ task, index, tenantId, onUnavailable }: {
  task: JobTaskDef;
  index: number;
  tenantId: string;
  onUnavailable?: () => void;
}) {
  const [expanded, setExpanded] = useState(false);
  const queryId = task.queryId?.trim();
  const reference = queryId && !task.sql?.trim();
  return (
    <li>
      <div className="release-review__title">
        <strong>
          {task.taskKey ? <code>{task.taskKey}</code> : index + 1} · {task.name?.trim() || `任务-${index + 1}`}
        </strong>
        {task.readOnly === false ? <Tag tone="warning">允许写入</Tag> : <Tag>只读</Tag>}
      </div>
      {task.taskKey && (
        <div className="release-review__source">
          {task.dependsOn?.length ? (
            <>上游全部成功后执行 · <code>{task.dependsOn.join('、')}</code></>
          ) : '起点'}
        </div>
      )}
      {task.qualitySource && (
        <div className="release-review__source">
          流程 <code>{task.qualitySource.flowId}</code> · 质量规则 <code>{task.qualitySource.ruleKey}</code>
          <Tag>{prepQualityActions[task.qualitySource.policy]} · {task.qualitySource.policy}</Tag>
        </div>
      )}
      {queryId && (
        <div className="release-review__source">
          <a href={buildRouteHash('queries', { id: queryId })} target="_blank" rel="noopener noreferrer">
            引用查询 <code>{queryId}</code> ↗
          </a>
          <span>{reference ? '沿用查询的 SQL 和引擎，展开后核对数据源' : '保留查询绑定，使用本节点 SQL'}</span>
        </div>
      )}
      {reference ? (
        <details onToggle={(e) => setExpanded(e.currentTarget.open)}>
          <summary>查看引用 SQL</summary>
          {expanded && <QuerySql task={task} tenantId={tenantId} onUnavailable={onUnavailable} />}
        </details>
      ) : (
        <>
          <TaskSource task={task} />
          {task.sql?.trim() ? (
            <details open={index === 0}>
              <summary>节点 SQL</summary>
              <pre className="db-sqlblock"><code>{task.sql}</code></pre>
            </details>
          ) : <div role="alert">该节点缺少 SQL 和查询引用，请先编辑作业。</div>}
        </>
      )}
    </li>
  );
}

export function ReleaseJobSummary({ job, onUnavailable }: { job: JobItem; onUnavailable?: () => void }) {
  if (job.canEdit !== true || job.canRun !== true) return null;
  const error = releaseError(job);
  if (error) return <div role="alert">{error}</div>;
  const offset = job.tasks[0]?.businessDateOffsetDays;
  return (
    <section className="release-review" aria-label="送审前核对">
      <div className="release-review__title">
        <strong>当前作业草稿</strong>
        <span>更新于 {formatDateTime(job.updatedAt)}</span>
      </div>
      <p>提交时会重新读取作业和引用查询。请以送审回执中的实际版本为准。</p>
      <dl>
        <div><dt>作业 ID</dt><dd><code>{job.id}</code></dd></div>
        <div><dt>触发计划</dt><dd>
          {job.scheduleCron?.trim() ? <code>{job.scheduleCron}</code> : '手动触发'}
          {' · '}{job.timezone || '未设置时区'}{' · '}{job.enabled ? '已启用' : '已暂停'}
        </dd></div>
        <div><dt>超时设置</dt><dd>{job.timeoutSec} 秒</dd></div>
        <div><dt>最大重试</dt><dd>{job.maxRetries} 次</dd></div>
        {offset !== undefined && (
          <div style={{ gridColumn: '1 / -1' }}><dt>业务日期</dt><dd>{describeBusinessDate(job.timezone, offset)}</dd></div>
        )}
      </dl>
      <strong>{job.tasks[0]?.taskKey ? '按依赖执行的任务' : '按顺序执行的任务'}（{job.tasks.length}）</strong>
      <ol>
        {job.tasks.map((task, index) => (
          <ReleaseTask key={index} index={index} task={task} tenantId={job.tenantId} onUnavailable={onUnavailable} />
        ))}
      </ol>
    </section>
  );
}
