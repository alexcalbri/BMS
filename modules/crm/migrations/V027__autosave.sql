BEGIN;

-- Guardado automatico de leads (CRM 0.44.0). Correos genericos: el ultimo numero entregado por prefijo de iniciales ("fp" -> fp1@, fp2@...), por empresa.
-- El UPSERT bloquea la fila hasta el commit, asi que dos altas simultaneas con las mismas iniciales nunca reciben el mismo numero.
CREATE TABLE IF NOT EXISTS crm_generic_email_counters (
    prefix VARCHAR(20) PRIMARY KEY,
    last_value INT NOT NULL
);

-- El aviso, el webhook y las automatizaciones de "lead nuevo" de un lead creado por guardado automatico esperan a que el usuario salga
-- del formulario (lead:autosaveDone) o a que pasen 2 minutos (el job lead-deferred-events). Una fila por lead mientras espera.
CREATE TABLE IF NOT EXISTS crm_lead_deferred_events (
    lead_id UUID PRIMARY KEY REFERENCES crm_leads(id) ON DELETE CASCADE,
    due_at TIMESTAMPTZ NOT NULL,
    created_by UUID
);

CREATE INDEX IF NOT EXISTS crm_lead_deferred_events_due ON crm_lead_deferred_events (due_at);

COMMIT;
