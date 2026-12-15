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
      .uqp-ask{overflow-wrap:anywhere;user-select:text;font-variant-numeric:tabular-nums}
      .uqp-ask .choices{list-style:decimal inside;padding:0}
      .uqp-ask .choices li{margin:8px 0;border:1px solid var(--line);border-radius:9px;padding:12px}
      .uqp-ask .starter{display:flex;align-items:center;justify-content:space-between;gap:8px}
      .uqp-ask .starter button{color:var(--accent);font-size:12px;white-space:nowrap;border:1px solid var(--line)}
      .uqp-ask figure{margin:16px 0 22px}
      .uqp-ask figcaption{display:flex;align-items:baseline;justify-content:space-between;margin-bottom:10px}
      .uqp-ask .stat{display:flex;gap:14px;justify-content:space-between;margin-top:9px;font-size:13px}
      .uqp-ask .track{height:7px;border-radius:7px;overflow:hidden;background:var(--line);margin-top:4px}
      .uqp-ask .track div{height:100%;background:var(--accent);border-radius:7px}
      .uqp-ask .grid{overflow:auto;max-height:300px;border:1px solid var(--line);border-radius:8px;margin:7px 0}
      .uqp-ask table{width:100%;white-space:nowrap;border-collapse:collapse;font-size:13px}
      .uqp-ask th,.uqp-ask td{padding:8px 10px;text-align:left}
      .uqp-ask th{position:sticky;top:0;background:light-dark(#f0f5f4,#242e2d)}
      .uqp-ask td{border-top:1px solid var(--line)}
      .uqp-ask .num{text-align:right}
      .uqp-ask .sql{padding:12px}
    `

    function row(key, value) {
      return h('div', { className: 'kv' }, h('span', { className: 'sub' }, key), h('div', null, value))
    }
    function schedule(cron) {
      const parts = /^([0-5]?[0-9]) ([01]?[0-9]|2[0-3]) \* \* (\*|1)$/.exec(cron)
      if (!parts) return null
      const [, m, hour, weekday] = parts
      return (weekday === '1' ? '每周一 ' : '每天 ') + [hour, m].map(p => p.padStart(2, '0')).join(':')
    }
    function lines(diff) {
      return h('code', { className: 'sql' }, diff.map(([sign, text], i) =>
        h('span', { key: i, className: sign === '+' ? 'plus' : sign === '-' ? 'minus' : '' }, sign + ' ' + text)))
    }
    function Review({ view: v }) {
      const [mode, switchMode] = React.useState('查看变更')
      const full = mode === '完整 SQL'
      const [total, setTotal] = React.useState(false)
      const report = v.report
      const daily = report?.metric === 'activations'
      const current = schedule(v.cron)
      if (report !== undefined && ((!daily && !['top_apps', 'apr'].includes(report?.metric)) ||
          report.period !== (daily ? '日报' : '周报') || !text(report.title).trim() || !text(report.formula).trim() ||
          !current || !v.cron.endsWith(daily ? ' *' : ' 1') || v.timezone !== 'Asia/Shanghai' ||
          !Array.isArray(v.tasks) || ![1, 2].includes(v.tasks.length))) {
        return h('p', { role: 'alert' }, '无法核对报表口径和排期，请在本会话重新发起审阅。')
      }
      const sourceLabel = report ? '来源查询' : '来源周报'
      const checked = v.tasks.length === 2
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
          report && row('指标', report.title),
          report && row('统计周期', report.period + (daily ? ' · 前一自然日（dt）' : ' · 上周日（week_end）')),
          report && row('计算口径', report.formula),
          report && row('质量检查', checked ? '汇总前单独计数，不阻断、不剔除' : '仅汇总，不单独统计异常'),
          row('任务顺序', v.tasks.map(t => t.name).join(' → ')),
          row('排期', delta(old && schedule(old.scheduleCron), current || v.cron) + ' 上海时间  ·  重试 ' + delta(old?.maxRetries, v.retries) + ' 次'),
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
            row(sourceLabel, v.source.name + ' · ' + v.source.id)),
          v.sha256 && h('div', { className: 'label' }, '✓  已核对完整提交摘要'),
          h('div', { className: 'sub' }, (v.sha256 ? '审批 SHA-256  ' : '草稿 SHA-256  ') + (v.sha256 || v.draftHash)),
          h('p', null, '由另一位有权审核的人员处理。批准后还需单独办理版本绑定。本地环境未接入 Git 与 Airflow。'))
        : h('div', null,
          h('div', { className: 'sub', style: { marginTop: 10 } }, full
            ? (v.sha256 ? '已按提交摘要核对 · ' : '') + v.tasks.length + ' 个只读节点'
            : (total ? sourceLabel : v.baseline || sourceLabel) + ' → ' + (v.approvalId ? '提审版本' : '当前草稿'),
            !full && v.allChanges && h('button', { type: 'button', className: 'label', onClick: () => setTotal(!total) },
              total ? '对比上版草稿' : '查看全部变更')),
          !full && old && old.name !== v.name && row('名称', delta(old.name, v.name)),
          nodes.map((node, i) => h('details', { key: mode + node.label, open: true },
            h('summary', null, node.label, node.action && h('span', { className: 'badge', style: { marginLeft: 8 } }, node.action)),
            lines(node.diff))),
          !report && checked && h('p', { className: 'sub' }, '检查仅统计异常数，不阻断下游，也不会剔除异常记录。')),
        h('p', { className: 'sub' }, '会话快照 · 请在对话中要求重新核对以刷新状态。'))
    }
    const groupNames = { model: '机型', os_build: '系统版本', dt: '日期', app: '应用' }
    const text = value => typeof value === 'string' ? value : ''
    const metrics = {
      fingerprint_rate: { title: '指纹解锁成功率', value: 'pct', rate: true, dimensions: ['model', 'os_build', 'dt'] },
      count: { title: '记录数', value: 'total_rows', dimensions: Object.keys(groupNames) },
      activations: { title: '激活设备数', value: 'activated', dimensions: ['model', 'dt'], source: 'device_activation' },
      top_apps: { title: '应用活跃设备数 · Top 5', value: 'active', dimensions: ['app'], source: 'app_weekly' },
      apr: { title: 'APR 异常设备占比', value: 'affected_pct', rate: true, dimensions: ['os_build', 'app'], source: 'app_weekly' }
    }
    function metricFor(context) {
      const key = context?.metric
      return typeof key === 'string' && Object.hasOwn(metrics, key) ? metrics[key] : null
    }
    function dateRange(c) {
      return text(c?.from) && text(c?.to) ? c.from === c.to ? c.from : c.from + ' 至 ' + c.to : ''
    }
    function scope(c) {
      if (c.metric === 'activations') return (c.brand === 'oppo' ? 'OPPO ' : '') + '最新上市批次'
      if (c.metric === 'top_apps') return '按活跃设备数降序取前 5 个应用'
      return ''
    }
    function measure(value, rate) {
      if (value == null) return '—'
      if (rate) return Number(value).toFixed(2) + '%'
      return String(value)
    }
    // Only the aggregate schema for this tool is displayable, never arbitrary API fields.
    function aggregate(v) {
      const a = v.analysis
      const c = a?.context
      const r = v.result
      const metric = metricFor(c)
      if (!metric) return
      const groups = c?.groupBy ?? []
      const { value, rate, dimensions, source } = metric
      if (source && (!text(c.table).endsWith('.' + source) || !dateRange(c))) return
      if (c.brand !== undefined && (c.metric !== 'activations' || c.brand !== 'oppo')) return
      if (a.valueColumn !== undefined && a.valueColumn !== value) return
      if (!Array.isArray(groups) || groups.length > dimensions.length || new Set(groups).size !== groups.length ||
          !groups.every(k => dimensions.includes(k))) return
      if (groups.includes('app') && !text(c.table).endsWith('.app_weekly')) return
      const top = c.metric === 'top_apps'
      if (top && groups.length !== 1) return
      if (!Array.isArray(r?.columns) || r.columns.length !== groups.length + 1) return
      const columns = r.columns.map(col => col?.name)
      if (![...groups, value].every(k => columns.includes(k))) return
      const index = columns.indexOf(value)
      function validCell(cell, i) {
        if (cell === null) return i !== index || !!rate
        if (typeof cell !== 'string' && typeof cell !== 'number') return false
        if (i !== index) return true
        if (!Number.isFinite(Number(cell))) return false
        if (c.metric === 'apr' && (Number(cell) < 0 || Number(cell) > 100)) return false
        if (typeof cell === 'number') return !!rate || (Number.isSafeInteger(cell) && cell >= 0)
        return rate ? /^-?\d+(?:\.\d+)?$/.test(String(cell)) : /^\d+$/.test(String(cell))
      }
      const rows = r.rows
      const limit = top ? 5 : groups.length ? 100 : 1
      if (!Array.isArray(rows) || rows.length > limit || !rows.every(cells =>
        Array.isArray(cells) && cells.length === columns.length && cells.every(validCell))) return
      if (r.rowCount !== undefined && (!Number.isInteger(r.rowCount) || r.rowCount < rows.length || r.rowCount > limit)) return
      return { metric, groups, columns, rows, index }
    }
    function Results({ view: v, data }) {
      const { metric, groups, columns, rows, index } = data
      const { rate, title } = metric
      const c = v.analysis.context
      const r = v.result
      const weekly = text(c.table).endsWith('.app_weekly')
      const series = rows.slice(0, 8).map(cells => ({
        label: groups.map(key => cells[columns.indexOf(key)] ?? '未记录').join(' · ') || '全部',
        value: cells[index]
      }))
      const peak = Math.max(0, ...series.map(item => Number(item.value)))
      // APR is often below 1%. Keep a zero baseline and explicitly label the local scale.
      const maximum = c.metric === 'apr' ? Math.min(100, Math.max(1, Math.ceil(peak))) : rate ? 100 : Math.max(1, peak)
      const chart = series.some(item => item.value != null) &&
        series.every(item => Number(item.value) >= 0 && Number(item.value) <= maximum)
      const limited = r.truncated || r.rowCount > rows.length
      return h('div', null,
        h(QueryReceipt, { view: v }),
        h('div', { className: 'info' },
          text(c.table) && row('数据表', c.table),
          row(weekly ? '周结束日' : '统计日期', dateRange(c) || '未限定日期'),
          c.brand === 'oppo' && row('范围', scope(c)),
          row('分组', groups.map(k => groupNames[k]).join(' · ') || '整体汇总'),
          row('口径', text(v.analysis.formula) || title)),
        chart && h('figure', null,
          h('figcaption', null, h('strong', null, title),
            h('span', { className: 'sub' }, [rows.length > series.length && '前 8 组',
              rate ? '0 – ' + maximum + '%' : c.metric === 'count' ? '条' : '台'].filter(Boolean).join(' · '))),
          series.map((item, i) => h('div', { key: i },
            h('div', { className: 'stat' }, h('span', null, item.label),
              h('strong', { className: 'label' }, measure(item.value, rate))),
            h('div', { className: 'track', 'aria-hidden': true },
              item.value != null && h('div', { style: { width: (Number(item.value) / maximum * 100) + '%' } }))))),
        h('div', { className: 'row' }, h('strong', null, '查询明细'),
          h('span', { className: 'sub' }, (limited ? '仅显示前 ' : '') + rows.length + ' 行',
            Number.isFinite(r.durationMs) && ' · ' + r.durationMs + ' ms')),
        !rows.length ? h('p', null, '所选条件下没有匹配的记录。') :
          h('div', { className: 'grid', tabIndex: 0, role: 'region', 'aria-label': '查询明细' },
            h('table', null,
              h('thead', null, h('tr', null, columns.map((col, i) =>
                h('th', { key: col, scope: 'col', className: i === index ? 'num' : '', title: col },
                  i === index ? title : groupNames[col])))),
              h('tbody', null, rows.map((cells, n) => h('tr', { key: n }, cells.map((cell, i) =>
                h('td', { key: i, className: i === index ? 'num' : '' }, i === index ? measure(cell, rate) : cell ?? '—'))))))),
        text(v.generatedSql) && h('details', null, h('summary', null, '查看执行 SQL'),
          h('code', { className: 'sql' }, v.generatedSql)))
    }
    function QueryReceipt({ view }) {
      const saved = view.savedQuery
      if (view.saveStatus === 'UNKNOWN') return h('p', { role: 'alert' },
        '保存状态未确认。请到 Workspace → 已保存查询核对，避免重复创建。')
      if (view.saveStatus === 'INVALID_NAME') return h('p', { role: 'alert' },
        '未保存。查询名称去除首尾空白后需为 1–100 个字符，不可包含控制字符或换行。')
      const name = text(saved?.name)
      if (!/^qry-[0-9a-f]{12}$/.test(text(saved?.id)) || typeof saved.created !== 'boolean' ||
          !name || name !== name.trim() || name.length > 100 || /[\p{Cc}\p{Cf}\p{Cs}\p{Zl}\p{Zp}]/u.test(name)) return null
      return h('div', { className: 'info', role: 'status' },
        h('strong', { className: 'label' }, saved.created ? '已保存为个人查询' : '已核对个人查询，未重复创建'),
        row('查询名称', name), row('查询编号', h('code', null, saved.id)),
        h('div', { className: 'sub' }, '在 Workspace → 已保存查询中按名称查找。未重跑 SQL，未自动共享。租户管理员按权限可查。'))
    }
    const starters = [
      ['新品激活', '昨天 OPPO 最新产品的激活量'],
      ['应用排行', '上周 TOP 应用使用情况'],
      ['稳定性', '上周 APR 稳定性'],
      ['指纹解锁', '上周折叠屏指纹解锁成功率按机型统计']
    ]
    function AskGuide() {
      const [notice, setNotice] = React.useState('')
      const clipboard = globalThis.navigator?.clipboard
      return h('section', { className: 'uqp-rev uqp-ask', 'aria-label': '问数引导' },
        h('style', null, css),
        h('div', { className: 'label' }, 'AresClaw  /  问数'),
        h('h2', null, '终端维测分析'),
        h('div', { className: 'sub' }, '暂无查询结果。绑定问数空间后，在对话框发送问题。仅查询本人有权读取的表。'),
        h('ul', { className: 'choices', style: { listStyle: 'none' } }, starters.map(([title, question]) =>
          h('li', { className: 'starter', key: title },
            h('div', null, h('div', { className: 'sub' }, title), h('strong', null, question)),
            clipboard?.writeText && h('button', { type: 'button', 'aria-label': '复制' + title + '问句',
              onClick: async () => {
                try {
                  await clipboard.writeText(question)
                  setNotice('已复制“' + title + '”问句，请粘贴到会话后发送。')
                } catch { setNotice('复制失败，请手动选中问句复制。') }
              } }, '复制')))),
        h('div', { className: 'sub', role: 'status' }, notice),
        h('p', null, '在 APR 版本结果后追问“再按应用呢？”，可以细分到版本和应用。要切换主题，请说“重新开始问数”。'))
    }
    function Clarify({ analysis }) {
      const c = analysis?.context
      const metric = metricFor(c)
      const choices = analysis?.choices
      return h('div', null,
        metric && h('div', { className: 'info' },
          row('指标', metric.title),
          scope(c) && row('范围', scope(c)),
          dateRange(c) && row(text(c.table).endsWith('.app_weekly') ? '周结束日' : '统计日期', dateRange(c))),
        h('p', null, '请在对话框补充查询条件，或在问题卡中选择。'),
        Array.isArray(choices) && h('ol', { className: 'choices' }, choices.map((choice, i) =>
          h('li', { key: i }, h('strong', null, text(choice?.label)),
            h('div', { className: 'sub' }, text(choice?.question))))))
    }
    function Ask({ view: v }) {
      const success = v.status === 'SUCCEEDED'
      const data = success && aggregate(v)
      const clarify = v.status === 'NEEDS_CLARIFICATION'
      return h('section', { className: 'uqp-rev uqp-ask', 'aria-label': '对话问数' },
        h('style', null, css),
        h('div', { className: 'row' }, h('span', { className: 'label' }, 'AresClaw  /  问数'),
          h('span', { className: 'badge' }, data ? '查询完成' : clarify ? '待补充 · 未执行' : '结果不可用')),
        h('h2', null, text(v.question)),
        data ? h(Results, { view: v, data }) : clarify ? h(Clarify, { analysis: v.analysis })
          : h('p', { role: 'alert' }, success ? '未收到可核对的汇总结果。请在对话中重新查询。'
            : '查询失败。请核对数据权限与查询条件。'))
    }
    const panels = [
      { id, kind, event: 'plugin:uqp-aresclaw/review', title: '变更审阅', component: Review,
        description: '核对报表口径、任务节点与排期', empty: '暂无可核对的版本。请在本会话重新发起审阅。' },
      { id: 'uqp-aresclaw-ask', kind: 'uqp-ask', event: 'plugin:uqp-aresclaw/ask', title: '问数分析', component: Ask,
        description: '查看激活、应用排行、APR 和指纹解锁率' }
    ]
    function latest(source, sid, type) {
      const entries = source?.getSnapshot().entries ?? []
      for (let i = entries.length - 1; i >= 0; --i) {
        const e = entries[i].event
        if ((type ? e.type === type : panels.some(p => p.event === e.type)) && e.data?.sid === sid) return e
      }
    }
    return {
      inject: ['slots', 'sidebarRight', 'sidebarRightTabs', 'uiSession', 'sessions'],
      apply(ctx) {
        const sourceOf = sid => ctx.sessions.binding(sid)?.eventSource
        for (const panel of panels) {
          function View({ sessionId }) {
            const source = sourceOf(sessionId)
            const entry = React.useSyncExternalStore(
              React.useCallback(fn => source?.subscribe(fn) ?? (() => {}), [source]),
              () => latest(source, sessionId, panel.event))
            const view = entry?.data.view
            const matches = view && (panel.component === Ask ? view.kind === 'ask' : view.kind !== 'ask')
            return matches ? h(panel.component, { view, key: panel.component === Ask ? sessionId + ':' + entry.seq : sessionId })
              : panel.component === Ask ? h(AskGuide, { key: sessionId }) : h('p', { style: { padding: 20 } }, panel.empty)
          }
          ctx.effect(() => ctx.sidebarRightTabs.register({ id: panel.id, kind: panel.kind, title: () => panel.title,
            guide: [{ id: panel.kind, order: 8, title: () => panel.title, description: () => panel.description }] }), 'uqp tab type')
          for (const [suffix, component] of [['', View], ['.title', () => h('span', null, panel.title)]]) {
            const name = 'sidebar.right.pane.tab' + suffix
            ctx.effect(() => ctx.slots.inject(name, () => ctx.slots.register({ name, key: panel.id }, component)), 'uqp tab' + suffix)
          }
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
              if (entry.data.view) ctx.sidebarRight.openTab(panels.find(p => p.event === entry.type).kind)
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
