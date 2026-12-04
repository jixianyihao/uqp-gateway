"""Archive immutable query-level CPU totals from the Spark Driver's dedicated Kafka topic."""


KEY = ("source_id", "spark_pool", "account", "query_id")
CPU = "spark_executor_cpu_ms"
VERSION = "uqp.stage-cpu.schema-version"
MESSAGE_SCHEMA = ("schemaVersion INT, recordType STRING, sourceId STRING, sparkPool STRING, account STRING, "
                  "queryId STRING, sparkExecutorCpuMs LONG")


def ensure_cpu_table(spark, table):
    spark.sql(f"""
        CREATE TABLE IF NOT EXISTS {table} (
          query_day STRING NOT NULL, source_id STRING NOT NULL, spark_pool STRING NOT NULL,
          account STRING NOT NULL, query_id STRING NOT NULL, spark_executor_cpu_ms BIGINT)
        USING iceberg PARTITIONED BY (query_day)
        TBLPROPERTIES ('format-version'='2', '{VERSION}'='1')
    """)
    version = spark.sql(f"SHOW TBLPROPERTIES {table} ('{VERSION}')").first()
    if not version or version["value"] != "1":
        raise ValueError(f"{table} is not the UQP Spark stage CPU companion table")


def merge_cpu_batch(batch, batch_id, args):
    from pyspark.sql import functions as F

    spark = batch.sparkSession
    event = batch.select(F.from_json(F.col("value").cast("string"), MESSAGE_SCHEMA).alias("e")).select("e.*")
    valid = ((F.col("schemaVersion") == 1) & (F.col("recordType") == "SPARK_STAGE_CPU")
             & (F.col("sourceId") == args.source_id)
             & (F.col("sparkExecutorCpuMs") >= 0))
    for field in ("queryId", "account", "sparkPool"):
        valid = valid & (F.length(F.trim(F.col(field))) > 0)
    if args.spark_pool is not None:
        valid = valid & (F.col("sparkPool") == args.spark_pool)

    # Adapter IDs start with the query's UTC submission day. Other ID formats all share a single
    # fallback partition. Replays route to the same partition even when Kafka timestamps differ.
    day = F.when(F.col("queryId").rlike("^[0-9]{8}_"), F.substring("queryId", 1, 8)).otherwise("other")
    rows = event.select(F.when(valid, day).alias("query_day"),
                        F.col("sourceId").alias("source_id"), F.col("sparkPool").alias("spark_pool"),
                        "account", F.col("queryId").alias("query_id"), F.col("sparkExecutorCpuMs").alias(CPU)).persist()
    view = "uqp_stage_cpu_incoming"
    try:
        # Static partition predicates let Iceberg skip all untouched history during each MERGE.
        counts = rows.groupBy("query_day").count().collect()
        days = []
        for entry in counts:
            if entry.query_day is None:
                print(f"Spark stage CPU batch {batch_id}: skipped {entry['count']} invalid or out-of-scope records")
            else:
                days.append("'" + entry.query_day + "'")
        if not days:
            return

        # Messages contain totals, never deltas. Identical replays keep the original value.
        # Contradictory totals give a sticky NULL, including when they arrive in separate batches.
        summaries = rows.where(F.col("query_day").isNotNull()).groupBy("query_day", *KEY).agg(
            F.when(F.min(CPU) == F.max(CPU), F.min(CPU)).alias(CPU))
        summaries.createOrReplaceTempView(view)
        match = " AND ".join(f"t.{field}=s.{field}" for field in ("query_day", *KEY))
        spark.sql(f"""
            MERGE INTO {args.table} t USING {view} s
              ON t.query_day IN ({','.join(days)}) AND {match}
            WHEN MATCHED AND t.{CPU} IS NOT NULL AND NOT (t.{CPU} <=> s.{CPU})
              THEN UPDATE SET {CPU}=CAST(NULL AS BIGINT)
            WHEN NOT MATCHED THEN INSERT *
        """)
    finally:
        spark.catalog.dropTempView(view)
        rows.unpersist()
