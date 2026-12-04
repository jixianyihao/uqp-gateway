-- MySQL 8.4: set @source_id, @cid and @resource_account on this collector connection.
-- Each CID must use its own trusted backend account. Poll before ring rollover AND while the
-- thread can still be attributed to that account. Unknown CPU instrumentation yields NULL.
SELECT JSON_OBJECT(
    'source_id', @source_id, 'cid', @cid,
    'query_id', SUBSTRING_INDEX(SUBSTRING(e.SQL_TEXT, 7), '*/', 1),
    'mysql_rows_examined', e.ROWS_EXAMINED, 'output_rows', e.ROWS_SENT,
    'execution_ms', ROUND(e.TIMER_WAIT / 1000000000),
    'cpu_ms', IF(e.CPU_TIME > 0, ROUND(e.CPU_TIME / 1000000000), NULL)
) AS profile
FROM performance_schema.events_statements_history_long e
JOIN performance_schema.threads t ON t.THREAD_ID = e.THREAD_ID
WHERE BINARY t.PROCESSLIST_USER = BINARY @resource_account
  AND t.TYPE = 'FOREGROUND'
  AND (e.NESTING_EVENT_TYPE IS NULL OR e.NESTING_EVENT_TYPE = 'TRANSACTION')
  AND e.EVENT_NAME LIKE 'statement/sql/%'
  AND e.END_EVENT_ID IS NOT NULL
  AND REGEXP_LIKE(e.SQL_TEXT, '^/[*]uqp:[0-9]{8}_[0-9]{6}_[0-9]{5}_([a-z0-9]+x[0-9]+|uqpa[0-9a-f]{64}z[a-z0-9]{1,32}z)[*]/ ', 'c')
  AND @source_id IS NOT NULL AND @cid IS NOT NULL;
