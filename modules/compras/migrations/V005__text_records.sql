BEGIN;
SET LOCAL lock_timeout = '5s';
-- Texto libre de Compras por el mecanismo comun del Core (TRADUCCION_FASES_FINALES.md F-E): columna text_original y disparadores de
-- encolar/olvidar. Los titulos, proveedores, nombres, departamentos y el historial (compras_events) no se traducen.
DO $$ BEGIN
    IF to_regprocedure('public.text_record_install(text,text,text,text[],text)') IS NULL THEN
        RAISE EXCEPTION 'Compras 0.7.0 necesita el Core 0.26.0 (text_record_install)';
    END IF;
END $$;
SELECT public.text_record_install('compras_requests', 'compras', 'request', ARRAY['description', 'decision_reason']);
SELECT public.text_record_install('compras_quotes', 'compras', 'quote', ARRAY['notes']);
COMMIT;
