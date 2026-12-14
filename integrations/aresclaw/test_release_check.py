"""Offline Workspace readbacks, including changes that keep the same task count."""
import copy
import json
import unittest
from unittest.mock import patch

from release_check import verify_release
from workspace import Workspace, WorkspaceError, _WEEK, _summary, daily_tasks


JOB = "job-111111111111"
APPROVAL = "apr-222222222222"
QUERY = "qry-aaaaaaaaaaaa"
# Fixed vectors for raw Job tasks and the resolved uqp.etl.v1 plan below.
DEFINITION = "b221210b7d38328b1b5841e51abc2eb039f53dea3594b9f343bdeb17af89da9b"
SNAPSHOT = "5a462333026fd6594149180c1da85c4779c341e7565862905d057277343b545a"


class ReleaseTests(unittest.TestCase):
    def setUp(self):
        self.job = dict(id=JOB, tenantId="lab", owner="dev", name="指纹日报", description="维测",
                        tags=["终端维测", "AresClaw"], tasks=daily_tasks(True, True), projectId=None,
                        scheduleCron="15 8 * * *", timezone="Asia/Shanghai", maxRetries=2, timeoutSec=300,
                        canEdit=True, canRun=True, enabled=False, lastRunAt=None, approvedApprovalId=None)
        self.payload = dict(version="uqp.etl.v1", jobId=JOB, servicePrincipalId="etl", dagId="",
                            scheduleCron=self.job["scheduleCron"], taskCount=2)
        self.approval = dict(id=APPROVAL, tenantId="lab", requesterAccount="dev", kind="ETL_RELEASE",
                             payload=self.payload, payloadSha256=SNAPSHOT, status="PENDING",
                             title="终端维测 · 指纹日报", reason="人工核对", targetSummary="SP: client_private")
        self.principal = dict(id="etl", kind="SERVICE_PRINCIPAL", status="ACTIVE", tenantId="lab",
                              oauthClientId="client_private", displayName="维测服务")
        self.cfg = dict(oaWebhookConfigured=False, enforceSoD=True, requireEtlApproval=True)
        self.repo = dict(enabled=False)
        self.query = dict(id=QUERY, tenantId="lab", owner="dev", name="折叠屏周报", source="bd-cli",
                          cid="10", engine="TRINO", catalog="datalake", sql=_summary(True, _WEEK))
        self.responses = {"session": dict(account="dev", tenantId="lab"), "queries/" + QUERY: self.query,
                          "governance/config": self.cfg, "etl/repositories?jobId=" + JOB: self.repo,
                          "jobs/" + JOB: self.job, "approvals/" + APPROVAL: self.approval,
                          "principals?kind=SERVICE_PRINCIPAL": {"principals": [self.principal]}}
        api = patch.object(Workspace, "_api", side_effect=self.api)
        api.start()
        self.addCleanup(api.stop)
        self.ws = self.attach()

    def api(self, path, data=None):
        if path != "session":
            self.assertIsNone(data, "Only GET requests are allowed after login")
        return copy.deepcopy(self.responses[path])

    def attach(self):
        ws = Workspace("https://127.0.0.1:9000", "test", QUERY, "etl", local=True)
        ws.reopen(JOB, APPROVAL)
        return ws

    def test_verified_complete_snapshot_and_fresh_metadata(self):
        original = copy.deepcopy(self.responses)
        actual = verify_release(self.ws, JOB, APPROVAL)
        self.assertEqual(actual, dict(jobId=JOB, approvalId=APPROVAL, sha256=SNAPSHOT,
                                     definitionSha256=DEFINITION, status="PENDING", title="终端维测 · 指纹日报",
                                     reason="人工核对", submitter="dev", principal="维测服务", cron="15 8 * * *",
                                     timezone="Asia/Shanghai", retries=2, timeoutSec=300,
                                     tasks=[dict(t, queryId="", schema="") for t in self.job["tasks"]]))
        self.assertEqual(self.responses, original)
        self.approval.update(status="APPROVED")
        self.principal.update(displayName="ETL (client_private)")
        fresh = verify_release(self.ws, JOB, APPROVAL)
        self.assertEqual(fresh["status"], "APPROVED")
        self.assertNotIn("client_private", json.dumps(fresh))

    def test_single_task_without_quality_check(self):
        self.job.update(tasks=daily_tasks(False, False))
        self.payload.update(taskCount=1)
        self.approval.update(payloadSha256="e59dfd409ab94954c0cd768bcb6bb49011b5f5169639a75306ddc3ed146d4dce")
        result = verify_release(self.attach(), JOB, APPROVAL)
        self.assertEqual(len(result["tasks"]), 1)

    def test_jackson_preserves_raw_node_fields_but_sorts_resolved_maps(self):
        # Same SQL and Python dictionary equality, different ArrayNode field order.
        self.job.update(tasks=[dict(sorted(t.items())) for t in self.job["tasks"]])
        self.assertRaisesRegex(WorkspaceError, "与审批快照不符", verify_release, self.ws, JOB, APPROVAL)
        self.approval.update(payloadSha256="b7a6778009ea285b8411cca373daa0cd1ec2d39a16ef75aab6ff158cfcad873d")
        result = verify_release(self.attach(), JOB, APPROVAL)
        self.assertEqual(result["definitionSha256"], "547a1130c4648388930f2cb68858344f9c11c139bcdbc6794b45030bdb4f906f")

    def test_reopen_cannot_hide_changes_to_the_approved_plan(self):
        for obj, change in (
            (self.job, dict(tasks=daily_tasks(False, True))), (self.job, dict(projectId="new")),
            (self.job, dict(timeoutSec=301)), (self.job, dict(maxRetries=1)),
            (self.payload, dict(dagId="new")), (self.principal, dict(oauthClientId="rotated")),
            (self.approval, dict(payloadSha256=SNAPSHOT[:-1] + "0")),
        ):
            with self.subTest(change=change), patch.dict(obj, change):
                # The receipt and draft just read still agree on their IDs and count.
                ws = self.attach()
                self.assertRaisesRegex(WorkspaceError, "与审批快照不符", verify_release, ws, JOB, APPROVAL)

    def test_unsupported_or_changed_scope_fails_closed(self):
        self.assertRaises(WorkspaceError, verify_release, self.ws, "job-333333333333", APPROVAL)
        self.assertRaises(WorkspaceError, verify_release, self.ws, JOB, "apr-333333333333")
        for obj, change in (
            (self.job, dict(enabled=True)), (self.job, dict(lastRunAt="today")), (self.job, dict(canEdit=False)),
            (self.job, dict(owner="other")), (self.job, dict(tenantId="other")), (self.job, dict(canRun=False)),
            (self.job, dict(approvedApprovalId=APPROVAL)), (self.job["tasks"][0], dict(readOnly=1)),
            (self.job["tasks"][0], dict(queryId="external")), (self.job["tasks"][0], dict(sql="SELECT 1")),
            (self.approval, dict(requesterAccount="other")), (self.approval, dict(tenantId="other")),
            (self.approval, dict(status="EXECUTED")), (self.approval, dict(payload=None)),
            (self.approval, dict(externalOaId="external")), (self.payload, dict(repositoryId="git")),
            (self.payload, dict(version="uqp.etl.v2")), (self.payload, dict(taskCount=3)),
            (self.payload, dict(servicePrincipalId="other")), (self.principal, dict(tenantId="other")),
            (self.principal, dict(status="INACTIVE")), (self.principal, dict(kind="USER")),
            (self.cfg, dict(enforceSoD=False)), (self.repo, dict(enabled=True)), (self.query, dict(owner="other")),
        ):
            with self.subTest(change=change), patch.dict(obj, change):
                self.assertRaises(WorkspaceError, verify_release, self.ws, JOB, APPROVAL)


if __name__ == "__main__":
    unittest.main()
