import { useEffect, useRef, useState } from 'react';
import { WorkspaceHttpError } from '../../api/httpBackend';
import type { JobItem, PrepFlowItem } from '../../api/lakehouse/engineering';
import { Alert, Button, Field, Input, Modal, Tag } from '../../components';
import { jobDraftErrors, type JobDraft } from '../../features/jobs/jobDraft';
import { ScheduleFields } from '../../features/scheduling/ScheduleFields';
import { prepJobDraft, prepJobSourceError, savePrepJob } from './prepJob';

interface Props {
  flow: PrepFlowItem;
  sql: string;
  onClose: () => void;
  onSaved: (job: JobItem) => void;
}

type JobOptions = Partial<Pick<JobDraft, 'name' | 'scheduleCron' | 'timezone' | 'timeoutSec' | 'maxRetries'>>;

export function PrepJobModal({ flow, sql, onClose, onSaved }: Props) {
  const [options, setOptions] = useState<JobOptions>({});
  const draft = { ...prepJobDraft(flow, sql), ...options };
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
  const sourceError = prepJobSourceError(flow, sql);
  const blocked = saving || Boolean(failure?.uncertain);
  const invalid = !!sourceError || Object.values(errors).some(Boolean);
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
        {sourceError && <Alert tone="error">{sourceError}</Alert>}
        <Field
          label="作业 SQL 全文（只读）"
          hint={limits.length ? `保留${limits.join('、')}设置的 LIMIT，行数以 SQL 为准。` : '不追加预览时的行数限制。'}
        >
          <pre
            className="db-assistant__sql"
            tabIndex={0}
            aria-label="作业 SQL 全文"
            style={{ maxHeight: 216, overflow: 'auto', overflowWrap: 'anywhere', fontSize: 12 }}
          >
            {sql}
          </pre>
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
