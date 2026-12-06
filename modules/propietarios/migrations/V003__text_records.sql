BEGIN;
SET LOCAL lock_timeout = '5s';
-- Texto libre de Propietarios por el mecanismo comun del Core (TRADUCCION_FASES_FINALES.md F-E): columna text_original y disparadores de
-- encolar/olvidar. Los nombres, ubicaciones, la propiedad del lote y el historial de titularidad (texto del sistema) no se traducen.
DO $$ BEGIN
    IF to_regprocedure('public.text_record_install(text,text,text,text[],text)') IS NULL THEN
        RAISE EXCEPTION 'Propietarios 0.7.0 necesita el Core 0.26.0 (text_record_install)';
    END IF;
END $$;
SELECT public.text_record_install('propietarios_developments', 'propietarios', 'development', ARRAY['notes']);
SELECT public.text_record_install('propietarios_lots', 'propietarios', 'lot', ARRAY['notes']);
SELECT public.text_record_install('propietarios_ownerships', 'propietarios', 'ownership', ARRAY['notes']);
COMMIT;
