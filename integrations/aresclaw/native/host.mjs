import { pathToFileURL } from 'node:url'
import { join, dirname, resolve } from 'node:path'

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
const questions = [
  { id: 'group', header: '统计维度', question: '怎么拆分折叠屏的指纹解锁率？', options: [
    { label: '按机型', description: '合并同一机型的所有系统版本' },
    { label: '按机型和系统版本', description: '定位具体版本的变化' }] },
  { id: 'check', header: '质量检查', question: '汇总前要检查尝试次数和成功次数吗？', options: [
    { label: '先检查，再汇总', description: '异常单独计数，不拦截也不剔除' },
    { label: '仅汇总', description: '保留一个只读查询节点' }] }
]
const output = { schema: { type: 'string' }, render: (_, text) => [{ type: 'text', text }] }

function summarize(view) {
  const tasks = view.tasks.map(t => t.name).join(' → ')
  const id = [view.jobId, view.approvalId].filter(Boolean).join(' · ')
  const differences = view.changes.map(n => n.label + '（' + n.action + '）').join('、')
  return [view.name, id, view.status, tasks, '上海时间 ' + view.cron, '重试 ' + view.retries + ' 次',
    '对比' + view.baseline + '：' + differences,
    '来源周报覆盖 12 月 7 至 13 日，日报改为前一自然日。成功率按成功总数除以尝试总数计算',
    view.tasks.length === 2 && '异常只计数，不中断也不剔除',
    '调度关闭，未运行。右侧可审阅各节点 SQL 和变更。', view.sha256 && '提交版本已核对'].filter(Boolean).join('，')
}

export async function apply(ctx) {
  const { appendPluginRecord } = await import(pathToFileURL(sdk).href)
  return registerTools(ctx, appendPluginRecord)
}

export async function registerTools(ctx, appendPluginRecord) {
  const askEnabled = process.env.UQP_NATIVE_ASK === '1'
  const askOnly = process.env.UQP_NATIVE_ASK_ONLY === '1'
  const url = process.env.UQP_NATIVE_URL
  const key = process.env.UQP_NATIVE_KEY
  const cwd = process.env.UQP_NATIVE_CWD
  for (const k of ['UQP_NATIVE_URL', 'UQP_NATIVE_KEY', 'UQP_NATIVE_CWD', 'UQP_NATIVE_ASK', 'UQP_NATIVE_ASK_ONLY']) delete process.env[k]
  if (!cwd || !key || !/^http:\/\/127\.0\.0\.1:\d+\/review$/.test(url)) throw new Error('需要本机 Workspace 连接')
  await ctx.workspaceRegistry.create(cwd)
  let busy = false
  let planned = false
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
        const channel = analytical ? 'plugin:uqp-aresclaw/ask' : 'plugin:uqp-aresclaw/review'
        if (analytical && (typeof args.question !== 'string' || !args.question.trim() || args.question.length > 2000
          || ('reset' in args && typeof args.reset !== 'boolean'))) throw new Error('请输入一个有效的问数问题')
        busy = true
        const request = async (step, body) => {
          signal?.throwIfAborted()
          const response = await fetch(url, {
            method: 'POST', signal, redirect: 'error',
            headers: { 'Content-Type': 'application/json', Authorization: 'Bearer ' + key },
            body: JSON.stringify({ session: session.id, action: step, body })
          })
          if (!response.ok) throw new Error('无法连接本地工作台，请先核实操作状态')
          const result = await response.json()
          if (result.error) throw new Error(analytical ? '问数未完成，请核对空间与表权限' : result.error)
          if (analytical && (result.view?.kind !== 'ask' || !['SUCCEEDED', 'FAILED', 'NEEDS_CLARIFICATION'].includes(result.view.status))) {
            throw new Error('问数服务返回格式异常')
          }
          // Only the view is persisted in this native conversation. Never record a write ticket.
          appendPluginRecord(session, channel, { sid: session.id, view: result.view })
          return result
        }
        const choose = async question => {
          const { answers } = await ctx.userQuestions.ask({ agent, signal, questions: [question] })
          const answer = answers?.[0]
          if (answers?.length !== 1 || answer.id !== question.id || answer.custom
            || !Array.isArray(answer.selected) || answer.selected.length !== 1) return -1
          return question.options.findIndex(item => item.label === answer.selected[0])
        }
        try {
          if (analytical) appendPluginRecord(session, channel, { sid: session.id, view: null })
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
            return '问数成功。请提示用户在右侧查看本次口径、结果和 SQL。数据仅在本地展示，不要编造数值。'
          }
          if (action === 'plan' && !planned) {
            for (const question of questions) {
              if (Object.hasOwn(args, question.id)) continue
              const index = await choose(question)
              if (index < 0) return '已停止选择，右侧为待讨论的预览，未保存。'
              result = await request('plan', { [question.id]: question.id === 'group'
                ? ['model', 'version'][index] : index === 0 })
            }
            planned = true
          }
          if (action === 'save' || action === 'submit') {
            const { view: v, ticket } = result
            const save = action === 'save'
            const label = save ? '仅保存停用草稿' : '仅提交本地审批'
            const detail = [v.title || v.name, v.reason, v.jobId, v.tasks.map(t => t.name).join(' → '),
              v.cron + ' · ' + v.timezone + ' · 重试 ' + v.retries + ' 次',
              '拟用身份 ' + v.principal, '草稿 ' + v.draftHash.slice(0, 12)].filter(Boolean).join('  \n')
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
          appendPluginRecord(session, channel, { sid: session.id, view: null })
          if (analytical) throw new Error('本次问数未完成。请检查当前会话、问数空间及本人表权限。')
          throw error
        } finally {
          busy = false
        }
      }
    })
  }
  if (askEnabled) {
    register('uqp_ask', '在绑定的 Workspace 空间用本人权限只读问数，支持最新产品激活量、指纹解锁率、Top 5 应用活跃设备、APR 异常设备占比和记录数。传用户的原始问题或追问，不生成 SQL。时间或维度不清时会弹出原生问题卡。结果在右侧展示，仅在用户要求重新开始时传 reset。', 'ask', {
      question: { type: 'string', minLength: 1, maxLength: 2000 },
      reset: { type: 'boolean' }
    })
  }
  if (askOnly) return
  register('uqp_daily', '从本人周报起草或调整折叠屏指纹解锁日报。只传用户指定的修改，首次未指定的分组与检查自动展示原生选项，右侧提供变更审阅。仅预览。', 'plan', fields)
  register('uqp_review', '从 Workspace 复核已绑定的 ETL 申请、提交内容和审核状态，或查看当前变更。右侧自动展示完整 SQL 与差异。只读。', 'review')
  register('uqp_save', '仅在用户明确要求保存时，弹出人工确认卡，保存停用草稿。不能同时提审。', 'save')
  register('uqp_submit', '仅在用户明确要求将已保存的作业送审时，弹出人工确认卡，送本地人工审核。不批准、不上线。', 'submit')
}
