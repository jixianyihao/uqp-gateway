import test from 'node:test'
import assert from 'node:assert/strict'
import { registerTools } from './host.mjs'

async function runtime(t, replies = [], option = 0, mode = 'ask') {
  const calls = [], events = [], cards = [], tools = {}
  const cwd = process.cwd()
  const agent = {session: { id: 'local-session-for-native-analysis', header: { cwd } }}
  const original = process.env
  process.env = { ...original, UQP_NATIVE_URL: 'http://127.0.0.1:43821/review', UQP_NATIVE_CWD: cwd,
    UQP_NATIVE_KEY: 'ephemeral-test', UQP_NATIVE_ASK: mode === 'etl' ? '0':'1', UQP_NATIVE_ASK_ONLY: mode === 'ask' ? '1':'0' }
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
      return {answers:[{id:q.id,selected:[q.options[Array.isArray(option)?option.shift():option].label]}]}
    }}
  },(_,type,data)=>events.push({type,data}))
  assert.equal(process.env.UQP_NATIVE_KEY,undefined)
  return {calls,events,cards,tools,agent,ask:(args)=>tools.uqp_ask.execute(args,{agent})}
}

const clarify = {view:{kind:'ask',status:'NEEDS_CLARIFICATION',
  analysis:{choices:[{label:'昨天',question:'昨天按机型统计指纹解锁率'}]}}}
const success = {view:{kind:'ask',status:'SUCCEEDED',generatedSql:'SELECT private_value',result:{rows:[[98.32]]}},ticket:'sensitive-ticket'}

test('仅问数模式通过原生问题卡确认，模型和侧栏各自只收到允许的信息',async t=>{
  const {calls,events,cards,tools,ask}=await runtime(t,[clarify,success])
  assert.deepEqual(Object.keys(tools),['uqp_ask'])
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
  await assert.rejects(ask({question:'按版本呢'}),err=>!err.message.includes('confidential'))
  assert.equal(events.at(-1).data.view,null)
})
test('没有绑定问数空间时保持 ETL 工具集不变',async t=>{
  const {tools}=await runtime(t,[],0,'etl')
  assert.deepEqual(Object.keys(tools),['uqp_daily','uqp_review','uqp_save','uqp_submit'])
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
