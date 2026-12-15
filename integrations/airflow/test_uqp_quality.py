"""Offline contracts for the approved quality runner. No Airflow installation or network needed."""
from dataclasses import replace
from hashlib import sha256
import json
import ssl
import sys
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

from uqp_quality import QualityRejected, QualityRunner, QualityUnavailable


SQL = ("SELECT COUNT(*) AS checked_rows, COUNT(CASE WHEN (attempts > 0) THEN NULL ELSE 1 END) AS failed_rows\n"
       "FROM datalake.terminal_ops.fold_fingerprint")
TOKEN = "local_test_only_" * 3
BASE = "/ws/api/v1/internal/etl/quality/"
RULE = dict(ruleKey="valid_attempts", ruleSha256="4a" * 32, policy="FAIL")
TENANT, CLIENT, JOB = "terminal", "etl.quality", "job-0123456789ab"
RUN = "run-123456789abc"
DAG = "uqp_" + sha256(f"{TENANT}/{JOB}".encode()).hexdigest()[:32]
TASK = "quality_valid_attempts"
BINDING = dict(tenant=TENANT, servicePrincipalClientId=CLIENT, jobId=JOB, approvalId="apr-abcdef012345",
               payloadSha256="5e" * 32, taskKey=TASK)


def context(source="uqp_" + RUN, policy="FAIL", attempt=1):
    remote = "uqp_" + sha256(f"{DAG}:{source}:node_{TASK}".encode()).hexdigest()
    node = dict(readOnly=True, taskKey=TASK, quality=dict(RULE, policy=policy), sql="SELECT secret FROM untrusted",
                engine="SPARK", cid="do_not_use", catalog="do_not_use", schema="do_not_use")
    conf = dict(tenant=TENANT, servicePrincipalClientId=CLIENT, jobId=JOB, approvalId=BINDING["approvalId"],
                payloadSha256=BINDING["payloadSha256"], tasks=[node], maxRetries=2, runnerDagId="quality_runner",
                dagId=DAG, sourceRunId=source, runId=remote, token="untrusted", workspaceUrl="https://untrusted.invalid")
    return dict(dag_run=SimpleNamespace(dag_id="quality_runner", run_id=remote, conf=conf),
                ti=SimpleNamespace(try_number=attempt))


def resolved(**changes):
    return {**RULE, **dict(runId=RUN, countSql=SQL, engine="TRINO", cid="10", catalog="datalake",
                          schema="terminal_ops"), **changes}


def result(checked=9, failed=0, **changes):
    return {**dict(status="SUCCEEDED", truncated=False, rowCount=1, rows=[[checked, failed]],
                   columns=[dict(name="checked_rows"), dict(name="failed_rows")]), **changes}


class RunnerTests(unittest.TestCase):
    def setUp(self):
        self.execute = Mock(return_value=result())
        self.runner = QualityRunner("https://workspace.internal:9443", TENANT, CLIENT, "quality_runner",
                                    lambda: TOKEN, self.execute)
        self.calls, self.replies = [], []
        self.connect = self.enterContext(patch("uqp_quality.HTTPSConnection", side_effect=self.connection))
        self.enterContext(patch("uqp_quality.sleep"))

    def connection(self, host, port, *, timeout, context):
        self.assertEqual((host, port, timeout), ("workspace.internal", 9443, 10))
        self.assertEqual(context.verify_mode, ssl.CERT_REQUIRED)
        self.assertTrue(context.check_hostname)
        conn = Mock()
        conn.request.side_effect = lambda *args: self.calls.append(args)

        def receive():
            reply = self.replies.pop(0)
            if isinstance(reply, Exception):
                raise reply
            status, body = reply
            return SimpleNamespace(status=status, read=lambda limit: json.dumps(body).encode())
        conn.getresponse.side_effect = receive
        return conn

    def send(self, data=None, created=True):
        self.replies.extend([(200, data if data is not None else resolved()), (201 if created else 200, {"created": created})])

    def test_resolves_live_runner_and_never_executes_sql_or_routing_from_conf(self):
        self.send()
        ctx = context(attempt=2)
        self.assertEqual(self.runner.run(ctx), "PASSED")
        self.execute.assert_called_once_with(sql=SQL, engine="TRINO", cid="10", catalog="datalake", schema="terminal_ops")
        resolve, report = self.calls
        self.assertEqual(resolve[:2], ("POST", BASE + "resolve"))
        self.assertEqual(report[:2], ("POST", BASE + "observations"))
        self.assertEqual(json.loads(resolve[2]), dict(BINDING, sourceRunId="uqp_" + RUN, runnerRunId=ctx["dag_run"].run_id))
        self.assertEqual(json.loads(report[2]), dict(BINDING, **RULE, runId=RUN, attempt=2, outcome="PASSED",
                                                  inputCount="9", invalidCount="0"))
        for _, _, data, headers in self.calls:
            self.assertEqual(headers["Authorization"], "Bearer " + TOKEN)
            self.assertNotIn(TOKEN.encode(), data)
            self.assertNotIn(b"SELECT", data)
        self.assertNotIn(TOKEN, repr(self.runner))

    def test_scheduled_spark_count_accepts_ctes_and_reports_each_nonblocking_policy(self):
        source = "scheduled__2026-12-07T02:00:00+08:00"
        canonical = f'["{TENANT}","{JOB}","{source}"]'
        scheduled = "run-" + sha256(canonical.encode()).hexdigest()[:36]
        sql = "WITH step_1 AS (\n  SELECT *\n  FROM datalake.terminal_ops.fold_fingerprint\n)\n" + SQL.split("FROM")[0] + "FROM step_1"
        self.execute.return_value = result("9223372036854775807", "7")
        for policy in ("KEEP", "DROP"):
            self.send(resolved(runId=scheduled, engine="SPARK", policy=policy, countSql=sql), created=False)
            self.assertEqual(self.runner.run(context(source, policy)), "VIOLATIONS")
            self.assertEqual(self.execute.call_args.kwargs["sql"], sql)
            self.assertEqual(self.execute.call_args.kwargs["engine"], "SPARK")
            self.assertEqual(json.loads(self.calls[-1][2]), dict(BINDING, **dict(RULE, policy=policy), runId=scheduled,
                             attempt=1, outcome="VIOLATIONS", inputCount="9223372036854775807", invalidCount="7"))

    def test_quality_on_repairs_needs_an_approved_protocol_and_records_only_the_new_run(self):
        run_id = "run-fix-0123456789ab"
        ctx = context("uqp_" + run_id)
        with self.assertRaises(QualityRejected):
            self.runner.run(ctx)
        self.connect.assert_not_called()
        ctx["dag_run"].conf["repairProtocol"] = "uqp-repair-v1"
        self.send(resolved(runId=run_id))
        self.assertEqual(self.runner.run(ctx), "PASSED")
        self.assertEqual(json.loads(self.calls[0][2])["sourceRunId"], "uqp_" + run_id)
        self.assertEqual(json.loads(self.calls[1][2])["runId"], run_id)

    def test_airflow_callable_stops_on_fail_after_the_observation_is_confirmed(self):
        class AirflowFailException(Exception):
            pass

        self.send()
        self.execute.return_value = result(25, 2)
        with patch.dict(sys.modules, {"airflow.sdk": SimpleNamespace(get_current_context=context),
                                     "airflow.exceptions": SimpleNamespace(AirflowFailException=AirflowFailException)}):
            with self.assertRaises(AirflowFailException):
                self.runner()
        body = json.loads(self.calls[-1][2])
        self.assertEqual((body["outcome"], body["inputCount"], body["invalidCount"]), ("BLOCKED", "25", "2"))

    def test_count_uses_the_approved_namespace_and_linear_compiler_steps(self):
        prefix = ("WITH step_1 AS (\n  SELECT *\n  FROM datalake.terminal_ops.fold_fingerprint\n"
                  "  WHERE remark = 'good; it''s a JOIN'\n),\nstep_2 AS (\n  SELECT attempts\n  FROM step_1\n)\n")
        sql = prefix + SQL.split("FROM")[0] + "FROM step_2"
        for rule in ("attempts IS NOT NULL", "attempts > CAST('9000000000000000000' AS DECIMAL(38, 0))"):
            query = sql.replace("attempts > 0", rule)
            self.send(resolved(countSql=query))
            self.assertEqual(self.runner.run(context()), "PASSED")
            self.assertEqual(self.execute.call_args.kwargs["sql"], query)
        for query in (SQL.replace("terminal_ops.", "other."), sql.replace("FROM step_1", "FROM other"),
                      sql.replace("FROM step_2", "FROM step_1"), sql.replace("SELECT *", "SELECT *; SELECT *")):
            self.send(resolved(countSql=query))
            with self.assertRaises(QualityUnavailable):
                self.runner.run(context())
            self.assertEqual(json.loads(self.calls[-1][2])["outcome"], "UNAVAILABLE")
        self.assertEqual(self.execute.call_count, 2)

    def test_failed_execution_or_incomplete_and_out_of_range_counts_never_mean_zero(self):
        invalid = [result(0, 1), result(-1), result(True), result(1.5), result("01"), result(2**63),
                   result("9223372036854775808"), result(status="FAILED"), result(truncated=True), result(rowCount=True),
                   result(rows=[]), result(rows=[[1, 0], [2, 0]]), result(rows=[[9, 0, 1]]),
                   result(columns=[dict(name="checked_rows"), dict(name="invalid_rows")]), RuntimeError("secret SQL")]
        for reply in invalid:
            self.send()
            self.execute.side_effect = [reply]
            with self.assertRaises(QualityUnavailable) as failure:
                self.runner.run(context())
            self.assertNotIn("secret SQL", str(failure.exception))
            self.assertEqual(json.loads(self.calls[-1][2]), dict(BINDING, **RULE, runId=RUN, attempt=1, outcome="UNAVAILABLE"))
        self.send()
        self.execute.side_effect = [result(0, 0)]
        self.assertEqual(self.runner.run(context()), "PASSED")

    def test_rejects_unbound_or_impersonated_calls_before_contacting_workspace(self):
        for patch_conf in (dict(servicePrincipalClientId="other"), dict(tenant="other"), dict(runId="other"),
                           dict(runnerDagId="other"), dict(dagId="other"), dict(sourceRunId="arbitrary"),
                           dict(tasks=[]), dict(tasks=[{"taskKey": TASK, "readOnly": True}])):
            ctx = context()
            ctx["dag_run"].conf.update(patch_conf)
            with self.assertRaises(QualityRejected):
                self.runner.run(ctx)
        ctx = context()
        ctx["dag_run"].run_id = "wrong-real-run"
        for bad in (ctx, context(attempt=0), context(attempt=4), context(attempt=True)):
            with self.assertRaises(QualityRejected):
                self.runner.run(bad)
        for url in ("http://workspace.internal", "https://unsafe@workspace.internal", "https://workspace.internal/redirect"):
            with self.assertRaises(QualityRejected):
                replace(self.runner, workspace_url=url).run(context())
        with self.assertRaises(QualityRejected):
            replace(self.runner, read_secret=lambda: "bad\r\n").run(context())
        self.connect.assert_not_called()
        self.execute.assert_not_called()

    def test_server_binding_mismatch_or_arbitrary_select_cannot_supply_a_success(self):
        for wrong in (dict(runId="other"), dict(ruleSha256="f" * 64), dict(ruleKey="other"), dict(policy="KEEP")):
            self.replies.append((200, resolved(**wrong)))
            with self.assertRaises(QualityRejected):
                self.runner.run(context())
            self.assertEqual(self.calls[-1][1], BASE + "resolve")
        for wrong in (dict(countSql="SELECT * FROM personal"), dict(countSql=SQL + " UNION SELECT 1, 2"),
                      dict(countSql="SELECT 0 AS checked_rows, 0 AS failed_rows"), dict(engine="other")):
            self.send(resolved(**wrong))
            with self.assertRaises(QualityUnavailable):
                self.runner.run(context())
            self.assertEqual(json.loads(self.calls[-1][2])["outcome"], "UNAVAILABLE")
        self.execute.assert_not_called()

    def test_retries_preserve_receipt_bytes_and_do_not_rerun_the_query(self):
        self.replies.extend([(409, {"code": "QUALITY_RUN_NOT_READY"}), (200, resolved()),
                             TimeoutError("lost response"), (503, {}), (200, {"created": False})])
        self.assertEqual(self.runner.run(context()), "PASSED")
        self.assertEqual(self.calls[0], self.calls[1])
        self.assertEqual(self.calls[2:], [self.calls[2]] * 3)
        self.execute.assert_called_once()

    def test_no_following_redirects_or_accepting_uncertain_or_conflicting_receipts(self):
        self.replies.append((307, {"url": "https://untrusted.invalid"}))
        with self.assertRaises(QualityRejected):
            self.runner.run(context())
        self.execute.assert_not_called()
        for response in ((409, {"code": "QUALITY_RECEIPT_CONFLICT"}), (403, {"secret": TOKEN}), (200, {"created": 1})):
            self.replies.extend([(200, resolved()), response])
            with self.assertRaises(QualityRejected) as failure:
                self.runner.run(context())
            self.assertNotIn(TOKEN, str(failure.exception))
        self.replies.extend([(200, resolved()), *[TimeoutError(TOKEN)] * 3])
        with self.assertRaises(QualityUnavailable):
            self.runner.run(context())
        self.assertEqual(len(self.calls), 11)
