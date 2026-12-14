window.__ModuleLoader__.load({
  id: 'uqp-aresclaw',
  factory(require) {
    const React = require('react')
    const h = React.createElement
    const id = 'uqp-aresclaw', kind = 'uqp-daily'
    const states = { PREVIEW: '草稿预览', DRAFT: '已保存', PENDING: '等待审核', APPROVED: '审核通过',
      REJECTED: '已拒绝', WITHDRAWN: '已撤回', EXPIRED: '已过期' }
    const css = `
      .uqp-rev{height:100%;overflow:auto;box-sizing:border-box;padding:18px 18px 60px;
        --line:color-mix(in srgb,currentColor 13%,transparent);--accent:light-dark(#006a62,#51dbc1);
        --muted:color-mix(in srgb,currentColor 69%,transparent);font:14px/1.55 "Microsoft YaHei UI",sans-serif}
      .uqp-rev .sub{font-size:12px;color:var(--muted);overflow-wrap:anywhere}
      .uqp-rev h2{font-size:19px;font-weight:600;margin:9px 0}
      .uqp-rev .row{display:flex;gap:8px;align-items:center;flex-wrap:wrap}
      .uqp-rev .label{font-weight:600;color:var(--accent)}
      .uqp-rev .badge{padding:3px 9px;border-radius:6px;background:color-mix(in srgb,var(--accent) 10%,transparent);font-size:12px;color:var(--accent)}
      .uqp-rev .info{border-block:1px solid var(--line);margin:14px 0;padding:10px 0}
      .uqp-rev .kv{display:grid;grid-template-columns:74px 1fr;gap:8px;padding:3px 0;overflow-wrap:anywhere}
      .uqp-rev button{color:inherit;font:inherit;border:0;background:transparent;cursor:pointer;padding:5px 10px;border-radius:7px}
      .uqp-rev button[aria-pressed=true]{color:var(--accent);background:color-mix(in srgb,var(--accent) 10%,transparent);font-weight:600}
      .uqp-rev button:hover,.uqp-rev summary:hover{background:var(--line)}
      .uqp-rev summary{cursor:pointer;padding:10px 0;font-weight:600;list-style:revert}
      .uqp-rev details{margin-top:10px;border-top:1px solid var(--line)}
      .uqp-rev .sql{display:block;font:13px/1.55 Consolas,monospace;user-select:text;overflow-wrap:anywhere;padding:6px 0;border-radius:6px;
        background:color-mix(in srgb,currentColor 4%,transparent);white-space:pre-wrap}
      .uqp-rev .sql>span{display:block;padding:1px 9px 1px 24px;text-indent:-15px}
      .uqp-rev .plus{color:light-dark(#116336,#8ae6ab);background:rgba(24,174,91,.11)}
      .uqp-rev .minus{color:light-dark(#a93238,#ff9e9e);background:rgba(225,63,70,.11)}
    `

    function row(key, value) {
      return h('div', { className: 'kv' }, h('span', { className: 'sub' }, key), h('div', null, value))
    }
    function time(cron) {
      const [m, hour] = cron.split(' ')
      return [hour, m].map(p => p.padStart(2, '0')).join(':')
    }
    function lines(diff) {
      return h('code', { className: 'sql' }, diff.map(([sign, text], i) =>
        h('span', { key: i, className: sign === '+' ? 'plus' : sign === '-' ? 'minus' : '' }, sign + ' ' + text)))
    }
    function Review({ view: v }) {
      const [mode, switchMode] = React.useState('查看变更')
      const full = mode === '完整 SQL'
      const [total, setTotal] = React.useState(false)
      const old = total ? null : v.before
      const delta = (a, b) => a != null && a !== b ? a + ' → ' + b : b
      const tabs = ['查看变更', '完整 SQL', '审核信息']
      const nodes = full ? v.tasks.map(t => ({ label: t.name, diff: t.sql.split('\n').map(line => [' ', line]) })) : (total && v.allChanges) || v.changes
      return h('section', { className: 'uqp-rev', 'aria-label': 'ETL 变更审阅' },
        h('style', null, css),
        h('div', { className: 'row' }, h('span', { className: 'label' }, 'AresClaw  /  ETL'),
          h('span', { className: 'badge' }, states[v.status] || v.status),
          h('span', { className: 'sub' }, v.approvalId || v.jobId || '草稿 v' + v.rev)),
        h('h2', null, v.name),
        h('div', { className: 'sub' }, 'Iceberg  ·  ' + v.source.table),
        h('div', { className: 'info' },
          row('任务顺序', v.tasks.map(t => t.name).join(' → ')),
          row('排期', '每天 ' + delta(old && time(old.scheduleCron), time(v.cron)) + ' 上海时间  ·  重试 ' + delta(old?.maxRetries, v.retries) + ' 次'),
          row('执行身份', v.principal),
          row('数据影响', 'Trino 只读  ·  无表写入  ·  调度关闭')),
        h('div', { className: 'row' }, tabs.map(t =>
          h('button', { key: t, type: 'button', 'aria-pressed': t === mode, onClick: () => switchMode(t) }, t))),
        mode === '审核信息' ? h('div', null,
          h('div', { className: 'info' },
            row('申请类型', 'ETL_RELEASE · 本地发布审批'),
            row('申请人', v.submitter),
            row('申请标题', v.title || '保存后生成'),
            row('申请理由', v.reason || '尚未提审'),
            row('服务主体', v.serviceId),
            row('作业编号', v.jobId || '未保存'),
            row('审批编号', v.approvalId || '尚未提审'),
            row('Cron', v.cron + ' · ' + v.timezone),
            v.timeoutSec && row('超时', v.timeoutSec + ' 秒'),
            row('来源周报', v.source.name + ' · ' + v.source.id)),
          v.sha256 && h('div', { className: 'label' }, '✓  已核对完整提交摘要'),
          h('div', { className: 'sub' }, (v.sha256 ? '审批 SHA-256  ' : '草稿 SHA-256  ') + (v.sha256 || v.draftHash)),
          h('p', null, '由另一位有权审核的人员处理。批准后还需单独办理版本绑定。本地环境未接入 Git 与 Airflow。'))
        : h('div', null,
          h('div', { className: 'sub', style: { marginTop: 10 } }, full
            ? (v.sha256 ? '已按提交摘要核对 · ' : '') + v.tasks.length + ' 个只读节点'
            : (total ? '来源周报' : v.baseline) + ' → ' + (v.approvalId ? '提审版本' : '当前草稿'),
            !full && v.allChanges && h('button', { type: 'button', className: 'label', onClick: () => setTotal(!total) },
              total ? '对比上版草稿' : '查看全部变更')),
          !full && old && old.name !== v.name && row('名称', delta(old.name, v.name)),
          nodes.map((node, i) => h('details', { key: mode + node.label, open: true },
            h('summary', null, node.label, node.action && h('span', { className: 'badge', style: { marginLeft: 8 } }, node.action)),
            lines(node.diff))),
          v.tasks.length === 2 && h('p', { className: 'sub' }, '检查仅统计异常数，不阻断下游，也不会剔除异常记录。')),
        h('p', { className: 'sub' }, '会话快照 · 请在对话中要求重新核对以刷新状态。'))
    }
    function latest(source, sid) {
      const entries = source?.getSnapshot().entries ?? []
      for (let i = entries.length - 1; i >= 0; --i) {
        const e = entries[i].event
        if (e.type === 'plugin:uqp-aresclaw/review' && e.data.sid === sid) return e
      }
    }
    return {
      inject: ['slots', 'sidebarRight', 'sidebarRightTabs', 'uiSession', 'sessions'],
      apply(ctx) {
        const sourceOf = sid => ctx.sessions.binding(sid)?.eventSource
        function View({ sessionId }) {
          const source = sourceOf(sessionId)
          const view = React.useSyncExternalStore(
            React.useCallback(fn => source?.subscribe(fn) ?? (() => {}), [source]),
            () => latest(source, sessionId)?.data.view)
          return view ? h(Review, { view }) : h('p', { style: { padding: 20 } }, '暂无可核对的版本。请在本会话重新发起审阅。')
        }
        const title = '变更审阅'
        ctx.effect(() => ctx.sidebarRightTabs.register({ id, kind, title: () => title,
          guide: [{ id: 'uqp', order: 8, title: () => title, description: () => '核对日报节点与排期' }] }), 'uqp tab type')
        for (const [suffix, component] of [['', View], ['.title', () => h('span', null, title)]]) {
          const name = 'sidebar.right.pane.tab' + suffix
          ctx.effect(() => ctx.slots.inject(name, () => ctx.slots.register({ name, key: id }, component)), 'uqp tab' + suffix)
        }
        ctx.effect(() => {
          const mounted = ctx.sidebarRight.mounted
          let release
          const select = () => {
            release?.()
            const sid = mounted.getSnapshot()
            if (!sid) return
            const source = sourceOf(sid)
            if (!source) return
            let seen = 0
            const show = () => {
              const entry = latest(source, sid)
              if (!entry || entry.seq <= seen || sid !== mounted.getSnapshot()) return
              seen = entry.seq
              if (entry.data.view) ctx.sidebarRight.openTab(kind)
            }
            release = source.subscribe(show)
            show()
          }
          const stop = mounted.subscribe(select)
          select()
          return () => { stop(); release?.() }
        }, 'uqp session')
      }
    }
  }
})
