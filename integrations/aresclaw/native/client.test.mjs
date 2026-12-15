// node --test integrations/aresclaw/native/client.test.mjs (uses the Workspace web React install)
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import test from 'node:test'
import { runInNewContext } from 'node:vm'

const web = createRequire(new URL('../../../uqp-platform/uqp-workspace/web/package.json', import.meta.url))
const React = web('react')
const { renderToStaticMarkup } = web('react-dom/server')
const code = readFileSync(new URL('./client.js', import.meta.url), 'utf8')

function store(value) {
  const listeners = new Set()
  return {
    getSnapshot: () => value,
    subscribe(fn) { listeners.add(fn); return () => listeners.delete(fn) },
    set(next) { value = next; listeners.forEach(fn => fn()) }
  }
}

function client(reviewTab = '查看变更') {
  // Exercise the actual module loader entry, tab subscriptions and React output.
  // No DOM, browser storage, workspace server or agent session is available.
  let plugin
  const react = { ...React, useSyncExternalStore: (sub, read) => React.useSyncExternalStore(sub, read, read),
    useState: initial => React.useState(initial === '查看变更' ? reviewTab : initial) }
  const load = ({ factory }) => { plugin = factory(name => { assert.equal(name, 'react'); return react }) }
  runInNewContext(code, { window: { __ModuleLoader__: { load } } })
  const mounted = store('A')
  const sources = { A: store({ entries: [] }), B: store({ entries: [] }) }
  const tabs = new Map(), components = new Map(), opened = [], disposers = []
  plugin.apply({
    sessions: { binding: sid => ({ eventSource: sources[sid] }) },
    sidebarRight: { mounted, openTab: kind => opened.push(kind) },
    sidebarRightTabs: { register(tab) { tabs.set(tab.kind, tab) } },
    slots: {
      inject: (_, fn) => fn(),
      register({ name, key }, component) {
        if (name === 'sidebar.right.pane.tab') components.set(key, component)
      }
    },
    effect(fn) { disposers.push(fn()) }
  })
  return {
    opened, mounted,
    publish(type, view, sid = 'A', target = sid) {
      const source = sources[target]
      const { entries } = source.getSnapshot()
      const event = { type: 'plugin:uqp-aresclaw/' + type, data: { sid, view }, seq: entries.length + 1 }
      source.set({ entries: [...entries, { event }] })
    },
    render(kind = 'uqp-ask') {
      const component = components.get(tabs.get(kind).id)
      return renderToStaticMarkup(React.createElement(component, { sessionId: mounted.getSnapshot() }))
    },
    dispose() { for (const fn of disposers.reverse()) fn?.() }
  }
}

function rate() {
  return {
    kind: 'ask', status: 'SUCCEEDED', question: '折叠屏指纹解锁率按机型怎么看？',
    analysis: {
      context: { metric: 'fingerprint_rate', table: 'datalake.terminal_ops.fold_fingerprint',
        from: '2026-12-07', to: '2026-12-13', groupBy: ['model'] },
      valueColumn: 'pct', formula: '成功总数 ÷ 尝试总数'
    },
    result: { columns: [{ name: 'model' }, { name: 'pct' }], rows: [['A', 97.25], ['B', null], ['C', 0]],
      rowCount: 3, durationMs: 85 },
    generatedSql: 'SELECT model, pct FROM t'
  }
}

function terminal(metric, table, groupBy, valueColumn, rows) {
  const context = { table: 'datalake.terminal_ops.' + table, metric, groupBy, from: '2026-12-07', to: '2026-12-13' }
  return {
    kind: 'ask', status: 'SUCCEEDED', question: '上周情况如何？',
    analysis: { context, valueColumn },
    result: { columns: [...groupBy, valueColumn].map(name => ({ name })), rows, rowCount: rows.length }
  }
}

test('empty sidebar suggests read-only questions without publishing requests or synthetic results', () => {
  const ui = client()
  const empty = ui.render()
  assert.match(empty, /绑定专家/)
  for (const prompt of ['昨天 OPPO 最新产品的激活量', '上周 TOP 应用使用情况', '上周 APR 稳定性', '上周折叠屏指纹解锁成功率按机型统计']) {
    assert.ok(empty.includes(prompt), prompt)
  }
  assert.deepEqual(ui.opened, [])
  assert.doesNotMatch(empty, /<table>|<figure>|<code>/)
})

test('latest launch activation counts respect explicit brand scope and integer units', () => {
  const ui = client()
  const v = terminal('activations', 'device_activation', ['model'], 'activated', [['OPPO A', 100], ['OPPO B', 25]])
  v.analysis.context.brand = 'oppo'
  v.analysis.formula = '最新上市批次在所选日期内的去重激活设备数'
  ui.publish('ask', v)
  const html = ui.render()
  for (const label of ['激活设备数', 'OPPO 最新上市批次', '去重激活设备数', '机型', 'OPPO B', 'width:25%', '台']) {
    assert.ok(html.includes(label), label)
  }
  assert.doesNotMatch(html, /25\.00%|周结束日/)
  delete v.analysis.context.brand
  ui.publish('ask', v)
  assert.doesNotMatch(ui.render(), /OPPO 最新上市批次/)
})

test('weekly ranking and APR display different units, source dates and actual groups', () => {
  const ui = client()
  const top = terminal('top_apps', 'app_weekly', ['app'], 'active', [['相机', 1200], ['相册', 300]])
  ui.publish('ask', top)
  const apps = ui.render()
  for (const label of ['周结束日', '应用活跃设备数 · Top 5', '相册', 'width:25%', '台']) assert.ok(apps.includes(label), label)
  const v = terminal('apr', 'app_weekly', ['os_build'], 'affected_pct', [['B.31', 0.87], ['B.32', 0], ['B.33', null]])
  v.analysis.formula = '发生崩溃或应用无响应的去重设备数 ÷ 去重活跃设备数 × 100%'
  ui.publish('ask', v)
  const apr = ui.render()
  for (const label of ['APR 异常设备占比', '系统版本', 'B.31', '0.87%', '0.00%', '—', '0 – 1%', 'width:87%', v.analysis.formula]) {
    assert.ok(apr.includes(label), label)
  }
  assert.doesNotMatch(apr, /相机|Top 5|1200/)
  ui.publish('ask', terminal('apr', 'app_weekly', ['app'], 'affected_pct', [['相机', '3.5']]))
  assert.match(ui.render(), /3\.50%/)
  ui.publish('ask', terminal('apr', 'app_weekly', ['os_build', 'app'], 'affected_pct', [['B.31', '相机', 0.51]]))
  assert.match(ui.render(), /B\.31 · 相机/)
  ui.publish('ask', terminal('apr', 'app_weekly', [], 'affected_pct', [[1.2]]))
  assert.match(ui.render(), /整体汇总/)
})

test('clarification preserves scope but no rows, and malformed aggregate receipts never become charts', () => {
  const ui = client()
  const v = terminal('top_apps', 'app_weekly', ['app'], 'active', [['相机', 1200]])
  v.generatedSql = 'SELECT private'
  ui.publish('ask', { ...v, status: 'NEEDS_CLARIFICATION' })
  const clarification = ui.render()
  assert.match(clarification, /周结束日/)
  assert.match(clarification, /应用活跃设备数/)
  assert.doesNotMatch(clarification, /相机|1200|private/)
  for (const context of [{ brand: 'oppo' }, { groupBy: ['os_build'] }, { table: 'datalake.terminal_ops.device_activation' }]) {
    ui.publish('ask', { ...v, analysis: { ...v.analysis, context: { ...v.analysis.context, ...context } } })
    assert.doesNotMatch(ui.render(), /<figure>|<table>|相机|private/)
  }
  for (const rows of [Array(6).fill(['相机', 1200]), [['相机', '2.5']], [['相机', null]]]) {
    ui.publish('ask', { ...v, result: { ...v.result, rows } })
    assert.doesNotMatch(ui.render(), /<figure>|<table>|相机|private/)
  }
  ui.publish('ask', terminal('apr', 'app_weekly', ['os_build'], 'affected_pct', [['B.13', 100.1]]))
  assert.match(ui.render(), /未收到可核对的汇总结果/)
})

test('successful aggregation uses retrieved values, including genuine zeroes and missing values', () => {
  const ui = client()
  ui.publish('ask', rate())
  assert.deepEqual(ui.opened, ['uqp-ask'])
  const html = ui.render()
  for (const label of ['折叠屏指纹解锁率按机型怎么看？', '成功总数 ÷ 尝试总数', '2026-12-07 至 2026-12-13',
    'datalake.terminal_ops.fold_fingerprint', '97.25%', '0.00%', '—', 'width:97.25%', '85 ms', 'SELECT model, pct']) {
    assert.ok(html.includes(label), label)
  }
  assert.match(html, /<table>/)
  assert.doesNotMatch(html, /NaN|Infinity/)
  assert.doesNotMatch(ui.render('uqp-daily'), /折叠屏|97.25/)
})

test('count results respect column order, grouping, truncation and empty results', () => {
  const ui = client()
  const analysis = { context: { metric: 'count', groupBy: ['dt', 'model'] }, valueColumn: 'total_rows' }
  const result = { columns: [{ name: 'total_rows' }, { name: 'model' }, { name: 'dt' }],
    rows: [[120, 'A', '12-07'], ['60', 'B', '12-08']], truncated: true }
  ui.publish('ask', { ...rate(), analysis, result })
  const html = ui.render()
  assert.match(html, /12-08 · B/)
  assert.match(html, /width:50%/)
  assert.match(html, /仅显示前 2 行/)
  assert.doesNotMatch(html, /60.00%|120.00%/)
  ui.publish('ask', { ...rate(), analysis, result: { ...result, rows: [], truncated: false } })
  assert.match(ui.render(), /没有匹配的记录/)
  assert.doesNotMatch(ui.render(), /<figure>|<table>/)
})

test('ungrouped counts retain the supplied integer and unknown payloads never become review content', () => {
  const ui = client()
  const view = { kind: 'ask', status: 'SUCCEEDED', question: '一共多少条记录？',
    analysis: { context: { metric: 'count', table: 'datalake.terminal_ops.fold_fingerprint' } },
    result: { columns: [{ name: 'total_rows' }], rows: [['9007199254740993']] } }
  ui.publish('ask', view)
  const html = ui.render()
  assert.match(html, /整体汇总/)
  assert.match(html, /未限定日期/)
  assert.match(html, /9007199254740993/)
  ui.publish('review', view)
  assert.doesNotMatch(ui.render('uqp-daily'), /9007199254740993/)
  ui.publish('ask', { status: 'DRAFT', name: '审核日报' })
  assert.match(ui.render(), /暂无查询结果/)
})

test('clarification, failure and clearing cannot keep showing previous SQL or results', () => {
  const ui = client()
  ui.publish('ask', rate())
  const choices = [{ label: '按版本', question: '按系统版本统计？' }]
  for (const status of ['NEEDS_CLARIFICATION', 'FAILED']) {
    ui.publish('ask', { ...rate(), status, analysis: { choices }, errorMessage: 'private-error' })
    const html = ui.render()
    assert.doesNotMatch(html, /<figure>|<table>|SELECT model|97.25|private-error/)
    if (status === 'NEEDS_CLARIFICATION') {
      assert.match(html, /未执行/)
      assert.match(html, /按系统版本统计？/)
    } else assert.match(html, /查询失败/)
  }
  ui.publish('ask', null)
  assert.match(ui.render(), /暂无查询结果/)
})

test('foreign events are ignored, ETL and ask have separate tabs, subscriptions detach', () => {
  const ui = client()
  ui.publish('ask', rate(), 'B', 'A')
  assert.match(ui.render(), /暂无查询结果/)
  ui.publish('ask', rate())
  ui.publish('review', { status: 'PREVIEW', name: '审核日报', source: { table: 'datalake.demo.t' },
    tasks: [{ name: '汇总' }], cron: '0 8 * * *', changes: [] })
  assert.match(ui.render('uqp-daily'), /审核日报/)
  assert.doesNotMatch(ui.render(), /审核日报/)
  assert.match(ui.render(), /97.25%/)
  ui.mounted.set('B')
  assert.match(ui.render(), /暂无查询结果/)
  ui.publish('ask', rate(), 'A')
  ui.publish('ask', { ...rate(), question: '另一会话' }, 'B')
  assert.match(ui.render(), /另一会话/)
  assert.doesNotMatch(ui.render(), /按机型怎么看/)
  ui.dispose()
  ui.publish('ask', rate(), 'B')
  assert.deepEqual(ui.opened, ['uqp-ask', 'uqp-daily', 'uqp-ask'])
})

test('untrusted strings remain text and unexpected fields or row shapes stay hidden', () => {
  const ui = client()
  const v = rate()
  v.question = '<script>alert(1)</script>'
  v.generatedSql = 'SELECT 1 < 2'
  v.result.rows = [['<img src=x>', 85]]
  ui.publish('ask', { ...v, account: 'hidden-account', answerText: 'hidden-response' })
  const html = ui.render()
  assert.match(html, /&lt;script&gt;/)
  assert.match(html, /&lt;img src=x&gt;/)
  assert.match(html, /SELECT 1 &lt; 2/)
  assert.doesNotMatch(html, /<img|<script|hidden-account|hidden-response/)
  for (const result of [{ ...v.result, rows: [['A', { raw: 'hidden-cell' }]] },
    { ...v.result, columns: [{ name: 'token' }, { name: 'pct' }] }]) {
    ui.publish('ask', { ...v, result })
    const invalid = ui.render()
    assert.match(invalid, /未收到可核对的汇总结果/)
    assert.doesNotMatch(invalid, /<table>|SELECT 1|hidden-cell|85\.00%/)
  }
})

test('个人查询回执在当前问数会话内显示编号和入口，不暴露票据和未核实字段', () => {
  const ui = client()
  const savedQuery = { id: 'qry-abcdef123456', name: '<日报>', created: true, ticket: 'never-visible' }
  ui.publish('ask', { ...rate(), savedQuery })
  const html = ui.render()
  assert.match(html, /已保存为个人查询/)
  assert.match(html, /&lt;日报&gt;/)
  assert.match(html, /qry-abcdef123456/)
  assert.match(html, /Workspace → 已保存查询.*未重跑 SQL.*租户管理员按权限可查/)
  assert.doesNotMatch(html, /never-visible|<日报>|仅本人可见/)
  ui.mounted.set('B')
  assert.doesNotMatch(ui.render(), /qry-abcdef123456/)
  ui.mounted.set('A')
  ui.publish('ask', { ...rate(), savedQuery: { ...savedQuery, created: false } })
  assert.match(ui.render(), /未重复创建/)
  for (const invalid of [{ id: 'unknown' }, { name: '\u202E日报' }, { created: 'true' }]) {
    ui.publish('ask', { ...rate(), savedQuery: { ...savedQuery, ...invalid } })
    assert.doesNotMatch(ui.render(), /已保存为个人查询|查询编号/)
  }
  ui.publish('ask', { ...rate(), savedQuery, status: 'FAILED' })
  assert.doesNotMatch(ui.render(), /已保存为个人查询|查询编号/)
})

test('保存状态不明与无效名称不误报成功，保留原查询结果', () => {
  const ui = client()
  ui.publish('ask', { ...rate(), saveStatus: 'UNKNOWN' })
  assert.match(ui.render(), /保存状态未确认.*已保存查询.*97\.25%/s)
  ui.publish('ask', { ...rate(), saveStatus: 'INVALID_NAME' })
  assert.match(ui.render(), /未保存.*1–100.*97\.25%/s)
  assert.doesNotMatch(ui.render(), /已保存为个人查询|查询编号/)
})

function reportView(metric, checked = false) {
  const daily = metric === 'activations'
  const title = daily ? 'OPPO 最新上市产品激活量' : metric === 'apr' ? 'APR 异常设备占比' : '应用活跃设备数 Top 5'
  const formula = daily ? '最新上市批次在所选日期内的去重激活设备数' : metric === 'apr'
    ? '发生崩溃或应用无响应的去重设备数 ÷ 去重活跃设备数 × 100%' : '按去重活跃设备数降序排列的前五个应用'
  const table = 'datalake.terminal_ops.' + (daily ? 'device_activation' : 'app_weekly')
  const tasks = [...(checked ? [{ name: '检查异常记录数', sql: 'SELECT COUNT(*) AS invalid_rows FROM ' + table }] : []),
    { name: title, sql: 'SELECT COUNT(DISTINCT device_key) FROM ' + table }]
  return {
    report: { metric, title, period: daily ? '日报' : '周报', formula },
    name: '终端维测报表', source: { name: '我的个人查询', table, id: 'qry-123456789abc' },
    status: 'PREVIEW', rev: 3, timezone: 'Asia/Shanghai', retries: 2,
    tasks, cron: daily ? '15 8 * * *' : '0 9 * * 1', baseline: '来源查询',
    changes: tasks.map(({ name, sql }) => ({ label: name, action: '修改', diff: [['+', sql]] })),
  }
}

test('激活日报和 Top 应用、APR 周报按实际绑定展示周期、口径、检查和 SQL 变更', () => {
  const ui = client()
  const activation = reportView('activations')
  ui.publish('review', activation)
  const daily = ui.render('uqp-daily')
  for (const text of [activation.report.title, activation.report.formula, '日报 · 前一自然日（dt）', '每天 08:15 上海时间',
    '仅汇总，不单独统计异常', '来源查询 → 当前草稿', 'device_activation']) assert.ok(daily.includes(text), text)
  assert.doesNotMatch(daily, /指纹|来源周报|每周一|week_end|12 月|invalid_rows/)
  for (const metric of ['top_apps', 'apr']) {
    const v = reportView(metric, true)
    ui.publish('review', v)
    const html = ui.render('uqp-daily')
    for (const text of [v.report.title, v.report.formula, '周报 · 上周日（week_end）', '每周一 09:00 上海时间',
      '汇总前单独计数，不阻断、不剔除', '检查异常记录数 → ', 'invalid_rows', 'app_weekly']) {
      assert.ok(html.includes(text), text)
    }
    assert.doesNotMatch(html, /指纹|每天|前一自然日|来源周报|device_activation/)
    assert.doesNotMatch(ui.render(), /invalid_rows|终端维测报表/)
  }
})

test('周报上版对比、完整 SQL 和审核信息均保留原查询编号与每周排期', () => {
  const view = reportView('apr', true)
  view.before = { name: '旧版本', scheduleCron: '15 8 * * 1', maxRetries: 0 }
  view.baseline = '上版草稿'
  for (const tab of ['查看变更', '完整 SQL', '审核信息']) {
    const ui = client(tab)
    ui.publish('review', view)
    const html = ui.render('uqp-daily')
    assert.match(html, /每周一 08:15 → 每周一 09:00/)
    assert.match(html, /重试 0 → 2 次/)
    assert.doesNotMatch(html, /来源周报|指纹|每天/)
    if (tab === '查看变更') assert.match(html, /上版草稿 → 当前草稿/)
    if (tab === '完整 SQL') assert.match(html, /2 个只读节点.*invalid_rows.*COUNT\(DISTINCT device_key\)/s)
    if (tab === '审核信息') assert.match(html, /来源查询.*我的个人查询 · qry-123456789abc/s)
  }
})

test('错误的报表周期、排期、指标和空口径不可降级显示为指纹日报', () => {
  const ui = client()
  const view = reportView('apr')
  for (const invalid of [{ cron: '0 8 * * *' }, { timezone: 'UTC' }, { report: { ...view.report, period: '日报' } },
    { report: { ...view.report, metric: 'fingerprint_rate' } }, { report: { ...view.report, formula: '' } }]) {
    ui.publish('review', { ...view, ...invalid })
    const html = ui.render('uqp-daily')
    assert.match(html, /无法核对报表口径和排期/)
    assert.doesNotMatch(html, /指纹|每天|app_weekly|SELECT/)
  }
})
