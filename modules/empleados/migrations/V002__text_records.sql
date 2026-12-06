BEGIN;
SET LOCAL lock_timeout = '5s';
-- Texto libre de Empleados por el mecanismo comun del Core (TRADUCCION_FASES_FINALES.md F-E): columna text_original y disparadores de
-- encolar/olvidar. Los nombres, puestos, sedes, departamentos y la actividad (texto del sistema) no se traducen.
DO $$ BEGIN
    IF to_regprocedure('public.text_record_install(text,text,text,text[],text)') IS NULL THEN
        RAISE EXCEPTION 'Empleados 0.6.0 necesita el Core 0.26.0 (text_record_install)';
    END IF;
END $$;
SELECT public.text_record_install('empleados_employees', 'empleados', 'employee', ARRAY['notes', 'availability']);
SELECT public.text_record_install('empleados_shifts', 'empleados', 'shift', ARRAY['note']);
SELECT public.text_record_install('empleados_absences', 'empleados', 'absence', ARRAY['reason', 'decision_note']);
COMMIT;
