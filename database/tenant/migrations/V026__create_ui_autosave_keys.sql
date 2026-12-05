BEGIN;

-- Idempotent retries of the automatic save of forms (Core 0.22.0, UiAutosave): the app sends the same _draftKey (a UUID it generates when the
-- form opens) with every attempt to CREATE a record, and the primary key decides who creates it, so a retry after a lost answer never makes a
-- second record. record_id stays NULL while the record is being created. No business data: only who asked, for which module and the id it made.
-- The rows older than 24 hours are removed by the next claim.
CREATE TABLE IF NOT EXISTS public.ui_autosave_keys (
    draft_key UUID PRIMARY KEY,
    module_id VARCHAR(64) NOT NULL,
    actor_key VARCHAR(100) NOT NULL,
    record_id VARCHAR(100),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS ui_autosave_keys_created ON public.ui_autosave_keys (created_at);

COMMIT;
