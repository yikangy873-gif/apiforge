CREATE TABLE agent_documents (
    bucket varchar(24) NOT NULL,
    id varchar(128) NOT NULL,
    payload jsonb NOT NULL,
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (bucket, id),
    CHECK (octet_length(payload::text) <= 524288)
);
CREATE INDEX agent_documents_scope ON agent_documents (bucket, (payload->>'clientId'));
CREATE INDEX agent_documents_expiry ON agent_documents (bucket, (payload->>'expiresAt'));
