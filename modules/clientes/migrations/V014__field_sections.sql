BEGIN;

-- A migration never waits long for a lock: with the module's screens in use it fails (and is retried) instead of queueing every request behind it.
SET LOCAL lock_timeout = '5s';

-- Sections of the custom fields of Clientes (0.16.0). Every field lives in a section; there is no section "Campos personalizados".
-- name is in the BASE language (Spanish); name_translations holds what a person wrote in other languages ({"en": "..."}).
-- The system section (system_key = 'customer', "Datos del cliente") is created in every company, cannot be deleted and is where the
-- existing fields, the fields that arrive without section (the CRM and Membresia insert rows straight into customer_field_definitions)
-- and the fields of a deleted section go.
CREATE TABLE IF NOT EXISTS customer_field_sections (
    id UUID NOT NULL,
    name TEXT NOT NULL CHECK (length(trim(name)) > 0 AND length(name) <= 60),
    name_translations JSONB NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(name_translations) = 'object'),
    position INTEGER NOT NULL DEFAULT 0 CHECK (position >= 0),
    system_key TEXT CHECK (system_key IS NULL OR system_key IN ('customer')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT customer_field_sections_pkey PRIMARY KEY (id)
);

CREATE UNIQUE INDEX IF NOT EXISTS customer_field_sections_system_key_idx ON customer_field_sections (system_key) WHERE system_key IS NOT NULL;
CREATE UNIQUE INDEX IF NOT EXISTS customer_field_sections_name_idx ON customer_field_sections (lower(name));

INSERT INTO customer_field_sections (id, name, position, system_key)
SELECT gen_random_uuid(), 'Datos del cliente', 0, 'customer'
WHERE NOT EXISTS (SELECT 1 FROM customer_field_sections WHERE system_key = 'customer');

ALTER TABLE customer_field_definitions ADD COLUMN IF NOT EXISTS section_id UUID;

UPDATE customer_field_definitions SET section_id = (SELECT id FROM customer_field_sections WHERE system_key = 'customer') WHERE section_id IS NULL;

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conrelid = 'customer_field_definitions'::regclass AND conname = 'customer_field_definitions_section_id_fkey') THEN
        ALTER TABLE customer_field_definitions
            ADD CONSTRAINT customer_field_definitions_section_id_fkey FOREIGN KEY (section_id) REFERENCES customer_field_sections(id) ON DELETE RESTRICT;
    END IF;
END
$$;
ALTER TABLE customer_field_definitions ALTER COLUMN section_id SET NOT NULL;
CREATE INDEX IF NOT EXISTS customer_field_definitions_section_idx ON customer_field_definitions (section_id);

-- A field written without section (an old app, the CRM or Membresia importing, an agent) goes to the system section: a write that leaves
-- section_id empty is completed before the NOT NULL check.
CREATE OR REPLACE FUNCTION customer_field_definitions_default_section() RETURNS trigger AS $$
BEGIN
    IF NEW.section_id IS NULL THEN
        SELECT id INTO NEW.section_id FROM customer_field_sections WHERE system_key = 'customer';
    END IF;
    RETURN NEW;
END
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS customer_field_definitions_default_section ON customer_field_definitions;
CREATE TRIGGER customer_field_definitions_default_section
    BEFORE INSERT OR UPDATE OF section_id ON customer_field_definitions
    FOR EACH ROW EXECUTE FUNCTION customer_field_definitions_default_section();

-- Deleting a section moves its fields to the system section first (the foreign key would refuse otherwise).
CREATE OR REPLACE FUNCTION customer_field_sections_move_fields() RETURNS trigger AS $$
BEGIN
    IF OLD.system_key IS NULL THEN
        UPDATE customer_field_definitions SET section_id = (SELECT id FROM customer_field_sections WHERE system_key = 'customer')
        WHERE section_id = OLD.id;
    END IF;
    RETURN OLD;
END
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS customer_field_sections_move_fields ON customer_field_sections;
CREATE TRIGGER customer_field_sections_move_fields
    BEFORE DELETE ON customer_field_sections
    FOR EACH ROW EXECUTE FUNCTION customer_field_sections_move_fields();

-- The system section cannot be deleted. The check runs when the transaction ends, so copying a company's settings (which empties and refills
-- the table inside one transaction) still works.
CREATE OR REPLACE FUNCTION customer_field_sections_keep_system() RETURNS trigger AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM customer_field_sections WHERE system_key = OLD.system_key) THEN
        RAISE EXCEPTION 'The section % of the customer fields cannot be deleted', OLD.system_key;
    END IF;
    RETURN NULL;
END
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS customer_field_sections_keep_system ON customer_field_sections;
CREATE CONSTRAINT TRIGGER customer_field_sections_keep_system
    AFTER DELETE ON customer_field_sections
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW WHEN (OLD.system_key IS NOT NULL)
    EXECUTE FUNCTION customer_field_sections_keep_system();

COMMIT;
