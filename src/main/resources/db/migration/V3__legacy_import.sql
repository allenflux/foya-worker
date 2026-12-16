-- A failed or interrupted historical import must never enable a partial scheduler.
CREATE TABLE legacy_import (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    started_at timestamptz NOT NULL DEFAULT now(),
    completed_at timestamptz,
    source_digest text,
    remote_enabled boolean NOT NULL
);
