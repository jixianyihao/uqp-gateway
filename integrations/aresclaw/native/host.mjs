import { pathToFileURL } from 'node:url'
import { join, dirname, resolve } from 'node:path'

// Resolve against the installed runtime so the Session class is the host's own.
const sdk = join(dirname(process.execPath), 'resources', 'app.asar', 'dsh',
  'node_modules', '@deepseek-ai', 'dsh-session', 'lib', 'index.js')
const { appendPluginRecord } = await import(pathToFileURL(sdk).href)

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
  const url = process.env.UQP_NATIVE_URL
  const key = process.env.UQP_NATIVE_KEY
  const cwd = process.env.UQP_NATIVE_CWD
  for (const k of ['UQP_NATIVE_URL', 'UQP_NATIVE_KEY', 'UQP_NATIVE_CWD']) delete process.env[k]
  if (!cwd || !key || !/^http:\/\/127\.0\.0\.1:\d+\/review$/.test(url)) throw new Error('需要本机 Workspace 连接')
  await ctx.workspaceRegistry.create(cwd)
  let busy = false
  let planned = false
  function register(tool, description, action, properties = {}) {
    ctx.tools.register({
      name: tool, description, parameters: { type: 'object', properties, additionalProperties: false }, output,
      async execute(args, { agent, signal }) {
        const session = agent.session
        if (busy || !session.header.cwd || session.header.origin === 'subagent'
          || resolve(session.header.cwd).toLowerCase() !== resolve(cwd).toLowerCase()
          || !args || Array.isArray(args) || typeof args !== 'object'
          || Object.keys(args).some(k => !Object.hasOwn(properties, k))) {
          throw new Error('请在指定工作区的新会话按顺序操作')
        }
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
          if (result.error) throw new Error(result.error)
          // Only the view is persisted in this native conversation. Never record a write ticket.
          appendPluginRecord(session, 'plugin:uqp-aresclaw/review', { sid: session.id, view: result.view })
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
          let result = await request(action, args)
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
          appendPluginRecord(session, 'plugin:uqp-aresclaw/review', { sid: session.id, view: null })
          throw error
        } finally {
          busy = false
        }
      }
    })
  }
  register('uqp_daily', '从本人周报起草或调整折叠屏指纹解锁日报。只传用户指定的修改，首次未指定的分组与检查自动展示原生选项，右侧提供变更审阅。仅预览。', 'plan', fields)
  register('uqp_review', '从 Workspace 复核已绑定的 ETL 申请、提交内容和审核状态，或查看当前变更。右侧自动展示完整 SQL 与差异。只读。', 'review')
  register('uqp_save', '仅在用户明确要求保存时，弹出人工确认卡，保存停用草稿。不能同时提审。', 'save')
  register('uqp_submit', '仅在用户明确要求将已保存的作业送审时，弹出人工确认卡，送本地人工审核。不批准、不上线。', 'submit')
}
