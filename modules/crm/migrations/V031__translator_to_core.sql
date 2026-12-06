BEGIN;
SET LOCAL lock_timeout = '5s';
DO $$ BEGIN
    IF to_regclass('public.text_translation_settings') IS NULL THEN
        RAISE EXCEPTION 'CRM 0.47.0 necesita el Core 0.26.0 (tabla text_translation_settings)';
    END IF;
END $$;
-- El traductor pasa al Core (TRADUCTOR_SERVIDOR_DISENO.md). La clave propia (ya sellada con la llave de datos de esta misma base)
-- pasa a text_translation_settings; sin clave, la empresa queda con el traductor del servidor.
INSERT INTO public.text_translation_settings (id, mode, provider, api_key_enc, model, key_changed_at)
SELECT 1,
       CASE WHEN own THEN 'own' ELSE 'server' END, CASE WHEN own THEN translation_provider ELSE '' END,
       CASE WHEN own THEN translation_api_key ELSE '' END, CASE WHEN own AND translation_provider = 'anthropic' THEN translation_model ELSE '' END,
       CURRENT_TIMESTAMP
FROM (SELECT *, translation_provider IN ('google', 'anthropic') AND translation_api_key <> '' AS own FROM crm_settings WHERE id = 1) s
ON CONFLICT (id) DO UPDATE SET mode = EXCLUDED.mode, provider = EXCLUDED.provider, api_key_enc = EXCLUDED.api_key_enc, model = EXCLUDED.model,
    key_changed_at = EXCLUDED.key_changed_at
    WHERE public.text_translation_settings.api_key_enc = '';
-- Un solo sitio para la clave: el CRM ya no la guarda (las columnas se quedan, vacias, hasta una version posterior).
UPDATE crm_settings SET translation_provider = '', translation_api_key = '', translation_model = '' WHERE id = 1;
-- Ultima fecha de cambio del traductor (la del Core) que el trabajo text-intake ya miro: si cambia, vuelve a encolar los leads sin traductor.
ALTER TABLE crm_settings ADD COLUMN IF NOT EXISTS text_requeue_seen_at TIMESTAMPTZ;
COMMIT;
