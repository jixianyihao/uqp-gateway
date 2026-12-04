import copy
import json
import unittest

from spark_task_profile import CONNECT, task_profiles


QID = "20261204_043243_00001_dbag1x0"
OP = "SparkConnect_OperationTag_User_alice_Session_1_Operation_2"


def app():
    tags = {"spark.job.tags": OP + ",SparkConnect_SessionTag_User_alice_Session_1_Tag_uqp-" + QID}
    info = {"Stage ID": 0, "Stage Attempt ID": 0, "Number of Tasks": 1,
            "RDD Info": [{"RDD ID": 3, "Parent IDs": [1]}]}
    task = {"Task ID": 50, "Index": 0, "Attempt": 0, "Speculative": False, "Failed": False, "Killed": False}
    return [
        {"Event": "SparkListenerLogStart", "Spark Version": "4.0.5"},
        {"Event": "SparkListenerApplicationStart", "App ID": "app"},
        {"Event": CONNECT + "Started", "jobTag": OP, "userId": "alice", "sparkSessionTags": ["uqp-" + QID]},
        {"Event": "SparkListenerJobStart", "Job ID": 0, "Properties": tags, "Stage IDs": [0], "Stage Infos": [info]},
        {"Event": "SparkListenerStageSubmitted", "Stage Info": info, "Properties": tags},
        {"Event": "SparkListenerTaskStart", "Stage ID": 0, "Stage Attempt ID": 0, "Task Info": task},
        {"Event": "SparkListenerTaskEnd", "Stage ID": 0, "Stage Attempt ID": 0, "Task Info": task,
         "Task End Reason": {"Reason": "Success"},
         "Task Metrics": {"Executor CPU Time": 2_500_000, "Input Metrics": {"Records Read": 0, "Bytes Read": 16}}},
        {"Event": "SparkListenerStageCompleted", "Stage Info": info},
        {"Event": "SparkListenerJobEnd", "Job ID": 0, "Job Result": {"Result": "JobSucceeded"}},
        {"Event": CONNECT + "Finished", "jobTag": OP},
        {"Event": "SparkListenerApplicationEnd", "ExitCode": 0},
    ]


def profiles(events):
    return task_profiles(map(json.dumps, events))


class SparkTaskProfileTest(unittest.TestCase):
    def test_cpu_converts_once_and_zero_input_is_distinct_from_missing(self):
        events = app()
        self.assertEqual([(QID, "alice", 3, 0, 16)], profiles(events))
        del events[6]["Task Metrics"]["Input Metrics"]["Records Read"]
        self.assertEqual([(QID, "alice", 3, None, 16)], profiles(events))

    def test_missing_tasks_retry_speculation_or_unsuccessful_lifecycle_do_not_charge(self):
        for mutation in ("missing-start", "missing-end", "retry", "speculation", "duplicate",
                         "failed-stage", "failed-job", "failed-op", "missing-tag", "foreign-operation"):
            events = app()
            if mutation == "missing-start":
                del events[5]
            elif mutation == "missing-end":
                del events[6]
            elif mutation == "retry":
                events[6]["Stage Attempt ID"] = 1
            elif mutation == "speculation":
                events[6]["Task Info"]["Speculative"] = True
            elif mutation == "duplicate":
                events.insert(7, events[6])
            elif mutation == "failed-stage":
                events[7]["Stage Info"]["Failure Reason"] = "failed"
            elif mutation == "failed-job":
                events[8]["Job Result"]["Result"] = "JobFailed"
            elif mutation == "failed-op":
                events[9]["Event"] = CONNECT + "Failed"
            elif mutation == "missing-tag":
                events[3]["Properties"] = {"spark.job.tags": "SparkConnect_SessionTag_User_alice_Session_1_Tag_uqp-" + QID}
            else:
                events.insert(9, {**events[3], "Job ID": 2, "Properties": {}})
            with self.subTest(mutation=mutation):
                self.assertEqual([], profiles(events))

    def test_skipped_shuffle_must_be_materialized_by_the_same_operation(self):
        events = app()
        alias = {**events[4]["Stage Info"], "Stage ID": 2}
        events[3]["Stage IDs"].append(2)
        events[3]["Stage Infos"].append(alias)
        self.assertEqual([(QID, "alice", 3, 0, 16)], profiles(events))
        alias["RDD Info"] = [{"RDD ID": 9, "Parent IDs": [4]}]
        self.assertEqual([], profiles(events))

    def test_reused_platform_tag_requires_unique_connect_operation(self):
        events = app()
        duplicate = copy.deepcopy(events[2])
        duplicate["jobTag"] += "2"
        events.insert(3, duplicate)
        self.assertEqual([], profiles(events))

    def test_complete_application_is_required(self):
        for events in (app()[:-1], app() + app()):
            with self.assertRaises(ValueError):
                profiles(events)
