BEGIN;
SET LOCAL lock_timeout = '5s';
-- Texto libre de Mantenimiento por el mecanismo comun del Core (TRADUCCION_FASES_FINALES.md F-E): columna text_original y disparadores de
-- encolar/olvidar. Los nombres, ubicaciones, titulos, checklists, quien solicita o cotiza y la actividad (texto del sistema) no se traducen.
DO $$ BEGIN
    IF to_regprocedure('public.text_record_install(text,text,text,text[],text)') IS NULL THEN
        RAISE EXCEPTION 'Mantenimiento 0.6.0 necesita el Core 0.26.0 (text_record_install)';
    END IF;
END $$;
SELECT public.text_record_install('mantenimiento_assets', 'mantenimiento', 'asset', ARRAY['notes']);
SELECT public.text_record_install('mantenimiento_plans', 'mantenimiento', 'plan', ARRAY['description']);
SELECT public.text_record_install('mantenimiento_orders', 'mantenimiento', 'order', ARRAY['description', 'resolution', 'rejected_reason']);
SELECT public.text_record_install('mantenimiento_order_notes', 'mantenimiento', 'order_note', ARRAY['body']);
COMMIT;
