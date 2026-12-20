import { useState } from 'react';
import type { JobItem, JobRunItem, JobTaskRunResult } from '../../api/lakehouse/engineering';
import { Button, Field, Input, Modal, Segmented, type ButtonProps } from '../../components';
import { previewBusinessDate, shiftBusinessDate } from './jobBusinessDate';

export type RunnableJob = Pick<JobItem,
  'id' | 'tenantId' | 'name' | 'timezone' | 'businessDateOffsetDays' | 'runTimezone' | 'runBusinessDateOffsetDays' | 'canRun' | 'parameters'>;

export function runDateSettings(job: RunnableJob) {
  // A published version without an offset has dates disabled, even when the draft enables them.
  return job.runTimezone === undefined
    ? { timezone: job.timezone, offset: job.businessDateOffsetDays }
    : { timezone: job.runTimezone, offset: job.runBusinessDateOffsetDays };
}

export function validBusinessDate(value: string) {
  return typeof value === 'string' && value >= '1900-01-01' && shiftBusinessDate(value, 0) === value;
}

// Old runs have no parameter. A conflicting record must never silently rerun for today's partition.
export function recordedBusinessDate(tasks: Pick<JobTaskRunResult, 'businessDate'>[]): string | null | undefined {
  let result: string | undefined;
  for (const { businessDate } of tasks) {
    if (businessDate === undefined) continue;
    if (!validBusinessDate(businessDate) || (result && result !== businessDate)) return null;
    result = businessDate;
  }
  return result;
}

type RunProps = {
  job?: RunnableJob;
  run?: JobRunItem;
  onRun: (businessDate?: string, parameters?: Record<string, string>) => void;
} & Pick<ButtonProps, 'children' | 'variant' | 'loading' | 'disabled'>;

export function ManualJobRun({ job, run, onRun, children, ...button }: RunProps) {
  const [open, setOpen] = useState(false);
  if (!job?.canRun || (run && (!run.canRun || run.jobId !== job.id || run.tenantId !== job.tenantId))) return null;
  if (run && (run.status === 'QUEUED' || run.status === 'RUNNING' || run.triggerType === 'REPAIR')) return null;
  const original = run && recordedBusinessDate(run.taskResults);
  const { timezone, offset } = runDateSettings(job);
  const declaredParams = job.parameters && Object.keys(job.parameters).length > 0 ? job.parameters : undefined;
  const needsDialog = offset !== undefined || Boolean(declaredParams);
  if (original === null || (original && offset === undefined)) {
    return <span className="db-muted">{original ? '当前作业未启用业务日期' : '原业务日期异常，无法重跑'}</span>;
  }
  const defaultLabel = offset !== undefined ? '选择日期运行' : (declaredParams ? '带参运行' : '立即运行');
  return (
    <>
      <Button
        {...button}
        size="small"
        icon="play"
        onClick={() => (needsDialog ? setOpen(true) : onRun())}
      >
        {children ?? defaultLabel}
      </Button>
      {open && needsDialog && (
        <RunDateDialog
          key={JSON.stringify([timezone, offset, original, declaredParams])}
          name={job.name}
          timezone={timezone}
          offset={offset}
          original={original}
          declaredParams={declaredParams}
          rerun={!!run}
          onClose={() => setOpen(false)}
          onRun={(date, params) => {
            setOpen(false);
            if (!button.disabled && !button.loading) onRun(date, params);
          }}
        />
      )}
    </>
  );
}

export function RunDateDialog({ name, timezone, offset, original, declaredParams, rerun, onClose, onRun }: {
  name: string;
  timezone: string;
  offset?: number;
  original?: string;
  declaredParams?: Record<string, string>;
  rerun: boolean;
  onClose: () => void;
  onRun: (date?: string, parameters?: Record<string, string>) => void;
}) {
  const [mode, setMode] = useState(original ? 'original' : 'default');
  const preview = offset !== undefined ? previewBusinessDate(timezone, offset) : '';
  const [custom, setCustom] = useState(original ?? preview);
  const [paramValues, setParamValues] = useState<Record<string, string>>(() => ({ ...(declaredParams ?? {}) }));
  const date = offset === undefined ? undefined : (mode === 'original' ? original : mode === 'custom' ? custom : undefined);
  const invalid = offset !== undefined && mode !== 'default' && (!date || !validBusinessDate(date));
  const paramKeys = Object.keys(declaredParams ?? {});

  return (
    <Modal
      open
      width={500}
      title={`${rerun ? '重跑' : '运行'} · ${name}`}
      onClose={onClose}
      footer={
        <>
          <Button onClick={onClose}>取消</Button>
          <Button
            variant="primary"
            icon="play"
            disabled={invalid}
            onClick={() => !invalid && onRun(date, paramKeys.length > 0 ? paramValues : undefined)}
          >
            {rerun ? '确认重跑' : '确认运行'}
          </Button>
        </>
      }
    >
      <div className="db-form-stack">
        {offset !== undefined ? (
          <>
            <Field label="本次业务日期">
              <Segmented
                ariaLabel="业务日期来源"
                value={mode}
                options={[
                  ...(original ? [{ value: 'original', label: '沿用原日期' }] : []),
                  { value: 'default', label: '作业默认' },
                  { value: 'custom', label: '指定日期' },
                ]}
                onChange={setMode}
              />
            </Field>
            {mode === 'custom' ? (
              <Field label="指定业务日期" required error={invalid && '请选择 1900 年至 9999 年之间的有效日期'}>
                <Input
                  type="date"
                  aria-label="指定业务日期"
                  min="1900-01-01"
                  max="9999-12-31"
                  value={custom}
                  invalid={invalid}
                  aria-invalid={invalid}
                  onChange={(event) => setCustom(event.target.value)}
                />
              </Field>
            ) : (
              <strong>{mode === 'original' ? original : preview ? `预计 ${preview}` : '由服务端计算'}</strong>
            )}
            <div className="db-muted">
              作业时区 {timezone} · 默认取{offset ? `触发日期前 ${-offset} 天` : '触发当天'}。
              {mode === 'default' ? '实际日期以触发时计算结果为准。' : '指定日期不再应用偏移。'}
              {rerun ? '重跑使用当前生效的作业版本。' : '本次选择不会更改定时计划。'}
            </div>
          </>
        ) : null}

        {paramKeys.length > 0 ? (
          <div className="db-form-stack" style={{ gap: 8 }}>
            <strong style={{ fontSize: 12 }}>运行时作业参数覆盖（仅允许已声明参数）</strong>
            {paramKeys.map((k) => (
              <Field key={k} label={k}>
                <Input
                  value={paramValues[k] ?? ''}
                  placeholder={`默认：${declaredParams?.[k] ?? ''}`}
                  onChange={(e) => setParamValues((prev) => ({ ...prev, [k]: e.target.value }))}
                />
              </Field>
            ))}
          </div>
        ) : null}
      </div>
    </Modal>
  );
}
