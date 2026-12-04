-- Set @source_id, @cid, @resource_account, @since and @until on this collector
-- connection. The FE timestamps use its configured time zone; use half-open windows.
-- Doris scan_bytes is the engine's uncompressed scan count (including cache).
SELECT JSON_OBJECT(
    'source_id', @source_id, 'cid', @cid,
    'query_id', REGEXP_EXTRACT(stmt, '^/[*]uqp:([0-9]{8}_[0-9]{6}_[0-9]{5}_([a-z0-9]+x[0-9]+|uqpa[0-9a-f]{64}z[a-z0-9]{1,32}z))[*]/ ', 1),
    'doris_scan_rows', IF(scan_rows >= 0, scan_rows, NULL),
    'doris_scan_bytes', IF(scan_bytes >= 0, scan_bytes, NULL),
    'output_rows', IF(return_rows >= 0, return_rows, NULL),
    'execution_ms', IF(query_time >= 0, query_time, NULL),
    'cpu_ms', IF(cpu_time_ms > 0, cpu_time_ms, NULL)
) AS profile
FROM __internal_schema.audit_log
WHERE user = @resource_account AND time >= @since AND time < @until
  AND is_query = 1 AND is_internal = 0
  AND stmt REGEXP '^/[*]uqp:[0-9]{8}_[0-9]{6}_[0-9]{5}_([a-z0-9]+x[0-9]+|uqpa[0-9a-f]{64}z[a-z0-9]{1,32}z)[*]/ '
  AND @source_id IS NOT NULL AND @cid IS NOT NULL;
