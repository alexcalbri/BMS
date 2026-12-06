BEGIN;
SET LOCAL lock_timeout = '5s';
-- Texto libre de Membresia por el mecanismo comun del Core (TRADUCCION_FASES_FINALES.md F-E): columna text_original y disparadores de
-- encolar/olvidar. Los nombres de plan, el anfitrion, el invitado, la unidad y las fuentes no se traducen.
DO $$ BEGIN
    IF to_regprocedure('public.text_record_install(text,text,text,text[],text)') IS NULL THEN
        RAISE EXCEPTION 'Membresia 0.7.0 necesita el Core 0.26.0 (text_record_install)';
    END IF;
END $$;
SELECT public.text_record_install('membresia_plans', 'membresia', 'plan', ARRAY['description']);
SELECT public.text_record_install('membresia_memberships', 'membresia', 'membership', ARRAY['notes', 'cancel_reason']);
SELECT public.text_record_install('membresia_visits', 'membresia', 'visit', ARRAY['note']);
COMMIT;
