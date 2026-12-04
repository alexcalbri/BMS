BEGIN;

-- Order of the columns and groups of a grouped table that each user chose (UiGroupedTable.prefsId, Core 0.19.0). Per user and
-- table of this company; no business data, only keys. table_id is "<module>.<table>" as the Core names it. It goes with the user.
CREATE TABLE IF NOT EXISTS public.application_user_table_prefs (
    user_id UUID NOT NULL REFERENCES public.application_users (id) ON DELETE CASCADE,
    table_id TEXT NOT NULL CHECK (pg_catalog.length(table_id) OPERATOR(pg_catalog.<=) 80 AND table_id OPERATOR(pg_catalog.~) '^[a-z][a-z0-9_]*[.][a-z][a-z0-9_]*$'),
    columns JSONB NOT NULL DEFAULT '[]' CHECK (pg_catalog.jsonb_typeof(columns) OPERATOR(pg_catalog.=) 'array' AND pg_catalog.jsonb_array_length(columns) OPERATOR(pg_catalog.<=) 60),
    groups JSONB NOT NULL DEFAULT '[]' CHECK (pg_catalog.jsonb_typeof(groups) OPERATOR(pg_catalog.=) 'array' AND pg_catalog.jsonb_array_length(groups) OPERATOR(pg_catalog.<=) 200),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (user_id, table_id)
);

COMMIT;
