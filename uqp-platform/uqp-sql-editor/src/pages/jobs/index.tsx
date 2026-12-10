/**
 * Jobs & Pipelines 页面（`/jobs`）。
 *
 * 外壳（标题 / 横幅 / 标签页 / `Create new` 折叠区）与 Runs 标签页共用，
 * 实现在 `src/pages/jobs/Shell.tsx`。
 */

import React from 'react';
import { JobsRunsShell } from './Shell';

export const JobsPage: React.FC = () => <JobsRunsShell initialTab="jobs" />;
