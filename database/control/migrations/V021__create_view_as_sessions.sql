BEGIN;

-- "Ver como otro usuario" (VER_COMO_DISENO.md): read-only observation sessions. The session itself is a row of the company's
-- application_sessions (tenant V025) that belongs to the observed user; this row is the central record the guard of the server
-- consults on EVERY request carrying that token: who really observes, who is observed and which session they come from.
-- Like server_owner_company_sessions it outlives the session it tracks and is pruned a day after it expired.
CREATE TABLE IF NOT EXISTS view_as_sessions (
    token_hash TEXT PRIMARY KEY,
    company_code VARCHAR(63) NOT NULL,
    -- The user of the company that observes (a business owner for a switcher session), or the central id of a server person.
    viewer_user_id UUID NOT NULL,
    target_user_id UUID NOT NULL,
    -- The session this one was opened from: of the company ('company') or a server session ('server').
    parent_token_hash TEXT NOT NULL,
    parent_scope TEXT NOT NULL CHECK (parent_scope IN ('company', 'server')),
    -- Who really is behind it: user | business_owner | server_owner | server_admin.
    real_kind TEXT NOT NULL CHECK (real_kind IN ('user', 'business_owner', 'server_owner', 'server_admin')),
    real_user_id UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    expires_at TIMESTAMPTZ NOT NULL,
    ended_at TIMESTAMPTZ,
    end_reason TEXT CHECK (end_reason IN ('exit', 'expired', 'revoked', 'refused'))
);

CREATE INDEX IF NOT EXISTS view_as_sessions_company_idx ON view_as_sessions (company_code, created_at DESC);
CREATE INDEX IF NOT EXISTS view_as_sessions_parent_idx ON view_as_sessions (parent_token_hash);
CREATE INDEX IF NOT EXISTS view_as_sessions_real_idx ON view_as_sessions (real_user_id);
CREATE INDEX IF NOT EXISTS view_as_sessions_expires_idx ON view_as_sessions (expires_at);

COMMIT;
