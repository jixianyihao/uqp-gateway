"""Run the Java planner's contract against small synthetic device cohorts, then verify native receipts."""
import json
from pathlib import Path
import re
import sqlite3
import unittest
from contextlib import closing

from native_ask import _view


FIXTURES = Path(__file__).resolve().parents[2] / "uqp-platform/uqp-workspace/src/test/resources/contracts/terminal-ops.json"


class TerminalOperationsContract(unittest.TestCase):
    def test_planner_queries_and_native_receipts(self):
        with closing(sqlite3.connect(":memory:")) as db:
            # The scalar two-argument IF in Trino returns NULL when its condition is false.
            db.create_function("IF", 2, lambda flag, value: value if flag else None)
            db.executescript("""
                CREATE TABLE device_activation(dt, launch_date, model, device_key);
                INSERT INTO device_activation VALUES
                    ('2026-12-07','2026-12-02','OPPO Find N6','a'),
                    ('2026-12-07','2026-12-02','OPPO Find N6','a'),
                    ('2026-12-13','2026-12-02','OPPO Find N6','b'),
                    ('2026-12-14','2026-12-02','OPPO Find N6','c'),
                    ('2026-12-10','2026-12-01','OPPO Find N5','d'),
                    ('2026-12-11','2026-12-10','其他品牌','e');
                CREATE TABLE app_weekly(week_end, os_build, app, device_key, crashes, anrs);
                INSERT INTO app_weekly VALUES
                    ('2026-12-13','B.31','相机','a',2,0),
                    ('2026-12-13','B.31','相机','a',0,1),
                    ('2026-12-13','B.31','音乐','a',1,1),
                    ('2026-12-13','B.31','相机','b',0,0),
                    ('2026-12-13','B.31','音乐','b',0,0),
                    ('2026-12-13','B.32','相机','c',0,3),
                    ('2026-12-13','B.32','录音','c',0,0),
                    ('2026-12-13','B.32','通讯录','c',0,0),
                    ('2026-12-13','B.32','相册','c',0,0),
                    ('2026-12-13','B.32','浏览器','c',0,0),
                    ('2026-12-06','B.31','音乐','d',0,1);
            """)
            for case in json.loads(FIXTURES.read_text(encoding="utf-8")):
                with self.subTest(question=case["question"]):
                    # Only adapt the catalog prefix and ISO DATE literal syntax to the in-memory engine.
                    sql = re.sub(r"DATE '(\d{4}-\d{2}-\d{2})'", r"'\1'", case["sql"].replace("datalake.terminal_ops.", ""))
                    cursor = db.execute(sql)
                    rows = [list(row) for row in cursor]
                    self.assertEqual(case["rows"], rows)
                    result = dict(columns=[dict(name=d[0]) for d in cursor.description], rows=rows)
                    receipt = dict(analysis=case["analysis"], engineMode="SCHEMA_ENGINE", status="SUCCEEDED",
                                   generatedSql=case["sql"], result=result)
                    self.assertEqual(_view(receipt, case["question"])["result"]["rows"], rows)
