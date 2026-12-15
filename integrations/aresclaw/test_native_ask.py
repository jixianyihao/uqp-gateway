"""Offline contracts for the native conversation and Workspace question receipts."""
from copy import deepcopy
from http.client import HTTPConnection
import json
import os
from types import SimpleNamespace
import unittest
from unittest.mock import patch
from urllib.parse import urlsplit

from native_app import bridge, open_review
from workspace import TABLE, Workspace, WorkspaceError


SID = "native-0123456789abcdef"
SPACE = "gn-123456789abc"
ASK = f"genie/spaces/{SPACE}/ask"
CONTEXT = {"table": TABLE, "metric": "fingerprint_rate", "groupBy": ["model"],
           "from": "2026-12-01", "to": "2026-12-07"}
SQL = ("SELECT model, SUM(successes) * 100.0 / NULLIF(SUM(attempts), 0) AS pct "
       f"FROM {TABLE} WHERE dt BETWEEN DATE '2026-12-01' AND DATE '2026-12-07' "
       "GROUP BY model ORDER BY pct DESC LIMIT 100")
RESULT = dict(columns=[dict(name="model", type="varchar", private="secret"), dict(name="pct", type="double")],
              rows=[["折叠屏", "98.25"]], rowCount=1, truncated=False, durationMs=7, extra="secret")
ACTIVATION = "datalake.terminal_ops.device_activation"
WEEKLY = "datalake.terminal_ops.app_weekly"
PERIOD = {"from": "2026-12-07", "to": "2026-12-13"}
RANGE = "BETWEEN DATE '2026-12-07' AND DATE '2026-12-13'"
TOP_SQL = (f"SELECT app, COUNT(DISTINCT device_key) AS active FROM {WEEKLY} WHERE week_end {RANGE} "
           "GROUP BY app ORDER BY active DESC, app LIMIT 5")
APR_SQL = ("SELECT os_build, ROUND(100e0 * COUNT(DISTINCT IF(crashes + anrs > 0, device_key)) / "
           f"NULLIF(COUNT(DISTINCT device_key), 0), 2) AS affected_pct FROM {WEEKLY} WHERE week_end {RANGE} "
           "GROUP BY os_build ORDER BY os_build LIMIT 100")


class NativeAskTests(unittest.TestCase):
    def setUp(self):
        env = patch.dict(os.environ, UQP_GENIE_SPACE_ID=SPACE, UQP_ASK_SAVE_QUERY="")
        env.start()
        self.addCleanup(env.stop)
        self.actor = dict(account="dev", tenantId="lab")
        self.args = SimpleNamespace(base="https://127.0.0.1:9000", query=None, service=None, job=None, approval=None)
        self.receipt = dict(spaceId=SPACE, account="dev", engineMode="SCHEMA_ENGINE", status="SUCCEEDED",
                            generatedSql=SQL, analysis=dict(context=deepcopy(CONTEXT), valueColumn="pct",
                                                          queryId="exec-1", formula="secret", token="secret"),
                            answerText="secret", result=deepcopy(RESULT), errorMessage="secret")
        self.calls = []
        self.review = self.open()

    def open(self):
        with patch("native_app.getpass", return_value="fake"), patch.object(Workspace, "_api", return_value=self.actor):
            review = open_review(self.args)
        review.ws._api = self.api
        return review

    def api(self, path, body=None):
        if path == "session":
            self.assertIsNone(body)
            return self.actor.copy()
        self.assertEqual(path, ASK)
        self.assertIs(body.get("aggregateOnly"), True)
        self.calls.append(deepcopy(body))
        return {"question": body["question"], **deepcopy(self.receipt)}

    def ask(self, question="各机型的指纹成功率", **kwargs):
        return self.review.handle(SID, "ask", dict(question=question, **kwargs))["view"]

    def aggregate(self, context, sql, column, rows):
        self.receipt.update(status="SUCCEEDED", generatedSql=sql,
                            analysis=dict(context=context, valueColumn=column, formula="secret"),
                            result=dict(columns=[dict(name=key) for key in [*context["groupBy"], column]],
                                        rows=rows, device_key="secret"))

    def test_latest_batch_uses_the_same_brand_and_source_inside_the_subquery(self):
        context = dict(PERIOD, table=ACTIVATION, metric="activations", groupBy=["model"], brand="oppo")
        sql = (f"SELECT model, COUNT(DISTINCT device_key) AS activated FROM {ACTIVATION}\n"
               f"WHERE launch_date = (SELECT MAX(launch_date) FROM {ACTIVATION} WHERE LOWER(model) LIKE 'oppo %') "
               f"AND LOWER(model) LIKE 'oppo %' AND dt {RANGE}\n"
               "GROUP BY model ORDER BY activated DESC, model LIMIT 100")
        self.aggregate(context, sql, "activated", [["OPPO Find X10", "34820"]])
        view = self.ask("上周 OPPO 最新产品激活量")
        self.assertEqual(view["result"]["rows"], [["OPPO Find X10", 34820]])
        self.assertNotIn("secret", json.dumps(view))
        for bad in (sql.replace(" WHERE LOWER(model) LIKE 'oppo %'", ""),
                    sql.replace(" AND LOWER(model) LIKE 'oppo %'", ""),
                    sql.replace("'oppo %'", "'oppo  %'"),
                    sql.replace("MAX(launch_date) FROM " + ACTIVATION, "MAX(launch_date) FROM " + WEEKLY),
                    sql.replace("COUNT(DISTINCT device_key)", "COUNT(*)")):
            with self.subTest(bad=bad), patch.dict(self.receipt, generatedSql=bad), self.assertRaises(WorkspaceError):
                self.ask("再查一次")
        self.assertEqual(self.review.questions.confirmed, context)
        all_models = dict(PERIOD, table=ACTIVATION, metric="activations", groupBy=[])
        self.aggregate(all_models,
                       f"SELECT COUNT(DISTINCT device_key) AS activated FROM {ACTIVATION} "
                       f"WHERE launch_date = (SELECT MAX(launch_date) FROM {ACTIVATION}) AND dt {RANGE}",
                       "activated", [[70240]])
        self.assertEqual(self.ask("上周最新产品整体激活量", reset=True)["result"]["rows"], [[70240]])

    def test_weekly_questions_carry_verified_dates_and_clarifications_without_detail_fields(self):
        partial = dict(table=WEEKLY, metric="top_apps", groupBy=["app"])
        choice = dict(label="上周", question="上周 TOP 应用使用情况")
        self.receipt.update(status="NEEDS_CLARIFICATION", analysis=dict(context=partial, choices=[choice]))
        pending = self.ask("TOP 应用使用情况")
        self.assertNotIn("result", pending)
        self.assertEqual(pending["analysis"]["choices"], [choice])
        top = dict(PERIOD, **partial)
        self.aggregate(top, TOP_SQL, "active", [["相机", "9632"], ["相册", 9180]])
        view = self.ask("上周")
        self.assertEqual(self.calls[-1], dict(question="上周", aggregateOnly=True, context=partial))
        self.assertEqual(view["result"]["rows"], [["相机", 9632], ["相册", 9180]])
        self.assertNotIn("secret", json.dumps(view))
        apr = dict(PERIOD, table=WEEKLY, metric="apr", groupBy=["os_build"])
        self.aggregate(apr, APR_SQL, "affected_pct", [["B.31", "1.25"], ["B.32", None]])
        view = self.ask("同一时间段 APR 稳定性")
        self.assertEqual(self.calls[-1]["context"], top)
        self.assertEqual(view["result"]["rows"], [["B.31", 1.25], ["B.32", None]])
        self.assertEqual(view["result"]["columns"][-1], dict(name="affected_pct", type="double"))
        self.assertNotIn("secret", json.dumps(view))
        count = dict(PERIOD, table=WEEKLY, metric="count", groupBy=["app"])
        self.aggregate(count, f"SELECT app, COUNT(*) AS total_rows FROM {WEEKLY} WHERE week_end {RANGE} "
                       "GROUP BY app ORDER BY total_rows DESC LIMIT 100", "total_rows", [["相机", 9632]])
        self.ask("同一时间段按应用的记录数")
        self.assertEqual(self.calls[-1]["context"], apr)

    def test_weekly_receipts_reject_wrong_metric_source_period_projection_and_bounds(self):
        top = dict(PERIOD, table=WEEKLY, metric="top_apps", groupBy=["app"])
        self.aggregate(top, TOP_SQL, "active", [["相机", 9632]])
        for bad in (dict(generatedSql=TOP_SQL.replace("LIMIT 5", "LIMIT 50")),
                    dict(generatedSql=TOP_SQL.replace("week_end", "dt")),
                    dict(generatedSql=TOP_SQL.replace("12-07", "12-08")),
                    dict(generatedSql=TOP_SQL.replace(WEEKLY, TABLE), analysis=dict(context=dict(top, table=TABLE))),
                    dict(analysis=dict(context=dict(top, brand="oppo"))),
                    dict(analysis=dict(context=dict(top, groupBy=["device_key"]))),
                    dict(analysis=dict(context=top, valueColumn="activated")),
                    dict(result=dict(self.receipt["result"], rowCount=6)),
                    dict(result=dict(self.receipt["result"], rows=[["相机", 1]] * 6)),
                    dict(result=dict(self.receipt["result"], rows=[["相机", "device-key", 1]]))):
            with self.subTest(bad=bad), patch.dict(self.receipt, bad), self.assertRaises(WorkspaceError):
                self.ask("上周 TOP 应用")
        apr = dict(PERIOD, table=WEEKLY, metric="apr", groupBy=["os_build"])
        self.aggregate(apr, APR_SQL, "affected_pct", [["B.31", 101]])
        with self.assertRaises(WorkspaceError):
            self.ask("上周 APR 稳定性")
        self.aggregate(apr, APR_SQL.replace("crashes + anrs", "crashes"), "affected_pct", [["B.31", 1]])
        with self.assertRaises(WorkspaceError):
            self.ask("上周 APR 稳定性")
        self.assertIsNone(self.review.questions.confirmed)

    def test_only_confirmed_context_is_carried_and_views_cannot_mutate_it(self):
        view = self.ask()
        self.assertEqual(self.calls, [dict(question="各机型的指纹成功率", aggregateOnly=True)])
        self.assertEqual((view["kind"], view["status"], view["generatedSql"]), ("ask", "SUCCEEDED", SQL))
        self.assertEqual(view["result"]["rows"], [["折叠屏", 98.25]])
        self.assertNotIn("secret", json.dumps(view))
        self.assertNotIn("account", view)
        view["analysis"]["context"]["groupBy"].append("dt")
        os.environ["UQP_GENIE_SPACE_ID"] = "another-space"
        self.ask("再按版本拆分")
        self.assertEqual(self.calls[-1], dict(question="再按版本拆分", context=CONTEXT, aggregateOnly=True))
        self.ask("重新问", reset=True)
        self.assertEqual(self.calls[-1], dict(question="重新问", aggregateOnly=True))

    def test_follow_up_keeps_the_verified_multiline_sql_and_version_grouping(self):
        self.ask()
        sql = ("SELECT model, os_build, SUM(successes) * 100.0 / NULLIF(SUM(attempts), 0) AS pct\n"
               f"FROM {TABLE}\nWHERE dt BETWEEN DATE '2026-12-01' AND DATE '2026-12-07'\n"
               "GROUP BY model, os_build\nORDER BY pct DESC LIMIT 100")
        context = dict(CONTEXT, groupBy=["model", "os_build"])
        self.receipt.update(generatedSql=sql, analysis=dict(context=context, valueColumn="pct"),
                            result=dict(columns=[dict(name=name) for name in ("model", "os_build", "pct")],
                                        rows=[["折叠屏", "16.2", 97.85]]))
        view = self.ask("再按版本拆分")
        self.assertEqual(self.calls[-1], dict(question="再按版本拆分", context=CONTEXT, aggregateOnly=True))
        self.assertEqual(view["generatedSql"], sql)
        self.assertEqual(view["result"]["rows"], [["折叠屏", "16.2", 97.85]])
        self.assertEqual(self.review.questions.confirmed, context)

    def test_clarification_is_not_a_success_and_failure_does_not_replace_context(self):
        self.ask()
        partial = dict(table=TABLE, metric="count", groupBy=["dt"])
        choice = dict(label="昨天", question="按天看昨天的记录数")
        self.receipt.update(status="NEEDS_CLARIFICATION", analysis=dict(context=partial, choices=[choice]))
        view = self.ask("统计多少条")
        self.assertNotIn("result", view)
        self.assertNotIn("generatedSql", view)
        self.assertEqual(view["analysis"]["choices"], [choice])
        self.assertEqual(self.review.questions.confirmed, CONTEXT)
        self.receipt.update(status="FAILED", analysis=dict(context={"table": "other.table"}))
        failure = self.ask("本次失败")
        self.assertEqual(failure["status"], "FAILED")
        self.assertEqual(set(failure), {"kind", "status", "question", "answerText"})
        self.assertNotIn("secret", json.dumps(failure))
        self.receipt.update(status="SUCCEEDED", analysis=dict(context=dict(table=TABLE, metric="count")),
                            generatedSql=f"SELECT COUNT(*) AS total_rows FROM {TABLE}",
                            result=dict(columns=[dict(name="total_rows")], rows=[[42]]))
        self.assertEqual(self.ask("改看全部")["result"]["rows"], [[42]])
        self.assertEqual(self.calls[-1]["context"], partial)
        self.assertIsNone(self.review.questions.clarifying)
        self.ask()
        self.assertEqual(self.calls[-1]["context"], dict(table=TABLE, metric="count"))

    def test_explicit_reset_with_empty_clarification_discards_the_earlier_topic(self):
        self.ask()
        self.receipt.update(status="NEEDS_CLARIFICATION", analysis=dict(context={}, choices=[]))
        self.ask("换个问题", reset=True)
        self.ask("换一张表")
        self.assertNotIn("context", self.calls[-1])
        self.assertIsNone(self.review.questions.confirmed)

    def test_reset_stays_effective_when_the_new_question_fails(self):
        self.ask()
        self.receipt.update(status="FAILED")
        self.ask("换话题", reset=True)
        self.ask("重试")
        self.assertNotIn("context", self.calls[-1])
        self.assertIsNone(self.review.questions.confirmed)

    def test_large_aggregate_counts_survive_javascript_json_parsing(self):
        self.receipt.update(analysis=dict(context=dict(table=TABLE, metric="count")),
                            generatedSql=f"SELECT COUNT(*) AS total_rows FROM {TABLE}",
                            result=dict(columns=[dict(name="total_rows")], rows=[[2**53 + 1]]))
        self.assertEqual(self.ask("总行数")["result"]["rows"], [["9007199254740993"]])

    def test_aggregate_only_is_set_by_the_bridge_and_never_by_the_caller(self):
        for value in (False, True, None, "false", 0):
            with self.subTest(value=value), self.assertRaises(WorkspaceError):
                self.ask("统计总行数", aggregateOnly=value)
        self.assertFalse(self.calls)

    def test_model_cannot_set_space_context_or_sql(self):
        for body in ({"question": "Q", "context": CONTEXT}, {"question": "Q", "spaceId": SPACE},
                     {"question": "Q", "sql": SQL}, {"question": SQL}, {"question": "Q", "reset": 1},
                     {"question": "  "}, {"question": ["Q"]}, {"question": "问" * 2001}, {}):
            with self.subTest(body=body), self.assertRaises(WorkspaceError):
                self.review.handle(SID, "ask", body)
        self.assertFalse(self.calls)

    def test_wrong_session_actor_space_tenant_or_question_never_reaches_view(self):
        self.ask()
        with self.assertRaises(WorkspaceError):
            self.review.handle("other-session-1234567890", "ask", dict(question="继续"))
        with patch.dict(self.actor, tenantId="other"), self.assertRaises(WorkspaceError):
            self.ask()
        self.assertEqual(len(self.calls), 1)
        for mismatch in (dict(account="other"), dict(tenantId="other"), dict(spaceId="other"), dict(question="other")):
            with self.subTest(mismatch=mismatch), patch.dict(self.receipt, mismatch), self.assertRaises(WorkspaceError):
                self.ask()
        with patch.object(self.review.ws, "_api", side_effect=[self.actor, dict(self.receipt, question="继续"),
                                                                dict(self.actor, account="other")]):
            with self.assertRaises(WorkspaceError):
                self.ask("继续")
        self.assertEqual(self.review.questions.confirmed, CONTEXT)

    def test_only_checked_aggregate_dimensions_and_scalar_cells_enter_the_event(self):
        self.ask()
        for bad in (dict(engineMode="LLM_GATEWAY"), dict(generatedSql="SELECT * FROM " + TABLE),
                    dict(generatedSql=SQL + " UNION SELECT 1, 2"),
                    dict(analysis=dict(context=dict(CONTEXT, groupBy=["person"]))),
                    dict(analysis=dict(context=dict(CONTEXT, sql="secret"))),
                    dict(analysis=dict(context=dict(CONTEXT, **{"from": "2026-02-31"}))),
                    dict(result=dict(RESULT, columns=[dict(name="other"), dict(name="pct")])),
                    dict(result=dict(RESULT, rows=[[{"private": "secret"}, 90]])),
                    dict(result=dict(RESULT, rows=[["A", float("nan")]])),
                    dict(result=dict(RESULT, rows=[["A", 1]] * 101, rowCount=101))):
            with self.subTest(bad=bad), patch.dict(self.receipt, bad), self.assertRaises(WorkspaceError):
                self.ask("继续")
        self.assertEqual(self.review.questions.confirmed, CONTEXT)

    def test_ask_only_rejects_etl_actions_and_other_workspace_paths(self):
        for action in ("review", "commit", "plan", "save", "submit"):
            with self.subTest(action=action), self.assertRaises(WorkspaceError):
                self.review.handle(SID, action, {})
        with patch.object(self.review.ws._http, "open") as request:
            for path in ("jobs", "approvals", "genie/spaces/other/ask"):
                with self.assertRaises(WorkspaceError):
                    Workspace._api(self.review.ws, path, {})
            request.assert_not_called()
        self.assertFalse(self.calls)

    def test_mode_and_space_are_explicit_before_login(self):
        for invalid in ("", "../x", "/spaces/z", "q?arg=1", "x#z", "a%2fb"):
            with patch.dict(os.environ, UQP_GENIE_SPACE_ID=invalid), self.assertRaisesRegex(WorkspaceError, "专家 ID"):
                self.open()
        for change in (dict(job="job-x"), dict(approval="apr-x"), dict(query="qry-aaaaaaaaaaaa"), dict(service="etl")):
            with patch.dict(vars(self.args), change), self.assertRaises(WorkspaceError):
                self.open()
        self.args.query, self.args.service = "qry-aaaaaaaaaaaa", "etl"
        with patch.dict(os.environ, UQP_GENIE_SPACE_ID=""):
            etl = self.open()
            with self.assertRaises(WorkspaceError):
                etl.handle(SID, "ask", dict(question="问数"))
            self.assertIsNone(etl.sid)

    def test_shared_review_keeps_the_pending_etl_version_and_confirmation(self):
        self.args.query, self.args.service = "qry-aaaaaaaaaaaa", "etl"
        self.review = self.open()
        self.review.draft, self.review.pending = dict(name="草稿"), ("one-shot",)
        before = deepcopy((self.review.draft, self.review.pending, self.review.spec, self.review.rev))
        self.ask()
        self.assertEqual((self.review.draft, self.review.pending, self.review.spec, self.review.rev), before)
        self.assertEqual(len(self.calls), 1)

    def test_bridge_exports_only_feature_flags_and_handles_full_size_chinese_questions(self):
        with bridge(self.review) as env:
            self.assertEqual(set(env), {"UQP_NATIVE_URL", "UQP_NATIVE_KEY", "UQP_NATIVE_ASK", "UQP_NATIVE_ASK_ONLY"})
            self.assertEqual(env["UQP_NATIVE_ASK_ONLY"], "1")
            self.assertNotIn(SPACE, str(env))
            url = urlsplit(env["UQP_NATIVE_URL"])
            conn = HTTPConnection(url.hostname, url.port, timeout=5)
            self.addCleanup(conn.close)
            body = json.dumps(dict(session=SID, action="ask", body=dict(question="问" * 2000)))
            conn.request("POST", url.path, body, {"Content-Type": "application/json",
                                                 "Authorization": "Bearer " + env["UQP_NATIVE_KEY"]})
            response = json.load(conn.getresponse())
            self.assertEqual(set(response), {"view"})
            self.assertEqual(response["view"]["status"], "SUCCEEDED")
