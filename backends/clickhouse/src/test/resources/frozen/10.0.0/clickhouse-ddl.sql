CREATE TABLE IF NOT EXISTS `default`.`wow_catalog`
(
    `format` UInt32,
    `database` String,
    `table` String,
    `table_uuid` UUID,
    `role` LowCardinality(String),
    `service` String,
    `context` String,
    `aggregate` String,
    `ownership` LowCardinality(String),
    `tenant_column` String,
    `owner_column` String,
    `space_column` String,
    `sensitive` Array(Tuple(path String, level String, mask String, event String, revision UInt32)),
    `references` Array(Tuple(path String, context String, aggregate String)),
    `event_revisions` Map(String, UInt32),
    `fingerprint` String,
    `columns_hash` String,
    `columns` Array(Tuple(name String, type String)),
    `access` LowCardinality(String),
    `declared_paths` Array(String),
    `access_attributes` Array(Tuple(name String, type String, multiple Bool)),
    `access_policy_mode` LowCardinality(String),
    `access_policy_digest` String,
    `access_policy_rule` String,
    `path_types` String,
    `written_at` DateTime64(3, 'UTC') DEFAULT now64(3),
    `writer` String MATERIALIZED currentUser(),
    CONSTRAINT writer_is_the_account CHECK writer = currentUser()
)
ENGINE = ReplacingMergeTree(written_at)
ORDER BY (`database`, `table`, fingerprint, writer);

CREATE TABLE IF NOT EXISTS `default`.`shop__order__state_events`
(
    `id` String CODEC(ZSTD(1)),
    `tenant_id` String CODEC(ZSTD(1)),
    `aggregate_id` String,
    `version` UInt32 CODEC(Delta, ZSTD(1)),
    `command_id` String CODEC(ZSTD(1)),
    `request_id` String CODEC(ZSTD(1)),
    `command_type` LowCardinality(String),
    `commit_time` DateTime64(3, 'UTC') CODEC(Delta, ZSTD(1)),
    `owner_id` String CODEC(ZSTD(1)),
    `space_id` String CODEC(ZSTD(1)),
    `deleted` Bool,
    `access` String CODEC(ZSTD(1)),
    `correlation_id` String CODEC(ZSTD(1)),
    `causation_id` String CODEC(ZSTD(1)),
    `headers` Map(String, String) CODEC(ZSTD(1)),
    `operator_id` String CODEC(ZSTD(1)),
    `operator_tenant_id` String CODEC(ZSTD(1)),
    `operator_acted_elsewhere` Bool,
    `events` Array(Tuple(name LowCardinality(String), revision UInt32, body String, index UInt32)) CODEC(ZSTD(1)),
    `state` String CODEC(ZSTD(1)),
    `schema_fingerprint` String CODEC(ZSTD(1)),
    `state_numbers` Map(String, String) CODEC(ZSTD(1)),
    `access_as_of` UInt32 CODEC(Delta, ZSTD(1)),
    `access_as_of_epoch` UInt32 CODEC(Delta, ZSTD(1))
)
ENGINE = ReplacingMergeTree
PARTITION BY toYYYYMM(commit_time)
ORDER BY (tenant_id, aggregate_id, version)
SETTINGS non_replicated_deduplication_window = 1000
COMMENT 'wow-sink-format:1';

CREATE TABLE IF NOT EXISTS `default`.`shop__order__state`
(
    `id` String CODEC(ZSTD(1)),
    `tenant_id` String CODEC(ZSTD(1)),
    `aggregate_id` String,
    `version` UInt32 CODEC(Delta, ZSTD(1)),
    `command_id` String CODEC(ZSTD(1)),
    `request_id` String CODEC(ZSTD(1)),
    `command_type` LowCardinality(String),
    `commit_time` DateTime64(3, 'UTC') CODEC(Delta, ZSTD(1)),
    `owner_id` String CODEC(ZSTD(1)),
    `space_id` String CODEC(ZSTD(1)),
    `deleted` Bool,
    `access` String CODEC(ZSTD(1)),
    `correlation_id` String CODEC(ZSTD(1)),
    `causation_id` String CODEC(ZSTD(1)),
    `operator_id` String CODEC(ZSTD(1)),
    `operator_tenant_id` String CODEC(ZSTD(1)),
    `operator_acted_elsewhere` Bool,
    `state` String CODEC(ZSTD(1)),
    `schema_fingerprint` String CODEC(ZSTD(1)),
    `state_numbers` Map(String, String) CODEC(ZSTD(1)),
    `access_as_of` UInt32 CODEC(Delta, ZSTD(1)),
    `access_as_of_epoch` UInt32 CODEC(Delta, ZSTD(1)),
    `replacing_order` UInt128 MATERIALIZED bitOr(bitShiftLeft(toUInt128(version), 64), bitOr(bitShiftLeft(toUInt128(access_as_of), 32), toUInt128(access_as_of_epoch))) COMMENT 'wow:566a5e8e0c7317c8',
    `access_owner` Nullable(String) MATERIALIZED JSONExtract(access, 'owner', 'Nullable(String)') COMMENT 'wow:cb2ca92a12a84185',
    `access_space` Nullable(String) MATERIALIZED JSONExtract(access, 'space', 'Nullable(String)') COMMENT 'wow:d04ee76ae254029d',
    `access_region` Nullable(String) MATERIALIZED JSONExtract(access, 'region', 'Nullable(String)') COMMENT 'wow:3cec419923a4884d',
    `access_colors` Array(String) MATERIALIZED JSONExtract(access, 'colors', 'Array(String)') COMMENT 'wow:78da47fb54e60b3e',
    `access_rank` Nullable(Int64) MATERIALIZED JSONExtract(access, 'rank', 'Nullable(Int64)') COMMENT 'wow:a33f2d0cb67d3537',
    `access_vip` Nullable(Bool) MATERIALIZED JSONExtract(access, 'vip', 'Nullable(Bool)') COMMENT 'wow:83d9f0bd5265cb68',
    `status` String MATERIALIZED JSONExtractString(state, 'status') COMMENT 'wow:7770d215250c3cc1',
    `note` Nullable(String) MATERIALIZED JSONExtract(state, 'note', 'Nullable(String)') COMMENT 'wow:8e528fd6dd433f30',
    `buyerId` String MATERIALIZED JSONExtractString(state, 'buyerId') COMMENT 'wow:77169d51a4358757',
    `phone` String MATERIALIZED JSONExtractString(state, 'phone') COMMENT 'wow:7485025bcdf8afd2',
    `quantity` Int64 MATERIALIZED JSONExtract(state, 'quantity', 'Int64') COMMENT 'wow:de224aeb8bf7629c',
    `units` Int256 MATERIALIZED toInt256OrZero(state_numbers['units']) COMMENT 'wow:c09e0518a2a71e0c',
    `total` Decimal(76, 38) MATERIALIZED toDecimal256OrZero(state_numbers['total'], 38) COMMENT 'wow:4911008890d2a307',
    `discount` Nullable(Decimal(76, 38)) MATERIALIZED toDecimal256OrNull(state_numbers['discount'], 38) COMMENT 'wow:a539c666b4fa2204',
    `rate` Float64 MATERIALIZED JSONExtract(state, 'rate', 'Float64') COMMENT 'wow:7bd9491e8e41a742',
    `paid` Bool MATERIALIZED JSONExtract(state, 'paid', 'Bool') COMMENT 'wow:9239a7d46de01f6e',
    `state_version` Int64 MATERIALIZED JSONExtract(state, 'version', 'Int64') COMMENT 'wow:4e0c748d3474d842'
)
ENGINE = ReplacingMergeTree(replacing_order)
ORDER BY (tenant_id, aggregate_id)
SETTINGS non_replicated_deduplication_window = 1000
COMMENT 'wow-sink-format:1';

CREATE TABLE IF NOT EXISTS `default`.`shop__order__events`
(
    `id` String CODEC(ZSTD(1)),
    `tenant_id` String CODEC(ZSTD(1)),
    `aggregate_id` String,
    `version` UInt32 CODEC(Delta, ZSTD(1)),
    `event_index` UInt32,
    `event_name` LowCardinality(String),
    `event_revision` UInt32,
    `body` String CODEC(ZSTD(1)),
    `command_id` String CODEC(ZSTD(1)),
    `request_id` String CODEC(ZSTD(1)),
    `command_type` LowCardinality(String),
    `commit_time` DateTime64(3, 'UTC') CODEC(Delta, ZSTD(1)),
    `owner_id` String CODEC(ZSTD(1)),
    `space_id` String CODEC(ZSTD(1)),
    `correlation_id` String CODEC(ZSTD(1)),
    `causation_id` String CODEC(ZSTD(1))
)
ENGINE = ReplacingMergeTree
PARTITION BY toYYYYMM(commit_time)
ORDER BY (tenant_id, aggregate_id, version, event_index)
SETTINGS non_replicated_deduplication_window = 1000
COMMENT 'wow-sink-format:1';

CREATE MATERIALIZED VIEW IF NOT EXISTS `default`.`shop__order__state_mv` TO `default`.`shop__order__state` AS
(SELECT id, tenant_id, aggregate_id, version, command_id, request_id, command_type, commit_time, owner_id, space_id, deleted, access, correlation_id, causation_id, operator_id, operator_tenant_id, operator_acted_elsewhere, state, schema_fingerprint, state_numbers, access_as_of, access_as_of_epoch
FROM `default`.`shop__order__state_events`)
COMMENT 'wow-sink-format:1';

CREATE MATERIALIZED VIEW IF NOT EXISTS `default`.`shop__order__events_mv` TO `default`.`shop__order__events` AS
(SELECT id, tenant_id, aggregate_id, version, toUInt32(event.index + 1) AS event_index, event.name AS event_name, event.revision AS event_revision, event.body AS body, command_id, request_id, command_type, commit_time, owner_id, space_id, correlation_id, causation_id
FROM `default`.`shop__order__state_events`
ARRAY JOIN events AS event)
COMMENT 'wow-sink-format:1';

CREATE OR REPLACE VIEW `default`.`shop__order__state_flat` AS
SELECT `id`, `tenant_id`, `aggregate_id`, `version`, `commit_time`, `owner_id`, `space_id`, `deleted`, `access`, `access_owner`, `access_space`, `access_region`, `access_colors`, `access_rank`, `access_vip`, `status`, `note`, `buyerId`, `phone`, `quantity`, `units`, `total`, `discount`, `rate`, `paid`, `state_version`
FROM `default`.`shop__order__state` FINAL
COMMENT 'wow-sink-format:1 wow-sink-flat:2b60a4be0a1023f4';
