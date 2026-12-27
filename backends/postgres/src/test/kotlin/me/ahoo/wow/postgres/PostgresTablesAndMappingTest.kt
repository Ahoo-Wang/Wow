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

package me.ahoo.wow.postgres

import io.mockk.every
import io.mockk.mockk
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.postgres.query.PostgresSnapshotStorageAdapter
import me.ahoo.wow.postgres.query.QueryTestSchemas
import me.ahoo.wow.postgres.reservation.PostgresReservationTables
import me.ahoo.wow.postgres.snapshot.PostgresOperators
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotStore
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotTables
import me.ahoo.wow.query.schema.QueryPathSegment
import me.ahoo.wow.query.schema.QueryPathTemplate
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.exc.JsonNodeException
import java.sql.ResultSet

/** Fast unit tests for pure PostgreSQL SQL builders, identifier rules, and value/record mappers (no containers). */
class PostgresTablesAndMappingTest {
    @Test
    fun `PostgresIdentifiers normalizes, keeps names up to 63 chars, and hashes longer names distinctly`() {
        PostgresIdentifiers.part("Order-Item.V1").assert().isEqualTo("order_item_v1")
        PostgresIdentifiers.of("wow_log", "Shop-Ctx", "Cart.Agg").assert().isEqualTo("wow_log__shop_ctx__cart_agg")

        val exact63 = "a".repeat(PostgresIdentifiers.MAX_LENGTH)
        PostgresIdentifiers.limited(exact63).assert().isEqualTo(exact63)

        val sharedPrefix = "wow_snapshot__" + "x".repeat(48)
        val first = PostgresIdentifiers.limited(sharedPrefix + "_alpha")
        val second = PostgresIdentifiers.limited(sharedPrefix + "_beta")
        first.length.assert().isLessThanOrEqualTo(PostgresIdentifiers.MAX_LENGTH)
        second.length.assert().isLessThanOrEqualTo(PostgresIdentifiers.MAX_LENGTH)
        first.assert().isNotEqualTo(second)
        // Trims trailing underscores before appending the `_<8 hex>` digest.
        val trailingUnderscores = "a".repeat(52) + "___" + "z".repeat(20)
        PostgresIdentifiers.limited(trailingUnderscores).assert().doesNotContain("__")
    }

    @Test
    fun `PostgresIdentifiers derived names keep their double-underscore suffix whole and hash only the base`() {
        PostgresIdentifiers.limited("wow_log__c__order", "version_key").assert()
            .isEqualTo("wow_log__c__order__version_key")
        val exactFit = "a".repeat(PostgresIdentifiers.MAX_LENGTH - "__version_key".length)
        PostgresIdentifiers.limited(exactFit, "version_key").assert().isEqualTo("${exactFit}__version_key")

        // A 55-character base (past the cut for __version_key) cuts and hashes the base only, keeping __version_key.
        val longBaseA = "wow_log__c__" + "a".repeat(42) + "1"
        val longBaseB = "wow_log__c__" + "a".repeat(42) + "2"
        val versionA = PostgresIdentifiers.limited(longBaseA, "version_key")
        val versionB = PostgresIdentifiers.limited(longBaseB, "version_key")
        val requestA = PostgresIdentifiers.limited(longBaseA, "request_key")
        val pkeyA = PostgresIdentifiers.limited(longBaseA, "pkey")
        listOf(versionA, versionB, requestA, pkeyA).forEach { derived ->
            derived.length.assert().isLessThanOrEqualTo(PostgresIdentifiers.MAX_LENGTH)
        }
        versionA.assert().endsWith("__version_key").isNotEqualTo(versionB).isNotEqualTo(requestA)
        versionB.assert().endsWith("__version_key")
        requestA.assert().endsWith("__request_key")
        pkeyA.assert().endsWith("__pkey")

        assertThrows<IllegalArgumentException> { PostgresIdentifiers.limited("wow_log__c__order", "") }
        assertThrows<IllegalArgumentException> { PostgresIdentifiers.limited("wow_log__c__order", "a__b") }
        assertThrows<IllegalArgumentException> {
            PostgresIdentifiers.limited("wow_log__c__order", "s".repeat(PostgresIdentifiers.MAX_LENGTH))
        }
    }

    @Test
    fun `PostgresSnapshotStore KEY_ORDER orders by tenant then id using code-point order`() {
        val type = AggregateType("shop", "order")
        // U+FFFD sorts before U+1F600 by code point (Postgres COLLATE "C"), opposite of UTF-16 char order.
        val replacement = "\uFFFD"
        val emoji = "\uD83D\uDE00"
        (emoji < replacement).assert().isTrue()

        val records = listOf(
            snapshot(type, emoji, "a"),
            snapshot(type, replacement, "ab"),
            snapshot(type, replacement, emoji),
            snapshot(type, replacement, "a"),
            snapshot(type, replacement, replacement),
        )

        records.sortedWith(PostgresSnapshotStore.KEY_ORDER).map { it.ref.tenantId to it.ref.id }.assert()
            .containsExactly(
                replacement to "a",
                replacement to "ab",
                replacement to replacement,
                replacement to emoji,
                emoji to "a",
            )
    }

    @Test
    fun `PostgresSnapshotStore encodes and decodes operators and schedules`() {
        val expected = Operator(id = "u-1", tenantId = "t-1", actedElsewhere = true)
        val encodedOperator = PostgresSnapshotStore.encodeOperator(expected)
        encodedOperator.assert().isEqualTo("""{"id":"u-1","tenant_id":"t-1","acted_elsewhere":true}""")
        PostgresSnapshotStore.decodeOperator(encodedOperator).assert().isEqualTo(expected)

        val rules = mapOf(
            "expire" to ScheduleRule.At(1_700_000_000_000L),
            "daily" to ScheduleRule.Cron("0 9 * * *", "UTC"),
        )
        val encoded = PostgresSnapshotStore.encodeSchedules(rules)
        PostgresSnapshotStore.decodeSchedules(encoded).assert().isEqualTo(rules)

        PostgresOperators.record(null).isNull.assert().isTrue()
        PostgresOperators.record("null").isNull.assert().isTrue()
        PostgresOperators.record("42").isNull.assert().isTrue()
        PostgresOperators.record("""{"tenant_id":"t-1"}""").toString().assert().isEqualTo("""{"tenantId":"t-1"}""")
        PostgresOperators.record(encodedOperator).toString().assert()
            .isEqualTo("""{"id":"u-1","tenantId":"t-1","actedElsewhere":true}""")
        assertThrows<JsonNodeException> {
            PostgresOperators.decode("""{"id":"u-1","tenantId":"t-1","actedElsewhere":true}""")
        }
        assertThrows<JsonNodeException> { PostgresOperators.decode("""{"tenant_id":"t-1"}""") }

        val facts = kotlinx.coroutines.runBlocking {
            PostgresSnapshotStorageAdapter.facts(QueryTestSchemas.SCHEMA.definition)
        }
        fun path(vararg parts: String) = QueryPathTemplate(parts.map(QueryPathSegment::Property))
        facts.bindings.getValue(path("operator", "tenantId")).bindings.values
            .map { it.physicalPath }.distinct().assert().containsExactly(path("operator", "tenant_id"))
        facts.bindings.getValue(path("firstOperator", "actedElsewhere")).bindings.values
            .map { it.physicalPath }.distinct().assert().containsExactly(path("firstOperator", "acted_elsewhere"))
        facts.bindings.getValue(path("operator", "id")).bindings.values
            .map { it.physicalPath }.distinct().assert().containsExactly(path("operator", "id"))
    }

    @Test
    fun `PostgresSnapshotTables builds bounded identifiers, cached batch statements, and decodes table records`() {
        val tables = PostgresSnapshotTables("very_long_bounded_context_name", "very_long_aggregate_name_here")
        tables.base.length.assert().isLessThanOrEqualTo(PostgresIdentifiers.MAX_LENGTH)
        tables.ownerIndex.length.assert().isLessThanOrEqualTo(PostgresIdentifiers.MAX_LENGTH)
        tables.spaceIndex.length.assert().isLessThanOrEqualTo(PostgresIdentifiers.MAX_LENGTH)
        tables.ownerIndex.assert().isNotEqualTo(tables.spaceIndex)

        val saveTwo = tables.saveRows(2)
        tables.saveRows(2).assert().isSameAs(saveTwo)
        saveTwo.count { it == '?' }.assert().isEqualTo(PostgresSnapshotTables.ROW_PARAMETERS * 2)
        tables.saveRowsArrays.assert().contains("unnest(").contains("WITH ORDINALITY")

        val row = mockk<ResultSet> {
            every { getInt("revision") } returns 2
            every { getString("access_schema") } returns "region:string"
            every { getInt("epoch") } returns 3
            every { getBoolean("rebuilding") } returns true
            every { getBoolean("backfilled") } returns false
            every { getString("fill") } returns "backfill"
            every { getBoolean("removed") } returns false
            every { getInt("generation") } returns 4
            every { getLong("marks") } returns 5L
        }
        val parsed = PostgresSnapshotTables.tableOf(row)
        parsed.revision.assert().isEqualTo(2)
        parsed.accessSchema.assert().isEqualTo("region:string")
        parsed.epoch.assert().isEqualTo(3)
        parsed.rebuilding.assert().isTrue()
        parsed.backfilled.assert().isFalse()
        parsed.fill.assert().isEqualTo(SnapshotFill.BACKFILL)
        parsed.removed.assert().isFalse()
        parsed.generation.assert().isEqualTo(4)
        parsed.marks.assert().isEqualTo(5L)

        val badRow = mockk<ResultSet> {
            every { getInt("revision") } returns 1
            every { getString("access_schema") } returns ""
            every { getInt("epoch") } returns 1
            every { getBoolean("rebuilding") } returns false
            every { getBoolean("backfilled") } returns true
            every { getString("fill") } returns "future-fill"
            every { getBoolean("removed") } returns false
            every { getInt("generation") } returns 1
            every { getLong("marks") } returns 0L
        }
        assertThrows<IllegalStateException> { PostgresSnapshotTables.tableOf(badRow) }
            .message.assert().contains("future-fill")
    }

    @Test
    fun `PostgresSnapshotTables ends each scope index with the tie-breaker and orders its scope column NULLS FIRST`() {
        PostgresSnapshotTables.OWNER_KEYS.assert().containsExactly("tenant_id", "owner_id", "aggregate_id")
        PostgresSnapshotTables.SPACE_KEYS.assert().containsExactly("tenant_id", "space_id", "aggregate_id")
        // Plain column names, the ones a sort is looked up by, with no order of an index's key.
        PostgresSnapshotTables.INDEX_LEADS.assert()
            .containsExactlyInAnyOrder("tenant_id", "aggregate_id", "owner_id", "space_id")

        val tables = PostgresSnapshotTables("shop", "order")
        tables.ddl().filter { it.startsWith("CREATE INDEX") }.assert().containsExactly(
            "CREATE INDEX IF NOT EXISTS \"${tables.ownerIndex}\" ON ${tables.snapshot} " +
                "(tenant_id, owner_id NULLS FIRST, aggregate_id) WHERE NOT deleted",
            "CREATE INDEX IF NOT EXISTS \"${tables.spaceIndex}\" ON ${tables.snapshot} " +
                "(tenant_id, space_id NULLS FIRST, aggregate_id) WHERE NOT deleted",
        )
    }

    @Test
    fun `PostgresReservationTables builds C-collated DDL and parameter-bound reservation SQL`() {
        val tables = PostgresReservationTables("shop", "order")
        tables.name.assert().isEqualTo("wow_reservation__shop__order")
        tables.ddl.single().assert()
            .contains("""tenant_id text COLLATE "C" NOT NULL""")
            .contains("""namespace text COLLATE "C" NOT NULL""")
            .contains("""key_digest text COLLATE "C" NOT NULL""")
            .contains("PRIMARY KEY (tenant_id, namespace, key_digest)")
            .contains("""reservation text COLLATE "C" NOT NULL""")
        val key = "WHERE tenant_id = ? AND namespace = ? AND key_digest = ?"
        tables.read.assert().endsWith(key)
        tables.insert.assert().endsWith("ON CONFLICT (tenant_id, namespace, key_digest) DO NOTHING")
        listOf(tables.update, tables.delete).forEach { it.assert().endsWith("$key AND reservation = ?") }
    }

    @Test
    fun `PostgresEventLogTables keeps partition counters apart from any aggregate name and builds tail SQL`() {
        val tables = PostgresEventLogTables("shop")
        tables.partitionsBase.assert().isEqualTo("wow_log_partition__shop")
        tables.aggregate("partition").base.assert().isEqualTo("wow_log__shop__partition")
        tables.aggregate("Partition").base.assert().isEqualTo("wow_log__shop__partition")
        // Even with a context name truncated to MAX_LENGTH, wow_log_partition__ and wow_log__ never collide.
        val longContext = "c".repeat(80)
        val longTables = PostgresEventLogTables(longContext)
        longTables.partitionsBase.assert().startsWith("wow_log_partition__")
        longTables.aggregate("partition").base.assert().startsWith("wow_log__").isNotEqualTo(longTables.partitionsBase)

        tables.initializePartitions(4).assert().contains("generate_series(0, 3)")
        tables.tail(emptyList()).assert().contains("WHERE false")
        val mergedTail = tables.tail(listOf(tables.aggregate("order"), tables.aggregate("cart")))
        mergedTail.assert()
            .contains("SELECT 0 AS branch")
            .contains("SELECT 1 AS branch")
            .contains("UNION ALL")
            .contains("LEFT JOIN LATERAL")
    }

    @Test
    fun `UnknownStoredValues warns once per column and value pair`() {
        val unknown = UnknownStoredValues("test_table")
        unknown.warn("status", "FUTURE").assert().isTrue()
        unknown.warn("status", "FUTURE").assert().isFalse()
        unknown.warn("status", "OTHER").assert().isTrue()
        unknown.seen.assert().containsExactlyInAnyOrder("status=FUTURE", "status=OTHER")
    }

    private fun snapshot(type: AggregateType, tenantId: String, id: String) = SnapshotRecord(
        ref = type.ref(tenantId, id),
        version = 1,
        schemaFingerprint = "fp",
        state = "{}",
        scope = Scope.NONE,
        deleted = false,
        firstEventTime = 1L,
        lastEventTime = 1L,
    )
}
