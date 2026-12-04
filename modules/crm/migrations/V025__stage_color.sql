BEGIN;

-- Color the company picks for a stage in the Leads table (one of the 12 names of the app palette). NULL = automatic: the
-- color that goes with the tone of the stage, so nothing changes until somebody chooses one.
ALTER TABLE crm_stages
    ADD COLUMN IF NOT EXISTS color VARCHAR(8)
        CHECK (color IN ('gray', 'blue', 'navy', 'purple', 'pink', 'red', 'orange', 'yellow', 'lime', 'green', 'teal', 'brown'));

COMMIT;
