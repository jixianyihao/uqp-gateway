"""Exercise native review against an in-memory Workspace API and the loopback bridge."""
from copy import deepcopy
from http.client import HTTPConnection
import json
import unittest
from unittest.mock import patch
from urllib.parse import urlsplit

from native_app import bridge
from native_review import Review
from test_release_check import APPROVAL, JOB, QUERY, SNAPSHOT
from workspace import Workspace, WorkspaceError, _WEEK, _summary


SESSION = "native-0123456789abcdef"
OTHER = "native-fedcba9876543210"
# The two-node job in test_release_check has a known Workspace approval hash.
OPTIONS = dict(group="version", check=True, at="08:15", retries=2)


class NativeReviewTests(unittest.TestCase):
    def setUp(self):
        self.writes = []
        self.principal = dict(id="etl", kind="SERVICE_PRINCIPAL", tenantId="lab", status="ACTIVE",
                              oauthClientId="client_private", displayName="维测服务")
        self.responses = {
            "session": dict(account="dev", tenantId="lab"),
            "queries/" + QUERY: dict(id=QUERY, tenantId="lab", owner="dev", name="折叠屏周报",
                                     source="bd-cli", cid="10", catalog="datalake", engine="TRINO",
                                     sql=_summary(True, _WEEK)),
            "principals?kind=SERVICE_PRINCIPAL": dict(principals=[self.principal]),
            "governance/config": dict(requireEtlApproval=True, enforceSoD=True, oaWebhookConfigured=False),
            "etl/repositories": dict(enabled=False),
            "etl/repositories?jobId=" + JOB: dict(enabled=False),
            "jobs": dict(jobs=[]),
            "approvals?scope=mine": dict(approvals=[]),
        }
        api = patch.object(Workspace, "_api", side_effect=self.api)
        api.start()
        self.addCleanup(api.stop)
        self.ws = Workspace("https://127.0.0.1:9000", "test", QUERY, "etl", local=True)
        self.review = Review(self.ws)

    def api(self, path, body=None):
        if body is None or path == "session":
            return deepcopy(self.responses[path])
        self.writes.append(path)
        if path == "jobs":
            job = dict(body, id=JOB, tenantId="lab", owner="dev", canEdit=True, canRun=True,
                       lastRunAt=None, timeoutSec=300, projectId=None)
            self.responses["jobs/" + JOB] = deepcopy(job)
            return job
        if path == "approvals":
            job = self.responses["jobs/" + JOB]
            payload = dict(body["payload"], version="uqp.etl.v1", dagId="", taskCount=len(job["tasks"]),
                           scheduleCron=job["scheduleCron"])
            receipt = dict(body, id=APPROVAL, tenantId="lab", requesterAccount="dev", status="PENDING",
                           payload=payload, payloadSha256=SNAPSHOT)
            self.responses["approvals/" + APPROVAL] = deepcopy(receipt)
            self.responses["approvals?scope=mine"]["approvals"].append(receipt)
            return receipt
        self.fail(f"Unexpected write to {path}")

    def call(self, action, **body):
        return self.review.handle(SESSION, action, body)

    def test_session_cannot_read_edit_or_spend_another_sessions_ticket(self):
        self.call("plan", **OPTIONS)
        ticket = self.call("save")["ticket"]
        for action, body in (("review", {}), ("plan", {"at": "09:00"}), ("commit", {"ticket": ticket})):
            with self.subTest(action=action), self.assertRaises(WorkspaceError):
                self.review.handle(OTHER, action, body)
        self.assertEqual(self.writes, [])
        self.assertEqual(self.call("commit", ticket=ticket)["view"]["jobId"], JOB)
        self.assertEqual(self.writes, ["jobs"])

    def test_diff_tracks_the_source_then_each_distinct_revision(self):
        first = self.call("plan")["view"]
        self.assertEqual((first["rev"], first["baseline"]), (1, "来源周报"))
        self.assertIn(["-", "WHERE " + _WEEK], first["changes"][0]["diff"])
        self.assertIn(["+", "WHERE dt = current_date - INTERVAL '1' DAY"], first["changes"][0]["diff"])
        second = self.call("plan", **OPTIONS)["view"]
        self.assertEqual((second["rev"], second["baseline"]), (2, "上版草稿"))
        self.assertNotEqual(first["draftHash"], second["draftHash"])
        self.assertEqual(second["before"], dict(name=first["name"], scheduleCron="0 8 * * *", maxRetries=0))
        self.assertEqual((second["cron"], second["retries"]), ("15 8 * * *", 2))
        check, summary = second["changes"]
        self.assertEqual((check["action"], summary["action"]), ("新增", "修改"))
        check_sql = second["tasks"][0]["sql"].splitlines()
        self.assertEqual(check["diff"], [["+", line] for line in check_sql])
        self.assertIn(["-", "GROUP BY model"], summary["diff"])
        self.assertIn(["+", "GROUP BY model, os_build"], summary["diff"])
        self.assertEqual(self.call("plan", **OPTIONS)["view"], second)
        third = self.call("plan", check=False)["view"]
        self.assertEqual((third["rev"], len(third["tasks"])), (3, 1))
        removed, unchanged = third["changes"]
        self.assertEqual((removed["action"], unchanged["action"]), ("移除", "不变"))
        self.assertEqual(removed["diff"], [["-", line] for line in check_sql])
        self.assertEqual(self.writes, [])

    def test_return_to_discussion_retires_the_save_ticket(self):
        self.call("plan", **OPTIONS)
        proposal = self.call("save")
        self.assertEqual(self.call("review")["view"], proposal["view"])
        with self.assertRaises(WorkspaceError):
            self.call("commit", ticket=proposal["ticket"])
        self.assertEqual(self.writes, [])

    def test_save_and_submit_require_distinct_single_use_confirmations(self):
        self.call("plan", **OPTIONS)
        self.assertRaises(WorkspaceError, self.call, "submit")
        save = self.call("save")
        self.assertEqual(self.writes, [])
        self.assertNotIn("ticket", save["view"])
        saved = self.call("commit", ticket=save["ticket"])["view"]
        self.assertEqual((saved["status"], saved["enabled"], saved["ran"]), ("DRAFT", False, False))
        self.assertRaises(WorkspaceError, self.call, "commit", ticket=save["ticket"])
        submit = self.call("submit")
        self.assertNotEqual(save["ticket"], submit["ticket"])
        self.assertEqual(submit["view"], saved)
        self.assertEqual(self.writes, ["jobs"])
        posted = self.call("commit", ticket=submit["ticket"])["view"]
        self.assertEqual((posted["approvalId"], posted["status"], posted["sha256"]), (APPROVAL, "PENDING", SNAPSHOT))
        self.assertEqual((posted["reason"], posted["title"]), (saved["reason"], saved["title"]))
        self.assertNotIn("client_private", json.dumps(posted))
        self.assertRaises(WorkspaceError, self.call, "commit", ticket=submit["ticket"])
        self.assertRaises(WorkspaceError, self.call, "submit")
        self.assertEqual(self.call("review"), {"view": posted})
        self.assertEqual(self.writes, ["jobs", "approvals"])

    def test_edits_and_workspace_changes_invalidate_confirmation(self):
        self.call("plan")
        stale = self.call("save")["ticket"]
        self.call("plan", **OPTIONS)
        self.assertRaises(WorkspaceError, self.call, "commit", ticket=stale)
        self.assertEqual(self.writes, [])
        self.call("commit", ticket=self.call("save")["ticket"])
        ticket = self.call("submit")["ticket"]
        with patch.dict(self.principal, displayName="其他服务"):
            self.assertRaises(WorkspaceError, self.call, "commit", ticket=ticket)
        self.assertRaises(WorkspaceError, self.call, "commit", ticket=ticket)
        self.assertEqual(self.writes, ["jobs"])

    def test_submission_is_bound_to_client_project_and_timeout(self):
        self.call("plan", **OPTIONS)
        self.call("commit", ticket=self.call("save")["ticket"])
        job = self.responses["jobs/" + JOB]
        for target, change in ((self.principal, dict(oauthClientId="rotated")),
                               (job, dict(projectId="different")), (job, dict(timeoutSec=301))):
            with self.subTest(change=change):
                pending = self.call("submit")
                self.assertNotIn("client_private", json.dumps(pending))
                self.assertEqual((pending["view"]["projectId"], pending["view"]["timeoutSec"]), (None, 300))
                with patch.dict(target, change):
                    self.assertRaises(WorkspaceError, self.call, "commit", ticket=pending["ticket"])
                self.assertEqual(self.writes, ["jobs"])
                self.assertRaises(WorkspaceError, self.call, "commit", ticket=pending["ticket"])

    def test_ticket_cannot_authorize_modified_payload_or_be_used_after_another_review(self):
        self.call("plan", **OPTIONS)
        for extra in ({"ticket": "invalid"}, {"jobId": JOB}):
            with self.subTest(extra=extra):
                ticket = self.call("save")["ticket"]
                self.assertRaises(WorkspaceError, self.call, "commit", **({"ticket": ticket} | extra))
                self.assertRaises(WorkspaceError, self.call, "commit", ticket=ticket)
        ticket = self.call("save")["ticket"]
        self.call("review")
        self.assertRaises(WorkspaceError, self.call, "commit", ticket=ticket)
        self.assertEqual(self.writes, [])

    def test_uncertain_approval_write_blocks_retry_even_with_fresh_confirmation(self):
        self.call("plan", **OPTIONS)
        self.call("commit", ticket=self.call("save")["ticket"])
        ticket = self.call("submit")["ticket"]

        def lost_reply(path, body=None):
            result = self.api(path, body)
            if path == "approvals" and body is not None:
                raise WorkspaceError("提交后连接中断")
            return result

        with patch.object(self.ws, "_api", side_effect=lost_reply):
            self.assertRaisesRegex(WorkspaceError, "连接中断", self.call, "commit", ticket=ticket)
        self.assertRaises(WorkspaceError, self.call, "commit", ticket=ticket)
        self.assertRaisesRegex(WorkspaceError, "状态不确定", self.call, "submit")
        self.assertEqual(self.writes, ["jobs", "approvals"])

    def test_bridge_rejects_browser_or_missing_credentials_before_binding_session(self):
        with bridge(self.review) as env:
            url = urlsplit(env["UQP_NATIVE_URL"])
            auth = {"Authorization": "Bearer " + env["UQP_NATIVE_KEY"]}

            def post(sid, headers):
                payload = json.dumps(dict(session=sid, action="plan", body={}))
                conn = HTTPConnection(url.hostname, url.port, timeout=5)
                try:
                    conn.request("POST", url.path, payload, {"Content-Type": "application/json", **headers})
                    response = conn.getresponse()
                    return response.status, response.read()
                finally:
                    conn.close()

            for headers in ({}, {"Authorization": "Bearer invalid"}, dict(auth, Origin="https://other.invalid"),
                            dict(auth, Origin="null"), dict(auth, Host="other.invalid")):
                self.assertEqual(post(OTHER, headers)[0], 403)
            status, payload = post(SESSION, auth)
            self.assertEqual(status, 200)
            self.assertEqual(json.loads(payload)["view"]["status"], "PREVIEW")
            self.assertEqual(set(json.loads(post(OTHER, auth)[1])), {"error"})
        self.assertEqual(self.writes, [])


if __name__ == "__main__":
    unittest.main()
