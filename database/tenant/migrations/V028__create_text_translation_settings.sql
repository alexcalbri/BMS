BEGIN;
SET LOCAL lock_timeout = '5s';
-- Traductor de la empresa (Core 0.26.0): por defecto el del servidor; 'own' = clave propia sellada con la llave de datos de esta base.
CREATE TABLE IF NOT EXISTS public.text_translation_settings (
    id SMALLINT PRIMARY KEY CHECK (id = 1),
    mode VARCHAR(16) NOT NULL DEFAULT 'server' CHECK (mode IN ('server', 'own')),
    provider VARCHAR(16) NOT NULL DEFAULT '' CHECK (provider IN ('', 'google', 'anthropic')),
    api_key_enc TEXT NOT NULL DEFAULT '',
    api_key_hint VARCHAR(40),
    model VARCHAR(100) NOT NULL DEFAULT '',
    key_changed_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK (mode = 'server' OR (provider <> '' AND api_key_enc <> ''))
);
COMMIT;
