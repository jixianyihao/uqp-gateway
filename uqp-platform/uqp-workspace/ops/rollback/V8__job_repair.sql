-- Offline rollback only. Stop all writers and roll back the application first.
-- Archive and remove repair links under an approved retention procedure before use.
BEGIN;
LOCK TABLE flyway_schema_history, ws_job_repair IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    DELETE FROM flyway_schema_history
                   WHERE installed_rank = (SELECT max(installed_rank) FROM flyway_schema_history)
                     AND version = '8' AND script = 'V8__job_repair.sql' AND success;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Rollback blocked: roll back later migrations first';
    END IF;
    IF EXISTS (SELECT 1 FROM ws_job_repair) THEN
        RAISE EXCEPTION 'Rollback blocked: repair links are still present';
    END IF;
END $$;
DROP TABLE ws_job_repair;
COMMIT;
