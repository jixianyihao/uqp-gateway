import React, { lazy } from 'react';

const GovernancePortalPage = lazy(() =>
  import('./pages/GovernancePortalPage').then((m) => ({ default: m.GovernancePortalPage })),
);

/**
 * 独立治理控制台（VITE_PLANE=console）构建占位模块：
 * 物理剥离 25 个湖仓工作台页面与 Monaco 编辑器（减少约 3.5+ MB 产物），并兜底停留在治理平面内。
 */
export const WorkspaceRouteView: React.FC = () => <GovernancePortalPage routeId="gov-overview" />;

export const WorkspaceOverlays: React.FC = () => null;
