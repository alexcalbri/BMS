BEGIN;
SET LOCAL lock_timeout = '5s';
-- Series de numeracion de documentos de los modulos (paquete numbering, Core): una fila por (modulo, serie). El numero se toma con
-- SELECT ... FOR UPDATE dentro de la transaccion que guarda el documento, asi que no hay duplicados ni huecos. Sin datos de clientes.
CREATE TABLE IF NOT EXISTS public.document_sequences (
    module_id TEXT NOT NULL CHECK (module_id ~ '^[a-z][a-z0-9_]{0,62}$'),
    series_key TEXT NOT NULL CHECK (series_key ~ '^[a-z][a-z0-9_]{0,39}$'),
    label TEXT NOT NULL CHECK (length(label) BETWEEN 1 AND 60),
    prefix TEXT NOT NULL DEFAULT '' CHECK (length(prefix) <= 16 AND prefix ~ '^[A-Za-z0-9 _./#{}-]*$'),
    padding SMALLINT NOT NULL DEFAULT 6 CHECK (padding BETWEEN 1 AND 12),
    reset_policy TEXT NOT NULL DEFAULT 'never' CHECK (reset_policy IN ('never', 'yearly', 'monthly', 'daily')),
    time_zone TEXT NOT NULL DEFAULT 'UTC' CHECK (length(time_zone) BETWEEN 1 AND 64),
    current_period TEXT CHECK (current_period IS NULL OR length(current_period) <= 10),
    next_value BIGINT NOT NULL DEFAULT 1 CHECK (next_value >= 1),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (module_id, series_key)
);
COMMIT;
