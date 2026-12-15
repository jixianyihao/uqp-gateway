import { useMemo, useState } from 'react';
import type { JobTaskDef } from '../../api/lakehouse/engineering';
import { Button, Field, Select, Switch, Input, toast } from '../../components';
import { copyText } from '../../lib/format';
import {
  dateEnabled, dateLiteral, defaultDateOffset, describeBusinessDate, previewBusinessDate, shiftBusinessDate,
} from './jobBusinessDate';

interface Props {
  tasks: JobTaskDef[];
  timezone: string;
  disabled: boolean;
  error: string | null;
  onChange: (offset?: number) => void;
}

const offsets = Array.from({ length: 32 }, (_, days) => ({
  value: String(-days),
  label: days === 0 ? '当天（0）' : days === 1 ? '前一天（-1）' : `前 ${days} 天（-${days}）`,
}));

async function copyLiteral() {
  if (await copyText(dateLiteral).catch(() => false)) toast.success('已复制业务日期字面量');
  else toast.warning('复制失败，请选中日期字面量后手动复制');
}

export function JobBusinessDateFields({ tasks, timezone, disabled, error, onChange }: Props) {
  const enabled = dateEnabled(tasks);
  const hasBinding = tasks.some((task) => task.queryId?.trim());
  const offset = tasks[0]?.businessDateOffsetDays;
  const consistent = Number.isInteger(offset) && offset !== undefined && offset >= -31 && offset <= 0
    && tasks.every((task) => task.businessDateOffsetDays === offset);
  const [example, setExample] = useState<string>();
  const today = useMemo(() => previewBusinessDate(timezone, 0), [timezone]);
  const end = example ?? today;
  const preview = consistent ? shiftBusinessDate(end, offset) : '';

  return (
    <div className="col gap-2" role="group" aria-label="作业业务日期">
      <div className="row gap-2" style={{ flexWrap: 'wrap' }}>
        <Switch checked={enabled} label="启用业务日期" disabled={disabled || (!enabled && hasBinding)}
          onChange={(next) => onChange(next ? defaultDateOffset : undefined)} />
        {!enabled && (
          <span className="db-field__hint">
            {hasBinding ? '绑定已保存查询的作业暂不支持业务日期' :
              tasks.some((task) => task.sql?.includes('${business_date}'))
                ? '当前未启用，SQL 中的业务日期占位符将原样保留'
                : '所有节点共用一个日期，可用于筛选每日分区'}
          </span>
        )}
      </div>
      {enabled && (
        <>
          <div className="row gap-2" style={{ flexWrap: 'wrap', alignItems: 'end' }}>
            <Field label="自然日偏移">
              <Select aria-label="业务日期偏移" options={offsets} value={consistent ? String(offset) : ''}
                placeholder="请选择偏移" disabled={disabled} onChange={(value) => onChange(Number(value))} />
            </Field>
            <Field label={`试算区间结束日（${timezone}）`}>
              <Input aria-label="试算区间结束日" type="date" min="1900-01-01" max="9999-12-31" value={end} disabled={disabled}
                onChange={(e) => setExample(e.target.value)} />
            </Field>
            <Field label="试算结果（不保存）">
              <output aria-live="polite"><code>{preview ? `DATE '${preview}'` : '请选择有效日期'}</code></output>
            </Field>
          </div>
          {consistent && <div className="db-field__hint">{describeBusinessDate(timezone, offset)}</div>}
          <div className="row gap-2" style={{ flexWrap: 'wrap' }}>
            <code style={{ userSelect: 'text' }}>WHERE dt = {dateLiteral}</code>
            <Button size="small" icon="copy" onClick={() => void copyLiteral()}>复制日期字面量</Button>
          </div>
          {error && <div role="alert" className="db-field__error">{error}</div>}
        </>
      )}
    </div>
  );
}
