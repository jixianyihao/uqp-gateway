"""Archive Kafka completions and authoritative JSONL repairs into an Iceberg usage ledger."""

import argparse
import hashlib
import json
import logging
import os
import posixpath
import re
import uuid
from pathlib import Path
from urllib.parse import urlsplit

from usage_events import RESOURCE_FIELDS

LOG = logging.getLogger("uqp.usage_archive")

KEY = ("source_id", "engine", "query_id")
NEW_COLUMNS = {"entry": "STRING", "backend_query_id": "STRING", "jdbc_trace_id": "STRING",
               **dict.fromkeys(RESOURCE_FIELDS, "BIGINT")}
FIELDS = {
    "source_id": "STRING", "engine": "STRING", "query_id": "STRING",
    "tenant": "STRING", "cid": "STRING", "account": "STRING",
    "resource_group": "STRING", "spark_pool": "STRING", "state": "STRING",
    "meter": "STRING", "usage_ms": "BIGINT", "ended_at": "TIMESTAMP", **NEW_COLUMNS,
}
RELAXED = ("resource_group", "meter", "usage_ms")
OPTIONAL = {"tenant", "cid", "spark_pool", "state", *RELAXED, *NEW_COLUMNS}
SCHEMA = ", ".join(f"{name} {kind}" for name, kind in FIELDS.items())
ARCHIVE_VERSION = "uqp.usage.schema-version"
JDBC_ENGINES = ("MYSQL", "DORIS", "CLICKHOUSE")


def table_name(value):
    parts = value.split(".")
    parts = [part[1:-1] if part.startswith("`") and part.endswith("`") else part for part in parts]
    if len(parts) != 3 or any(not re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]*", p) for p in parts):
        raise argparse.ArgumentTypeError("supply catalog.namespace.table using SQL identifiers")
    return ".".join(f"`{p}`" for p in parts)


def checkpoint_root(value):
    """Compare qualified Hadoop paths before starting either independent writer."""
    uri = urlsplit(value)
    # Local absolute paths and their file: form address the same checkpoint.
    authority = uri.netloc.lower()
    path = posixpath.normpath(uri.path).rstrip("/") + "/"
    return (uri.scheme.lower() or "file", authority, path)


def parse_args(argv=None):
    shared = argparse.ArgumentParser(add_help=False)
    shared.add_argument("--table", required=True, type=table_name)
    shared.add_argument("--source-id", required=True, help="stable identity of the producing deployment")
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_subparsers(dest="mode", required=True)
    broker = argparse.ArgumentParser(add_help=False)
    broker.add_argument("--bootstrap-servers", required=True)
    broker.add_argument("--checkpoint", required=True, help="persistent Spark checkpoint URI")
    broker.add_argument("--max-offsets", type=int, default=100000, help="Kafka offsets per microbatch")
    broker.add_argument("--kafka-options", type=Path, help="mounted JSON with Kafka security options")
    kafka = modes.add_parser("kafka", parents=[shared, broker], help="process available records and exit")
    kafka.add_argument("--topics", default="uqp-audit-trino,uqp-audit-adapter")
    kafka.add_argument("--max-files", type=int, default=1000, help="repair files per microbatch")
    kafka.add_argument("--reconcile-dir", help="also consume immutable native completion JSONL files")
    kafka.add_argument("--quarantine-malformed", action="store_true",
                       help="skip and count malformed completion records instead of failing the batch")
    kafka.add_argument("--profile-plan", type=Path, default=os.getenv("UQP_ARCHIVE_PROFILE_PLAN") or None,
                       help="mounted JSON list of engine profiles to apply after consuming available events")
    kafka.add_argument("--stage-cpu-table", type=table_name, default=os.getenv("UQP_STAGE_CPU_TABLE") or None,
                       help="optional companion Iceberg table for Spark stage CPU")
    kafka.add_argument("--stage-cpu-checkpoint", default=os.getenv("UQP_STAGE_CPU_CHECKPOINT") or None)
    kafka.add_argument("--stage-cpu-topic", default=os.getenv("UQP_STAGE_CPU_TOPIC") or "uqp-spark-stage-cpu")
    kafka.add_argument("--stage-cpu-pool", default=os.getenv("UQP_STAGE_CPU_POOL") or None)
    cpu = modes.add_parser("spark-stage-cpu", parents=[shared, broker],
                           help="consume only Driver CPU summaries into the specified companion table")
    cpu.add_argument("--topic", dest="topics", default="uqp-spark-stage-cpu")
    cpu.add_argument("--spark-pool", help="only accept this configured pool on its dedicated topic")
    cpu.set_defaults(reconcile_dir=None)
    repair = modes.add_parser("reconcile", parents=[shared], help="offline repair with the regular writer stopped")
    repair.add_argument("--input", required=True, help="native completion JSONL file or directory")
    repair.add_argument("--quarantine-malformed", action="store_true",
                        help="skip and count malformed completion records instead of failing the batch")
    profile = argparse.ArgumentParser(parents=[shared], add_help=False)
    profile.add_argument("--cid", required=True, help="data source CID matching the engine log")
    jdbc = modes.add_parser("jdbc-profile", parents=[profile], help="enrich JDBC queries from engine profiles")
    jdbc.add_argument("--engine", required=True, choices=JDBC_ENGINES)
    jdbc.add_argument("--input", required=True, help="exported engine profiles as JSONL")
    tasks = modes.add_parser("spark-task-profile", parents=[profile], help="enrich Spark queries from task metrics")
    tasks.add_argument("--event-log", required=True, help="one completed application's uncompressed JSON event log")
    args = parser.parse_args(argv)
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]{0,127}", args.source_id):
        parser.error("--source-id must be a stable label of 1 to 128 ASCII letters, digits, dots, dashes or underscores")
    if args.mode in ("kafka", "spark-stage-cpu") and args.max_offsets <= 0:
        parser.error("--max-offsets must be positive")
    if args.mode == "kafka" and args.max_files <= 0:
        parser.error("--max-files must be positive")
    if args.mode == "kafka":
        if bool(args.stage_cpu_table) != bool(args.stage_cpu_checkpoint):
            parser.error("stage CPU requires both a companion table and its own checkpoint")
        if args.stage_cpu_table:
            if args.table.lower() == args.stage_cpu_table.lower():
                parser.error("stage CPU and usage history require different tables")
            main_root, cpu_root = (checkpoint_root(p) for p in (args.checkpoint, args.stage_cpu_checkpoint))
            if main_root[:2] == cpu_root[:2] and (main_root[2].startswith(cpu_root[2])
                                                  or cpu_root[2].startswith(main_root[2])):
                parser.error("stage CPU and usage history require disjoint checkpoints")
            if args.stage_cpu_topic in {t.strip() for t in args.topics.split(",")}:
                parser.error("stage CPU requires a dedicated Kafka topic")
    if args.mode == "spark-stage-cpu" or (args.mode == "kafka" and args.stage_cpu_table):
        topic = args.topics if args.mode == "spark-stage-cpu" else args.stage_cpu_topic
        if not re.fullmatch(r"[A-Za-z0-9._-]{1,249}", topic) or topic in (".", ".."):
            parser.error("stage CPU requires a single valid Kafka topic name")
    return args


def kafka_security(path):
    if path is None:
        return {}
    options = json.loads(path.read_text(encoding="utf-8-sig"))
    if not isinstance(options, dict) or not all(
        isinstance(value, str) and key.startswith(("kafka.ssl.", "kafka.sasl.", "kafka.security."))
        for key, value in options.items()
    ):
        raise ValueError("Kafka options must be string-valued kafka.ssl.*, kafka.sasl.* or kafka.security.*")
    return options


def checkpoint_identity(args):
    # Retain no credentials or endpoint/path literals in the checkpoint marker.
    def digest(text):
        return hashlib.sha256(text.encode("utf-8")).hexdigest()

    identity = {
        "version": 1,
        "source_id": args.source_id,
        "table": args.table,
        "topics": sorted({part.strip() for part in args.topics.split(",")}),
        "bootstrap_sha256": digest(",".join(sorted(part.strip() for part in args.bootstrap_servers.split(",")))),
        "reconcile_dir_sha256": digest(args.reconcile_dir.rstrip("/")) if args.reconcile_dir else None,
    }
    if args.mode == "spark-stage-cpu":
        identity.update(mode=args.mode, spark_pool=args.spark_pool)
    return identity


def bind_checkpoint(spark, args):
    path = spark._jvm.org.apache.hadoop.fs.Path
    root = path(args.checkpoint)
    fs = root.getFileSystem(spark.sparkContext._jsc.hadoopConfiguration())
    marker = path(root, "_uqp_archive_identity.json")
    identity = checkpoint_identity(args)
    if fs.exists(marker):
        stream = fs.open(marker)
        try:
            stored = spark._jvm.org.apache.commons.io.IOUtils.toString(
                stream, spark._jvm.java.nio.charset.StandardCharsets.UTF_8)
        finally:
            stream.close()
        if json.loads(stored) != identity:
            raise ValueError("archive source or target differs from checkpoint; use matching settings or a fresh checkpoint")
        return
    if fs.exists(root) and len(fs.listStatus(root)):
        raise ValueError("existing nonempty checkpoint has no archive identity; use a fresh checkpoint")
    if not fs.mkdirs(root):
        raise OSError("cannot create archive checkpoint directory")
    payload = bytearray((json.dumps(identity, sort_keys=True) + "\n").encode("utf-8"))
    temp = path(root, f"._uqp_archive_identity.{uuid.uuid4().hex}.tmp")
    try:
        out = fs.create(temp, False)
        try:
            out.write(payload)
        finally:
            out.close()
        if not fs.rename(temp, marker):
            raise OSError("cannot commit archive identity marker")
    except Exception:
        try:
            if fs.exists(temp):
                fs.delete(temp, False)
        except Exception:
            pass
        raise


def ensure_table(spark, table):
    columns = ", ".join(
        f"{name} {kind}" + ("" if name in OPTIONAL else " NOT NULL")
        for name, kind in FIELDS.items()
    )
    spark.sql(
        f"CREATE TABLE IF NOT EXISTS {table} ({columns}) USING iceberg "
        f"PARTITIONED BY (days(ended_at)) TBLPROPERTIES ('format-version'='2', '{ARCHIVE_VERSION}'='2')"
    )
    row = spark.sql(f"SHOW TBLPROPERTIES {table} ('{ARCHIVE_VERSION}')").first()
    version = row["value"] if row else None
    if version == "2":
        return
    if version != "1":
        raise ValueError(f"{table} does not have a supported UQP usage archive version")

    # Each Iceberg DDL is atomic. A failed migration retains v1 until every column is ready.
    existing = {field.name: field for field in spark.table(table).schema}
    additions = []
    for name, kind in FIELDS.items():
        field = existing.get(name)
        if field is None and name in NEW_COLUMNS:
            additions.append(f"{name} {kind}")
        elif field is None or field.dataType.simpleString() != kind.lower():
            raise ValueError(f"unexpected schema for {table}.{name}; expected {kind}")
        elif name in NEW_COLUMNS and not field.nullable:
            raise ValueError(f"{table}.{name} must allow NULL for unreported measurements")
    if additions:
        spark.sql(f"ALTER TABLE {table} ADD COLUMNS ({', '.join(additions)})")
    for name in RELAXED:
        if not existing[name].nullable:
            spark.sql(f"ALTER TABLE {table} ALTER COLUMN {name} DROP NOT NULL")
    spark.sql(f"ALTER TABLE {table} SET TBLPROPERTIES ('{ARCHIVE_VERSION}'='2')")


def normalize_records(records, source_id, quarantine_malformed=False, malformed_counter=None):
    from usage_events import normalize_event

    for record in records:
        try:
            event = normalize_event(record.value, record.timestamp_ms)
            if event is not None:
                event["source_id"] = source_id
                yield tuple(event[name] for name in FIELDS)
        except (KeyError, TypeError, ValueError) as exc:
            if quarantine_malformed:
                # Report only the retrievable position and error summary, never raw SQL or event payloads.
                LOG.warning("Quarantining malformed completion at %s: %s", record.location, exc)
                if malformed_counter is not None:
                    malformed_counter.add(1)
                continue
            # Report a retrievable source position without logging the original SQL or event.
            raise ValueError(f"unusable completion at {record.location}: {exc}") from exc


def merge_rows(batch, source_id, table, quarantine_malformed=False):
    from pyspark.sql import functions as F

    spark = batch.sparkSession
    malformed = spark.sparkContext.accumulator(0) if quarantine_malformed else None

    def normalize_partition(records):
        return normalize_records(records, source_id, quarantine_malformed=quarantine_malformed, malformed_counter=malformed)

    rows = spark.createDataFrame(batch.rdd.mapPartitions(normalize_partition), SCHEMA)
    attributes = [name for name in FIELDS if name not in KEY]
    # A legacy missing dimension can be supplied by another copy; two different non-null
    # values must never produce an arbitrary winner (within or across microbatches).
    summaries = []
    for name in attributes:
        low, high = F.min(name), F.max(name)
        message = F.concat_ws(" ", F.lit(f"conflicting archived {name} for"), *KEY)
        summaries.append(F.when(low.eqNullSafe(high), low).otherwise(F.raise_error(message)).alias(name))
    source = rows.groupBy(*KEY).agg(*summaries).persist()
    view = "uqp_archive_incoming"
    try:
        if source.isEmpty():
            return
        source.createOrReplaceTempView(view)
        match = " AND ".join(f"t.{name} = s.{name}" for name in KEY)
        conflicts = {name: f"(t.{name} IS NOT NULL AND s.{name} IS NOT NULL AND t.{name} <> s.{name})"
                     for name in attributes}
        conflict = " OR ".join(conflicts.values())
        field = "CASE " + " ".join(f"WHEN {test} THEN '{name}'" for name, test in conflicts.items()) + " END"
        missing = " OR ".join(f"(t.{name} IS NULL AND s.{name} IS NOT NULL)" for name in sorted(OPTIONAL))
        enrich = ", ".join(f"{name}=COALESCE(t.{name},s.{name})" for name in sorted(OPTIONAL))
        columns = ", ".join(FIELDS)
        values = ", ".join(f"s.{name}" for name in FIELDS)
        spark.sql(f"""
            MERGE INTO {table} t USING {view} s ON {match}
            WHEN MATCHED AND ({conflict}) THEN UPDATE SET usage_ms =
              CAST(raise_error(concat_ws(' ', 'conflicting completion for', s.source_id, s.engine, s.query_id, {field})) AS BIGINT)
            WHEN MATCHED AND ({missing}) THEN UPDATE SET {enrich}
            WHEN NOT MATCHED THEN INSERT ({columns}) VALUES ({values})
        """)
    finally:
        if malformed is not None and malformed.value > 0:
            LOG.warning("Quarantined %d malformed completion record(s) in batch for %s", malformed.value, table)
        source.unpersist()
        spark.catalog.dropTempView(view)


def jsonl_source(reader, path):
    from pyspark.sql import functions as F

    return (reader.format("text").schema("value STRING").load(path)
            .select("value", F.lit(None).cast("long").alias("timestamp_ms"),
                    F.input_file_name().alias("location")))


def kafka_records(spark, args, group_prefix="uqp-history"):
    return (spark.readStream.format("kafka").options(**kafka_security(args.kafka_options))
             .option("kafka.bootstrap.servers", args.bootstrap_servers)
             .option("subscribe", args.topics)
             .option("groupIdPrefix", group_prefix)
             .option("startingOffsets", "earliest")
             .option("failOnDataLoss", "true")
             .option("maxOffsetsPerTrigger", args.max_offsets).load())


def archive_available(spark, args):
    from pyspark.sql import functions as F

    incoming = kafka_records(spark, args).select(
        "value", F.unix_millis("timestamp").alias("timestamp_ms"),
        F.concat_ws("/", "topic", F.col("partition").cast("string"), F.col("offset").cast("string")).alias("location"),
    )
    if args.reconcile_dir:
        # With a bounded file batch, latestFirst disables Spark's file-age cutoff.
        # An old object copied with its original modification time must still be repaired.
        reader = spark.readStream.option("maxFilesPerTrigger", args.max_files).option("latestFirst", "true")
        files = jsonl_source(reader, args.reconcile_dir)
        incoming = incoming.unionByName(files.withColumn("value", F.encode("value", "UTF-8")))

    def write_batch(batch, _batch_id):
        merge_rows(batch, args.source_id, args.table,
                   quarantine_malformed=getattr(args, "quarantine_malformed", False))

    consume_available(incoming, args.checkpoint, write_batch)


def consume_available(incoming, checkpoint, write_batch):
    query = (incoming.writeStream.trigger(availableNow=True).option("checkpointLocation", checkpoint)
             .foreachBatch(write_batch).start())
    try:
        query.awaitTermination()
    finally:
        if query.isActive:
            query.stop()


def load_profile_plan(args):
    if args.profile_plan is None:
        return []
    try:
        entries = json.loads(args.profile_plan.read_text(encoding="utf-8-sig"))
    except (OSError, UnicodeError, json.JSONDecodeError) as exc:
        raise ValueError(f"cannot read profile plan {args.profile_plan}: {exc}") from exc
    if not isinstance(entries, list):
        raise ValueError("profile plan must be a JSON array")
    profiles = []
    for index, entry in enumerate(entries, 1):
        if not isinstance(entry, dict) or set(entry) != {"engine", "cid", "input"}:
            raise ValueError(f"profile plan entry {index} must contain exactly engine, cid and input")
        if not all(isinstance(value, str) and value.strip() and value == value.strip() for value in entry.values()):
            raise ValueError(f"profile plan entry {index} requires nonblank strings without surrounding whitespace")
        engine = entry["engine"]
        if engine not in (*JDBC_ENGINES, "SPARK"):
            raise ValueError(f"unsupported engine in profile plan entry {index}; expected MYSQL, DORIS, CLICKHOUSE or SPARK")
        profile = argparse.Namespace(source_id=args.source_id, table=args.table, cid=entry["cid"], engine=engine)
        if engine == "SPARK":
            profile.mode = "spark-task-profile"
            profile.event_log = entry["input"]
        else:
            profile.mode = "jdbc-profile"
            profile.input = entry["input"]
        profiles.append(profile)
    return profiles


def run_profile(spark, args):
    if args.mode == "jdbc-profile":
        from jdbc_profile import enrich_profiles
    else:
        from spark_task_profile import enrich_profiles
    enrich_profiles(spark, args)


def run_available(spark, args):
    profiles = load_profile_plan(args)
    bind_checkpoint(spark, args)
    ensure_table(spark, args.table)
    archive_available(spark, args)
    if args.stage_cpu_table:
        cpu = argparse.Namespace(**vars(args))
        cpu.mode, cpu.table = "spark-stage-cpu", args.stage_cpu_table
        cpu.checkpoint, cpu.topics = args.stage_cpu_checkpoint, args.stage_cpu_topic
        cpu.reconcile_dir, cpu.spark_pool = None, args.stage_cpu_pool
        run_stage_cpu(spark, cpu)
    for index, profile in enumerate(profiles, 1):
        try:
            # Streaming foreachBatch commits in another Spark session. Inspect its latest snapshot.
            spark.catalog.refreshTable(args.table)
            run_profile(spark, profile)
        except Exception as exc:
            raise RuntimeError(f"profile plan entry {index} ({profile.engine}, CID {profile.cid}) failed "
                               "after archive consumption completed") from exc


def run_stage_cpu(spark, args):
    from stage_cpu import ensure_cpu_table, merge_cpu_batch

    ensure_cpu_table(spark, args.table)
    bind_checkpoint(spark, args)
    consume_available(kafka_records(spark, args, "uqp-stage-cpu"), args.checkpoint,
                      lambda batch, batch_id: merge_cpu_batch(batch, batch_id, args))


def stage_cpu_history_sql(history_table, cpu_table):
    """Spark SQL for history with live CPU. Inputs are qualified catalog.schema.table names."""
    sql = Path(__file__).with_name("spark-stage-cpu-history.sql").read_text(encoding="utf-8")
    return sql.replace("${history_table}", table_name(history_table)).replace("${cpu_table}", table_name(cpu_table))


def main(argv=None):
    args = parse_args(argv)
    from pyspark.sql import SparkSession

    spark = (SparkSession.builder.appName("uqp-usage-archive")
             .config("spark.sql.session.timeZone", "UTC")
             .config("spark.sql.timestampType", "TIMESTAMP_LTZ").getOrCreate())
    try:
        if args.mode == "kafka":
            run_available(spark, args)
        elif args.mode == "spark-stage-cpu":
            run_stage_cpu(spark, args)
        else:
            ensure_table(spark, args.table)
            if args.mode == "reconcile":
                merge_rows(jsonl_source(spark.read, args.input), args.source_id, args.table,
                           quarantine_malformed=getattr(args, "quarantine_malformed", False))
            else:
                run_profile(spark, args)
    finally:
        spark.stop()


if __name__ == "__main__":
    main()
