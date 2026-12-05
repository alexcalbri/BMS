BEGIN;

-- A migration never waits long for a lock: with the module's screens in use it fails (and is retried) instead of queueing every request behind it.
SET LOCAL lock_timeout = '5s';

-- Translations of what the company writes in the lead form (CRM 0.45.0). label, options and name keep the text in the BASE language of the
-- company (companies.default_language): they stay the value, the identifier and what the leads store. These columns hold what a person wrote
-- or corrected in another language, by language code ({"en": "Check-in"}); what is not here is translated by the provider of the CRM.
-- options_translations: base option -> {language: text}.
--
-- label_translatable / options_translatable: what the staff wrote in the field editor and so MAY be sent to the external translator (the label,
-- and the list of options). A field made by an import, an extension or an agent has its label (a column heading) and its options (values of
-- the rows: names of customers) outside, so those are never sent; the defaults (false, empty) are also what every field that already exists keeps.
ALTER TABLE crm_field_definitions
    ADD COLUMN IF NOT EXISTS label_translations JSONB NOT NULL DEFAULT '{}'::jsonb,
    ADD COLUMN IF NOT EXISTS options_translations JSONB NOT NULL DEFAULT '{}'::jsonb,
    ADD COLUMN IF NOT EXISTS label_translatable BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN IF NOT EXISTS options_translatable JSONB NOT NULL DEFAULT '[]'::jsonb;

ALTER TABLE crm_field_sections
    ADD COLUMN IF NOT EXISTS name_translations JSONB NOT NULL DEFAULT '{}'::jsonb;

COMMIT;
