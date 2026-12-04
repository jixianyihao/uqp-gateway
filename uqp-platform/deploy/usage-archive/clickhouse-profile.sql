-- Run on each initiating server for the CID. Export only terminal, initial queries.
SELECT
    {source_id:String} AS source_id,
    {cid:String} AS cid,
    query_id AS backend_query_id,
    read_rows AS processed_input_rows,
    read_bytes AS processed_input_bytes,
    result_rows AS output_rows,
    result_bytes AS output_bytes,
    written_rows,
    written_bytes,
    query_duration_ms AS execution_ms,
    if(mapContains(ProfileEvents, 'UserTimeMicroseconds') AND
       mapContains(ProfileEvents, 'SystemTimeMicroseconds'),
       toUInt64(intDiv(toUInt128(ProfileEvents['UserTimeMicroseconds']) +
                       toUInt128(ProfileEvents['SystemTimeMicroseconds']) + 500, 1000)), NULL) AS cpu_ms
FROM system.query_log
WHERE is_initial_query = 1
  AND type IN ('QueryFinish', 'ExceptionWhileProcessing', 'ExceptionBeforeStart')
  AND event_time_microseconds >= {since:DateTime64(6,'UTC')} AND event_time_microseconds < {until:DateTime64(6,'UTC')}
SETTINGS output_format_json_quote_64bit_integers = 0
FORMAT JSONEachRow
