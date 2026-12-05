BEGIN;

-- A migration never waits long for a lock: with the module's screens in use it fails (and is retried) instead of queueing every request behind it.
SET LOCAL lock_timeout = '5s';

-- "Campos personalizados" is no longer a section: every custom field lives in a real section of the lead form (CRM 0.45.0). The fields
-- without section, or whose section is missing, move to the section with the data of the lead (system_key 'customer', V020). From now on
-- the section is required and a section with fields cannot be deleted by the database: the CRM moves the fields of a deleted section first.
DO $$
DECLARE
    home UUID;
BEGIN
    SELECT id INTO home FROM crm_field_sections WHERE system_key = 'customer';
    IF home IS NULL THEN
        -- A company that lost the system section: it is created again (as V020 and the Clientes V014 do), first position, renaming a section of
        -- the company that already uses the name so the names stay unique.
        UPDATE crm_field_sections SET name = left(name, 50) || ' (propia)' WHERE lower(name) = 'datos del cliente';
        home := gen_random_uuid();
        INSERT INTO crm_field_sections (id, name, position, system_key) VALUES (home, 'Datos del cliente', 0, 'customer');
    END IF;
    UPDATE crm_field_definitions SET section_id = home
    WHERE section_id IS NULL OR NOT EXISTS (SELECT 1 FROM crm_field_sections s WHERE s.id = crm_field_definitions.section_id);
END
$$;

-- The foreign key of V019 was ON DELETE SET NULL: it becomes RESTRICT.
DO $$
DECLARE
    constraint_name TEXT;
BEGIN
    FOR constraint_name IN
        SELECT c.conname FROM pg_constraint c
        WHERE c.conrelid = 'crm_field_definitions'::regclass AND c.contype = 'f' AND c.confrelid = 'crm_field_sections'::regclass
    LOOP
        EXECUTE format('ALTER TABLE crm_field_definitions DROP CONSTRAINT %I', constraint_name);
    END LOOP;
END
$$;
ALTER TABLE crm_field_definitions
    ADD CONSTRAINT crm_field_definitions_section_id_fkey FOREIGN KEY (section_id) REFERENCES crm_field_sections(id) ON DELETE RESTRICT;
ALTER TABLE crm_field_definitions ALTER COLUMN section_id SET NOT NULL;

COMMIT;
