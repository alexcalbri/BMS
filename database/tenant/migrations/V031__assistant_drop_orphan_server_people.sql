BEGIN;

-- In-app assistant (GLOBAL_AGENT.md, Core 0.27.0): the Server mode keeps the conversations of the server owner and the
-- administrators in the control database (control V023). What they had in the server company (bms_servidor, tenant V021:
-- central accounts with no row in this database's application_users) is deleted, never copied: the history of the Server
-- mode starts again and its usage of the month goes back to zero (release notes of Core 0.27.0).
-- In every other company nothing matches: a conversation's user_id is always a user of the company itself (also in a
-- session opened through a switcher, whose user is the company account), and company users are only deactivated, never
-- deleted. Idempotent.

-- Their messages and pending confirmations go with them (ON DELETE CASCADE).
DELETE FROM public.assistant_conversations c
WHERE NOT EXISTS (SELECT 1 FROM public.application_users u WHERE u.id = c.user_id);

DELETE FROM public.assistant_usage s
WHERE NOT EXISTS (SELECT 1 FROM public.application_users u WHERE u.id = s.user_id);

-- The inbox notifications of those conversations (origin "assistant"); the other notifications of the server owner stay.
DO $$
BEGIN
    IF pg_catalog.to_regclass('public.notifications') IS NOT NULL THEN
        DELETE FROM public.notifications n
        WHERE n.module_id = 'assistant'
          AND NOT EXISTS (SELECT 1 FROM public.application_users u WHERE u.id = n.user_id);
    END IF;
END
$$;

COMMIT;
