import { useAppStore } from '../store/appStore';

export interface NavChild {
  text: string;
  tab?: string;
}

export interface NavItem {
  key: string;
  text: string;
  badge?: boolean;
  children?: NavChild[];
}

export interface NavGroup {
  group?: string;
  items: NavItem[];
}

export const RESOURCE_TABS = [
  { id: 'overview', label: '资源池总览' },
  { id: 'trino', label: 'Trino Engine' },
  { id: 'spark', label: 'Spark Engine' },
  { id: 'groups', label: '全平台资源组' },
];

export function resourceTab(raw: string | null): string {
  if (raw === 'backstop') return 'trino';
  return RESOURCE_TABS.find(({ id }) => id === raw)?.id ?? 'overview';
}

export const PLATFORM_NAV: NavGroup[] = [
  { items: [{ key: 'overview', text: '概览' }] },
  {
    group: '计算与资源',
    items: [
      { key: 'tenants', text: '租户管理' },
      {
        key: 'resources',
        text: '资源池管理',
        children: RESOURCE_TABS.map(({ id, label }) => ({ text: label, tab: id === 'overview' ? undefined : id })),
      },
      { key: 'trino-routing', text: '路由与分组' },
    ],
  },
  {
    group: '数据与身份',
    items: [
      { key: 'datasources', text: '数据源管理' },
      {
        key: 'accounts',
        text: '账号管理',
        children: [
          { text: '服务账号' },
          { text: '个人账号 / HR 归属', tab: 'hr' },
          { text: '按人吊销', tab: 'revocations' },
        ],
      },
    ],
  },
  {
    group: '治理与运维',
    items: [
      { key: 'query-guards', text: '查询安全红线' },
      { key: 'usage', text: '用量审计' },
      { key: 'changes', text: '审批与变更', badge: true },
      {
        key: 'system',
        text: '系统运维',
        children: [
          { text: '运行状态' },
          { text: '入口允许网段', tab: 'networks' },
        ],
      },
    ],
  },
  {
    group: '帮助',
    items: [{ key: 'guide', text: '平台模型说明' }],
  },
];

export const TENANT_NAV: NavGroup[] = [
  { items: [{ key: 'overview', text: '概览' }] },
  {
    group: '资源与配额',
    items: [
      { key: 'my-resources', text: '我的资源', badge: true },
      { key: 'trino-routing', text: '路由与分组' },
    ],
  },
  {
    group: '身份与审计',
    items: [
      { key: 'accounts', text: '账号管理' },
      { key: 'usage', text: '用量审计' },
      { key: 'changes', text: '审批与变更' },
    ],
  },
  {
    group: '帮助',
    items: [{ key: 'guide', text: '平台模型说明' }],
  },
];

export const TITLES: Record<string, string> = {
  overview: '概览',
  tenants: '租户管理',
  resources: '资源池管理',
  'trino-routing': '路由与分组',
  datasources: '数据源管理',
  accounts: '账号管理',
  usage: '用量审计',
  changes: '审批与变更',
  system: '系统运维',
  'my-resources': '我的资源',
  'resource-groups': '资源组',
  rules: '分组规则',
  overrides: '临时提额',
  'service-accounts': '服务账号',
  'person-revocations': '按人吊销',
  networks: '入口允许网段',
  'trino-backends': 'Trino Engine',
  'trino-backstop': 'Trino Engine 保护上限',
  protection: '保护上限',
  'query-guards': '查询安全红线',
  guide: '平台模型说明',
};

export const PLATFORM_PAGES = new Set([
  'tenants',
  'resources',
  'datasources',
  'system',
  'query-guards',
  'person-revocations',
  'networks',
  'trino-backends',
  'trino-backstop',
  'protection',
]);

export const TENANT_PAGES = new Set([
  'overview',
  'my-resources',
  'trino-routing',
  'accounts',
  'usage',
  'resource-groups',
  'rules',
  'overrides',
  'service-accounts',
  'changes',
]);

export function navTargetFor(name: string, tab: string, platformAdmin: boolean): { key: string; tab: string } {
  switch (name) {
    case 'protection':
      if (tab === 'adapters') return { key: 'resources', tab: '' };
      return { key: 'query-guards', tab: '' };
    case 'trino-backends':
    case 'trino-backstop':
      return { key: 'resources', tab: 'trino' };
    case 'resource-groups':
      return platformAdmin ? { key: 'resources', tab: 'groups' } : { key: 'my-resources', tab: '' };
    case 'rules':
      return { key: 'trino-routing', tab: '' };
    case 'service-accounts':
      return { key: 'accounts', tab: '' };
    case 'person-revocations':
      return { key: 'accounts', tab: 'revocations' };
    case 'networks':
      return { key: 'system', tab: 'networks' };
    case 'overrides':
      return { key: platformAdmin ? 'tenants' : 'my-resources', tab: '' };
    case 'resources': {
      const current = resourceTab(tab);
      return { key: 'resources', tab: current === 'overview' ? '' : current };
    }
    case 'accounts':
      if (tab === 'hr' || (platformAdmin && tab === 'revocations')) {
        return { key: 'accounts', tab };
      }
      return { key: 'accounts', tab: '' };
    case 'system':
      if (tab === 'networks') return { key: 'system', tab: 'networks' };
      return { key: 'system', tab: '' };
    default:
      return { key: name, tab: tab || '' };
  }
}

export function crumbsFor(name: string): string[] {
  const platformAdmin = useAppStore.getState().platformAdmin;
  const { key: navKey } = navTargetFor(name, '', platformAdmin);
  const groups = platformAdmin ? PLATFORM_NAV : TENANT_NAV;
  for (const g of groups) {
    for (const it of g.items) {
      if (it.key === navKey) {
        const base = g.group ? [g.group, it.text] : [it.text];
        return navKey !== name && TITLES[name] ? [...base, TITLES[name]] : base;
      }
    }
  }
  return [];
}
