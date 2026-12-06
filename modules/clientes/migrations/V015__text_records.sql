BEGIN;
SET LOCAL lock_timeout = '5s';
-- Texto libre de Clientes por el mecanismo comun del Core (TRADUCCION_FASES_FINALES.md F-D): columna text_original y disparadores de
-- encolar/olvidar. Cada empresa tiene su base: la cola y la cache viven en la base que guarda el registro.
DO $$ BEGIN
    IF to_regprocedure('public.text_record_install(text,text,text,text[],text)') IS NULL THEN
        RAISE EXCEPTION 'Clientes 0.17.0 necesita el Core 0.26.0 (text_record_install)';
    END IF;
END $$;
-- Los clientes: solo cambian de texto libre las claves de tipo textarea de flexible_attributes (el trabajo las elige; el resto no se traduce).
SELECT public.text_record_install('customers', 'clientes', 'customer', ARRAY['flexible_attributes']);
SELECT public.text_record_install('customer_notes', 'clientes', 'note', ARRAY['body']);
-- Solo el detalle de lo agregado a mano en Clientes; lo que escriben otros modulos es texto del sistema.
SELECT public.text_record_install('customer_history', 'clientes', 'history', ARRAY['detail'], 'NEW.module_id = ''clientes'' AND NEW.kind = ''manual''');
COMMIT;
