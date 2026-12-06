BEGIN;
SET LOCAL lock_timeout = '5s';
-- Uso diario del traductor de texto libre (TextIntake, Core 0.25.0): el tope es por empresa. Sin datos de clientes.
CREATE TABLE IF NOT EXISTS public.text_intake_usage (
    day DATE PRIMARY KEY,
    characters BIGINT NOT NULL DEFAULT 0 CHECK (characters >= 0),
    requests INT NOT NULL DEFAULT 0 CHECK (requests >= 0)
);
COMMIT;
