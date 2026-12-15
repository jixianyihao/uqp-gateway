import { pathToFileURL } from 'node:url'
import { join, dirname, resolve } from 'node:path'
import { randomUUID } from 'node:crypto'

// Resolve against the installed runtime so the Session class is the host's own.
const sdk = join(dirname(process.execPath), 'resources', 'app.asar', 'dsh',
  'node_modules', '@deepseek-ai', 'dsh-session', 'lib', 'index.js')

export const name = 'uqp-aresclaw'
export const inject = ['tools', 'userQuestions', 'workspaceRegistry']

const fields = {
  name: { type: 'string', maxLength: 50, description: '仅在用户指定新名称时提供' },
  at: { type: 'string', description: '上海时间 HH:mm' },
  retries: { type: 'integer', minimum: 0, maximum: 5 },
  group: { type: 'string', enum: ['model', 'version'] },
  check: { type: 'boolean', description: '增加异常次数检查，只计数' }
}
const reportFields = {
  check: { type: 'boolean', description: '是否在汇总前单独统计异常记录，仅在用户明确指定时传入' },
  at: { ...fields.at, pattern: '^([01][0-9]|2[0-3]):[0-5][0-9]$' },
  retries: fields.retries,
  name: { ...fields.name, minLength: 2, pattern: '^[\\u4e00-\\u9fffA-Za-z0-9 ·_-]{2,50}$' }
}
function validReportSpec(args) {
  return (!('check' in args) || typeof args.check === 'boolean') &&
    (!('at' in args) || (typeof args.at === 'string' && new RegExp(reportFields.at.pattern).test(args.at))) &&
    (!('retries' in args) || (Number.isInteger(args.retries) && args.retries >= 0 && args.retries <= 5)) &&
    (!('name' in args) || (typeof args.name === 'string' && args.name === args.name.trim() &&
      new RegExp(reportFields.name.pattern).test(args.name)))
}
const questions = [
  { id: 'group', header: '统计维度', question: '怎么拆分折叠屏的指纹解锁率？', options: [
    { label: '按机型', description: '合并同一机型的所有系统版本' },
    { label: '按机型和系统版本', description: '定位具体版本的变化' }] },
  { id: 'check', header: '质量检查', question: '汇总前要检查尝试次数和成功次数吗？', options: [
    { label: '先检查，再汇总', description: '异常单独计数，不拦截也不剔除' },
    { label: '仅汇总', description: '保留一个只读查询节点' }] }
]
const output = { schema: { type: 'string' }, render: (_, text) => [{ type: 'text', text }] }

function validReport(view) {
  const r = view?.report
  const daily = r?.metric === 'activations'
  return (daily || r?.metric === 'top_apps' || r?.metric === 'apr') &&
    r.period === (daily ? '日报' : '周报') &&
    [r.title, r.formula].every(value => typeof value === 'string' && value.trim()) &&
    view.timezone === 'Asia/Shanghai' && /^([0-5]?[0-9]) ([01]?[0-9]|2[0-3]) \* \* (\*|1)$/.test(view.cron) &&
    view.cron.endsWith(daily ? ' *' : ' 1') && Array.isArray(view.tasks) && [1, 2].includes(view.tasks.length)
}
function reportFacts(v) {
  const r = v.report
  if (!r) return ['前一自然日的指纹解锁成功率按成功总数除以尝试总数计算']
  const daily = r.metric === 'activations'
  const [minute, hour] = v.cron.split(' ')
  const schedule = (daily ? '每天' : '每周一') + ' ' + hour.padStart(2, '0') + ':' + minute.padStart(2, '0') + ' 上海时间'
  return [r.title + ' · ' + r.period, daily ? '前一自然日（dt）' : '上周日（week_end）', r.formula, schedule]
}
const checkSummary = v => v.tasks.length === 2 ? '汇总前单独统计异常记录，不阻断、不剔除' : '仅汇总，不单独统计异常'
function reportQuestion(view) {
  return {
    id: 'report_check', header: '质量检查', question: '汇总前是否单独统计异常记录？',
    detail: literal(reportFacts(view).join('\n')),
    options: [
      { label: '单独统计异常', description: '增加只读检查节点，异常仅计数，不阻断、不剔除' },
      { label: '仅汇总', description: '只保留指标汇总节点' }
    ]
  }
}

function summarize(view) {
  const tasks = view.tasks.map(t => t.name).join(' → ')
  const id = [view.jobId, view.approvalId].filter(Boolean).join(' · ')
  const differences = view.changes.map(n => n.label + '（' + n.action + '）').join('、')
  return [view.name, id, view.status, tasks, !view.report && '上海时间 ' + view.cron, '重试 ' + view.retries + ' 次',
    '对比' + view.baseline + '：' + differences,
    ...reportFacts(view), checkSummary(view),
    '调度关闭，未运行。右侧可审阅各节点 SQL 和变更。', view.sha256 && '提交版本已核对'].filter(Boolean).join('，')
}

export async function apply(ctx) {
  const { appendPluginRecord } = await import(pathToFileURL(sdk).href)
  return registerTools(ctx, appendPluginRecord)
}

// Native question details render Markdown. Neither SQL nor a typed name should create active content.
function literal(value, language = '') {
  const fence = '`'.repeat(Math.max(3, ...Array.from(value.matchAll(/`+/g), m => m[0].length + 1)))
  return [fence + language, value, fence].join('\n')
}

const validName = value => typeof value === 'string' && value === value.trim() &&
  value.length >= 1 && value.length <= 100 && !/[\p{Cc}\p{Cf}\p{Cs}\p{Zl}\p{Zp}]/u.test(value)
const validTicket = value => typeof value === 'string' && /^[a-zA-Z0-9_-]{43}$/.test(value)

// This is deliberately not a tool. Only the live native human-question service can supply these choices.
async function offerQuerySave({ view, saveOffer }, answer, request, show) {
  const sql = view.generatedSql
  let ticket = saveOffer.ticket
  if (!validTicket(ticket) || !validName(saveOffer.name) || typeof sql !== 'string' || !sql.trim()) {
    throw new Error('保存信息不完整')
  }
  const reply = await answer({
    id: 'query_name_' + randomUUID(), header: '问数结果',
    question: '需要保留这条 SQL 吗？可选用默认名称，也可在自定义回答中输入新名称（去除首尾空白后 1–100 个字符）。',
    options: [{ label: '仅查看', description: '保留本次问数结果，不保存查询' },
      { label: '保存为个人查询', description: '下一步核对名称和 SQL，默认名称为「' + saveOffer.name + '」' }]
  })
  const custom = reply?.selected.length === 0 && typeof reply.custom === 'string'
  const useDefault = reply && reply.custom === undefined && reply.selected.length === 1 && reply.selected[0] === '保存为个人查询'
  const name = custom ? reply.custom.trim() : saveOffer.name
  if ((!custom && !useDefault) || !validName(name)) {
    await request('cancel_save_query', { ticket })
    if (custom) show({ ...view, saveStatus: 'INVALID_NAME' })
    return
  }
  const detail = ['保存到 Workspace 的个人查询。不自动共享，不重跑 SQL。租户管理员按权限可查。',
    '查询名称', literal(name), '本次执行的 SQL', literal(sql, 'sql')].join('\n\n')
  let retry = false
  for (let attempt = 0; attempt < 2; attempt++) {
    const confirm = await answer({
      id: 'query_confirm_' + randomUUID(), header: '确认个人查询',
      question: retry ? '上次保存状态未确认。是否用同一请求重试？' : '确认按以下名称保存这条 SQL？',
      detail, options: [{ label: '返回', description: retry ? '停止重试，请在 Workspace 核对' : '取消保存' },
        { label: retry ? '确认重试' : '确认保存', description: '只保存查询定义，不保存结果行' }]
    })
    if (!confirm || confirm.custom !== undefined || confirm.selected.length !== 1 ||
        confirm.selected[0] !== (retry ? '确认重试' : '确认保存')) break
    const result = await request('save_query', { ticket, name })
    if (result.view.status !== 'SUCCEEDED' || result.view.generatedSql !== sql) throw new Error('问数结果已变化')
    const saved = result.view.savedQuery
    if (!result.retry && typeof saved?.id === 'string' && /^qry-[0-9a-f]{12}$/.test(saved.id) &&
        saved.name === name && typeof saved.created === 'boolean') {
      show({ ...view, savedQuery: { id: saved.id, name, created: saved.created } })
      return
    }
    if (result.retry !== true || saved || result.saveOffer?.name !== name || !validTicket(result.saveOffer.ticket)) {
      throw new Error('保存回执异常')
    }
    ticket = result.saveOffer.ticket
    retry = true
  }
  await request('cancel_save_query', { ticket })
  if (retry) show({ ...view, saveStatus: 'UNKNOWN' })
}

export async function registerTools(ctx, appendPluginRecord) {
  const askEnabled = process.env.UQP_NATIVE_ASK === '1'
  const askOnly = process.env.UQP_NATIVE_ASK_ONLY === '1'
  const saveQuery = process.env.UQP_ASK_SAVE_QUERY === '1'
  const url = process.env.UQP_NATIVE_URL
  const key = process.env.UQP_NATIVE_KEY
  const cwd = process.env.UQP_NATIVE_CWD
  for (const k of ['UQP_NATIVE_URL', 'UQP_NATIVE_KEY', 'UQP_NATIVE_CWD', 'UQP_NATIVE_ASK', 'UQP_NATIVE_ASK_ONLY', 'UQP_ASK_SAVE_QUERY']) delete process.env[k]
  if (!cwd || !key || !/^http:\/\/127\.0\.0\.1:\d+\/review$/.test(url)) throw new Error('需要本机 Workspace 连接')
  await ctx.workspaceRegistry.create(cwd)
  let busy = false
  const planned = new Set()
  const reports = new Map()
  function register(tool, description, action, properties = {}) {
    ctx.tools.register({
      name: tool, description, parameters: { type: 'object', properties, ...(action === 'ask' ? { required: ['question'] } : {}), additionalProperties: false }, output,
      async execute(args, { agent, signal }) {
        const session = agent.session
        if (busy || !session.header.cwd || session.header.origin === 'subagent'
          || resolve(session.header.cwd).toLowerCase() !== resolve(cwd).toLowerCase()
          || !args || Array.isArray(args) || typeof args !== 'object'
          || Object.keys(args).some(k => !Object.hasOwn(properties, k))) {
          throw new Error('请在指定工作区的新会话按顺序操作')
        }
        const analytical = action === 'ask'
        if (action === 'report') {
          args = { ...args }
          if (typeof args.name === 'string') args.name = args.name.trim()
          if (!validReportSpec(args)) throw new Error('请核对报表名称、上海时间、重试次数或检查选项')
        }
        const channel = analytical ? 'plugin:uqp-aresclaw/ask' : 'plugin:uqp-aresclaw/review'
        if (analytical && (typeof args.question !== 'string' || !args.question.trim() || args.question.length > 2000
          || ('reset' in args && typeof args.reset !== 'boolean'))) throw new Error('请输入一个有效的问数问题')
        busy = true
        let saving = false
        const sid = session.id
        const show = view => appendPluginRecord(session, channel, { sid, view })
        const checkSession = () => {
          signal?.throwIfAborted()
          if (agent.session !== session || session.id !== sid || session.header.origin === 'subagent'
              || !session.header.cwd || resolve(session.header.cwd).toLowerCase() !== resolve(cwd).toLowerCase()) {
            throw new Error('会话已变化')
          }
        }
        const request = async (step, body) => {
          checkSession()
          const response = await fetch(url, {
            method: 'POST', signal, redirect: 'error',
            headers: { 'Content-Type': 'application/json', Authorization: 'Bearer ' + key },
            body: JSON.stringify({ session: sid, action: step, body })
          })
          if (!response.ok) throw new Error('无法连接本地工作台，请先核实操作状态')
          const result = await response.json()
          checkSession()
          if (result.error) throw new Error(analytical ? '问数未完成，请核对所选专家和表权限' : result.error)
          if (analytical && (result.view?.kind !== 'ask' || !['SUCCEEDED', 'FAILED', 'NEEDS_CLARIFICATION'].includes(result.view.status))) {
            throw new Error('问数服务返回格式异常')
          }
          if (!analytical && (step === 'report' || reports.has(sid) || result.view?.report !== undefined)) {
            const v = result.view
            if (!validReport(v) || (step === 'report' && Object.hasOwn(body, 'check') && (v.tasks.length === 2) !== body.check)) {
              throw new Error('无法核对报表口径、检查选项或排期，请重新审阅')
            }
            const { metric, period, title, formula } = v.report
            const binding = JSON.stringify([v.source?.id, metric, period, title, formula])
            if (reports.has(sid) && reports.get(sid) !== binding) throw new Error('绑定的查询或指标已变化，请重新审阅')
            reports.set(sid, binding)
          }
          // Only the view is persisted in this native conversation. Never record a write ticket.
          if (!analytical || step === 'ask') show(result.view)
          return result
        }
        const humanAnswer = async question => {
          const { answers } = await ctx.userQuestions.ask({ agent, signal, questions: [question] })
          const answer = answers?.[0]
          return Array.isArray(answers) && answers.length === 1 && answer?.id === question.id
            && Array.isArray(answer.selected) ? answer : null
        }
        const choose = async question => {
          const answer = await humanAnswer(question)
          if (!answer || answer.custom !== undefined || answer.selected.length !== 1) return -1
          return question.options.findIndex(item => item.label === answer.selected[0])
        }
        try {
          if (analytical) show(null)
          let result = await request(action, args)
          if (analytical) {
            // Answers belong to the local sidebar. Only a fixed status goes back to the model.
            for (let round = 0; round < 2 && result.view.status === 'NEEDS_CLARIFICATION'; round++) {
              const choices = result.view.analysis?.choices
              if (!Array.isArray(choices) || !choices.length || choices.length > 12
                || !choices.every(c => typeof c?.label === 'string' && typeof c.question === 'string' && c.question.trim())) break
              let selected
              for (let start = 0; start < choices.length;) {
                const more = choices.length - start > 3
                const page = choices.slice(start, start + (more ? 2 : 3))
                const options = page.map((c, index) => ({
                  label: choices.some(other => other !== c && other.label === c.label)
                    ? (start + index + 1) + '. ' + c.label : c.label,
                  description: c.question
                }))
                if (more) options.push({ label: '更多选项', description: '查看其他绑定表或指标' })
                options.push({ label: '返回对话', description: '暂不执行查询' })
                const choice = await choose({ id: 'ask' + round + '_' + start, header: '确认口径',
                  question: '请确认这次问数的条件', options })
                if (more && choice === page.length) { start += page.length; continue }
                selected = page[choice]
                break
              }
              if (!selected) break
              result = await request('ask', { question: selected.question })
            }
            if (result.view.status === 'NEEDS_CLARIFICATION') return '尚未执行查询，请用户在会话中补充右侧所缺条件。不要自行选择。'
            if (result.view.status === 'FAILED') return '本次问数未成功，请用户核对右侧状态。不要猜测数据或自动重试。'
            if (saveQuery && result.saveOffer) {
              saving = true
              await offerQuerySave(result, humanAnswer, request, show)
            }
            return '问数成功。请提示用户在右侧查看本次口径、结果和 SQL。数据仅在本地展示，不要编造数值。'
          }
          const draftKey = sid + ':' + action
          if (action === 'plan' && !planned.has(draftKey)) {
            for (const question of questions) {
              if (Object.hasOwn(args, question.id)) continue
              const index = await choose(question)
              if (index < 0) return '已停止选择，右侧为待讨论的预览，未保存。'
              result = await request('plan', { [question.id]: question.id === 'group'
                ? ['model', 'version'][index] : index === 0 })
            }
            planned.add(draftKey)
          }
          if (action === 'report' && !planned.has(draftKey)) {
            if (!Object.hasOwn(args, 'check')) {
              const choice = await choose(reportQuestion(result.view))
              if (choice < 0) return '已停止选择，右侧为待讨论的预览，未保存。'
              result = await request('report', { check: choice === 0 })
            }
            planned.add(draftKey)
          }
          if (action === 'save' || action === 'submit') {
            const { view: v, ticket } = result
            const save = action === 'save'
            const label = save ? '仅保存停用草稿' : '仅提交本地审批'
            const detail = literal([v.title || v.name, v.reason, v.jobId, ...reportFacts(v), checkSummary(v), v.tasks.map(t => t.name).join(' → '),
              v.cron + ' · ' + v.timezone + ' · 重试 ' + v.retries + ' 次',
              '拟用身份 ' + v.principal, '草稿 ' + v.draftHash.slice(0, 12)].filter(Boolean).join('\n'))
            const choice = await choose({ id: action, header: '人工确认', question: '核对右侧 SQL 后，是否' + label + '？',
              detail, options: [{ label: '返回讨论', description: '不提交任何变更' },
                { label, description: save ? '不发起审批' : '不批准、不运行、不启用调度' }] })
            if (choice !== 1) {
              await request('review', {}) // Also retire the pending ticket on the host bridge.
              return '用户取消了操作，未写入。请停止并等待下一条要求。'
            }
            result = await request('commit', { ticket })
          }
          if (action === 'plan') {
            return '原生卡片交互已结束，分组和质量检查已经确定，无待选项。请直接总结实际生效的两个选项，不要再请用户选。' + summarize(result.view)
          }
          return summarize(result.view)
        } catch (error) {
          show(null)
          if (saving) throw new Error('个人查询状态未确认，请在 Workspace 的已保存查询中核对，不要重跑。')
          if (analytical) throw new Error('本次问数未完成。请检查当前会话、所选专家及本人表权限。')
          throw error
        } finally {
          busy = false
        }
      }
    })
  }
  if (askEnabled) {
    register('uqp_ask', '通过 Workspace 中绑定的专家，按本人权限只读问数，支持最新产品激活量、指纹解锁率、Top 5 应用活跃设备、APR 异常设备占比和记录数。传用户的原始问题或追问，不生成 SQL。时间或维度不清时会弹出原生问题卡。结果在右侧展示，仅在用户要求重新开始时传 reset。', 'ask', {
      question: { type: 'string', minLength: 1, maxLength: 2000 },
      reset: { type: 'boolean' }
    })
  }
  if (askOnly) return
  register('uqp_daily', '从本人周报起草或调整折叠屏指纹解锁日报。只传用户指定的修改，首次未指定的分组与检查自动展示原生选项，右侧提供变更审阅。仅预览。', 'plan', fields)
  register('uqp_report', '从已绑定的本人查询起草或调整激活量日报、Top 应用周报或 APR 周报。指标、口径和周期由绑定查询确定。只传用户明确指定的检查、时间、重试次数或作业名，未指定检查时首次弹出原生卡片。仅预览，不保存。', 'report', reportFields)
  register('uqp_review', '从 Workspace 复核已绑定的 ETL 申请、提交内容和审核状态，或查看当前变更。右侧自动展示完整 SQL 与差异。只读。', 'review')
  register('uqp_save', '仅在用户明确要求保存时，弹出人工确认卡，保存停用草稿。不能同时提审。', 'save')
  register('uqp_submit', '仅在用户明确要求将已保存的作业送审时，弹出人工确认卡，送本地人工审核。不批准、不上线。', 'submit')
}
