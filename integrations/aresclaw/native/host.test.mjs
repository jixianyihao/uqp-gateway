import test from 'node:test'
import assert from 'node:assert/strict'
import { registerTools } from './host.mjs'

async function runtime(t, replies = [], option = 0, mode = 'ask') {
  const calls = [], events = [], cards = [], tools = {}
  const cwd = process.cwd()
  const agent = {session: { id: 'local-session-for-native-analysis', header: { cwd } }}
  const original = process.env
  process.env = { ...original, UQP_NATIVE_URL: 'http://127.0.0.1:43821/review', UQP_NATIVE_CWD: cwd,
    UQP_NATIVE_KEY: 'ephemeral-test', UQP_NATIVE_ASK: mode === 'etl' ? '0':'1', UQP_NATIVE_ASK_ONLY: mode === 'etl' ? '0':'1',
    UQP_ASK_SAVE_QUERY: mode === 'ask-save' ? '1':'0' }
  t.after(() => { process.env = original })
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    assert.equal(url,'http://127.0.0.1:43821/review')
    const body = JSON.parse(init.body)
    calls.push(body)
    return Response.json(replies.shift())
  })
  await registerTools({
    tools:{register:tool=>{ tools[tool.name]=tool }},
    workspaceRegistry:{create:async dir=>assert.equal(dir,cwd)},
    userQuestions:{ask:async ({questions:[q]})=>{
      cards.push(q)
      const choice = Array.isArray(option) ? option.shift() : option
      if (typeof choice === 'function') return choice(q, agent)
      return {answers:[{id:q.id, ...(typeof choice === 'number' ? {selected:[q.options[choice].label]} : choice)}]}
    }}
  },(_,type,data)=>events.push({type,data}))
  assert.equal(process.env.UQP_NATIVE_KEY,undefined)
  assert.equal(process.env.UQP_ASK_SAVE_QUERY,undefined)
  return {calls,events,cards,tools,agent,ask:(args)=>tools.uqp_ask.execute(args,{agent})}
}

const clarify = {view:{kind:'ask',status:'NEEDS_CLARIFICATION',
  analysis:{choices:[{label:'昨天',question:'昨天按机型统计指纹解锁率'}]}}}
const success = {view:{kind:'ask',status:'SUCCEEDED',generatedSql:'SELECT private_value',result:{rows:[[98.32]]}},ticket:'sensitive-ticket'}

test('仅问数模式通过原生问题卡确认，模型和侧栏各自只收到允许的信息',async t=>{
  const {calls,events,cards,tools,ask}=await runtime(t,[clarify,success])
  assert.deepEqual(Object.keys(tools),['uqp_ask'])
  assert.match(tools.uqp_ask.description, /专家/)
  const text=await ask({question:'指纹解锁率',reset:true})
  assert.equal(cards.length,1)
  assert.deepEqual(calls.map(c=>c.action),['ask','ask'])
  assert.deepEqual(calls[1].body,{question:'昨天按机型统计指纹解锁率'})
  assert.equal(events.at(-1).type,'plugin:uqp-aresclaw/ask')
  assert.deepEqual(events.at(-1).data.view,success.view)
  assert.doesNotMatch(JSON.stringify(events),/sensitive-ticket/)
  assert.doesNotMatch(text,/private_value|98\.32|sensitive-ticket/)
  assert.match(text,/问数成功/)
})
test('返回讨论不会触发第二次查询',async t=>{
  const {calls,ask}=await runtime(t,[clarify],1)
  assert.match(await ask({question:'指纹解锁率'}),/尚未执行/)
  assert.equal(calls.length,1)
})
test('维测追问在原生卡片确认两轮后执行，模型不收到表、SQL 或数值',async t=>{
  const prompt = 'APR 稳定性'
  const choice = (label, question) => ({view:{kind:'ask',status:'NEEDS_CLARIFICATION',
    analysis:{choices:[{label,question}]}}})
  const done = {view:{kind:'ask',status:'SUCCEEDED',generatedSql:'SELECT affected_pct',
    analysis:{context:{metric:'apr',table:'datalake.terminal_ops.app_weekly'}},result:{rows:[['B.31',0.87]]}}}
  const dialogs = [choice('上周','上周 APR 稳定性'),choice('系统版本','上周按系统版本看 APR 稳定性'),done]
  const {cards,calls,events,ask}=await runtime(t,dialogs)
  const answer=await ask({question:prompt})
  assert.equal(cards.length,2)
  assert.deepEqual(calls.map(c=>c.body),[{question:prompt},{question:'上周 APR 稳定性'},{question:'上周按系统版本看 APR 稳定性'}])
  assert.ok(calls.every(c=>c.action==='ask'))
  assert.deepEqual(events.at(-1).data.view,done.view)
  assert.doesNotMatch(answer,/affected_pct|datalake|0\.87|B\.31/)
})
test('拒绝代传 SQL、非法重置标记、跨工作区和子代理',async t=>{
  const {calls,agent,ask}=await runtime(t)
  await assert.rejects(ask({question:'昨天',sql:'SELECT 1'}))
  await assert.rejects(ask({question:'昨天',reset:1}))
  await assert.rejects(ask({question:' '}))
  agent.session.header.origin='subagent'
  await assert.rejects(ask({question:'昨天'}))
  agent.session.header={cwd:process.cwd()+'/other'}
  await assert.rejects(ask({question:'昨天'}))
  assert.equal(calls.length,0)
})
test('服务端错误清空当前问数视图，不向模型回传后端原文',async t=>{
  const {ask,events}=await runtime(t,[{error:'confidential'}])
  await assert.rejects(ask({question:'按版本呢'}),err=>err.message.includes('所选专家') && !err.message.includes('confidential'))
  assert.equal(events.at(-1).data.view,null)
})
test('没有绑定专家时仅注册原生 ETL 工具',async t=>{
  const {tools}=await runtime(t,[],0,'etl')
  assert.deepEqual(Object.keys(tools),['uqp_daily','uqp_report','uqp_review','uqp_save','uqp_submit'])
})

test('多个候选表分页，并仅执行本人选择的选项',async t=>{
  const choices=Array.from({length:6},(_,i)=>({label:'表 '+i,question:'统计表 '+i+' 总行数'}))
  const many={view:{...clarify.view,analysis:{choices}}}
  const {cards,calls,ask}=await runtime(t,[many,success],[2,2,1])
  await ask({question:'统计行数'})
  assert.equal(cards.length,3)
  assert.ok(cards.every(card=>card.options.length<=4))
  assert.equal(calls.length,2)
  assert.deepEqual(calls.at(-1).body,{question:'统计表 5 总行数'})
})

const first = 'a'.repeat(43), next = 'b'.repeat(43)
const offer = { ...success, saveOffer: { ticket: first, name: '新品激活' } }
const prompt = { question: '昨天新品激活量' }
const receipt = (name, created = true) => ({ view: { ...success.view, savedQuery: { name, id: 'qry-abcdef123456', created } } })

test('默认只读，即使收到保存凭据也不显示保存操作，工具拒绝任何保存参数', async t => {
  const { cards, calls, ask, tools, events } = await runtime(t, [offer])
  assert.deepEqual(Object.keys(tools), ['uqp_ask'])
  for (const field of ['ticket', 'name', 'saveQuery', 'generatedSql', 'action']) {
    await assert.rejects(ask({ ...prompt, [field]: 'save_query' }))
  }
  await ask(prompt)
  assert.deepEqual(calls.map(c => c.action), ['ask'])
  assert.equal(cards.length, 0)
  assert.ok(!JSON.stringify(events).includes(first))
})

test('原生卡片选用名称后核对确切 SQL，第二次确认才可写入，回执不透传给模型', async t => {
  const name = '新品```[日报](https://invalid)'
  const saved = receipt(name)
  saved.view.savedQuery.extra = 'opaque-secret'
  const { calls, cards, ask, tools, events } = await runtime(t, [offer, saved],
    [{ selected: [], custom: '  ' + name + '  ' }, 1], 'ask-save')
  assert.deepEqual(Object.keys(tools), ['uqp_ask'])
  await assert.rejects(ask({ ...prompt, name }))
  const text = await ask(prompt)
  assert.deepEqual(calls.map(c => c.action), ['ask', 'save_query'])
  assert.deepEqual(calls[1].body, { ticket: first, name })
  assert.equal(cards.length, 2)
  assert.equal(cards[0].options[0].label, '仅查看')
  assert.equal(cards[1].options[1].label, '确认保存')
  assert.ok(cards[1].detail.includes('````\n' + name + '\n````'))
  assert.ok(cards[1].detail.includes(success.view.generatedSql))
  assert.match(cards[1].detail, /不自动共享.*不重跑.*租户管理员按权限可查/)
  assert.deepEqual(events.at(-1).data.view, receipt(name).view)
  assert.ok(!JSON.stringify([events, cards, text]).includes(first))
  assert.doesNotMatch(text, /qry-|private_value|98\.32|新品|opaque-secret/)
})

for (const [label, choices] of [
  ['仅查看', [0]], ['核对后取消', [1, 0]], ['手输确认文本', [1, { selected: [], custom: '确认保存' }]],
  ['多选', [1, { selected: ['确认保存', '返回'] }]], ['回答不匹配', [1, { id: 'old', selected: ['确认保存'] }]],
  ['选择与输入并存', [1, { selected: ['确认保存'], custom: '同意' }]],
  ['空白名称', [{ selected: [], custom: '   ' }]], ['过长名称', [{ selected: [], custom: '查'.repeat(101) }]],
  ['控制字符', [{ selected: [], custom: '查询\u202E名称' }]],
]) {
  test(label + '均不写入，只注销保存凭据', async t => {
    const { calls, ask } = await runtime(t, [offer, success], choices, 'ask-save')
    await ask(prompt)
    assert.deepEqual(calls.map(c => c.action), ['ask', 'cancel_save_query'])
    assert.deepEqual(calls[1].body, { ticket: first })
  })
}

const uncertain = { ...success, retry: true, saveOffer: { name: offer.saveOffer.name, ticket: next } }
test('回执不确定时仅用户再次选择确认重试才能使用更新后的票据，不再执行 SQL', async t => {
  const saved = receipt(offer.saveOffer.name, false)
  const { ask, events, cards, calls } = await runtime(t, [offer, uncertain, saved], [1, 1, 1], 'ask-save')
  await ask(prompt)
  assert.deepEqual(calls.map(c => c.action), ['ask', 'save_query', 'save_query'])
  assert.deepEqual(calls.slice(1).map(c => c.body), [offer.saveOffer, uncertain.saveOffer])
  assert.equal(cards[2].options[1].label, '确认重试')
  assert.equal(cards[2].detail, cards[1].detail)
  assert.notEqual(cards[2].id, cards[1].id)
  assert.deepEqual(events.at(-1).data.view, saved.view)
  assert.ok(!JSON.stringify(events).includes(next))
})

test('回执不确定时用户放弃重试，提示到 Workspace 核对', async t => {
  const { ask, calls, events } = await runtime(t, [offer, uncertain, success], [1, 1, 0], 'ask-save')
  await ask(prompt)
  assert.deepEqual(calls.map(c => c.action), ['ask', 'save_query', 'cancel_save_query'])
  assert.deepEqual(calls[2].body, { ticket: next })
  assert.equal(events.at(-1).data.view.saveStatus, 'UNKNOWN')
})

test('问数回复被替换时不确认保存，不泄露错误内容', async t => {
  const saved = receipt(offer.saveOffer.name)
  saved.view.generatedSql = 'SELECT other_private_value'
  const { ask, events } = await runtime(t, [offer, saved], [1, 1], 'ask-save')
  await assert.rejects(ask(prompt), /个人查询状态未确认/)
  assert.equal(events.at(-1).data.view, null)
  assert.doesNotMatch(JSON.stringify(events), /other_private_value|qry-/)
})

test('人工确认期间切换了会话时不会写入', async t => {
  const switchSession = (q, agent) => {
    agent.session = { ...agent.session, id: 'another-session' }
    return { answers: [{ id: q.id, selected: ['确认保存'] }] }
  }
  const { ask, calls, events } = await runtime(t, [offer], [1, switchSession], 'ask-save')
  await assert.rejects(ask(prompt), /个人查询状态未确认/)
  assert.deepEqual(calls.map(c => c.action), ['ask'])
  assert.equal(events.at(-1).data.view, null)
})

function draft(metric = 'apr', check = false, extra = {}) {
  const daily = metric === 'activations'
  const title = daily ? 'OPPO 最新上市产品激活量' : metric === 'apr' ? 'APR 异常设备占比' : '应用活跃设备数 Top 5'
  const period = daily ? '日报' : '周报'
  const formula = daily ? '最新上市批次的去重激活设备数' : metric === 'apr'
    ? '发生崩溃或应用无响应的去重设备数 ÷ 去重活跃设备数 × 100%' : '按去重活跃设备数降序排列的前五个应用'
  return { view: {
    report: { metric, title, period, formula }, source: { id: 'qry-2' }, status: 'PREVIEW',
    name: title + period, cron: daily ? '15 8 * * *' : '15 8 * * 1', timezone: 'Asia/Shanghai',
    principal: '租户执行身份', draftHash: 'd'.repeat(64), retries: 2,
    baseline: '来源查询', changes: [{ label: title, action: '修改' }],
    tasks: [...(check ? [{ name: '检查异常记录数', sql: 'SELECT private_check' }] : []),
      { name: title, sql: 'SELECT private_result' }], ...extra,
  } }
}

test('通用报表仅接受四项局部修改，不让模型指定查询、指标、分组、SQL 或票据', async t => {
  const { tools, calls, cards, agent } = await runtime(t, [], 0, 'etl')
  const spec = tools.uqp_report.parameters
  assert.deepEqual(Object.keys(spec.properties).sort(), ['at', 'check', 'name', 'retries'])
  assert.equal(spec.additionalProperties, false)
  for (const args of [{ group: 'model' }, { metric: 'apr' }, { sql: 'SELECT 1' }, { queryId: 'q' },
    { ticket: 'token' }, { at: '9:20' }, { at: '24:00' }, { at: '07:65' }, { retries: 6 },
    { retries: 0.2 }, { retries: -1 }, { check: 1 }, { name: 'a' }, { name: 'x'.repeat(51) }, { name: '违规<>名称' }]) {
    await assert.rejects(tools.uqp_report.execute(args, { agent }))
  }
  assert.equal(calls.length, 0)
  assert.equal(cards.length, 0)
})

test('首次报表仅确认异常计数，后续局部调整保持原绑定和周口径', async t => {
  const replies = [draft(), draft('apr', true), draft('apr', true, { retries: 4 })]
  const { tools, cards, calls, events, agent } = await runtime(t, replies, 0, 'etl')
  const text = await tools.uqp_report.execute({ at: '08:15', name: ' 稳定性周报 ' }, { agent })
  assert.equal(cards.length, 1)
  assert.deepEqual(cards[0].options.map(o => o.label), ['单独统计异常', '仅汇总'])
  assert.match(cards[0].detail, /APR 异常设备占比.*上周日（week_end）.*每周一 08:15/s)
  assert.match(text, /汇总前单独统计异常记录，不阻断、不剔除/)
  assert.match(text, /发生崩溃或应用无响应/)
  assert.doesNotMatch(text, /指纹|尝试总数|前一自然日|12 月|private_/)
  const change = await tools.uqp_report.execute({ retries: 4 }, { agent })
  assert.match(change, /重试 4 次/)
  assert.equal(cards.length, 1)
  assert.deepEqual(calls.map(c => [c.action, c.body]), [
    ['report', { at: '08:15', name: '稳定性周报' }], ['report', { check: true }], ['report', { retries: 4 }],
  ])
  assert.ok(events.every(e => e.type === 'plugin:uqp-aresclaw/review'))
  assert.equal(events.at(-1).data.view.tasks[0].sql, 'SELECT private_check')
})

test('明确不增加检查时不弹多余卡片。保存、送审分别人工确认，核对前一日激活量', async t => {
  const initial = draft('activations')
  const saved = draft('activations', false, { status: 'DRAFT', jobId: 'job-1' })
  const pending = draft('activations', false, { status: 'PENDING', jobId: 'job-1', approvalId: 'app-1' })
  const replies = [initial, initial, { ...initial, ticket: first }, saved, { ...saved, ticket: next }, pending]
  const { tools, agent, calls, events, cards } = await runtime(t, replies, [1, 1], 'etl')
  const text = await tools.uqp_report.execute({ check: false }, { agent })
  assert.equal(cards.length, 0)
  assert.match(text, /激活量.*前一自然日（dt）.*每天 08:15.*仅汇总/s)
  assert.doesNotMatch(text, /每周一|week_end|指纹|12 月/)
  await tools.uqp_review.execute({}, { agent })
  await tools.uqp_save.execute({}, { agent })
  const result = await tools.uqp_submit.execute({}, { agent })
  assert.match(result, /app-1/)
  assert.deepEqual(calls.map(c => c.action), ['report', 'review', 'save', 'commit', 'submit', 'commit'])
  assert.deepEqual(calls.filter(c => c.action === 'commit').map(c => c.body), [{ ticket: first }, { ticket: next }])
  assert.deepEqual(cards.map(c => c.options[1].label), ['仅保存停用草稿', '仅提交本地审批'])
  for (const card of cards) assert.match(card.detail, /激活量.*前一自然日.*仅汇总/s)
  assert.doesNotMatch(JSON.stringify([result, cards, events]), new RegExp(first + '|' + next))
})

test('通用卡片取消不保存，不接受错误排期或中途切换已绑定查询', async t => {
  const top = draft('top_apps')
  const changed = draft('top_apps', false, { source: { id: 'qry-other' } })
  const bad = draft('top_apps', false, { cron: '15 8 * * *' })
  const { tools, agent, calls, cards, events } = await runtime(t, [bad, top, top, changed], [{ selected: [] }, 1], 'etl')
  await assert.rejects(tools.uqp_report.execute({}, { agent }), /排期/)
  const text = await tools.uqp_report.execute({}, { agent })
  assert.match(text, /未保存/)
  assert.match(cards[0].detail, /Top 5/)
  await assert.rejects(tools.uqp_report.execute({}, { agent }), /绑定的查询/)
  assert.equal(events.at(-1).data.view, null)
  assert.deepEqual(calls.map(c => c.action), ['report', 'report', 'report', 'report'])
})

test('旧指纹日报保留原有两道卡片，不再声称固定周日期', async t => {
  const view = { ...draft('activations').view, report: undefined, name: '指纹解锁日报', baseline: '来源周报',
    tasks: [{ name: '汇总指纹解锁率' }], changes: [] }
  const { tools, agent, calls, cards } = await runtime(t, [{ view }, { view }, { view }], [0, 1], 'etl')
  const text = await tools.uqp_daily.execute({}, { agent })
  assert.deepEqual(cards.map(c => c.id), ['group', 'check'])
  assert.deepEqual(calls.map(c => c.body), [{}, { group: 'model' }, { check: false }])
  assert.match(text, /前一自然日的指纹解锁成功率/)
  assert.doesNotMatch(text, /12 月|每周一|week_end/)
})
