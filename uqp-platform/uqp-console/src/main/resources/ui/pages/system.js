// 系统运维（平台管理员）：平台运行参数、零 K8s RBAC 的 Helm 变更边界、池级凭证规范，以及入口允许网段管理。

import { state, pageHeader, replaceParams, zoneLabel } from '../app.js';
import { h, status } from '../lib/dom.js';
import { section, facts, tabs } from '../components/table.js';
import { render as renderNetworks } from './networks.js';

const TABS = [
  { id: 'overview', label: '运行与安全边界' },
  { id: 'networks', label: '入口允许网段' },
];

export async function render(root, ctx) {
  const page = pageHeader(root, {
    title: '系统运维',
    desc: '查看平台运行配置、零 Kubernetes RBAC 安全边界，以及管理分析/网站入口允许来源网段。',
  });

  const initial = ctx.params.get('tab') === 'networks' ? 'networks' : 'overview';
  const overviewPanel = h('div', { class: 'tab-panel', role: 'tabpanel', hidden: initial !== 'overview' });
  const networksPanel = h('div', { class: 'tab-panel embedded-page', role: 'tabpanel', hidden: initial !== 'networks' });
  let networksMounted = false;

  const runtimeSec = section({ title: '控制台运行参数' });
  runtimeSec.body.append(facts([
    ['网关配置重载周期', `约 ${state.reloadSeconds} 秒`],
    ['用量与时间段时区', `${zoneLabel()}（${state.dayOffset}）`],
    ['Kubernetes API 权限', status('ok', '零 RBAC（automountServiceAccountToken: false）')],
    ['容器扩缩容边界', '所有容器池（Gateway / DB Adapter / Spark Adapter / Trino）统一由 Helm Chart + GitOps 管理'],
    ['DB Adapter 池级凭证规范', 'Secret uqp-internal-tokens 支持按池挂载 adapter-<poolName> 独立令牌，结合 uqp_adapter_group.owner_tenant 与数据源授权列表实施凭据隔离'],
  ]));

  const linkSec = section({ title: '快捷入口' });
  linkSec.body.append(facts([
    ['Trino 路由策略', h('a', { href: '#/trino-routing' }, '前往配置原生 RoutingGroupSelector 与双轨试算')],
    ['待审批队列', h('a', { href: '#/changes?tab=approvals' }, '前往处理租户配额/隔离/扩容审批')],
    ['资源池与护库', h('a', { href: '#/resources' }, '前往管理 Trino 转发组、兜底、Spark 池与 Adapter 池')],
  ]));
  overviewPanel.append(runtimeSec.el, linkSec.el);

  const tabBar = tabs(TABS, {
    selected: initial,
    label: '系统运维分类',
    onSelect: (id, user) => {
      overviewPanel.hidden = id !== 'overview';
      networksPanel.hidden = id !== 'networks';
      if (user) replaceParams({ tab: id === 'networks' ? 'networks' : null });
      if (id === 'networks' && !networksMounted) {
        networksMounted = true;
        renderNetworks(networksPanel, ctx);
      }
    },
  });
  overviewPanel.setAttribute('aria-labelledby', tabBar.tabId('overview'));
  networksPanel.setAttribute('aria-labelledby', tabBar.tabId('networks'));

  page.body.append(tabBar.el, overviewPanel, networksPanel);
  tabBar.select(initial);
  if (initial === 'networks') {
    networksMounted = true;
    await renderNetworks(networksPanel, ctx);
  }
}
