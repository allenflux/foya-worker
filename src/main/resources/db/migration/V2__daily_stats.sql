-- Each insert is one complete day and one durable import checkpoint. JSON preserves
-- exact decimal spelling and ordering from the existing aggregate API.
CREATE TABLE daily_stats (
    revision bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    source_fingerprint text NOT NULL CHECK (source_fingerprint ~ '^[a-f0-9]{64}$'),
    stat_date date NOT NULL,
    fetched_at timestamptz NOT NULL,
    remote_file text COLLATE "C" UNIQUE,
    remote_version bigint CHECK (remote_version >= 0),
    local_digest text UNIQUE CHECK (local_digest ~ '^[a-f0-9]{64}$'),
    payload json NOT NULL CHECK (json_typeof(payload) = 'object'),
    stored_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK ((remote_file IS NULL) = (remote_version IS NULL)),
    CHECK (remote_file IS NULL OR local_digest IS NULL),
    CHECK ((payload ->> 'sourceFingerprint') IS NOT DISTINCT FROM source_fingerprint),
    CHECK ((payload ->> 'date')::date IS NOT DISTINCT FROM stat_date)
);

-- Native pulls always supersede imports. Among imports prefer FluxDrop to
-- pre-FluxDrop files and preserve the exact numeric version and filename order.
CREATE INDEX daily_stats_latest ON daily_stats (
    source_fingerprint, stat_date DESC,
    (remote_file IS NULL AND local_digest IS NULL) DESC,
    remote_version DESC NULLS LAST, remote_file DESC, fetched_at DESC, revision DESC
);

CREATE VIEW current_daily_stats AS
SELECT DISTINCT ON (source_fingerprint, stat_date) source_fingerprint, stat_date, revision, payload
FROM daily_stats
ORDER BY source_fingerprint, stat_date DESC,
         (remote_file IS NULL AND local_digest IS NULL) DESC,
         remote_version DESC NULLS LAST, remote_file DESC, fetched_at DESC, revision DESC;
