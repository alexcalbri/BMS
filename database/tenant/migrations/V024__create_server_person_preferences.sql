BEGIN;

-- Preferences of the people who work in a company without being one of its users: the server owner and the central administrators
-- (the server workspace's database has none of them in application_users; a server owner acting through the AI agent in any company
-- neither). Identity: the person's id in the control database (application_users there), kept here with no foreign key, the way the
-- assistant keeps the conversations of server people (V021). Nothing in a company reads these rows for a company user. Idempotent.

-- The order of columns and groups of a grouped table (V023, application_user_table_prefs) for such a person: same shape and limits.
CREATE TABLE IF NOT EXISTS public.server_person_table_prefs (
    person_id UUID NOT NULL,
    table_id TEXT NOT NULL CHECK (pg_catalog.length(table_id) OPERATOR(pg_catalog.<=) 80 AND table_id OPERATOR(pg_catalog.~) '^[a-z][a-z0-9_]*[.][a-z][a-z0-9_]*$'),
    columns JSONB NOT NULL DEFAULT '[]' CHECK (pg_catalog.jsonb_typeof(columns) OPERATOR(pg_catalog.=) 'array' AND pg_catalog.jsonb_array_length(columns) OPERATOR(pg_catalog.<=) 60),
    groups JSONB NOT NULL DEFAULT '[]' CHECK (pg_catalog.jsonb_typeof(groups) OPERATOR(pg_catalog.=) 'array' AND pg_catalog.jsonb_array_length(groups) OPERATOR(pg_catalog.<=) 200),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (person_id, table_id)
);

-- Small generic preferences a module remembers per person and screen ("<module>.<name>" = a short text, e.g. the last view of a list),
-- for a company user (principal_kind 'user', their application_users id) or a server person ('server', their control id). The two
-- kinds never meet: the key of every read and write is (principal_kind, principal_id, pref_key). No business data.
CREATE TABLE IF NOT EXISTS public.application_preferences (
    principal_kind TEXT NOT NULL CHECK (principal_kind OPERATOR(pg_catalog.=) 'user' OR principal_kind OPERATOR(pg_catalog.=) 'server'),
    principal_id UUID NOT NULL,
    pref_key TEXT NOT NULL CHECK (pg_catalog.length(pref_key) OPERATOR(pg_catalog.<=) 80 AND pref_key OPERATOR(pg_catalog.~) '^[a-z][a-z0-9_]*[.][a-z][a-z0-9_.]*$'),
    pref_value TEXT NOT NULL CHECK (pg_catalog.length(pref_value) OPERATOR(pg_catalog.<=) 200),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (principal_kind, principal_id, pref_key)
);

COMMIT;
