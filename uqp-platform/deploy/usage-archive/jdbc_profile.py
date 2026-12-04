"""Add database-reported counters to existing, unambiguously identified completions."""

PROFILE_FIELDS = {
    "CLICKHOUSE": ("processed_input_rows", "processed_input_bytes", "output_rows", "output_bytes",
                   "written_rows", "written_bytes", "execution_ms", "cpu_ms"),
    "DORIS": ("doris_scan_rows", "doris_scan_bytes", "output_rows", "cpu_ms", "execution_ms"),
    "MYSQL": ("mysql_rows_examined", "output_rows", "cpu_ms", "execution_ms"),
}


def enrich_profiles(spark, args):
    from pyspark.sql import functions as F

    engine = args.engine
    fields = PROFILE_FIELDS[engine]
    id_column = "backend_query_id" if engine == "CLICKHOUSE" else "query_id"
    schema = f"source_id STRING, cid STRING, {id_column} STRING, " + ", ".join(
        f"{name} BIGINT" for name in fields)
    profiles = spark.read.schema(schema).option("mode", "FAILFAST").json(args.input)
    invalid = (~F.col("source_id").eqNullSafe(F.lit(args.source_id))
               | ~F.col("cid").eqNullSafe(F.lit(args.cid))
               | (F.length(F.trim(F.coalesce(F.col(id_column), F.lit("")))) == 0))
    for field in fields:
        invalid = invalid | (F.coalesce(F.col(field), F.lit(0)) < 0)
    if not profiles.filter(invalid).isEmpty():
        raise ValueError(f"invalid counter or source/CID/query ID in {engine} profile export")

    aggregates = []
    for name in fields:
        low, high = F.min(name), F.max(name)
        error = F.concat_ws(" ", F.lit(f"conflicting {engine} {name} for query"), F.col(id_column))
        aggregates.append(F.when(low.eqNullSafe(high), low).otherwise(F.raise_error(error)).alias(name))
    profiles = profiles.groupBy(id_column).agg(*aggregates)
    keys = ["source_id", "cid", "engine", "query_id"]
    if id_column != "query_id":
        keys.append(id_column)
    target = spark.table(args.table).filter(
        (F.col("source_id") == args.source_id) & (F.col("cid") == args.cid)
        & (F.col("engine") == engine) & F.col(id_column).isNotNull())
    if engine in ("DORIS", "MYSQL"):
        target = target.filter(F.col("jdbc_trace_id") == F.col("query_id"))
    target = target.select(*keys)
    joined = profiles.join(target, id_column, "left").persist()
    view = "uqp_matched_jdbc_profiles"
    try:
        ambiguous = joined.groupBy(id_column).count().filter("count > 1").select(id_column).take(1)
        if ambiguous:
            raise ValueError(f"multiple platform completions refer to {engine} query {ambiguous[0][0]}")
        matched = joined.filter(F.col("source_id").isNotNull())
        matched_count = matched.count()
        print(f"{engine} profile IDs matched: {matched_count}, unmatched: {joined.count() - matched_count}")
        if matched_count == 0:
            return
        matched.createOrReplaceTempView(view)
        match = " AND ".join(f"t.{name} = s.{name}" for name in keys)
        conflict = " OR ".join(f"t.{name} <> s.{name}" for name in fields)
        missing = " OR ".join(f"(t.{name} IS NULL AND s.{name} IS NOT NULL)" for name in fields)
        assignments = ", ".join(f"{name}=coalesce(t.{name},s.{name})" for name in fields)
        spark.sql(f"""
            MERGE INTO {args.table} t USING {view} s ON {match}
            WHEN MATCHED AND ({conflict}) THEN UPDATE SET cpu_ms =
                CAST(raise_error(concat('conflicting {engine} profile for ',s.{id_column})) AS BIGINT)
            WHEN MATCHED AND ({missing}) THEN UPDATE SET {assignments}
        """)
    finally:
        joined.unpersist()
        spark.catalog.dropTempView(view)
