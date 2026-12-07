BEGIN;

-- In-app assistant in Server mode (GLOBAL_AGENT.md, Core 0.27.0): the conversations of the server owner and of the server
-- administrators live in the control database, so the assistant needs no server company (bms_servidor). The same tables
-- as in a company database, with the final shape of tenant V018-V022, so the same store serves both. Idempotent.
-- user_id is a central account (application_users of this database): deleting the person deletes their conversations.

CREATE TABLE IF NOT EXISTS public.assistant_conversations (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES public.application_users (id) ON DELETE CASCADE,
    -- Always "self" here (the person's own central session); the column keeps the store the same as in a company.
    owner_key TEXT NOT NULL CHECK (pg_catalog.length(owner_key) BETWEEN 1 AND 200),
    title TEXT NOT NULL DEFAULT '',
    state TEXT NOT NULL DEFAULT 'idle' CHECK (state IN ('idle', 'running', 'awaiting_confirmation', 'closed')),
    -- While a turn runs: when its lease ends and the turn that holds it (every write of a turn checks it).
    lease_until TIMESTAMPTZ NULL,
    lease_token UUID NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    archived_at TIMESTAMPTZ NULL,
    -- What needs the person's attention on another device: when they last opened it, when its last turn finished.
    last_read_at TIMESTAMPTZ NULL,
    finished_at TIMESTAMPTZ NULL,
    -- Always NULL here: the control database has no inbox (the store reads the column as in a company).
    notification_id UUID NULL
);

CREATE INDEX IF NOT EXISTS assistant_conversations_owner_idx
    ON public.assistant_conversations (user_id, owner_key, updated_at DESC);
CREATE INDEX IF NOT EXISTS assistant_conversations_updated_idx ON public.assistant_conversations (updated_at);
CREATE INDEX IF NOT EXISTS assistant_conversations_attention_idx
    ON public.assistant_conversations (user_id, owner_key)
    WHERE archived_at IS NULL AND (state = 'awaiting_confirmation' OR finished_at IS NOT NULL);

-- The messages exactly as they are sent to the API again. Append-only for the runtime role (SELECT, INSERT): they go
-- only with their conversation (ON DELETE CASCADE, run as the table owner).
CREATE TABLE IF NOT EXISTS public.assistant_messages (
    id BIGSERIAL PRIMARY KEY,
    conversation_id UUID NOT NULL REFERENCES public.assistant_conversations (id) ON DELETE CASCADE,
    role TEXT NOT NULL CHECK (role IN ('user', 'assistant', 'notice')),
    content JSONB NOT NULL CHECK (pg_catalog.jsonb_typeof(content) OPERATOR(pg_catalog.=) 'array'),
    model TEXT NULL,
    stop_reason TEXT NULL,
    input_tokens BIGINT NOT NULL DEFAULT 0,
    output_tokens BIGINT NOT NULL DEFAULT 0,
    cache_read_input_tokens BIGINT NOT NULL DEFAULT 0,
    cache_creation_input_tokens BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS assistant_messages_conversation_idx ON public.assistant_messages (conversation_id, id);

-- The tool calls of a turn paused for the person's confirmation (with the card's preview and its fingerprint).
CREATE TABLE IF NOT EXISTS public.assistant_pending_calls (
    id UUID PRIMARY KEY,
    conversation_id UUID NOT NULL REFERENCES public.assistant_conversations (id) ON DELETE CASCADE,
    position INTEGER NOT NULL,
    tool_use_id TEXT NOT NULL,
    tool_name TEXT NOT NULL,
    arguments JSONB NOT NULL,
    label TEXT NOT NULL,
    module_name TEXT NOT NULL,
    destructive BOOLEAN NOT NULL DEFAULT FALSE,
    summary JSONB NOT NULL DEFAULT '[]',
    status TEXT NOT NULL CHECK (status IN ('pending', 'approved', 'rejected', 'executing', 'done')),
    result JSONB NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    decided_at TIMESTAMPTZ NULL,
    preview JSONB NOT NULL DEFAULT '[]',
    preview_error TEXT NULL,
    outbound BOOLEAN NOT NULL DEFAULT FALSE,
    preview_hash TEXT NULL,
    UNIQUE (conversation_id, tool_use_id)
);

CREATE INDEX IF NOT EXISTS assistant_pending_calls_expiry_idx ON public.assistant_pending_calls (status, expires_at);

-- Token usage per day, person and key (always "server" here), for the monthly limit of the "servidor" entry and the
-- usage screens. counted_tokens = input + cache creation + output + ceil(cache read / 10). No foreign key: the usage
-- of a deleted person still counts for the month.
CREATE TABLE IF NOT EXISTS public.assistant_usage (
    day DATE NOT NULL,
    user_id UUID NOT NULL,
    key_source TEXT NOT NULL CHECK (key_source IN ('server', 'company')),
    requests BIGINT NOT NULL DEFAULT 0,
    input_tokens BIGINT NOT NULL DEFAULT 0,
    output_tokens BIGINT NOT NULL DEFAULT 0,
    cache_read_input_tokens BIGINT NOT NULL DEFAULT 0,
    cache_creation_input_tokens BIGINT NOT NULL DEFAULT 0,
    counted_tokens BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (day, user_id, key_source)
);

COMMIT;
