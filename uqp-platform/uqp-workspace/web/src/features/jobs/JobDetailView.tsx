import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  engineeringApi,
  type JobItem,
  type JobNotificationsConfig,
  type JobRunItem,
  type JobTaskDef,
  type JobTriggerConfig,
  type PrepFlowItem,
} from '../../api/lakehouse/engineering';
import { analyticsApi, type NotebookItem } from '../../api/lakehouse/analytics';
import type { PrincipalItem } from '../../api/lakehouse/governance';
import {
  Alert,
  Breadcrumb,
  Button,
  Dropdown,
  EmptyState,
  Field,
  Input,
  Menu,
  MenuItem,
  MenuSeparator,
  Select,
  Spinner,
  Switch,
  Tabs,
  Tag,
  Textarea,
  toast,
} from '../../components';
import { copyText, formatDateTime, formatDuration } from '../../lib/format';
import { useAppStore } from '../../store/appStore';
import { isCurrentTenantAdmin } from '../access/tenantAccess';
import { prepQualityActions } from '../../pages/lakehouse/prepStages';
import { FavoriteStarButton, KpiStrip, RunStatusTag, safeErrMsg } from '../../pages/lakehouse/shared';
import { ScheduleFields } from '../scheduling/ScheduleFields';
import { BackfillJob } from './BackfillJob';
import { JobBusinessDateFields } from './JobBusinessDateFields';
import { setBusinessDate } from './jobBusinessDate';
import { JobCodeModal } from './JobCodeModal';
import { JobDagCanvas } from './JobDagCanvas';
import { JobDependencyFields } from './JobDependencies';
import { editTask, isQualityGraph, isQueryReference, jobDraft, jobDraftErrors, newTask, switchTaskEngine, type JobDraft } from './jobDraft';
import { inspectTaskGraph, linkSequentialTasks, nextTaskKey } from './jobGraph';
import { JobRunMatrix } from './JobRunMatrix';
import { ManualJobRun } from './ManualJobRun';
import { NativeBackfillButton } from './NativeBackfillModal';

interface Props {
  job: JobItem;
  servicePrincipals: PrincipalItem[];
  knownOutputTables?: string[];
  running: boolean;
  onBack: () => void;
  onUpdated: (next: JobItem) => void;
  onRun: (job: JobItem, businessDate?: string, parameters?: Record<string, string>) => void;
  onOpenAcl: (job: JobItem) => void;
  onOpenRelease: (job: JobItem) => void;
  onCloned: (cloned: JobItem) => void;
  onDeleted: (jobId: string) => void;
  onAccessLost: () => void;
}

function extractSqlWriteTables(tasks: JobTaskDef[]): string[] {
  const found = new Set<string>();
  const re = /\b(?:INSERT\s+(?:INTO|OVERWRITE(?:\s+TABLE)?)|CREATE\s+(?:OR\s+REPLACE\s+)?TABLE(?:\s+IF\s+NOT\s+EXISTS)?|MERGE\s+INTO)\s+([`"a-zA-Z0-9_.-]+)/gi;
  for (const t of tasks) {
    const sql = t.sql ?? '';
    let m: RegExpExecArray | null;
    while ((m = re.exec(sql)) !== null) {
      const clean = m[1].replace(/[`"]/g, '').toLowerCase();
      if (/^[a-z0-9_]+(?:\.[a-z0-9_]+){1,2}$/.test(clean)) {
        found.add(clean);
      } else if (/^[a-z0-9_]+$/.test(clean) && t.schema) {
        const prefix = t.catalog ? `${t.catalog}.${t.schema}` : t.schema;
        found.add(`${prefix}.${clean}`.toLowerCase());
      }
    }
  }
  return [...found].sort();
}

export const JobDetailView: React.FC<Props> = ({
  job,
  servicePrincipals,
  knownOutputTables = [],
  running,
  onBack,
  onUpdated,
  onRun,
  onOpenAcl,
  onOpenRelease,
  onCloned,
  onDeleted,
  onAccessLost,
}) => {
  const navigate = useAppStore((s) => s.navigate);
  const tenantId = useAppStore((s) => s.tenantId);
  const userAccount = useAppStore((s) => s.userAccount);
  const isTenantAdmin = useAppStore(isCurrentTenantAdmin);
  const datasources = useAppStore((s) => s.datasources);
  const trinoSources = useMemo(() => datasources.filter((ds) => ds.engine === 'TRINO'), [datasources]);
  const defaultDs = useMemo(
    () => datasources.find((ds) => ds.engine === 'TRINO' || ds.engine === 'SPARK') ?? { cid: '', catalog: '', engine: 'TRINO' },
    [datasources],
  );

  const [activeTab, setActiveTab] = useState<'tasks' | 'runs'>('tasks');
  const [draft, setDraft] = useState<JobDraft>(() => jobDraft(job, defaultDs));
  const [parameters, setParameters] = useState<Record<string, string>>(() => ({ ...(job.parameters ?? {}) }));
  const [paramKey, setParamKey] = useState('');
  const [paramVal, setParamVal] = useState('');
  const [notifications, setNotifications] = useState<JobNotificationsConfig>(() => ({ ...(job.notifications ?? {}) }));
  const [triggerMode, setTriggerMode] = useState<'MANUAL' | 'CRON' | 'TABLE_UPDATE' | 'CRON_OR_TABLE_UPDATE'>(() => {
    const t = job.triggerConfig?.type;
    if (t === 'TABLE_UPDATE' || t === 'CRON_OR_TABLE_UPDATE' || t === 'CRON' || t === 'MANUAL') return t;
    if ((job.triggerConfig?.assetInputs?.length ?? 0) > 0) {
      return job.scheduleCron?.trim() ? 'CRON_OR_TABLE_UPDATE' : 'TABLE_UPDATE';
    }
    return job.scheduleCron?.trim() ? 'CRON' : 'MANUAL';
  });
  const [assetLogic, setAssetLogic] = useState<'ALL' | 'ANY'>(() =>
    job.triggerConfig?.assetLogic === 'ANY' ? 'ANY' : 'ALL',
  );
  const [assetInputs, setAssetInputs] = useState<string[]>(() => [...(job.triggerConfig?.assetInputs ?? [])]);
  const [assetInputDraft, setAssetInputDraft] = useState('');
  const [assetOutputs, setAssetOutputs] = useState<string[]>(() => [...(job.triggerConfig?.assetOutputs ?? [])]);
  const [assetOutputDraft, setAssetOutputDraft] = useState('');
  const [maxConcurrentRuns, setMaxConcurrentRuns] = useState(String(job.maxConcurrentRuns ?? 1));
  const [queueEnabled, setQueueEnabled] = useState(job.queueEnabled !== false);
  const [durationThresholdSec, setDurationThresholdSec] = useState(
    job.durationThresholdSec ? String(job.durationThresholdSec) : '',
  );
  const [selectedIdx, setSelectedIdx] = useState(0);
  const [pendingKey, setPendingKey] = useState<string | null>(null);
  const [saving, setSaving] = useState(false);
  const [testingWebhook, setTestingWebhook] = useState(false);
  const [syncingExternal, setSyncingExternal] = useState(false);
  const [togglingPause, setTogglingPause] = useState(false);
  const [cloning, setCloning] = useState(false);
  const [codeModalOpen, setCodeModalOpen] = useState(false);

  const isExternalDag = job.jobSource === 'AIRFLOW_EXTERNAL';
  const externalTasksAsDag: JobTaskDef[] = useMemo(() => {
    if (!isExternalDag) return [];
    return (job.externalDagMeta?.tasks ?? []).map((t) => ({
      taskKey: t.taskKey,
      name: t.name || t.taskKey,
      engine: t.operatorName || 'AIRFLOW',
      dependsOn: t.dependsOn ?? [],
      readOnly: true,
      sql: '',
    }));
  }, [isExternalDag, job.externalDagMeta]);

  const handleSyncExternal = async () => {
    if (!isExternalDag || syncingExternal) return;
    setSyncingExternal(true);
    try {
      const next = await engineeringApi.syncExternalAirflowDag(job.id);
      onUpdated(next);
      toast.success('已同步外部 Airflow 3 DAG', `同步 ${next.syncedRuns ?? 0} 条运行记录`);
      void loadRuns();
    } catch (err) {
      toast.error('同步外部 DAG 失败', safeErrMsg(err));
    } finally {
      setSyncingExternal(false);
    }
  };

  const skipNextResetJobId = useRef<string | null>(null);

  const handleTogglePause = async () => {
    if (togglingPause) return;
    const nextPaused = draft.enabled;
    setTogglingPause(true);
    try {
      const res = await engineeringApi.pauseJob(job.id, nextPaused);
      setDraft((d) => ({
        ...d,
        enabled: res.enabled,
        ...(res.updatedAt ? { expectedUpdatedAt: res.updatedAt } : {}),
      }));
      skipNextResetJobId.current = job.id;
      onUpdated({
        ...job,
        enabled: res.enabled,
        ...(res.updatedAt ? { updatedAt: res.updatedAt } : {}),
      });
      toast.success(res.isPaused ? '已暂停 Airflow 调度' : '已恢复 Airflow 调度', res.dagId || job.name);
    } catch (err) {
      toast.error('切换调度状态失败', safeErrMsg(err));
    } finally {
      setTogglingPause(false);
    }
  };

  // Linked assets for Databricks-style multi-task authoring (Prep Flows & Notebooks)
  const [prepFlows, setPrepFlows] = useState<PrepFlowItem[]>([]);
  const [notebooks, setNotebooks] = useState<NotebookItem[]>([]);

  // Runs tab state
  const [runs, setRuns] = useState<JobRunItem[]>([]);
  const [runsLoading, setRunsLoading] = useState(false);
  const [selectedRun, setSelectedRun] = useState<JobRunItem | null>(null);

  useEffect(() => {
    if (skipNextResetJobId.current === job.id) {
      skipNextResetJobId.current = null;
      return;
    }
    setDraft(jobDraft(job, defaultDs));
    setParameters({ ...(job.parameters ?? {}) });
    setNotifications({ ...(job.notifications ?? {}) });
    const tc = job.triggerConfig;
    const initMode = tc?.type === 'TABLE_UPDATE' || tc?.type === 'CRON_OR_TABLE_UPDATE' || tc?.type === 'CRON' || tc?.type === 'MANUAL'
      ? tc.type
      : (tc?.assetInputs?.length ?? 0) > 0
        ? (job.scheduleCron?.trim() ? 'CRON_OR_TABLE_UPDATE' : 'TABLE_UPDATE')
        : (job.scheduleCron?.trim() ? 'CRON' : 'MANUAL');
    setTriggerMode(initMode);
    setAssetLogic(tc?.assetLogic === 'ANY' ? 'ANY' : 'ALL');
    setAssetInputs([...(tc?.assetInputs ?? [])]);
    setAssetOutputs([...(tc?.assetOutputs ?? [])]);
    setMaxConcurrentRuns(String(job.maxConcurrentRuns ?? 1));
    setQueueEnabled(job.queueEnabled !== false);
    setDurationThresholdSec(job.durationThresholdSec ? String(job.durationThresholdSec) : '');
    setSelectedIdx((idx) => Math.min(idx, Math.max(0, job.tasks.length - 1)));
  }, [job, defaultDs]);

  const loadRuns = useCallback(async () => {
    setRunsLoading(true);
    try {
      const list = await engineeringApi.listRuns(job.id, 30);
      setRuns(list);
      setSelectedRun((prev) => (prev ? list.find((r) => r.id === prev.id) ?? list[0] ?? null : list[0] ?? null));
    } catch {
      setRuns([]);
    } finally {
      setRunsLoading(false);
    }
  }, [job.id]);

  useEffect(() => {
    void loadRuns();
  }, [loadRuns]);

  useEffect(() => {
    if (!job.canEdit) return;
    void engineeringApi.listPrepFlows().then(setPrepFlows).catch(() => undefined);
    void analyticsApi.listNotebooks().then(setNotebooks).catch(() => undefined);
  }, [job.canEdit]);

  const graph = useMemo(() => inspectTaskGraph(draft.tasks), [draft.tasks]);
  const controlled = isQualityGraph(draft.tasks);
  const errors = jobDraftErrors(draft, graph);
  const locked = !job.canEdit || saving || pendingKey !== null || graph.kind === 'invalid';
  const canSave = job.canEdit && !saving && pendingKey === null && graph.kind !== 'invalid' && !Object.values(errors).some(Boolean);

  const change = (patch: Partial<JobDraft>) => setDraft((prev) => ({ ...prev, ...patch }));
  const changeTask = (idx: number, patch: Partial<JobTaskDef>) => {
    change({ tasks: draft.tasks.map((t, i) => (i === idx ? editTask(t, patch, controlled) : t)) });
  };

  const appendTask = (downstream: boolean) => {
    const t = newTask(defaultDs, draft.tasks.length + 1, draft.tasks[0]?.businessDateOffsetDays);
    if (graph.kind === 'graph') {
      t.taskKey = nextTaskKey(draft.tasks);
      t.dependsOn = downstream && graph.nodes[selectedIdx] ? [graph.nodes[selectedIdx].key] : [];
    }
    setSelectedIdx(draft.tasks.length);
    change({ tasks: [...draft.tasks, t] });
  };

  const cloneSelectedTask = () => {
    const src = draft.tasks[selectedIdx];
    if (!src) return;
    const copy: JobTaskDef = { ...src, name: `${src.name}（副本）` };
    if (graph.kind === 'graph') {
      copy.taskKey = nextTaskKey(draft.tasks);
      copy.dependsOn = [...(src.dependsOn ?? [])];
    }
    setSelectedIdx(draft.tasks.length);
    change({ tasks: [...draft.tasks, copy] });
  };

  const canDeleteSelected =
    !locked &&
    draft.tasks.length > 1 &&
    (graph.kind !== 'graph' || (graph.nodes[selectedIdx]?.children.length ?? 0) === 0);

  const deleteSelectedTask = () => {
    if (!canDeleteSelected) return;
    setSelectedIdx(Math.max(0, selectedIdx - 1));
    change({ tasks: draft.tasks.filter((_, i) => i !== selectedIdx) });
  };

  const saveAll = async () => {
    if (!canSave) return;
    setSaving(true);
    try {
      const parsedConc = Math.max(1, Math.min(20, Number(maxConcurrentRuns) || 1));
      const parsedDur = durationThresholdSec.trim() ? Math.max(10, Math.min(86400, Number(durationThresholdSec) || 600)) : null;
      const usesCron = triggerMode === 'CRON' || triggerMode === 'CRON_OR_TABLE_UPDATE';
      const usesAssetTrigger = triggerMode === 'TABLE_UPDATE' || triggerMode === 'CRON_OR_TABLE_UPDATE';
      const effectiveCron = usesCron ? draft.scheduleCron.trim() : '';
      const cleanInputs = usesAssetTrigger ? assetInputs.map((s) => s.trim().toLowerCase()).filter(Boolean) : [];
      const cleanOutputs = assetOutputs.map((s) => s.trim().toLowerCase()).filter(Boolean);
      const triggerConfig: JobTriggerConfig = cleanInputs.length > 0 || cleanOutputs.length > 0
        ? {
            type: triggerMode,
            ...(cleanInputs.length > 0 ? { assetInputs: cleanInputs, assetLogic } : {}),
            ...(cleanOutputs.length > 0 ? { assetOutputs: cleanOutputs } : {}),
          }
        : {};
      const updated = await engineeringApi.updateJob(job.id, {
        expectedUpdatedAt: draft.expectedUpdatedAt,
        name: draft.name.trim(),
        description: draft.description.trim(),
        scheduleCron: effectiveCron,
        timezone: draft.timezone,
        enabled: draft.enabled,
        maxRetries: Number(draft.maxRetries),
        timeoutSec: Number(draft.timeoutSec),
        maxConcurrentRuns: parsedConc,
        queueEnabled,
        durationThresholdSec: parsedDur,
        tags: draft.tagsText
          .split(/[,，]/)
          .map((t) => t.trim())
          .filter(Boolean),
        parameters,
        notifications,
        triggerConfig,
        tasks: draft.tasks.map(({ inlineQuery: _iq, ...task }) => task),
      });
      onUpdated(updated);
      toast.success('已保存作业配置', `${updated.name} · 定时发布变更请提交生产发布审批`);
    } catch (err) {
      toast.error('保存作业失败', safeErrMsg(err));
    } finally {
      setSaving(false);
    }
  };

  const handleCloneJob = async () => {
    setCloning(true);
    try {
      const cloned = await engineeringApi.cloneJob(job.id);
      toast.success('已克隆作业草稿', cloned.name);
      onCloned(cloned);
    } catch (err) {
      toast.error('克隆作业失败', safeErrMsg(err));
    } finally {
      setCloning(false);
    }
  };

  const handleDeleteJob = async () => {
    try {
      await engineeringApi.deleteJob(job.id);
      toast.success('已删除作业', job.name);
      onDeleted(job.id);
    } catch (err) {
      toast.error('删除作业失败', safeErrMsg(err));
    }
  };

  const activeTask = draft.tasks[selectedIdx];
  const spName = servicePrincipals.find((sp) => sp.id === job.servicePrincipalId)?.account;

  const applyPrepFlowToTask = (flowId: string) => {
    const flow = prepFlows.find((f) => f.id === flowId);
    if (!flow) return;
    changeTask(selectedIdx, {
      taskType: 'PREP_FLOW',
      prepFlowId: flow.id,
      name: flow.name,
      cid: flow.sourceCid,
      engine: flow.sourceEngine || 'TRINO',
      catalog: flow.sourceCatalog,
      schema: flow.sourceSchema,
      sql: flow.compiledSql || `SELECT * FROM ${flow.sourceCatalog}.${flow.sourceSchema}.${flow.sourceTable}`,
      readOnly: true,
    });
    toast.success('已关联数据准备流 SQL', flow.name);
  };

  const applyNotebookToTask = async (notebookId: string) => {
    try {
      const nb = await analyticsApi.getNotebook(notebookId);
      const sqlCells = (nb.cells ?? [])
        .filter((c) => c.cellType === 'SQL' && c.content?.trim())
        .map((c) => c.content.trim());
      if (sqlCells.length === 0) {
        toast.warning('该笔记本暂无 SQL 单元', '请先在笔记本中添加至少一个 SQL 单元');
        return;
      }
      changeTask(selectedIdx, {
        taskType: 'NOTEBOOK',
        notebookId: nb.id,
        name: nb.name,
        cid: nb.defaultCid || defaultDs.cid,
        engine: nb.defaultEngine || 'TRINO',
        catalog: nb.defaultCatalog || defaultDs.catalog,
        schema: nb.defaultSchema || '',
        sql: sqlCells[0],
        readOnly: true,
      });
      toast.success('已绑定笔记本 SQL 单元', nb.name);
    } catch (err) {
      toast.error('加载笔记本失败', safeErrMsg(err));
    }
  };

  return (
    <div className="db-page">
      <header className="db-page__header" style={{ flexWrap: 'wrap', gap: 10 }}>
        <div className="db-page__title-group">
          <Breadcrumb
            items={[
              { label: '作业与流水线', icon: 'workflow', onClick: onBack },
              { label: job.name, icon: 'play-circle' },
            ]}
          />
          <div className="row gap-2" style={{ alignItems: 'center', flexWrap: 'wrap', marginTop: 4 }}>
            <h1 className="db-page__title" style={{ margin: 0 }}>{draft.name || job.name}</h1>
            {job.canEdit ? (
              <FavoriteStarButton
                active={job.favorite}
                onClick={async () => {
                  try {
                    const updated = await engineeringApi.updateJob(job.id, { favorite: !job.favorite });
                    onUpdated(updated);
                  } catch (err) {
                    toast.error('更新收藏失败', safeErrMsg(err));
                  }
                }}
              />
            ) : null}
            {isExternalDag ? (
              <Tag tone="warning">Airflow 外部 DAG · {job.externalDagId}</Tag>
            ) : (
              <Tag tone={job.approvedApprovalId ? 'success' : 'neutral'}>
                {job.approvedApprovalId ? '已获批生产发布' : '工作台草稿'}
              </Tag>
            )}
            <Tag tone={draft.enabled ? 'success' : 'neutral'}>{draft.enabled ? '计划启用' : '计划暂停'}</Tag>
            {!job.canEdit ? <Tag>只读视图</Tag> : null}
          </div>
        </div>

        <div className="db-page__actions" style={{ flexWrap: 'wrap' }}>
          <Button icon="arrow-left" onClick={onBack}>
            返回列表
          </Button>
          {isExternalDag ? (
            <Button icon="refresh" loading={syncingExternal} onClick={() => void handleSyncExternal()}>
              同步 Airflow 结构与运行
            </Button>
          ) : null}
          {(isExternalDag || job.approvedApprovalId) && (job.canManageAcl || isTenantAdmin) ? (
            <Button loading={togglingPause} onClick={() => void handleTogglePause()}>
              {draft.enabled ? '暂停调度' : '恢复调度'}
            </Button>
          ) : null}
          {isExternalDag && job.externalDagMeta?.airflowUiUrl ? (
            <Button
              icon="arrow-up-right"
              onClick={() => window.open(job.externalDagMeta?.airflowUiUrl, '_blank', 'noopener,noreferrer')}
            >
              打开 Airflow DAG
            </Button>
          ) : null}
          <Dropdown
            align="end"
            trigger={(props) => (
              <Button {...props} icon="more-horizontal">
                更多操作
              </Button>
            )}
          >
            <Menu>
              {job.canEdit && !isExternalDag ? (
                <MenuItem icon="code" label="查看 / 导出代码 (YAML / JSON / Airflow)" onSelect={() => setCodeModalOpen(true)} />
              ) : null}
              {job.canEdit && !isExternalDag ? (
                <MenuItem icon="copy" label={cloning ? '正在克隆…' : '克隆作业 (Clone Job)'} onSelect={() => void handleCloneJob()} />
              ) : null}
              {job.canEdit && job.canRun && !isExternalDag ? (
                <MenuItem icon="shield" label="提交生产发布审批" onSelect={() => onOpenRelease(job)} />
              ) : null}
              {job.canManageAcl ? (
                <MenuItem icon="users" label="权限管理 (ACL)" onSelect={() => onOpenAcl(job)} />
              ) : null}
              {job.canDelete ? (
                <>
                  <MenuSeparator />
                  <MenuItem icon="trash" danger label={isExternalDag ? '解除绑定' : '删除作业'} onSelect={() => void handleDeleteJob()} />
                </>
              ) : null}
            </Menu>
          </Dropdown>

          {job.tenantId === tenantId ? (
            <>
              <BackfillJob
                key={JSON.stringify([userAccount, tenantId, job.id, job.approvedApprovalId, job.approvedPayloadSha256, job.canRun])}
                job={job}
                onDenied={onAccessLost}
              />
              {(isExternalDag || (Boolean(job.approvedApprovalId) && job.runBusinessDateOffsetDays === undefined)) ? (
                <NativeBackfillButton job={job} size="medium" onChanged={() => void loadRuns()} />
              ) : null}
            </>
          ) : null}
          <ManualJobRun
            job={job}
            variant="default"
            loading={running}
            disabled={running}
            onRun={(date, params) => onRun(job, date, params)}
          />
          {job.canEdit && !isExternalDag ? (
            <Button variant="primary" icon="save" loading={saving} disabled={!canSave} onClick={() => void saveAll()}>
              保存更改
            </Button>
          ) : null}
        </div>
      </header>

      <div style={{ padding: '0 20px', borderBottom: '1px solid var(--db-border-base)' }}>
        <Tabs
          tabs={[
            { id: 'tasks', label: '任务编排 (Tasks)', badge: isExternalDag ? (job.externalDagMeta?.tasks?.length ?? 0) : draft.tasks.length },
            { id: 'runs', label: '运行记录与矩阵 (Runs)', badge: runs.length },
          ]}
          value={activeTab}
          onChange={(v) => setActiveTab(v as 'tasks' | 'runs')}
          ariaLabel="作业详情页签"
        />
      </div>

      <div className="db-page__body">
        {activeTab === 'tasks' && isExternalDag ? (
          <div className="db-form-stack" style={{ gap: 16 }}>
            <Alert tone="info" title={`外部纳管 Airflow 3 DAG：${job.externalDagId}`}>
              该 DAG 的代码与依赖关系由自建 Airflow 3 维护，工作台提供只读拓扑浏览、租户 ACL 权限隔离、受控触发、原生区间补数、脱敏日志与 Catalog Asset 血缘纳管。
            </Alert>
            {externalTasksAsDag.length > 0 ? (
              <JobDagCanvas
                tasks={externalTasksAsDag}
                selectedIndex={Math.min(selectedIdx, Math.max(0, externalTasksAsDag.length - 1))}
                disabled
                controlled={false}
                latestRunTasks={runs[0]?.taskResults}
                onSelect={setSelectedIdx}
                onAddRoot={() => {}}
                onAddDownstream={() => {}}
                onCloneSelected={() => {}}
                onDeleteSelected={() => {}}
                canDeleteSelected={false}
                onEnableGraphMode={() => {}}
              />
            ) : (
              <EmptyState
                icon="workflow"
                title="暂未拉取到 DAG 节点列表"
                description="点击右上角「同步 Airflow 结构与运行」从自建 Airflow 3 拉取最新任务图。"
              />
            )}
            <div className="lh-card" style={{ padding: 14 }}>
              <strong style={{ fontSize: 13 }}>外部 DAG 节点明细（{job.externalDagMeta?.tasks?.length ?? 0}）</strong>
              <table className="db-table" style={{ marginTop: 10 }}>
                <thead>
                  <tr>
                    <th>Task ID</th>
                    <th>Operator</th>
                    <th>Trigger Rule</th>
                    <th>上游依赖</th>
                    <th>产出 Assets (Outlets)</th>
                  </tr>
                </thead>
                <tbody>
                  {(job.externalDagMeta?.tasks ?? []).map((t) => (
                    <tr key={t.taskKey}>
                      <td><code>{t.taskKey}</code></td>
                      <td><Tag>{t.operatorName || 'Operator'}</Tag></td>
                      <td><code>{t.triggerRule || 'all_success'}</code></td>
                      <td>{(t.dependsOn ?? []).length ? (t.dependsOn ?? []).map((d) => <code key={d} style={{ marginRight: 4 }}>{d}</code>) : '—'}</td>
                      <td>{(t.outlets ?? []).length ? (t.outlets ?? []).map((o) => <Tag key={o} tone="success">{o}</Tag>) : '—'}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </div>
        ) : activeTab === 'tasks' ? (
          <div className="db-job-detail-layout">
            {/* 左侧主区：可视交互 DAG 画布 + 当前选中任务配置表单 */}
            <div className="db-form-stack" style={{ gap: 16 }}>
              {errors.tasks ? <Alert tone="error" title="任务编排校验未通过">{errors.tasks}</Alert> : null}

              <JobDagCanvas
                tasks={draft.tasks}
                selectedIndex={selectedIdx}
                disabled={locked}
                controlled={controlled}
                latestRunTasks={runs[0]?.taskResults}
                onSelect={setSelectedIdx}
                onAddRoot={() => appendTask(false)}
                onAddDownstream={() => appendTask(true)}
                onCloneSelected={cloneSelectedTask}
                onDeleteSelected={deleteSelectedTask}
                canDeleteSelected={canDeleteSelected}
                onEnableGraphMode={() => {
                  setSelectedIdx(draft.tasks.length - 1);
                  change({ tasks: linkSequentialTasks(draft.tasks) });
                }}
              />

              {activeTask ? (
                <div className="lh-card" style={{ padding: 16 }}>
                  <div className="row" style={{ justifyContent: 'space-between', marginBottom: 12, flexWrap: 'wrap', gap: 8 }}>
                    <div className="row gap-2">
                      <Tag tone="accent">任务 #{selectedIdx + 1}</Tag>
                      <strong>{activeTask.name || `步骤 ${selectedIdx + 1}`}</strong>
                      {activeTask.taskKey ? <code>{activeTask.taskKey}</code> : null}
                    </div>
                    {controlled ? <Tag tone="teal">数据准备 · 质量规则绑定（只读）</Tag> : null}
                  </div>

                  <div className="db-form-stack" style={{ gap: 12 }}>
                    <div className="db-form-grid">
                      <Field label="任务名称" required>
                        <Input
                          value={activeTask.name}
                          disabled={!job.canEdit}
                          onChange={(e) => changeTask(selectedIdx, { name: e.target.value })}
                        />
                      </Field>
                      {!controlled && !isQueryReference(activeTask) ? (
                        <Field label="任务类型">
                          <Select
                            aria-label="任务类型"
                            value={activeTask.taskType || (activeTask.engine === 'SPARK' ? 'SPARK_SQL' : 'SQL')}
                            disabled={!job.canEdit}
                            options={[
                              { value: 'SQL', label: 'Trino SQL 任务（分析网关）' },
                              { value: 'SPARK_SQL', label: 'Spark ETL 任务（直连 Spark Connect）' },
                              { value: 'PREP_FLOW', label: '数据准备流（导入已编译 ETL SQL）' },
                              { value: 'NOTEBOOK', label: '交互式笔记本（绑定 SQL 单元）' },
                              { value: 'CONDITION', label: '条件检查（只读 SQL 断言）' },
                            ]}
                            onChange={(nextType) => {
                              const engine = nextType === 'SPARK_SQL' ? 'SPARK' : 'TRINO';
                              changeTask(selectedIdx, {
                                ...switchTaskEngine(activeTask, engine),
                                taskType: nextType as JobTaskDef['taskType'],
                                ...(nextType === 'CONDITION' ? { readOnly: true } : {}),
                              });
                            }}
                          />
                        </Field>
                      ) : null}
                    </div>

                    {!controlled && activeTask.taskType === 'PREP_FLOW' && prepFlows.length > 0 ? (
                      <Field label="选择数据准备流（自动同步最新编译 SQL）">
                        <Select
                          value={activeTask.prepFlowId ?? ''}
                          placeholder="选择本租户的数据准备流…"
                          options={prepFlows.map((f) => ({ value: f.id, label: `${f.name}（${f.sourceCatalog}.${f.sourceSchema}.${f.sourceTable}）` }))}
                          onChange={applyPrepFlowToTask}
                        />
                      </Field>
                    ) : null}

                    {!controlled && activeTask.taskType === 'NOTEBOOK' && notebooks.length > 0 ? (
                      <Field label="选择交互式笔记本（自动载入 SQL 单元）">
                        <Select
                          value={activeTask.notebookId ?? ''}
                          placeholder="选择本租户的笔记本…"
                          options={notebooks.map((n) => ({ value: n.id, label: `${n.name}（${n.defaultEngine}）` }))}
                          onChange={(id) => void applyNotebookToTask(id)}
                        />
                      </Field>
                    ) : null}

                    {!controlled && !isQueryReference(activeTask) ? (
                      <div className="db-form-grid">
                        <Field label="计算通道">
                          <Select
                            aria-label="计算通道"
                            value={activeTask.engine || 'TRINO'}
                            disabled={!job.canEdit}
                            options={[
                              { value: 'TRINO', label: 'Trino 分析（网关表级鉴权）' },
                              { value: 'SPARK', label: 'Spark ETL（直连 Spark Connect）' },
                            ]}
                            onChange={(engine) => changeTask(selectedIdx, switchTaskEngine(activeTask, engine))}
                          />
                        </Field>
                        {activeTask.engine === 'SPARK' ? (
                          <Field label="Spark Schema">
                            <Input
                              value={activeTask.schema ?? ''}
                              disabled={!job.canEdit}
                              placeholder="default"
                              onChange={(e) => changeTask(selectedIdx, { schema: e.target.value })}
                            />
                          </Field>
                        ) : (
                          <Field label="目标 Trino 数据源">
                            <Select
                              aria-label="目标 Trino 数据源"
                              value={String(
                                Math.max(
                                  -1,
                                  trinoSources.findIndex(
                                    (ds) => ds.cid === activeTask.cid && ds.catalog === (activeTask.catalog ?? ''),
                                  ),
                                ),
                              )}
                              disabled={!job.canEdit}
                              placeholder={activeTask.cid ? `数据源 #${activeTask.cid} · ${activeTask.catalog ?? ''}` : '选择数据源'}
                              options={trinoSources.map((ds, i) => ({ value: String(i), label: `${ds.name} (${ds.catalog})` }))}
                              onChange={(val) => {
                                const ds = trinoSources[Number(val)];
                                if (ds) changeTask(selectedIdx, { cid: ds.cid, engine: ds.engine, catalog: ds.catalog });
                              }}
                            />
                          </Field>
                        )}
                      </div>
                    ) : null}

                    {!controlled && graph.kind === 'graph' && job.canEdit ? (
                      <JobDependencyFields
                        tasks={draft.tasks}
                        graph={graph}
                        selected={selectedIdx}
                        disabled={saving}
                        pendingKey={pendingKey}
                        setPendingKey={setPendingKey}
                        onChange={(tasks) => change({ tasks })}
                      />
                    ) : null}

                    {controlled ? (
                      <div className="col gap-1">
                        <div>
                          {activeTask.qualitySource ? (
                            <>质量规则 <code>{activeTask.qualitySource.ruleKey}</code> · {prepQualityActions[activeTask.qualitySource.policy]}</>
                          ) : (
                            '流程产出结果'
                          )}
                        </div>
                        <pre className="db-sqlblock"><code>{activeTask.sql}</code></pre>
                      </div>
                    ) : isQueryReference(activeTask) ? (
                      <Alert tone="info" title="已保存查询引用">
                        SQL 与引擎来自已保存查询 <code>{activeTask.queryId}</code>，运行期自动按最新权限解析执行。
                      </Alert>
                    ) : (
                      <Field label="执行 SQL" required>
                        <Textarea
                          value={activeTask.sql ?? ''}
                          disabled={!job.canEdit}
                          placeholder="输入 Trino 或 Spark SQL…"
                          style={{ fontFamily: 'var(--db-mono)', minHeight: 150, fontSize: 12.5 }}
                          onChange={(e) => changeTask(selectedIdx, { sql: e.target.value })}
                        />
                      </Field>
                    )}
                  </div>
                </div>
              ) : null}
            </div>

            {/* 右侧可折叠「作业详情 (Job details)」边栏 */}
            <aside className="db-cat-aside" aria-label="作业详情配置">
              <div className="db-cat-aside__section">
                <div className="db-cat-aside__title">作业详情 (Job details)</div>
                <div className="db-cat-kv">
                  <span className="db-cat-kv__label">作业 ID</span>
                  <span className="db-cat-kv__val">
                    <button
                      type="button"
                      className="db-namecell__link"
                      style={{ fontSize: 12 }}
                      onClick={async () => {
                        if (await copyText(job.id)) toast.success('已复制作业 ID', job.id);
                      }}
                    >
                      {job.id}
                    </button>
                  </span>
                </div>
                <div className="db-cat-kv">
                  <span className="db-cat-kv__label">负责人</span>
                  <span className="db-cat-kv__val">{job.owner}</span>
                </div>
                <div className="db-cat-kv">
                  <span className="db-cat-kv__label">运行身份 (Run as)</span>
                  <span className="db-cat-kv__val">
                    {spName ? <Tag tone="success">{spName}</Tag> : <Tag tone="neutral">开发试跑 / 未绑服务主体</Tag>}
                  </span>
                </div>
                <Field label="作业名称" error={errors.name}>
                  <Input value={draft.name} disabled={!job.canEdit} onChange={(e) => change({ name: e.target.value })} />
                </Field>
                <Field label="作业说明">
                  <Textarea
                    value={draft.description}
                    disabled={!job.canEdit}
                    placeholder="补充数据产出与下游影响"
                    style={{ minHeight: 56 }}
                    onChange={(e) => change({ description: e.target.value })}
                  />
                </Field>
              </div>

              <div className="db-cat-aside__section">
                <div className="db-cat-aside__title">积木触发器与表资产 (Airflow 3 Assets)</div>
                <Field label="触发模式">
                  <Select
                    aria-label="作业触发模式"
                    value={triggerMode}
                    disabled={!job.canEdit || saving}
                    options={[
                      { value: 'MANUAL', label: '手动触发' },
                      { value: 'CRON', label: '定时 Cron 计划' },
                      { value: 'TABLE_UPDATE', label: '上游表更新触发 (Airflow 3 Asset)' },
                      { value: 'CRON_OR_TABLE_UPDATE', label: '表更新 + 定时兜底 (AssetOrTime)' },
                    ]}
                    onChange={(v) => {
                      const nextMode = v as 'MANUAL' | 'CRON' | 'TABLE_UPDATE' | 'CRON_OR_TABLE_UPDATE';
                      setTriggerMode(nextMode);
                      if (nextMode === 'MANUAL' || nextMode === 'TABLE_UPDATE') {
                        change({ scheduleCron: '' });
                      } else if (!draft.scheduleCron.trim()) {
                        change({ scheduleCron: '0 2 * * *' });
                      }
                    }}
                  />
                </Field>
                {triggerMode === 'CRON' || triggerMode === 'CRON_OR_TABLE_UPDATE' ? (
                  <ScheduleFields
                    cron={draft.scheduleCron}
                    timezone={draft.timezone}
                    allowManual={false}
                    disabled={!job.canEdit || saving}
                    onChange={(cron, zone) => change({ scheduleCron: cron, timezone: zone })}
                  />
                ) : null}

                {triggerMode === 'TABLE_UPDATE' || triggerMode === 'CRON_OR_TABLE_UPDATE' ? (
                  <div className="db-form-stack" style={{ gap: 6, padding: 8, borderRadius: 6, background: 'var(--db-bg-subtle)' }}>
                    <div className="row" style={{ justifyContent: 'space-between', alignItems: 'center' }}>
                      <span style={{ fontSize: 12, fontWeight: 600 }}>订阅上游表资产（输入积木口）</span>
                      <div style={{ width: 128 }}>
                        <Select
                          aria-label="表更新触发逻辑"
                          value={assetLogic}
                          disabled={!job.canEdit}
                          options={[
                            { value: 'ALL', label: '全部就绪 (AND &)' },
                            { value: 'ANY', label: '任一更新 (OR |)' },
                          ]}
                          onChange={(v) => setAssetLogic(v as 'ALL' | 'ANY')}
                        />
                      </div>
                    </div>
                    {assetInputs.length === 0 ? (
                      <span className="db-explorer__hint">请添加至少一张上游表（格式：catalog.schema.table）</span>
                    ) : (
                      <div className="row gap-1" style={{ flexWrap: 'wrap' }}>
                        {assetInputs.map((tbl) => (
                          <Tag key={tbl} tone="warning">
                            {tbl}
                            {job.canEdit ? (
                              <button
                                type="button"
                                style={{ marginLeft: 4, border: 'none', background: 'transparent', cursor: 'pointer' }}
                                onClick={() => setAssetInputs((prev) => prev.filter((x) => x !== tbl))}
                              >
                                ×
                              </button>
                            ) : null}
                          </Tag>
                        ))}
                      </div>
                    )}
                    {job.canEdit ? (
                      <>
                        <div className="row gap-1">
                          <Input
                            value={assetInputDraft}
                            placeholder="如 iceberg.ods.orders"
                            onChange={(e) => setAssetInputDraft(e.target.value)}
                          />
                          <Button
                            size="small"
                            disabled={!assetInputDraft.trim()}
                            onClick={() => {
                              const clean = assetInputDraft.trim().toLowerCase();
                              if (clean && !assetInputs.includes(clean)) {
                                setAssetInputs((prev) => [...prev, clean]);
                              }
                              setAssetInputDraft('');
                            }}
                          >
                            +
                          </Button>
                        </div>
                        {knownOutputTables.filter((t) => !assetInputs.includes(t) && !assetOutputs.includes(t)).length > 0 ? (
                          <div className="row gap-1" style={{ flexWrap: 'wrap', alignItems: 'center' }}>
                            <span className="db-muted" style={{ fontSize: 11 }}>快捷拼接上游产出表：</span>
                            {knownOutputTables
                              .filter((t) => !assetInputs.includes(t) && !assetOutputs.includes(t))
                              .slice(0, 6)
                              .map((t) => (
                                <button
                                  key={t}
                                  type="button"
                                  className="db-btn db-btn--small db-btn--ghost"
                                  style={{ fontSize: 11, padding: '1px 6px' }}
                                  onClick={() => setAssetInputs((prev) => [...prev, t])}
                                >
                                  + {t}
                                </button>
                              ))}
                          </div>
                        ) : null}
                      </>
                    ) : null}
                  </div>
                ) : null}

                <div className="db-form-stack" style={{ gap: 6, padding: 8, borderRadius: 6, background: 'var(--db-bg-subtle)' }}>
                  <div className="row" style={{ justifyContent: 'space-between', alignItems: 'center' }}>
                    <span style={{ fontSize: 12, fontWeight: 600 }}>声明产出表资产（输出积木口）</span>
                    {job.canEdit ? (
                      <Button
                        size="small"
                        variant="ghost"
                        onClick={() => {
                          const detected = extractSqlWriteTables(draft.tasks).filter((t) => !assetInputs.includes(t));
                          if (detected.length === 0) {
                            toast.info('未从任务 SQL 中识别到写入表', '可手动输入 catalog.schema.table');
                            return;
                          }
                          setAssetOutputs((prev) => [...new Set([...prev, ...detected])]);
                          toast.success(`已从 SQL 自动识别 ${detected.length} 张产出表`, detected.join(', '));
                        }}
                      >
                        从 SQL 识别
                      </Button>
                    ) : null}
                  </div>
                  {assetOutputs.length === 0 ? (
                    <span className="db-explorer__hint">声明后，整单成功时发射 Airflow 3 Asset 事件自动触发下游</span>
                  ) : (
                    <div className="row gap-1" style={{ flexWrap: 'wrap' }}>
                      {assetOutputs.map((tbl) => (
                        <Tag key={tbl} tone="teal">
                          {tbl}
                          {job.canEdit ? (
                            <button
                              type="button"
                              style={{ marginLeft: 4, border: 'none', background: 'transparent', cursor: 'pointer' }}
                              onClick={() => setAssetOutputs((prev) => prev.filter((x) => x !== tbl))}
                            >
                              ×
                            </button>
                          ) : null}
                        </Tag>
                      ))}
                    </div>
                  )}
                  {job.canEdit ? (
                    <div className="row gap-1">
                      <Input
                        value={assetOutputDraft}
                        placeholder="如 iceberg.dwd.order_fact"
                        onChange={(e) => setAssetOutputDraft(e.target.value)}
                      />
                      <Button
                        size="small"
                        disabled={!assetOutputDraft.trim()}
                        onClick={() => {
                          const clean = assetOutputDraft.trim().toLowerCase();
                          if (clean && !assetOutputs.includes(clean)) {
                            setAssetOutputs((prev) => [...prev, clean]);
                          }
                          setAssetOutputDraft('');
                        }}
                      >
                        +
                      </Button>
                    </div>
                  ) : null}
                </div>

                <Switch
                  checked={draft.enabled}
                  disabled={!job.canEdit}
                  onChange={(next) => change({ enabled: next })}
                  label="启用自动触发计划"
                />
                {!controlled ? (
                  <JobBusinessDateFields
                    tasks={draft.tasks}
                    timezone={draft.timezone}
                    disabled={!job.canEdit || saving}
                    error={errors.businessDate}
                    onChange={(offset) => change({ tasks: setBusinessDate(draft.tasks, offset) })}
                  />
                ) : null}
              </div>

              <div className="db-cat-aside__section">
                <div className="db-cat-aside__title">作业参数 (Job parameters)</div>
                {Object.keys(parameters).length === 0 ? (
                  <span className="db-explorer__hint">暂无默认参数</span>
                ) : (
                  <div className="db-form-stack" style={{ gap: 6 }}>
                    {Object.entries(parameters).map(([k, v]) => (
                      <div key={k} className="row" style={{ justifyContent: 'space-between', fontSize: 12 }}>
                        <code>{k} = {v}</code>
                        {job.canEdit ? (
                          <button
                            type="button"
                            style={{ border: 'none', background: 'transparent', cursor: 'pointer', color: 'var(--db-text-subtle)' }}
                            onClick={() => {
                              const next = { ...parameters };
                              delete next[k];
                              setParameters(next);
                            }}
                          >
                            ×
                          </button>
                        ) : null}
                      </div>
                    ))}
                  </div>
                )}
                {job.canEdit ? (
                  <div className="row gap-1">
                    <Input value={paramKey} placeholder="键" onChange={(e) => setParamKey(e.target.value)} />
                    <Input value={paramVal} placeholder="默认值" onChange={(e) => setParamVal(e.target.value)} />
                    <Button
                      size="small"
                      disabled={!paramKey.trim()}
                      onClick={() => {
                        setParameters((p) => ({ ...p, [paramKey.trim()]: paramVal.trim() }));
                        setParamKey('');
                        setParamVal('');
                      }}
                    >
                      +
                    </Button>
                  </div>
                ) : null}
              </div>

              <div className="db-cat-aside__section">
                <div className="db-cat-aside__title">标签 (Tags)</div>
                <Input
                  value={draft.tagsText}
                  disabled={!job.canEdit}
                  placeholder="逗号分隔，如：销售分析, 核心日调"
                  onChange={(e) => change({ tagsText: e.target.value })}
                />
              </div>

              <div className="db-cat-aside__section">
                <div className="db-cat-aside__title">通知与耗时阈值</div>
                <Input
                  value={notifications.webhookUrl ?? ''}
                  disabled={!job.canEdit}
                  placeholder="告警 Webhook URL（选填）"
                  onChange={(e) => setNotifications((n) => ({ ...n, webhookUrl: e.target.value }))}
                />
                <div className="row gap-2" style={{ flexWrap: 'wrap', fontSize: 12 }}>
                  <label className="row gap-1">
                    <input
                      type="checkbox"
                      disabled={!job.canEdit}
                      checked={Boolean(notifications.onFailure)}
                      onChange={(e) => setNotifications((n) => ({ ...n, onFailure: e.target.checked }))}
                    />
                    失败告警
                  </label>
                  <label className="row gap-1">
                    <input
                      type="checkbox"
                      disabled={!job.canEdit}
                      checked={Boolean(notifications.onSuccess)}
                      onChange={(e) => setNotifications((n) => ({ ...n, onSuccess: e.target.checked }))}
                    />
                    成功通知
                  </label>
                  <label className="row gap-1">
                    <input
                      type="checkbox"
                      disabled={!job.canEdit}
                      checked={Boolean(notifications.onDurationWarning)}
                      onChange={(e) => setNotifications((n) => ({ ...n, onDurationWarning: e.target.checked }))}
                    />
                    超时预警
                  </label>
                </div>
                <Field label="耗时预警阈值（秒）">
                  <Input
                    type="number"
                    min={10}
                    max={86400}
                    value={durationThresholdSec}
                    disabled={!job.canEdit}
                    placeholder="如 600"
                    onChange={(e) => setDurationThresholdSec(e.target.value)}
                  />
                </Field>
                {job.canEdit ? (
                  <Button
                    size="small"
                    icon="bell"
                    loading={testingWebhook}
                    disabled={!job.notifications?.webhookUrl?.trim() || testingWebhook}
                    onClick={async () => {
                      setTestingWebhook(true);
                      try {
                        const res = await engineeringApi.testJobNotification(job.id);
                        if (res.delivered) {
                          toast.success('Webhook 测试告警已送达', `${res.targetHost} · HTTP ${res.httpStatus}`);
                        } else {
                          toast.warning('Webhook 返回非 2xx 状态', `${res.targetHost} · HTTP ${res.httpStatus}`);
                        }
                      } catch (err) {
                        toast.error('Webhook 测试失败', safeErrMsg(err));
                      } finally {
                        setTestingWebhook(false);
                      }
                    }}
                  >
                    测试已保存的 Webhook
                  </Button>
                ) : null}
              </div>

              <div className="db-cat-aside__section">
                <div className="db-cat-aside__title">并发与容错高级设置</div>
                <Switch
                  checked={queueEnabled}
                  disabled={!job.canEdit}
                  onChange={setQueueEnabled}
                  label="启用并发排队 (Queue)"
                />
                <div className="db-form-grid">
                  <Field label="最大并发运行数">
                    <Input
                      type="number"
                      min={1}
                      max={20}
                      value={maxConcurrentRuns}
                      disabled={!job.canEdit}
                      onChange={(e) => setMaxConcurrentRuns(e.target.value)}
                    />
                  </Field>
                  <Field label="单任务重试 (0-5)" error={errors.maxRetries}>
                    <Input
                      type="number"
                      min={0}
                      max={5}
                      value={draft.maxRetries}
                      disabled={!job.canEdit}
                      onChange={(e) => change({ maxRetries: e.target.value })}
                    />
                  </Field>
                </div>
                <Field label="单任务超时（秒）" error={errors.timeoutSec}>
                  <Input
                    type="number"
                    min={10}
                    max={3600}
                    value={draft.timeoutSec}
                    disabled={!job.canEdit}
                    onChange={(e) => change({ timeoutSec: e.target.value })}
                  />
                </Field>
                {job.canManageAcl ? (
                  <Button size="small" icon="users" onClick={() => onOpenAcl(job)}>
                    管理作业权限 (ACL)
                  </Button>
                ) : null}
              </div>
            </aside>
          </div>
        ) : (
          /* Runs Tab: Task Matrix + Runs list */
          <div className="db-form-stack" style={{ gap: 16 }}>
            <KpiStrip
              items={[
                { label: '近 30 次运行', value: runs.length },
                { label: '成功', value: runs.filter((r) => r.status === 'SUCCEEDED').length },
                { label: '失败', value: runs.filter((r) => r.status === 'FAILED').length },
                { label: '运行中 / 排队', value: runs.filter((r) => r.status === 'RUNNING' || r.status === 'QUEUED').length },
              ]}
            />

            {runsLoading ? (
              <div style={{ padding: 40, textAlign: 'center' }}>
                <Spinner size={22} label="正在加载运行矩阵与历史…" />
              </div>
            ) : runs.length === 0 ? (
              <EmptyState
                icon="play-circle"
                title="该作业暂无运行记录"
                description="点击右上角「立即运行」后，将在此展示任务 × 运行状态矩阵与详细耗时记录。"
                actions={
                  <Button variant="primary" onClick={() => onRun(job)}>
                    立即运行一次
                  </Button>
                }
              />
            ) : (
              <>
                {selectedRun ? (
                  <div className="lh-card" style={{ padding: 14 }}>
                    <div className="row" style={{ justifyContent: 'space-between', marginBottom: 10 }}>
                      <strong style={{ fontSize: 13 }}>任务 × 近期运行状态矩阵（点击列切换运行）</strong>
                      <Button size="small" variant="ghost" icon="arrow-up-right" onClick={() => navigate('runs', { id: job.id })}>
                        打开完整运行日志与局部重跑面板
                      </Button>
                    </div>
                    <JobRunMatrix selected={selectedRun} runs={runs} onSelect={setSelectedRun} />
                  </div>
                ) : null}

                <div className="db-page__tablewrap">
                  <table className="db-table">
                    <thead>
                      <tr>
                        <th>运行 ID</th>
                        <th>状态</th>
                        <th>触发方式</th>
                        <th>触发人</th>
                        <th>总耗时</th>
                        <th>开始时间</th>
                        <th style={{ textAlign: 'right' }}>操作</th>
                      </tr>
                    </thead>
                    <tbody>
                      {runs.map((r) => (
                        <tr key={r.id}>
                          <td>
                            <button type="button" className="db-namecell__link" onClick={() => setSelectedRun(r)}>
                              {r.id}
                            </button>
                          </td>
                          <td><RunStatusTag status={r.status} /></td>
                          <td><Tag>{r.triggerType}</Tag></td>
                          <td>{r.triggeredBy}</td>
                          <td className="db-nowrap">{formatDuration(r.durationMs)}</td>
                          <td className="db-nowrap">{formatDateTime(r.startedAt)}</td>
                          <td style={{ textAlign: 'right' }}>
                            <Button size="small" variant="ghost" onClick={() => navigate('runs', { id: job.id })}>
                              日志与局部重跑
                            </Button>
                          </td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              </>
            )}
          </div>
        )}
      </div>

      {codeModalOpen ? <JobCodeModal jobId={job.id} jobName={job.name} onClose={() => setCodeModalOpen(false)} /> : null}
    </div>
  );
};
