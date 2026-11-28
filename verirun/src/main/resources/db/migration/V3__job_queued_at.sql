ALTER TABLE simulation_jobs
    ADD COLUMN queued_at TIMESTAMP(6) WITH TIME ZONE;

UPDATE simulation_jobs
SET queued_at = created_at;

ALTER TABLE simulation_jobs
    ALTER COLUMN queued_at SET NOT NULL;

CREATE INDEX idx_simulation_jobs_status_queued_at
    ON simulation_jobs (status, queued_at);
