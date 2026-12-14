import { useEffect, useMemo, useState } from 'react';
import { Combobox } from '../../components/Combobox';
import { Field, Input, Select } from '../../components/Input';
import { presets, scheduleError, simpleCron, simpleSchedule, upcomingRuns, type SimpleSchedule } from './cron';
import './scheduling.css';

interface Props {
  cron: string;
  timezone: string;
  onChange: (cron: string, timezone: string) => void;
  disabled?: boolean;
  allowManual?: boolean;
}

const frequencies = [
  { value: 'hourly', label: '每小时' },
  { value: 'daily', label: '每天' },
  { value: 'weekly', label: '每周' },
  { value: 'monthly', label: '每月' },
  { value: 'advanced', label: '高级 Cron' },
];
const week = ['周一', '周二', '周三', '周四', '周五', '周六', '周日'];
const defaultSchedule: SimpleSchedule = { frequency: 'daily', hour: 8, minute: 0, weekdays: [1], monthDay: 1 };
const zones = new Set([
  'Asia/Shanghai',
  'UTC',
  'Asia/Singapore',
  'Asia/Tokyo',
  ...(Intl.supportedValuesOf?.('timeZone') ?? []),
]);
const zoneOptions = [...zones].map((value) => ({ value, label: value }));
const hours = Array.from({ length: 24 }, (_, i) => ({ value: String(i), label: String(i).padStart(2, '0') }));
const minutes = Array.from({ length: 60 }, (_, i) => ({ value: String(i), label: String(i).padStart(2, '0') }));
const dates = Array.from({ length: 31 }, (_, i) => ({ value: String(i + 1), label: `${i + 1} 日` }));

function SchedulePreview({ cron, timezone }: Pick<Props, 'cron' | 'timezone'>) {
  const [now, setNow] = useState(() => new Date());
  useEffect(() => {
    const timer = window.setTimeout(() => setNow(new Date()), 60000 - (now.getTime() % 60000));
    return () => window.clearTimeout(timer);
  }, [now]);
  const runs = useMemo(() => upcomingRuns(cron, timezone, now), [cron, timezone, now]);
  if (!cron) return <span>仅手动触发，不自动运行。</span>;
  if (cron === '@once') return <span>由调度器安排一次运行，具体时间以调度器为准。</span>;
  if (cron === '@continuous') return <span>上次运行结束后继续执行，没有固定触发时间。</span>;
  if (!runs.length) return <span>该规则或时区切换无法可靠预估，请以调度器为准。</span>;
  const format = new Intl.DateTimeFormat('zh-CN', {
    timeZone: timezone,
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    weekday: 'short',
    hour: '2-digit',
    minute: '2-digit',
    hourCycle: 'h23',
  });
  return (
    <>
      <span>按规则预计触发时间（{timezone}），实际以调度器为准。</span>
      <div className="schedule-fields__times">
        {runs.map((run) => (
          <time key={run.toISOString()} dateTime={run.toISOString()}>
            {format.format(run)}
          </time>
        ))}
      </div>
    </>
  );
}

export function ScheduleFields({ cron, timezone, onChange, disabled = false, allowManual = true }: Props) {
  // Keep the text editor open while a typed expression becomes simple or temporarily empty.
  const [editingCron, setEditingCron] = useState(false);
  const rule = simpleSchedule(cron);
  const manual = allowManual && !cron.trim();
  const mode =
    editingCron || cron.trim().startsWith('@') ? 'advanced' : manual ? 'manual' : (rule?.frequency ?? 'advanced');
  const error = scheduleError(cron, timezone, allowManual);
  const update = (patch: Partial<SimpleSchedule>) =>
    onChange(simpleCron({ ...(rule ?? defaultSchedule), ...patch }), timezone);
  const changeMode = (next: string) => {
    setEditingCron(next === 'advanced');
    if (next === 'manual') onChange('', timezone);
    else if (next !== 'advanced') update({ frequency: next as SimpleSchedule['frequency'] });
  };
  return (
    <div className="schedule-fields" role="group" aria-label="调度计划">
      <div className="schedule-fields__row">
        <Field label="执行频率">
          <Select
            aria-label="执行频率"
            value={mode}
            disabled={disabled}
            options={allowManual ? [{ value: 'manual', label: '手动触发' }, ...frequencies] : frequencies}
            onChange={changeMode}
          />
        </Field>
        {mode !== 'advanced' && rule && (
          <Field label={mode === 'hourly' ? '每小时第几分钟' : '触发时间（时 / 分）'}>
            <div className="row gap-1">
              {mode !== 'hourly' && (
                <>
                  <Select
                    aria-label="触发小时"
                    value={String(rule.hour)}
                    options={hours}
                    disabled={disabled}
                    onChange={(hour) => update({ hour: Number(hour) })}
                  />
                  <span aria-hidden="true">:</span>
                </>
              )}
              <Select
                aria-label="触发分钟"
                value={String(rule.minute)}
                options={minutes}
                disabled={disabled}
                onChange={(minute) => update({ minute: Number(minute) })}
              />
            </div>
          </Field>
        )}
        <Field label="时区">
          <Combobox
            ariaLabel="时区"
            value={timezone}
            options={
              timezone && !zones.has(timezone) ? [{ value: timezone, label: timezone }, ...zoneOptions] : zoneOptions
            }
            disabled={disabled}
            searchPlaceholder="搜索 IANA 时区"
            placeholder="选择时区"
            matchWidth={false}
            onChange={(zone) => onChange(cron, zone)}
          />
        </Field>
      </div>
      {mode === 'weekly' && rule && (
        <Field label="执行日（可多选）">
          <div className="schedule-fields__week">
            {week.map((label, i) => {
              const day = (i + 1) % 7;
              const selected = rule.weekdays.includes(day);
              return (
                <button
                  key={day}
                  type="button"
                  aria-pressed={selected}
                  disabled={disabled || (selected && rule.weekdays.length === 1)}
                  onClick={() =>
                    update({ weekdays: selected ? rule.weekdays.filter((d) => d !== day) : [...rule.weekdays, day] })
                  }
                >
                  {label}
                </button>
              );
            })}
          </div>
        </Field>
      )}
      {mode === 'monthly' && rule && (
        <Field label="每月执行日" hint={rule.monthDay > 28 ? '没有该日期的月份将跳过。' : undefined}>
          <Select
            aria-label="每月执行日"
            value={String(rule.monthDay)}
            options={dates}
            disabled={disabled}
            onChange={(day) => update({ monthDay: Number(day) })}
          />
        </Field>
      )}
      {mode === 'advanced' && (
        <div className="schedule-fields__row">
          <Field label="Cron 表达式" hint={allowManual ? '分 时 日 月 星期，留空为手动触发。' : '分 时 日 月 星期'}>
            <Input
              aria-label="Cron 表达式"
              className="mono"
              value={cron}
              placeholder="0 8 * * MON-FRI"
              disabled={disabled}
              spellCheck={false}
              onChange={(e) => {
                setEditingCron(true);
                onChange(e.target.value, timezone);
              }}
            />
          </Field>
          <Field label="Airflow 预设">
            <Select
              aria-label="Airflow 预设"
              disabled={disabled}
              placeholder="选择预设"
              value={presets.find((p) => p.value === cron.trim())?.value ?? ''}
              options={presets.map(({ value, label }) => ({ value, label: `${label} · ${value}` }))}
              onChange={(value) => onChange(value, timezone)}
            />
          </Field>
        </div>
      )}
      <div aria-live="polite" className="schedule-fields__summary">
        {mode !== 'advanced' && rule && <code>Cron {cron}</code>}
        {error ? (
          <span className="db-field__error">{error}</span>
        ) : (
          <SchedulePreview cron={cron.trim()} timezone={timezone} />
        )}
      </div>
    </div>
  );
}
