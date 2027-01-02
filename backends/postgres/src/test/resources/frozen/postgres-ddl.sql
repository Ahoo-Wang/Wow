-- == wow_format ==
CREATE TABLE IF NOT EXISTS wow_format (structure text COLLATE "C" CONSTRAINT "wow_format__pkey" PRIMARY KEY, version integer NOT NULL);

-- == event_log_registry_and_partitions ==
CREATE TABLE IF NOT EXISTS "wow_log_partition__shop" (
    partition integer CONSTRAINT "wow_log_partition__shop__pkey" PRIMARY KEY,
    sequence bigint NOT NULL
);

CREATE TABLE IF NOT EXISTS wow_log_aggregate (
    context text COLLATE "C" NOT NULL,
    aggregate text COLLATE "C" NOT NULL,
    log_table text COLLATE "C" NOT NULL CONSTRAINT "wow_log_aggregate__log_table_key" UNIQUE,
    access_walk jsonb,
    CONSTRAINT "wow_log_aggregate__pkey" PRIMARY KEY (context, aggregate)
);

-- == event_log_aggregate ==
CREATE TABLE IF NOT EXISTS "wow_log__shop__order" (
    partition integer NOT NULL,
    sequence bigint NOT NULL,
    tenant_id text COLLATE "C" NOT NULL,
    aggregate_id text COLLATE "C",
    version integer,
    command_id text,
    request_id text COLLATE "C" NOT NULL,
    command_type text,
    commit_time bigint,
    events jsonb,
    owner_id text,
    space_id text,
    correlation_id text,
    causation_id text,
    headers text,
    key_changes text,
    transport bytea,
    operator_id text,
    operator_tenant_id text,
    operator_acted_elsewhere boolean,
    access jsonb,
    access_version integer,
    access_as_of_epoch integer,
    append_id text,
    source_append_id text,
    CONSTRAINT "wow_log__shop__order__pkey" PRIMARY KEY (partition, sequence),
    CONSTRAINT "wow_log__shop__order__version_key" UNIQUE (tenant_id, aggregate_id, version),
    CONSTRAINT "wow_log__shop__order__request_key" UNIQUE (tenant_id, request_id),
    CONSTRAINT "wow_log__shop__order__shape" CHECK (
        (partition = -1 AND aggregate_id IS NULL AND version IS NULL AND command_id IS NULL AND command_type IS NULL AND commit_time IS NULL AND events IS NULL AND headers IS NULL AND append_id IS NULL)
        OR (partition >= 0 AND aggregate_id IS NOT NULL AND version IS NOT NULL AND command_id IS NOT NULL AND command_type IS NOT NULL AND commit_time IS NOT NULL AND events IS NOT NULL AND headers IS NOT NULL AND append_id IS NOT NULL)
    )
);

CREATE INDEX IF NOT EXISTS "wow_log__shop__order__key_changes_ix" ON "wow_log__shop__order" (tenant_id, aggregate_id, version) WHERE key_changes IS NOT NULL;

-- == snapshot_and_registry ==
CREATE TABLE IF NOT EXISTS "wow_snapshot__shop__order" (
    first_event_time bigint NOT NULL,
    state_revision integer NOT NULL DEFAULT 1,
    claim_epoch integer NOT NULL DEFAULT 0,
    deleted boolean NOT NULL,
    tenant_id text COLLATE "C" NOT NULL,
    aggregate_id text COLLATE "C" NOT NULL,
    schema_fingerprint text NOT NULL,
    owner_id text COLLATE "C",
    space_id text COLLATE "C",
    first_operator jsonb,
    access jsonb NOT NULL DEFAULT '{}',
    schedules jsonb,
    stale_version integer,
    version integer NOT NULL,
    last_event_time bigint NOT NULL,
    append_id text NOT NULL,
    operator jsonb,
    state jsonb NOT NULL,
    CONSTRAINT "wow_snapshot__shop__order__pkey" PRIMARY KEY (tenant_id, aggregate_id)
);

CREATE INDEX IF NOT EXISTS "wow_snapshot__shop__order__owner_ix" ON "wow_snapshot__shop__order" (tenant_id, owner_id NULLS FIRST, aggregate_id) WHERE NOT deleted;

CREATE INDEX IF NOT EXISTS "wow_snapshot__shop__order__space_ix" ON "wow_snapshot__shop__order" (tenant_id, space_id NULLS FIRST, aggregate_id) WHERE NOT deleted;

CREATE TABLE IF NOT EXISTS wow_snapshot_table (
    structure text COLLATE "C" CONSTRAINT "wow_snapshot_table__pkey" PRIMARY KEY,
    revision integer NOT NULL,
    access_schema text NOT NULL DEFAULT '',
    epoch integer NOT NULL DEFAULT 1,
    rebuilding boolean NOT NULL,
    backfilled boolean NOT NULL,
    fill text NOT NULL,
    removed boolean NOT NULL DEFAULT false,
    generation integer NOT NULL DEFAULT 1,
    marks bigint NOT NULL DEFAULT 0
);

-- == timer_registry ==
CREATE TABLE IF NOT EXISTS wow_timer_aggregate (
    context text COLLATE "C" NOT NULL,
    aggregate text COLLATE "C" NOT NULL,
    timer_table text COLLATE "C" NOT NULL CONSTRAINT "wow_timer_aggregate__timer_table_key" UNIQUE,
    CONSTRAINT "wow_timer_aggregate__pkey" PRIMARY KEY (context, aggregate)
);

-- == timer_aggregate ==
CREATE TABLE IF NOT EXISTS "wow_timer__shop__order" (
    aggregate_tenant_id text COLLATE "C" NOT NULL,
    aggregate_id text COLLATE "C" NOT NULL,
    key text COLLATE "C" NOT NULL,
    timer_id text COLLATE "C" NOT NULL,
    version integer NOT NULL,
    partition integer NOT NULL,
    rule text NOT NULL,
    slot bigint NOT NULL,
    due_at bigint NOT NULL,
    slot_due_at bigint NOT NULL,
    target_context text COLLATE "C" NOT NULL,
    target_aggregate text COLLATE "C" NOT NULL,
    target_tenant_id text COLLATE "C" NOT NULL,
    target_id text COLLATE "C" NOT NULL,
    command_type text NOT NULL,
    body text NOT NULL,
    source_request_id text NOT NULL,
    source_append_id text NOT NULL,
    correlation_id text,
    causation_id text,
    headers text NOT NULL,
    status text NOT NULL,
    attempts integer NOT NULL,
    outcome text,
    operator_id text,
    operator_tenant_id text,
    operator_acted_elsewhere boolean,
    owner_id text,
    space_id text,
    skipped bigint NOT NULL,
    expire_from bigint,
    CONSTRAINT "wow_timer__shop__order__pkey" PRIMARY KEY (aggregate_tenant_id, aggregate_id, key)
);

CREATE INDEX IF NOT EXISTS "wow_timer__shop__order__due" ON "wow_timer__shop__order" (partition, due_at, timer_id) WHERE status IN ('pending', 'firing', 'parking');

CREATE INDEX IF NOT EXISTS "wow_timer__shop__order__parked" ON "wow_timer__shop__order" (target_context, target_aggregate, target_tenant_id, target_id) WHERE status IN ('parking', 'parked');

-- == reservation_aggregate ==
CREATE TABLE IF NOT EXISTS "wow_reservation__shop__order" (
    tenant_id text COLLATE "C" NOT NULL,
    namespace text COLLATE "C" NOT NULL,
    key_digest text COLLATE "C" NOT NULL,
    reservation text COLLATE "C" NOT NULL,
    CONSTRAINT "wow_reservation__shop__order__pkey" PRIMARY KEY (tenant_id, namespace, key_digest)
);

-- == failure_ledger ==
CREATE TABLE IF NOT EXISTS "wow_failure_ledger" (
            service text COLLATE "C" NOT NULL,
            subscription_context text COLLATE "C" NOT NULL,
            subscription text COLLATE "C" NOT NULL,
            context text COLLATE "C" NOT NULL,
            aggregate text COLLATE "C" NOT NULL,
            tenant_id text COLLATE "C" NOT NULL,
            aggregate_id text COLLATE "C" NOT NULL,
            parking_id text COLLATE "C" NOT NULL,
            partition integer NOT NULL,
            from_version integer NOT NULL,
            reason text NOT NULL,
            failed_at bigint NOT NULL,
            from_position bigint,
            from_incarnation text,
            skip_only boolean NOT NULL DEFAULT false,
            retries integer NOT NULL DEFAULT 0,
last_retry_at bigint,
retry_max_retries integer,
retry_initial_backoff_millis bigint,
retry_claim_ttl_millis bigint,
recoverable text NOT NULL DEFAULT 'unknown',
request text,
next_attempt_at bigint,
revision bigint NOT NULL DEFAULT 0,
            parked boolean NOT NULL DEFAULT true,
            skipped_from bigint,
            skipped_through bigint,
            awaited text,
            held_through bigint,
            CONSTRAINT "wow_failure_ledger__pkey" PRIMARY KEY (service, subscription_context, subscription, context, aggregate, tenant_id, aggregate_id)
        );

CREATE INDEX IF NOT EXISTS "wow_failure_ledger__due" ON "wow_failure_ledger" (service, subscription_context, subscription, partition, next_attempt_at, context, aggregate, tenant_id, aggregate_id);

CREATE INDEX IF NOT EXISTS "wow_failure_ledger__tenant" ON "wow_failure_ledger" (service, subscription_context, subscription, tenant_id, context, aggregate, aggregate_id);

-- == checkpoint ==
CREATE TABLE IF NOT EXISTS wow_checkpoint (
    service text COLLATE "C" NOT NULL,
    lease_group text COLLATE "C" NOT NULL,
    incarnation text COLLATE "C" NOT NULL,
    subscription text COLLATE "C" NOT NULL,
    partition integer NOT NULL,
    position bigint NOT NULL,
    leader_epoch integer,
    CONSTRAINT "wow_checkpoint__pkey" PRIMARY KEY (service, lease_group, incarnation, subscription, partition)
);

-- == lease_and_member ==
CREATE TABLE IF NOT EXISTS wow_lease (
    service text COLLATE "C" NOT NULL,
    lease_group text COLLATE "C" NOT NULL,
    partition integer NOT NULL,
    owner text NOT NULL,
    epoch bigint NOT NULL,
    expires_at bigint NOT NULL,
    CONSTRAINT "wow_lease__pkey" PRIMARY KEY (service, lease_group, partition)
);

CREATE TABLE IF NOT EXISTS wow_lease_member (
    service text COLLATE "C" NOT NULL,
    membership text COLLATE "C" NOT NULL,
    node text COLLATE "C" NOT NULL,
    address text NOT NULL,
    expires_at bigint NOT NULL,
    groups text[] NOT NULL DEFAULT '{}',
    wow_version text,
    CONSTRAINT "wow_lease_member__pkey" PRIMARY KEY (service, membership, node)
);

-- == database_life ==
CREATE UNLOGGED TABLE IF NOT EXISTS wow_database_life (
    id integer NOT NULL,
    life text COLLATE "C" NOT NULL,
    CONSTRAINT "wow_database_life__pkey" PRIMARY KEY (id),
    CONSTRAINT "wow_database_life__one" CHECK (id = 1)
);

