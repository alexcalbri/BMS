BEGIN;

-- A migration never waits long for a lock: with the module's screens in use it fails (and is retried) instead of queueing every request behind it.
SET LOCAL lock_timeout = '5s';

-- Translations of what the company writes for the custom fields of Clientes (0.16.0). label and options keep the text in the BASE language:
-- Spanish, whatever companies.default_language is. They stay the value the customers store (options), the identifier a person sees and what
-- the uniqueness of a name is checked on. These columns hold what a person wrote or corrected in another language, by language code
-- ({"en": "Address"}); what is not here is translated automatically (Core's TextTranslation, with cache) when somebody reads in that language.
-- options_translations: base option -> {language: text}.
--
-- label_translatable / options_translatable: what the staff wrote in the field editor and so MAY be sent to the external translator (the label,
-- and the list of options). A field made by an import, an extension or an agent has its label (a column heading) and its options (values of
-- the rows: names of customers) outside, so those are never sent; the defaults (false, empty) are also what every field that already exists keeps.
ALTER TABLE customer_field_definitions
    ADD COLUMN IF NOT EXISTS label_translations JSONB NOT NULL DEFAULT '{}'::jsonb,
    ADD COLUMN IF NOT EXISTS options_translations JSONB NOT NULL DEFAULT '{}'::jsonb,
    ADD COLUMN IF NOT EXISTS label_translatable BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN IF NOT EXISTS options_translatable JSONB NOT NULL DEFAULT '[]'::jsonb;

COMMIT;
