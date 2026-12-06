BEGIN;
SET LOCAL lock_timeout = '5s';
-- Tope de cada sentencia: con crm_leads muy grande, el indice de created_at no puede tener bloqueadas las escrituras mas de esto.
SET LOCAL statement_timeout = '120s';

-- Texto libre en español (TRADUCCION_DATOS_DISENO.md, CRM 0.46.0). El español queda en las columnas de siempre; el original,
-- su idioma y el estado por campo van aqui: {"message":{"o":"...","l":"en","s":"traducido","at":"...","h":"..."}}.
-- Columna con valor por defecto constante: no reescribe la tabla (solo un bloqueo breve).
ALTER TABLE crm_leads ADD COLUMN IF NOT EXISTS text_original JSONB NOT NULL DEFAULT '{}'::jsonb;
-- NOT VALID: no recorre la tabla con el bloqueo exclusivo puesto. Las filas que ya existian tienen el valor por defecto '{}' (un objeto),
-- asi que validarlas no aportaria nada; las nuevas y las que cambian si se comprueban.
ALTER TABLE crm_leads DROP CONSTRAINT IF EXISTS crm_leads_text_original_check;
ALTER TABLE crm_leads ADD CONSTRAINT crm_leads_text_original_check CHECK (jsonb_typeof(text_original) = 'object') NOT VALID;

-- Registros por evaluar. version cambia con cada cambio de una persona: el trabajo solo borra la fila que leyo.
CREATE TABLE IF NOT EXISTS crm_text_queue (
    entity VARCHAR(16) NOT NULL CHECK (entity IN ('lead', 'note')),
    record_id UUID NOT NULL,
    due_at TIMESTAMPTZ NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    attempts INT NOT NULL DEFAULT 0,
    last_error TEXT NOT NULL DEFAULT '' CHECK (length(last_error) <= 300),
    PRIMARY KEY (entity, record_id)
);
CREATE INDEX IF NOT EXISTS crm_text_queue_due_idx ON crm_text_queue (due_at);

-- Relleno de los leads de antes, de los mas recientes a los mas viejos, con un cursor (created_at, id) en crm_settings: cada pasada
-- sigue donde quedo la anterior y, al llegar al final, text_backfill_done lo apaga para siempre. El indice es sobre created_at e id,
-- que nunca cambian: editar el texto o text_original sigue siendo una actualizacion HOT. Se crea dentro de la transaccion (el instalador
-- exige BEGIN/COMMIT y la construccion concurrente no cabe en una transaccion): mientras se construye bloquea las escrituras de crm_leads (no las lecturas), unos segundos
-- por millon de leads, con el tope de statement_timeout.
CREATE INDEX IF NOT EXISTS crm_leads_created_idx ON crm_leads (created_at DESC, id DESC);
ALTER TABLE crm_settings ADD COLUMN IF NOT EXISTS text_backfill_at TIMESTAMPTZ;
ALTER TABLE crm_settings ADD COLUMN IF NOT EXISTS text_backfill_id UUID;
ALTER TABLE crm_settings ADD COLUMN IF NOT EXISTS text_backfill_done BOOLEAN NOT NULL DEFAULT FALSE;
-- Al guardar un traductor en los ajustes, el trabajo vuelve a encolar (una vez, por lotes) los leads que quedaron sin traductor.
ALTER TABLE crm_settings ADD COLUMN IF NOT EXISTS text_requeue BOOLEAN NOT NULL DEFAULT FALSE;

-- Cualquier camino que cree o cambie el texto (formulario, API, importacion, extensiones, asistente, automatizaciones) encola el lead.
-- La escritura del propio trabajo (SET LOCAL bms.text_intake = 'on') no encola: sin bucles. "Sin texto" es lo mismo que en el trabajo:
-- vacio tras quitar espacios, tabuladores y saltos de linea.
CREATE OR REPLACE FUNCTION crm_text_enqueue_lead() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF current_setting('bms.text_intake', true) = 'on' THEN
        RETURN NEW;
    END IF;
    IF TG_OP = 'INSERT' THEN
        IF btrim(NEW.message, E' \t\r\n\f\x0B') = '' AND btrim(NEW.details, E' \t\r\n\f\x0B') = '' THEN
            RETURN NEW;
        END IF;
    ELSIF NEW.message IS NOT DISTINCT FROM OLD.message AND NEW.details IS NOT DISTINCT FROM OLD.details THEN
        RETURN NEW;
    END IF;
    INSERT INTO crm_text_queue (entity, record_id, due_at) VALUES ('lead', NEW.id, CURRENT_TIMESTAMP + INTERVAL '60 seconds')
    ON CONFLICT (entity, record_id) DO UPDATE
        SET due_at = EXCLUDED.due_at, version = crm_text_queue.version + 1, attempts = 0, last_error = '';
    RETURN NEW;
END;
$$;

DROP TRIGGER IF EXISTS crm_leads_text_enqueue ON crm_leads;
CREATE TRIGGER crm_leads_text_enqueue
    AFTER INSERT OR UPDATE OF message, details ON crm_leads
    FOR EACH ROW EXECUTE FUNCTION crm_text_enqueue_lead();

COMMIT;
