BEGIN;

-- "Ver como otro usuario" (VER_COMO_DISENO.md): a session opened to observe the user it belongs to, read only. [view_as_by] is who
-- observes (the company user, or the central id of a server person) and [view_as_parent] the hash of the session it was opened from. The
-- control database keeps the authoritative record (view_as_sessions); this mark is the second one: the session is recognised as an
-- observation even if that row were lost, and these sessions are left out of anything that counts or lists a user's sessions.
ALTER TABLE application_sessions
    ADD COLUMN IF NOT EXISTS view_as_by UUID,
    ADD COLUMN IF NOT EXISTS view_as_parent TEXT;

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'application_sessions_view_as_check' AND conrelid = 'application_sessions'::regclass) THEN
        ALTER TABLE application_sessions
            ADD CONSTRAINT application_sessions_view_as_check CHECK (view_as_by IS NULL OR view_as_parent IS NOT NULL);
    END IF;
END $$;

COMMIT;
