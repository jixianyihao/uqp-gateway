-- Spark SQL. Substitute the two qualified table names and use this SELECT in a reporting view.
-- The completion owns tenant, CID, account and pool. Legacy offline CPU, including zero, is preserved.
SELECT h.* EXCEPT (spark_executor_cpu_ms),
       COALESCE(h.spark_executor_cpu_ms, p.spark_executor_cpu_ms) AS spark_executor_cpu_ms
FROM ${history_table} h
LEFT JOIN ${cpu_table} p
  ON h.engine = 'SPARK'
 AND h.source_id = p.source_id
 AND h.spark_pool = p.spark_pool
 AND h.account = p.account
 AND h.query_id = p.query_id
 AND p.query_day = CASE WHEN h.query_id RLIKE '^[0-9]{8}_' THEN substring(h.query_id, 1, 8) ELSE 'other' END
