"""Offline contract tests. No model, cluster, credentials or network required."""
import copy
import unittest
from pathlib import Path
from unittest.mock import patch

from workspace import TABLE, Workspace, WorkspaceError, daily_tasks


def documented_sql(number):
    sql = (Path(__file__).resolve().parents[2] / "docs/product-demo/iceberg/analysis.sql").read_text("utf8")
    return sql.split(f"-- {number}. ", 1)[1].split("\n", 1)[1].split(";", 1)[0]


class WorkspaceTests(unittest.TestCase):
    def setUp(self):
        self.query = dict(id="qry-aaaaaaaaaaaa", owner="developer", tenantId="lab", source="bd-cli",
                          name="折叠屏周报", cid="10", catalog="datalake", engine="TRINO", sql=documented_sql(2))
        self.principal = dict(id="etl", kind="SERVICE_PRINCIPAL", status="ACTIVE", tenantId="lab")
        self.draft = dict(name="指纹日报", description="测试", scheduleCron="15 8 * * *", maxRetries=2,
                          timezone="Asia/Shanghai", tags=["维测"], enabled=False, tasks=daily_tasks(True, True))
        self.cfg = dict(requireEtlApproval=True, enforceSoD=True, oaWebhookConfigured=False)
        self.repo = dict(enabled=False)
        self.jobs = []
        self.writes = []
        self.job = None
        self.approval = None
        self.patch = patch.object(Workspace, "_api", side_effect=self.api)
        self.patch.start()
        self.addCleanup(self.patch.stop)
        self.ws = Workspace("https://127.0.0.1:9000", "test", self.query["id"], "etl", local=True)

    def api(self, path, body=None):
        if path == "session":
            return dict(account="developer", tenantId="lab")
        if body is not None:
            self.writes.append(path)
            if path == "jobs":
                self.job = dict(copy.deepcopy(body), id="job-111111111111", tenantId="lab", owner="developer",
                                lastRunAt=None, canEdit=True, canRun=True)
                return self.job
            if path == "approvals":
                payload = dict(body["payload"], taskCount=len(self.job["tasks"]), scheduleCron=self.job["scheduleCron"])
                self.approval = dict(id="apr-222222222222", kind=body["kind"], requesterAccount="developer",
                                     payload=payload, payloadSha256="a" * 64, tenantId="lab", status="PENDING")
                return self.approval
            self.fail("Unexpected mutation")
        return {
            "queries/" + self.query["id"]: self.query,
            "approvals?scope=mine": {"approvals": [self.approval] if self.approval else []},
            "governance/config": self.cfg,
            "etl/repositories": self.repo,
            "etl/repositories?jobId=job-111111111111": self.repo,
            "jobs": {"jobs": self.jobs},
            "jobs/job-111111111111": self.job,
            "principals?kind=SERVICE_PRINCIPAL": {"principals": [self.principal]},
            "approvals/apr-222222222222": self.approval,
        }[path]

    def test_reopen_existing_draft_checks_owner_and_never_submits_twice(self):
        self.draft['tags'] = ['终端维测', 'AresClaw']
        job = self.ws.save(self.draft)['jobId']

        def another():
            return Workspace("https://127.0.0.1:9000", "test", self.query["id"], "etl", local=True)

        self.job['owner'] = 'other'
        self.assertRaises(WorkspaceError, another().reopen, job)
        self.job['owner'] = 'developer'
        reopened = another()
        draft, receipt = reopened.reopen(job)
        self.assertEqual(draft, self.draft)
        self.assertEqual(receipt['jobId'], job)
        self.assertEqual(self.writes, ['jobs'])
        reopened.submit(draft, job)
        self.assertRaises(WorkspaceError, another().reopen, job)
        attached = another()
        _, receipt = attached.reopen(job, self.approval['id'])
        self.assertEqual(receipt['status'], 'PENDING')
        self.assertRaises(WorkspaceError, attached.submit, draft, job)
        self.assertRaises(WorkspaceError, self.ws.submit, draft, job)
        # The mismatch case deliberately detaches the test approval from its job.
        self.approval['payload']['jobId'] = 'job-333333333333'
        self.assertRaises(WorkspaceError, another().reopen, job, self.approval['id'])
        self.assertEqual(self.writes, ['jobs', 'approvals'])

    def test_sql_matches_documentation_and_changes_with_options(self):
        self.assertEqual(self.ws.source()["table"], TABLE)
        for i, t in enumerate(daily_tasks(True, True), 5):
            self.assertEqual(t["sql"].split(), documented_sql(i).split())
        simple = daily_tasks(False, False)
        self.assertEqual(len(simple), 1)
        self.assertNotIn("os_build", simple[0]["sql"])

    def test_separate_actions_and_real_readback(self):
        j = self.ws.save(self.draft)
        self.assertEqual(self.writes, ["jobs"])
        self.assertEqual(j["status"], "DRAFT")
        self.assertFalse(j["enabled"] or j["ran"])
        a = self.ws.submit(self.draft, j["jobId"])
        self.assertEqual(a["status"], "PENDING")
        self.assertEqual(a["digest"], "a" * 12)
        self.approval['payloadSha256'] = 'a' * 63 + 'f'
        self.assertRaises(WorkspaceError, self.ws.read, self.draft, j["jobId"], a["approvalId"])
        self.approval['payloadSha256'] = 'a' * 64
        self.approval["status"] = "REJECTED"
        self.assertEqual(self.ws.read(self.draft, j["jobId"], a["approvalId"])["status"], "REJECTED")
        self.approval["payload"]["jobId"] = "job-999999999999"
        self.assertRaises(WorkspaceError, self.ws.read, self.draft, j["jobId"], a["approvalId"])
        self.assertRaises(WorkspaceError, self.ws.submit, self.draft, j["jobId"])
        self.assertRaises(WorkspaceError, self.ws.save, self.draft)
        self.assertEqual(self.writes, ["jobs", "approvals"])

    def test_must_not_save_an_unsafe_or_duplicate_draft(self):
        for obj, change in (
            (self.query, dict(owner="other")), (self.query, dict(tenantId="other")),
            (self.query, dict(sql="SELECT 1")), (self.query, dict(source="workspace")),
            (self.repo, dict(enabled=True)), (self.cfg, dict(enforceSoD=False)),
            (self.cfg, dict(oaWebhookConfigured=True)), (self.draft, dict(enabled=True)),
            (self.draft["tasks"][0], dict(readOnly=False)), (self.draft["tasks"][0], dict(sql="SELECT 1")),
        ):
            with self.subTest(change=change), patch.dict(obj, change):
                self.assertRaises(WorkspaceError, self.ws.save, self.draft)
        self.jobs.append(dict(name=self.draft["name"]))
        self.assertRaises(WorkspaceError, self.ws.save, self.draft)
        self.assertEqual(self.writes, [])

    def test_native_reports_bind_personal_source_schedule_and_review_after_restart(self):
        from metric_report import draft
        self.query.update(source="workspace", name="终端应用使用情况",
                          sql="SELECT app, COUNT(DISTINCT device_key) AS active FROM datalake.terminal_ops.app_weekly "
                              "WHERE week_end BETWEEN DATE '2026-12-07' AND DATE '2026-12-13' "
                              "GROUP BY app ORDER BY active DESC, app LIMIT 5")
        def fresh():
            return Workspace("https://127.0.0.1:9000", "test", self.query["id"], "etl", local=True, native_reports=True)
        self.assertRaises(WorkspaceError, self.ws.source)
        ws = fresh()
        report = ws.source()["report"]
        weekly = draft(report, {"check": True})
        for target, change in ((weekly, dict(scheduleCron="0 8 * * *")), (weekly["tasks"][0], dict(sql="SELECT 1")),
                               (self.query, dict(owner="different")), (self.query, dict(catalog="another")),
                               (self.query, dict(sql=self.query["sql"].replace("12-07", "12-06")))):
            with self.subTest(change=change), patch.dict(target, change):
                self.assertRaises(WorkspaceError, ws.save, weekly)
        self.assertEqual(self.writes, [])
        job = ws.save(weekly)["jobId"]
        with patch.dict(self.query, sql=self.query["sql"].replace("12-07", "12-06")):
            self.assertRaises(WorkspaceError, fresh().reopen, job)
            self.assertRaises(WorkspaceError, ws.submit, weekly, job)
        resumed = fresh()
        self.assertEqual(resumed.reopen(job)[0], weekly)
        self.assertEqual(resumed.submit(weekly, job)["status"], "PENDING")
        self.assertEqual(self.writes, ["jobs", "approvals"])

    def test_no_cross_tenant_or_changed_job_review(self):
        job_id = self.ws.save(self.draft)["jobId"]
        self.assertRaises(WorkspaceError, self.ws.submit, self.draft, "job-000000000000")
        for obj, change in (
            (self.principal, dict(tenantId="other")), (self.principal, dict(status="INACTIVE")),
            (self.job, dict(lastRunAt="today")), (self.job, dict(canEdit=False)),
            (self.job, dict(tasks=daily_tasks(False, False))), (self.job, dict(scheduleCron="0 8 * * *")),
            (self.job, dict(owner="other")), (self.repo, dict(enabled=True)),
        ):
            with self.subTest(change=change), patch.dict(obj, change):
                self.assertRaises(WorkspaceError, self.ws.submit, self.draft, job_id)
        self.assertEqual(self.writes, ["jobs"])

    def test_local_tls_exception_never_applies_to_other_hosts(self):
        for base in ("http://127.0.0.1:443", "https://localhost:443", "https://127.0.0.1:443/other"):
            self.assertRaises(WorkspaceError, Workspace, base, "test", self.query["id"], "etl", local=True)


if __name__ == "__main__":
    unittest.main()
