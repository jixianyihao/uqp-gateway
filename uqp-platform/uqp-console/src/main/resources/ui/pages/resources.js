// 资源池管理（平台管理员）：统一汇聚 Trino 转发组、Trino 集群兜底、Spark 池与连通探测、Adapter 池归属及护库上限。

import { pageHeader, replaceParams } from '../app.js';
import { h } from '../lib/dom.js';
import { tabs } from '../components/table.js';
import { render as renderTrinoBackends } from './trino-backends.js';
import { render as renderTrinoBackstop } from './trino-backstop.js';
import { render as renderProtection } from './protection.js';

const TABS = [
  { id: 'trino', label: 'Trino 转发组' },
  { id: 'backstop', label: 'Trino 集群兜底' },
  { id: 'pools', label: 'Spark / Adapter 与护库' },
];

export async function render(root, ctx) {
  const page = pageHeader(root, {
    title: '资源池管理',
    desc: '统一管理 Trino 集群与兜底、Spark 连接池探测、DB Adapter 池归属与护库上限；容器扩缩容通过 Helm / GitOps 执行。',
  });

  const initial = ctx.params.get('tab') || 'trino';
  const panels = Object.fromEntries(TABS.map((t) => [t.id, h('div', { class: 'tab-panel embedded-page', role: 'tabpanel', hidden: true })]));
  const mounted = new Set();

  async function ensureMounted(id) {
    if (mounted.has(id)) return;
    mounted.add(id);
    const subCtx = { ...ctx, params: new URLSearchParams(ctx.params) };
    if (id === 'trino') await renderTrinoBackends(panels.trino, subCtx);
    else if (id === 'backstop') await renderTrinoBackstop(panels.backstop, subCtx);
    else await renderProtection(panels.pools, subCtx);
  }

  const tabBar = tabs(TABS, {
    selected: initial,
    label: '资源池分类',
    onSelect: (id, user) => {
      for (const [k, p] of Object.entries(panels)) p.hidden = k !== id;
      if (user) replaceParams({ tab: id === 'trino' ? null : id });
      ensureMounted(id);
    },
  });
  for (const [k, p] of Object.entries(panels)) p.setAttribute('aria-labelledby', tabBar.tabId(k));

  page.body.append(tabBar.el, ...Object.values(panels));
  tabBar.select(tabBar.current());
  await ensureMounted(tabBar.current());
}
