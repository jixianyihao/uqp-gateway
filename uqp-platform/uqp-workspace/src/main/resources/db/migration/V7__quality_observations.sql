-- Aggregate receipts only. Scope and retention are inherited from the parent run.
CREATE TABLE ws_quality_observation (
    run_id varchar(40) NOT NULL REFERENCES ws_job_run(id) ON DELETE CASCADE,
    task_key varchar(64) NOT NULL,
    rule_key varchar(64) NOT NULL,
    rule_sha256 varchar(64) NOT NULL CHECK (rule_sha256 ~ '^[0-9a-f]{64}$'),
    attempt integer NOT NULL CHECK (attempt > 0),
    policy varchar(8) NOT NULL CHECK (policy IN ('KEEP','DROP','FAIL')),
    outcome varchar(12) NOT NULL CHECK (outcome IN ('PASSED','VIOLATIONS','BLOCKED','UNAVAILABLE')),
    input_count bigint,
    invalid_count bigint,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (run_id, task_key, rule_key, attempt),
    CHECK ((input_count IS NULL AND invalid_count IS NULL AND outcome IN ('BLOCKED','UNAVAILABLE'))
        OR (input_count IS NOT NULL AND invalid_count IS NOT NULL
            AND input_count >= 0 AND invalid_count BETWEEN 0 AND input_count
            AND ((outcome = 'PASSED' AND invalid_count = 0)
              OR (outcome IN ('VIOLATIONS','BLOCKED') AND invalid_count > 0)))),
    CHECK (outcome <> 'BLOCKED' OR policy = 'FAIL')
);
