/**
 * Jobs & Pipelines / Runs 的公共外壳。
 *
 * 原版里这两个页面是同一个外壳（`/jobs` 与 `/jobs/runs`）的两个标签页：标题、可关闭的
 * ZeroOps 促销横幅、`Jobs & pipelines` | `Runs` 标签页与右侧的 `Send feedback` 都是共用的，
 * 只有标签页下面的内容不同。本工程把它们拆成两个路由，共用这份外壳实现。
 */

import React, { useState } from 'react';
import { Button, IconButton, toast } from '../../components';
import { Icon } from '../../icons/Icon';
import { LinkButton, ListPage, LpTabs, PageTitle } from '../shared';
import { JobsPanel } from './JobsPanel';
import { CREATE_ENTRIES, type JobType } from './store';
import { RunsPanel } from '../runs/RunsPanel';
import '../../styles/pages-jobs.css';
import '../../styles/pages-runs.css';

export type JobsRunsTab = 'jobs' | 'runs';

export interface JobsRunsShellProps {
  /** 初始选中的标签页。 */
  initialTab: JobsRunsTab;
}

const CREATE_ICONS: Record<JobType, 'play' | 'workflow' | 'data-ingestion'> = {
  Job: 'play',
  'ETL pipeline': 'workflow',
  'Ingestion pipeline': 'data-ingestion',
};

export const JobsRunsShell: React.FC<JobsRunsShellProps> = ({ initialTab }) => {
  const [tab, setTab] = useState<JobsRunsTab>(initialTab);
  const [promoVisible, setPromoVisible] = useState(true);
  const [createOpen, setCreateOpen] = useState(true);

  const handleCreate = (type: JobType) =>
    toast.info(`Create ${type}`, 'This replica does not create jobs or pipelines.');

  return (
    <ListPage className="db-jobs-page">
      <PageTitle title="Jobs & Pipelines" />

      {promoVisible ? (
        <div className="db-jobs__promorow">
          <div className="db-jobs__promo">
            <span className="db-jobs__promo-text">
              <strong>ZeroOps</strong>
              <span>Run and monitor your jobs with ZeroOps.</span>
            </span>
            <Button
              size="small"
              variant="primary"
              onClick={() => toast.info('Open ZeroOps', 'This replica does not link to ZeroOps.')}
            >
              Open ZeroOps
            </Button>
            <IconButton
              icon="close"
              label="Dismiss"
              size="small"
              noTooltip
              onClick={() => setPromoVisible(false)}
            />
          </div>
        </div>
      ) : null}

      <div className="db-jobs__tabrow">
        <LpTabs
          ariaLabel="Jobs and pipelines"
          value={tab}
          onChange={(id) => setTab(id as JobsRunsTab)}
          tabs={[
            { id: 'jobs', label: 'Jobs & pipelines' },
            { id: 'runs', label: 'Runs' },
          ]}
        />
        <LinkButton onClick={() => toast.info('Send feedback', 'This replica does not submit feedback.')}>
          Send feedback
        </LinkButton>
      </div>

      {tab === 'jobs' ? (
        <section className="db-jobs__createwrap">
          <button
            type="button"
            className="db-jobs__createheader"
            aria-expanded={createOpen}
            onClick={() => setCreateOpen((value) => !value)}
          >
            <Icon name={createOpen ? 'chevron-down' : 'chevron-right'} />
            <span>Create new</span>
          </button>
          {createOpen ? (
            <div className="db-jobs__create">
              {CREATE_ENTRIES.map((entry) => (
                <button
                  key={entry.type}
                  type="button"
                  className="db-jobs__createcard"
                  onClick={() => handleCreate(entry.type)}
                >
                  <span className="db-jobs__createcard-title">
                    <Icon name={CREATE_ICONS[entry.type]} />
                    {entry.type}
                  </span>
                  <span className="db-jobs__createcard-desc">{entry.description}</span>
                </button>
              ))}
            </div>
          ) : null}
        </section>
      ) : null}

      {tab === 'jobs' ? <JobsPanel onCreate={handleCreate} /> : <RunsPanel onCreate={handleCreate} />}
    </ListPage>
  );
};
