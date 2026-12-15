import { useEffect, useRef, useState } from 'react';
import { WorkspaceHttpError } from '../../api/httpBackend';
import type { JobItem, PrepFlowItem, PrepQualityCheck } from '../../api/lakehouse/engineering';
import { Alert, Button, Field, Input, Modal, Tag } from '../../components';
import { jobDraftErrors, type JobDraft } from '../../features/jobs/jobDraft';
import { ScheduleFields } from '../../features/scheduling/ScheduleFields';
import { prepJobDraft, prepJobSourceError, savePrepJob } from './prepJob';
import { prepQualityActions, qualityCondition } from './prepStages';

interface Props {
  flow: PrepFlowItem;
  sql: string;
  qualityChecks?: PrepQualityCheck[];
  onClose: () => void;
  onSaved: (job: JobItem) => void;
}

type JobOptions = Partial<Pick<JobDraft, 'name' | 'scheduleCron' | 'timezone' | 'timeoutSec' | 'maxRetries'>>;

export function PrepJobModal(props: Props) {
  const { flow, sql, qualityChecks, onClose } = props;
  if (flow.canEdit !== true) return null;
  const error = prepJobSourceError(flow, sql, qualityChecks);
  if (error) {
    return (
      <Modal open onClose={onClose} title="无法生成作业" footer={<Button onClick={onClose}>返回流程</Button>}>
        <Alert tone="error">{error}</Alert>
      </Modal>
    );
  }
  return <PrepJobEditor {...props} />;
}

function JobSql({ label, sql }: { label: string; sql: string }) {
  return (
    <pre
      className="db-assistant__sql"
      tabIndex={0}
      aria-label={label}
      style={{ maxHeight: 216, overflow: 'auto', overflowWrap: 'anywhere', fontSize: 12 }}
    >
      {sql}
    </pre>
  );
}

function PrepJobEditor({ flow, sql, qualityChecks = [], onClose, onSaved }: Props) {
  const [options, setOptions] = useState<JobOptions>({});
  const draft = { ...prepJobDraft(flow, sql, qualityChecks), ...options };
  const [saving, setSaving] = useState(false);
  const [failure, setFailure] = useState<{ message: string; uncertain: boolean }>();
  const submitted = useRef(false);
  const active = useRef(false);
  useEffect(() => {
    active.current = true;
    return () => {
      active.current = false;
    };
  }, []);

  const errors = jobDraftErrors(draft);
  const rules = flow.steps.flatMap((step, i) => step.type === 'QUALITY' ? [{ step, number: i + 1 }] : []);
  const blocked = saving || Boolean(failure?.uncertain);
  const invalid = Object.values(errors).some(Boolean);
  const source = [flow.sourceCatalog, flow.sourceSchema, flow.sourceTable].filter(Boolean).join('.');
  const limits = flow.steps.flatMap((step, i) => (step.type === 'LIMIT' ? [`第 ${i + 1} 步`] : []));
  const change = (patch: JobOptions) => {
    setOptions((current) => ({ ...current, ...patch }));
    setFailure(undefined);
  };

  const save = async () => {
    if (invalid || blocked || submitted.current) return;
    submitted.current = true;
    setSaving(true);
    setFailure(undefined);
    let job: JobItem;
    try {
      job = await savePrepJob(draft);
    } catch (err) {
      // A lost POST response does not mean the server rolled back the insert.
      const uncertain = !(
        err instanceof WorkspaceHttpError &&
        err.status >= 400 &&
        err.status < 500 &&
        err.status !== 408
      );
      submitted.current = uncertain;
      if (active.current) {
        setFailure({ message: err instanceof Error ? err.message : '保存请求未完成。', uncertain });
        setSaving(false);
      }
      return;
    }
    if (active.current) onSaved(job);
  };

  return (
    <Modal
      open
      title="将数据准备流程保存为作业"
      width={740}
      hideClose={saving}
      onClose={() => {
        if (!saving) onClose();
      }}
      footer={
        <>
          <Button disabled={saving} onClick={onClose}>
            {failure?.uncertain ? '关闭' : '取消'}
          </Button>
          <Button
            variant="primary"
            icon="save"
            loading={saving}
            disabled={blocked || invalid}
            onClick={() => void save()}
          >
            保存作业草稿
          </Button>
        </>
      }
    >
      <div className="db-form-stack">
        <Field label="作业名称" required error={errors.name}>
          <Input
            aria-label="作业名称"
            value={draft.name}
            maxLength={200}
            disabled={blocked}
            onChange={(e) => change({ name: e.target.value })}
          />
        </Field>
        <div className="col gap-1" style={{ overflowWrap: 'anywhere' }}>
          <div className="row gap-2" style={{ flexWrap: 'wrap' }}>
            <Tag tone="accent">{flow.sourceEngine}</Tag>
            <span>数据源 {flow.sourceCid}</span>
            <code>{source}</code>
          </div>
          <div className="muted">
            来自「{flow.name}」，共 {flow.steps.length} 步。后续修改流程不会自动更新作业。
          </div>
        </div>
        {errors.tasks && <Alert tone="error">{errors.tasks}</Alert>}
        {qualityChecks.length > 0 && (
          <section aria-label="质量检查与结果依赖" className="db-form-stack" style={{ overflowWrap: 'anywhere' }}>
            <div>
              <strong>执行顺序 · {qualityChecks.length} 项质量检查和 1 个结果节点</strong>
              <div className="db-field__hint">每条规则单独查询。仅当上游成功时，才执行下一个节点。</div>
              <div className="db-field__hint">
                绑定已保存的流程 <code>{flow.id}</code>。提交发布时会重新编译核对。作业中的 SQL、数据源和依赖将锁定，
                如需调整，请回到数据准备修改流程并重新生成作业。
              </div>
            </div>
            {qualityChecks.map((check, index) => {
              const task = draft.tasks[index];
              const rule = rules[index];
              return (
                <div key={check.ruleKey} className="col gap-1">
                  <div className="row gap-2" style={{ flexWrap: 'wrap' }}>
                    <strong>第 {rule.number} 步 · {check.ruleKey}</strong>
                    <Tag tone={check.action === 'FAIL' ? 'danger' : check.action === 'DROP' ? 'warning' : 'neutral'}>
                      {prepQualityActions[check.action]} · {check.action}
                    </Tag>
                    <code>{qualityCondition(rule.step)}</code>
                  </div>
                  <div className="db-field__hint">
                    节点 <code>{task.taskKey}</code> · {task.dependsOn?.length ? <>上游 <code>{task.dependsOn[0]}</code></> : '起点'}
                  </div>
                  <details>
                    <summary style={{ cursor: 'pointer' }}>查看检查 SQL</summary>
                    <JobSql label={`${check.ruleKey} 检查 SQL`} sql={check.sql} />
                  </details>
                </div>
              );
            })}
            <div>
              <strong>结果节点 <code>{draft.tasks.at(-1)?.taskKey}</code></strong>
              <span className="db-field__hint"> · 上游 <code>{draft.tasks.at(-1)?.dependsOn?.[0]}</code></span>
            </div>
          </section>
        )}
        <Field
          label="作业 SQL 全文（只读）"
          hint={limits.length ? `保留${limits.join('、')}设置的 LIMIT，行数以 SQL 为准。` : '不追加预览时的行数限制。'}
        >
          <JobSql label="作业 SQL 全文" sql={sql} />
        </Field>
        <ScheduleFields
          cron={draft.scheduleCron}
          timezone={draft.timezone}
          disabled={blocked}
          onChange={(scheduleCron, timezone) => change({ scheduleCron, timezone })}
        />
        <div className="db-form-grid">
          <Field label="超时（秒）" hint="10 到 3600 秒" error={errors.timeoutSec}>
            <Input
              aria-label="超时秒数"
              type="number"
              min={10}
              max={3600}
              value={draft.timeoutSec}
              disabled={blocked}
              onChange={(e) => change({ timeoutSec: e.target.value })}
            />
          </Field>
          <Field label="最大重试次数" hint="0 到 5 次，0 表示不重试" error={errors.maxRetries}>
            <Input
              aria-label="最大重试次数"
              type="number"
              min={0}
              max={5}
              value={draft.maxRetries}
              disabled={blocked}
              onChange={(e) => change({ maxRetries: e.target.value })}
            />
          </Field>
        </div>
        <Alert tone="info" title="此作业只查询数据，不创建或写入结果表">
          保存为停用草稿，不会运行或发布。定时作业请先在「作业调度」中启用计划，再提交生产审核。审核通过并由 Airflow 加载后生效。
        </Alert>
        {failure && (
          <Alert tone="error" title={failure.uncertain ? '暂时无法确认作业是否已保存' : '未能保存作业'}>
            {failure.message} {failure.uncertain && '请先到「作业调度」核对作业，避免重复创建。'}
          </Alert>
        )}
      </div>
    </Modal>
  );
}
