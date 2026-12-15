-- Offline rollback only. Stop all writers and roll back the application first.
-- Archive and remove observations under an approved retention procedure before use.
BEGIN;
LOCK TABLE flyway_schema_history, ws_quality_observation IN ACCESS EXCLUSIVE MODE;
DO $$
BEGIN
    DELETE FROM flyway_schema_history
                   WHERE installed_rank = (SELECT max(installed_rank) FROM flyway_schema_history)
                     AND version = '7' AND script = 'V7__quality_observations.sql' AND success;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Rollback blocked: roll back later migrations first';
    END IF;
    IF EXISTS (SELECT 1 FROM ws_quality_observation) THEN
        RAISE EXCEPTION 'Rollback blocked: quality observations are still present';
    END IF;
END $$;
DROP TABLE ws_quality_observation;
COMMIT;
