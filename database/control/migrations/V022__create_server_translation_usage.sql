BEGIN;
SET LOCAL lock_timeout = '5s';
-- Consumo mensual (UTC) del traductor que paga el servidor (Core 0.26.0). company_code '' = total del servidor. Sin textos de clientes.
-- notified_80 / notified_100: el aviso de ese umbral ya salio este mes (una vez por empresa y mes).
CREATE TABLE IF NOT EXISTS server_translation_usage (
    month DATE NOT NULL CHECK (EXTRACT(DAY FROM month) = 1),
    company_code VARCHAR(63) NOT NULL,
    characters BIGINT NOT NULL DEFAULT 0 CHECK (characters >= 0),
    requests INT NOT NULL DEFAULT 0 CHECK (requests >= 0),
    notified_80 BOOLEAN NOT NULL DEFAULT FALSE,
    notified_100 BOOLEAN NOT NULL DEFAULT FALSE,
    PRIMARY KEY (month, company_code)
);
COMMIT;
