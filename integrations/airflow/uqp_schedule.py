"""Reference adapter for trusted Airflow parent DAG callbacks and scheduled-run event bridges."""
from __future__ import annotations

from collections.abc import Callable, Mapping
from dataclasses import dataclass, field
from urllib.parse import urlsplit

from uqp_quality import QualityRejected, _digest, _matches, _post, _require, _run_id, _text


@dataclass(frozen=True)
class ScheduledRunNotifier:
    """Instantiate from a trusted release and worker configuration, never from a DagRun's conf."""

    workspace_url: str
    tenant: str
    service_principal_client_id: str
    job_id: str
    approval_id: str
    payload_sha256: str
    read_secret: Callable[[], str] = field(repr=False)

    def __call__(self, context: Mapping) -> str:
        run = context["dag_run"]
        if (getattr(run.run_type, "value", run.run_type) not in ("scheduled", "asset_triggered")
                or context.get("run_id", run.run_id) != run.run_id):
            raise QualityRejected("只接受父 DAG 的真实周期或资产触发运行")
        return self.notify(dag_id=run.dag_id, source_run_id=run.run_id)

    def notify(self, *, dag_id: str, source_run_id: str) -> str:
        """Start and terminal notifications always send the same six fields. Workspace verifies state."""
        try:
            endpoint = urlsplit(self.workspace_url)
            _require(endpoint.scheme == "https" and endpoint.hostname and "@" not in endpoint.netloc
                     and endpoint.path in ("", "/") and not endpoint.query and not endpoint.fragment
                     and _text(self.tenant, 32) and _text(self.service_principal_client_id, 128)
                     and _text(self.job_id, 40) and _text(self.approval_id, 64)
                     and _matches(self.payload_sha256, r"[a-f0-9]{64}")
                     and dag_id == "uqp_" + _digest(self.tenant + "/" + self.job_id)[:32]
                     and _matches(source_run_id, r"(?:scheduled|asset_triggered)__[A-Za-z0-9_.~:+-]{1,239}"))
            expected = _run_id(self.tenant, self.job_id, source_run_id)
            token = self.read_secret()
            _require(_matches(token, r"[A-Za-z0-9_-]{32,256}"))
            response = _post(endpoint, token, "scheduled", dict(
                tenant=self.tenant, jobId=self.job_id, approvalId=self.approval_id,
                payloadSha256=self.payload_sha256, servicePrincipalClientId=self.service_principal_client_id,
                sourceRunId=source_run_id))
            _require(response == {"runId": expected})
            return expected
        except QualityRejected:
            raise QualityRejected("无法核实周期作业的发布身份或登记回执") from None
        except Exception:
            raise RuntimeError("未收到周期运行登记确认，请核对原运行") from None
