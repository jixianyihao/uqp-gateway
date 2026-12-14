import { useEffect, useRef, useState } from 'react';
import type { JobItem } from '../../api/lakehouse/engineering';
import { Alert, Button, Field, Input, Modal, Switch, Tag, toast } from '../../components';
import { savedQueryParameters } from '../../store/savedQueries';
import { useAppStore } from '../../store/appStore';
import type { SavedQuery } from '../../store/types';
import { ScheduleFields } from './ScheduleFields';
import { scheduleError } from './cron';
import { createSchedule, listSchedules, updateSchedule, type Plan } from './querySchedules';
import { useScheduleData } from './scheduleData';

export function ScheduleSummary({ id }: { id: string }) {
  const { data, error, reload } = useScheduleData(id, listSchedules);
  if (error)
    return (
      <Button size="small" onClick={reload}>
        计划读取失败，重试
      </Button>
    );
  if (!data) return <span>正在核对计划…</span>;
  if (!data.length) return <span>没有可管理的计划</span>;
  const active = data.filter((job) => job.enabled).length;
  return (
    <span>
      {data.length} 个计划，{active} 个启用
      {data.length === 1 && (
        <>
          {' '}
          · <code>{data[0].scheduleCron}</code> · {data[0].timezone}
        </>
      )}
    </span>
  );
}

interface Edit {
  original?: JobItem;
  plan: Plan;
  remove?: boolean;
}

interface Props {
  query: SavedQuery;
  unsaved: boolean;
  onClose: () => void;
}

export function QueryScheduleModal({ query, unsaved, onClose }: Props) {
  const { data, error, reload } = useScheduleData(query.id, listSchedules);
  const parameters = savedQueryParameters(query.sql);
  // The server ignores comments when parsing parameters. The client only flags potential placeholders.
  const cannotCreate = unsaved || !query.sql.trim();
  const [edit, setEdit] = useState<Edit>();
  const [saving, setSaving] = useState(false);
  const [failure, setFailure] = useState('');
  const active = useRef(false);
  const submitting = useRef(false);
  const navigate = useAppStore((s) => s.navigate);
  useEffect(() => {
    active.current = true;
    return () => {
      active.current = false;
    };
  }, []);

  const create = () =>
    setEdit({
      plan: {
        name: ('定时调度 · ' + query.name).slice(0, 200),
        scheduleCron: '0 8 * * *',
        timezone: 'Asia/Shanghai',
        enabled: true,
      },
    });
  const patch = (change: Partial<Plan>) => setEdit((old) => old && { ...old, plan: { ...old.plan, ...change } });
  const fieldError =
    edit &&
    !edit.remove &&
    (!edit.plan.name.trim()
      ? '请填写计划名称'
      : edit.plan.name.trim().length > 200
        ? '计划名称不能超过 200 个字符'
        : null);
  const invalid =
    edit && !edit.remove && (fieldError || scheduleError(edit.plan.scheduleCron, edit.plan.timezone, false));
  const back = () => {
    if (saving) return;
    setEdit(undefined);
    setFailure('');
    reload();
  };

  const save = async () => {
    if (!edit || invalid || submitting.current || failure || (!edit.original && cannotCreate)) return;
    const { original, plan, remove } = edit;
    submitting.current = true;
    setSaving(true);
    try {
      if (original) await updateSchedule(query.id, original, plan);
      else await createSchedule(query, plan);
      if (!active.current) return;
      toast.success(remove ? '已移除计划，作业及运行历史已保留' : '计划已保存至作业调度', plan.name);
      setEdit(undefined);
      reload();
    } catch (cause) {
      if (active.current) setFailure(cause instanceof Error ? cause.message : '提交失败，请核对服务端计划。');
    } finally {
      submitting.current = false;
      if (active.current) setSaving(false);
    }
  };

  return (
    <Modal
      open
      width={720}
      title={`定时调度 · ${query.name}`}
      onClose={() => {
        if (!saving) onClose();
      }}
      footer={
        edit ? (
          <>
            <Button disabled={saving} onClick={back}>
              {failure ? '重新加载计划' : '返回列表'}
            </Button>
            <Button
              variant={edit.remove ? 'danger' : 'primary'}
              loading={saving}
              disabled={!!invalid || !!failure || (!edit.original && cannotCreate)}
              onClick={() => void save()}
            >
              {edit.remove ? '确认移除' : edit.original ? '保存修改' : '创建计划'}
            </Button>
          </>
        ) : (
          <>
            <Button onClick={onClose}>关闭</Button>
            <Button
              onClick={() => {
                onClose();
                navigate('jobs');
              }}
            >
              作业调度
            </Button>
            <Button variant="primary" icon="plus" disabled={!data || cannotCreate} onClick={create}>
              添加计划
            </Button>
          </>
        )
      }
    >
      <div className="db-form-stack">
        {unsaved && (
          <Alert tone="warning" title="编辑器与已保存查询不一致">
            请先保存查询再创建计划。现有计划不会读取尚未保存的修改。
          </Alert>
        )}
        {!unsaved && parameters.length > 0 && (
          <Alert tone="warning" title="请核对参数">
            检测到 {parameters.join('、')}。调度不能弹窗取值，请先替换 SQL 中的参数。注释内的占位符会由服务端忽略。
          </Alert>
        )}
        {!unsaved && !query.sql.trim() && <Alert tone="warning" title="请先保存可执行的 SQL" />}
        {failure && (
          <Alert tone="error" title="未能确认计划已保存">
            {failure} 请重新加载后再操作，避免重复提交。
          </Alert>
        )}
        {edit?.remove ? (
          <Alert tone="warning" title={`移除「${edit.plan.name}」的定时计划？`}>
            将清空此作业的 Cron 并停用，保留作业、权限和运行历史。不会取消正在运行的批次。
          </Alert>
        ) : edit ? (
          <>
            <Field label="计划名称" required>
              <Input
                maxLength={200}
                value={edit.plan.name}
                disabled={saving}
                onChange={(e) => patch({ name: e.target.value })}
              />
            </Field>
            <ScheduleFields
              cron={edit.plan.scheduleCron}
              timezone={edit.plan.timezone}
              disabled={saving}
              allowManual={false}
              onChange={(scheduleCron, timezone) => patch({ scheduleCron, timezone })}
            />
            <Switch
              label="启用作业"
              checked={edit.plan.enabled}
              disabled={saving}
              onChange={(enabled) => patch({ enabled })}
            />
            {fieldError && <span role="alert">{fieldError}</span>}
            <details>
              <summary style={{ cursor: 'pointer' }}>
                核对 SQL 与数据源 · {edit.original?.tasks?.[0]?.sql?.trim() ? '作业独立 SQL' : '当前已保存查询'}
              </summary>
              <div className="muted" style={{ marginBlock: 8, overflowWrap: 'anywhere' }}>
                {edit.original?.tasks?.[0]?.sql?.trim()
                  ? [
                      edit.original.tasks[0].engine,
                      edit.original.tasks[0].cid,
                      edit.original.tasks[0].catalog,
                      edit.original.tasks[0].schema,
                    ]
                      .filter(Boolean)
                      .join(' / ') || '作业未指定数据源'
                  : [query.cid, query.catalog, query.schema].filter(Boolean).join(' / ') || '查询未指定数据源'}
              </div>
              <pre className="db-sqlblock" style={{ maxHeight: 180, overflow: 'auto' }}>
                {edit.original?.tasks?.[0]?.sql?.trim() ? edit.original.tasks[0].sql : query.sql}
              </pre>
            </details>
            {edit.original?.tasks?.[0]?.sql?.trim() ? (
              <Alert tone="warning" title="此作业保留独立 SQL">
                修改时间不会替换原 SQL。请在作业调度中核对实际执行内容。
              </Alert>
            ) : (
              <Alert tone="info" title="引用已保存查询">
                调试或提交发布时读取已保存定义。发布后执行已审核快照，修改查询不会自动改写生产版本。
              </Alert>
            )}
          </>
        ) : error ? (
          <>
            <Alert tone="error" title="无法获取调度计划">
              {error}
            </Alert>
            <Button onClick={reload}>重新加载</Button>
          </>
        ) : !data ? (
          <div role="status">正在读取作业调度…</div>
        ) : (
          <>
            <div className="row gap-2">
              <strong>可管理的计划（{data.length}）</strong>
              <Button size="small" icon="refresh" onClick={reload}>
                刷新
              </Button>
            </div>
            {!data.length && <div className="muted">暂无可管理的计划。每个计划对应一个独立作业。</div>}
            {data.map((job) => {
              const locked = Boolean(
                job.scheduleLocked || job.approvedApprovalId || job.approvedPayloadSha256 || !job.canEdit,
              );
              return (
                <div
                  key={job.id}
                  className="lh-step-card"
                  style={{ flexDirection: 'column', alignItems: 'stretch', gap: 10 }}
                >
                  <div className="row gap-2" style={{ flexWrap: 'wrap' }}>
                    <strong style={{ overflowWrap: 'anywhere' }}>{job.name}</strong>
                    <Tag tone={job.enabled ? 'teal' : 'neutral'}>{job.enabled ? '作业启用' : '作业停用'}</Tag>
                    {locked && <Tag tone="warning">受保护</Tag>}
                  </div>
                  <div className="row gap-2" style={{ flexWrap: 'wrap' }}>
                    <code>{job.scheduleCron}</code>
                    <span>{job.timezone}</span>
                    <span className="muted">{job.id}</span>
                  </div>
                  <div className="row gap-2" style={{ flexWrap: 'wrap' }}>
                    <Button size="small" disabled={locked} onClick={() => setEdit({ original: job, plan: job })}>
                      编辑
                    </Button>
                    <Button
                      size="small"
                      disabled={locked}
                      onClick={() => setEdit({ original: job, plan: { ...job, enabled: !job.enabled } })}
                    >
                      {job.enabled ? '停用' : '启用'}
                    </Button>
                    <Button
                      size="small"
                      disabled={locked}
                      onClick={() =>
                        setEdit({ original: job, remove: true, plan: { ...job, enabled: false, scheduleCron: '' } })
                      }
                    >
                      移除计划
                    </Button>
                    <Button
                      size="small"
                      variant="link"
                      onClick={() => {
                        onClose();
                        navigate('runs', { id: job.id });
                      }}
                    >
                      运行记录
                    </Button>
                  </div>
                </div>
              );
            })}
          </>
        )}
        <div className="muted">
          仅管理 Workspace 作业计划。生产排期须经发布并由 Airflow 加载，已送审或发布的版本请到作业调度核对。
        </div>
      </div>
    </Modal>
  );
}
