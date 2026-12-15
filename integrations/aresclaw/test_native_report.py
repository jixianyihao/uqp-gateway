"""Native review of saved aggregate queries, with an in-memory Workspace endpoint."""
from copy import deepcopy
import os
import unittest
from unittest.mock import patch

from native_review import Review
from release_check import _sha256
from test_release_check import APPROVAL, JOB, QUERY
from workspace import Workspace, WorkspaceError, _WEEK, _summary


SESSION = "native-report-0123456789"
TOP = """SELECT app, COUNT(DISTINCT device_key) AS active
FROM datalake.terminal_ops.app_weekly
WHERE week_end BETWEEN DATE '2026-12-07' AND DATE '2026-12-13'
GROUP BY app ORDER BY active DESC, app LIMIT 5"""
APR = """SELECT os_build, ROUND(100e0 * COUNT(DISTINCT IF(crashes + anrs > 0, device_key)) / NULLIF(COUNT(DISTINCT device_key), 0), 2) AS affected_pct
FROM datalake.terminal_ops.app_weekly
WHERE week_end BETWEEN DATE '2026-12-07' AND DATE '2026-12-13'
GROUP BY os_build ORDER BY os_build LIMIT 100"""
ACTIVATIONS = """SELECT model, COUNT(DISTINCT device_key) AS activated
FROM datalake.terminal_ops.device_activation
WHERE launch_date = (SELECT MAX(launch_date) FROM datalake.terminal_ops.device_activation WHERE LOWER(model) LIKE 'oppo %')
AND LOWER(model) LIKE 'oppo %' AND dt BETWEEN DATE '2026-12-07' AND DATE '2026-12-13'
GROUP BY model ORDER BY activated DESC, model LIMIT 100"""


def before(change):
    return "\n".join(line for sign, line in change["diff"] if sign != "+")


class NativeReportTests(unittest.TestCase):
    def setUp(self):
        self.query = dict(id=QUERY, owner="dev", tenantId="lab", name="周活跃", cid="10", engine="TRINO",
                          source="workspace", catalog="datalake", schema="terminal_ops", sql=TOP)
        self.writes = []
        self.data = {
            "session": dict(account="dev", tenantId="lab"),
            "queries/" + QUERY: self.query,
            "principals?kind=SERVICE_PRINCIPAL": dict(principals=[
                dict(kind="SERVICE_PRINCIPAL", id="etl", status="ACTIVE", tenantId="lab",
                     oauthClientId="client_private", displayName="维测服务")]),
            "governance/config": dict(requireEtlApproval=True, enforceSoD=True, oaWebhookConfigured=False),
            "etl/repositories": dict(enabled=False),
            "etl/repositories?jobId=" + JOB: dict(enabled=False),
            "jobs": dict(jobs=[]),
            "approvals?scope=mine": dict(approvals=[]),
        }
        api = patch.object(Workspace, "_api", side_effect=self.api)
        api.start()
        self.addCleanup(api.stop)
        self.review = Review(self.workspace())

    def workspace(self):
        return Workspace("https://127.0.0.1:9000", "test", QUERY, "etl", local=True, native_reports=True)

    def api(self, path, body=None):
        if body is None or path == "session":
            return deepcopy(self.data[path])
        self.writes.append(path)
        if path == "jobs":
            job = dict(body, id=JOB, owner="dev", tenantId="lab", timeoutSec=300, projectId=None,
                       canEdit=True, canRun=True, lastRunAt=None)
            self.data["jobs/" + JOB] = deepcopy(job)
            return job
        self.assertEqual(path, "approvals")
        job = self.data["jobs/" + JOB]
        payload = dict(body["payload"], version="uqp.etl.v1", taskCount=len(job["tasks"]),
                       dagId="", scheduleCron=job["scheduleCron"])
        fields = ("scheduleCron", "timezone", "projectId", "timeoutSec", "maxRetries")
        schedule = {key: job[key] for key in fields}
        definition = dict(schedule, id=JOB, tenantId="lab", tasks=job["tasks"])
        resolved = [dict(task, queryId="", schema="") for task in job["tasks"]]
        snapshot = dict(schedule, version="uqp.etl.v1", tenant="lab", jobId=JOB, tasks=resolved,
                        definitionSha256=_sha256(definition, raw_tasks=True), servicePrincipalId="etl",
                        servicePrincipalClientId="client_private", dagId="")
        receipt = dict(body, payload=payload, payloadSha256=_sha256(snapshot), id=APPROVAL,
                       tenantId="lab", requesterAccount="dev", status="PENDING")
        self.data["approvals/" + APPROVAL] = deepcopy(receipt)
        self.data["approvals?scope=mine"]["approvals"].append(receipt)
        return receipt

    def call(self, action, **body):
        return self.review.handle(SESSION, action, body)

    def test_only_the_saved_query_selects_the_metric_and_first_diff(self):
        for sql, metric, period, cron in ((TOP, "top_apps", "周报", "0 8 * * 1"),
                                          (APR, "apr", "周报", "0 8 * * 1"),
                                          (ACTIVATIONS, "activations", "日报", "0 8 * * *")):
            with self.subTest(metric=metric):
                self.query["sql"] = sql
                self.review = Review(self.workspace())
                view = self.call("report")["view"]
                report = view["report"]
                self.assertEqual(set(report), {"metric", "title", "period", "formula"})
                self.assertEqual((report["metric"], report["period"], view["cron"]), (metric, period, cron))
                self.assertEqual(view["name"], report["title"] + period)
                self.assertEqual(set(view["source"]), {"id", "name", "cid", "table"})
                self.assertEqual((view["rev"], view["baseline"]), (1, "来源查询"))
                self.assertEqual(before(view["changes"][0]), sql)
                self.assertFalse(self.review.draft["enabled"])
                self.assertTrue(view["tasks"][0]["readOnly"])
                self.assertNotIn("2026-12-07", view["tasks"][0]["sql"])
        self.assertEqual(self.writes, [])

    def test_partial_edits_keep_schedule_and_diff_against_both_versions(self):
        first = self.call("report", at="07:25", name="应用榜周报", retries=3)["view"]
        second = self.call("report", check=True)["view"]
        self.assertEqual((second["cron"], second["name"], second["retries"]), ("25 7 * * 1", "应用榜周报", 3))
        self.assertEqual((second["rev"], second["baseline"]), (2, "上版草稿"))
        self.assertEqual([row["action"] for row in second["changes"]], ["新增", "不变"])
        self.assertEqual(before(second["changes"][-1]), first["tasks"][-1]["sql"])
        self.assertEqual(before(second["allChanges"][-1]), TOP)
        self.assertEqual(self.call("report", check=True)["view"], second)
        third = self.call("report", check=False)["view"]
        self.assertEqual(third["changes"][0]["action"], "移除")
        self.assertEqual(before(third["changes"][0]), second["tasks"][0]["sql"])
        self.assertEqual(third["draftHash"], first["draftHash"])
        self.assertEqual(self.writes, [])

    def test_no_direct_sql_new_source_or_switch_to_legacy_template(self):
        self.assertRaises(WorkspaceError, self.call, "plan")
        first = self.call("report")
        for field, value in (("metric", "apr"), ("sql", TOP), ("group", "model"), ("source", QUERY),
                             ("check", 1), ("at", "24:00"), ("retries", True), ("retries", 6), ("name", "")):
            with self.subTest(field=field):
                self.assertRaises(WorkspaceError, self.call, "report", **{field: value})
        self.assertRaises(WorkspaceError, self.call, "plan")
        self.assertEqual(self.call("review"), first)
        self.query.update(source="bd-cli", sql=_summary(True, _WEEK))
        self.assertRaises(WorkspaceError, self.call, "plan")
        self.review = Review(self.workspace())
        self.assertRaises(WorkspaceError, self.call, "report")
        legacy = self.call("plan")
        self.assertNotIn("report", legacy["view"])
        self.assertRaises(WorkspaceError, self.call, "report")
        self.assertEqual(self.call("review"), legacy)
        self.assertEqual(self.writes, [])

    def test_ask_only_does_not_allow_report_creation(self):
        with patch.dict(os.environ, UQP_GENIE_SPACE_ID="terminal"):
            ws = Workspace("https://127.0.0.1:9000", "test", "", "", local=True,
                           ask_only=True, native_reports=True)
            with patch.object(ws, "source") as source:
                self.assertRaises(WorkspaceError, Review(ws).handle, SESSION, "report", {})
                source.assert_not_called()
        self.assertEqual(self.writes, [])

    def test_changed_window_invalidates_save_and_submit_even_if_generated_sql_is_identical(self):
        self.call("report")
        for action, writes in (("save", []), ("submit", ["jobs"])):
            ticket = self.call(action)["ticket"]
            with patch.dict(self.query, sql=TOP.replace("2026-12-07", "2026-12-06")):
                self.assertRaises(WorkspaceError, self.call, "commit", ticket=ticket)
            self.assertRaises(WorkspaceError, self.call, "commit", ticket=ticket)
            self.assertEqual(self.writes, writes)
            if action == "save":
                self.call("commit", ticket=self.call("save")["ticket"])

    def test_reopen_and_submit_only_the_confirmed_disabled_report(self):
        first = self.call("report", check=True)["view"]
        ticket = self.call("save")["ticket"]
        self.assertEqual(self.writes, [])
        saved = self.call("commit", ticket=ticket)["view"]
        self.assertEqual((saved["jobId"], saved["enabled"], saved["ran"]), (JOB, False, False))
        self.assertEqual(saved["tasks"], first["tasks"])
        self.review = Review(self.workspace(), job=JOB)
        self.assertRaises(WorkspaceError, self.call, "report", at="10:30")
        submit = self.call("submit")
        self.assertEqual(self.writes, ["jobs"])
        self.assertEqual(before(submit["view"]["changes"][-1]), TOP)
        posted = self.call("commit", ticket=submit["ticket"])["view"]
        self.assertEqual((posted["approvalId"], posted["status"]), (APPROVAL, "PENDING"))
        self.assertEqual(posted["report"], first["report"])
        self.review = Review(self.workspace(), job=JOB, approval=APPROVAL)
        self.assertEqual(self.call("review")["view"], posted)
        self.assertRaises(WorkspaceError, self.call, "submit")
        self.assertEqual(self.writes, ["jobs", "approvals"])
