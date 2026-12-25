-- The access scale check's warehouse (bench.sh measure): 100,000 accounts in each of two tenants, the caller's `(0)`
-- and another, in the Sink's `_state` (its DDL without the history and without its flat columns, which no query here
-- reads: its stored columns and the access columns the access restriction reads, held to the Sink's by
-- ScaleCheckDdlTest), 1,000,000 rows of a dataset over them in each tenant, ten rows an account, and two catalog-style
-- joined views over them (`account_rows_joined` without hidden access columns for the semi-join baseline, and
-- `account_rows_inlined` carrying hidden `__access_a_*` columns, #10382). An account's owner
-- is one of 100 (`u0` to `u99`), and half of the accounts have a second commit that moved them to another owner, in a
-- part of its own that merges stay off, so `FINAL` merges them on every query. Statements end with a semicolon at the
-- end of a line.

CREATE TABLE IF NOT EXISTS `default`.`transfer__account__state`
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
    `access_space` Nullable(String) MATERIALIZED JSONExtract(access, 'space', 'Nullable(String)') COMMENT 'wow:d04ee76ae254029d'
)
ENGINE = ReplacingMergeTree(replacing_order)
ORDER BY (tenant_id, aggregate_id)
SETTINGS non_replicated_deduplication_window = 1000
COMMENT 'wow-sink-format:1';

SYSTEM STOP MERGES `default`.`transfer__account__state`;

INSERT INTO `default`.`transfer__account__state` (id, tenant_id, aggregate_id, version, owner_id, access)
SELECT concat(tenant, '/a', toString(number), '@1'), tenant, concat('a', toString(number)), 1,
       concat('u', toString((number + 50) % 100)),
       concat('{"owner":"u', toString((number + 50) % 100), '","space":null}')
FROM numbers(100000) ARRAY JOIN ['(0)', 'other'] AS tenant;

INSERT INTO `default`.`transfer__account__state` (id, tenant_id, aggregate_id, version, owner_id, access)
SELECT concat(tenant, '/a', toString(number), '@2'), tenant, concat('a', toString(number)), 2,
       concat('u', toString(number % 100)),
       concat('{"owner":"u', toString(number % 100), '","space":null}')
FROM numbers(100000) ARRAY JOIN ['(0)', 'other'] AS tenant
WHERE number % 2 = 0;

CREATE TABLE IF NOT EXISTS `default`.`account_rows`
(
    `id` String,
    `tenant_id` String,
    `account_id` String,
    `branch` LowCardinality(String),
    `amount` Decimal(18, 2),
    `created_at` DateTime64(3, 'UTC')
)
ENGINE = MergeTree
ORDER BY (tenant_id, id);

INSERT INTO `default`.`account_rows`
SELECT concat('r', toString(number)), tenant, concat('a', toString(intDiv(number, 10))),
       concat('b', toString(number % 10)), toDecimal64(number % 1000, 2),
       fromUnixTimestamp64Milli(toInt64(1760000000000 + number * 1000), 'UTC')
FROM numbers(1000000) ARRAY JOIN ['(0)', 'other'] AS tenant;

CREATE OR REPLACE VIEW `default`.`account_rows_joined` AS
SELECT
    `r`.`id` AS `id`,
    `r`.`tenant_id` AS `tenant_id`,
    `r`.`account_id` AS `account_id`,
    `r`.`branch` AS `branch`,
    `r`.`amount` AS `amount`,
    `r`.`created_at` AS `created_at`
FROM `default`.`account_rows` AS `r`
GLOBAL INNER JOIN (SELECT `tenant_id`, `aggregate_id` FROM `default`.`transfer__account__state` FINAL) AS `a`
    ON `r`.`tenant_id` = `a`.`tenant_id` AND `r`.`account_id` = `a`.`aggregate_id`;

CREATE OR REPLACE VIEW `default`.`account_rows_inlined` AS
SELECT
    `r`.`id` AS `id`,
    `r`.`tenant_id` AS `tenant_id`,
    `r`.`account_id` AS `account_id`,
    `r`.`branch` AS `branch`,
    `r`.`amount` AS `amount`,
    `r`.`created_at` AS `created_at`,
    `a`.`access` AS `__access_a__raw`,
    `a`.`access_owner` AS `__access_a_owner`,
    `a`.`access_space` AS `__access_a_space`
FROM `default`.`account_rows` AS `r`
GLOBAL INNER JOIN (SELECT `tenant_id`, `aggregate_id`, `access`, `access_owner`, `access_space` FROM `default`.`transfer__account__state` FINAL) AS `a`
    ON `r`.`tenant_id` = `a`.`tenant_id` AND `r`.`account_id` = `a`.`aggregate_id`;
