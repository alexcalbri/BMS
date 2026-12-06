BEGIN;
SET LOCAL lock_timeout = '5s';
-- Texto libre de Eventos por el mecanismo comun del Core (TRADUCCION_FASES_FINALES.md F-E): columna text_original y disparadores de
-- encolar/olvidar. Los titulos, series, espacios, anfitriones, notas de pago y la actividad (texto del sistema) no se traducen.
DO $$ BEGIN
    IF to_regprocedure('public.text_record_install(text,text,text,text[],text)') IS NULL THEN
        RAISE EXCEPTION 'Eventos 0.6.0 necesita el Core 0.26.0 (text_record_install)';
    END IF;
END $$;
SELECT public.text_record_install('eventos_events', 'eventos', 'event', ARRAY['description', 'notes', 'cancel_reason']);
SELECT public.text_record_install('eventos_registrations', 'eventos', 'registration', ARRAY['note']);
COMMIT;
