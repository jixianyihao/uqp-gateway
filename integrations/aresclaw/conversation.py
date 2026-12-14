"""ETL draft state for one local AresClaw session."""
import hashlib
import json
import re
import threading
from copy import deepcopy
from bridge import run_tool
from workspace import WorkspaceError, daily_tasks

OPTIONS = {
    'model': ('按机型汇总，不区分版本。', {'group': 'model'}),
    'version': ('按机型和系统版本拆开统计。', {'group': 'version'}),
    'check': ('汇总前先检查异常，异常只计数，全部记录继续汇总。', {'check': True}),
    'simple': ('去掉检查节点，只做汇总。', {'check': False}),
    'early': ('改为上海时间每天 08:00。', {'at': '08:00'}),
    'later': ('改为上海时间每天 08:15。', {'at': '08:15'}),
}
ACTIONS = {
    'save': ('确认只保存这版停用草稿，不提审。', 'save_draft', '保存停用草稿'),
    'submit': ('确认只提交本地发布审批，不启用调度。', 'submit_review', '提交本地审批'),
    'read': ('现在审核到哪一步了？查一下作业和审批状态。', 'read_status', '回查作业状态'),
}
FIELDS = {
    'group': {'type': 'string', 'enum': ['model', 'version'], 'description': '仅机型或机型和版本'},
    'check': {'type': 'boolean', 'description': '汇总前增加异常计数节点，不阻断'},
    'at': {'type': 'string', 'pattern': r'^([01][0-9]|2[0-3]):[0-5][0-9]$', 'description': '上海时间 HH:mm'},
    'retries': {'type': 'integer', 'minimum': 0, 'maximum': 5},
    'name': {'type': 'string', 'maxLength': 50, 'description': '用户明确指定的作业名'},
}


def draft_of(spec):
    if (set(spec) != FIELDS.keys() or spec['group'] not in ('version', 'model')
            or type(spec['check']) is not bool or type(spec['retries']) is not int
            or not 0 <= spec['retries'] <= 5
            or not re.fullmatch(FIELDS['at']['pattern'], spec['at'])
            or not re.fullmatch(r'[\u4e00-\u9fffA-Za-z0-9 ·_-]{2,50}', spec['name'])
            or spec['name'] != spec['name'].strip()):
        raise ValueError('草稿参数不符合模板')
    hour, minute = map(int, spec['at'].split(':'))
    return {'name': spec['name'], 'description': '终端维测 · 前一自然日折叠屏指纹解锁。只读，保持调度关闭。',
            'scheduleCron': f'{minute} {hour} * * *', 'timezone': 'Asia/Shanghai',
            'maxRetries': spec['retries'], 'enabled': False, 'tags': ['终端维测', 'AresClaw'],
            'tasks': daily_tasks(spec['group'] == 'version', spec['check'])}


def fingerprint(draft):
    return hashlib.sha256(json.dumps(draft, sort_keys=True, ensure_ascii=False).encode()).hexdigest()


def receipt_text(receipt):
    """Status statements use only validated API facts, never model predictions."""
    status = {'DRAFT': '停用草稿，尚未提审', 'PENDING': '等待人工审核', 'APPROVED': '审核已通过',
              'REJECTED': '审批已拒绝', 'EXPIRED': '审批已过期', 'CANCELLED': '审批已取消'}
    number = receipt.get('approvalId') or receipt['jobId']
    result = status.get(receipt['status'], receipt['status'])
    return f"{number} · {result}。调度关闭，作业未运行。当前入口不提供启用调度操作。"


class Conversation:
    def __init__(self, runtime, workspace):
        self.runtime = runtime
        self.workspace = workspace
        self.spec = dict(group='model', check=False, at='08:00', retries=0, name='折叠屏指纹解锁日报')
        self.source = None
        self.receipt = {}
        self.draft = None
        self.revision = 0
        self.turns = []
        self.lock = threading.RLock()
        self.busy = False
        self.uncertain = False

    def reopen(self, job_id, approval_id=None):
        with self.lock:
            if self.busy or self.turns or self.draft:
                raise ValueError()
            source = self.workspace.source()
            draft, receipt = self.workspace.reopen(job_id, approval_id)
            minute, hour = map(int, draft['scheduleCron'].split()[:2])
            spec = dict(name=draft['name'], retries=draft['maxRetries'], at=f'{hour:02d}:{minute:02d}',
                        group='version' if 'os_build' in draft['tasks'][-1]['sql'] else 'model',
                        check=len(draft['tasks']) == 2)
            if draft_of(spec) != draft:
                raise ValueError('当前作业无法从模板完整还原')
            self.spec, self.source, self.draft, self.receipt = spec, source, draft, receipt

    def view(self):
        with self.lock:
            return deepcopy(dict(session=(self.runtime.session or '')[-8:], spec=self.spec,
                                 source=self.source, draft=self.draft, receipt=self.receipt,
                                 revision=self.revision, digest=fingerprint(self.draft) if self.draft else '',
                                 turns=self.turns, busy=self.busy, uncertain=self.uncertain))

    def start(self, body):
        with self.lock:
            if self.busy or self.uncertain or body.get('revision') != self.revision:
                raise ValueError()
            action = body['action']
            if action in OPTIONS and self.draft and not self.receipt:
                text, patch = OPTIONS[action]
            elif action == 'chat':
                text, patch = body['text'].strip(), None
                if not 0 < len(text) <= 450:
                    raise ValueError()
            elif action in ACTIONS and self.draft and body.get('digest') == fingerprint(self.draft):
                if action == 'save' and self.receipt:
                    raise ValueError()
                if action != 'save' and not self.receipt:
                    raise ValueError()
                if action == 'submit' and self.receipt['status'] != 'DRAFT':
                    raise ValueError()
                text, patch = ACTIONS[action][0], {}
            else:
                raise ValueError()
            self.busy = True
            self.revision += 1
            item = {'question': text, 'answer': '', 'action': action, 'stage': '正在连接智能体'}
            self.turns.append(item)
            thread = threading.Thread(target=self._run, args=(item, patch), daemon=True)
            thread.start()
            return thread

    def _run(self, item, patch):
        action = item['action']
        operation = 'read' if self.receipt and action == 'chat' else action
        name, label = ACTIONS.get(operation, ('', 'plan_daily', '核对周报并更新草稿'))[1:]
        fields = FIELDS if name == 'plan_daily' and patch is None else {}
        tool = {'name': name, 'description': label + '。仅传用户明确要求修改的字段，未改字段省略。卡片参数由工具绑定。',
                'inputSchema': {'type': 'object', 'properties': fields, 'additionalProperties': False},
                'annotations': {'readOnlyHint': operation not in ('save', 'submit'),
                                'destructiveHint': False, 'openWorldHint': False}}
        called = False
        writing = False
        failure = None

        def publish(kind, value):
            with self.lock:
                if kind == 'session':
                    item['stage'] = '智能体正在处理'
                elif kind == 'text' and called and not self.receipt:
                    item['answer'] += value

        def execute(args):
            nonlocal failure
            try:
                return apply(args)
            except WorkspaceError as exc:
                failure = str(exc)
                raise

        def apply(args):
            nonlocal called, writing
            with self.lock:
                item.update(tool=name, stage='正在' + label)
            if not set(args).issubset(fields):
                raise ValueError()
            if name == 'plan_daily':
                source = self.workspace.source()
                spec = {**self.spec, **(args if patch is None else patch)}
                draft = draft_of(spec)
                with self.lock:
                    self.spec, self.draft, self.source = spec, draft, source
            else:
                if operation == 'save':
                    writing = True
                    receipt = self.workspace.save(deepcopy(self.draft))
                elif operation == 'submit':
                    writing = True
                    receipt = self.workspace.submit(deepcopy(self.draft), self.receipt['jobId'])
                else:
                    receipt = self.workspace.read(self.draft, self.receipt['jobId'], self.receipt.get('approvalId'))
                with self.lock:
                    self.receipt = receipt
                    writing = False
            with self.lock:
                called = True
                item.update(verified=True, stage='工具已返回，正在整理答复', draftHash=fingerprint(self.draft)[:12])
                return dict(source=self.source, settings=self.spec,
                            derivedJob='从周报派生独立日报，原周报不变。取前一自然日，每天一次，上海时间。',
                            cron=self.draft['scheduleCron'], nodes=self.draft['tasks'],
                            receipt=self.receipt or '未保存', scheduling=False)

        prompt = (
            '你是 AresClaw 终端维测助手。每轮必须先调用一次 mcp__uqp__' + name +
            '，不要先说话。只用这个工具，按返回内容用中文回答用户，最多两句、70字。不要复述指令或工具名，'
            '不要使用 Markdown。日报只支持前一自然日、上海时区、只读、不落表。成功率是成功总数除以尝试总数，'
            '分母零返回空。检查仅计数，空数据时异常数也为零，不阻断、不报警。保存与提审须分别点卡片，'
            '不能凭文字执行，不能称已发布或运行。此入口永远不能批准或启用调度，不建议用户在卡片上操作调度。'
            '若工具允许修改，只传本轮明确修改的字段。询问或不支持的要求传空对象。'
            '当前设置' + json.dumps(self.spec, ensure_ascii=False) + '。用户本轮输入：' + item['question'])
        try:
            answer = run_tool(self.runtime, prompt, tool, execute, publish)
            if not called:
                raise RuntimeError()
            if action == 'read':
                answer = receipt_text(self.receipt)
                item['receiptAnswer'] = True
            elif self.receipt:
                ids = re.findall(r'(?:job|apr)-[a-zA-Z0-9]+', answer)
                if (any(number not in self.receipt.values() for number in ids)
                        or re.search('已(发布|上线|启动|执行|运行|批准|启用)|审核通过了', answer)):
                    answer = '请以右侧工作台返回的作业编号和审核状态为准。调度关闭，尚未运行。'
            with self.lock:
                item.update(answer=answer.strip(), stage='已核对')
        except Exception:
            with self.lock:
                self.uncertain = writing and self.workspace.attempted(operation)
                item.update(error=True, stage='尚未核实',
                            answer=((failure or '操作结果未确认，请到 Workspace 核对。') + ' 已锁定写入。' if self.uncertain else
                                    failure if failure else
                                    '工具已返回，智能体答复中断。请核对右侧数据。' if called else
                                    '本轮未取得有效工具回执，已保留上次状态。请检查本地连接或输入。'))
        finally:
            with self.lock:
                self.busy = False
