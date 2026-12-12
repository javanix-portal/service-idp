-- Account deletion fan-out: one row per (deleted user, client) until that client's back-channel endpoint has answered 2xx.
-- Holds only the deleted internal id (no longer linked to a person: users and credentials are gone), the issuer the
-- token must carry and a retry counter. Rows older than 30 days are dropped by the job with a warning.
CREATE TABLE account_deletion_notice (
    sub uuid NOT NULL,
    client_key varchar(100) NOT NULL,
    issuer varchar(300) NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    attempts integer NOT NULL DEFAULT 0,
    PRIMARY KEY (sub, client_key)
);
