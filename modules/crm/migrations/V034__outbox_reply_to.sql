BEGIN;

-- Reply-To de los correos en cola: a quien debe responder el cliente cuando el correo sale por el rele del servidor (remitente no-reply@).
-- Solo se usa en ese caso; con el SMTP de la empresa se ignora.
ALTER TABLE crm_outbox ADD COLUMN reply_to TEXT;

COMMIT;
