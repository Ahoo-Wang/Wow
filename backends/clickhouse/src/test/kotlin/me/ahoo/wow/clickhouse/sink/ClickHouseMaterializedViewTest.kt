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

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.clickhouse.sink.SinkFixtures.ORDER
import me.ahoo.wow.clickhouse.sink.SinkFixtures.recordOf
import me.ahoo.wow.spi.Ddl
import org.junit.jupiter.api.Test

/**
 * Materialized view parsing, normalization, and validation against `ClickHouseSink` (#8766).
 */
class ClickHouseMaterializedViewTest {
    @Test
    fun `parseTarget should extract canonical qualified target from CREATE MATERIALIZED VIEW queries`() {
        ClickHouseMaterializedView.parseTarget(
            "default",
            "CREATE MATERIALIZED VIEW default.shop__order__state_mv TO default.shop__order__state (`id` String) " +
                "AS (SELECT id FROM default.shop__order__state_events) COMMENT 'wow-sink-format:1'",
        ).assert().isEqualTo("`default`.`shop__order__state`")

        // Backticks, dashes, escaped backticks, IF NOT EXISTS, UUID, and ON CLUSTER.
        ClickHouseMaterializedView.parseTarget(
            "my-db",
            "CREATE MATERIALIZED VIEW IF NOT EXISTS `my-db`.`mv` UUID '00000000-0000-0000-0000-000000000000' " +
                "ON CLUSTER '{cluster}' TO `my-db`.`shop__order__state_local` AS (SELECT id FROM `my-db`.src)",
        ).assert().isEqualTo("`my-db`.`shop__order__state_local`")

        ClickHouseMaterializedView.parseTarget(
            "weird`db",
            "CREATE MATERIALIZED VIEW `weird\\`db`.mv ON CLUSTER cluster_1 TO `weird\\`db`.dst (`id` String) AS SELECT id",
        ).assert().isEqualTo("`weird\\`db`.`dst`")

        // Unqualified TO target defaults to the view's database, and double-quoted identifiers are unquoted.
        ClickHouseMaterializedView.parseTarget(
            "analytics",
            "CREATE MATERIALIZED VIEW analytics.mv TO \"shop__order__state\" AS SELECT id FROM analytics.src",
        ).assert().isEqualTo("`analytics`.`shop__order__state`")

        // Doubled backtick escape inside quoted identifier.
        ClickHouseMaterializedView.parseTarget(
            "default",
            "CREATE MATERIALIZED VIEW default.mv TO `a``b`.dst AS SELECT id FROM default.src",
        ).assert().isEqualTo("`a\\`b`.`dst`")

        // Unquoted ASCII keyword database names (`if`, `inner`) that ClickHouse prints without backticks.
        ClickHouseMaterializedView.parseTarget(
            "if",
            "CREATE MATERIALIZED VIEW if.shop__order__state_mv TO if.shop__order__state (`id` String) " +
                "AS (SELECT id FROM if.shop__order__state_events) COMMENT 'wow-sink-format:1'",
        ).assert().isEqualTo("`if`.`shop__order__state`")

        ClickHouseMaterializedView.parseTarget(
            "inner",
            "CREATE MATERIALIZED VIEW inner.shop__order__state_mv TO inner.shop__order__state (`id` String) " +
                "AS (SELECT id FROM inner.shop__order__state_events) COMMENT 'wow-sink-format:1'",
        ).assert().isEqualTo("`inner`.`shop__order__state`")
    }

    @Test
    fun `parseTarget should return null when there is no direct TO target`() {
        listOf(
            "SELECT 1",
            "CREATE VIEW default.shop__order__state_mv AS (SELECT id FROM default.src)",
            "CREATE MATERIALIZED TABLE default.mv TO default.dst AS SELECT id",
            "CREATE MATERIALIZED VIEW default.mv (`id` String) ENGINE = Memory AS SELECT id FROM default.src",
            "CREATE MATERIALIZED VIEW default.mv REFRESH EVERY 1 HOUR TO default.dst AS SELECT id FROM default.src",
            "CREATE MATERIALIZED VIEW default.mv TO INNER UUID '00000000-0000-0000-0000-000000000000' AS SELECT id",
            "CREATE MATERIALIZED VIEW IF ONLY default.mv TO default.dst AS SELECT id",
            "CREATE MATERIALIZED VIEW IF NOT WRONG default.mv TO default.dst AS SELECT id",
            "CREATE MATERIALIZED VIEW default.mv UUID 123 TO default.dst AS SELECT id",
            "CREATE MATERIALIZED VIEW default.mv UUID",
            "CREATE MATERIALIZED VIEW default.mv ON OTHER TO default.dst AS SELECT id",
            "CREATE MATERIALIZED VIEW default.mv ON CLUSTER",
            "CREATE MATERIALIZED VIEW",
            "CREATE MATERIALIZED VIEW default.mv TO",
            "CREATE MATERIALIZED VIEW default.mv TO default.",
        ).forEach { query ->
            ClickHouseMaterializedView.parseTarget("default", query).assert().isNull()
        }
    }

    @Test
    fun `normalizeSelect should strip matching outer parentheses, collapse whitespace, and normalize identifiers`() {
        ClickHouseMaterializedView.normalizeSelect(
            "(SELECT `id`,   `tenant_id`\nFROM `default`.`shop__order__state_events`)",
        ).assert().isEqualTo("SELECT id, tenant_id FROM default.shop__order__state_events")

        ClickHouseMaterializedView.normalizeSelect(
            "((SELECT \"id\" FROM `my-db`.`src` WHERE note = 'a  ''b'' \\'c\\'' AND x = `weird\\`col`))",
        ).assert().isEqualTo("SELECT id FROM `my-db`.src WHERE note = 'a  ''b'' \\'c\\'' AND x = `weird\\`col`")

        // Unmatched outer parentheses must not be stripped.
        ClickHouseMaterializedView.normalizeSelect("(SELECT 1) UNION ALL (SELECT 2)")
            .assert().isEqualTo("(SELECT 1) UNION ALL (SELECT 2)")

        // Parentheses inside string literals or quoted identifiers do not confuse outer matching.
        ClickHouseMaterializedView.normalizeSelect("(SELECT ')' AS `)` FROM default.src)")
            .assert().isEqualTo("SELECT ')' AS `)` FROM default.src")

        // Unterminated quotes or parentheses terminate cleanly without failing.
        ClickHouseMaterializedView.normalizeSelect("(SELECT 'unterminated)")
            .assert().isEqualTo("(SELECT 'unterminated)")
        ClickHouseMaterializedView.normalizeSelect("SELECT `unterminated")
            .assert().isEqualTo("SELECT unterminated")
    }

    @Test
    fun `of and mismatch should report wrong engine, missing or wrong target, and altered select`() {
        val expected = ClickHouseMaterializedView.expected(
            "`default`.`shop__order__state`",
            "SELECT id, tenant_id\nFROM `default`.`shop__order__state_events`",
        )
        val matching = ClickHouseMaterializedView.of(
            database = "default",
            engine = "MaterializedView",
            asSelect = "SELECT id, tenant_id FROM default.shop__order__state_events",
            createTableQuery = "CREATE MATERIALIZED VIEW default.shop__order__state_mv TO default.shop__order__state " +
                "(`id` String) AS (SELECT id, tenant_id FROM default.shop__order__state_events)",
        )
        expected.mismatch(matching).assert().isNull()

        val plainView = ClickHouseMaterializedView.of(
            database = "default",
            engine = "View",
            asSelect = "SELECT id, tenant_id FROM default.shop__order__state_events",
            createTableQuery = "CREATE VIEW default.shop__order__state_mv AS SELECT id, tenant_id FROM default.src",
        )
        expected.mismatch(plainView).assert()
            .isEqualTo("is a View, where the Sink makes a MaterializedView")

        val noTarget = matching.copy(target = null)
        expected.mismatch(noTarget).assert()
            .isEqualTo("has no target table, where the Sink writes to `default`.`shop__order__state`")

        val wrongTargetAndSelect = matching.copy(
            target = "`default`.`other_state`",
            select = "SELECT id FROM default.shop__order__state_events WHERE 1 = 0",
        )
        expected.mismatch(wrongTargetAndSelect).assert()
            .contains("writes to `default`.`other_state`, where the Sink writes to `default`.`shop__order__state`")
            .contains(" and selects (SELECT id FROM default.shop__order__state_events WHERE 1 = 0)")
            .contains("where the Sink selects (SELECT id, tenant_id FROM default.shop__order__state_events)")
    }

    @Test
    fun `sink should refuse altered, plain-view, or missing materialized views under validate and auto`(): Unit =
        runTest {
            val statements = RecordingStatements()
            val schema = ClickHouseSinks(statements, SinkFixtures.MANIFEST).schemaOf(ORDER)
            schema.expectedView("other_view").assert().isNull()
            statements.create(schema)

            // Altered SELECT (WHERE 1 = 0) keeping format comment.
            val original = statements.views.getValue("default.shop__order__state_mv")
            statements.views["default.shop__order__state_mv"] =
                original.copy(select = "${original.select} WHERE 1 = 0")
            listOf(Ddl.VALIDATE, Ddl.AUTO).forEach { ddl ->
                val sink = ClickHouseSinks(statements, SinkFixtures.MANIFEST, ClickHouseSinkOptions(ddl = ddl))
                    .sinkOf("shop", "order")
                val error = runCatching { sink.write(listOf(recordOf())) }.exceptionOrNull()
                error?.message.assert()
                    .contains("are not the Sink's")
                    .contains("shop__order__state_mv selects (")
                    .contains("WHERE 1 = 0")
            }
            statements.executed.assert().isEmpty()
            statements.inserts.assert().isEmpty()

            // Plain View keeping format comment.
            statements.views["default.shop__order__state_mv"] = original.copy(engine = "View", target = null)
            val viewError = runCatching {
                ClickHouseSinks(statements, SinkFixtures.MANIFEST, ClickHouseSinkOptions(ddl = Ddl.VALIDATE))
                    .sinkOf("shop", "order")
                    .write(listOf(recordOf()))
            }.exceptionOrNull()
            viewError?.message.assert()
                .contains("shop__order__state_mv is a View, where the Sink makes a MaterializedView")

            // View row missing from statements.view while comment existed (concurrent drop).
            statements.views.remove("default.shop__order__state_mv")
            val vanishedError = runCatching {
                ClickHouseSinks(statements, SinkFixtures.MANIFEST, ClickHouseSinkOptions(ddl = Ddl.VALIDATE))
                    .sinkOf("shop", "order")
                    .write(listOf(recordOf()))
            }.exceptionOrNull()
            vanishedError?.message.assert().contains("shop__order__state_mv does not exist")
        }

    @Test
    fun `sink should validate materialized views against local tables when tables are Distributed`(): Unit = runTest {
        var now = 0L
        val statements = RecordingStatements()
        val schema = ClickHouseSinks(statements, SinkFixtures.MANIFEST, ClickHouseSinkOptions(ddl = Ddl.VALIDATE))
            .schemaOf(SinkFixtures.ORDER)
        val sink = ClickHouseSink(schema, statements, Ddl.VALIDATE, clock = { now })
        statements.create(schema)
        statements.engines[schema.stateEvents] = distributedEngine(
            null,
            "tenant_id, aggregate_id, version",
            "toYYYYMM(commit_time)",
            "`default`.`shop__order__state_events_local`",
        )
        statements.engines[schema.state] = distributedEngine(
            "replacing_order",
            "tenant_id, aggregate_id",
            "",
            "`default`.`shop__order__state_local`",
        )
        statements.engines[schema.events] = distributedEngine(
            null,
            "tenant_id, aggregate_id, version, event_index",
            "toYYYYMM(commit_time)",
            "`default`.`shop__order__events_local`",
        )

        // Single-node MVs do not match the Distributed tables' local tables -> refused.
        val mismatch = runCatching { sink.prepare() }.exceptionOrNull()
        mismatch?.message.assert()
            .contains(
                "shop__order__state_mv writes to `default`.`shop__order__state`, " +
                    "where the Sink writes to `default`.`shop__order__state_local`",
            )
            .contains(
                "shop__order__events_mv writes to `default`.`shop__order__events`, " +
                    "where the Sink writes to `default`.`shop__order__events_local`",
            )

        // Local MVs match -> passes validate.
        val localSource = "`default`.`shop__order__state_events_local`"
        statements.views["default.${schema.stateView}"] = checkNotNull(
            schema.expectedView(schema.stateView, localSource, "`default`.`shop__order__state_local`"),
        )
        statements.views["default.${schema.eventsView}"] = checkNotNull(
            schema.expectedView(schema.eventsView, localSource, "`default`.`shop__order__events_local`"),
        )
        now += RefusalBackoff.DEFAULT_INITIAL.inWholeMilliseconds
        sink.prepare()
    }

    private fun distributedEngine(
        version: String?,
        sortingKey: String,
        partitionKey: String,
        localTable: String,
    ): ClickHouseEngine = ClickHouseEngine(
        "ReplacingMergeTree",
        version,
        sortingKey,
        partitionKey,
        null,
        localTable,
        "'default'",
        "sipHash64(tenant_id, aggregate_id)",
    )
}
