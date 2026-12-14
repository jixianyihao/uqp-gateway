import type { IconName } from '../icons/Icon';
import type { PlatformCapabilities, RouteId, UserRole } from '../store/types';

export interface NavItem {
  id: RouteId;
  label: string;
  icon: IconName;
}

export interface NavGroup {
  label: string | null;
  items: NavItem[];
}

const WORKSPACE_ROOT_GROUP: NavGroup = {
  label: null,
  items: [
    { id: 'new', label: '新建', icon: 'nav-new' },
    { id: 'workspace', label: '工作区文件', icon: 'nav-workspace' },
    { id: 'recents', label: '最近访问', icon: 'nav-recents' },
    { id: 'catalog', label: '数据目录', icon: 'nav-catalog' },
    { id: 'notebooks', label: '交互式笔记本', icon: 'notebook' },
    { id: 'jobs', label: '作业调度', icon: 'nav-jobs' },
    { id: 'compute', label: '计算资源', icon: 'nav-compute' },
    { id: 'discover', label: '资产发现', icon: 'nav-discover' },
    { id: 'marketplace', label: '数据与模板集市', icon: 'nav-marketplace' },
  ],
};

const ANALYTICS_GROUP: NavGroup = {
  label: '数据分析',
  items: [
    { id: 'dashboards', label: '仪表板', icon: 'nav-dashboards' },
    { id: 'genie-agents', label: '智能问数', icon: 'nav-assistant' },
    { id: 'alerts', label: 'SQL 告警', icon: 'nav-alerts' },
    { id: 'visual-data-prep', label: '可视化数据准备', icon: 'nav-visual-data-prep' },
  ],
};

const SQL_GROUP: NavGroup = {
  label: '湖仓 SQL',
  items: [
    { id: 'sql-editor', label: 'SQL 编辑器', icon: 'nav-sql-editor' },
    { id: 'queries', label: '已保存查询', icon: 'nav-queries' },
    { id: 'query-history', label: '查询历史', icon: 'nav-query-history' },
    { id: 'sql-warehouses', label: '数据源与引擎', icon: 'nav-sql-warehouses' },
  ],
};

const DATA_ENGINEERING_GROUP: NavGroup = {
  label: '数据工程',
  items: [
    { id: 'runs', label: '作业运行记录', icon: 'nav-runs' },
    { id: 'data-ingestion', label: '数据接入', icon: 'nav-data-ingestion' },
    { id: 'approvals', label: '审批与主体', icon: 'shield' },
  ],
};

const AI_ML_GROUP: NavGroup = {
  label: 'AI 与机器学习',
  items: [
    { id: 'playground', label: '大模型演练场', icon: 'nav-playground' },
    { id: 'agents', label: '智能体中心', icon: 'nav-agents' },
    { id: 'ai-gateway', label: 'AI 网关', icon: 'nav-ai-gateway' },
    { id: 'experiments', label: '实验追踪', icon: 'nav-experiments' },
    { id: 'features', label: '特征库', icon: 'nav-features' },
    { id: 'models', label: '模型注册表', icon: 'nav-models' },
    { id: 'serving', label: '在线推理服务', icon: 'nav-serving' },
  ],
};

const TENANT_GOV_GROUP: NavGroup = {
  label: '租户治理',
  items: [
    { id: 'gov-overview', label: '概览', icon: 'nav-dashboards' },
    { id: 'gov-my-resources', label: '我的资源与配额', icon: 'nav-compute' },
    { id: 'gov-routing', label: '路由与分组', icon: 'nav-jobs' },
    { id: 'gov-accounts', label: '服务账号', icon: 'users' },
    { id: 'gov-usage', label: '用量审计', icon: 'nav-runs' },
    { id: 'gov-changes', label: '审批与变更', icon: 'nav-alerts' },
  ],
};

const PLATFORM_GOV_GROUP: NavGroup = {
  label: '平台治理',
  items: [
    { id: 'gov-tenants', label: '租户管理', icon: 'users' },
    { id: 'gov-resources', label: '资源池管理', icon: 'nav-serving' },
    { id: 'gov-datasources', label: '数据源管理', icon: 'nav-data-ingestion' },
    { id: 'gov-query-guards', label: '查询安全红线', icon: 'shield' },
    { id: 'gov-system', label: '系统运维', icon: 'settings' },
    { id: 'gov-guide', label: '平台模型说明', icon: 'info' },
  ],
};

/** 全部导航分组（用于路由标题反查）。 */
export const NAV_GROUPS: NavGroup[] = [
  WORKSPACE_ROOT_GROUP,
  ANALYTICS_GROUP,
  SQL_GROUP,
  DATA_ENGINEERING_GROUP,
  AI_ML_GROUP,
  TENANT_GOV_GROUP,
  PLATFORM_GOV_GROUP,
];

/** 按用户角色与能力开关返回当前应展示的导航分组。 */
export function getNavGroups(role: UserRole, capabilities: PlatformCapabilities): NavGroup[] {
  const workspaceEnabled = capabilities.workspace ?? true;
  const full = capabilities.lakehouseFull ?? true;
  const groups: NavGroup[] = !workspaceEnabled
    ? []
    : full
      ? [WORKSPACE_ROOT_GROUP, ANALYTICS_GROUP, SQL_GROUP, DATA_ENGINEERING_GROUP, AI_ML_GROUP]
      : [
          {
            label: null,
            items: WORKSPACE_ROOT_GROUP.items.filter((i) =>
              ['new', 'workspace', 'recents', 'catalog'].includes(i.id),
            ),
          },
          SQL_GROUP,
        ];
  if (capabilities.governance) {
    if (role === 'tenant_admin' || role === 'platform_admin') {
      groups.push(TENANT_GOV_GROUP);
    }
    if (role === 'platform_admin') {
      groups.push(PLATFORM_GOV_GROUP);
    }
  }
  return groups;
}

export const NAV_LABEL: Record<RouteId, string> = NAV_GROUPS.flatMap((group) => group.items).reduce(
  (acc, item) => ({ ...acc, [item.id]: item.label }),
  {} as Record<RouteId, string>,
);
