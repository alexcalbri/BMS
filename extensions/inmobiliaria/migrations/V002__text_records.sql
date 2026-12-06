BEGIN;
-- Texto libre de Inmobiliaria por el mecanismo comun del Core (TRADUCCION_FASES_FINALES.md F-E): la columna con el original de lo traducido.
-- Los disparadores de encolar/olvidar los instala el Core despues de las migraciones (ServerExtension.textTables): una migracion de paquete no puede llamar funciones.
-- El codigo, el titulo, la zona, el desarrollo, los enlaces y el nombre de las partes no se traducen.
ALTER TABLE ext_inmobiliaria__properties ADD COLUMN IF NOT EXISTS text_original JSONB NOT NULL DEFAULT '{}';
ALTER TABLE ext_inmobiliaria__deals ADD COLUMN IF NOT EXISTS text_original JSONB NOT NULL DEFAULT '{}';
ALTER TABLE ext_inmobiliaria__deal_parties ADD COLUMN IF NOT EXISTS text_original JSONB NOT NULL DEFAULT '{}';
ALTER TABLE ext_inmobiliaria__price_changes ADD COLUMN IF NOT EXISTS text_original JSONB NOT NULL DEFAULT '{}';
COMMIT;
