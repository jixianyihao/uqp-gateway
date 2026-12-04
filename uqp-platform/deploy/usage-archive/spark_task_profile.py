"""Offline task-level Spark counters from a single, closed Spark 4 event log."""

import json
from collections import defaultdict
from dataclasses import dataclass, field


FIELDS = ("spark_executor_cpu_ms", "spark_task_input_rows", "spark_task_input_bytes")
CONNECT = "org.apache.spark.sql.connect.service.SparkListenerConnectOperation"
LONG_MAX = 2**63 - 1


def number(value):
    return value if type(value) is int and 0 <= value <= LONG_MAX else None


def stage_signature(info):
    # AQE can describe an already materialized shuffle under a different, never submitted stage ID.
    # RDD IDs and their parents are unique within this (single) application.
    rdds = tuple(sorted((r["RDD ID"], tuple(sorted(r["Parent IDs"]))) for r in info["RDD Info"]))
    return (info["Number of Tasks"], rdds) if rdds else None


@dataclass
class Stage:
    owner: str | None
    size: int
    valid: bool = True
    closed: bool = False
    active: dict = field(default_factory=dict)
    finished: set = field(default_factory=set)
    totals: list = field(default_factory=lambda: [0, 0, 0])

    def task(self, event, start):
        info = event["Task Info"]
        index = info["Index"]
        if (self.closed or event["Stage Attempt ID"] != 0 or info["Attempt"] != 0
                or info.get("Speculative") is not False or not 0 <= index < self.size):
            self.valid = False
            return
        if start:
            if index in self.active or index in self.finished:
                self.valid = False
            self.active[index] = info["Task ID"]
            return
        if (self.active.pop(index, None) != info["Task ID"] or index in self.finished
                or event["Task End Reason"].get("Reason") != "Success" or info.get("Failed") is not False
                or info.get("Killed") is not False):
            self.valid = False
        self.finished.add(index)
        metrics = event.get("Task Metrics") or {}
        inputs = metrics.get("Input Metrics") or {}
        counters = [metrics.get("Executor CPU Time"), inputs.get("Records Read"), inputs.get("Bytes Read")]
        for i, raw in enumerate(counters):
            value = number(raw)
            self.totals[i] = self.totals[i] + value if self.totals[i] is not None and value is not None else None

    def close(self, info):
        self.valid &= (not self.closed and not self.active and len(self.finished) == self.size
                       and info["Stage Attempt ID"] == 0 and info["Number of Tasks"] == self.size
                       and not info.get("Failure Reason"))
        self.closed = True
        self.active.clear()
        self.finished.clear()


def task_profiles(lines):
    starts = ends = 0
    version = None
    stages, jobs, signatures = {}, {}, {}
    bad_stages, successful_jobs, finished_ops, bad_ops = set(), set(), set(), set()
    owners, signature_owners, queries, jobs_by_op = (defaultdict(set) for _ in range(4))
    claimed_ops = defaultdict(set)
    accounts = {}

    for line in lines:
        event = json.loads(line)
        kind = event["Event"]
        if ends:
            raise ValueError("events after application end; expected a single original Spark application log")
        if kind in ("SparkListenerJobStart", "SparkListenerStageSubmitted"):
            tags = event.get("Properties", {}).get("spark.job.tags", "").split(",")
            op_tags = [tag for tag in tags if tag.startswith("SparkConnect_OperationTag_")]
            op = op_tags[0] if len(op_tags) == 1 else None
            if len(op_tags) != 1:
                bad_ops.update(op_tags)
            for tag in tags:
                if tag.startswith("SparkConnect_SessionTag_") and "_Tag_uqp-" in tag:
                    claimed_ops[tag.rsplit("_Tag_uqp-", 1)[1]].add(op)
        if kind == "SparkListenerLogStart":
            if version is not None:
                raise ValueError("more than one Spark log header")
            version = event["Spark Version"]
        elif kind == "SparkListenerApplicationStart":
            starts += 1
        elif kind == "SparkListenerApplicationEnd":
            ends += 1
            if event.get("ExitCode", 0) != 0:
                raise ValueError("Spark application ended unsuccessfully")
        elif kind == CONNECT + "Started":
            op = event["jobTag"]
            ids = [tag[4:] for tag in event.get("sparkSessionTags", []) if tag.startswith("uqp-") and tag[4:]]
            if len(ids) != 1:
                bad_ops.add(op)
            for qid in ids:
                if op in queries[qid]:
                    bad_ops.add(op)
                queries[qid].add(op)
            accounts[op] = event["userId"]
        elif kind == CONNECT + "Finished":
            finished_ops.add(event["jobTag"])
        elif kind in (CONNECT + "Failed", CONNECT + "Canceled"):
            bad_ops.add(event["jobTag"])
        elif kind == "SparkListenerJobStart":
            job = event["Job ID"]
            if job in jobs:
                raise ValueError("duplicate job ID in this Spark event log")
            refs = set(event["Stage IDs"])
            jobs[job] = refs
            jobs_by_op[op].add(job)
            for sid in refs:
                owners[sid].add(op)
            for info in event["Stage Infos"]:
                sid, sig = info["Stage ID"], stage_signature(info)
                if info["Stage Attempt ID"] != 0 or (sid in signatures and signatures[sid] != sig):
                    bad_stages.add(sid)
                signatures[sid] = sig
                signature_owners[sig].add(op)
        elif kind == "SparkListenerJobEnd" and event["Job Result"]["Result"] == "JobSucceeded":
            if event["Job ID"] in successful_jobs:
                raise ValueError("duplicate job completion")
            successful_jobs.add(event["Job ID"])
        elif kind == "SparkListenerStageSubmitted":
            info = event["Stage Info"]
            sid = info["Stage ID"]
            if sid in stages or info["Stage Attempt ID"] != 0:
                bad_stages.add(sid)
            owners[sid].add(op)
            stages[sid] = Stage(op, info["Number of Tasks"])
        elif kind in ("SparkListenerTaskStart", "SparkListenerTaskEnd", "SparkListenerStageCompleted"):
            complete = kind == "SparkListenerStageCompleted"
            sid = event["Stage Info"]["Stage ID"] if complete else event["Stage ID"]
            if sid not in stages:
                bad_stages.add(sid)
            elif complete:
                stages[sid].close(event["Stage Info"])
            else:
                stages[sid].task(event, kind == "SparkListenerTaskStart")

    if starts != 1 or ends != 1 or not str(version).startswith("4."):
        raise ValueError("supply one complete Spark 4 application event log including its start and end")
    results = []
    submitted_by_op = defaultdict(set)
    for sid, stage in stages.items():
        submitted_by_op[stage.owner].add(sid)
    for qid, ops in queries.items():
        if len(ops) != 1 or claimed_ops[qid] != ops:
            continue
        op = next(iter(ops))
        job_ids = jobs_by_op[op]
        if op in bad_ops or op not in finished_ops or not job_ids or not job_ids <= successful_jobs:
            continue
        refs = set().union(*(jobs[job] for job in job_ids))
        submitted = submitted_by_op[op]
        if (not submitted or not any(stages[sid].size for sid in submitted) or not submitted <= refs or refs & bad_stages
                or any(owners[sid] != {op} for sid in refs)
                or any(not stages[sid].closed or not stages[sid].valid for sid in submitted)):
            continue
        completed_signatures = {signatures.get(sid) for sid in submitted}
        if any(signatures.get(sid) is None or signatures[sid] not in completed_signatures
               or signature_owners[signatures[sid]] != {op} for sid in refs):
            continue
        values = []
        for i in range(len(FIELDS)):
            parts = [stages[sid].totals[i] for sid in submitted]
            total = None if None in parts else sum(parts)
            if i == 0 and total is not None:
                total = (total + 500_000) // 1_000_000
            values.append(number(total))
        if any(v is not None for v in values):
            results.append((qid, accounts[op], *values))
    return results


def hadoop_lines(spark, uri):
    path = spark._jvm.org.apache.hadoop.fs.Path(uri)
    fs = path.getFileSystem(spark.sparkContext._jsc.hadoopConfiguration())
    if not fs.getFileStatus(path).isFile() or path.getName().endswith(".inprogress"):
        raise ValueError("supply the path to a single closed, uncompressed Spark event log")
    stream = fs.open(path)
    pending = bytearray()
    try:
        while chunk := stream.readNBytes(1024 * 1024):
            lines = bytes(chunk).split(b"\n")
            pending.extend(lines[0])
            if len(lines) > 1:
                yield bytes(pending)
                yield from lines[1:-1]
                pending = bytearray(lines[-1])
        if pending:
            yield bytes(pending)
    finally:
        stream.close()


def enrich_profiles(spark, args):
    from pyspark.sql import functions as F

    rows = task_profiles(hadoop_lines(spark, args.event_log))
    profiles = spark.createDataFrame(rows, "query_id STRING,account STRING," + ",".join(f"{n} BIGINT" for n in FIELDS))
    matches = (spark.table(args.table).filter((F.col("source_id") == args.source_id)
                                              & (F.col("cid") == args.cid) & (F.col("engine") == "SPARK"))
               .select("query_id", "account", "source_id", "cid", "engine").join(profiles, ["query_id", "account"]))
    count = matches.count()
    print(f"Spark task profiles matched: {count}, eligible query IDs in this log: {len(rows)}")
    if not count:
        return
    view = "uqp_spark_task_profile"
    matches.createOrReplaceTempView(view)
    try:
        key = " AND ".join(f"t.{n}=s.{n}" for n in ("source_id", "cid", "engine", "query_id", "account"))
        conflict = " OR ".join(f"t.{n} <> s.{n}" for n in FIELDS)
        missing = " OR ".join(f"(t.{n} IS NULL AND s.{n} IS NOT NULL)" for n in FIELDS)
        assignments = ",".join(f"{n}=coalesce(t.{n},s.{n})" for n in FIELDS)
        spark.sql(f"""MERGE INTO {args.table} t USING {view} s ON {key}
            WHEN MATCHED AND ({conflict}) THEN UPDATE SET spark_executor_cpu_ms =
                CAST(raise_error(concat('conflicting Spark task profile for ',s.query_id)) AS BIGINT)
            WHEN MATCHED AND ({missing}) THEN UPDATE SET {assignments}""")
    finally:
        spark.catalog.dropTempView(view)
