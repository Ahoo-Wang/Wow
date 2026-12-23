/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.ahoo.wow.clickhouse.sink

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.clickhouse.sink.SinkFixtures.ORDER
import me.ahoo.wow.manifest.AccessAttributeManifest
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.days

class ClickHouseSinkSchemaTest {
    private val flat = listOf(FlatColumn("total", "Decimal(38, 2)", "toDecimal128OrZero(state_numbers['total'], 2)"))

    @Test
    fun `the base table should be a monthly ReplacingMergeTree by tenant, aggregate and version`() {
        val schema = ClickHouseSinkSchema(ORDER, "analytics", AggregateSinkOptions(historyTtl = 30.days), flat)
        schema.target.assert().isEqualTo("shop__order__state_events")
        schema.ddl.first().assert().isEqualTo(
            """
            CREATE TABLE IF NOT EXISTS `analytics`.`shop__order__state_events`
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
                `events` Array(Tuple(name LowCardinality(String), revision UInt32, body String)) CODEC(ZSTD(1)),
                `state` String CODEC(ZSTD(1)),
                `schema_fingerprint` String CODEC(ZSTD(1)),
                `state_numbers` Map(String, String) CODEC(ZSTD(1)),
                `access_as_of` UInt32 CODEC(Delta, ZSTD(1))
            )
            ENGINE = ReplacingMergeTree
            PARTITION BY toYYYYMM(commit_time)
            ORDER BY (tenant_id, aggregate_id, version)
            TTL toDateTime(commit_time) + toIntervalSecond(2592000)
            SETTINGS non_replicated_deduplication_window = 1000
            COMMENT 'wow-sink-format:1'
            """.trimIndent(),
        )
    }

    @Test
    fun `the views should fill the current state and the events from the base table`() {
        val ddl = ClickHouseSinkSchema(ORDER, "analytics", AggregateSinkOptions(historyTtl = 1.days), flat, 50).ddl
        ddl.size.assert().isEqualTo(5)
        // The current state keeps the base table's columns but the events and the headers, then computes the flat ones.
        val total = ComputedColumn("total", "Decimal(38, 2)", "toDecimal128OrZero(state_numbers['total'], 2)")
        ddl[1].assert().isEqualTo(
            "CREATE TABLE IF NOT EXISTS `analytics`.`shop__order__state`\n(\n" +
                ClickHouseSinkSchema.STATE_COLUMNS.joinToString(",\n") { "    ${ClickHouseSinkSchema.definitionOf(it)}" } +
                ",\n    ${ReplacingOrder.COLUMN.definition}" +
                ",\n    `total` Decimal(38, 2) MATERIALIZED toDecimal128OrZero(state_numbers['total'], 2) " +
                "COMMENT 'wow:${total.fingerprint}'" +
                "\n)\nENGINE = ReplacingMergeTree(replacing_order)\nORDER BY (tenant_id, aggregate_id)\n" +
                "SETTINGS non_replicated_deduplication_window = 50\nCOMMENT 'wow-sink-format:1'",
        )
        ClickHouseSinkSchema.STATE_COLUMNS.assert().isEqualTo(
            ClickHouseSinkSchema.BASE_COLUMNS.filterNot { it.name == "events" || it.name == "headers" } +
                ClickHouseColumn("access_is_stamp", "Bool", added = "false"),
        )
        ddl[2].assert().contains("`event_name` LowCardinality(String)")
        ddl[2].assert().endsWith(
            "ENGINE = ReplacingMergeTree\nPARTITION BY toYYYYMM(commit_time)\nORDER BY (tenant_id, aggregate_id, version, event_index)\n" +
                "TTL toDateTime(commit_time) + toIntervalSecond(86400)\nSETTINGS non_replicated_deduplication_window = 50\n" +
                "COMMENT 'wow-sink-format:1'",
        )
        // A materialized view's SELECT is in parentheses, so that ClickHouse reads COMMENT as the view's.
        ddl[3].assert().isEqualTo(
            "CREATE MATERIALIZED VIEW IF NOT EXISTS `analytics`.`shop__order__state_mv` TO `analytics`.`shop__order__state` AS\n" +
                "(SELECT ${ClickHouseSinkSchema.STATE_COLUMNS.dropLast(1).joinToString(", ") { it.name }}\n" +
                "FROM `analytics`.`shop__order__state_events`)\nCOMMENT 'wow-sink-format:1'",
        )
        ddl[4].assert().isEqualTo(
            "CREATE MATERIALIZED VIEW IF NOT EXISTS `analytics`.`shop__order__events_mv` TO `analytics`.`shop__order__events` AS\n" +
                "(SELECT id, tenant_id, aggregate_id, version, toUInt32(event_index) AS event_index, event.name AS event_name, " +
                "event.revision AS event_revision, event.body AS body, command_id, request_id, command_type, " +
                "commit_time, owner_id, space_id, correlation_id, causation_id\n" +
                "FROM `analytics`.`shop__order__state_events`\n" +
                "ARRAY JOIN events AS event, arrayEnumerate(events) AS event_index)\nCOMMENT 'wow-sink-format:1'",
        )
        val schema = ClickHouseSinkSchema(ORDER, "analytics", AggregateSinkOptions(historyTtl = 1.days), flat, 50)
        schema.flatView(FlatLineage(listOf("0a", schema.flatFingerprint))).assert().isEqualTo(
            "CREATE OR REPLACE VIEW `analytics`.`shop__order__state_flat` AS\n" +
                "SELECT `id`, `tenant_id`, `aggregate_id`, `version`, `commit_time`, `owner_id`, `space_id`, `deleted`, " +
                "`access`, `total`\n" +
                "FROM `analytics`.`shop__order__state` FINAL\n" +
                "COMMENT 'wow-sink-format:1 wow-sink-flat:0a,${schema.flatFingerprint}'",
        )
        // The fingerprint is the definition's, whatever the database.
        schema.flatFingerprint.assert().hasSize(16)
            .isEqualTo(ClickHouseSinkSchema(ORDER, "default", AggregateSinkOptions(), flat).flatFingerprint)
            .isNotEqualTo(ClickHouseSinkSchema(ORDER, "default", AggregateSinkOptions(), emptyList()).flatFingerprint)
    }

    @Test
    fun `without the history only the current state and its flat view should exist`() {
        val schema = ClickHouseSinkSchema(ORDER, "default", AggregateSinkOptions(history = false), flat)
        schema.target.assert().isEqualTo("shop__order__state")
        schema.ddl.size.assert().isEqualTo(1)
        schema.ddl[0].assert().contains("ReplacingMergeTree(replacing_order)").doesNotContain("TTL")
        schema.expected.map { it.name }.assert().containsExactly("shop__order__state", "shop__order__state_flat")
    }

    @Test
    fun `validation should expect every table with its columns and the materialized views by name`() {
        val schema = ClickHouseSinkSchema(ORDER, "default", AggregateSinkOptions(), flat)
        schema.ddl.none { it.contains("TTL") }.assert().isTrue()
        schema.expected.map { it.name }.assert().containsExactly(
            "shop__order__state_events",
            "shop__order__state",
            "shop__order__events",
            "shop__order__state_mv",
            "shop__order__events_mv",
            "shop__order__state_flat",
        )
        schema.expected.filter { it.columns == null }.map { it.name }
            .assert().containsExactly("shop__order__state_mv", "shop__order__events_mv")
        schema.expected.last().columns!!.last().assert().isEqualTo(ClickHouseColumn("total", "Decimal(38, 2)"))
        schema.toString().assert().isEqualTo("ClickHouseSinkSchema(default.shop__order)")
    }

    @Test
    fun `every table and view should say the Sink's format in its comment`() {
        val schema = ClickHouseSinkSchema(ORDER, "default", AggregateSinkOptions(), flat)
        (schema.ddl + schema.flatView(FlatLineage.EMPTY.then(schema.flatFingerprint))).forEach {
            it.assert().contains("\nCOMMENT 'wow-sink-format:1")
        }
        ClickHouseSinkSchema.hasFormat("wow-sink-format:1").assert().isTrue()
        ClickHouseSinkSchema.hasFormat("wow-sink-format:1 wow-sink-flat:0a").assert().isTrue()
        ClickHouseSinkSchema.hasFormat("wow-sink-format:2").assert().isFalse()
        ClickHouseSinkSchema.hasFormat("wow-sink-format:10").assert().isFalse()
        ClickHouseSinkSchema.hasFormat("wow-sink-flat:0a").assert().isFalse()
        ClickHouseSinkSchema.hasFormat("").assert().isFalse()
        ClickHouseSinkSchema.hasFormat(null).assert().isFalse()
    }

    @Test
    fun `each declared access attribute should be a typed column computed from access`() {
        val access = AccessColumns.of(
            listOf(
                AccessAttributeManifest("region", AccessAttributeManifest.Type.STRING),
                AccessAttributeManifest("level", AccessAttributeManifest.Type.INTEGER),
                AccessAttributeManifest("vip", AccessAttributeManifest.Type.BOOLEAN),
                AccessAttributeManifest("teams", AccessAttributeManifest.Type.STRING, multiple = true),
            ),
        )
        // The built-in owner and space first, strings, then the declared ones.
        access.map { it.name to it.type }.assert().containsExactly(
            "access_owner" to "Nullable(String)",
            "access_space" to "Nullable(String)",
            "access_region" to "Nullable(String)",
            "access_level" to "Nullable(Int64)",
            "access_vip" to "Nullable(Bool)",
            "access_teams" to "Array(String)",
        )
        access.last().expression.assert().isEqualTo("JSONExtract(access, 'teams', 'Array(String)')")
        val schema = ClickHouseSinkSchema(ORDER, "default", AggregateSinkOptions(), flat, accessColumns = access)
        // The replacing order comes first, the access columns, then the flat ones; each says its fingerprint.
        schema.computed.map { it.name }.assert()
            .containsExactly(
                "replacing_order",
                "access_owner",
                "access_space",
                "access_region",
                "access_level",
                "access_vip",
                "access_teams",
                "total",
            )
        val region = access.single { it.name == "access_region" }
        schema.ddl[1].assert().contains(
            "    `access_region` Nullable(String) MATERIALIZED JSONExtract(access, 'region', 'Nullable(String)') " +
                "COMMENT 'wow:${region.fingerprint}',\n",
        )
        region.fingerprint.assert().hasSize(16)
            .isNotEqualTo(ComputedColumn("access_region", "String", region.expression).fingerprint)
    }

    @Test
    fun `a missing computed column should be added after the one before it`() {
        val access = AccessColumns.of(listOf(AccessAttributeManifest("region", AccessAttributeManifest.Type.STRING)))
        val schema = ClickHouseSinkSchema(ORDER, "default", AggregateSinkOptions(), flat, accessColumns = access)
        val alter = "ALTER TABLE `default`.`shop__order__state` ADD COLUMN IF NOT EXISTS"
        schema.addColumns(schema.computed).assert().containsExactly(
            "$alter ${ReplacingOrder.COLUMN.definition} AFTER `access_is_stamp`",
            "$alter ${access[0].definition} AFTER `replacing_order`",
            "$alter ${access[1].definition} AFTER `access_owner`",
            "$alter ${access[2].definition} AFTER `access_space`",
            "$alter ${schema.computed.last().definition} AFTER `access_region`",
        )
    }

    @Test
    fun `the current state should be at least its columns, each computed one of its definition`() {
        val schema = ClickHouseSinkSchema(ORDER, "default", AggregateSinkOptions(), flat)
        val state = schema.expected.single { it.name == "shop__order__state" }
        val total = schema.computed.single { it.name == "total" }
        val order = ClickHouseColumn("replacing_order", "UInt64", ReplacingOrder.COLUMN.comment)
        val stored = ClickHouseSinkSchema.STATE_COLUMNS + order
        val own = ClickHouseColumn("total", total.type, total.comment)
        state.mismatch(stored + own).assert().isNull()
        // Another writer's column is no reason.
        val others = ClickHouseColumn("w", "Int64", "wow:1")
        state.mismatch(stored + own + others).assert().isNull()
        state.missing(stored).assert().containsExactly(total)
        val changed = ClickHouseColumn("total", "Float64", "wow:0123456789abcdef")
        val problem = state.mismatch(stored + changed)
        problem.assert().contains("shop__order__state has total Float64 (wow:0123456789abcdef)")
        problem.assert().contains("which this version computes as Decimal(38, 2)")
        problem.assert().contains("cannot change a column's definition without rewriting every row")
        // A stored column of a computed one's name is not the computed one.
        state.mismatch(stored + ClickHouseColumn("total", "Decimal(38, 2)")).assert()
            .contains("total Decimal(38, 2), a stored column, which this version computes as Decimal(38, 2)")
        state.mismatch(stored.drop(1)).assert()
            .isEqualTo("shop__order__state has no id String: not the columns of the Sink's format 1")
    }

    @Test
    fun `a Java state's references, nullable since #7706, change their flat columns, which the Sink refuses`() {
        // A Java state's properties as the Manifest's generator describes them before #7706 and since: a reference
        // (a String, a boxed Long, a BigDecimal) is nullable whatever marks it; a primitive is as it was.
        fun state(nullable: Boolean): Map<String, Any?> {
            fun type(name: String): Any = if (nullable) listOf(name, "null") else name
            return mapOf(
                "type" to "object",
                "properties" to linkedMapOf(
                    "owner" to mapOf("type" to type("string")),
                    "limit" to mapOf("type" to type("integer"), "format" to "int64"),
                    "balance" to mapOf(
                        "type" to type("number"),
                        "format" to "decimal",
                        "x-wow-decimal" to mapOf("scale" to 2),
                    ),
                    "count" to mapOf("type" to "integer", "format" to "int32"),
                ),
            )
        }
        val before = FlatColumns.of(state(nullable = false), emptyMap())
        val since = FlatColumns.of(state(nullable = true), emptyMap())
        before.assert().containsExactly(
            FlatColumn("owner", "String", "JSONExtractString(state, 'owner')"),
            FlatColumn("limit", "Int64", "JSONExtract(state, 'limit', 'Int64')"),
            FlatColumn("balance", "Decimal(76, 38)", "toDecimal256OrZero(state_numbers['balance'], 38)"),
            FlatColumn("count", "Int64", "JSONExtract(state, 'count', 'Int64')"),
        )
        since.assert().containsExactly(
            FlatColumn("owner", "Nullable(String)", "JSONExtract(state, 'owner', 'Nullable(String)')"),
            FlatColumn("limit", "Nullable(Int64)", "JSONExtract(state, 'limit', 'Nullable(Int64)')"),
            FlatColumn("balance", "Nullable(Decimal(76, 38))", "toDecimal256OrNull(state_numbers['balance'], 38)"),
            FlatColumn("count", "Int64", "JSONExtract(state, 'count', 'Int64')"),
        )
        // A table an earlier release created holds the earlier columns: this release refuses it until an operator
        // drops the tables and raises the Sink's generation.
        val created = ClickHouseSinkSchema(ORDER, "default", AggregateSinkOptions(), before).computed.drop(1)
            .map { ClickHouseColumn(it.name, it.type, it.comment) }
        val state = ClickHouseSinkSchema(ORDER, "default", AggregateSinkOptions(), since).expected
            .single { it.name == "shop__order__state" }
        val problem = state.mismatch(ClickHouseSinkSchema.STATE_COLUMNS + created)
        problem.assert().contains(
            "owner String (${created[0].computed}), which this version computes as Nullable(String)",
            "limit Int64 (${created[1].computed}), which this version computes as Nullable(Int64)",
            "balance Decimal(76, 38) (${created[2].computed}), which this version computes as Nullable(Decimal(76, 38))",
            "cannot change a column's definition without rewriting every row",
        )
        problem.assert().doesNotContain("count")
    }

    @Test
    fun `a table should hold at least the Sink's columns, each of its type, in any order, others no reason`() {
        val schema = ClickHouseSinkSchema(ORDER, "default", AggregateSinkOptions(), emptyList())
        val events = schema.expected.single { it.name == "shop__order__events" }
        val columns = ClickHouseSinkSchema.EVENT_COLUMNS
        // An operator's own columns, stored, computed or an alias, in any order.
        val own = listOf(ClickHouseColumn("region", "String"), ClickHouseColumn("day", "Date", "theirs"))
        events.mismatch(own + columns.reversed()).assert().isNull()
        // A column of another type, or one the format has missing: not the Sink's, under every mode.
        val body = columns.indexOfFirst { it.name == "body" }
        val retyped = columns.toMutableList().apply { this[body] = ClickHouseColumn("body", "LowCardinality(String)") }
        events.mismatch(retyped).assert().isEqualTo(
            "shop__order__events has body LowCardinality(String), not String: not the columns of the Sink's format 1",
        )
        // A pre-release's: its event's data was `payload`.
        val preRelease = columns.map { if (it.name == "body") ClickHouseColumn("payload", "String") else it }
        events.mismatch(preRelease).assert()
            .isEqualTo("shop__order__events has no body String: not the columns of the Sink's format 1")
        val history = schema.expected.single { it.name == "shop__order__state_events" }
        val oldTuple = "Array(Tuple(name LowCardinality(String), revision UInt32, payload String))"
        val oldHistory = ClickHouseSinkSchema.BASE_COLUMNS.map { column ->
            if (column.name == "events") column.copy(type = oldTuple) else column
        }
        history.mismatch(oldHistory).assert()
            .contains("events $oldTuple, not Array(Tuple(name LowCardinality(String), revision UInt32, body String))")
        // A stored column it expects, computed.
        val computed = columns.map { if (it.name == "body") it.copy(computed = "theirs") else it }
        events.mismatch(computed).assert().contains("body computed (theirs), where it is a stored column")
    }

    @Test
    fun `a column Wow added within the format should be lacking, not a mismatch, and added with its default`() {
        val schema = ClickHouseSinkSchema(ORDER, "default", AggregateSinkOptions(), emptyList())
        val added = ClickHouseColumn("tier", "String", added = "''")
        val events = ClickHouseObject("shop__order__events", ClickHouseSinkSchema.EVENT_COLUMNS + added)
        events.mismatch(ClickHouseSinkSchema.EVENT_COLUMNS).assert().isNull()
        events.lacking(ClickHouseSinkSchema.EVENT_COLUMNS).assert().containsExactly(added)
        events.lacking(ClickHouseSinkSchema.EVENT_COLUMNS + added).assert().isEmpty()
        schema.addStoredColumns("shop__order__events", listOf(added)).assert().containsExactly(
            "ALTER TABLE `default`.`shop__order__events` ADD COLUMN IF NOT EXISTS `tier` String DEFAULT ''",
        )
        // A column of a codec takes it after its default, as ClickHouse reads a column's definition.
        val coded = ClickHouseColumn("headers", "Map(String, String)", added = "map()")
        schema.addStoredColumns("shop__order__state_events", listOf(coded)).assert().containsExactly(
            "ALTER TABLE `default`.`shop__order__state_events` ADD COLUMN IF NOT EXISTS `headers` Map(String, String) " +
                "DEFAULT map() CODEC(ZSTD(1))",
        )
        // What the Sink added within the format: the version a row's access attributes are of, and who wrote them.
        schema.expected.associate { table -> table.name to table.columns.orEmpty().filter { it.added != null } }
            .filterValues { it.isNotEmpty() }.mapValues { (_, columns) -> columns.map { it.name } }.assert().isEqualTo(
                mapOf(
                    "shop__order__state_events" to listOf("access_as_of"),
                    "shop__order__state" to listOf("access_as_of", "access_is_stamp"),
                ),
            )
    }

    @Test
    fun `table names should be lower case with unsafe characters replaced`() {
        ClickHouseSinkSchema.prefixOf(AggregateType("Shop-EU", "order.Line")).assert().isEqualTo("shop_eu__order_line")
        ClickHouseSinkSchema(ORDER, "my`db", AggregateSinkOptions(), emptyList()).qualified("a`b")
            .assert().isEqualTo("`my\\`db`.`a\\`b`")
    }
}
