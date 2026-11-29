-- App login (docs/auth.md#app-login): the authorization code with PKCE that the desktop and mobile
-- apps get through the system browser. A code is random 256 bits; only its SHA-256 is stored (like
-- sessions). It is valid for 60 s (expires_at), single use (used_at), and bound to the user, the
-- client id, the exact redirect_uri and the PKCE challenge (S256). session_id is the bearer session
-- its exchange created: a second use of the code revokes it (RFC 6749 4.1.2). Expired codes are
-- swept.
CREATE TABLE oauth_codes (
    id             TEXT   NOT NULL PRIMARY KEY,
    code_hash      TEXT   NOT NULL UNIQUE,
    user_id        TEXT   NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    client_id      TEXT   NOT NULL,
    redirect_uri   TEXT   NOT NULL,
    code_challenge TEXT   NOT NULL,
    device_name    TEXT   NOT NULL,
    created_at     BIGINT NOT NULL,
    expires_at     BIGINT NOT NULL,
    used_at        BIGINT NULL,
    session_id     TEXT   NULL
);
CREATE INDEX oauth_codes_user_id ON oauth_codes (user_id);
CREATE INDEX oauth_codes_expires_at ON oauth_codes (expires_at);

-- An app login's bearer session is labelled with the device name (label) and marked with the app's
-- client id (app_client_id; NULL: not an app login), shown in Settings -> Sessions as "App: <label>".
ALTER TABLE sessions ADD COLUMN label TEXT NULL;
ALTER TABLE sessions ADD COLUMN app_client_id TEXT NULL;
