"""Native A05 source receipts and A06 report templates, without a live Workspace."""
from copy import deepcopy
from hashlib import sha256
import unittest

from metric_report import detect, draft
from workspace import WorkspaceError


DEVICE = "datalake.terminal_ops.device_activation"
WEEK = "datalake.terminal_ops.app_weekly"
WINDOW = "BETWEEN DATE '2024-02-29' AND DATE '2026-12-13'"
BRAND = "LOWER(model) LIKE 'oppo %'"
SUNDAY = "week_end = date_trunc('week', CAST(current_timestamp AT TIME ZONE 'Asia/Shanghai' AS DATE)) - INTERVAL '1' DAY"
DAY = "dt = CAST(current_timestamp AT TIME ZONE 'Asia/Shanghai' AS DATE) - INTERVAL '1' DAY"
TOP = (f"SELECT app, COUNT(DISTINCT device_key) AS active\nFROM {WEEK}\nWHERE week_end {WINDOW}"
       "\nGROUP BY app\nORDER BY active DESC, app LIMIT 5")
APR = ("ROUND(100e0 * COUNT(DISTINCT IF(crashes + anrs > 0, device_key)) / "
       "NULLIF(COUNT(DISTINCT device_key), 0), 2) AS affected_pct")


def activation(keys="model", brand=True, dates=True):
    select = (keys + ", " if keys else "") + "COUNT(DISTINCT device_key) AS activated"
    sql = f"SELECT {select}\nFROM {DEVICE}\nWHERE launch_date = (SELECT MAX(launch_date) FROM {DEVICE}"
    sql += f" WHERE {BRAND}) AND {BRAND}" if brand else ")"
    if dates:
        sql += " AND dt " + WINDOW
    if keys:
        sql += f"\nGROUP BY {keys}\nORDER BY activated DESC, {keys} LIMIT 100"
    return sql


def apr(keys="os_build", dates=True):
    sql = "SELECT " + (keys + ", " if keys else "") + APR + "\nFROM " + WEEK
    if dates:
        sql += "\nWHERE week_end " + WINDOW
    if keys:
        sql += f"\nGROUP BY {keys}\nORDER BY {keys} LIMIT 100"
    return sql


class MetricReportTests(unittest.TestCase):
    def test_daily_preserves_latest_batch_brand_and_ordered_dimensions(self):
        for keys in ("", "model", "dt", "dt, model", "model, dt"):
            for brand in (False, True):
                with self.subTest(keys=keys, brand=brand):
                    original = activation(keys, brand)
                    report = detect(original)
                    self.assertEqual(set(report), {"metric", "title", "period", "formula", "sql", "table", "brand", "groups"})
                    self.assertEqual(report["metric"], "activations")
                    self.assertEqual(report["period"], "日报")
                    self.assertEqual(report["brand"], "oppo" if brand else "")
                    self.assertEqual(report["groups"], keys.split(", ") if keys else [])
                    self.assertEqual(report["sql"], original)
                    self.assertEqual(report["table"], DEVICE)
                    self.assertIn("去重激活设备", report["formula"])
                    job = draft(report, {})
                    self.assertEqual(job["scheduleCron"], "0 8 * * *")
                    self.assertEqual(job["name"], report["title"] + "日报")
                    self.assertEqual(job["maxRetries"], 0)
                    self.assertEqual(len(job["tasks"]), 1)
                    result = job["tasks"][0]["sql"]
                    self.assertEqual(" ".join(result.split()), " ".join(original.replace("dt " + WINDOW, DAY).split()))
                    self.assertEqual(result.count(BRAND), 2 if brand else 0)
                    self.assertEqual(job["tasks"], draft(detect(activation(keys, brand, False)), {})["tasks"])

    def test_weekly_templates_use_last_sunday_even_if_the_job_runs_late(self):
        for keys in ("", "app", "os_build", "app, os_build", "os_build, app"):
            with self.subTest(keys=keys):
                report = detect(apr(keys))
                self.assertEqual(report["metric"], "apr")
                self.assertEqual(report["table"], WEEK)
                self.assertEqual(report["period"], "周报")
                self.assertEqual(report["brand"], "")
                self.assertEqual(report["groups"], keys.split(", ") if keys else [])
                self.assertIn("无响应", report["formula"])
                job = draft(report, {})
                self.assertEqual(job["scheduleCron"], "0 8 * * 1")
                self.assertEqual(job["tasks"][0]["sql"], apr(keys).replace("week_end " + WINDOW, SUNDAY))
                self.assertEqual(job["tasks"], draft(detect(apr(keys, False)), {})["tasks"])
        report = detect(TOP)
        self.assertEqual(report["metric"], "top_apps")
        self.assertEqual(report["groups"], ["app"])
        job = draft(report, {"at": "00:07", "retries": 5, "name": "活跃应用周报"})
        self.assertEqual(job["name"], "活跃应用周报")
        self.assertEqual(job["maxRetries"], 5)
        self.assertEqual(job["scheduleCron"], "7 0 * * 1")
        self.assertEqual(job["tasks"][0]["sql"], TOP.replace("week_end " + WINDOW, SUNDAY))
        undated = TOP.replace("\nWHERE week_end " + WINDOW, "")
        self.assertEqual(draft(detect(undated), {})["tasks"], job["tasks"])

    def test_description_binds_the_original_source_even_after_replacing_calendar_dates(self):
        for sql in (TOP, apr(), activation()):
            original = draft(detect(sql), {})
            revised = draft(detect(sql.replace("2024-02-29", "2024-03-01")), {})
            self.assertEqual(original["tasks"], revised["tasks"])
            self.assertIn(sha256(sql.encode()).hexdigest(), original["description"])
            self.assertNotEqual(original["description"], revised["description"])
            self.assertNotIn(sql, original["description"])

    def test_extra_check_only_counts_rows_and_cannot_change_the_aggregate(self):
        for source, window, invalid in ((TOP, SUNDAY, "app IS NULL"), (apr(), SUNDAY, "anrs < 0"),
                                        (activation(), DAY, "model IS NULL")):
            with self.subTest(source=source):
                report = detect(source)
                original = deepcopy(report)
                spec = {"check": True, "at": "23:59"}
                job = draft(report, spec)
                self.assertEqual(report, original)
                self.assertEqual(spec, {"check": True, "at": "23:59"})
                self.assertEqual(set(job), {"name", "description", "scheduleCron", "timezone", "maxRetries",
                                            "enabled", "tags", "tasks"})
                self.assertIs(job["enabled"], False)
                self.assertEqual(job["timezone"], "Asia/Shanghai")
                self.assertEqual(job["tags"], ["终端维测", "AresClaw"])
                self.assertTrue(job["scheduleCron"].startswith("59 23 "))
                check, result = job["tasks"]
                self.assertEqual(result, draft(report, {})["tasks"][0])
                for task in (check, result):
                    self.assertEqual(set(task), {"name", "sql", "readOnly", "cid", "engine", "catalog"})
                    self.assertIs(task["readOnly"], True)
                    self.assertEqual((task["cid"], task["engine"], task["catalog"]), ("10", "TRINO", "datalake"))
                    self.assertIn(window, task["sql"])
                    self.assertEqual(task["sql"].count(BRAND), source.count(BRAND))
                self.assertTrue(check["sql"].startswith("SELECT COUNT(*) AS invalid_rows\n"))
                self.assertIn("device_key IS NULL", check["sql"])
                self.assertIn(invalid, check["sql"])
                self.assertNotIn("HAVING", check["sql"])

    def test_date_validation_and_whitespace_never_change_quoted_text(self):
        day = WINDOW.replace("2026-12-13", "2024-02-29")
        self.assertEqual(detect(TOP.replace(WINDOW, day))["metric"], "top_apps")
        sql = activation().replace("\n", "\r\n\t  ")
        self.assertEqual(detect(sql)["sql"], sql)
        for bad in (TOP.replace("2024-02-29", "2023-02-29"), TOP.replace("2024-02-29", "2027-01-01"),
                    TOP.replace("2024-02-29", "2024-2-29"), TOP.replace("2024-02-29", "2024-02-29 "),
                    activation().replace("oppo %", "oppo  %"), activation().replace("oppo %", "oppo\t%"),
                    activation().replace("oppo %", "oppo%"), activation().replace("oppo %", "OPPO %", 1)):
            with self.subTest(bad=bad), self.assertRaises(WorkspaceError):
                detect(bad)

    def test_unapproved_source_sql_is_never_carried_into_a_draft(self):
        for bad in (None, [], 1, b"SELECT", "", TOP + ";", TOP + "\n-- private", "/* private */" + TOP,
                    TOP + " UNION SELECT 1", TOP + "; SELECT 1", TOP.replace("WHERE", "WHERE TRUE AND"),
                    TOP.replace("LIMIT 5", "LIMIT 6"), TOP.replace("DESC, app", "DESC"),
                    TOP.replace("week_end", "dt"), TOP.replace("app, COUNT", "os_build, COUNT"),
                    TOP.replace("DISTINCT ", ""), TOP.replace("terminal_ops", "finance"),
                    TOP.replace("datalake.", ""), TOP.replace(WEEK, DEVICE), TOP.replace(" ", " " * 200),
                    activation().replace(f" WHERE {BRAND}", ""), activation().replace(f" AND {BRAND}", ""),
                    activation().replace("MAX", "MIN"), activation().replace(DEVICE, WEEK, 1),
                    activation("model, model"), activation("os_build"), apr("dt"), apr("app, app"),
                    apr().replace("crashes + anrs", "crashes"), apr().replace("100e0", "100"),
                    apr().replace("os_build LIMIT", "affected_pct DESC LIMIT"), f"SELECT COUNT(*) FROM {WEEK}"):
            with self.subTest(bad=bad), self.assertRaises(WorkspaceError) as raised:
                detect(bad)
            self.assertNotIn("private", str(raised.exception))

    def test_rechecks_every_report_field_and_rejects_template_overrides(self):
        report = detect(TOP)
        for change in ({"table": DEVICE}, {"brand": "oppo"}, {"groups": ["os_build"]}, {"metric": "apr"},
                       {"period": "日报"}, {"formula": "另一口径"}, {"title": "另一标题"}, {"sql": apr()},
                       {"sql": TOP + ";"}, {"service": "other"}):
            with self.subTest(change=change), self.assertRaises(WorkspaceError):
                draft(report | change, {})
        for spec in (None, [], {"at": None}, {"at": "24:00"}, {"at": "01:60"}, {"at": "9:00"}, {"at": "０８:００"},
                     {"retries": True}, {"retries": -1}, {"retries": 6}, {"retries": 1.0}, {"check": 1},
                     {"name": None}, {"name": " 作业"}, {"name": "作\n业"}, {"name": "查" * 51}, {"name": "查询;"},
                     {"group": "model"}, {"tasks": []}, {"sql": TOP}, {"enabled": True}, {"scheduleCron": "0 9 * * *"}):
            with self.subTest(spec=spec), self.assertRaises(WorkspaceError):
                draft(report, spec)
        for malformed in (None, [], {}, {"sql": TOP}):
            with self.assertRaises(WorkspaceError):
                draft(malformed, {})


if __name__ == "__main__":
    unittest.main()
