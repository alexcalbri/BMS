BEGIN;
SET LOCAL lock_timeout = '5s';
-- Texto libre de los registros de cualquier modulo (TRADUCCION_FASES_FINALES.md F-B). La cola solo guarda ids; la cache guarda la
-- traduccion mostrada a un lector, POR REGISTRO (nunca se comparte entre registros) y se borra con el registro o a los 30 dias sin uso.
CREATE TABLE IF NOT EXISTS public.text_record_queue (
    module_id VARCHAR(63) NOT NULL, entity VARCHAR(32) NOT NULL, record_id UUID NOT NULL,
    due_at TIMESTAMPTZ NOT NULL, version BIGINT NOT NULL DEFAULT 1, attempts INT NOT NULL DEFAULT 0,
    last_error TEXT NOT NULL DEFAULT '' CHECK (length(last_error) <= 300),
    queued_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    -- Los campos que cambio una persona ('body', 'cf.nota'...): el trabajo evalua solo esos. NULL = todos (el registro se abrio).
    fields TEXT[] CHECK (fields IS NULL OR cardinality(fields) <= 500),
    PRIMARY KEY (module_id, entity, record_id)
);
CREATE INDEX IF NOT EXISTS text_record_queue_due_idx ON public.text_record_queue (module_id, due_at);
-- La limpieza de filas viejas (mas de 62 dias en la cola) recorre este indice, no la tabla.
CREATE INDEX IF NOT EXISTS text_record_queue_queued_idx ON public.text_record_queue (queued_at);
CREATE TABLE IF NOT EXISTS public.text_record_cache (
    module_id VARCHAR(63) NOT NULL, entity VARCHAR(32) NOT NULL, record_id UUID NOT NULL,
    field VARCHAR(80) NOT NULL, language VARCHAR(8) NOT NULL CHECK (language ~ '^[a-z]{2}$'),
    source_hash CHAR(16) NOT NULL, translated_text TEXT NOT NULL CHECK (length(translated_text) <= 20000),
    used_on DATE NOT NULL DEFAULT CURRENT_DATE,
    PRIMARY KEY (module_id, entity, record_id, field, language)
);
CREATE INDEX IF NOT EXISTS text_record_cache_used_idx ON public.text_record_cache (used_on);

-- Encola un registro cuando una persona o un sistema crea o cambia su texto. TG_ARGV: modulo, entidad, campos (columnas TEXT o JSONB).
-- No encola la escritura del propio trabajo (bms.text_intake) ni una importacion (bms.text_import): esos se traducen al abrirlos.
-- Compara campo a campo y, en un JSONB, clave a clave (solo valores de texto): la cola guarda QUE campos cambiaron ('body', 'cf.<clave>') y el
-- trabajo evalua solo esos, nunca los que nadie toco. Una columna que pasa a NULL, o una clave que desaparece (o deja de ser texto) y tenia su
-- original guardado, tambien cuenta: el trabajo quita ese original. Mas de 500 campos cambiados se guardan como NULL (todos). La cache del
-- texto anterior de un campo cambiado se borra siempre (tambien en la escritura del trabajo o de una importacion): no vale para el texto nuevo.
-- Sin cambio de texto sale sin escribir.
CREATE OR REPLACE FUNCTION public.text_record_enqueue() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE n JSONB; o JSONB; f TEXT; k TEXT; v JSONB; changed TEXT[] := '{}';
BEGIN
    -- Un alta del propio trabajo o de una importacion no tiene cache que borrar ni se encola: sale sin calcular nada.
    IF TG_OP = 'INSERT' AND (current_setting('bms.text_intake', true) = 'on' OR current_setting('bms.text_import', true) = 'on') THEN RETURN NEW; END IF;
    n := to_jsonb(NEW);
    IF TG_OP = 'UPDATE' THEN o := to_jsonb(OLD); END IF;
    FOREACH f IN ARRAY TG_ARGV[2:TG_NARGS - 1] LOOP
        CONTINUE WHEN o IS NOT NULL AND (n -> f) IS NOT DISTINCT FROM (o -> f);
        IF jsonb_typeof(n -> f) = 'string' THEN
            -- Una columna vaciada tambien cuenta (el trabajo quita su original); en un alta solo la que tiene texto.
            IF o IS NOT NULL OR btrim(n ->> f, E' \t\r\n\f\x0B') <> '' THEN changed := changed || f; END IF;
        ELSIF jsonb_typeof(n -> f) = 'object' THEN
            FOR k, v IN SELECT e.key, e.value FROM jsonb_each(n -> f) e LOOP
                CONTINUE WHEN jsonb_typeof(v) <> 'string' OR (o IS NOT NULL AND v IS NOT DISTINCT FROM (o -> f -> k));
                IF o IS NOT NULL OR btrim(v #>> '{}', E' \t\r\n\f\x0B') <> '' THEN changed := changed || ('cf.' || k); END IF;
            END LOOP;
        ELSIF o IS NOT NULL AND jsonb_typeof(o -> f) = 'string' THEN
            changed := changed || f;
        END IF;
        IF o IS NOT NULL AND jsonb_typeof(o -> f) = 'object' THEN
            FOR k IN SELECT e.key FROM jsonb_each(o -> f) e
                     WHERE jsonb_typeof(e.value) = 'string' AND jsonb_typeof(n -> f -> e.key) IS DISTINCT FROM 'string' AND (o -> 'text_original') ? ('cf.' || e.key) LOOP
                changed := changed || ('cf.' || k);
            END LOOP;
        END IF;
    END LOOP;
    IF cardinality(changed) = 0 THEN RETURN NEW; END IF;
    IF o IS NOT NULL THEN
        DELETE FROM public.text_record_cache WHERE module_id = TG_ARGV[0] AND entity = TG_ARGV[1] AND record_id = (n ->> 'id')::uuid AND field = ANY(changed);
    END IF;
    IF current_setting('bms.text_intake', true) = 'on' OR current_setting('bms.text_import', true) = 'on' THEN RETURN NEW; END IF;
    INSERT INTO public.text_record_queue (module_id, entity, record_id, due_at, fields)
    VALUES (TG_ARGV[0], TG_ARGV[1], (n ->> 'id')::uuid, CURRENT_TIMESTAMP + INTERVAL '60 seconds', CASE WHEN cardinality(changed) > 500 THEN NULL ELSE changed END)
    ON CONFLICT (module_id, entity, record_id) DO UPDATE SET due_at = EXCLUDED.due_at, version = text_record_queue.version + 1,
        attempts = 0, last_error = '', queued_at = CURRENT_TIMESTAMP,
        fields = CASE WHEN text_record_queue.fields IS NULL OR EXCLUDED.fields IS NULL THEN NULL
                      ELSE (SELECT CASE WHEN count(DISTINCT x) > 500 THEN NULL ELSE array_agg(DISTINCT x ORDER BY x) END
                            FROM unnest(text_record_queue.fields || EXCLUDED.fields) x) END;
    RETURN NEW;
END $$;

-- Solo un registro con algo evaluado tiene cache: el disparador va con WHEN, asi un borrado masivo de filas sin texto evaluado no hace nada
-- (una fila de la cola que quede sin registro la quita el trabajo al no encontrarlo).
CREATE OR REPLACE FUNCTION public.text_record_forget() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    DELETE FROM public.text_record_queue WHERE module_id = TG_ARGV[0] AND entity = TG_ARGV[1] AND record_id = OLD.id;
    DELETE FROM public.text_record_cache WHERE module_id = TG_ARGV[0] AND entity = TG_ARGV[1] AND record_id = OLD.id;
    RETURN OLD;
END $$;

-- Lo que llama la migracion de cada modulo: columna text_original, su CHECK (NOT VALID: no recorre la tabla) y los dos disparadores.
-- cond (opcional) es la condicion WHEN del de encolar, sobre NEW (p. ej. 'NEW.kind = ''note''').
-- Si la tabla ya lo tiene instalado igual (la firma va en el comentario de los disparadores) no toca nada: ni ALTER ni DROP, ningun bloqueo exclusivo.
-- La tabla tiene como mucho 43 caracteres: el nombre de su CHECK (tabla || '_text_original_check') no pasa de los 63 de PostgreSQL.
CREATE OR REPLACE FUNCTION public.text_record_install(tbl TEXT, module TEXT, entity TEXT, fields TEXT[], cond TEXT DEFAULT NULL)
RETURNS void LANGUAGE plpgsql AS $$
DECLARE args TEXT; cols TEXT; sig TEXT; rel REGCLASS;
BEGIN
    IF length(tbl) > 43 THEN RAISE EXCEPTION 'text_record_install: la tabla % pasa de 43 caracteres', tbl; END IF;
    sig := 'text_record:v2:' || md5(concat_ws('|', module, entity, array_to_string(fields, ','), coalesce(cond, '')));
    rel := to_regclass(quote_ident(tbl));
    IF rel IS NOT NULL
       AND EXISTS (SELECT 1 FROM pg_attribute WHERE attrelid = rel AND attname = 'text_original' AND NOT attisdropped)
       AND EXISTS (SELECT 1 FROM pg_constraint WHERE conrelid = rel AND conname = tbl || '_text_original_check')
       AND (SELECT count(*) FROM pg_trigger t WHERE t.tgrelid = rel AND t.tgname IN (tbl || '_text_enqueue', tbl || '_text_forget')
                AND obj_description(t.oid, 'pg_trigger') = sig) = 2 THEN
        RETURN;
    END IF;
    EXECUTE format('ALTER TABLE %I ADD COLUMN IF NOT EXISTS text_original JSONB NOT NULL DEFAULT %L::jsonb', tbl, '{}');
    EXECUTE format('ALTER TABLE %I DROP CONSTRAINT IF EXISTS %I', tbl, tbl || '_text_original_check');
    EXECUTE format('ALTER TABLE %I ADD CONSTRAINT %I CHECK (jsonb_typeof(text_original) = %L) NOT VALID', tbl, tbl || '_text_original_check', 'object');
    SELECT string_agg(quote_literal(f), ', '), string_agg(quote_ident(f), ', ') INTO args, cols FROM unnest(fields) f;
    EXECUTE format('DROP TRIGGER IF EXISTS %I ON %I', tbl || '_text_enqueue', tbl);
    EXECUTE format('CREATE TRIGGER %I AFTER INSERT OR UPDATE OF %s ON %I FOR EACH ROW %s EXECUTE FUNCTION public.text_record_enqueue(%L, %L, %s)',
        tbl || '_text_enqueue', cols, tbl, CASE WHEN cond IS NULL THEN '' ELSE 'WHEN (' || cond || ')' END, module, entity, args);
    EXECUTE format('DROP TRIGGER IF EXISTS %I ON %I', tbl || '_text_forget', tbl);
    EXECUTE format('CREATE TRIGGER %I AFTER DELETE ON %I FOR EACH ROW WHEN (OLD.text_original <> %L::jsonb) EXECUTE FUNCTION public.text_record_forget(%L, %L)',
        tbl || '_text_forget', tbl, '{}', module, entity);
    EXECUTE format('COMMENT ON TRIGGER %I ON %I IS %L', tbl || '_text_enqueue', tbl, sig);
    EXECUTE format('COMMENT ON TRIGGER %I ON %I IS %L', tbl || '_text_forget', tbl, sig);
END $$;
COMMIT;
