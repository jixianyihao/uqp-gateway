"""Exercise the native user's one-shot save flow through an in-memory Workspace transport."""
from copy import deepcopy
from io import BytesIO
import json
import os
from types import SimpleNamespace
import unittest
from unittest.mock import patch
from urllib.error import HTTPError

from native_app import bridge, open_review
from test_native_ask import ASK, CONTEXT, RESULT, SID, SPACE, SQL
from workspace import Workspace, WorkspaceError


BASE = "https://127.0.0.1:9000"
SAVE = f"genie/spaces/{SPACE}/queries"
DIGEST = "ac" * 32


class NativeQuerySaveTests(unittest.TestCase):
    def setUp(self):
        self.actor = dict(account="dev", tenantId="lab")
        self.answer = dict(spaceId=SPACE, **self.actor, engineMode="SCHEMA_ENGINE", status="SUCCEEDED",
                           generatedSql=SQL, analysis=dict(context=deepcopy(CONTEXT), valueColumn="pct"),
                           result=deepcopy(RESULT), queryFingerprint=DIGEST)
        self.writes = []
        self.receipt = {}
        self.fail = None
        self.review = self.open("1")

    def open(self, enabled):
        args = SimpleNamespace(base=BASE, query=None, service=None, job=None, approval=None)
        with patch.dict(os.environ, UQP_GENIE_SPACE_ID=SPACE, UQP_ASK_SAVE_QUERY=enabled), \
                patch("native_app.getpass", return_value="fake"), patch.object(Workspace, "_api", return_value=self.actor):
            review = open_review(args)
        review.ws._http.open = self.transport
        return review

    def transport(self, request, timeout):
        self.assertEqual(timeout, 40)
        prefix = BASE + "/ws/api/v1/"
        self.assertTrue(request.full_url.startswith(prefix))
        path = request.full_url.removeprefix(prefix)
        if path == "session":
            self.assertEqual(request.get_method(), "GET")
            result = self.actor
        else:
            self.assertEqual(request.get_method(), "POST")
            body = json.loads(request.data)
            if path == ASK:
                self.assertTrue(body["aggregateOnly"])
                result = dict(self.answer, question=body["question"])
            else:
                self.assertEqual(path, SAVE)
                self.writes.append(body)
                if self.fail:
                    fail, self.fail = self.fail, None
                    raise fail
                result = {**dict(id="qry-012345abcdef", owner="dev", name=body["name"], created=True,
                                 sql="secret", token="secret"), **self.receipt}
        return BytesIO(json.dumps(result).encode())

    def ask(self, question="按机型查看指纹成功率", **extra):
        return self.review.handle(SID, "ask", dict(question=question, **extra))

    def save(self, offer, name="我的机型分析", **extra):
        return self.review.handle(SID, "save_query", dict(ticket=offer["ticket"], name=name, **extra))

    def test_opt_in_is_read_once_and_never_expands_the_general_workspace_api(self):
        for enabled in ("", "true", "0"):
            self.review = self.open(enabled)
            with patch.dict(os.environ, UQP_ASK_SAVE_QUERY="1"):
                self.assertNotIn("saveOffer", self.ask())
            with self.assertRaises(WorkspaceError):
                self.save({"ticket": "z" * 43})
        self.review = self.open("1")
        for path in (SAVE, "genie/spaces/other/queries", "jobs", "queries", "approvals"):
            with self.assertRaises(WorkspaceError):
                self.review.ws._api(path, {})
        for field in ("sql", "name", "ticket", "queryFingerprint", "requestKey", "expectedAccount", "save"):
            with self.assertRaises(WorkspaceError):
                self.ask(**{field: "forged"})
        with bridge(self.review) as env:
            self.assertEqual((env["UQP_NATIVE_ASK_ONLY"], env["UQP_ASK_SAVE_QUERY"]), ("1", "1"))
        self.assertFalse(self.writes)

    def test_confirmed_follow_up_posts_only_the_original_input_and_returns_a_projected_receipt(self):
        self.ask()
        self.answer["analysis"]["context"] = dict(CONTEXT, groupBy=[])
        self.answer["generatedSql"] = SQL.replace("model, ", "").split(" GROUP BY")[0]
        self.answer["result"] = dict(columns=[dict(name="pct")], rows=[[95.3]])
        result = self.ask("整体呢？")
        offer = result["saveOffer"]
        self.assertNotIn(offer["ticket"], json.dumps(result["view"]))
        self.assertNotIn(DIGEST, json.dumps(result))
        result["view"]["generatedSql"] = "changed"
        result["view"]["analysis"]["context"]["groupBy"].append("dt")
        saved = self.save(offer, "  我的机型分析  ")
        self.assertEqual(saved["view"]["generatedSql"], self.answer["generatedSql"])
        self.assertEqual(saved["view"]["analysis"]["context"]["groupBy"], [])
        self.assertEqual(saved["view"]["savedQuery"], dict(id="qry-012345abcdef", name="我的机型分析", created=True))
        self.assertNotIn("secret", json.dumps(saved))
        body, = self.writes
        self.assertRegex(body["requestKey"], r"^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")
        self.assertEqual(body, dict(expectedTenantId="lab", expectedAccount="dev", question="整体呢？", context=CONTEXT,
                                    name="我的机型分析", requestKey=body["requestKey"], queryFingerprint=DIGEST))
        with self.assertRaises(WorkspaceError):
            self.save(offer)
        self.assertEqual(len(self.writes), 1)

    def test_no_offer_for_unverified_fingerprints_or_non_success(self):
        for digest in (None, DIGEST.upper(), DIGEST + "a", "", 1):
            with patch.dict(self.answer, queryFingerprint=digest):
                self.assertNotIn("saveOffer", self.ask())
        for status in ("FAILED", "NEEDS_CLARIFICATION"):
            with patch.dict(self.answer, status=status):
                self.assertNotIn("saveOffer", self.ask())
        with patch.dict(self.answer, generatedSql="SELECT * FROM private"), self.assertRaises(WorkspaceError):
            self.ask()
        self.assertFalse(self.writes)

    def test_session_cancel_new_question_and_identity_change_retire_confirmations(self):
        result = self.ask()
        ticket = dict(ticket=result["saveOffer"]["ticket"])
        with self.assertRaises(WorkspaceError):
            self.review.handle("different_session_012345", "save_query", dict(ticket, name="X"))
        self.assertEqual(self.review.handle(SID, "cancel_save_query", ticket), {"view": result["view"]})
        with self.assertRaises(WorkspaceError):
            self.save(ticket)
        old = self.ask()["saveOffer"]
        self.ask("重新开始", reset=True)
        with self.assertRaises(WorkspaceError):
            self.save(old)
        for field in ("account", "tenantId"):
            offer = self.ask()["saveOffer"]
            with patch.dict(self.actor, {field: "other"}), self.assertRaises(WorkspaceError):
                self.save(offer)
            with self.assertRaises(WorkspaceError):
                self.save(offer)
        self.assertFalse(self.writes)

    def test_bad_names_or_added_arguments_cannot_control_a_write(self):
        for name in ("", "   ", "a" * 101, "📊" * 51, "X\nY", "name\u202e", "a\u2028b", True, None):
            offer = self.ask()["saveOffer"]
            with self.assertRaises(WorkspaceError):
                self.save(offer, name)
        for field in ("sql", "queryFingerprint", "expectedAccount", "context", "requestKey", "question"):
            offer = self.ask()["saveOffer"]
            with self.assertRaises(WorkspaceError):
                self.save(offer, **{field: "forged"})
        self.assertFalse(self.writes)

    def test_lost_response_requires_another_click_and_reuses_the_exact_request(self):
        offer = self.ask()["saveOffer"]
        self.fail = TimeoutError()
        uncertain = self.save(offer)
        self.assertTrue(uncertain["retry"])
        self.assertNotEqual(offer["ticket"], uncertain["saveOffer"]["ticket"])
        self.assertEqual(len(self.writes), 1)
        self.assertNotIn("context", self.writes[0])
        self.receipt = dict(created=False)
        saved = self.save(uncertain["saveOffer"])
        self.assertFalse(saved["view"]["savedQuery"]["created"])
        self.assertEqual(self.writes, [self.writes[0], self.writes[0]])
        with self.assertRaises(WorkspaceError):
            self.save(uncertain["saveOffer"])

    def test_recovery_cannot_rename_or_retry_a_definitive_permission_denial(self):
        self.fail = HTTPError(BASE, 503, "outage", {}, BytesIO(b"{}"))
        retry = self.save(self.ask()["saveOffer"])
        with self.assertRaises(WorkspaceError):
            self.save(retry["saveOffer"], "另一条查询")
        self.fail = HTTPError(BASE, 403, "denied", {}, BytesIO(b"{}"))
        offer = self.ask()["saveOffer"]
        for _ in range(2):
            with self.assertRaises(WorkspaceError):
                self.save(offer)
        self.assertEqual(len(self.writes), 2)

    def test_invalid_receipts_and_identity_changes_after_saving_never_reach_the_view(self):
        for receipt in (dict(owner="other"), dict(name="unrelated"), dict(id="other"), dict(created=1)):
            self.receipt = receipt
            with self.assertRaises(WorkspaceError):
                self.save(self.ask()["saveOffer"])
        self.receipt = {}
        offer = self.ask()["saveOffer"]
        with patch.object(self.review.ws, "_api", side_effect=[self.actor, dict(self.actor, tenantId="other")]), \
                self.assertRaises(WorkspaceError):
            self.save(offer)
        with self.assertRaises(WorkspaceError):
            self.save(offer)
