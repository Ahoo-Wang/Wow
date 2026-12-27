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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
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
import java.io.OutputStream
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

    /** Records, in order, how many `_state` rows each read asked for and handed over, and each insert wrote (#10807). */
    private class SteppedStatements(private val base: RecordingStatements) : ClickHouseStatements by base {
        val steps = mutableListOf<String>()
        val askedSizes = mutableListOf<Int>()

        /** Which insert into `_state`, counted from 1, fails; none when 0. */
        var failingInsert = 0
        private var inserts = 0

        override suspend fun stateRows(
            database: String,
            name: String,
            refs: Collection<AggregateRef>,
            take: (ObjectNode) -> Boolean,
        ): Boolean {
            check(steps.size < MAX_STEPS) { "The stamps go on without end: ${steps.takeLast(4)}" }
            askedSizes += refs.size
            var handed = 0
            val tookAll = base.stateRows(database, name, refs) { row ->
                handed++
                take(row)
            }
            steps += "read $handed"
            return tookAll
        }

        override suspend fun insert(table: String, token: String, write: (OutputStream) -> Unit) {
            if (table != STATE_TABLE) {
                base.insert(table, token, write)
                return
            }
            inserts++
            if (inserts == failingInsert) {
                throw StorageUnavailableException("clickhouse down")
            }
            base.insert(table, token, write)
            steps += "insert ${base.inserts.last().second.trimEnd().lines().size}"
        }
    }

    private val stepped = SteppedStatements(statements)

    private fun steppedSink(maxBatchBytes: Int): ClickHouseSink = ClickHouseSinks(
        stepped,
        SinkFixtures.MANIFEST,
        ClickHouseSinkOptions(ddl = Ddl.NONE, maxBatchBytes = maxBatchBytes),
    ).sinkOf("shop", "order")

    private fun smallRowOf(
        id: String,
        note: String = "s",
        access: Map<String, Any?> = SALES,
        accessEpoch: Int = 0,
    ): ObjectNode = stateRowOf(
        id = id,
        access = access,
        state = """{"status":"CREATED","note":"$note","quantity":1}""",
        accessEpoch = accessEpoch,
    )

    private fun seed(row: ObjectNode) = statements.seedState("default", "shop__order__state", row)

    private fun legalStampsOf(ids: List<String>): List<AccessStamp> = ids.map { stampOf(it, LEGAL, asOf = 1) }

    /** The bytes one row of [smallRowOf] is inserted as once stamped, its line's end included: the same for each of [TEN]. */
    private val stampedBytes: Int =
        WowJson.mapper.writeValueAsBytes(smallRowOf("o-0", access = LEGAL, accessEpoch = 1)).size + 1

    private fun stampedIds(): List<String> = statements.stateTable.getValue("default.shop__order__state").values
        .filter { it.get("access_as_of_epoch").intValue() == 1 }
        .map { it.get("aggregate_id").stringValue() }

    @Test
    fun `stampAll should read no more rows than maxBatchBytes hold and adapt ask size to avoid repeated over-reads`(): Unit =
        runTest {
            TEN.forEach { seed(smallRowOf(it)) }
            steppedSink(stampedBytes * 3).stampAll(legalStampsOf(TEN)).assert().isEqualTo(10)
            stepped.steps.assert().containsExactly(
                "read 3",
                "insert 3",
                "read 3",
                "insert 3",
                "read 3",
                "insert 3",
                "read 1",
                "insert 1",
            )
            // After the first cut at 3, subsequent reads ask for 3 (not 7, 4, 1 = 22 total).
            stepped.askedSizes.assert().containsExactly(10, 3, 3, 1)
            stampedIds().assert().containsExactlyElementsOf(TEN)
        }

    @Test
    fun `stampAll should keep a small-state 100-row page in one insert and never spill an exact-fit boundary row`(): Unit =
        runTest {
            val hundred = (0 until 100).map { "s-$it" }
            hundred.forEach { seed(smallRowOf(it)) }
            steppedSink(maxBatchBytes = 16 * 1024 * 1024).stampAll(legalStampsOf(hundred)).assert().isEqualTo(100)
            stepped.steps.assert().containsExactly("read 100", "insert 100")
            stepped.askedSizes.assert().containsExactly(100)

            // Exact-fit cutoff: 2.5-row budget accepts 2 rows (refusing the 3rd without spilling a 1-row insert)
            // and shrinks ask size to 2 so later groups read exactly 2 refs at a time.
            stepped.steps.clear()
            stepped.askedSizes.clear()
            TEN.forEach { seed(smallRowOf(it)) }
            steppedSink(stampedBytes * 2 + stampedBytes / 2).stampAll(legalStampsOf(TEN)).assert().isEqualTo(10)
            stepped.steps.assert().containsExactly(
                "read 3",
                "insert 2",
                "read 2",
                "insert 2",
                "read 2",
                "insert 2",
                "read 2",
                "insert 2",
                "read 2",
                "insert 2",
            )
            stepped.askedSizes.assert().containsExactly(10, 2, 2, 2, 2)
        }

    @Test
    fun `stampAll should insert a row larger than maxBatchBytes alone and stamp the rest`(): Unit = runTest {
        TEN.forEach { seed(smallRowOf(it, note = if (it == "o-1") "w".repeat(stampedBytes * 4) else "s")) }
        steppedSink(stampedBytes * 3).stampAll(legalStampsOf(TEN)).assert().isEqualTo(10)
        // Group 1 accepts o-0, refuses oversized o-1 (so no spillover insert); group 2 asks 1 and inserts o-1 alone;
        // group 3 asks 1 (o-2, < half budget) and doubles ask back to 2 for the remaining small rows.
        stepped.steps.assert().containsExactly(
            "read 2",
            "insert 1",
            "read 1",
            "insert 1",
            "read 1",
            "insert 1",
            "read 2",
            "insert 2",
            "read 2",
            "insert 2",
            "read 2",
            "insert 2",
            "read 1",
            "insert 1",
        )
        stepped.askedSizes.assert().containsExactly(10, 1, 1, 2, 2, 2, 1)
        stampedIds().assert().containsExactlyElementsOf(TEN)
    }

    @Test
    fun `stampAll should stamp one row at a time when each is larger than maxBatchBytes`(): Unit = runTest {
        val ids = TEN.take(3)
        ids.forEach { seed(smallRowOf(it)) }
        steppedSink(maxBatchBytes = 1).stampAll(legalStampsOf(ids)).assert().isEqualTo(3)
        stepped.steps.assert().containsExactly("read 1", "insert 1", "read 1", "insert 1", "read 1", "insert 1")
        stampedIds().assert().containsExactlyElementsOf(ids)
    }

    @Test
    fun `stampAll should leave the rows from a failed insert on to a retry, which passes over those before`(): Unit =
        runTest {
            TEN.forEach { seed(smallRowOf(it)) }
            val sink = steppedSink(stampedBytes * 3)
            stepped.failingInsert = 2
            assertThrows<StorageUnavailableException> { sink.stampAll(legalStampsOf(TEN)) }
            stampedIds().assert().containsExactly("o-0", "o-1", "o-2")

            stepped.steps.clear()
            sink.stampAll(legalStampsOf(TEN)).assert().isEqualTo(7)
            // The three stamped already weigh nothing, so the first read goes past them.
            stepped.steps.assert().containsExactly("read 6", "insert 3", "read 3", "insert 3", "read 1", "insert 1")
            stampedIds().assert().containsExactlyElementsOf(TEN)
        }

    @Test
    fun `stampAll should read rows that are stamped already to the end and insert none`(): Unit = runTest {
        TEN.forEach { seed(smallRowOf(it, access = LEGAL, accessEpoch = 1)) }
        steppedSink(maxBatchBytes = 1).stampAll(legalStampsOf(TEN)).assert().isEqualTo(0)
        stepped.steps.assert().containsExactly("read 10")
    }

    @Test
    fun `stampAll should end for aggregates without a row, alone or left over by a read cut short`(): Unit = runTest {
        val missing = (0..ClientStatements.STATE_READ_BATCH).map { "missing-$it" }
        val sink = steppedSink(maxBatchBytes = 1)
        sink.stampAll(legalStampsOf(missing)).assert().isEqualTo(0)
        stepped.steps.assert().containsExactly("read 0")

        stepped.steps.clear()
        seed(smallRowOf("o-0"))
        sink.stampAll(legalStampsOf(missing.take(2) + "o-0")).assert().isEqualTo(1)
        stepped.steps.assert().containsExactly("read 1", "insert 1", "read 0", "read 0")
    }

    @Test
    fun `a write that waits should insert between two groups of stampAll`(): Unit = runTest {
        TEN.forEach { seed(smallRowOf(it)) }
        val sink = steppedSink(stampedBytes * 5)
        sink.prepare()
        val gate = CompletableDeferred<Unit>()
        statements.gate = gate
        val stamped = async { sink.stampAll(legalStampsOf(TEN)) }
        statements.waiting.await()
        val writing = launch { sink.write(listOf(recordOf(id = "live"))) }
        testScheduler.runCurrent()
        gate.complete(Unit)
        stamped.await().assert().isEqualTo(10)
        writing.join()
        statements.inserts.map { it.first }.assert()
            .containsExactly(STATE_TABLE, "`default`.`shop__order__state_events`", STATE_TABLE)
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

    /** What the sink decides by is the current row: no profile of the server's user may cut the read, cache it, or read a stale replica. */
    @Test
    fun `the read of current state rows fails over a limit and takes no faster form or cached answer`() {
        ClientStatements.STATE_QUERY_SETTINGS
            .assert()
            .containsEntry("use_skip_indexes_if_final", "0")
            .containsEntry("do_not_merge_across_partitions_select_final", "0")
            .containsEntry("optimize_move_to_prewhere_if_final", "0")
            .containsEntry("use_query_cache", "0")
            .containsEntry("read_overflow_mode", "throw")
            .containsEntry("timeout_overflow_mode", "throw")
            .containsEntry("http_write_exception_in_output_format", "0")
            .containsEntry("max_replica_delay_for_distributed_queries", "1")
            .containsEntry("fallback_to_stale_replicas_for_distributed_queries", "0")
        me.ahoo.wow.clickhouse.FinalReads.SETTINGS.assert()
            .doesNotContainKey("max_replica_delay_for_distributed_queries")
            .doesNotContainKey("fallback_to_stale_replicas_for_distributed_queries")
    }

    @Test
    fun `ClientStatements builds parameterized FINAL state queries`() {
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
    }

    private fun groupOf(vararg stamps: AccessStamp) =
        ClickHouseAccessStamps.StampGroup(ORDER, stamps.groupBy { it.ref }, maxBytes = Int.MAX_VALUE)

    @Test
    fun `a group passes over incomplete and unrelated rows, and stamps over malformed access by the highest asOf`() {
        val ref = ORDER.ref("tenant-1", "o-1")
        val group = groupOf(
            AccessStamp(ref, mapOf("department" to "newer"), asOf = 5, epoch = 1, from = 1, until = 6),
            AccessStamp(ref, mapOf("department" to "older"), asOf = 2, epoch = 2, from = 1, until = 3),
        )
        group.take(stateRowOf(id = "o-1").apply { remove("tenant_id") }).assert().isTrue()
        group.take(stateRowOf(id = "o-1").apply { remove("aggregate_id") }).assert().isTrue()
        // A row that does not say whose it is leaves its aggregate unread.
        group.read.assert().isEmpty()
        group.take(stateRowOf(id = "o-1").apply { remove("version") }).assert().isTrue()
        group.take(stateRowOf(id = "unrelated")).assert().isTrue()
        group.rows.assert().isEmpty()

        val malformedAccess = stateRowOf(id = "o-1", version = 2).apply {
            remove("id")
            put("access", "{not-json")
        }
        group.take(malformedAccess).assert().isTrue()
        group.rows.single().id.assert().isEqualTo("$ref@2")
        group.rows.single().access.assert().isEqualTo(AccessValues.text(mapOf("department" to "newer")))
        group.read.assert().containsExactlyInAnyOrder(ref, ORDER.ref("tenant-1", "unrelated"))
    }

    @Test
    fun `a stamp of the row's own (asOf, epoch) with other attributes is written`() {
        val ref = ORDER.ref("tenant-1", "o-1")
        val group = groupOf(
            AccessStamp(ref, mapOf("department" to "new"), asOf = 2, epoch = 3, from = 1, until = 3),
        )
        group.take(stateRowOf(id = "o-1", version = 2, access = mapOf("department" to "old"), accessEpoch = 3))
        group.rows.single().access.assert().isEqualTo(AccessValues.text(mapOf("department" to "new")))
    }

    private companion object {
        const val STATE_TABLE = "`default`.`shop__order__state`"
        const val MAX_STEPS = 100
        val TEN: List<String> = (0..9).map { "o-$it" }
        val SALES: Map<String, Any?> = mapOf("owner" to "owner-1", "space" to null, "department" to "sales")
        val LEGAL: Map<String, Any?> = mapOf("owner" to "owner-1", "space" to null, "department" to "legal")
    }
}
