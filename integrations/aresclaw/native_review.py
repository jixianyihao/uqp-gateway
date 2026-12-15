"""Single-session change review. The native host owns interaction, never the model."""
from copy import deepcopy
import hashlib
from difflib import SequenceMatcher
import re
import secrets
import threading

from conversation import draft_of, fingerprint, FIELDS
from metric_report import draft as report_draft
from native_ask import Questions
from release_check import verify_release, _principal
from workspace import WorkspaceError, _require, _summary, _WEEK, configured_space

DEFAULT = dict(group="model", check=False, at="08:00", retries=0, name="折叠屏指纹解锁日报")


def lines(before, after):
    old, new = before.splitlines(), after.splitlines()
    result = []
    for op, a, b, c, d in SequenceMatcher(None, old, new, autojunk=False).get_opcodes():
        if op == "equal":
            result.extend([" ", row] for row in old[a:b])
        else:
            result.extend(["-", row] for row in old[a:b])
            result.extend(["+", row] for row in new[c:d])
    return result


def compare(draft, previous, source_sql=None):
    # The last node always computes the metric. A check may be inserted before it.
    old = previous["tasks"] if previous else [{"sql": source_sql if source_sql is not None else _summary(True, _WEEK)}]
    changes = []
    tasks = draft["tasks"]
    if len(tasks) == 2 or len(old) == 2:
        changes.append((old[0] if len(old) == 2 else None, tasks[0] if len(tasks) == 2 else None))
    changes.append((old[-1], tasks[-1]))
    return [dict(label=(after or before)["name"],
                 action="新增" if not before else "移除" if not after else "不变" if before["sql"] == after["sql"] else "修改",
                 diff=lines(before["sql"] if before else "", after["sql"] if after else ""))
            for before, after in changes]


class Review:
    """One local workspace identity. A pinned existing request is strictly read-only."""
    def __init__(self, ws, job=None, approval=None):
        _require(re.fullmatch(r"https://127\.0\.0\.1:\d{1,5}", ws._base), "只允许本机开发集群")
        _require(not approval or job, "审批编号需要对应作业")
        self.ask_only = bool(ws._ask_space)
        _require(not self.ask_only or not (job or approval), "问数专用模式不能接续作业或审批")
        space = ws._ask_space or configured_space()
        self.questions = Questions(ws, space) if space else None
        self.ws, self.job, self.approval = ws, job, approval
        self.lock = threading.Lock()
        self.sid = self.pending = self.draft = None
        self.previous = self.identity = None
        self.spec = {}
        self._pinned_source = None
        self.rev = 0
        self.blocked = False
        if job:
            self.draft, _ = ws.reopen(job, approval)
            self._pinned_source = deepcopy(ws.source())

    def _source(self):
        source = self.ws.source()
        _require(self._pinned_source is None or self._pinned_source == source, "来源查询已变化，请重新核对")
        return source

    def handle(self, sid, action, body):
        with self.lock:
            _require(isinstance(sid, str) and re.fullmatch(r"[a-zA-Z0-9_-]{20,100}", sid)
                     and self.sid in (None, sid), "该入口绑定了另一个会话，请重新启动")
            _require(type(body) is dict, "参数格式无效")
            if action == "ask":
                _require(self.questions is not None, "请将 UQP_GENIE_SPACE_ID 设为专家 ID 并重新启动")
                self.sid = sid
                return self.questions.ask(body)
            if action in ("save_query", "cancel_save_query"):
                _require(self.sid == sid and self.questions is not None, "请先在本会话完成问数")
                return self.questions.confirm(body, cancel=action == "cancel_save_query")
            if self.questions:
                self.questions.pending = None
            _require(not self.ask_only, "问数专用模式不能操作 ETL")
            _require(not self.blocked, "操作状态不确定，请先到 Workspace 核对")
            self.sid = sid
            pending, self.pending = self.pending, None
            if action == "commit":
                _require(pending and set(body) == {"ticket"} and body["ticket"] == pending[0]
                         and fingerprint(self.draft) == pending[2], "确认已失效，请重新查看变更")
                _require(pending[3] == self._view() and self.identity == pending[4], "确认期间内容已变化，请重新核对")
                self._commit(pending[1])
                action = "review"
            if action in ("plan", "report"):
                _require(not self.job, "只能编辑当前未保存草稿")
                source = self._source()
                _require(("report" in source) == (action == "report"), "草稿模板与来源查询不匹配")
                if action == "report":
                    # Only schedule and review options are editable. The saved query fixes the metric.
                    spec = self.spec | body
                    draft = report_draft(source["report"], spec)
                else:
                    _require(body.keys() <= FIELDS.keys(), "草稿参数无效")
                    spec = DEFAULT | self.spec | body
                    draft = draft_of(spec)
                if draft != self.draft:
                    self._pinned_source = deepcopy(source)
                    self.previous, self.draft, self.spec = self.draft, draft, spec
                    self.rev += 1
            else:
                _require(action in ("review", "save", "submit") and self.draft, "请先起草或接续作业")
                if action != "review":
                    _require(not body and not self.approval and bool(self.job) == (action == "submit"),
                             "请先核对当前阶段，不能跳过保存或重复提交")
                    self.ws._preflight(self.job)
                    if self.job:
                        self.ws._unsubmitted(self.job)
            snapshot = self._view()
            response = {"view": snapshot}
            if action in ("save", "submit"):
                # One-shot, never part of the conversation, display event or model output.
                ticket = secrets.token_urlsafe(32)
                self.pending = (ticket, action, fingerprint(self.draft), deepcopy(snapshot), self.identity)
                response["ticket"] = ticket
            return response

    def _commit(self, action):
        # A new read is required even if the user kept the native dialog open.
        # A POST with an uncertain outcome is never retried by this session.
        try:
            if action == "save":
                self.job = self.ws.save(self.draft)["jobId"]
            else:
                self.approval = self.ws.submit(self.draft, self.job)["approvalId"]
        except Exception:
            self.blocked = self.ws.attempted(action)
            raise

    def _view(self):
        ws = self.ws
        source = self._source().copy()
        report = source.pop("report", None)
        source_sql = report["sql"] if report else None
        view = dict(source=source, rev=self.rev, name=self.draft["name"], tasks=self.draft["tasks"],
                    cron=self.draft["scheduleCron"], timezone=self.draft["timezone"],
                    retries=self.draft["maxRetries"], status="PREVIEW", submitter=ws._account,
                    baseline="上版草稿" if self.previous else ("来源查询" if report else "来源周报"),
                    changes=compare(self.draft, self.previous, source_sql), draftHash=fingerprint(self.draft),
                    serviceId=ws._service_id)
        if report:
            view["report"] = {key: report[key] for key in ("metric", "title", "period", "formula")}
        if self.previous:
            view["allChanges"] = compare(self.draft, None, source_sql)
            view["before"] = {k: self.previous[k] for k in ("name", "scheduleCron", "maxRetries")}
        if self.approval:
            view.update(verify_release(ws, self.job, self.approval))
        else:
            client, view["principal"] = _principal(ws)
            self.identity = hashlib.sha256(client.encode()).digest()
            if self.job:
                view.update(ws.read(self.draft, self.job, None))
                job = ws._api("jobs/" + self.job)
                _require(job["id"] == self.job and all(job[k] == v for k, v in self.draft.items()),
                         "作业已变化，请重新核对")
                view.update(projectId=job["projectId"], timeoutSec=job["timeoutSec"])
                request = ws.review_request(self.job)
                view.update(title=request["title"], reason=request["reason"])
        return deepcopy(view)
