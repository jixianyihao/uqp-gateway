/**
 * Runs 标签页的内容（`/jobs/runs`）。
 *
 * 结构按 `.refs/runs.md` 对齐：工具行（Name 多选、单选组、Run as 多选、Start / End 时间区间、
 * Run status、Error code、Run ID、右侧 Create 下拉）、时间堆叠直方图，
 * 以及列 `Start time | Name | Type | Run as | Launched | Duration | Status | Error code | Run parameters`
 * 的表格（`Customize columns` 里 9 项可定制，Status 与 Error code 是固定列，不在可定制列表里）。
 */

import React, { useMemo, useState } from 'react';
import { Drawer, Dropdown, Input, Menu, MenuItem, Segmented, StatusIndicator } from '../../components';
import { Icon } from '../../icons/Icon';
import { formatDateTime, formatDuration } from '../../lib/format';
import { CellText, LpBody, LpEmpty, LpMain, LpTable, LpToolbar, RowLink, type LpColumn } from '../shared';
import { CreateMenu, MultiSelectFilter, SingleSelectFilter } from '../jobs/controls';
import { isPipeline, useJobsRunsStore, type JobType, type RunRow, type RunStatus } from '../jobs/store';
import { RunHistogram } from './RunHistogram';

type Scope = 'all' | 'jobs' | 'pipelines';

type ColumnKey =
  | 'start-time'
  | 'end-time'
  | 'run-id'
  | 'name'
  | 'type'
  | 'run-as'
  | 'launched'
  | 'duration'
  | 'status'
  | 'error-code'
  | 'run-parameters';

interface ColumnDef {
  key: ColumnKey;
  label: string;
  grow: number;
  /** 固定列：始终显示，且不出现在 `Customize columns` 里。 */
  fixed?: boolean;
  /** 默认是否显示（原版默认列不含 End time / Run ID）。 */
  defaultVisible?: boolean;
}

const COLUMNS: ColumnDef[] = [
  { key: 'start-time', label: 'Start time', grow: 170, defaultVisible: true },
  { key: 'end-time', label: 'End time', grow: 170 },
  { key: 'run-id', label: 'Run ID', grow: 160 },
  { key: 'name', label: 'Name', grow: 220, defaultVisible: true },
  { key: 'type', label: 'Type', grow: 130, defaultVisible: true },
  { key: 'run-as', label: 'Run as', grow: 180, defaultVisible: true },
  { key: 'launched', label: 'Launched', grow: 120, defaultVisible: true },
  { key: 'duration', label: 'Duration', grow: 120, defaultVisible: true },
  { key: 'status', label: 'Status', grow: 130, fixed: true },
  { key: 'error-code', label: 'Error code', grow: 140, fixed: true },
  { key: 'run-parameters', label: 'Run parameters', grow: 220, defaultVisible: true },
];

const SCOPES: Array<{ value: Scope; label: string }> = [
  { value: 'all', label: 'All' },
  { value: 'jobs', label: 'Jobs' },
  { value: 'pipelines', label: 'Pipelines' },
];

const STATUS_TONE: Record<RunStatus, { tone: 'success' | 'failed' | 'stopped' | 'running' | 'cancelled'; label: string }> = {
  Succeeded: { tone: 'success', label: 'Succeeded' },
  Failed: { tone: 'failed', label: 'Failed' },
  Skipped: { tone: 'stopped', label: 'Skipped' },
  Running: { tone: 'running', label: 'Running' },
  Cancelled: { tone: 'cancelled', label: 'Cancelled' },
};

export interface RunsPanelProps {
  onCreate: (type: JobType) => void;
}

export const RunsPanel: React.FC<RunsPanelProps> = ({ onCreate }) => {
  const runs = useJobsRunsStore((state) => state.runs);

  const [names, setNames] = useState<string[]>([]);
  const [scope, setScope] = useState<Scope>('all');
  const [runAs, setRunAs] = useState<string[]>([]);
  const [startFrom, setStartFrom] = useState('');
  const [startTo, setStartTo] = useState('');
  const [status, setStatus] = useState('');
  const [errorCode, setErrorCode] = useState('');
  const [runId, setRunId] = useState('');
  const [visibleColumns, setVisibleColumns] = useState<Record<ColumnKey, boolean>>(() =>
    COLUMNS.reduce(
      (acc, column) => ({ ...acc, [column.key]: column.fixed ? true : column.defaultVisible === true }),
      {} as Record<ColumnKey, boolean>,
    ),
  );
  const [detailId, setDetailId] = useState<string | null>(null);

  const nameOptions = useMemo(() => {
    const set = new Set<string>();
    for (const run of runs) set.add(run.jobName);
    return [...set].sort();
  }, [runs]);

  const runAsOptions = useMemo(() => {
    const set = new Set<string>();
    for (const run of runs) set.add(run.runAs);
    return [...set].sort();
  }, [runs]);

  const statusOptions = useMemo(() => {
    const set = new Set<string>();
    for (const run of runs) set.add(run.status);
    return [...set].sort();
  }, [runs]);

  const errorCodeOptions = useMemo(() => {
    const set = new Set<string>();
    for (const run of runs) if (run.errorCode) set.add(run.errorCode);
    return [...set].sort();
  }, [runs]);

  const rows = useMemo(() => {
    const from = startFrom ? new Date(startFrom).getTime() : null;
    const to = startTo ? new Date(startTo).getTime() : null;
    const term = runId.trim().toLowerCase();
    return runs.filter((run) => {
      if (scope === 'jobs' && run.jobType !== 'Job') return false;
      if (scope === 'pipelines' && !isPipeline(run.jobType)) return false;
      if (names.length > 0 && !names.includes(run.jobName)) return false;
      if (runAs.length > 0 && !runAs.includes(run.runAs)) return false;
      if (status && run.status !== status) return false;
      if (errorCode && run.errorCode !== errorCode) return false;
      if (term && !run.id.toLowerCase().includes(term)) return false;
      const started = new Date(run.startedAt).getTime();
      if (from !== null && started < from) return false;
      if (to !== null && started > to) return false;
      return true;
    });
  }, [runs, scope, names, runAs, status, errorCode, runId, startFrom, startTo]);

  const columns = useMemo<Array<LpColumn<RunRow>>>(() => {
    const list: Array<LpColumn<RunRow>> = [];
    for (const column of COLUMNS) {
      if (!column.fixed && !visibleColumns[column.key]) continue;
      switch (column.key) {
        case 'start-time':
          list.push({
            key: 'start-time',
            label: 'Start time',
            grow: column.grow,
            render: (row) => <CellText>{formatDateTime(row.startedAt)}</CellText>,
          });
          break;
        case 'end-time':
          list.push({
            key: 'end-time',
            label: 'End time',
            grow: column.grow,
            render: (row) => <CellText>{formatDateTime(row.endedAt)}</CellText>,
          });
          break;
        case 'run-id':
          list.push({
            key: 'run-id',
            label: 'Run ID',
            grow: column.grow,
            render: (row) => <CellText>{row.id}</CellText>,
          });
          break;
        case 'name':
          list.push({
            key: 'name',
            label: 'Name',
            grow: column.grow,
            render: (row) => <RowLink onClick={() => setDetailId(row.id)}>{row.jobName}</RowLink>,
          });
          break;
        case 'type':
          list.push({
            key: 'type',
            label: 'Type',
            grow: column.grow,
            render: (row) => <CellText>{row.jobType}</CellText>,
          });
          break;
        case 'run-as':
          list.push({
            key: 'run-as',
            label: 'Run as',
            grow: column.grow,
            render: (row) => <CellText>{row.runAs}</CellText>,
          });
          break;
        case 'launched':
          list.push({
            key: 'launched',
            label: 'Launched',
            grow: column.grow,
            render: (row) => <CellText>{row.launchedBy}</CellText>,
          });
          break;
        case 'duration':
          list.push({
            key: 'duration',
            label: 'Duration',
            grow: column.grow,
            render: (row) => <CellText>{formatDuration(row.durationMs)}</CellText>,
          });
          break;
        case 'status':
          list.push({
            key: 'status',
            label: 'Status',
            grow: column.grow,
            render: (row) => (
              <StatusIndicator status={STATUS_TONE[row.status].tone} label={STATUS_TONE[row.status].label} />
            ),
          });
          break;
        case 'error-code':
          list.push({
            key: 'error-code',
            label: 'Error code',
            grow: column.grow,
            render: (row) => <CellText>{row.errorCode ?? '—'}</CellText>,
          });
          break;
        case 'run-parameters':
          list.push({
            key: 'run-parameters',
            label: 'Run parameters',
            grow: column.grow,
            render: (row) => <CellText title={row.parameters.join(', ')}>{row.parameters.join(', ') || '—'}</CellText>,
          });
          break;
      }
    }
    return list;
  }, [visibleColumns]);

  const headerActions = (
    <Dropdown
      align="end"
      trigger={({ 'aria-expanded': expanded, 'aria-haspopup': haspopup }) => (
        <button
          type="button"
          className="db-lp__iconbtn"
          aria-label="Customize columns"
          aria-expanded={expanded}
          aria-haspopup={haspopup}
        >
          <Icon name="columns" size={16} />
        </button>
      )}
    >
      <Menu>
        {COLUMNS.filter((column) => !column.fixed).map((column) => (
          <MenuItem
            key={column.key}
            checkable
            checked={visibleColumns[column.key]}
            label={column.label}
            closeOnSelect={false}
            onSelect={() => setVisibleColumns((prev) => ({ ...prev, [column.key]: !prev[column.key] }))}
          />
        ))}
      </Menu>
    </Dropdown>
  );

  const detail = detailId ? (runs.find((run) => run.id === detailId) ?? null) : null;

  return (
    <>
      <LpToolbar>
        <MultiSelectFilter label="Name" options={nameOptions} selected={names} onChange={setNames} />
        <Segmented
          className="db-runs__scope"
          options={SCOPES}
          value={scope}
          onChange={(value) => setScope(value as Scope)}
          ariaLabel="Filter runs by type"
        />
        <MultiSelectFilter
          label="Run as"
          options={runAsOptions}
          selected={runAs}
          onChange={setRunAs}
          testId="run-as-filter-label"
        />
        <div className="db-runs__date">
          <span className="db-runs__datelabel">Start:</span>
          <div className="db-runs__dateinput">
            <Input
              type="datetime-local"
              size="small"
              aria-label="Start time from"
              value={startFrom}
              onChange={(event) => setStartFrom(event.target.value)}
            />
          </div>
          <button type="button" className="db-runs__clear" onClick={() => setStartFrom('')}>
            Clear date
          </button>
        </div>
        <div className="db-runs__date">
          <span className="db-runs__datelabel">End:</span>
          <div className="db-runs__dateinput">
            <Input
              type="datetime-local"
              size="small"
              aria-label="Start time to"
              value={startTo}
              onChange={(event) => setStartTo(event.target.value)}
            />
          </div>
          <button type="button" className="db-runs__clear" onClick={() => setStartTo('')}>
            Clear date
          </button>
        </div>
        <SingleSelectFilter
          label="Run status"
          options={statusOptions}
          value={status}
          onChange={setStatus}
        />
        <SingleSelectFilter
          label="Error code"
          options={errorCodeOptions}
          value={errorCode}
          onChange={setErrorCode}
        />
        <div className="db-runs__runid">
          <Input
            size="small"
            aria-label="Run ID"
            placeholder="Run ID"
            value={runId}
            onChange={(event) => setRunId(event.target.value)}
          />
        </div>
        <span className="spacer" />
        <CreateMenu onCreate={onCreate} />
      </LpToolbar>

      <RunHistogram runs={rows} />

      <LpBody>
        <LpMain>
          <LpTable
            ariaLabel="Runs"
            columns={columns}
            rows={rows}
            getRowKey={(row) => row.id}
            headerActions={headerActions}
            empty={<LpEmpty title="No runs found." />}
          />
        </LpMain>
      </LpBody>

      <Drawer open={detail !== null} onClose={() => setDetailId(null)} title={detail?.jobName} width={520}>
        {detail ? (
          <div className="db-jobs__detail">
            <div className="db-jobs__detail-type">
              <Icon name={detail.jobType === 'Job' ? 'play' : 'workflow'} />
              {detail.jobType}
            </div>
            <dl className="db-jobs__kv">
              <dt>Run ID</dt>
              <dd>{detail.id}</dd>
              <dt>Start time</dt>
              <dd>{formatDateTime(detail.startedAt)}</dd>
              <dt>End time</dt>
              <dd>{formatDateTime(detail.endedAt)}</dd>
              <dt>Duration</dt>
              <dd>{formatDuration(detail.durationMs)}</dd>
              <dt>Status</dt>
              <dd>
                <StatusIndicator status={STATUS_TONE[detail.status].tone} label={STATUS_TONE[detail.status].label} />
              </dd>
              <dt>Error code</dt>
              <dd>{detail.errorCode ?? '—'}</dd>
              <dt>Launched</dt>
              <dd>{detail.launchedBy}</dd>
              <dt>Run as</dt>
              <dd>{detail.runAs}</dd>
              <dt>Run parameters</dt>
              <dd>{detail.parameters.join(', ') || '—'}</dd>
            </dl>
          </div>
        ) : null}
      </Drawer>
    </>
  );
};
