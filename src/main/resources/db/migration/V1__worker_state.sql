-- json preserves key order and decimal spelling in imported configurations.
CREATE TABLE worker_state (
    name text PRIMARY KEY CHECK (name IN (
        'config.json', 'telegram-directory.json', 'deliveries.json',
        'hourly-error-deliveries.json', 'hourly-pending-deliveries.json'
    )),
    payload json NOT NULL CHECK (json_typeof(payload) = 'object'),
    revision bigint NOT NULL DEFAULT 1 CHECK (revision > 0),
    updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);
