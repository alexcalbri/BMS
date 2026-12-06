BEGIN;
SET LOCAL lock_timeout = '5s';
DO $$ BEGIN
    IF to_regprocedure('public.text_record_install(text,text,text,text[],text)') IS NULL THEN
        RAISE EXCEPTION 'CRM 0.48.0 necesita el Core 0.26.0 (text_record_install)';
    END IF;
END $$;
-- La cola del CRM pasa a la comun del Core (mismas filas); el relleno automatico se retira (N5): los leads de antes se traducen al abrirlos.
DO $$ BEGIN
    IF to_regclass('crm_text_queue') IS NOT NULL THEN
        INSERT INTO public.text_record_queue (module_id, entity, record_id, due_at, version, attempts, last_error)
        SELECT 'crm', entity, record_id, due_at, version, attempts, last_error FROM crm_text_queue ON CONFLICT DO NOTHING;
    END IF;
END $$;
DROP TRIGGER IF EXISTS crm_leads_text_enqueue ON crm_leads;
DROP FUNCTION IF EXISTS crm_text_enqueue_lead();
DROP TABLE IF EXISTS crm_text_queue;
-- El lead se instala una sola vez, ya con sus campos personalizados (custom_fields: las claves de tipo textarea, que el trabajo elige).
SELECT public.text_record_install('crm_leads', 'crm', 'lead', ARRAY['message', 'details', 'custom_fields']);
-- Sin relleno ni reencolado (N5, TRADUCCION_FASES_FINALES.md): el cursor y las marcas de crm_settings ya no sirven a nadie. crm_settings tiene una fila:
-- quitar columnas no reescribe nada.
ALTER TABLE crm_settings DROP COLUMN IF EXISTS text_backfill_at, DROP COLUMN IF EXISTS text_backfill_id, DROP COLUMN IF EXISTS text_backfill_done,
    DROP COLUMN IF EXISTS text_requeue, DROP COLUMN IF EXISTS text_requeue_seen_at;
COMMIT;
