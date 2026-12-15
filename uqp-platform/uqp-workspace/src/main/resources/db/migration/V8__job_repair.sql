CREATE TABLE ws_job_repair (
    repair_run_id varchar(40) PRIMARY KEY REFERENCES ws_job_run(id) ON DELETE CASCADE,
    source_run_id varchar(40) NOT NULL REFERENCES ws_job_run(id) ON DELETE CASCADE,
    request_key uuid NOT NULL,
    request_sha256 varchar(64) NOT NULL CHECK (request_sha256 ~ '^[0-9a-f]{64}$'),
    selected_keys jsonb NOT NULL,
    effective_keys jsonb NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CHECK (repair_run_id <> source_run_id),
    CHECK (jsonb_typeof(selected_keys) = 'array' AND jsonb_array_length(selected_keys) > 0),
    CHECK (jsonb_typeof(effective_keys) = 'array' AND jsonb_array_length(effective_keys) > 0),
    CHECK (effective_keys @> selected_keys),
    UNIQUE (source_run_id, request_key)
);
