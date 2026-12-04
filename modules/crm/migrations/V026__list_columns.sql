BEGIN;

-- Default order of the columns of the Leads list for the company (keys separated by commas: stage,owners,interest...). The first
-- column (the lead's name) is fixed and not in it. '' = the order of the CRM. Each user may reorder them on top of this: the Core keeps
-- that preference per user (UiGroupedTable.prefsId). Unknown keys are ignored when it is read.
ALTER TABLE crm_settings
    ADD COLUMN IF NOT EXISTS list_columns TEXT NOT NULL DEFAULT '' CHECK (length(list_columns) <= 500);

COMMIT;
