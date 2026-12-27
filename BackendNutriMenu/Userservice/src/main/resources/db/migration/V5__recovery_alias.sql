CREATE TABLE recovery_alias (
    alias_digest VARCHAR(64) PRIMARY KEY,
    challenge_digest VARCHAR(64) NOT NULL,
    expires_at TIMESTAMP WITH TIME ZONE NOT NULL
);
CREATE INDEX recovery_alias_expiry ON recovery_alias (expires_at);
