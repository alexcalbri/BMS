BEGIN;
SET LOCAL lock_timeout = '5s';
DO $$ BEGIN
    IF to_regprocedure('public.text_record_install(text,text,text,text[],text)') IS NULL THEN
        RAISE EXCEPTION 'CRM 0.48.0 necesita el Core 0.26.0 (text_record_install)';
    END IF;
END $$;
-- Texto libre del CRM en el mecanismo comun del Core (TRADUCCION_FASES_FINALES.md F-C): las notas del historial y los mensajes entrantes de la
-- conversacion (los campos personalizados del lead ya se instalaron en V032: crm_leads no se vuelve a bloquear). Cada tabla queda con text_original y sus disparadores.
SELECT public.text_record_install('crm_activity', 'crm', 'note', ARRAY['body'], 'NEW.kind = ''note''');
SELECT public.text_record_install('crm_messages', 'crm', 'message', ARRAY['body'], 'NEW.direction = ''in''');
-- Las notas pasan por el camino enmascarado: el interruptor "traducir notas del personal" (V023) ya no existe.
ALTER TABLE crm_settings DROP COLUMN IF EXISTS translate_staff_notes;
COMMIT;
