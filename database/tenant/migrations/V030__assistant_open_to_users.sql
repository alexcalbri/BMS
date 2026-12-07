BEGIN;

-- In-app assistant (GLOBAL_AGENT.md, Core 0.27.0): every active user of the company uses it, with the tools their own
-- permissions allow. Applied once (schema_migrations): running it again would turn the switch back on.

-- The company's switch is on by default; the business owner may still turn it off. Until now it was off by default and
-- turning it on was the only way to use the assistant: a row with enabled = FALSE cannot tell "never turned on" from "turned
-- off on purpose" (both look the same, and no one could hide the assistant from anyone but by leaving it off). So every
-- existing row is turned on, once; from here on a FALSE is always a decision of the business owner (or of a server person).
ALTER TABLE public.assistant_settings ALTER COLUMN enabled SET DEFAULT TRUE;
UPDATE public.assistant_settings SET enabled = TRUE, updated_at = CURRENT_TIMESTAMP WHERE NOT enabled;

-- The permission empresa.assistant.use is gone (module empresa 0.6.0): its grants go with it (also by ON DELETE CASCADE).
DELETE FROM public.application_user_permissions WHERE permission_id = 'empresa.assistant.use';
DELETE FROM public.application_permissions WHERE permission_id = 'empresa.assistant.use';

COMMIT;
