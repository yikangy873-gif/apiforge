-- Durable business-call admission. Unknown records and completed keys never expire or get reused.
CREATE TABLE ly_invocation_idempotency_budget (
    id integer PRIMARY KEY CHECK (id = 1),
    max_records integer NOT NULL CHECK (max_records BETWEEN 1 AND 1000000),
    max_stored_bytes bigint NOT NULL CHECK (max_stored_bytes >= 1024),
    max_response_bytes integer NOT NULL CHECK (max_response_bytes BETWEEN 1 AND 16777216),
    record_count integer NOT NULL DEFAULT 0 CHECK (record_count >= 0 AND record_count <= max_records),
    reserved_bytes bigint NOT NULL DEFAULT 0 CHECK (reserved_bytes >= 0 AND reserved_bytes <= max_stored_bytes)
);

CREATE TABLE ly_invocation_idempotency (
    scope_hash varchar(64) NOT NULL CHECK (scope_hash ~ '^[0-9a-f]{64}$'),
    key_hash varchar(64) NOT NULL CHECK (key_hash ~ '^[0-9a-f]{64}$'),
    fingerprint_hash varchar(64) NOT NULL CHECK (fingerprint_hash ~ '^[0-9a-f]{64}$'),
    owner uuid NOT NULL,
    budget_id integer NOT NULL DEFAULT 1 REFERENCES ly_invocation_idempotency_budget(id) CHECK (budget_id = 1),
    state varchar(16) NOT NULL CHECK (state IN ('unknown', 'completed')),
    created_at bigint NOT NULL CHECK (created_at > 0),
    completed_at bigint,
    response_status integer,
    response_cipher text,
    reserved_bytes bigint NOT NULL CHECK (reserved_bytes >= 1024),
    PRIMARY KEY (scope_hash, key_hash),
    CHECK ((state = 'unknown' AND completed_at IS NULL AND response_status IS NULL AND response_cipher IS NULL)
        OR (state = 'completed' AND completed_at IS NOT NULL AND response_status IS NOT NULL AND response_status BETWEEN 100 AND 599
            AND response_cipher IS NOT NULL AND length(response_cipher) <= 22369660))
);
