/**
 * Jobs & Pipelines 标签页的内容（`/jobs`）。
 *
 * 结构按 `.refs/jobs.md` 对齐：工具行（搜索框 + 单选组 + Tags / Run as 多选 + 右侧 Create 下拉）、
 * 默认列 `Name | Type | Tags | Run as | Trigger | Recent runs`、表头右侧的 `Customize columns`
 * 图标按钮，以及空态 `No jobs or pipelines found.`。
 */

import React, { useMemo, useState } from 'react';
import { Drawer, Dropdown, Menu, MenuItem, Segmented } from '../../components';
import { Icon } from '../../icons/Icon';
import { CURRENT_USER } from '../../store/seed';
import {
  CellText,
  LpBody,
  LpEmpty,
  LpMain,
  LpSearch,
  LpTable,
  LpToolbar,
  MetaText,
  RowLink,
  TagList,
  type LpColumn,
} from '../shared';
import { CreateMenu, MultiSelectFilter, RecentRunsDots } from './controls';
import { isPipeline, useJobsRunsStore, type JobRow, type JobType } from './store';

type Scope = 'all' | 'jobs' | 'pipelines' | 'owned' | 'accessible' | 'favorites';

type ColumnKey =
  | 'name'
  | 'type'
  | 'tags'
  | 'id'
  | 'run-as'
  | 'created-by'
  | 'location'
  | 'tasks'
  | 'compute'
  | 'trigger'
  | 'trigger-details'
  | 'recent-runs';

interface ColumnDef {
  key: ColumnKey;
  label: string;
  grow: number;
  defaultVisible: boolean;
}

/** 可选列。`Customize columns` 菜单里是这 12 项，默认显示其中 6 项。 */
const COLUMNS: ColumnDef[] = [
  { key: 'name', label: 'Name', grow: 264, defaultVisible: true },
  { key: 'type', label: 'Type', grow: 130, defaultVisible: true },
  { key: 'tags', label: 'Tags', grow: 160, defaultVisible: true },
  { key: 'id', label: 'ID', grow: 180, defaultVisible: false },
  { key: 'run-as', label: 'Run as', grow: 180, defaultVisible: true },
  { key: 'created-by', label: 'Created by', grow: 180, defaultVisible: false },
  { key: 'location', label: 'Location', grow: 230, defaultVisible: false },
  { key: 'tasks', label: 'Tasks', grow: 90, defaultVisible: false },
  { key: 'compute', label: 'Compute', grow: 140, defaultVisible: false },
  { key: 'trigger', label: 'Trigger', grow: 130, defaultVisible: true },
  { key: 'trigger-details', label: 'Trigger details', grow: 210, defaultVisible: false },
  { key: 'recent-runs', label: 'Recent runs', grow: 150, defaultVisible: true },
];

const SCOPES: Array<{ value: Scope; label: string }> = [
  { value: 'all', label: 'All' },
  { value: 'jobs', label: 'Jobs' },
  { value: 'pipelines', label: 'Pipelines' },
  { value: 'owned', label: 'Owned by me' },
  { value: 'accessible', label: 'Accessible by me' },
  { value: 'favorites', label: 'Favorites' },
];

const initialColumns = (): Record<ColumnKey, boolean> =>
  COLUMNS.reduce(
    (acc, column) => ({ ...acc, [column.key]: column.defaultVisible }),
    {} as Record<ColumnKey, boolean>,
  );

export interface JobsPanelProps {
  /** 点 `Create` 或入口卡时的回调（由外壳统一处理提示）。 */
  onCreate: (type: JobType) => void;
}

export const JobsPanel: React.FC<JobsPanelProps> = ({ onCreate }) => {
  const jobs = useJobsRunsStore((state) => state.jobs);

  const [search, setSearch] = useState('');
  const [scope, setScope] = useState<Scope>('all');
  const [tags, setTags] = useState<string[]>([]);
  const [runAs, setRunAs] = useState<string[]>([]);
  const [visibleColumns, setVisibleColumns] = useState<Record<ColumnKey, boolean>>(initialColumns);
  const [detailId, setDetailId] = useState<string | null>(null);

  const tagOptions = useMemo(() => {
    const set = new Set<string>();
    for (const job of jobs) for (const tag of job.tags) set.add(tag);
    return [...set].sort();
  }, [jobs]);

  const runAsOptions = useMemo(() => {
    const set = new Set<string>();
    for (const job of jobs) set.add(job.runAs);
    return [...set].sort();
  }, [jobs]);

  const rows = useMemo(() => {
    const term = search.trim().toLowerCase();
    return jobs.filter((job) => {
      if (scope === 'jobs' && job.type !== 'Job') return false;
      if (scope === 'pipelines' && !isPipeline(job.type)) return false;
      if (scope === 'owned' && job.createdBy !== CURRENT_USER.email) return false;
      if (scope === 'accessible' && job.createdBy !== CURRENT_USER.email && job.runAs !== CURRENT_USER.email) {
        return false;
      }
      if (scope === 'favorites' && !job.favorite) return false;
      if (tags.length > 0 && !tags.some((tag) => job.tags.includes(tag))) return false;
      if (runAs.length > 0 && !runAs.includes(job.runAs)) return false;
      if (!term) return true;
      return job.name.toLowerCase().includes(term) || job.id.toLowerCase().includes(term);
    });
  }, [jobs, search, scope, tags, runAs]);

  const columns = useMemo<Array<LpColumn<JobRow>>>(() => {
    const list: Array<LpColumn<JobRow>> = [];
    for (const column of COLUMNS) {
      if (!visibleColumns[column.key]) continue;
      switch (column.key) {
        case 'name':
          list.push({
            key: 'name',
            label: 'Name',
            grow: column.grow,
            render: (row) => <RowLink onClick={() => setDetailId(row.id)}>{row.name}</RowLink>,
          });
          break;
        case 'type':
          list.push({
            key: 'type',
            label: 'Type',
            grow: column.grow,
            render: (row) => <CellText>{row.type}</CellText>,
          });
          break;
        case 'tags':
          list.push({
            key: 'tags',
            label: 'Tags',
            grow: column.grow,
            render: (row) => <TagList tags={row.tags} max={2} />,
          });
          break;
        case 'id':
          list.push({
            key: 'id',
            label: 'ID',
            grow: column.grow,
            render: (row) => <CellText>{row.id}</CellText>,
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
        case 'created-by':
          list.push({
            key: 'created-by',
            label: 'Created by',
            grow: column.grow,
            render: (row) => <CellText>{row.createdBy}</CellText>,
          });
          break;
        case 'location':
          list.push({
            key: 'location',
            label: 'Location',
            grow: column.grow,
            render: (row) => <MetaText>{row.location}</MetaText>,
          });
          break;
        case 'tasks':
          list.push({
            key: 'tasks',
            label: 'Tasks',
            grow: column.grow,
            render: (row) => <CellText>{row.tasks}</CellText>,
          });
          break;
        case 'compute':
          list.push({
            key: 'compute',
            label: 'Compute',
            grow: column.grow,
            render: (row) => <CellText>{row.compute}</CellText>,
          });
          break;
        case 'trigger':
          list.push({
            key: 'trigger',
            label: 'Trigger',
            grow: column.grow,
            render: (row) => <CellText>{row.trigger}</CellText>,
          });
          break;
        case 'trigger-details':
          list.push({
            key: 'trigger-details',
            label: 'Trigger details',
            grow: column.grow,
            render: (row) => <CellText>{row.triggerDetails}</CellText>,
          });
          break;
        case 'recent-runs':
          list.push({
            key: 'recent-runs',
            label: 'Recent runs',
            grow: column.grow,
            render: (row) => <RecentRunsDots statuses={row.recentRuns} />,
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
        {COLUMNS.map((column) => (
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

  const detail = detailId ? (jobs.find((job) => job.id === detailId) ?? null) : null;

  return (
    <>
      <LpToolbar>
        <LpSearch
          compact
          className="db-jobs__search"
          value={search}
          onChange={setSearch}
          placeholder="Filter by name or ID substring"
          ariaLabel="Filter by name or ID substring"
        />
        <Segmented
          className="db-jobs__scope"
          options={SCOPES}
          value={scope}
          onChange={(value) => setScope(value as Scope)}
          ariaLabel="Filter jobs and pipelines"
        />
        <MultiSelectFilter label="Tags" options={tagOptions} selected={tags} onChange={setTags} />
        <MultiSelectFilter
          label="Run as"
          options={runAsOptions}
          selected={runAs}
          onChange={setRunAs}
          testId="run-as-filters"
        />
        <span className="spacer" />
        <CreateMenu onCreate={onCreate} />
      </LpToolbar>

      <LpBody>
        <LpMain>
          <LpTable
            ariaLabel="Jobs and pipelines"
            columns={columns}
            rows={rows}
            getRowKey={(row) => row.id}
            headerActions={headerActions}
            empty={<LpEmpty title="No jobs or pipelines found." />}
          />
        </LpMain>
      </LpBody>

      <Drawer open={detail !== null} onClose={() => setDetailId(null)} title={detail?.name} width={520}>
        {detail ? (
          <div className="db-jobs__detail">
            <div className="db-jobs__detail-type">
              <Icon name={detail.type === 'Job' ? 'play' : 'workflow'} />
              {detail.type}
            </div>
            <dl className="db-jobs__kv">
              <dt>ID</dt>
              <dd>{detail.id}</dd>
              <dt>Type</dt>
              <dd>{detail.type}</dd>
              <dt>Tags</dt>
              <dd>
                <TagList tags={detail.tags} max={6} />
              </dd>
              <dt>Run as</dt>
              <dd>{detail.runAs}</dd>
              <dt>Created by</dt>
              <dd>{detail.createdBy}</dd>
              <dt>Location</dt>
              <dd>{detail.location}</dd>
              <dt>Tasks</dt>
              <dd>{detail.tasks}</dd>
              <dt>Compute</dt>
              <dd>{detail.compute}</dd>
              <dt>Trigger</dt>
              <dd>
                {detail.trigger} — {detail.triggerDetails}
              </dd>
              <dt>Recent runs</dt>
              <dd>
                <RecentRunsDots statuses={detail.recentRuns} />
              </dd>
            </dl>
          </div>
        ) : null}
      </Drawer>
    </>
  );
};
