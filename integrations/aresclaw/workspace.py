"""Workspace session for governed fingerprint drafts and native aggregate questions.

The model cannot supply SQL, endpoints or approval identities. Personal queries
require a separate native confirmation and an explicit startup opt-in.
"""
from __future__ import annotations

import copy
import http.client
import http.cookiejar
import json
import os
import re
import ssl
import threading
import urllib.error
import urllib.request
from urllib.parse import urlsplit


class WorkspaceError(RuntimeError):
    """Safe to display. No Workspace response body or token is included."""


class ResponseUnknown(WorkspaceError):
    """The server may have accepted the request. Only idempotent recovery is safe."""


def _require(ok, message):
    if not ok:
        raise WorkspaceError(message)


def configured_space():
    space = os.environ.get("UQP_GENIE_SPACE_ID", "")
    _require(not space or re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_-]{0,39}", space),
             "请核对本机配置的专家 ID")
    return space


TABLE = "datalake.terminal_ops.fold_fingerprint"
_DAY = "dt = current_date - INTERVAL '1' DAY"
_WEEK = "dt BETWEEN DATE '2026-12-07' AND DATE '2026-12-13'"
_CHECK = f"""SELECT count(*) AS invalid_rows
FROM {TABLE}
WHERE {_DAY}
  AND (attempts IS NULL OR successes IS NULL OR attempts <= 0
       OR successes < 0 OR successes > attempts)"""


def _summary(by_version: bool, window: str) -> str:
    keys = "model, os_build" if by_version else "model"
    return f"""SELECT {keys}, sum(attempts) AS attempts,
       sum(successes) AS successes,
       round(100e0 * sum(successes) / nullif(sum(attempts), 0), 2) AS pct
FROM {TABLE}
WHERE {window}
GROUP BY {keys}
ORDER BY pct, {keys}"""


def daily_tasks(group_by_version: bool, check: bool) -> list[dict]:
    """Generate the exact task definitions shown in the panel and sent to Workspace."""
    _require(type(group_by_version) is bool and type(check) is bool, "请明确分组和质量检查选项")
    label = "按机型和版本计算成功率" if group_by_version else "按机型计算成功率"
    nodes = [("检查异常次数", _CHECK)] if check else []
    nodes.append((label, _summary(group_by_version, _DAY)))
    return [dict(name=name, sql=sql, cid="10", catalog="datalake", engine="TRINO", readOnly=True)
            for name, sql in nodes]


def _validate(draft: dict, report=None):
    fields = {"name", "description", "scheduleCron", "timezone", "maxRetries", "enabled", "tags", "tasks"}
    _require(isinstance(draft, dict) and set(draft) == fields and draft["enabled"] is False,
             "仅允许创建停用的日报草稿")
    _require(isinstance(draft["name"], str) and draft["name"].strip() == draft["name"] != ""
             and isinstance(draft["description"], str) and isinstance(draft["tags"], list)
             and all(isinstance(t, str) for t in draft["tags"]), "请核对作业名称、说明和标签")
    if report is not None:
        # Rebuild the definition from the pinned source, never from a task SQL supplied by a caller.
        from metric_report import draft as build_report
        cron = draft["scheduleCron"]
        _require(isinstance(cron, str) and re.fullmatch(r"[0-5]?[0-9] (?:[01]?[0-9]|2[0-3]) \* \* (?:\*|1)", cron)
                 and type(draft["maxRetries"]) is int and isinstance(draft["tasks"], list)
                 and len(draft["tasks"]) in (1, 2), "请核对统计周期与任务节点")
        minute, hour, *_ = cron.split()
        spec = dict(name=draft["name"], at=f"{int(hour):02}:{int(minute):02}",
                    retries=draft["maxRetries"], check=len(draft["tasks"]) == 2)
        _require(draft == build_report(report, spec)
                 and all(t["readOnly"] is True for t in draft["tasks"]), "任务范围或来源口径与已核对的模板不符")
        return
    _require(draft["timezone"] == "Asia/Shanghai" and isinstance(draft["scheduleCron"], str)
             and re.fullmatch(r"[0-5]?[0-9] (?:[01]?[0-9]|2[0-3]) \* \* \*", draft["scheduleCron"])
             and type(draft["maxRetries"]) is int and 0 <= draft["maxRetries"] <= 5,
             "请核对每日排期和重试次数")
    tasks = draft["tasks"]
    _require(any(tasks == daily_tasks(group, check) for group in (False, True) for check in (False, True))
             and all(t["readOnly"] is True for t in tasks), "仅允许已核对的只读指纹日报节点")


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


class Workspace:
    def __init__(self, base: str, token: str, query_id: str, service_id: str, *, local: bool = False,
                 ask_only: bool = False, native_reports: bool = False):
        url = urlsplit(base)
        _require(url.scheme == "https" and url.hostname and not url.username and "@" not in url.netloc
                 and not url.query and not url.fragment and url.path in ("", "/"), "请填写 Workspace HTTPS 地址")
        context = ssl.create_default_context()
        if local:
            _require(re.fullmatch(r"https://127\.0\.0\.1:[0-9]{1,5}/?", base) and 0 < url.port <= 65535,
                     "本地模式只允许连接回环地址的 HTTPS 转发端口")
            context.check_hostname = False
            context.verify_mode = ssl.CERT_NONE
        self._ask_space = configured_space() if ask_only else ""
        self._save_query_space = configured_space() if local and os.environ.get("UQP_ASK_SAVE_QUERY") == "1" else ""
        if ask_only:
            _require(local and token and self._ask_space and not query_id and not service_id,
                     "单独问数需将 UQP_GENIE_SPACE_ID 设为专家 ID 并使用本机 Workspace 登录")
        else:
            _require(token and service_id and re.fullmatch(r"qry-[0-9a-f]{12}", query_id), "缺少有效的会话、查询或服务身份")
        self._base = base.rstrip("/")
        self._http = urllib.request.build_opener(
            urllib.request.ProxyHandler({}), _NoRedirect(), urllib.request.HTTPSHandler(context=context),
            urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))
        self._query_id, self._service_id = query_id, service_id
        self._native_reports = bool(local and native_reports and not ask_only)
        self._source_binding = None
        self._lock = threading.RLock()
        self._draft = self._job_id = self._approval_id = None
        self._submitted = False
        self._digest = None
        user = self._api("session", {"token": token})
        self._account, self._tenant = user.get("account"), user.get("tenantId")
        _require(self._account and self._tenant, "请使用本人的 Workspace 账号登录")

    def _api(self, path, data=None):
        if self._ask_space:
            _require(path in ("session", f"genie/spaces/{self._ask_space}/ask"), "此连接仅支持问数")
        return self._request(path, data)

    def _save_personal_query(self, space, payload):
        # The general ask-only API retains its read-only allowlist. This POST has no caller-supplied path.
        _require(space and self._save_query_space == space and self._ask_space in ("", space)
                 and payload.keys() - {"context"} == {"question", "name", "expectedAccount", "expectedTenantId",
                                                    "queryFingerprint", "requestKey"}
                 and payload.get("expectedAccount") == self._account
                 and payload.get("expectedTenantId") == self._tenant, "请重新核对问数保存权限与所选专家")
        return self._request(f"genie/spaces/{space}/queries", payload)

    def _request(self, path, data):
        body = json.dumps(data).encode() if data is not None else None
        request = urllib.request.Request(self._base + "/ws/api/v1/" + path, data=body,
                                         headers={"Origin": self._base, "Content-Type": "application/json"})
        try:
            with self._http.open(request, timeout=40) as response:
                result = json.load(response)
        except urllib.error.HTTPError as exc:
            try:
                code = json.loads(exc.read(16384)).get("code", "")
                code = code if isinstance(code, str) and re.fullmatch("[A-Z_0-9]{2,60}", code) else ""
            except (ValueError, AttributeError, OSError):
                code = ""
            finally:
                exc.close()
            error = ResponseUnknown if exc.code >= 500 or exc.code == 408 else WorkspaceError
            raise error(f"Workspace 请求未成功（HTTP {exc.code} {code}），请到工作台核对") from None
        except (OSError, ValueError, http.client.HTTPException):
            raise ResponseUnknown("Workspace 响应异常，请到工作台核对后再操作") from None
        if not isinstance(result, dict):
            raise ResponseUnknown("Workspace 返回格式异常")
        return result

    def source(self) -> dict:
        with self._lock:
            q = self._api("queries/" + self._query_id)
            _require(q.get("id") == self._query_id and q.get("owner") == self._account
                     and q.get("tenantId") == self._tenant and q.get("name") and q.get("cid") == "10"
                     and q.get("catalog") == "datalake" and str(q.get("engine")).upper() == "TRINO"
                     and isinstance(q.get("sql"), str), "请选择本人保存的湖仓查询")
            sql = q["sql"].strip().removesuffix(";")
            source = dict(id=q["id"], name=q["name"], cid=q["cid"], table=TABLE)
            if sql.split() == _summary(True, _WEEK).split():
                _require(q.get("source") == "bd-cli", "请选择本人通过 bd-cli 保存的湖仓周报")
            else:
                _require(self._native_reports and q.get("source") in ("workspace", "bd-cli"),
                         "来源 SQL 不属于当前操作支持的模板")
                from metric_report import detect
                report = detect(sql)
                source.update(table=report["table"], report=report)
            binding = (q["name"], q["source"], q["sql"], q.get("version"))
            _require(self._source_binding in (None, binding), "来源查询发生变化，请重新开始审阅")
            self._source_binding = binding
            return source

    def _preflight(self, job_id=None):
        self.source()
        cfg = self._api("governance/config")
        repo = self._api("etl/repositories" + ("?jobId=" + job_id if job_id else ""))
        _require(cfg.get("requireEtlApproval") is True and cfg.get("enforceSoD") is True
                 and cfg.get("oaWebhookConfigured") is False and repo.get("enabled") is False,
                 "仅支持已启用职责分离、关闭企业仓库和外部通知的本地审批环境")

    def attempted(self, action):
        return (action == "save" and self._draft is not None) or (action == "submit" and self._submitted)

    def _unsubmitted(self, job_id):
        approvals = self._api("approvals?scope=mine").get("approvals")
        _require(isinstance(approvals, list) and not any(
            a.get("kind") == "ETL_RELEASE" and a.get("payload", {}).get("jobId") == job_id
            for a in approvals), "当前作业已有申请，请在工作台核对，不重复提审")

    def reopen(self, job_id, approval_id=None):
        """Resume an unsent draft, or attach an exact local receipt in read-only mode."""
        with self._lock:
            _require(self._draft is None and re.fullmatch(r"job-[0-9a-f]{12}", job_id),
                     "请使用本人保存的停用草稿编号")
            job = self._api("jobs/" + job_id)
            _require(job.get("owner") == self._account and job.get("tenantId") == self._tenant
                     and job.get("tags") == ["终端维测", "AresClaw"], "当前作业不可接续")
            draft = {k: job.get(k) for k in ("name", "description", "scheduleCron", "timezone",
                                            "maxRetries", "enabled", "tags", "tasks")}
            _validate(draft, self.source().get("report"))
            self._preflight(job_id)
            if approval_id is None:
                self._unsubmitted(job_id)
            else:
                _require(re.fullmatch(r"apr-[0-9a-f]{12}", approval_id), "请提供有效审批编号")
                approval = self._api("approvals/" + approval_id)
                self._digest = approval.get("payloadSha256", "")
                self._submitted = True
                self._approval_id = approval_id
            self._draft, self._job_id = copy.deepcopy(draft), job_id
            try:
                return draft, self.read(draft, job_id, approval_id)
            except Exception:
                self._draft = self._job_id = self._approval_id = self._digest = None
                self._submitted = False
                raise

    def save(self, draft: dict) -> dict:
        with self._lock:
            _require(self._draft is None, "本次会话已尝试建单，请勿重复创建")
            draft = copy.deepcopy(draft)
            _validate(draft, self.source().get("report"))
            self._preflight()
            jobs = self._api("jobs").get("jobs")
            _require(isinstance(jobs, list) and not any(j.get("name") == draft["name"] for j in jobs),
                     "工作台存在同名作业，请更换名称")
            # Workspace does not offer a job idempotency key. Never retry uncertain writes.
            self._draft = draft
            saved = self._api("jobs", draft)
            job_id = saved.get("id", "")
            _require(re.fullmatch(r"job-[0-9a-f]{12}", job_id) and all(j.get("id") != job_id for j in jobs),
                     "未获得新作业编号，请到工作台核对")
            self._job_id = job_id
            return self.read(draft, job_id, None)

    def review_request(self, job_id: str) -> dict:
        """The same request is used for the confirmation card and the POST."""
        _require(self._draft and job_id == self._job_id, "请先核对已保存的草稿")
        return dict(kind="ETL_RELEASE", title="终端维测 · " + self._draft["name"],
                    reason="本地开发环境，仅供人工复核维测报表，保持调度关闭。",
                    payload=dict(jobId=job_id, servicePrincipalId=self._service_id))

    def submit(self, draft: dict, job_id: str) -> dict:
        with self._lock:
            _require(not self._submitted, "本次会话已尝试提审，请勿重复提交")
            self.read(draft, job_id, None)
            self._preflight(job_id)
            principals = self._api("principals?kind=SERVICE_PRINCIPAL").get("principals", [])
            _require(any(p.get("id") == self._service_id and p.get("kind") == "SERVICE_PRINCIPAL"
                         and p.get("tenantId") == self._tenant and p.get("status") == "ACTIVE"
                         for p in principals), "未找到同租户有效的 ETL 服务身份")
            self._unsubmitted(job_id)
            self._submitted = True
            saved = self._api("approvals", self.review_request(job_id))
            approval_id = saved.get("id", "")
            _require(re.fullmatch(r"apr-[0-9a-f]{12}", approval_id), "请到工作台核对申请编号")
            self._digest = saved.get("payloadSha256", "")
            _require(re.fullmatch(r"[0-9a-f]{64}", self._digest), "审批版本摘要不完整")
            self._approval_id = approval_id
            return self.read(draft, job_id, approval_id)

    def read(self, draft: dict, job_id: str, approval_id: str | None = None) -> dict:
        with self._lock:
            _validate(draft, self.source().get("report"))
            _require(job_id and job_id == self._job_id and draft == self._draft
                     and approval_id == self._approval_id, "请核对当前会话的作业、草稿和审批编号")
            job = self._api("jobs/" + job_id)
            _require(job.get("id") == job_id and job.get("owner") == self._account
                     and job.get("tenantId") == self._tenant and job.get("canEdit") is True
                     and job.get("canRun") is True and job.get("enabled") is False
                     and not job.get("approvedApprovalId") and "lastRunAt" in job and not job["lastRunAt"]
                     and all(job.get(k) == v for k, v in self._draft.items()),
                     "作业内容、权限或运行状态已变化，请到工作台核对")
            result = dict(jobId=job_id, enabled=job["enabled"], ran=bool(job["lastRunAt"]), status="DRAFT")
            if approval_id:
                a = self._api("approvals/" + approval_id)
                payload = a.get("payload", {})
                digest = a.get("payloadSha256", "")
                _require(a.get("id") == approval_id and a.get("tenantId") == self._tenant
                         and a.get("kind") == "ETL_RELEASE" and a.get("requesterAccount") == self._account
                         and payload.get("jobId") == job_id and payload.get("servicePrincipalId") == self._service_id
                         and payload.get("taskCount") == len(job["tasks"])
                         and payload.get("scheduleCron") == job["scheduleCron"]
                         and digest == self._digest and re.fullmatch(r"[0-9a-f]{64}", digest) and a.get("status"),
                         "审批单与当前会话的作业不一致")
                result.update(approvalId=approval_id, digest=digest[:12], status=a["status"])
            return result
