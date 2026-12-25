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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.clickhouse.sink.SinkFixtures.ORDER
import me.ahoo.wow.clickhouse.sink.SinkFixtures.recordOf
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessStamps
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode
import kotlin.time.Duration.Companion.hours

class ClickHouseSinkAccessStampTest {
    private val statements = RecordingStatements()

    private fun sinks(
        options: ClickHouseSinkOptions = ClickHouseSinkOptions(ddl = Ddl.NONE),
        manifest: Manifest = SinkFixtures.MANIFEST,
    ) = ClickHouseSinks(statements, manifest, options)

    private fun stateRowOf(
        id: String = "order-1",
        version: Int = 1,
        tenantId: String = "tenant-1",
        access: Map<String, Any?>? = mapOf("owner" to "owner-1", "space" to null, "department" to "sales"),
        state: String? = SinkFixtures.stateOf(version),
        accessVersion: Int? = if (access == null) null else version,
        accessEpoch: Int = 0,
    ): ObjectNode {
        val record = recordOf(
            id = id,
            version = version,
            tenantId = tenantId,
            state = state,
            access = access,
            accessVersion = accessVersion,
            accessEpoch = accessEpoch,
        )
        return ClickHouseRows.rowOf(record, history = false)
    }

    @Test
    fun `ClickHouseSink implements state-only AccessStamps and writes re-stamped rows directly to _state`(): Unit =
        runTest {
            val sink = sinks().sinkOf("shop", "order")
            val stamps: AccessStamps = sink
            stamps.stampsHistory.assert().isFalse()

            val original = stateRowOf(id = "order-1", version = 2)
            statements.seedState("default", "shop__order__state", original)

            val updatedAccess = mapOf("owner" to "owner-1", "space" to null, "department" to "legal")
            val count = stamps.stamp(
                AccessStamp(ORDER.ref("tenant-1", "order-1"), updatedAccess, asOf = 2, epoch = 1, from = 1, until = 3)
            )
            count.assert().isEqualTo(1)

            val (table, body, token) = statements.inserts.single()
            // Never writes into __state_events (history stays untouched).
            table.assert().isEqualTo("`default`.`shop__order__state`")
            token.assert().startsWith("stamp:")

            val written = WowJson.mapper.readTree(body.trim()) as ObjectNode
            written.get("access").stringValue().assert().isEqualTo(AccessValues.text(updatedAccess))
            written.get("access_as_of").intValue().assert().isEqualTo(2)
            written.get("access_as_of_epoch").intValue().assert().isEqualTo(1)
            // Every other stored column is preserved verbatim.
            val stamped = setOf("access", "access_as_of", "access_as_of_epoch")
            ClickHouseSinkSchema.STATE_COLUMNS.map { it.name }.filterNot(stamped::contains).forEach { column ->
                written.get(column).assert().isEqualTo(original.get(column))
            }
        }

    @Test
    fun `stampAll passes over missing rows, rows newer than asOf, out-of-range versions, and already-converged access`(): Unit =
        runTest {
            val sink = sinks().sinkOf("shop", "order")
            val unchangedAccess = mapOf("owner" to "owner-1", "space" to null, "department" to "legal")
            statements.seedState("default", "shop__order__state", stateRowOf(id = "newer", version = 3))
            statements.seedState("default", "shop__order__state", stateRowOf(id = "out-of-range", version = 5))
            statements.seedState(
                "default",
                "shop__order__state",
                stateRowOf(id = "converged", version = 2, access = unchangedAccess).stampedAsOf(2, epoch = 1),
            )
            // Reordered JSON keys with identical normalized values must also be treated as converged.
            val reordered = stateRowOf(id = "reordered", version = 2).apply {
                put("access", """{"department":"legal","space":null,"owner":"owner-1"}""")
            }.stampedAsOf(2, epoch = 1)
            statements.seedState("default", "shop__order__state", reordered)
            statements.seedState("default", "shop__order__state", stateRowOf(id = "stale", version = 2))

            val written = sink.stampAll(
                listOf(
                    stampOf("missing", unchangedAccess, asOf = 2, until = 3),
                    stampOf("newer", unchangedAccess, asOf = 2, until = 4),
                    stampOf("out-of-range", unchangedAccess, asOf = 5, until = 5),
                    stampOf("converged", unchangedAccess, asOf = 2, until = 3),
                    stampOf("reordered", unchangedAccess, asOf = 2, until = 3),
                    stampOf("stale", unchangedAccess, asOf = 2, until = 3),
                ),
            )
            written.assert().isEqualTo(1)
            val (_, body, _) = statements.inserts.single()
            val row = WowJson.mapper.readTree(body.trim()) as ObjectNode
            row.get("aggregate_id").stringValue().assert().isEqualTo("stale")
            row.get("access").stringValue().assert().isEqualTo(AccessValues.text(unchangedAccess))
            row.get("access_as_of_epoch").intValue().assert().isEqualTo(1)
        }

    private fun stampOf(id: String, access: Map<String, Any?>, asOf: Int, epoch: Int = 1, until: Int = asOf + 1) =
        AccessStamp(ORDER.ref("tenant-1", id), access, asOf = asOf, epoch = epoch, from = 1, until = until)

    /** #9825: each row keeps the (asOf, epoch) pair its attributes are of; an earlier pair passes over it. */
    @Test
    fun `a stamp of an earlier (asOf, epoch) pair than the row's attributes is passed over`(): Unit = runTest {
        val sink = sinks().sinkOf("shop", "order")
        val ref = ORDER.ref("tenant-1", "order-1")
        val newer = mapOf("owner" to "owner-1", "space" to null, "region" to "EU")
        val older = mapOf("owner" to "owner-1", "space" to null, "region" to "US")
        statements.seedState("default", "shop__order__state", stateRowOf(version = 5))

        sink.stamp(AccessStamp(ref, newer, asOf = 9, epoch = 2, from = 1, until = 10)).assert().isEqualTo(1)
        // Lower asOf passes over even with higher epoch.
        sink.stamp(AccessStamp(ref, older, asOf = 7, epoch = 5, from = 1, until = 8)).assert().isEqualTo(0)
        // Same asOf with lower epoch passes over.
        sink.stamp(AccessStamp(ref, older, asOf = 9, epoch = 1, from = 1, until = 10)).assert().isEqualTo(0)

        val row = WowJson.mapper.readTree(statements.inserts.single().second.trim()) as ObjectNode
        row.get("access").stringValue().assert().isEqualTo(AccessValues.text(newer))
        row.get("access_as_of").intValue().assert().isEqualTo(9)
        row.get("access_as_of_epoch").intValue().assert().isEqualTo(2)
    }

    /** A strictly higher (asOf, epoch) always writes even when attributes match so the stored epoch rises. */
    @Test
    fun `a commit's row that holds the stamp's attributes is written once per higher (asOf, epoch)`(): Unit = runTest {
        val sink = sinks().sinkOf("shop", "order")
        val ref = ORDER.ref("tenant-1", "order-1")
        val access = mapOf("owner" to "owner-1", "space" to null, "department" to "sales")
        statements.seedState("default", "shop__order__state", stateRowOf(version = 2, access = access))

        sink.stamp(AccessStamp(ref, access, asOf = 2, epoch = 1, from = 1, until = 3)).assert().isEqualTo(1)
        sink.stamp(AccessStamp(ref, access, asOf = 2, epoch = 1, from = 1, until = 3)).assert().isEqualTo(0)
        // A higher epoch at the same version still writes so the epoch advances even with identical attributes.
        sink.stamp(AccessStamp(ref, access, asOf = 2, epoch = 2, from = 1, until = 3)).assert().isEqualTo(1)
        // The same attributes as of a later version still raise the row's, resetting epoch to the stamp's.
        sink.stamp(AccessStamp(ref, access, asOf = 4, epoch = 0, from = 1, until = 5)).assert().isEqualTo(1)
        val written = statements.inserts.map { WowJson.mapper.readTree(it.second.trim()) }
        written.map { it.get("access_as_of").intValue() to it.get("access_as_of_epoch").intValue() }
            .assert().containsExactly(2 to 1, 2 to 2, 4 to 0)
    }

    private fun ObjectNode.stampedAsOf(version: Int, epoch: Int = 1): ObjectNode =
        put("access_as_of", version).put("access_as_of_epoch", epoch)

    @Test
    fun `oscillations A to B to A produce distinct monotonic stamp tokens so deduplication never drops a revert`(): Unit =
        runTest {
            val sink = ClickHouseSink(
                sinks().schemaOf(ORDER),
                statements,
                ddl = Ddl.NONE,
                clock = { 1_760_000_000_000L },
            )
            val ref = ORDER.ref("tenant-1", "order-1")
            val sales = mapOf("owner" to "owner-1", "space" to null, "department" to "sales")
            val legal = mapOf("owner" to "owner-1", "space" to null, "department" to "legal")
            statements.seedState(
                "default",
                "shop__order__state",
                stateRowOf(id = "order-1", version = 1, access = sales),
            )

            sink.stamp(AccessStamp(ref, legal, asOf = 1, epoch = 1, from = 1, until = 2)).assert().isEqualTo(1)
            // Repeating the same stamp is idempotent (0 writes).
            sink.stamp(AccessStamp(ref, legal, asOf = 1, epoch = 1, from = 1, until = 2)).assert().isEqualTo(0)
            // Oscillate back to sales, then back to legal.
            sink.stamp(AccessStamp(ref, sales, asOf = 1, epoch = 2, from = 1, until = 2)).assert().isEqualTo(1)
            sink.stamp(AccessStamp(ref, legal, asOf = 1, epoch = 3, from = 1, until = 2)).assert().isEqualTo(1)

            val tokens = statements.inserts.map { it.third }
            tokens.size.assert().isEqualTo(3)
            tokens.distinct().size.assert().isEqualTo(3)
        }

    @Test
    fun `stampAll handles split ranges for one ref and chooses the highest (asOf, epoch)`(): Unit = runTest {
        val sink = sinks().sinkOf("shop", "order")
        val ref = ORDER.ref("tenant-1", "order-1")
        statements.seedState("default", "shop__order__state", stateRowOf(id = "order-1", version = 1500))
        val older = mapOf("owner" to "owner-1", "space" to null, "department" to "old")
        val newer = mapOf("owner" to "owner-1", "space" to null, "department" to "new")
        val newest = mapOf("owner" to "owner-1", "space" to null, "department" to "newest")

        val count = sink.stampAll(
            listOf(
                AccessStamp(ref, older, asOf = 1500, epoch = 1, from = 1, until = 1001),
                AccessStamp(ref, older, asOf = 1500, epoch = 1, from = 1001, until = 1501),
                AccessStamp(ref, newer, asOf = 1600, epoch = 1, from = 1001, until = 1601),
                AccessStamp(ref, newest, asOf = 1600, epoch = 2, from = 1001, until = 1601),
            ),
        )
        count.assert().isEqualTo(1)
        val row = WowJson.mapper.readTree(statements.inserts.single().second.trim()) as ObjectNode
        row.get("access").stringValue().assert().isEqualTo(AccessValues.text(newest))
        row.get("access_as_of").intValue().assert().isEqualTo(1600)
        row.get("access_as_of_epoch").intValue().assert().isEqualTo(2)
    }

    @Test
    fun `stampAll rejects another aggregate type and ignores empty input or empty ranges`(): Unit = runTest {
        val sink = sinks().sinkOf("shop", "order")
        val other = AggregateType("shop", "cart").ref("tenant-1", "c-1")
        assertThrows<IllegalArgumentException> {
            sink.stamp(AccessStamp(other, mapOf("owner" to "a"), asOf = 1, epoch = 1, from = 1, until = 2))
        }
        sink.stampAll(emptyList()).assert().isEqualTo(0)
        sink.stamp(
            AccessStamp(
                ORDER.ref("tenant-1", "order-1"),
                mapOf("owner" to "a"),
                asOf = 1,
                epoch = 1,
                from = 2,
                until = 2
            )
        )
            .assert().isEqualTo(0)
        statements.inserts.assert().isEmpty()
    }

    @Test
    fun `stampAll splits updates by batchSize and maxBatchBytes and flushes oversized rows alone`(): Unit = runTest {
        val small = """{"status":"CREATED","note":"s","quantity":1}"""
        val huge = """{"status":"CREATED","note":"${"w".repeat(2000)}","quantity":1}"""
        val rows = listOf(
            stateRowOf(id = "o-1", state = small),
            stateRowOf(id = "o-2", state = small),
            stateRowOf(id = "o-3", state = huge),
            stateRowOf(id = "o-4", state = small),
        )
        rows.forEach { statements.seedState("default", "shop__order__state", it) }

        val updated = mapOf("owner" to "owner-1", "space" to null, "department" to "legal")
        val sampleRow = rows[0].deepCopy().apply { put("access", AccessValues.text(updated)) }.stampedAsOf(1, epoch = 1)
        val sampleBytes = WowJson.mapper.writeValueAsBytes(sampleRow).size + 1
        val sink = sinks(
            ClickHouseSinkOptions(ddl = Ddl.NONE, batchSize = 2, maxBatchBytes = sampleBytes * 2 + 16),
        ).sinkOf("shop", "order")

        val count = sink.stampAll(
            listOf("o-1", "o-2", "o-3", "o-4").map {
                AccessStamp(ORDER.ref("tenant-1", it), updated, asOf = 1, epoch = 1, from = 1, until = 2)
            },
        )
        count.assert().isEqualTo(4)
        statements.inserts.map { it.second.trimEnd().lines().size }.assert().containsExactly(2, 1, 1)
    }

    @Test
    fun `stampAll runs prepare under auto DDL and resets checkedAt on non-transient insert failure`(): Unit = runTest {
        val manifest = Manifest(
            contexts = listOf(
                ContextManifest(
                    name = ORDER.context,
                    aggregates = listOf(
                        AggregateManifest(
                            ORDER.name,
                            state = StateManifest("#/\$defs/OrderState"),
                            access = listOf(AccessAttributeManifest("department", AccessAttributeManifest.Type.STRING)),
                        ),
                    ),
                ),
            ),
            defs = mapOf("OrderState" to SinkFixtures.ORDER_STATE_SCHEMA),
        )
        val sink = ClickHouseSink(
            sinks(ClickHouseSinkOptions(ddl = Ddl.AUTO), manifest).schemaOf(ORDER),
            statements,
            ddl = Ddl.AUTO,
            recheckEvery = 1.hours,
            clock = { 1_000L },
        )
        statements.create(sink.schema)
        val ref = ORDER.ref("tenant-1", "order-1")
        statements.seedState("default", "shop__order__state", stateRowOf(id = "order-1", version = 1))
        val updated = mapOf("owner" to "owner-1", "space" to null, "department" to "legal")

        // First stamp prepares once and succeeds.
        sink.stamp(AccessStamp(ref, updated, asOf = 1, epoch = 1, from = 1, until = 2)).assert().isEqualTo(1)
        val ddlCountAfterFirst = statements.executed.size
        ddlCountAfterFirst.assert().isGreaterThan(0)

        // StorageUnavailableException propagates (fail-closed) without resetting DDL cache.
        val reverted = mapOf("owner" to "owner-1", "space" to null, "department" to "ops")
        statements.failInsert = StorageUnavailableException("clickhouse down")
        assertThrows<StorageUnavailableException> {
            sink.stamp(AccessStamp(ref, reverted, asOf = 1, epoch = 2, from = 1, until = 2))
        }
        statements.failInsert = null
        sink.stamp(AccessStamp(ref, reverted, asOf = 1, epoch = 2, from = 1, until = 2)).assert().isEqualTo(1)
        statements.executed.size.assert().isEqualTo(ddlCountAfterFirst)

        // Non-transient error resets checkedAt so next stamp re-prepares.
        val third = mapOf("owner" to "owner-1", "space" to null, "department" to "finance")
        statements.failInsert = IllegalStateException("table altered")
        assertThrows<IllegalStateException> {
            sink.stamp(AccessStamp(ref, third, asOf = 1, epoch = 3, from = 1, until = 2))
        }
        statements.failInsert = null
        sink.stamp(AccessStamp(ref, third, asOf = 1, epoch = 3, from = 1, until = 2)).assert().isEqualTo(1)
        statements.executed.size.assert().isGreaterThan(ddlCountAfterFirst)
    }

    @Test
    fun `stampAll stamps unstamped empty access rows and supports batchSize 1`(): Unit = runTest {
        val sink = sinks(ClickHouseSinkOptions(ddl = Ddl.NONE, batchSize = 1)).sinkOf("shop", "order")
        statements.seedState("default", "shop__order__state", stateRowOf(id = "o-1", access = null))
        statements.seedState("default", "shop__order__state", stateRowOf(id = "o-2", access = null))
        val target = mapOf("owner" to "owner-1", "space" to null, "department" to "legal")
        val count = sink.stampAll(
            listOf(
                AccessStamp(ORDER.ref("tenant-1", "o-1"), target, asOf = 1, epoch = 1, from = 1, until = 2),
                AccessStamp(ORDER.ref("tenant-1", "o-2"), target, asOf = 1, epoch = 1, from = 1, until = 2),
            ),
        )
        count.assert().isEqualTo(2)
        statements.inserts.size.assert().isEqualTo(2)
    }

    /** What the sink decides by is the current row: no profile of the server's user may cut the read or cache it. */
    @Test
    fun `the read of current state rows fails over a limit and takes no faster form or cached answer`() {
        ClientStatements.STATE_QUERY_SETTINGS.allSettings.mapKeys { it.key.substringAfterLast("clickhouse_setting_") }
            .assert()
            .containsEntry("use_skip_indexes_if_final", "0")
            .containsEntry("do_not_merge_across_partitions_select_final", "0")
            .containsEntry("optimize_move_to_prewhere_if_final", "0")
            .containsEntry("use_query_cache", "0")
            .containsEntry("read_overflow_mode", "throw")
            .containsEntry("timeout_overflow_mode", "throw")
    }

    @Test
    fun `ClientStatements builds parameterized FINAL state queries and rejects non-object rows`() {
        val r1 = ORDER.ref("t-1", "o-1")
        val r2 = ORDER.ref("t-2", "o-2")

        val (singleSql, singleParams) = ClientStatements.stateRowsQuery("analytics", "shop__order__state", listOf(r1))
        singleSql.assert()
            .contains("FROM `analytics`.`shop__order__state` FINAL")
            .contains("WHERE tenant_id = {t0:String} AND aggregate_id = {a0:String}")
        singleParams.assert().containsEntry("t0", "t-1").containsEntry("a0", "o-1")

        val (multiSql, multiParams) = ClientStatements.stateRowsQuery("analytics", "shop__order__state", listOf(r1, r2))
        multiSql.assert()
            .contains("WHERE (tenant_id, aggregate_id) IN (({t0:String}, {a0:String}), ({t1:String}, {a1:String}))")
        multiParams.assert()
            .containsEntry("t0", "t-1").containsEntry("a0", "o-1")
            .containsEntry("t1", "t-2").containsEntry("a1", "o-2")

        val parsed = ClientStatements.parseStateRow("""{"tenant_id":"t-1","aggregate_id":"o-1","version":1}""")
        parsed.get("version").intValue().assert().isEqualTo(1)

        assertThrows<IllegalStateException> {
            ClientStatements.parseStateRow("Code: 159. DB::Exception: Timeout exceeded")
        }
        assertThrows<IllegalStateException> {
            ClientStatements.parseStateRow("[1, 2, 3]")
        }
    }

    @Test
    fun `prepareUpdates handles empty inputs, incomplete rows, descending asOf, and malformed existing access`(): Unit =
        runTest {
            val ref = ORDER.ref("tenant-1", "o-1")
            val access = mapOf("owner" to "owner-1", "department" to "legal")
            val stamp = AccessStamp(ref, access, asOf = 2, epoch = 1, from = 1, until = 3)
            ClickHouseAccessStamps.prepareUpdates(ORDER, emptyList(), listOf(stamp)).assert().isEmpty()
            ClickHouseAccessStamps.prepareUpdates(ORDER, listOf(stateRowOf(id = "o-1")), emptyList()).assert().isEmpty()

            val missingTenant = stateRowOf(id = "o-1").apply { remove("tenant_id") }
            val missingAgg = stateRowOf(id = "o-1").apply { remove("aggregate_id") }
            val missingVersion = stateRowOf(id = "o-1").apply { remove("version") }
            val unrelatedRef = stateRowOf(id = "unrelated")
            val missingIdAndMalformedAccess = stateRowOf(id = "o-1", version = 2).apply {
                remove("id")
                put("access", "{not-json")
            }
            val updates = ClickHouseAccessStamps.prepareUpdates(
                ORDER,
                listOf(missingTenant, missingAgg, missingVersion, unrelatedRef, missingIdAndMalformedAccess),
                listOf(
                    AccessStamp(ref, mapOf("department" to "newer"), asOf = 5, epoch = 1, from = 1, until = 6),
                    AccessStamp(ref, mapOf("department" to "older"), asOf = 2, epoch = 2, from = 1, until = 3),
                ),
            )
            updates.size.assert().isEqualTo(1)
            updates.single().id.assert().isEqualTo("$ref@2")
            updates.single().access.assert().isEqualTo(AccessValues.text(mapOf("department" to "newer")))

            // Equal (asOf, epoch) with differing attributes still writes (same-pair overwrite contract).
            val samePairDiff = ClickHouseAccessStamps.prepareUpdates(
                ORDER,
                listOf(stateRowOf(id = "o-1", version = 2, access = mapOf("department" to "old"), accessEpoch = 3)),
                listOf(AccessStamp(ref, mapOf("department" to "new"), asOf = 2, epoch = 3, from = 1, until = 3)),
            )
            samePairDiff.size.assert().isEqualTo(1)
            samePairDiff.single().access.assert().isEqualTo(AccessValues.text(mapOf("department" to "new")))

            // Default ClickHouseStatements.stateRows returns emptyList.
            val minimal = object : ClickHouseStatements {
                override suspend fun execute(sql: String) = Unit
                override suspend fun insert(table: String, token: String, write: (java.io.OutputStream) -> Unit) = Unit
                override suspend fun columns(database: String, name: String) = emptyList<ClickHouseColumn>()
                override suspend fun uuid(database: String, name: String) = null
                override suspend fun comment(database: String, name: String) = null
                override suspend fun engine(database: String, name: String) = null
                override suspend fun view(database: String, name: String) = null
            }
            minimal.stateRows("default", "shop__order__state", listOf(ref)).assert().isEmpty()
        }
}
