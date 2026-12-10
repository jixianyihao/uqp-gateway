/**
 * Runs 页面（`/jobs/runs`）。
 *
 * 与 `/jobs` 共用同一个外壳（`src/pages/jobs/Shell.tsx`），初始选中 `Runs` 标签页。
 */

import React from 'react';
import { JobsRunsShell } from '../jobs/Shell';

export const RunsPage: React.FC = () => <JobsRunsShell initialTab="runs" />;
