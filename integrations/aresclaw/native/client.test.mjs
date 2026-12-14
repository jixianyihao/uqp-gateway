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

function client() {
  // Exercise the actual module loader entry, tab subscriptions and React output.
  // No DOM, browser storage, workspace server or agent session is available.
  let plugin
  const react = { ...React, useSyncExternalStore: (sub, read) => React.useSyncExternalStore(sub, read, read) }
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
