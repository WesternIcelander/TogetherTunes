-- App login, device code fallback (docs/auth.md#app-login, RFC 8628). An app asks for a device code
-- (POST /api/oauth/device), shows the user code and polls the token endpoint; the user enters the
-- user code at /link and allows (or denies). The device code is random 256 bits, only its SHA-256 is
-- stored (like sessions). user_code: 8 characters from BCDFGHJKLMNPQRSTVWXZ, stored without the
-- dash. Valid 10 minutes (expires_at). interval_s: the polling interval, grown by slow_down;
-- last_poll_at: the latest poll. user_id/decision/decided_at: set by the user's Allow ('allow') or
-- Deny ('deny'). used_at/session_id: the one token it gave. Expired codes are swept.
CREATE TABLE oauth_device_codes (
    id               TEXT    NOT NULL PRIMARY KEY,
    device_code_hash TEXT    NOT NULL UNIQUE,
    user_code        TEXT    NOT NULL UNIQUE,
    client_id        TEXT    NOT NULL,
    device_name      TEXT    NOT NULL,
    created_at       BIGINT  NOT NULL,
    expires_at       BIGINT  NOT NULL,
    interval_s       INTEGER NOT NULL,
    last_poll_at     BIGINT  NULL,
    user_id          TEXT    NULL REFERENCES users (id) ON DELETE CASCADE,
    decision         TEXT    NULL,
    decided_at       BIGINT  NULL,
    used_at          BIGINT  NULL,
    session_id       TEXT    NULL
);
CREATE INDEX oauth_device_codes_user_id ON oauth_device_codes (user_id);
CREATE INDEX oauth_device_codes_expires_at ON oauth_device_codes (expires_at);
