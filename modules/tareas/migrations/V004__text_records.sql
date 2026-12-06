BEGIN;
SET LOCAL lock_timeout = '5s';
-- Texto libre de Tareas por el mecanismo comun del Core (TRADUCCION_FASES_FINALES.md F-E): columna text_original y disparadores de
-- encolar/olvidar. Los titulos, nombres, checklist y la actividad (texto del sistema) no se traducen.
DO $$ BEGIN
    IF to_regprocedure('public.text_record_install(text,text,text,text[],text)') IS NULL THEN
        RAISE EXCEPTION 'Tareas 0.10.0 necesita el Core 0.26.0 (text_record_install)';
    END IF;
END $$;
SELECT public.text_record_install('tareas_tasks', 'tareas', 'task', ARRAY['detail']);
SELECT public.text_record_install('tareas_comments', 'tareas', 'comment', ARRAY['body']);
SELECT public.text_record_install('tareas_boards', 'tareas', 'board', ARRAY['description']);
COMMIT;
