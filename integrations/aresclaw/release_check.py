"""Read-only verification of a local Workspace ETL receipt for the daily template."""
from __future__ import annotations

import hashlib
import json
import re

from workspace import Workspace, WorkspaceError, _require, _validate


def _sha256(value: dict, *, raw_tasks: bool = False) -> str:
    # ApprovalStore orders Java Maps, not Jackson JsonNode fields. EngineeringStore
    # returns raw tasks as a nested ArrayNode, so their field order must survive.
    # JobTaskPreflight builds resolved task Maps, whose keys are sorted as usual.
    data = dict(sorted(value.items())) if raw_tasks else value
    raw = json.dumps(data, sort_keys=not raw_tasks, ensure_ascii=False, separators=(",", ":"), allow_nan=False)
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()


def _principal(ws: Workspace) -> tuple[str, str]:
    principals = ws._api("principals?kind=SERVICE_PRINCIPAL")["principals"]
    matches = [p for p in principals if p.get("id") == ws._service_id]
    _require(len(matches) == 1 and matches[0].get("kind") == "SERVICE_PRINCIPAL"
             and matches[0].get("tenantId") == ws._tenant and matches[0].get("status") == "ACTIVE",
             "未找到同租户唯一有效的 ETL 服务身份")
    client = matches[0].get("oauthClientId")
    _require(isinstance(client, str) and client.strip(), "无法核对 ETL 服务身份")
    label = (matches[0].get("displayName") or "").strip()
    if (not label or len(label) > 120 or not label.isprintable()
            or client.casefold() in label.casefold()):
        label = "本租户 ETL 服务主体"
    return client, label


def verify_release(ws: Workspace, job_id: str, approval_id: str) -> dict:
    """Recompute the full release hash before displaying any SQL from the current job.

    Only an attached receipt is accepted. Title, reason and status are live approval
    metadata, outside the signed-off plan. No request is made to execute or approve it.
    """
    with ws._lock:
        try:
            _require(re.fullmatch(r"https://127\.0\.0\.1:[0-9]{1,5}", ws._base)
                     and ws._submitted and job_id == ws._job_id and approval_id == ws._approval_id
                     and re.fullmatch(r"job-[0-9a-f]{12}", job_id)
                     and re.fullmatch(r"apr-[0-9a-f]{12}", approval_id)
                     and re.fullmatch(r"[0-9a-f]{64}", ws._digest),
                     "请先接续本机开发环境的作业与审批单")
            report = ws.source().get("report")
            _validate(ws._draft, report)
            ws._preflight(job_id)
            job = ws._api("jobs/" + job_id)
            approval = ws._api("approvals/" + approval_id)
            _require(job["id"] == job_id and job["tenantId"] == ws._tenant and job["owner"] == ws._account
                     and job["canEdit"] is True and job["canRun"] is True and job["enabled"] is False
                     and not job["lastRunAt"] and not job.get("lastRunStatus")
                     and not job.get("approvedApprovalId") and not job.get("approvedPayloadSha256")
                     and job["tags"] == ["终端维测", "AresClaw"]
                     and all(job[k] == v for k, v in ws._draft.items())
                     and type(job["timeoutSec"]) is int and 10 <= job["timeoutSec"] <= 3600,
                     "作业定义、归属、权限或运行状态已变化")
            _validate({k: job[k] for k in ws._draft}, report)
            payload = approval["payload"]
            _require(approval["id"] == approval_id and approval["tenantId"] == ws._tenant
                     and approval["kind"] == "ETL_RELEASE" and approval["requesterAccount"] == ws._account
                     and approval["status"] in {"PENDING", "APPROVED", "REJECTED", "WITHDRAWN", "EXPIRED"}
                     and not approval.get("executedAt") and not approval.get("externalOaId")
                     and all(isinstance(approval[k], str) for k in ("title", "reason"))
                     and set(payload) == {"version", "jobId", "scheduleCron", "servicePrincipalId",
                                          "dagId", "taskCount"}
                     and payload["version"] == "uqp.etl.v1" and isinstance(payload["dagId"], str)
                     and payload["jobId"] == job_id and payload["servicePrincipalId"] == ws._service_id
                     and payload["scheduleCron"] == job["scheduleCron"]
                     and type(payload["taskCount"]) is int and payload["taskCount"] == len(job["tasks"])
                     and approval["payloadSha256"] == ws._digest,
                     "审批单不是本人当前作业的本地未执行申请，或审批版本已变化")
            client, label = _principal(ws)
            # EtlRelease.definitionHash covers raw tasks. Its outer snapshot uses
            # JobTaskPreflight's resolved nodes, including the two empty defaults.
            fields = ("tenantId", "id", "projectId", "scheduleCron", "timezone", "timeoutSec", "maxRetries", "tasks")
            definition = _sha256({k: job[k] for k in fields}, raw_tasks=True)
            tasks = [dict(t, queryId="", schema="", sql=t["sql"].strip()) for t in job["tasks"]]
            digest = _sha256(dict(version=payload["version"], tenant=job["tenantId"], jobId=job_id,
                                  projectId=job["projectId"], scheduleCron=job["scheduleCron"],
                                  timezone=job["timezone"], timeoutSec=job["timeoutSec"],
                                  maxRetries=job["maxRetries"], definitionSha256=definition,
                                  servicePrincipalId=ws._service_id, servicePrincipalClientId=client,
                                  dagId=payload["dagId"], tasks=tasks))
            _require(digest == ws._digest, "当前作业、服务身份或 SQL 与审批快照不符，已停止展示")
            return dict(jobId=job_id, approvalId=approval_id, sha256=digest, definitionSha256=definition,
                        status=approval["status"], title=approval["title"], reason=approval["reason"],
                        submitter=approval["requesterAccount"], principal=label, cron=job["scheduleCron"],
                        timezone=job["timezone"], retries=job["maxRetries"], timeoutSec=job["timeoutSec"],
                        tasks=tasks)
        except (KeyError, TypeError, ValueError, AttributeError):
            raise WorkspaceError("Workspace 未返回完整的本地审批核对信息") from None
